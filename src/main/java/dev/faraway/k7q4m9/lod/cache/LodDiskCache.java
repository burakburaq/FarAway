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
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import net.jpountz.lz4.LZ4Factory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A single I/O owner per local save. All SQLite connections stay on its worker. */
public final class LodDiskCache implements AutoCloseable {
    private static final Logger LOG=LoggerFactory.getLogger("FarAway");
    private static final long MIB=DiskCacheSettings.MIB;
    private static final long DISK_RESERVE=10*1024*MIB;
    private static final long WRITE_BYTES=64*MIB;
    private static final int BATCH=32;
    private static final long WRITE_INTERVAL=250_000_000L;
    private static final long ACCESS_INTERVAL=60_000_000_000L;
    private static final int DB_SCHEMA=1;
    private static final String ROW_COLUMNS="id,lod_level,created_at,last_access,generation_ms,compressed_size,raw_size,crc,payload";

    public record Key(String scope,TileKey tile) {
        String id() { return scope+"/"+tile.x()+"/"+tile.z()+"/"+tile.spacing()+"/"+tile.sizeSpacing(); }
        int lod() { return Integer.numberOfTrailingZeros(tile.spacing()); }
    }
    public record Hit(TileCacheData data,Double generationMs) {}
    public record Stats(long physicalBytes,long limitBytes,long pages,long freePages,long pageSize,long walBytes,
                        long diskFree,long tiles,long[] byLod,long hits,long misses,long lastEvicted,long lastFreedPages,
                        long lastCleanupEpochSeconds,long lastCleanupMs) {
        @Override public long[] byLod() { return byLod.clone(); }
    }

    private final Path directory;
    private final Supplier<DiskCacheSettings> settings;
    private final ArrayBlockingQueue<Job> jobs=new ArrayBlockingQueue<>(256);
    private final AtomicLong epoch=new AtomicLong(),pendingBytes=new AtomicLong();
    private final Map<Profile,Database> databases=new LinkedHashMap<>();
    private final Set<Profile> failedProfiles=new HashSet<>();
    private final List<Write> writes=new ArrayList<>();
    private final Thread thread;
    private final CompletableFuture<Void> predecessor;
    private final CompletableFuture<Void> stopped=new CompletableFuture<>();
    private volatile boolean closing;
    private volatile CompletableFuture<Void> clearing;
    private volatile Stats stats=new Stats(0,0,0,0,4096,0,0,0,new long[19],0,0,0,0,0,0);
    private long nextAccessFlush,nextStats,nextShrink,configuredLimit=Long.MAX_VALUE,firstWrite;
    private long hits,misses,lastEvicted,lastFreedPages,lastCleanup,lastCleanupMs,writeRetryAt;
    private boolean discovered;
    private DiskCacheSettings previousSettings;
    private int warnings;

    public LodDiskCache(Path save,Supplier<DiskCacheSettings> settings) {
        this(save,settings,CompletableFuture.completedFuture(null));
    }

    public LodDiskCache(Path save,Supplier<DiskCacheSettings> settings,CompletableFuture<Void> predecessor) {
        this.predecessor=predecessor;
        directory=save.resolve("faraway-cache").toAbsolutePath().normalize();
        this.settings=settings;
        thread=new Thread(this::run,"FarAway disk cache");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY-1);
        thread.start();
    }

    public CompletableFuture<Void> stopped() { return stopped; }
    public long epoch() { return epoch.get(); }
    public Stats stats() { return stats; }

    public boolean read(Key key,long token,BooleanSupplier current,Consumer<Hit> result) {
        return submitRead(new Job() {
            @Override public void run() {
                Hit hit=null;
                if(valid(token) && current.getAsBoolean()) {
                    try { hit=lookup(key,token); }
                    catch(Exception | LinkageError error) { warn("Cache read failed",error); }
                }
                result.accept(hit);
            }
            @Override public void discard() { result.accept(null); }
        });
    }

    public void write(Key key,long token,TileCacheData data,Double generationMs) {
        if(!valid(token))return;
        long bytes=data.heapBytes();
        if(!reserve(bytes))return;
        var job=new Job() {
            @Override public void run() {
                if(!valid(token)) { discard(); return; }
                add(new Write(key,token,data,null,null,generationMs,Instant.now().getEpochSecond(),null,bytes));
            }
            @Override public void discard() { pendingBytes.addAndGet(-bytes); }
        };
        if(!submit(job))job.discard();
    }

    public synchronized CompletableFuture<Void> clear() {
        if(closing)return CompletableFuture.failedFuture(new IOException("Disk cache is closed"));
        if(clearing!=null)return clearing;
        epoch.incrementAndGet();
        clearing=new CompletableFuture<>();
        return clearing;
    }

    private boolean reserve(long bytes) {
        long used;
        do {
            used=pendingBytes.get();
            if(bytes>WRITE_BYTES-used)return false;
        } while(!pendingBytes.compareAndSet(used,used+bytes));
        return true;
    }

    private boolean valid(long token) { return token==epoch.get() && clearing==null && settings.get().enabled(); }
    private synchronized boolean submit(Job job) { return !closing && jobs.offer(job); }
    private synchronized boolean submitRead(Job job) {
        return !closing && jobs.remainingCapacity()>64 && jobs.offer(job);
    }

    private void run() {
        try {
            predecessor.join();
            while(!closing || !jobs.isEmpty() || clearing!=null) {
                try {
                    var clear=clearing;
                    if(clear!=null) {
                        Exception failure=null;
                        try { deleteAll(); }
                        catch(Exception error) { failure=error; }
                        synchronized(this) { clearing=null; }
                        if(failure==null)clear.complete(null);else clear.completeExceptionally(failure);
                    }
                    var job=jobs.poll(50,TimeUnit.MILLISECONDS);
                    if(job!=null)job.run();
                    long now=System.nanoTime();
                    if(!writes.isEmpty() && (writes.size()>=BATCH || now-firstWrite>=WRITE_INTERVAL)) flushWrites();
                    if(now>=nextAccessFlush) {
                        for(var db:databases.values())flushAccess(db);
                        nextAccessFlush=now+ACCESS_INTERVAL;
                    }
                    var cfg=settings.get();
                    if(now>=nextStats || !cfg.equals(previousSettings)) {
                        previousSettings=cfg;
                        nextStats=now+5_000_000_000L;
                        if(cfg.enabled()) { discover();maintain(cfg,now); }
                    }
                } catch(InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    break;
                } catch(Exception | LinkageError error) { warn("Disk cache operation failed",error); }
            }
            flushWrites();
        } catch(Exception | LinkageError error) { warn("Disk cache flush failed",error); }
        finally {
            discardWrites();
            Job job;
            while((job=jobs.poll())!=null)job.discard();
            for(var db:databases.values()) {
                try { flushAccess(db); checkpoint(db); }
                catch(SQLException error) { warn("Disk cache close failed",error); }
                close(db);
            }
            stopped.complete(null);
        }
    }

    @Override public synchronized void close() { closing=true; }

    private void warn(String message,Throwable error) {
        if(warnings++<8)LOG.warn("FarAway {} ({})",message,directory,error);
    }

    private void discover() throws IOException {
        if(discovered)return;
        if(Files.isSymbolicLink(directory))throw new IOException("Cache directory is a symbolic link");
        if(Files.isDirectory(directory)) {
            removeAbandonedCompactionFiles();
            try(var files=Files.newDirectoryStream(directory,"lod-*.sqlite")) {
                for(var file:files) {
                    var profile=Profile.forFile(file.getFileName().toString());
                    if(profile!=null)database(profile,false);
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

    private Database database(Profile profile,boolean create) {
        var db=databases.get(profile);
        if(db!=null || failedProfiles.contains(profile))return db;
        Path path=directory.resolve(profile.fileName());
        if(!create && !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return null;
        try {
            if(Files.isSymbolicLink(directory) || Files.isSymbolicLink(path))throw new IOException("Cache path is a symbolic link");
            Files.createDirectories(directory);
            db=open(path,profile,create,true);
            databases.put(profile,db);
            return db;
        } catch(Exception | LinkageError error) {
            failedProfiles.add(profile);
            warn("Cannot open "+profile.fileName(),error);
            return null;
        }
    }

    private static Database open(Path path,Profile profile,boolean create,boolean wal) throws SQLException {
        var connection=new org.sqlite.JDBC().connect("jdbc:sqlite:"+path,new Properties());
        try(var statement=connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=250");
            if(create) {
                statement.execute("CREATE TABLE IF NOT EXISTS cache_meta (id INTEGER PRIMARY KEY CHECK(id=1),schema_version INTEGER NOT NULL,codec TEXT NOT NULL,level INTEGER NOT NULL)");
                try(var insert=connection.prepareStatement("INSERT OR IGNORE INTO cache_meta VALUES(1,?,?,?)")) {
                    insert.setInt(1,DB_SCHEMA);insert.setString(2,profile.codec().name());insert.setInt(3,profile.level());insert.executeUpdate();
                }
                statement.execute("CREATE TABLE IF NOT EXISTS tiles (id TEXT PRIMARY KEY,lod_level INTEGER NOT NULL,created_at INTEGER NOT NULL,last_access INTEGER,generation_ms REAL,compressed_size INTEGER NOT NULL,raw_size INTEGER NOT NULL,crc INTEGER NOT NULL,payload BLOB NOT NULL) WITHOUT ROWID");
            }
            try(var row=statement.executeQuery("SELECT schema_version,codec,level FROM cache_meta WHERE id=1")) {
                if(!row.next() || row.getInt(1)>DB_SCHEMA || !row.getString(2).equals(profile.codec().name()) || row.getInt(3)!=profile.level())
                    throw new SQLException("Cache profile metadata mismatch");
            }
            migrate(connection);
            if(wal) {
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA synchronous=NORMAL");
            }
            return new Database(profile,path,connection);
        } catch(SQLException | RuntimeException failure) {
            connection.close();
            throw failure;
        }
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
            statement.execute("UPDATE cache_meta SET schema_version="+DB_SCHEMA+" WHERE id=1 AND schema_version<>"+DB_SCHEMA);
            connection.commit();
        } catch(SQLException failure) {
            connection.rollback();
            throw failure;
        } finally { connection.setAutoCommit(true); }
    }

    private Hit lookup(Key key,long token) throws IOException,SQLException {
        discover();
        var profile=settings.get().profile();
        var selected=databases.get(profile);
        var order=new ArrayList<>(databases.values());
        order.sort(Comparator.comparing(db -> db.profile.fileName()));
        if(selected!=null) { order.remove(selected); order.addFirst(selected); }
        for(var db:order) {
            var row=read(db,key);
            if(row==null)continue;
            long now=Instant.now().getEpochSecond();
            db.accesses.put(key.id(),now);
            hits++;
            if(!db.profile.equals(profile) && valid(token) && reserve(row.raw.length)) {
                add(new Write(key,token,null,row.raw,db,row.generationMs,row.createdAt,now,row.raw.length));
            }
            return new Hit(row.data,row.generationMs);
        }
        misses++;
        return null;
    }

    private Row read(Database db,Key key) throws SQLException {
        try(var query=db.connection.prepareStatement("SELECT generation_ms,created_at,raw_size,crc,payload FROM tiles WHERE id=? AND length(payload)<=?")) {
            query.setString(1,key.id());query.setInt(2,TileCacheData.MAX_BYTES+128*1024);
            try(var rows=query.executeQuery()) {
                if(!rows.next())return null;
                double generation=rows.getDouble(1);
                Double generationMs=rows.wasNull()?null:generation;
                long created=rows.getLong(2),expectedCrc=rows.getLong(4);
                int length=rows.getInt(3);
                if(length<=0 || length>TileCacheData.MAX_BYTES)return null;
                try {
                    byte[] raw=decompress(db.profile,rows.getBytes(5),length);
                    if(crc(raw)!=expectedCrc)throw new IOException("Tile checksum mismatch");
                    var data=TileCacheData.decode(key.tile(),raw);
                    return new Row(data,raw,generationMs,created);
                } catch(IOException | RuntimeException error) {
                    warn("Unreadable cached tile "+key.id(),error);
                    return null;
                }
            }
        }
    }

    private static byte[] compress(Profile profile,byte[] raw) {
        return switch(profile.codec()) {
            case NONE -> raw;
            case LZ4 -> (profile.level()==0?LZ4Factory.fastestInstance().fastCompressor()
                :LZ4Factory.fastestInstance().highCompressor(profile.level())).compress(raw);
            case ZSTD -> Zstd.compress(raw,profile.level());
        };
    }

    private static byte[] decompress(Profile profile,byte[] bytes,int length) throws IOException {
        var raw=switch(profile.codec()) {
            case NONE -> bytes;
            case LZ4 -> LZ4Factory.fastestInstance().safeDecompressor().decompress(bytes,length);
            case ZSTD -> Zstd.decompress(bytes,length);
        };
        if(raw.length!=length)throw new IOException("Tile decompressed length mismatch");
        return raw;
    }

    private static long crc(byte[] data) { var crc=new CRC32();crc.update(data);return crc.getValue(); }

    private void add(Write write) {
        if(writes.isEmpty())firstWrite=System.nanoTime();
        writes.add(write);
    }

    private void discardWrites() {
        for(var write:writes)pendingBytes.addAndGet(-write.reserved);
        writes.clear();
    }

    private void flushWrites() throws IOException,SQLException {
        if(writes.isEmpty())return;
        try {
            var cfg=settings.get();
            if(!cfg.enabled() || clearing!=null || writeRetryAt!=0 && System.nanoTime()-writeRetryAt<0)return;
            discover();
            var encoded=new ArrayList<Encoded>();
            for(var write:writes) if(valid(write.token)) {
                try {
                    byte[] raw=write.raw!=null?write.raw:write.data.encode();
                    encoded.add(new Encoded(write,compress(cfg.profile(),raw),raw.length,crc(raw)));
                } catch(IOException | RuntimeException error) { warn("Cannot encode tile "+write.key.id(),error); }
            }
            if(encoded.isEmpty())return;
            long limit=cfg.limitBytes();
            long batchBudget=Math.max(64*1024,limit/4);
            var protectedRows=new HashSet<String>();
            for(var row:encoded)if(row.write.source!=null)protectedRows.add(row.write.key.id());
            for(int start=0;start<encoded.size() && clearing==null;) {
                long estimate=encoded.get(start).estimatedBytes();
                if(estimate>limit) { start++;continue; }
                int end=start+1;
                while(end<encoded.size() && estimate+encoded.get(end).estimatedBytes()<=batchBudget)
                    estimate+=encoded.get(end++).estimatedBytes();
                var batch=encoded.subList(start,end);
                var protectedKeys=new HashSet<>(protectedRows);
                for(var row:batch)protectedKeys.add(row.write.key.id());
                if(!persistBatch(cfg,batch,estimate,protectedKeys) && writeRetryAt!=0 && System.nanoTime()-writeRetryAt<0)return;
                for(var row:batch)protectedRows.remove(row.write.key.id());
                start=end;
            }
        } finally { discardWrites(); }
    }

    private boolean persistBatch(DiskCacheSettings cfg,List<Encoded> batch,long estimate,Set<String> protectedRows)
        throws IOException,SQLException {
        if(!Files.exists(directory))Files.createDirectories(directory);
        long limit=cfg.limitBytes();
        if(limit==Long.MAX_VALUE && freeDisk()<DISK_RESERVE+estimate*2) {
            writeRetryAt=System.nanoTime()+5_000_000_000L;
            return false;
        }
        // A quota reduction is handled after the current batch releases its sources.
        if(limit!=Long.MAX_VALUE && physicalBytes()>limit)return false;
        if(!databases.containsKey(cfg.profile()) && limit!=Long.MAX_VALUE && limit-physicalBytes()<64*1024) {
            long start=System.nanoTime(),now=Instant.now().getEpochSecond();
            var old=evictOldProfiles(null,cfg,64*1024,protectedRows,now);
            if(old.tiles>0)recordCleanup(start,now,old.tiles,old.pages);
            if(limit-physicalBytes()<64*1024)return false;
        }
        var active=database(cfg.profile(),true);
        if(active==null)return false;
        configurePageLimit(active,limit);
        try { commit(active,batch); }
        catch(SQLException failure) {
            if(!isFull(failure))throw failure;
            if(limit==Long.MAX_VALUE) { writeRetryAt=System.nanoTime()+5_000_000_000L;return false; }
            makeRoom(active,cfg,estimate,protectedRows);
            configurePageLimit(active,limit);
            try { commit(active,batch); }
            catch(SQLException retry) { if(!isFull(retry))throw retry;return false; }
        }
        // Commit the new copy before freeing any pages in an old profile.
        var migrated=new HashMap<Database,List<String>>();
        for(var row:batch) if(row.write.source!=null && row.write.source!=active && valid(row.write.token)) {
            var source=row.write.source;
            if(databases.get(source.profile)==source)
                migrated.computeIfAbsent(source,ignored -> new ArrayList<>()).add(row.write.key.id());
        }
        for(var source:migrated.entrySet())deleteRows(source.getKey(),source.getValue());
        removeEmptyOldProfiles(active);
        return true;
    }

    private static boolean isFull(SQLException failure) { return (failure.getErrorCode()&255)==13; }

    private static void commit(Database active,List<Encoded> batch) throws SQLException {
        var connection=active.connection;
        // The new WAL commit must survive power loss before deleting another file's row.
        boolean durable=batch.stream().anyMatch(row -> row.write.source!=null && row.write.source!=active);
        if(durable)execute(connection,"PRAGMA synchronous=FULL");
        try {
            transaction(connection,() -> {
                try(var insert=connection.prepareStatement("INSERT INTO tiles("+ROW_COLUMNS+") VALUES(?,?,?,?,?,?,?,?,?)"
                    +" ON CONFLICT(id) DO UPDATE SET payload=excluded.payload,raw_size=excluded.raw_size,crc=excluded.crc,"
                    +" compressed_size=excluded.compressed_size,generation_ms=COALESCE(tiles.generation_ms,excluded.generation_ms),"
                    +" last_access=CASE WHEN excluded.last_access IS NULL THEN tiles.last_access ELSE max(COALESCE(tiles.last_access,0),excluded.last_access) END")) {
                    for(var encoded:batch) {
                        var w=encoded.write;
                        insert.setString(1,w.key.id());insert.setInt(2,w.key.lod());insert.setLong(3,w.createdAt);
                        if(w.access==null)insert.setNull(4,Types.INTEGER);else insert.setLong(4,w.access);
                        if(w.generationMs==null)insert.setNull(5,Types.REAL);else insert.setDouble(5,w.generationMs);
                        insert.setInt(6,encoded.payload.length);insert.setInt(7,encoded.rawLength);
                        insert.setLong(8,encoded.crc);insert.setBytes(9,encoded.payload);
                        insert.addBatch();
                    }
                    insert.executeBatch();
                }
                return null;
            });
        } finally {
            if(durable)execute(connection,"PRAGMA synchronous=NORMAL");
        }
    }

    private static void execute(Connection connection,String sql) throws SQLException {
        try(var statement=connection.createStatement()) { statement.execute(sql); }
    }

    @FunctionalInterface
    private interface SqlWork<T> { T run() throws SQLException; }

    private static <T> T transaction(Connection connection,SqlWork<T> work) throws SQLException {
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

    private void flushAccess(Database db) throws SQLException {
        if(db.accesses.isEmpty())return;
        transaction(db.connection,() -> {
            try(var update=db.connection.prepareStatement("UPDATE tiles SET last_access=? WHERE id=?")) {
                for(var access:db.accesses.entrySet()) {
                    update.setLong(1,access.getValue());update.setString(2,access.getKey());update.addBatch();
                }
                update.executeBatch();
            }
            return null;
        });
        db.accesses.clear();
    }

    private long physicalBytes() throws SQLException,IOException {
        long bytes=0;
        if(!Files.isDirectory(directory))return 0;
        try(var files=Files.newDirectoryStream(directory,"lod-*.sqlite")) {
            for(var path:files) {
                var profile=Profile.forFile(path.getFileName().toString());
                if(profile==null || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))continue;
                var db=databases.get(profile);
                bytes+=db==null?Files.size(path):Math.max(Files.size(path),db.pragma("page_count")*db.pageSize);
            }
        }
        return bytes;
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
            && databases.values().stream().noneMatch(db -> db!=active)) {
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
        var older=databases.values().stream().filter(db -> db!=active).toList();
        for(var db:older)if(db.empty())remove(db);
        var candidates=candidates(databases.values().stream().filter(db -> db!=active).toList(),cfg.eviction(),now,protectedRows);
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
            var rows=statement.executeQuery("SELECT id,COALESCE(last_access,created_at,0),generation_ms,lod_level,compressed_size FROM tiles")) {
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
            .thenComparing(Candidate::id).thenComparing(row -> row.db.profile.fileName()));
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

    private void maintain(DiskCacheSettings cfg,long now) throws IOException,SQLException {
        long limit=cfg.limitBytes();
        if(configuredLimit!=limit) { configuredLimit=limit;nextShrink=0; }
        if(limit!=Long.MAX_VALUE && writes.isEmpty() && now>=nextShrink && physicalBytes()>limit) {
            nextShrink=now+30_000_000_000L;
            shrink(cfg);
        }
        long pages=0,free=0,wal=0,tiles=0;
        long[] byLod=new long[19];
        for(var db:databases.values()) {
            pages+=db.pragma("page_count");free+=db.pragma("freelist_count");
            var log=sidecar(db.path,"-wal");
            if(Files.isRegularFile(log))wal+=Files.size(log);
            if(now>=db.nextHistogram) {
                Arrays.fill(db.histogram,0);
                try(var s=db.connection.createStatement();var rows=s.executeQuery("SELECT lod_level,count(*) FROM tiles GROUP BY lod_level")) {
                    while(rows.next()) { int lod=rows.getInt(1);if(lod>=0 && lod<19)db.histogram[lod]=rows.getLong(2); }
                }
                db.nextHistogram=now+ACCESS_INTERVAL;
            }
            for(int lod=0;lod<19;lod++) { byLod[lod]+=db.histogram[lod];tiles+=db.histogram[lod]; }
        }
        stats=new Stats(physicalBytes(),limit,pages,free,databases.values().stream().findFirst().map(db -> db.pageSize).orElse(4096L),
            wal,freeDisk(),tiles,byLod,hits,misses,lastEvicted,lastFreedPages,lastCleanup,lastCleanupMs);
    }

    private void shrink(DiskCacheSettings cfg) throws SQLException,IOException {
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
            var ranked=candidates(copies,cfg.eviction(),now,Set.of());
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
            for(var item:staged)if(databases.get(item.original.profile)==item.original)remove(item.original);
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
            copy=open(staging,original.profile,false,false);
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
        try(var verified=open(item.replacement,item.original.profile,false,false);var statement=verified.connection.createStatement();
            var row=statement.executeQuery("PRAGMA quick_check")) {
            if(!row.next() || !"ok".equals(row.getString(1)))throw new SQLException("Compacted cache failed quick_check");
        }
        try(var file=java.nio.channels.FileChannel.open(item.replacement,StandardOpenOption.WRITE)) { file.force(true); }
        return Files.size(item.replacement);
    }

    private void replace(Staged item) throws IOException,SQLException {
        var original=item.original;
        original.close();
        databases.remove(original.profile);
        try {
            Files.move(item.replacement,original.path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally {
            databases.put(original.profile,open(original.path,original.profile,false,true));
        }
    }

    private record Staged(Database original,Database copy,Path staging,Path replacement) {}

    private void recordCleanup(long start,long now,long removed,long pages) {
        lastEvicted=removed;lastFreedPages=pages;lastCleanup=now;lastCleanupMs=(System.nanoTime()-start)/1_000_000;
        LOG.info("FarAway disk cache cleanup: tiles={} reusablePages={} ms={}",removed,pages,lastCleanupMs);
    }

    private void removeEmptyOldProfiles(Database active) throws SQLException,IOException {
        for(var db:new ArrayList<>(databases.values()))if(db!=active && db.empty())remove(db);
    }
    private void remove(Database db) throws SQLException,IOException {
        checkpoint(db); db.close(); databases.remove(db.profile); deleteProfile(db.path);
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
        discardWrites();
        if(Files.isSymbolicLink(directory))throw new IOException("Cache directory is a symbolic link");
        for(var db:databases.values())db.close();
        databases.clear();failedProfiles.clear();discovered=false;
        if(Files.isDirectory(directory))try(var paths=Files.newDirectoryStream(directory,"lod-*")) {
            removeAbandonedCompactionFiles();
            for(var path:paths) {
                String name=path.getFileName().toString();
                if(name.endsWith("-wal") || name.endsWith("-shm"))name=name.substring(0,name.length()-4);
                else if(name.endsWith("-journal"))name=name.substring(0,name.length()-8);
                if(Profile.forFile(name)!=null)Files.deleteIfExists(path);
            }
        }
        hits=misses=lastEvicted=lastFreedPages=lastCleanup=lastCleanupMs=writeRetryAt=0;
        stats=new Stats(0,settings.get().limitBytes(),0,0,4096,0,freeDisk(),0,new long[19],0,0,0,0,0,0);
    }
    private long freeDisk() throws IOException {
        return Files.getFileStore(Files.exists(directory)?directory:directory.getParent()).getUsableSpace();
    }
    private void close(Database db) {
        try { db.close(); } catch(SQLException error) { warn("Cannot close "+db.path,error); }
    }

    private interface Job extends Runnable { void discard(); }
    private record Row(TileCacheData data,byte[] raw,Double generationMs,long createdAt) {}
    private record Write(Key key,long token,TileCacheData data,byte[] raw,Database source,Double generationMs,long createdAt,Long access,long reserved) {}
    private record Encoded(Write write,byte[] payload,int rawLength,long crc) {
        long estimatedBytes() { return payload.length+8192L; }
    }
    private record Candidate(Database db,String id,long access,double score,int bytes) {}
    private static final class Database implements AutoCloseable {
        final Profile profile;
        final Path path;
        final Connection connection;
        final Map<String,Long> accesses=new HashMap<>();
        final long pageSize;
        final long[] histogram=new long[19];
        long nextHistogram;
        Database(Profile profile,Path path,Connection connection) throws SQLException {
            this.profile=profile;this.path=path;this.connection=connection;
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
