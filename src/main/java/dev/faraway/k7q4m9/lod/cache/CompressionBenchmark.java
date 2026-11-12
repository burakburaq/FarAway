package dev.faraway.k7q4m9.lod.cache;

import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Codec;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Profile;
import dev.faraway.k7q4m9.lod.generation.TileGenerator;
import dev.faraway.k7q4m9.lod.generation.TileScheduler.CompressionScene;
import dev.faraway.k7q4m9.world.WorldTerrainSampler;
import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import org.sqlite.JDBC;
import org.sqlite.SQLiteConfig;

/** Benchmarks real cache payloads using isolated SQLite databases and one fixed corpus. */
public final class CompressionBenchmark {
    public record Result(Profile profile,long databaseBytes,long rawBytes,long payloadBytes,
                         long writeNanos,long readNanos,long decodeP95Nanos) {}
    public record Report(Path directory,int tiles,List<Result> profiles) {}
    record Corpus(Path file,List<LodDiskCache.Key> keys,int[] lengths,long[] checksums,long bytes) {}
    private record Encoded(int index,byte[] payload) {}
    private record Written(Profile profile,Path path,long databaseBytes,long payloadBytes,long nanos) {}

    private CompressionBenchmark() {}

    public static List<Profile> parseProfiles(String value) {
        var profiles=new LinkedHashSet<Profile>();
        for(var token:value.split(",",-1)) {
            var name=token.strip().toLowerCase(Locale.ROOT);
            Profile profile;
            try {
                profile=switch(name) {
                    case "none" -> new Profile(Codec.NONE,0);
                    case "lz4-fast" -> new Profile(Codec.LZ4,0);
                    default -> {
                        if(name.matches("lz4-hc-[0-9]+"))yield new Profile(Codec.LZ4,positiveLevel(name,7));
                        if(name.matches("zstd-fast-[0-9]+"))yield new Profile(Codec.ZSTD,-positiveLevel(name,10));
                        if(name.matches("zstd-[0-9]+"))yield new Profile(Codec.ZSTD,positiveLevel(name,5));
                        throw new IllegalArgumentException();
                    }
                };
            } catch(IllegalArgumentException invalid) {
                throw new IllegalArgumentException(name.isEmpty()?"Enter a compression profile between each comma."
                    :"Unknown compression profile: "+name);
            }
            if(!profiles.add(profile))throw new IllegalArgumentException("Duplicate compression profile: "+name);
        }
        return List.copyOf(profiles);
    }

    private static int positiveLevel(String name,int offset) {
        int level=Integer.parseInt(name.substring(offset));
        if(level<1)throw new IllegalArgumentException();
        return level;
    }

    public static String profileName(Profile profile) {
        return switch(profile.codec()) {
            case NONE -> "none";
            case LZ4 -> profile.level()==0?"lz4-fast":"lz4-hc-"+profile.level();
            case ZSTD -> profile.level()<0?"zstd-fast-"+(-profile.level()):"zstd-"+profile.level();
        };
    }

    public static Report run(Path directory,CompressionScene scene,List<Profile> profiles,DiskCacheSettings.Workers workers,
                             boolean writeOnly,BooleanSupplier cancelled,Consumer<Component> progress) throws Exception {
        check(cancelled);
        progress.accept(Component.literal("Preparing "+scene.tiles().size()+" tiles for the compression test.")
            .withStyle(ChatFormatting.DARK_GREEN));
        var keys=scene.tiles().stream().map(key -> new LodDiskCache.Key(scene.world().fingerprint(),key)).toList();
        Corpus corpus;
        try(var generator=new TileGenerator(scene.world(),new WorldTerrainSampler.Shared(scene.world(),cancelled,
            scene.settings().biomeBlendMaxLod(),scene.settings().gpuSurfaceSampling()))) {
            corpus=capture(directory.resolve("tiles.raw"),keys,key -> scene.prepare(generator,key,cancelled),cancelled);
        }
        return runProfiles(directory,corpus,profiles,workers,writeOnly,cancelled,progress);
    }

    static Report runProfiles(Path directory,Corpus corpus,List<Profile> profiles,DiskCacheSettings.Workers workers,
                              boolean writeOnly,BooleanSupplier cancelled,Consumer<Component> progress) throws Exception {
        var written=new ArrayList<Written>();
        try(var writers=pool("encode",workers.write())) {
            for(var profile:profiles) {
                check(cancelled);
                progress.accept(Component.literal("Writing "+profileName(profile)+"...").withStyle(ChatFormatting.YELLOW));
                var result=writeProfile(directory.resolve(profile.fileName()),profile,corpus,workers.write(),writers,cancelled);
                written.add(result);
                String size=String.format(Locale.ROOT," (Disk: %.2fMB)",result.databaseBytes/1_000_000.0);
                progress.accept(completed(profile,result.nanos,corpus.keys.size(),size));
            }
        }
        if(writeOnly) {
            var results=written.stream().map(profile -> new Result(profile.profile,profile.databaseBytes,
                corpus.bytes,profile.payloadBytes,profile.nanos,0,0)).toList();
            return new Report(directory,corpus.keys.size(),results);
        }
        var results=new ArrayList<Result>();
        try(var readers=pool("read",workers.read());var decoders=pool("decode",workers.decode())) {
            for(var profile:written) {
                check(cancelled);
                progress.accept(Component.literal("Reading "+profileName(profile.profile)+"...").withStyle(ChatFormatting.GOLD));
                var result=readProfile(profile,corpus,workers,readers,decoders,cancelled);
                results.add(result);
                progress.accept(completed(result.profile,result.readNanos,corpus.keys.size(),""));
            }
        }
        return new Report(directory,corpus.keys.size(),List.copyOf(results));
    }

    private static Component completed(Profile profile,long nanos,int tiles,String suffix) {
        double seconds=Math.max(1,nanos)/1e9;
        return Component.literal(String.format(Locale.ROOT,"Completed %s in %.2fs, %.0f tile/s.%s",
            profileName(profile),seconds,tiles/seconds,suffix)).withStyle(ChatFormatting.GREEN);
    }

    @FunctionalInterface
    interface TilePayload {
        TileCacheData prepare(dev.faraway.k7q4m9.lod.tiles.TileKey tile) throws Exception;
    }

    static Corpus capture(Path path,List<LodDiskCache.Key> keys,TilePayload payload,BooleanSupplier cancelled) throws Exception {
        if(keys.isEmpty())throw new IllegalArgumentException("No tiles to benchmark");
        int[] lengths=new int[keys.size()];
        long[] checksums=new long[keys.size()];
        long bytes=0;
        try(var out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path,StandardOpenOption.CREATE_NEW)))) {
            for(int i=0;i<keys.size();i++) {
                check(cancelled);
                var key=keys.get(i).tile();
                try {
                    byte[] raw=payload.prepare(key).encode();
                    lengths[i]=raw.length;
                    checksums[i]=LodDiskCache.crc(raw);
                    bytes+=raw.length;
                    out.writeInt(raw.length);
                    out.write(raw);
                } catch(IOException failure) {
                    throw new IOException("Could not capture tile "+key+": "+failure.getMessage(),failure);
                }
            }
        }
        return new Corpus(path,keys,lengths,checksums,bytes);
    }

    private static Written writeProfile(Path path,Profile profile,Corpus corpus,int workers,ExecutorService executor,
                                        BooleanSupplier cancelled) throws Exception {
        long start=System.nanoTime(),bytes=0;
        try(var db=LodDiskCache.openBenchmarkDatabase(path,profile);
            var in=new DataInputStream(new BufferedInputStream(Files.newInputStream(corpus.file)));
            var insert=db.prepareStatement("INSERT INTO tiles("+LodDiskCache.ROW_COLUMNS+") VALUES(?,?,?,?,?,?,?,?,?)")) {
            for(int i=0;i<corpus.keys.size();) {
                check(cancelled);
                int end=batchEnd(corpus,i,Math.max(4,workers*4),32*DiskCacheSettings.MIB);
                var tasks=new ArrayList<Callable<Encoded>>();
                for(;i<end;i++) {
                    int index=i;
                    int length=in.readInt();
                    if(length!=corpus.lengths[i])throw new IOException("Invalid benchmark corpus record");
                    byte[] raw=in.readNBytes(length);
                    if(raw.length!=length)throw new EOFException("Incomplete benchmark corpus");
                    tasks.add(() -> {
                        check(cancelled);
                        return new Encoded(index,LodDiskCache.compress(profile,raw));
                    });
                }
                var encoded=results(executor,tasks);
                check(cancelled);
                LodDiskCache.transaction(db,() -> {
                    for(var row:encoded) {
                        var key=corpus.keys.get(row.index);
                        insert.setString(1,key.id());
                        insert.setInt(2,key.lod());
                        insert.setLong(3,0);
                        insert.setNull(4,Types.INTEGER);
                        insert.setNull(5,Types.REAL);
                        insert.setInt(6,row.payload.length);
                        insert.setInt(7,corpus.lengths[row.index]);
                        insert.setLong(8,corpus.checksums[row.index]);
                        insert.setBytes(9,row.payload);
                        insert.addBatch();
                    }
                    insert.executeBatch();
                    insert.clearParameters();
                    return null;
                });
                for(var row:encoded)bytes+=row.payload.length;
            }
            try(var statement=db.createStatement();var row=statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                if(!row.next() || row.getInt(1)!=0)throw new SQLException("Benchmark checkpoint was busy");
            }
        }
        return new Written(profile,path,Files.size(path),bytes,System.nanoTime()-start);
    }

    private static Result readProfile(Written profile,Corpus corpus,DiskCacheSettings.Workers workers,
                                      ExecutorService readers,ExecutorService decoders,BooleanSupplier cancelled) throws Exception {
        long start=System.nanoTime();
        long[] latencies=new long[corpus.keys.size()];
        int count=0;
        var connections=new ArrayList<Connection>();
        try {
            var sqlite=new SQLiteConfig();
            sqlite.setReadOnly(true);
            for(int i=0;i<workers.read();i++)
                connections.add(new JDBC().connect("jdbc:sqlite:"+profile.path,sqlite.toProperties()));
            for(int offset=0;offset<corpus.keys.size();) {
                check(cancelled);
                int end=batchEnd(corpus,offset,Math.max(4,workers.read()*workers.decode()*2),workers.readQueueBytes());
                int stride=(end-offset+workers.read()-1)/workers.read();
                var queries=new ArrayList<Callable<List<Encoded>>>();
                for(int from=offset;from<end;from+=stride) {
                    int first=from,last=Math.min(end,from+stride);
                    var connection=connections.get(queries.size());
                    queries.add(() -> readRows(connection,corpus,first,last,cancelled));
                }
                var decode=new ArrayList<Callable<Long>>();
                for(var group:results(readers,queries))for(var row:group)decode.add(() -> {
                    check(cancelled);
                    long begin=System.nanoTime();
                    byte[] raw=LodDiskCache.decompress(profile.profile,row.payload,corpus.lengths[row.index]);
                    if(LodDiskCache.crc(raw)!=corpus.checksums[row.index])throw new IOException("Benchmark tile checksum mismatch");
                    TileCacheData.decode(corpus.keys.get(row.index).tile(),raw);
                    return System.nanoTime()-begin;
                });
                for(long nanos:results(decoders,decode))latencies[count++]=nanos;
                offset=end;
            }
        } finally {
            for(var connection:connections)connection.close();
        }
        long elapsed=System.nanoTime()-start;
        if(count!=latencies.length)throw new IOException("Benchmark profile was missing tiles");
        Arrays.sort(latencies);
        return new Result(profile.profile,profile.databaseBytes,corpus.bytes,profile.payloadBytes,profile.nanos,elapsed,
            latencies[(int)Math.ceil(count*.95)-1]);
    }

    private static List<Encoded> readRows(Connection db,Corpus corpus,int first,int last,BooleanSupplier cancelled)
        throws SQLException,IOException {
        check(cancelled);
        var indices=new HashMap<String,Integer>();
        var rows=new ArrayList<Encoded>();
        String marks=String.join(",",Collections.nCopies(last-first,"?"));
        try(var query=db.prepareStatement("SELECT id,payload FROM tiles WHERE id IN ("+marks+")")) {
            for(int i=first;i<last;i++) {
                String id=corpus.keys.get(i).id();
                query.setString(i-first+1,id);
                indices.put(id,i);
            }
            try(var result=query.executeQuery()) {
                while(result.next()) {
                    check(cancelled);
                    rows.add(new Encoded(indices.get(result.getString(1)),result.getBytes(2)));
                }
            }
        }
        if(rows.size()!=last-first)throw new IOException("Benchmark profile was missing tiles");
        return rows;
    }

    private static int batchEnd(Corpus corpus,int first,int maxCount,long budget) {
        int end=first;
        long used=0;
        while(end<corpus.keys.size() && end-first<maxCount) {
            int size=corpus.lengths[end];
            if(end>first && size>budget-used)break;
            used+=size;
            end++;
        }
        return end;
    }

    private static <T> List<T> results(ExecutorService pool,List<Callable<T>> tasks) throws Exception {
        var values=new ArrayList<T>(tasks.size());
        for(var future:pool.invokeAll(tasks)) {
            try { values.add(future.get()); }
            catch(ExecutionException failure) {
                if(failure.getCause() instanceof Exception cause)throw cause;
                throw failure;
            }
        }
        return values;
    }

    private static ExecutorService pool(String name,int workers) {
        return Executors.newFixedThreadPool(workers,job -> {
            var thread=new Thread(job,"FarAway compression test "+name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void check(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())throw new CancellationException();
    }
}
