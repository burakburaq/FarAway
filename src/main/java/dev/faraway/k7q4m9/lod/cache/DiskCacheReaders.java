package dev.faraway.k7q4m9.lod.cache;

import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Profile;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

final class DiskCacheReaders implements AutoCloseable {
    static final int BATCH_SIZE=32;
    private static final int MAX_REQUESTS=192;

    record Source(String dimension,Profile profile,Path path,long revision) {}
    record Repair(Profile profile,long crc) {}
    record Access(LodDiskCache.Key key,long token,Source source,Double generationMs,long createdAt,long accessedAt,
                  long crc,int compressedBytes,byte[] migrationBytes,Repair repair) {}
    record Metrics(long queuedBytes,long budgetBytes,double queueMs,double queryMs,double decodeMs) {}

    private final ThreadPoolExecutor readers=workerPool("read",DiskCacheSettings.Workers.DEFAULT.read()),
        decoders=workerPool("decode",DiskCacheSettings.Workers.DEFAULT.decode());
    private final ConcurrentLinkedDeque<Request> queue=new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedQueue<Deferred> deferred=new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Map<Source,Connection>> idleConnections=new ConcurrentLinkedQueue<>();
    private final ReentrantReadWriteLock files=new ReentrantReadWriteLock(true);
    private final AtomicInteger pending=new AtomicInteger(),active=new AtomicInteger();
    private final ReadBudget budget=new ReadBudget();
    private final LongAdder queueNanos=new LongAdder(),queuedSamples=new LongAdder();
    private final LongAdder queryNanos=new LongAdder(),querySamples=new LongAdder();
    private final LongAdder decodeNanos=new LongAdder(),decodedSamples=new LongAdder();
    private final LongPredicate valid;
    private final Consumer<Access> accessed;
    private final java.util.function.BiConsumer<String,Throwable> warn;
    private final Runnable wake;
    private int readerLimit=1;

    DiskCacheReaders(LongPredicate valid,Consumer<Access> accessed,java.util.function.BiConsumer<String,Throwable> warn,Runnable wake) {
        this.valid=valid;this.accessed=accessed;this.warn=warn;this.wake=wake;
    }

    boolean enqueue(LodDiskCache.Key key,long token,BooleanSupplier current,Consumer<LodDiskCache.Hit> result,boolean trackAccess){return enqueue(key,token,current,result,trackAccess,()->0);}
    boolean enqueue(LodDiskCache.Key key,long token,BooleanSupplier current,Consumer<LodDiskCache.Hit> result,boolean trackAccess,java.util.function.IntSupplier priority) {
        if(pending.incrementAndGet()>MAX_REQUESTS) { pending.decrementAndGet();return false; }
        queue.add(new Request(key,token,current,result,trackAccess,System.nanoTime(),new HashMap<>(),priority));
        wake.run();
        return true;
    }

    private Request pollPriority(){
        for(;;){Request best=null;for(var item:queue)if(best==null||item.priority.getAsInt()<best.priority.getAsInt()||item.priority.getAsInt()==best.priority.getAsInt()&&item.enqueued<best.enqueued)best=item;
            if(best==null)return null;if(queue.remove(best))return best;}
    }
    private record DecodeJob(Request request,Runnable action){}
    private final ConcurrentLinkedDeque<DecodeJob> decodeQueue=new ConcurrentLinkedDeque<>();
    private void submitDecode(Request request,Runnable action){
        var job=new DecodeJob(request,action);decodeQueue.add(job);
        Runnable run=()->{for(;;){DecodeJob best=null;for(var item:decodeQueue)if(best==null||item.request.priority.getAsInt()<best.request.priority.getAsInt()||item.request.priority.getAsInt()==best.request.priority.getAsInt()&&item.request.enqueued<best.request.enqueued)best=item;
            if(best==null)return;if(decodeQueue.remove(best)){best.action.run();return;}}};
        try{decoders.execute(run);}catch(RejectedExecutionException stopped){run.run();}
    }
    void configure(DiskCacheSettings.Workers config) {
        readerLimit=config.read();
        resize(readers,readerLimit);
        resize(decoders,config.decode());
        budget.setLimit(config.readQueueBytes());
    }

    int pendingRequests() { return pending.get(); }
    boolean hasPending() { return pendingRequests()!=0; }

    void dispatch(List<Source> sources,Profile selected) {
        long version=budget.version();
        for(int i=deferred.size();i>0;i--) {
            var item=deferred.poll();
            if(item==null)break;
            if(!allowed(item.request))finish(item.request,null);
            else if(item.version!=version)queue.addFirst(item.request);
            else deferred.add(item);
        }
        if(!budget.hasRoom() && !queue.isEmpty()) {
            // Cancel stale requests even when queued results occupy the whole budget.
            queue.removeIf(request -> {
                if(allowed(request))return false;
                finish(request,null);
                return true;
            });
            return;
        }
        while(active.get()<readerLimit) {
            var batch=new LinkedHashMap<String,Request>();
            while(batch.size()<BATCH_SIZE) {
                var request=pollPriority();
                if(request==null)break;
                if(!allowed(request)) { finish(request,null);continue; }
                if((!batch.isEmpty() && !batch.firstEntry().getValue().key.dimension().equals(request.key.dimension()))
                    || batch.putIfAbsent(request.key.id(),request)!=null) {
                    queue.addFirst(request);
                    break;
                }
            }
            if(batch.isEmpty())return;
            active.incrementAndGet();
            readers.execute(() -> {
                try { readBatch(batch,sources,selected); }
                finally { active.decrementAndGet();wake.run(); }
            });
        }
    }

    private void readBatch(Map<String,Request> batch,List<Source> sources,Profile selected) {
        String dimension=batch.values().iterator().next().key.dimension();
        sources=sources.stream().filter(source -> source.dimension.equals(dimension)).toList();
        long started=System.nanoTime();
        var remaining=new LinkedHashMap<>(batch);
        files.readLock().lock();
        var idle=idleConnections.poll();
        var connections=idle==null?new HashMap<Source,Connection>():idle;
        try {
            for(var source:sources) {
                if(remaining.isEmpty())break;
                queryProfile(source,selected,connections,remaining,started);
            }
            // A migration may have committed between the active and older profile queries.
            if(!remaining.isEmpty() && sources.size()>1 && sources.getFirst().profile.equals(selected))
                queryProfile(sources.getFirst(),selected,connections,remaining,started);
        } finally {
            idleConnections.add(connections);
            files.readLock().unlock();
            for(var request:remaining.values())finish(request,null);
        }
    }

    private void queryProfile(Source source,Profile selected,Map<Source,Connection> connections,
                              Map<String,Request> remaining,long started) {
        var placeholders=String.join(",",Collections.nCopies(remaining.size(),"?"));
        String sql="SELECT id,generation_ms,created_at,raw_size,crc,length(payload),payload FROM tiles WHERE id IN ("+placeholders+")";
        long queryStart=System.nanoTime();
        try {
            var connection=connections.get(source);
            if(connection==null) {
                if(!java.nio.file.Files.isRegularFile(source.path,java.nio.file.LinkOption.NOFOLLOW_LINKS))return;
                var config=new org.sqlite.SQLiteConfig();
                config.setReadOnly(true);
                config.setBusyTimeout(250);
                connection=new org.sqlite.JDBC().connect("jdbc:sqlite:"+source.path,config.toProperties());
                connections.put(source,connection);
            }
            try(var query=connection.prepareStatement(sql)) {
                int i=1;
                for(var id:remaining.keySet())query.setString(i++,id);
                try(var rows=query.executeQuery()) {
                    while(rows.next()) {
                        String id=rows.getString(1);
                        var request=remaining.get(id);
                        if(!allowed(request)) {
                            remaining.remove(id);
                            finish(request,null);
                            continue;
                        }
                        if(request.rejected.containsKey(source))continue;
                        int rawSize=rows.getInt(4),blobSize=rows.getInt(6);
                        if(rawSize<=0 || rawSize>TileCacheData.MAX_BYTES || blobSize<=0 || blobSize>TileCacheData.MAX_BYTES+128*1024) {
                            request.rejected.put(source,rows.getLong(5));
                            continue;
                        }
                        long version=budget.version();
                        var lease=budget.tryReserve(TileCacheData.estimatedHeapBytes(request.key.tile(),rawSize));
                        if(lease==null) {
                            remaining.remove(id);
                            deferred.add(new Deferred(request,version));
                            continue;
                        }
                        try {
                            byte[] blob=rows.getBytes(7);
                            double generation=rows.getDouble(2);
                            Double generationMs=rows.wasNull()?null:generation;
                            var data=new EncodedRead(source,generationMs,rows.getLong(3),rawSize,rows.getLong(5),blob);
                            remaining.remove(id);
                            queueNanos.add(started-request.enqueued);
                            queuedSamples.increment();
                            submitDecode(request,() -> decode(request,data,selected,lease));
                        } catch(SQLException | RuntimeException failure) {
                            lease.close();
                            if(!remaining.containsKey(id))finish(request,null);
                            throw failure;
                        }
                    }
                }
            }
        } catch(SQLException | RuntimeException error) {
            warn.accept("Cache batch read failed",error);
        } finally {
            queryNanos.add(System.nanoTime()-queryStart);
            querySamples.increment();
        }
    }

    private void decode(Request request,EncodedRead row,Profile selected,ReadBudget.Lease lease) {
        LodDiskCache.Hit hit=null;
        boolean retry=false;
        long start=System.nanoTime();
        try {
            if(!allowed(request))return;
            byte[] raw=LodDiskCache.decompress(row.source.profile,row.blob,row.rawSize);
            if(LodDiskCache.crc(raw)!=row.crc)throw new IOException("Tile checksum mismatch");
            var data=TileCacheData.decode(request.key.tile(),raw);
            if((request.key.kind()==LodDiskCache.Kind.TREES)!=(data.treeRegion()!=null))throw new IOException("Cache record kind mismatch");
            if(!allowed(request))return;
            lease.reduce(data.heapBytes());
            if(request.trackAccess) {
                var repair=request.rejected.entrySet().stream().filter(entry -> entry.getKey().profile.equals(selected))
                    .findFirst().map(entry -> new Repair(selected,entry.getValue())).orElse(null);
                accessed.accept(new Access(request.key,request.token,row.source,row.generationMs,row.createdAt,
                    Instant.now().getEpochSecond(),row.crc,row.blob.length,row.source.profile.equals(selected)?null:raw,repair));
            }
            hit=new LodDiskCache.Hit(data,row.generationMs,lease::close);
        } catch(IOException | RuntimeException | LinkageError error) {
            warn.accept("Unreadable cached tile "+request.key.id(),error);
            request.rejected.put(row.source,row.crc);
            retry=allowed(request);
        } finally {
            decodeNanos.add(System.nanoTime()-start);
            decodedSamples.increment();
            if(hit==null)lease.close();
            if(retry) { queue.addFirst(request);wake.run(); }
            else finish(request,hit);
        }
    }

    private boolean allowed(Request request) { return valid.test(request.token) && request.current.getAsBoolean(); }

    private void finish(Request request,LodDiskCache.Hit hit) {
        try { request.result.accept(hit); }
        catch(RuntimeException error) {
            if(hit!=null)hit.close();
            warn.accept("Cache read callback failed",error);
        } finally { pending.decrementAndGet();wake.run(); }
    }

    void lockFiles() {
        files.writeLock().lock();
        closeIdleConnections();
    }
    void unlockFiles() { files.writeLock().unlock(); }

    private void closeIdleConnections() {
        Map<Source,Connection> connections;
        while((connections=idleConnections.poll())!=null)for(var connection:connections.values()) {
            try { connection.close(); }
            catch(SQLException error) { warn.accept("Cache reader close failed",error); }
        }
    }

    LodDiskCache.ReadTotals readTotals() {
        return new LodDiskCache.ReadTotals(new LodDiskCache.Timing(queueNanos,queuedSamples),
            new LodDiskCache.Timing(queryNanos,querySamples),new LodDiskCache.Timing(decodeNanos,decodedSamples));
    }

    private volatile LodDiskCache.ReadTotals timingBaseline=readTotals();

    void resetTimingMetrics() { timingBaseline=readTotals(); }

    Metrics metrics() {
        var baseline=timingBaseline;
        var totals=readTotals();
        return new Metrics(budget.used(),budget.limit(),totals.queue().since(baseline.queue()),
            totals.search().since(baseline.search()),totals.decode().since(baseline.decode()));
    }

    @Override public void close() {
        readers.shutdown();
        decoders.shutdown();
        lockFiles();
        unlockFiles();
    }

    static void resize(ThreadPoolExecutor pool,int size) {
        if(size>pool.getMaximumPoolSize())pool.setMaximumPoolSize(size);
        pool.setCorePoolSize(size);
        pool.setMaximumPoolSize(size);
    }

    static ThreadPoolExecutor workerPool(String role,int core) {
        return new ThreadPoolExecutor(core,core,30,TimeUnit.SECONDS,new LinkedBlockingQueue<>(),job -> {
            var thread=new Thread(job,"FarAway cache "+role);
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY-1);
            return thread;
        });
    }

    private record Request(LodDiskCache.Key key,long token,BooleanSupplier current,Consumer<LodDiskCache.Hit> result,
                           boolean trackAccess,long enqueued,Map<Source,Long> rejected,java.util.function.IntSupplier priority) {}
    private record Deferred(Request request,long version) {}
    private record EncodedRead(Source source,Double generationMs,long createdAt,int rawSize,long crc,byte[] blob) {}

    private final class ReadBudget {
        private long limit=DiskCacheSettings.Workers.DEFAULT.readQueueBytes(),used,version;

        synchronized long version() { return version; }
        synchronized long used() { return used; }
        synchronized long limit() { return limit; }
        synchronized boolean hasRoom() { return used<limit; }
        synchronized void setLimit(long limit) {
            if(this.limit!=limit) { this.limit=limit;version++; }
        }

        synchronized Lease tryReserve(long bytes) {
            // A single tile larger than the setting gets an exclusive slot.
            if(used!=0 && bytes>limit-used)return null;
            used+=bytes;
            return new Lease(bytes);
        }

        final class Lease implements AutoCloseable {
            private long bytes;
            private Lease(long bytes) { this.bytes=bytes; }
            void reduce(long actual) {
                synchronized(ReadBudget.this) {
                    if(bytes==0 || actual>=bytes)return;
                    used-=bytes-actual;
                    bytes=actual;
                    version++;
                }
                wake.run();
            }
            @Override public void close() {
                synchronized(ReadBudget.this) {
                    if(bytes==0)return;
                    used-=bytes;
                    bytes=0;
                    version++;
                }
                wake.run();
            }
        }
    }
}
