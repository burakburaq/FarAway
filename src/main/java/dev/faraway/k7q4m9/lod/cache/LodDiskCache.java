package dev.faraway.k7q4m9.lod.cache;

import com.github.luben.zstd.Zstd;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Profile;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import net.jpountz.lz4.LZ4Factory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Owns SQLite writes and maintenance for one local save. Reads and codecs run in separate pools. */
public final class LodDiskCache implements AutoCloseable {
    private static final Logger LOG=LoggerFactory.getLogger("FarAway");
    private static final long MIB=DiskCacheSettings.MIB;
    private static final long DISK_RESERVE=10*1024*MIB;
    private static final int BATCH=32;
    private static final long WRITE_INTERVAL=250_000_000L;
    private static final long ACCESS_INTERVAL=60_000_000_000L;
    private static final int DB_SCHEMA=3;
    static final String ROW_COLUMNS="id,lod_level,created_at,last_access,generation_ms,compressed_size,raw_size,crc,payload";

    public enum Kind { TERRAIN, TREES }
    public record Key(String dimension,String scope,TileKey tile,Kind kind) {
        public Key(String dimension,String scope,TileKey tile) {this(dimension,scope,tile,Kind.TERRAIN);}
        public Key(String scope,TileKey tile) { this("minecraft:overworld",scope,tile); }
        String id() { return (kind==Kind.TREES?"tree-regions/":"")+scope+"/"+tile.x()+"/"+tile.z()+"/"+tile.spacing()+"/"+tile.sizeSpacing(); }
        int lod() { return Integer.numberOfTrailingZeros(tile.spacing()); }
    }
    public record Hit(TileCacheData data,Double generationMs,Runnable release) implements AutoCloseable {
        @Override public void close() { release.run(); }
    }

    public record ReadStats(long queueBytes,long budgetBytes,double queueMs,double queryBatchMs,double decodeMs,
                            double rebuildMs,double uploadMs) {}
    public ReadStats readStats() {
        var metrics=readers.metrics();
        return new ReadStats(metrics.queuedBytes(),metrics.budgetBytes(),metrics.queueMs(),metrics.queryMs(),metrics.decodeMs(),
            meanMs(rebuildNanos,rebuilt),meanMs(uploadNanos,uploaded));
    }
    public void recordRebuild(long nanos) { rebuildNanos.add(nanos);rebuilt.increment(); }
    public void recordUpload(long nanos) { uploadNanos.add(nanos);uploaded.increment(); }
    private static double meanMs(LongAdder time,LongAdder count) {
        long samples=count.sum();
        return samples==0?0:time.sum()/1_000_000.0/samples;
    }

    public record Stats(long physicalBytes,long limitBytes,long pages,long freePages,long pageSize,long walBytes,
                        long diskFree,long tiles,long[] byLod,long hits,long misses,long lastEvicted,long lastFreedPages,
                        long lastCleanupEpochSeconds,long lastCleanupMs,long databaseFileBytes,long shmBytes,long reusableBytes,long totalDiskBytes) {
        @Override public long[] byLod() { return byLod.clone(); }
    }

    public record Rate(double tilesPerSecond,double bytesPerSecond) {}
    public record HudStats(Stats disk,ReadStats read,int pendingReads,int pendingWrites,long writeQueueBytes,
                           long writeBudgetBytes,long hits,long misses,Rate reads,Rate writes,Rate migrations,
                           double encodeMs,double commitBatchMs,boolean migrationActive) {}
    record Timing(long nanos,long count) {
        Timing(LongAdder nanos,LongAdder count) { this(nanos.sum(),count.sum()); }
        double since(Timing old) {
            long samples=count-old.count;
            return samples<=0?0:Math.max(0,nanos-old.nanos)/1_000_000.0/samples;
        }
    }
    record ReadTotals(Timing queue,Timing search,Timing decode) {}
    private record Traffic(long time,long reads,long readBytes,long writes,long writeBytes,long migrations,long migrationBytes,
                           ReadTotals read,Timing encode,Timing commit) {}
    private record Rates(Rate reads,Rate writes,Rate migrations,double queue,double search,double decode,double encode,double commit) {}
    private static final Rate IDLE_RATE=new Rate(0,0);
    private static final Rates IDLE_RATES=new Rates(IDLE_RATE,IDLE_RATE,IDLE_RATE,0,0,0,0,0);

    public HudStats hudStats() {
        var traffic=rates;
        var read=readStats();
        var windowedRead=new ReadStats(read.queueBytes,read.budgetBytes,traffic.queue,traffic.search,traffic.decode,read.rebuildMs,read.uploadMs);
        boolean migrating=!protectedMigrations.isEmpty() || lastMigrationNanos!=0 && System.nanoTime()-lastMigrationNanos<2_000_000_000L;
        return new HudStats(stats,windowedRead,readers.pendingRequests(),pendingWriteCount.get(),pendingBytes.get(),
            settings.get().workers().writeQueueBytes(),hits,misses.get(),traffic.reads,traffic.writes,traffic.migrations,
            traffic.encode,traffic.commit,migrating);
    }

    private final Path directory;
    private volatile BlockPalette blockPalette;
    public BlockPalette blockPalette(){return blockPalette;}
    private final Supplier<DiskCacheSettings> settings;
    private final ArrayBlockingQueue<Job> jobs=new ArrayBlockingQueue<>(256);
    private final AtomicLong epoch=new AtomicLong(),pendingBytes=new AtomicLong();
    private final AtomicInteger pendingWriteCount=new AtomicInteger(),warnings=new AtomicInteger();
    private final LongAdder rebuildNanos=new LongAdder(),rebuilt=new LongAdder(),uploadNanos=new LongAdder(),uploaded=new LongAdder();
    private final LongAdder encodeNanos=new LongAdder(),encodedTiles=new LongAdder();
    private final LongAdder commitNanos=new LongAdder(),committedBatches=new LongAdder();
    private final Deque<Traffic> trafficSamples=new ArrayDeque<>();
    private volatile Rates rates=IDLE_RATES;
    private long nextTrafficSample,readBytes,writtenTiles,writtenBytes,migratedTiles,migratedBytes;
    private volatile long lastMigrationNanos;
    private final ThreadPoolExecutor encoders=DiskCacheReaders.workerPool("write",1);
    private final DiskCacheReaders readers;
    private final ConcurrentLinkedQueue<ReadAccess> accesses=new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<String,Integer> protectedMigrations=new ConcurrentHashMap<>();
    private static final AtomicLong DATABASE_REVISIONS=new AtomicLong();
    record DatabaseKey(String dimension,Profile profile) {
        String fileName() {
            int separator=dimension.indexOf(':');
            return escape(dimension.substring(0,separator))+"."+escape(dimension.substring(separator+1))
                +"."+profile.profileName()+".sqlite";
        }

        private static String escape(String value) { return value.replace(".","%2e").replace("/","%2f"); }
        private static String unescape(String value) { return value.replace("%2e",".").replace("%2f","/"); }

        static DatabaseKey parse(String name) {
            String[] parts=name.split("\\.",-1);
            if(parts.length!=4 || !parts[3].equals("sqlite") || parts[0].isEmpty() || parts[1].isEmpty())return null;
            String dimension=unescape(parts[0])+":"+unescape(parts[1]);
            if(net.minecraft.resources.Identifier.tryParse(dimension)==null)return null;
            try {
                var key=new DatabaseKey(dimension,CompressionBenchmark.parseProfiles(parts[2]).getFirst());
                return key.fileName().equals(name)?key:null;
            } catch(IllegalArgumentException invalid) { return null; }
        }
    }

    private final Map<DatabaseKey,Database> databases=new LinkedHashMap<>();
    private final Set<DatabaseKey> failedProfiles=new HashSet<>();
    private final Deque<PendingWrite> writes=new ArrayDeque<>();
    private final Thread thread;
    private final CompletableFuture<Void> predecessor;
    private final CompletableFuture<Void> stopped=new CompletableFuture<>();
    private volatile boolean closing,abandonPending;
    private volatile CompletableFuture<Void> clearing,metricsReset;
    private CompletableFuture<Void> clearPrerequisite;
    private volatile Stats stats=new Stats(0,0,0,0,4096,0,0,0,new long[19],0,0,0,0,0,0,0,0,0,0);
    private long nextAccessFlush,nextStats,nextShrink,configuredLimit=Long.MAX_VALUE,firstWrite;
    private final AtomicLong misses=new AtomicLong();
    private volatile long hits;
    private long lastEvicted,lastFreedPages,lastCleanup,lastCleanupMs,writeRetryAt;
    private boolean discovered;
    private DiskCacheSettings previousSettings;
    private List<DiskCacheReaders.Source> readSources=List.of();
    private Profile orderedProfile;
    private boolean readSourcesChanged=true;

    public LodDiskCache(Path save,Supplier<DiskCacheSettings> settings) {
        this(save,settings,CompletableFuture.completedFuture(null));
    }

    public LodDiskCache(Path save,Supplier<DiskCacheSettings> settings,CompletableFuture<Void> predecessor) {
        this.predecessor=predecessor;
        directory=save.resolve("faraway-cache").toAbsolutePath().normalize();
        blockPalette=new BlockPalette(directory.resolve("block-palette.dat"));
        this.settings=settings;
        thread=new Thread(this::run,"FarAway disk cache");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY-1);
        readers=new DiskCacheReaders(token -> !closing && valid(token),this::recordAccess,this::warn,this::wake);
        thread.start();
    }

    public CompletableFuture<Void> stopped() { return stopped; }
    public long epoch() { return epoch.get(); }
    public Stats stats() { return stats; }

    public synchronized boolean read(Key key,long token,BooleanSupplier current,Consumer<Hit> result){return read(key,token,current,()->0,result);}
    public synchronized boolean read(Key key,long token,BooleanSupplier current,java.util.function.IntSupplier priority,Consumer<Hit> result) {
        return !closing && readers.enqueue(key,token,current,hit -> {
            if(hit==null && !closing && valid(token) && current.getAsBoolean())misses.incrementAndGet();
            result.accept(hit);
        },true,priority);
    }

    public synchronized CompletableFuture<TileCacheData> readForBenchmark(Key key,BooleanSupplier current) {
        var result=new CompletableFuture<TileCacheData>();
        if(closing || !readers.enqueue(key,epoch(),() -> current.getAsBoolean() && !result.isDone(),hit -> {
            if(hit==null)result.complete(null);
            else try(hit) { result.complete(hit.data()); }
        },false))result.complete(null);
        return result;
    }
    /** Shared generation dependencies use the normal access/migration path and release decoder leases immediately. */
    public CompletableFuture<TileCacheData> readShared(Key key,BooleanSupplier current) {
        var result=new CompletableFuture<TileCacheData>();
        if(!read(key,epoch(),current,hit->{
            if(hit==null)result.complete(null);
            else try(hit){result.complete(hit.data());}
        }))result.complete(null);
        return result;
    }

    public void write(Key key,long token,TileCacheData data,Double generationMs) {
        if(!valid(token))return;
        long bytes=data.heapBytes();
        if(!reserve(bytes))return;
        var write=new Write(key,token,data,null,null,0,null,generationMs,Instant.now().getEpochSecond(),null,bytes);
        var job=new Job() {
            @Override public void run() {
                if(valid(token))add(write);
                else discard();
            }
            @Override public void discard() { release(write); }
        };
        if(!submit(job))job.discard();
    }

    public synchronized CompletableFuture<Void> resetMetrics() {
        if(closing)return stopped;
        if(metricsReset==null) {
            metricsReset=new CompletableFuture<>();
            wake();
        }
        return metricsReset;
    }

    public CompletableFuture<Void> clear() { return clear(CompletableFuture.completedFuture(null)); }

    public synchronized CompletableFuture<Void> clear(CompletableFuture<Void> prerequisite) {
        if(closing)return CompletableFuture.failedFuture(new IOException("Disk cache is closed"));
        if(clearing!=null)return clearing;
        epoch.incrementAndGet();
        var result=new CompletableFuture<Void>();
        clearPrerequisite=prerequisite;
        clearing=result;
        wake();
        return result;
    }

    private boolean reserve(long bytes) {
        if(pendingWriteCount.incrementAndGet()>256) {
            pendingWriteCount.decrementAndGet();
            return false;
        }
        long used;
        do {
            used=pendingBytes.get();
            if(bytes>settings.get().workers().writeQueueBytes()-used) {
                pendingWriteCount.decrementAndGet();
                return false;
            }
        } while(!pendingBytes.compareAndSet(used,used+bytes));
        return true;
    }

    private void release(Write write) {
        pendingBytes.addAndGet(-write.reserved);
        pendingWriteCount.decrementAndGet();
        if(write.source!=null)protectedMigrations.computeIfPresent(write.key.id(),(id,count) -> count==1?null:count-1);
    }

    private boolean valid(long token) { return token==epoch.get() && clearing==null && settings.get().enabled(); }
    private void wake() { LockSupport.unpark(thread); }
    private synchronized boolean submit(Job job) {
        if(closing || !jobs.offer(job))return false;
        wake();
        return true;
    }

    private void recordAccess(DiskCacheReaders.Access access) {
        if(!valid(access.token()))return;
        Write migration=null;
        byte[] raw=access.migrationBytes();
        if(raw!=null && reserve(raw.length)) {
            protectedMigrations.merge(access.key().id(),1,Integer::sum);
            migration=new Write(access.key(),access.token(),null,raw,access.source(),access.crc(),access.repair(),access.generationMs(),
                access.createdAt(),access.accessedAt(),raw.length);
        }
        accesses.add(new ReadAccess(access.key(),access.token(),access.source(),access.accessedAt(),access.compressedBytes(),migration));
        wake();
    }

    private void drainAccesses() {
        ReadAccess item;
        while((item=accesses.poll())!=null) {
            if(!valid(item.token)) {
                if(item.migration!=null)release(item.migration);
                continue;
            }
            hits++;
            readBytes+=item.compressedBytes;
            var source=databases.get(new DatabaseKey(item.source.dimension(),item.source.profile()));
            if(source!=null && source.revision==item.source.revision())
                source.accesses.merge(item.key.id(),item.accessedAt,Math::max);
            if(item.migration!=null)add(item.migration);
        }
    }

    private void run() {
        try {
            predecessor.join();
            while(!closing || !jobs.isEmpty() || clearing!=null || metricsReset!=null || !writes.isEmpty() || readers.hasPending() || !accesses.isEmpty()) {
                try {
                    var clear=clearing;
                    if(clear!=null) {
                        Exception failure=null;
                        readers.lockFiles();
                        try { clearPrerequisite.join(); deleteAll(); }
                        catch(Exception error) { failure=error; }
                        finally { readers.unlockFiles(); }
                        synchronized(this) { clearing=null; }
                        if(failure==null)clear.complete(null);else clear.completeExceptionally(failure);
                    }
                    var cfg=settings.get();
                    long now=System.nanoTime();
                    var reset=metricsReset;
                    if(reset!=null) {
                        drainAccesses();
                        resetCounters(now);
                        synchronized(this) { metricsReset=null; }
                        reset.complete(null);
                    }
                    if(abandonPending)break;
                    if(nextTrafficSample==0 || now-nextTrafficSample>=0)sampleTraffic(now);
                    boolean changed=!cfg.equals(previousSettings);
                    if(changed) {
                        readers.configure(cfg.workers());
                        DiskCacheReaders.resize(encoders,cfg.workers().write());
                        previousSettings=cfg;
                    }
                    if(cfg.enabled() && !discovered) {
                        try { discover(); }
                        catch(IOException error) { warn("Cannot discover disk cache profiles",error); }
                    }
                    drainAccesses();
                    for(int i=0;i<BATCH;i++) {
                        var job=jobs.poll();
                        if(job==null)break;
                        job.run();
                    }
                    flushWrites(cfg,now);
                    if(now>=nextAccessFlush) {
                        flushAccessTimes(cfg);
                        nextAccessFlush=now+ACCESS_INTERVAL;
                    }
                    if(now>=nextStats || changed) {
                        nextStats=now+5_000_000_000L;
                        if(cfg.enabled())maintain(cfg,now);
                    }
                    if(readers.hasPending())readers.dispatch(sources(cfg.profile()),cfg.profile());
                } catch(Exception | LinkageError error) { warn("Disk cache operation failed",error); }
                if(jobs.isEmpty())LockSupport.parkNanos(this,10_000_000L);
            }
        } finally {
            blockPalette.invalidate();
            readers.close();
            encoders.shutdown();
            discardWrites();
            Job job;
            while((job=jobs.poll())!=null)job.discard();
            ReadAccess access;
            while((access=accesses.poll())!=null)if(access.migration!=null)release(access.migration);
            try { if(!abandonPending)flushAccessTimes(settings.get()); }
            catch(SQLException | IOException error) { warn("Disk access timestamps could not be flushed",error); }
            for(var db:databases.values()) {
                try { checkpoint(db); }
                catch(SQLException error) { warn("Disk cache close failed",error); }
                close(db);
            }
            stopped.complete(null);
        }
    }

    private void sampleTraffic(long now) {
        nextTrafficSample=now+1_000_000_000L;
        var latest=new Traffic(now,hits,readBytes,writtenTiles,writtenBytes,migratedTiles,migratedBytes,
            readers.readTotals(),new Timing(encodeNanos,encodedTiles),new Timing(commitNanos,committedBatches));
        trafficSamples.addLast(latest);
        while(trafficSamples.size()>1 && now-trafficSamples.getFirst().time>30_100_000_000L)
            trafficSamples.removeFirst();
        var first=trafficSamples.getFirst();
        double seconds=(now-first.time)/1_000_000_000.0;
        if(seconds==0)return;
        rates=new Rates(rate(first.reads,latest.reads,first.readBytes,latest.readBytes,seconds),
            rate(first.writes,latest.writes,first.writeBytes,latest.writeBytes,seconds),
            rate(first.migrations,latest.migrations,first.migrationBytes,latest.migrationBytes,seconds),
            latest.read.queue.since(first.read.queue),latest.read.search.since(first.read.search),latest.read.decode.since(first.read.decode),
            latest.encode.since(first.encode),latest.commit.since(first.commit));
    }

    private static Rate rate(long oldTiles,long newTiles,long oldBytes,long newBytes,double seconds) {
        return new Rate((newTiles-oldTiles)/seconds,(newBytes-oldBytes)/seconds);
    }

    private List<DiskCacheReaders.Source> sources(Profile selected) {
        if(readSourcesChanged || !Objects.equals(selected,orderedProfile)) {
            readSources=databases.values().stream()
                .sorted(Comparator.comparing((Database db) -> !db.profile.equals(selected)).thenComparing(db -> db.key.fileName()))
                .map(db -> new DiskCacheReaders.Source(db.key.dimension(),db.profile,db.path,db.revision)).toList();
            orderedProfile=selected;
            readSourcesChanged=false;
        }
        return readSources;
    }

    /** Stop admitting work and discard queued writes; any active transaction finishes on its owner thread. */
    public synchronized void suspend() {abandonPending=true;epoch.incrementAndGet();closing=true;wake();}

    @Override public synchronized void close() { closing=true;wake(); }

    private void warn(String message,Throwable error) {
        if(warnings.getAndIncrement()<8)LOG.warn("FarAway {} ({})",message,directory,error);
    }

    private void discover() throws IOException {
        if(discovered)return;
        if(Files.isSymbolicLink(directory))throw new IOException("Cache directory is a symbolic link");
        if(Files.isDirectory(directory)) {
            removeAbandonedCompactionFiles();
            try(var files=Files.newDirectoryStream(directory,"*.sqlite")) {
                for(var file:files) {
                    var key=DatabaseKey.parse(file.getFileName().toString());
                    if(key!=null)database(key,false);
                }
            }
        }
        discovered=true;
    }

    private void removeAbandonedCompactionFiles() throws IOException {
        try(var files=Files.newDirectoryStream(directory,".lod-*.tmp*")) {
            for(var file:files) {
                String name=file.getFileName().toString();
                if(name.matches("\\.lod-(stage|compact)-[0-9]+\\.tmp(?:-(?:wal|shm|journal))?"))Files.deleteIfExists(file);
            }
        }
    }

    private Database database(DatabaseKey key,boolean create) {
        var db=databases.get(key);
        if(db!=null || failedProfiles.contains(key))return db;
        Path path=directory.resolve(key.fileName());
        if(!create && !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return null;
        try {
            if(Files.isSymbolicLink(directory) || Files.isSymbolicLink(path))throw new IOException("Cache path is a symbolic link");
            if(create)Files.createDirectories(directory);
            db=open(path,key,create,true);
            databases.put(key,db);
            readSourcesChanged=true;
            return db;
        } catch(Exception | LinkageError error) {
            failedProfiles.add(key);
            warn("Cannot open "+key.fileName(),error);
            return null;
        }
    }

    private static Database open(Path path,DatabaseKey key,boolean create,boolean wal) throws SQLException {
        var profile=key.profile();
        var connection=new org.sqlite.JDBC().connect("jdbc:sqlite:"+path,new Properties());
        try(var statement=connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=250");
            statement.execute("PRAGMA foreign_keys=ON");
            if(create) {
                statement.execute("CREATE TABLE IF NOT EXISTS cache_meta (id INTEGER PRIMARY KEY CHECK(id=1),schema_version INTEGER NOT NULL,codec TEXT NOT NULL,level INTEGER NOT NULL,dimension TEXT NOT NULL)");
                try(var insert=connection.prepareStatement("INSERT OR IGNORE INTO cache_meta VALUES(1,?,?,?,?)")) {
                    insert.setInt(1,DB_SCHEMA);insert.setString(2,profile.codec().name());insert.setInt(3,profile.level());insert.setString(4,key.dimension());insert.executeUpdate();
                }
                statement.execute("CREATE TABLE IF NOT EXISTS tiles (id TEXT PRIMARY KEY,lod_level INTEGER NOT NULL,created_at INTEGER NOT NULL,last_access INTEGER,generation_ms REAL,compressed_size INTEGER NOT NULL,raw_size INTEGER NOT NULL,crc INTEGER NOT NULL,payload BLOB NOT NULL) WITHOUT ROWID");
            }
            try(var row=statement.executeQuery("SELECT schema_version,codec,level,dimension FROM cache_meta WHERE id=1")) {
                if(!row.next() || row.getInt(1)>DB_SCHEMA || !row.getString(2).equals(profile.codec().name()) || row.getInt(3)!=profile.level() || !key.dimension().equals(row.getString(4)))
                    throw new SQLException("Cache profile metadata mismatch");
            }
            migrate(connection);
            if(wal) {
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA synchronous=NORMAL");
            }
            return new Database(key,path,connection);
        } catch(SQLException | RuntimeException failure) {
            connection.close();
            throw failure;
        }
    }

    static Connection openBenchmarkDatabase(Path path,Profile profile) throws SQLException {
        return open(path,new DatabaseKey("minecraft:overworld",profile),true,true).connection;
    }

    private static void migrate(Connection connection) throws SQLException {
        var columns=new HashSet<String>();
        try(var statement=connection.createStatement();var rows=statement.executeQuery("PRAGMA table_info(tiles)")) {
            while(rows.next())columns.add(rows.getString("name"));
        }
        if(!columns.containsAll(List.of("id","lod_level","compressed_size","raw_size","crc","payload")))
            throw new SQLException("Incompatible cache tile format");
        connection.setAutoCommit(false);
        try(var statement=connection.createStatement()) {
            if(!columns.contains("generation_ms"))statement.execute("ALTER TABLE tiles ADD COLUMN generation_ms REAL");
            if(!columns.contains("last_access"))statement.execute("ALTER TABLE tiles ADD COLUMN last_access INTEGER");
            if(!columns.contains("created_at"))statement.execute("ALTER TABLE tiles ADD COLUMN created_at INTEGER NOT NULL DEFAULT 0");
            statement.execute("CREATE TABLE IF NOT EXISTS tile_access (id TEXT PRIMARY KEY REFERENCES tiles(id) ON DELETE CASCADE,last_access INTEGER NOT NULL) WITHOUT ROWID");
            statement.execute("UPDATE cache_meta SET schema_version="+DB_SCHEMA+" WHERE id=1 AND schema_version<>"+DB_SCHEMA);
            connection.commit();
        } catch(SQLException failure) {
            connection.rollback();
            throw failure;
        } finally { connection.setAutoCommit(true); }
    }

    static byte[] compress(Profile profile,byte[] raw) {
        return switch(profile.codec()) {
            case NONE -> raw;
            case LZ4 -> (profile.level()==0?LZ4Factory.fastestInstance().fastCompressor()
                :LZ4Factory.fastestInstance().highCompressor(profile.level())).compress(raw);
            case ZSTD -> Zstd.compress(raw,profile.level());
        };
    }

    static byte[] decompress(Profile profile,byte[] bytes,int length) throws IOException {
        var raw=switch(profile.codec()) {
            case NONE -> bytes;
            case LZ4 -> LZ4Factory.fastestInstance().safeDecompressor().decompress(bytes,length);
            case ZSTD -> Zstd.decompress(bytes,length);
        };
        if(raw.length!=length)throw new IOException("Tile decompressed length mismatch");
        return raw;
    }

    static long crc(byte[] data) { var crc=new CRC32();crc.update(data);return crc.getValue(); }

    private void add(Write write) {
        if(writes.isEmpty())firstWrite=System.nanoTime();
        var profile=settings.get().profile();
        writes.addLast(new PendingWrite(write,profile,encode(write,profile)));
    }

    private CompletableFuture<Encoded> encode(Write write,Profile profile) {
        return CompletableFuture.supplyAsync(() -> {
            if(!valid(write.token))return null;
            long start=System.nanoTime();
            try {
                byte[] raw=write.raw!=null?write.raw:write.data.encode();
                var encoded=new Encoded(write,compress(profile,raw),raw.length,crc(raw));
                if(valid(write.token)) {
                    encodeNanos.add(System.nanoTime()-start);
                    encodedTiles.increment();
                }
                return encoded;
            } catch(IOException | RuntimeException | LinkageError error) {
                warn("Cannot encode tile "+write.key.id(),error);
                return null;
            }
        },encoders).handle((result,error) -> {
            if(error!=null)warn("Cache write worker failed",error);
            wake();
            return result;
        });
    }

    private void discardWrites() {
        for(var pending:writes)pending.result.whenComplete((ignored,error) -> release(pending.write));
        writes.clear();
    }

    private void flushWrites(DiskCacheSettings cfg,long now) throws IOException,SQLException {
        if(writes.isEmpty())return;
        if(!cfg.enabled() || clearing!=null || writeRetryAt!=0 && now-writeRetryAt<0) {
            discardWrites();
            return;
        }
        if(!closing && writes.size()<BATCH && now-firstWrite<WRITE_INTERVAL)return;
        var encoded=new ArrayList<Encoded>();
        var completed=new ArrayList<PendingWrite>();
        while(completed.size()<BATCH && !writes.isEmpty()) {
            var next=writes.getFirst();
            if(!next.result.isDone())break;
            if(valid(next.write.token) && !next.profile.equals(cfg.profile())) {
                writes.removeFirst();
                writes.addFirst(new PendingWrite(next.write,cfg.profile(),encode(next.write,cfg.profile())));
                break;
            }
            writes.removeFirst();
            completed.add(next);
            var row=next.result.join();
            if(row!=null && valid(row.write.token))encoded.add(row);
        }
        if(completed.isEmpty())return;
        firstWrite=writes.isEmpty()?0:now;
        try {
            long limit=cfg.limitBytes(),batchBudget=Math.max(64*1024,limit/4);
            for(int start=0;start<encoded.size() && clearing==null;) {
                long estimate=encoded.get(start).estimatedBytes();
                if(estimate>limit) { start++;continue; }
                int end=start+1;
                while(end<encoded.size() && encoded.get(end).write.key.dimension().equals(encoded.get(start).write.key.dimension())
                    && estimate+encoded.get(end).estimatedBytes()<=batchBudget)
                    estimate+=encoded.get(end++).estimatedBytes();
                var batch=encoded.subList(start,end);
                var protectedKeys=new HashSet<>(protectedMigrations.keySet());
                for(var row:batch)protectedKeys.add(row.write.key.id());
                if(!persistBatch(cfg,batch,estimate,protectedKeys) && writeRetryAt!=0 && System.nanoTime()-writeRetryAt<0)return;
                start=end;
            }
        } finally {
            for(var pending:completed)release(pending.write);
        }
    }

    private boolean persistBatch(DiskCacheSettings cfg,List<Encoded> batch,long estimate,Set<String> protectedRows)
        throws IOException,SQLException {
        var key=new DatabaseKey(batch.getFirst().write.key.dimension(),cfg.profile());
        long limit=cfg.limitBytes();
        if(limit==Long.MAX_VALUE && freeDisk()<DISK_RESERVE+estimate*2) {
            writeRetryAt=System.nanoTime()+5_000_000_000L;
            return false;
        }
        // A quota reduction is handled after the current batch releases its sources.
        if(limit!=Long.MAX_VALUE && physicalBytes()>limit)return false;
        if(!databases.containsKey(key) && limit!=Long.MAX_VALUE && limit-physicalBytes()<64*1024) {
            long start=System.nanoTime(),now=Instant.now().getEpochSecond();
            var old=evictOldProfiles(null,cfg,64*1024,protectedRows,now);
            if(old.tiles>0)recordCleanup(start,now,old.tiles,old.pages);
            if(limit-physicalBytes()<64*1024 && !databases.isEmpty())shrinkForWrite(cfg,protectedRows);
            if(limit-physicalBytes()<64*1024)return false;
        }
        var active=database(key,true);
        if(active==null)return false;
        configurePageLimit(active,limit);
        try { commitMeasured(active,batch); }
        catch(SQLException failure) {
            if(!isFull(failure))throw failure;
            if(limit==Long.MAX_VALUE) { writeRetryAt=System.nanoTime()+5_000_000_000L;return false; }
            if(databases.values().stream().anyMatch(db -> !db.key.equals(key) && db.profile.equals(cfg.profile()))) {
                shrinkForWrite(cfg,protectedRows);
                active=database(key,true);
                if(active==null)return false;
            } else makeRoom(active,cfg,estimate,protectedRows);
            configurePageLimit(active,limit);
            try { commitMeasured(active,batch); }
            catch(SQLException retry) { if(!isFull(retry))throw retry;return false; }
        }
        // Commit the new copy before freeing any pages in an old profile.
        var migrated=new HashMap<Database,List<Write>>();
        for(var row:batch) if(row.write.source!=null && !row.write.source.profile().equals(active.profile) && valid(row.write.token)) {
            var source=databases.get(new DatabaseKey(row.write.source.dimension(),row.write.source.profile()));
            if(source!=null && source.revision==row.write.source.revision())
                migrated.computeIfAbsent(source,ignored -> new ArrayList<>()).add(row.write);
        }
        for(var source:migrated.entrySet())deleteMigrated(source.getKey(),source.getValue());
        removeEmptyOldProfiles(cfg.profile());
        return true;
    }

    private void commitMeasured(Database active,List<Encoded> batch) throws SQLException {
        long start=System.nanoTime();
        commit(active,batch);
        commitNanos.add(System.nanoTime()-start);
        committedBatches.increment();
        for(var row:batch) {
            if(row.write.source!=null && !row.write.source.profile().equals(active.profile)) {
                migratedTiles++;
                lastMigrationNanos=System.nanoTime();
                migratedBytes+=row.payload.length;
            } else {
                writtenTiles++;
                writtenBytes+=row.payload.length;
            }
        }
    }

    private static boolean isFull(SQLException failure) { return (failure.getErrorCode()&255)==13; }

    private static void commit(Database active,List<Encoded> batch) throws SQLException {
        var connection=active.connection;
        // The new WAL commit must survive power loss before deleting another file's row.
        boolean durable=batch.stream().anyMatch(row -> row.write.source!=null && !row.write.source.profile().equals(active.profile));
        if(durable)execute(connection,"PRAGMA synchronous=FULL");
        try {
            transaction(connection,() -> {
                String insert="INSERT INTO tiles("+ROW_COLUMNS+") VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET ";
                String metadata="generation_ms=COALESCE(tiles.generation_ms,excluded.generation_ms),"
                    +" last_access=CASE WHEN excluded.last_access IS NULL THEN tiles.last_access ELSE max(COALESCE(tiles.last_access,0),excluded.last_access) END";
                try(var generated=connection.prepareStatement(insert+"payload=excluded.payload,raw_size=excluded.raw_size,"
                        +"crc=excluded.crc,compressed_size=excluded.compressed_size,"+metadata);
                    var migrated=connection.prepareStatement(insert+metadata);
                    var existing=connection.prepareStatement("SELECT crc FROM tiles WHERE id=?")) {
                    for(var encoded:batch) {
                        var w=encoded.write;
                        boolean replace=w.source==null;
                        if(w.repair!=null && w.repair.profile().equals(active.profile)) {
                            existing.setString(1,w.key.id());
                            try(var current=existing.executeQuery()) {
                                replace=current.next() && current.getLong(1)==w.repair.crc();
                            }
                        }
                        var statement=replace?generated:migrated;
                        statement.setString(1,w.key.id());statement.setInt(2,w.key.lod());statement.setLong(3,w.createdAt);
                        if(w.access==null)statement.setNull(4,Types.INTEGER);else statement.setLong(4,w.access);
                        if(w.generationMs==null)statement.setNull(5,Types.REAL);else statement.setDouble(5,w.generationMs);
                        statement.setInt(6,encoded.payload.length);statement.setInt(7,encoded.rawLength);
                        statement.setLong(8,encoded.crc);statement.setBytes(9,encoded.payload);
                        statement.addBatch();
                    }
                    migrated.executeBatch();
                    generated.executeBatch();
                }
                return null;
            });
        } finally {
            if(durable)execute(connection,"PRAGMA synchronous=NORMAL");
        }
    }

    static void execute(Connection connection,String sql) throws SQLException {
        try(var statement=connection.createStatement()) { statement.execute(sql); }
    }

    @FunctionalInterface
    interface SqlWork<T> { T run() throws SQLException; }

    static <T> T transaction(Connection connection,SqlWork<T> work) throws SQLException {
        execute(connection,"BEGIN IMMEDIATE");
        try {
            T result=work.run();
            execute(connection,"COMMIT");
            return result;
        } catch(SQLException | RuntimeException failure) {
            // SQLITE_FULL can automatically roll back before JDBC reports the error.
            try { execute(connection,"ROLLBACK"); }
            catch(SQLException alreadyRolledBack) { failure.addSuppressed(alreadyRolledBack); }
            throw failure;
        }
    }

    private void flushAccessTimes(DiskCacheSettings cfg) throws SQLException,IOException {
        for(var db:databases.values()) {
            if(db.accesses.isEmpty())continue;
            configurePageLimit(db,cfg.limitBytes());
            try { flushAccess(db); }
            catch(SQLException failure) {
                // Reads can continue when the metadata table cannot grow within the quota.
                if(!isFull(failure))throw failure;
            }
        }
    }

    private void flushAccess(Database db) throws SQLException {
        if(db.accesses.isEmpty())return;
        transaction(db.connection,() -> {
            // Keeping access times outside the BLOB table avoids rewriting overflow pages on every read.
            String sql="INSERT INTO tile_access(id,last_access) SELECT id,? FROM tiles WHERE id=?"
                +" ON CONFLICT(id) DO UPDATE SET last_access=max(tile_access.last_access,excluded.last_access)";
            try(var update=db.connection.prepareStatement(sql)) {
                for(var access:db.accesses.entrySet()) {
                    update.setLong(1,access.getValue());update.setString(2,access.getKey());update.addBatch();
                }
                update.executeBatch();
            }
            return null;
        });
        db.accesses.clear();
    }

    private record DiskSpace(long quotaBytes,long databaseBytes,long walBytes,long shmBytes) {}

    private long physicalBytes() throws SQLException,IOException { return diskSpace(false).quotaBytes; }

    private DiskSpace diskSpace(boolean includeSidecars) throws SQLException,IOException {
        long quotaBytes=0,databaseBytes=0,walBytes=0,shmBytes=0;
        if(Files.isDirectory(directory))try(var files=Files.newDirectoryStream(directory,"*.sqlite")) {
            for(var path:files) {
                var key=DatabaseKey.parse(path.getFileName().toString());
                if(key==null || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))continue;
                long size=Files.size(path);
                var db=databases.get(key);
                databaseBytes+=size;
                quotaBytes+=db==null?size:Math.max(size,db.pragma("page_count")*db.pageSize);
                if(includeSidecars) {
                    walBytes+=sidecarBytes(path,"-wal");
                    shmBytes+=sidecarBytes(path,"-shm");
                }
            }
        }
        return new DiskSpace(quotaBytes,databaseBytes,walBytes,shmBytes);
    }

    private static long sidecarBytes(Path path,String suffix) throws IOException {
        var file=sidecar(path,suffix);
        try { return Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)?Files.size(file):0; }
        catch(NoSuchFileException missing) { return 0; }
    }

    private boolean hasRoom(Database active,long limit,long bytes) throws SQLException,IOException {
        return Math.max(0,limit-physicalBytes())+active.pragma("freelist_count")*active.pageSize>=bytes;
    }

    private void configurePageLimit(Database active,long limit) throws SQLException,IOException {
        long pages=active.pragma("page_count");
        long allowed=limit==Long.MAX_VALUE?4_294_967_294L:Math.max(pages,pages+(limit-physicalBytes())/active.pageSize);
        active.pragma("max_page_count="+allowed);
    }

    private void makeRoom(Database active,DiskCacheSettings cfg,long needed,Set<String> protectedRows) throws SQLException,IOException {
        long start=System.nanoTime(),now=Instant.now().getEpochSecond(),removed=0,freed=0;
        long target=Math.min(cfg.limitBytes()/10,512*MIB);
        var old=evictOldProfiles(active,cfg,needed,protectedRows,now);
        removed+=old.tiles;
        freed+=old.pages;
        if(!hasRoom(active,cfg.limitBytes(),needed)
            && databases.values().stream().noneMatch(db -> !db.profile.equals(cfg.profile()))) {
            long before=active.pragma("freelist_count");
            var ranked=candidates(List.of(active),cfg.eviction(),now,protectedRows);
            for(int i=0;i<ranked.size();i+=BATCH) {
                removed+=deleteCandidates(active,ranked.subList(i,Math.min(i+BATCH,ranked.size())));
                long reusable=active.pragma("freelist_count")-before;
                if(reusable*active.pageSize>=target && hasRoom(active,cfg.limitBytes(),needed))break;
            }
            freed+=Math.max(0,active.pragma("freelist_count")-before);
        }
        if(removed>0)recordCleanup(start,now,removed,freed);
    }

    private record Evicted(long tiles,long pages) {}

    private Evicted evictOldProfiles(Database active,DiskCacheSettings cfg,long needed,Set<String> protectedRows,long now)
        throws SQLException,IOException {
        long removed=0,freed=0;
        var older=databases.values().stream().filter(db -> !db.profile.equals(cfg.profile())).toList();
        for(var db:older)if(db.empty())remove(db);
        var candidates=candidates(databases.values().stream().filter(db -> !db.profile.equals(cfg.profile())).toList(),cfg.eviction(),now,protectedRows);
        long available=Math.max(0,cfg.limitBytes()-physicalBytes())
            +(active==null?0:active.pragma("freelist_count")*active.pageSize);
        for(int i=0;i<candidates.size() && available<needed;) {
            var batch=takeBatch(candidates,i);
            var db=batch.getFirst().db;
            i+=batch.size();
            long before=db.pragma("freelist_count");
            removed+=deleteCandidates(db,batch);
            freed+=Math.max(0,db.pragma("freelist_count")-before);
            if(db.empty()) {
                remove(db);
                available=Math.max(0,cfg.limitBytes()-physicalBytes())
                    +(active==null?0:active.pragma("freelist_count")*active.pageSize);
            }
        }
        return new Evicted(removed,freed);
    }

    private static List<Candidate> takeBatch(List<Candidate> ranked,int index) {
        var db=ranked.get(index).db;
        int end=index+1;
        while(end<ranked.size() && end-index<BATCH && ranked.get(end).db==db)end++;
        return ranked.subList(index,end);
    }

    private static List<Candidate> candidates(Collection<Database> sources,DiskCacheSettings.Eviction policy,long now,
                                              Set<String> protectedRows) throws SQLException {
        var result=new ArrayList<Candidate>();
        for(var db:sources) try(var statement=db.connection.createStatement();
            var rows=statement.executeQuery("SELECT t.id,max(COALESCE(t.last_access,t.created_at,0),COALESCE(a.last_access,0)),t.generation_ms,t.lod_level,t.compressed_size"
                +" FROM tiles t LEFT JOIN tile_access a ON a.id=t.id")) {
            while(rows.next()) {
                String id=rows.getString(1);
                if(protectedRows.contains(id))continue;
                long accessed=db.accesses.getOrDefault(id,rows.getLong(2));
                double generation=rows.getDouble(3);
                int size=rows.getInt(5);
                double score=policy.score(now,accessed,generation,rows.getInt(4),size);
                result.add(new Candidate(db,id,accessed,score,size));
            }
        }
        result.sort(Comparator.comparingDouble(Candidate::score).thenComparingLong(Candidate::access)
            .thenComparing(Candidate::id).thenComparing(row -> row.db.key.fileName()));
        return result;
    }

    private static int deleteCandidates(Database db,List<Candidate> rows) throws SQLException {
        return deleteRows(db,rows.stream().map(Candidate::id).toList());
    }

    private static int deleteRows(Database db,List<String> keys) throws SQLException {
        int deleted=transaction(db.connection,() -> {
            try(var delete=db.connection.prepareStatement("DELETE FROM tiles WHERE id=?")) {
                int count=0;
                for(var key:keys) { delete.setString(1,key);count+=delete.executeUpdate(); }
                return count;
            }
        });
        for(var key:keys)db.accesses.remove(key);
        return deleted;
    }

    private static void deleteMigrated(Database db,List<Write> rows) throws SQLException {
        var removed=transaction(db.connection,() -> {
            var deleted=new ArrayList<String>();
            try(var delete=db.connection.prepareStatement("DELETE FROM tiles WHERE id=? AND crc=?")) {
                for(var row:rows) {
                    String id=row.key.id();
                    delete.setString(1,id);
                    delete.setLong(2,row.sourceCrc);
                    if(delete.executeUpdate()>0)deleted.add(id);
                }
            }
            return deleted;
        });
        for(var id:removed)db.accesses.remove(id);
    }

    private void maintain(DiskCacheSettings cfg,long now) throws IOException,SQLException {
        long limit=cfg.limitBytes();
        if(configuredLimit!=limit) { configuredLimit=limit;nextShrink=0; }
        if(limit!=Long.MAX_VALUE && writes.isEmpty() && now>=nextShrink && physicalBytes()>limit) {
            nextShrink=now+30_000_000_000L;
            readers.lockFiles();
            try { shrink(cfg); }
            finally { readers.unlockFiles(); }
        }
        long pages=0,free=0,reusableBytes=0,tiles=0;
        long[] byLod=new long[19];
        for(var db:databases.values()) {
            pages+=db.pragma("page_count");
            long freePages=db.pragma("freelist_count");
            free+=freePages;
            reusableBytes+=freePages*db.pageSize;
            if(now>=db.nextHistogram) {
                Arrays.fill(db.histogram,0);
                try(var s=db.connection.createStatement();var rows=s.executeQuery("SELECT lod_level,count(*) FROM tiles GROUP BY lod_level")) {
                    while(rows.next()) { int lod=rows.getInt(1);if(lod>=0 && lod<19)db.histogram[lod]=rows.getLong(2); }
                }
                db.nextHistogram=now+ACCESS_INTERVAL;
            }
            for(int lod=0;lod<19;lod++) { byLod[lod]+=db.histogram[lod];tiles+=db.histogram[lod]; }
        }
        var space=diskSpace(true);
        stats=new Stats(space.quotaBytes,limit,pages,free,databases.values().stream().findFirst().map(db -> db.pageSize).orElse(4096L),
            space.walBytes,freeDisk(),tiles,byLod,hits,misses.get(),lastEvicted,lastFreedPages,lastCleanup,lastCleanupMs,
            space.databaseBytes,space.shmBytes,reusableBytes,cfg.detailsHud()?totalDiskBytes():space.databaseBytes+space.walBytes+space.shmBytes);
    }

    private long totalDiskBytes() throws IOException {
        if(!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS))return 0;
        long[] size={0};
        Files.walkFileTree(directory,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file,java.nio.file.attribute.BasicFileAttributes attributes) {
                if(attributes.isRegularFile())size[0]+=attributes.size();
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file,IOException failure) throws IOException {
                if(failure instanceof NoSuchFileException)return FileVisitResult.CONTINUE;
                throw failure;
            }
        });
        return size[0];
    }

    private void shrinkForWrite(DiskCacheSettings cfg,Set<String> protectedRows) throws SQLException,IOException {
        readers.lockFiles();
        try { shrink(cfg,protectedRows); }
        finally { readers.unlockFiles(); }
    }

    private void shrink(DiskCacheSettings cfg) throws SQLException,IOException {
        shrink(cfg,protectedMigrations.keySet());
    }

    private void shrink(DiskCacheSettings cfg,Set<String> protectedRows) throws SQLException,IOException {
        long start=System.nanoTime(),now=Instant.now().getEpochSecond(),target=cfg.limitBytes()-cfg.limitBytes()/10;
        long allBytes=physicalBytes(),knownBytes=0;
        for(var db:databases.values()) {
            checkpoint(db);
            knownBytes+=Files.size(db.path);
        }
        long availableTarget=target-(allBytes-knownBytes);
        if(availableTarget<3*4096)return;
        if(freeDisk()-knownBytes<availableTarget+MIB)
            throw new IOException("Insufficient temporary space for cache compaction");

        var staged=new ArrayList<Staged>();
        try {
            for(var db:databases.values())staged.add(stage(db));
            var copies=staged.stream().map(Staged::copy).toList();
            var ranked=candidates(copies,cfg.eviction(),now,protectedRows);
            ranked.sort(Comparator.comparing(c -> c.db.profile.equals(cfg.profile())));
            long deleted=0;
            int next=0;
            while(true) {
                long estimated=estimatedCompactedBytes(staged,cfg.profile());
                if(estimated<=availableTarget || next==ranked.size()) {
                    long total=0;
                    for(var item:staged)total+=prepareReplacement(item,cfg.profile());
                    if(total<=availableTarget)break;
                    if(next==ranked.size())throw new IOException("Compacted cache cannot meet the capacity");
                }
                var db=ranked.get(next).db;
                int end=next+1;
                long excess=Math.max(1,estimated-availableTarget),batchBytes=Math.max(db.pageSize,ranked.get(next).bytes);
                while(end<ranked.size() && end-next<BATCH && ranked.get(end).db==db
                    && batchBytes+Math.max(db.pageSize,ranked.get(end).bytes)<=excess) {
                    batchBytes+=Math.max(db.pageSize,ranked.get(end).bytes);
                    end++;
                }
                deleted+=deleteCandidates(db,ranked.subList(next,end));
                next=end;
            }
            // Every replacement is verified before any original file is changed.
            for(var item:staged)if(Files.exists(item.replacement))replace(item);
            for(var item:staged)if(databases.get(item.original.key)==item.original)remove(item.original);
            long reclaimed=Math.max(0,allBytes-physicalBytes());
            recordCleanup(start,now,deleted,reclaimed/4096);
        } finally {
            for(var item:staged) {
                close(item.copy);
                deleteProfile(item.staging);
                deleteProfile(item.replacement);
            }
        }
    }

    private Staged stage(Database original) throws IOException,SQLException {
        var staging=Files.createTempFile(directory,".lod-stage-",".tmp");
        var replacement=Files.createTempFile(directory,".lod-compact-",".tmp");
        Database copy=null;
        try {
            Files.copy(original.path,staging,StandardCopyOption.REPLACE_EXISTING);
            Files.delete(replacement);
            copy=open(staging,original.key,false,false);
            execute(copy.connection,"PRAGMA journal_mode=DELETE");
            execute(copy.connection,"PRAGMA synchronous=OFF");
            copy.accesses.putAll(original.accesses);
            flushAccess(copy);
            return new Staged(original,copy,staging,replacement);
        } catch(IOException | SQLException | RuntimeException failure) {
            if(copy!=null)close(copy);
            deleteProfile(staging);
            deleteProfile(replacement);
            throw failure;
        }
    }

    private static long estimatedCompactedBytes(List<Staged> staged,Profile active) throws SQLException {
        long size=0;
        for(var item:staged) {
            var db=item.copy;
            if(db.profile.equals(active) || !db.empty())
                size+=(db.pragma("page_count")-db.pragma("freelist_count"))*db.pageSize;
        }
        return size;
    }

    private static long prepareReplacement(Staged item,Profile active) throws IOException,SQLException {
        Files.deleteIfExists(item.replacement);
        if(!item.copy.profile.equals(active) && item.copy.empty())return 0;
        try(var vacuum=item.copy.connection.prepareStatement("VACUUM INTO ?")) {
            vacuum.setString(1,item.replacement.toString());vacuum.execute();
        }
        try(var verified=open(item.replacement,item.original.key,false,false);var statement=verified.connection.createStatement();
            var row=statement.executeQuery("PRAGMA quick_check")) {
            if(!row.next() || !"ok".equals(row.getString(1)))throw new SQLException("Compacted cache failed quick_check");
        }
        try(var file=java.nio.channels.FileChannel.open(item.replacement,StandardOpenOption.WRITE)) { file.force(true); }
        return Files.size(item.replacement);
    }

    private void replace(Staged item) throws IOException,SQLException {
        var original=item.original;
        original.close();
        databases.remove(original.key);
        try {
            Files.move(item.replacement,original.path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally {
            databases.put(original.key,open(original.path,original.key,false,true));
            readSourcesChanged=true;
        }
    }

    private record Staged(Database original,Database copy,Path staging,Path replacement) {}

    private void recordCleanup(long start,long now,long removed,long pages) {
        lastEvicted=removed;lastFreedPages=pages;lastCleanup=now;lastCleanupMs=(System.nanoTime()-start)/1_000_000;
        LOG.info("FarAway disk cache cleanup: tiles={} reusablePages={} ms={}",removed,pages,lastCleanupMs);
    }

    private void removeEmptyOldProfiles(Profile active) throws SQLException,IOException {
        for(var db:new ArrayList<>(databases.values()))if(!db.profile.equals(active) && db.empty())remove(db);
    }
    private void remove(Database db) throws SQLException,IOException {
        readers.lockFiles();
        try {
            checkpoint(db);
            db.close();
            databases.remove(db.key);
            readSourcesChanged=true;
            deleteProfile(db.path);
        } finally { readers.unlockFiles(); }
    }
    private static void checkpoint(Database db) throws SQLException {
        try(var s=db.connection.createStatement();var row=s.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            if(row.next() && row.getInt(1)!=0)throw new SQLException("Cache WAL checkpoint was busy");
        }
    }
    private static Path sidecar(Path path,String suffix) { return path.resolveSibling(path.getFileName()+suffix); }
    private static void deleteProfile(Path path) throws IOException {
        Files.deleteIfExists(path);
        Files.deleteIfExists(sidecar(path,"-wal"));
        Files.deleteIfExists(sidecar(path,"-shm"));
        Files.deleteIfExists(sidecar(path,"-journal"));
    }
    private void deleteAll() throws IOException,SQLException {
        blockPalette.invalidate();blockPalette=new BlockPalette(directory.resolve("block-palette.dat"));
        discardWrites();
        if(Files.isSymbolicLink(directory))throw new IOException("Cache directory is a symbolic link");
        for(var db:databases.values())db.close();
        databases.clear();failedProfiles.clear();discovered=false;readSourcesChanged=true;
        if(Files.exists(directory,LinkOption.NOFOLLOW_LINKS)) {
            Path root=directory.getParent().toRealPath().resolve(directory.getFileName());
            if(!directory.toRealPath().equals(root))throw new IOException("Cache directory resolves outside the save");
            Files.walkFileTree(directory,new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path folder,java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    if(folder.toRealPath().equals(root.resolve(directory.relativize(folder))))return FileVisitResult.CONTINUE;
                    Files.delete(folder);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                @Override public FileVisitResult visitFile(Path file,java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path folder,IOException error) throws IOException {
                    if(error!=null)throw error;
                    Files.delete(folder);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        resetCounters(System.nanoTime());
        rebuildNanos.reset();rebuilt.reset();uploadNanos.reset();uploaded.reset();
        lastEvicted=lastFreedPages=lastCleanup=lastCleanupMs=writeRetryAt=0;
        stats=new Stats(0,settings.get().limitBytes(),0,0,4096,0,freeDisk(),0,new long[19],0,0,0,0,0,0,0,0,0,0);
    }
    private void resetCounters(long now) {
        hits=0;
        misses.set(0);
        trafficSamples.clear();
        readBytes=writtenTiles=writtenBytes=migratedTiles=migratedBytes=lastMigrationNanos=0;
        rates=IDLE_RATES;
        readers.resetTimingMetrics();
        sampleTraffic(now);
    }

    private long freeDisk() throws IOException {
        return Files.getFileStore(Files.exists(directory)?directory:directory.getParent()).getUsableSpace();
    }
    private void close(Database db) {
        try { db.close(); } catch(SQLException error) { warn("Cannot close "+db.path,error); }
    }

    private interface Job extends Runnable { void discard(); }
    private record ReadAccess(Key key,long token,DiskCacheReaders.Source source,long accessedAt,int compressedBytes,Write migration) {}
    private record PendingWrite(Write write,Profile profile,CompletableFuture<Encoded> result) {}
    private record Write(Key key,long token,TileCacheData data,byte[] raw,DiskCacheReaders.Source source,long sourceCrc,DiskCacheReaders.Repair repair,
                         Double generationMs,long createdAt,Long access,long reserved) {}
    private record Encoded(Write write,byte[] payload,int rawLength,long crc) {
        long estimatedBytes() { return payload.length+8192L; }
    }
    private record Candidate(Database db,String id,long access,double score,int bytes) {}
    private static final class Database implements AutoCloseable {
        final DatabaseKey key;
        final Profile profile;
        final Path path;
        final long revision=DATABASE_REVISIONS.incrementAndGet();
        final Connection connection;
        final Map<String,Long> accesses=new HashMap<>();
        final long pageSize;
        final long[] histogram=new long[19];
        long nextHistogram;
        Database(DatabaseKey key,Path path,Connection connection) throws SQLException {
            this.key=key;this.profile=key.profile();this.path=path;this.connection=connection;
            pageSize=pragma("page_size");
        }
        long pragma(String expression) throws SQLException {
            try(var s=connection.createStatement();var row=s.executeQuery("PRAGMA "+expression)) {
                if(!row.next())throw new SQLException("Missing SQLite pragma result: "+expression);
                return row.getLong(1);
            }
        }
        boolean empty() throws SQLException {
            try(var s=connection.createStatement();var row=s.executeQuery("SELECT 1 FROM tiles LIMIT 1")) {
                return !row.next();
            }
        }
        @Override public void close() throws SQLException { connection.close(); }
    }
}
