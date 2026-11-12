package dev.faraway.k7q4m9.lod.cache;

import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Capacity;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Codec;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Profile;
import dev.faraway.k7q4m9.lod.tiles.PlaneTile;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;

/** Exercises real SQLite files without opening a game client. */
public final class DiskCacheCheck {
    private static final Profile NONE=new Profile(Codec.NONE,0);
    private static final Profile LZ4=new Profile(Codec.LZ4,10);
    private static final Profile ZSTD=new Profile(Codec.ZSTD,-10);

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var save=Files.createTempDirectory("faraway-cache-check-");
        try {
            checkMigrationAndClear(save);
            checkQuotaShrink(save);
            checkProfilePriorityAtQuota(save);
            checkParallelReadBackpressure(Files.createDirectory(save.resolve("parallel")));
            checkWriteQueueBudget(Files.createDirectory(save.resolve("write-queue")));
            checkCompressionBenchmark(Files.createDirectory(save.resolve("benchmark")));
            System.out.println("FarAway SQLite checks passed");
        } finally {
            try(var paths=Files.walk(save)) {
                for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
            }
        }
    }

    private static void checkMigrationAndClear(Path save) throws Exception {
        var settings=new AtomicReference<>(config(NONE,4));
        var directory=save.resolve("faraway-cache");
        var worldData=Files.writeString(save.resolve("level.dat"),"untouched");
        var first=key(0);var second=key(1);
        var original=payload(first.tile());
        var writer=new LodDiskCache(save,settings::get);
        writer.write(first,writer.epoch(),original,17.5);
        writer.write(second,writer.epoch(),payload(second.tile()),5.0);
        close(writer);

        settings.set(config(LZ4,4));
        var cache=new LodDiskCache(save,settings::get);
        var benchmarkHit=cache.readForBenchmark(second,() -> true).get(5,java.util.concurrent.TimeUnit.SECONDS);
        require(benchmarkHit!=null && Arrays.equals(benchmarkHit.cells(),payload(second.tile()).cells()),
            "The benchmark must be able to reuse a tile from an older disk profile");
        var hit=read(cache,first);
        require(hit!=null && hit.generationMs().equals(17.5),"A hit must retain the first generation time");
        require(Arrays.equals(hit.data().plane().rgba(),original.plane().rgba()),"Plane RGBA must round trip exactly");
        require(Arrays.equals(hit.data().cells(),original.cells()),"Surface samples and material states must round trip");
        require(Arrays.equals(hit.data().smoothHalo(),original.smoothHalo()),"Smooth heightmap halo must round trip");
        require(hit.data().structures().equals(original.structures()),"Structure block states must round trip");
        close(cache);
        require(sql(directory.resolve(NONE.fileName()),"SELECT count(*) FROM tiles")==1,
            "The benchmark read must leave its tile in the old profile while the normal read migrates");
        require(sql(directory.resolve(NONE.fileName()),"PRAGMA freelist_count")>0,"Migrated SQLite pages should become reusable in the old profile");
        require(sql(directory.resolve(LZ4.fileName()),"SELECT last_access FROM tiles")>0,"Successful read should carry its timestamp to the new profile");

        settings.set(config(ZSTD,4));
        cache=new LodDiskCache(save,settings::get);
        require(read(cache,first)!=null && read(cache,second)!=null,"Reads must fall back to older profiles");
        close(cache);
        require(Files.notExists(directory.resolve(NONE.fileName())) && Files.notExists(directory.resolve(LZ4.fileName())),
            "Empty old profile files should be removed");

        cache=new LodDiskCache(save,settings::get);
        require(read(cache,first)!=null && read(cache,second)!=null,"Zstd rows must reopen and decode");
        long stale=cache.epoch();
        cache.clear().get(5,TimeUnit.SECONDS);
        cache.write(first,stale,original,7.0);
        close(cache);
        require(Files.notExists(directory.resolve(ZSTD.fileName())),"Clearing the disk cache must reject stale writes");
        require("untouched".equals(Files.readString(worldData)),"The world save must remain intact");
    }

    private static void checkQuotaShrink(Path save) throws Exception {
        var settings=new AtomicReference<>(config(NONE,4));
        var file=save.resolve("faraway-cache").resolve(NONE.fileName());
        var writer=new LodDiskCache(save,settings::get);
        for(int i=0;i<5;i++)writer.write(key(i),writer.epoch(),payload(key(i).tile()),(double)(i+1)*100);
        close(writer);
        require(Files.size(file)>DiskCacheSettings.MIB,"Fixture must exceed the lowered cap");
        settings.set(config(NONE,1));
        var reader=new LodDiskCache(save,settings::get);
        require(read(reader,key(4))!=null,"Most valuable tile must survive compaction");
        close(reader);
        require(Files.size(file)<=DiskCacheSettings.MIB-DiskCacheSettings.MIB/10,"Compacted file must meet the 90% target, size="+Files.size(file));
        require(sql(file,"SELECT count(*) FROM tiles")>0,"Compaction should keep tiles when they fit");
        require(sql(file,"SELECT count(*) FROM tiles WHERE generation_ms=500") == 1,"Balanced eviction must keep higher-value rows first");
        require(sql(file,"SELECT count(*) FROM tile_access")==1,"Successful reads must persist access times without rewriting tile payloads");
    }

    private static void checkProfilePriorityAtQuota(Path save) throws Exception {
        var settings=new AtomicReference<>(config(LZ4,1));
        var directory=save.resolve("faraway-cache");
        var cache=new LodDiskCache(save,settings::get);
        for(int i=6;i<18;i++)cache.write(key(i),cache.epoch(),payload(key(i).tile()),5.0);
        close(cache);
        var active=directory.resolve(LZ4.fileName());
        require(Files.notExists(directory.resolve(NONE.fileName())),"Quota pressure must evict the older profile first");
        require(Files.size(active)<=DiskCacheSettings.MIB,"Routine writes must obey the physical quota");
        require(sql(active,"SELECT count(*) FROM tiles")==12,"Evicting the old profile must preserve the new profile's tiles");
    }

    private static void checkParallelReadBackpressure(Path save) throws Exception {
        var base=config(LZ4,16);
        var settings=new AtomicReference<>(new DiskCacheSettings(base.enabled(),base.profile(),base.capacity(),
            base.customMiB(),base.eviction(),new DiskCacheSettings.Workers(4,4,4,16,64)));
        var writer=new LodDiskCache(save,settings::get);
        for(int i=0;i<24;i++)writer.write(key(i),writer.epoch(),payload(key(i).tile()),5.0);
        close(writer);

        var cache=new LodDiskCache(save,settings::get);
        var results=new java.util.ArrayList<CompletableFuture<LodDiskCache.Hit>>();
        try {
            for(int i=0;i<24;i++) {
                var future=new CompletableFuture<LodDiskCache.Hit>();
                require(cache.read(key(i),cache.epoch(),() -> true,future::complete),"Parallel read queue rejected a tile");
                results.add(future);
            }
            var first=(LodDiskCache.Hit)CompletableFuture.anyOf(results.toArray(CompletableFuture[]::new)).get(10,TimeUnit.SECONDS);
            require(first!=null,"Parallel lookup returned a miss for a stored tile");
            require(cache.readStats().queueBytes()<=16*DiskCacheSettings.MIB,"Regular reads must stay within the configured queue budget");
            require(results.stream().anyMatch(result -> !result.isDone()),"The full batch must wait for queue capacity");
            settings.set(new DiskCacheSettings(base.enabled(),base.profile(),base.capacity(),
                base.customMiB(),base.eviction(),new DiskCacheSettings.Workers(1,1,1,32,64)));
            CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).get(10,TimeUnit.SECONDS);
            require(cache.readStats().budgetBytes()==32*DiskCacheSettings.MIB,"The live budget change must be applied");
            for(var result:results)require(result.join()!=null,"Backpressure must preserve every cache hit");
        } finally {
            for(var result:results)result.thenAccept(hit -> { if(hit!=null)hit.close(); });
            close(cache);
        }
    }

    private static void checkWriteQueueBudget(Path save) throws Exception {
        var properties=new java.util.Properties();
        config(LZ4,16).save(properties);
        properties.setProperty("diskCache.writeQueueMiB","16");
        var settings=new AtomicReference<>(DiskCacheSettings.load(properties));
        var ready=new CompletableFuture<Void>();
        var cache=new LodDiskCache(save,settings::get,ready);
        try {
            var tile=new TileKey(0,0,1,16);
            var data=payload(tile);
            long bytes=data.heapBytes();
            for(int i=0;i<2;i++)cache.write(new LodDiskCache.Key("test",tile),cache.epoch(),data,null);
            var limited=cache.hudStats();
            require(limited.pendingWrites()==1 && limited.writeQueueBytes()==bytes
                && limited.writeBudgetBytes()==16*DiskCacheSettings.MIB,"Write admission and HUD must use the configured limit");

            properties.setProperty("diskCache.writeQueueMiB","32");
            settings.set(DiskCacheSettings.load(properties));
            cache.write(new LodDiskCache.Key("test",tile),cache.epoch(),data,null);
            require(cache.hudStats().writeQueueBytes()==2*bytes,"Raising the limit must admit another write without a restart");
        } finally {
            cache.clear();
            ready.complete(null);
            close(cache);
        }
    }

    private static void checkCompressionBenchmark(Path directory) throws Exception {
        var profiles=CompressionBenchmark.parseProfiles(" NONE, lz4-fast, lz4-hc-10, zstd-fast-10 ");
        require(profiles.equals(java.util.List.of(NONE,new Profile(Codec.LZ4,0),LZ4,ZSTD)),"Profile aliases must keep their order");
        var keys=java.util.List.of(key(0),key(1),key(2));
        var generated=new java.util.concurrent.atomic.AtomicInteger();
        var raw=directory.resolve("tiles.raw");
        var corpus=CompressionBenchmark.capture(raw,keys,tile -> { generated.incrementAndGet();return payload(tile); },() -> false);
        var workers=new DiskCacheSettings.Workers(2,2,2,16,64);
        var report=CompressionBenchmark.runProfiles(directory,corpus,profiles,workers,false,() -> false,ignored -> {});
        require(generated.get()==keys.size() && report.tiles()==keys.size(),"Every profile must use the same once-generated corpus");
        require(Files.isRegularFile(raw),"The benchmark must keep the raw corpus");
        require(report.profiles().stream().map(CompressionBenchmark.Result::profile).toList().equals(profiles),
            "Profiles must be reported in the selected order");
        for(var result:report.profiles()) {
            var file=directory.resolve(result.profile().fileName());
            require(Files.size(file)==result.databaseBytes() && sql(file,"SELECT count(*) FROM tiles")==keys.size(),
                "Every benchmark database must be retained and contain the full corpus");
        }
        var writeOnlyDirectory=Files.createDirectory(directory.resolve("write-only"));
        var messages=new java.util.ArrayList<String>();
        var writeOnly=CompressionBenchmark.runProfiles(writeOnlyDirectory,corpus,java.util.List.of(LZ4),workers,true,
            () -> false,message -> messages.add(message.getString()));
        var result=writeOnly.profiles().getFirst();
        require(result.writeNanos()>0 && result.readNanos()==0 && result.decodeP95Nanos()==0
            && messages.size()==2 && messages.getFirst().startsWith("Writing ")
            && messages.getLast().startsWith("Completed "), "Write-only must finish without a read phase");
        require(sql(writeOnlyDirectory.resolve(LZ4.fileName()),"SELECT count(*) FROM tiles")==keys.size(),
            "Write-only must retain its completed database");
    }

    private static LodDiskCache.Key key(int x) { return new LodDiskCache.Key("test-world",new TileKey(x,0,1,4)); }
    private static TileCacheData payload(TileKey key) {
        int side=key.blocks()/key.spacing(),stride=side+2;
        byte[] rgba=new byte[side*side*4];
        new Random(key.x()).nextBytes(rgba);
        var cells=new SurfaceSample[stride*stride];
        var sample=new SurfaceSample((short)64,(short)63,0,0x667744,0x3344ff,true,false,0,0x115511,Blocks.GRANITE.defaultBlockState());
        Arrays.fill(cells,sample);
        var halo=new SurfaceSample[2*stride+1];
        Arrays.fill(halo,sample);
        return new TileCacheData(63,64,cells,halo,new PlaneTile(key,63,side,rgba),
            java.util.Map.of(new BlockPos(key.originX(),65,0),Blocks.OAK_STAIRS.defaultBlockState()));
    }

    private static DiskCacheSettings config(Profile profile,long cap) {
        return new DiskCacheSettings(true,profile,Capacity.CUSTOM,cap,DiskCacheSettings.DEFAULT.eviction());
    }

    private static LodDiskCache.Hit read(LodDiskCache cache,LodDiskCache.Key key) throws Exception {
        var result=new CompletableFuture<LodDiskCache.Hit>();
        require(cache.read(key,cache.epoch(),() -> true,result::complete),"Read queue should accept the test tile");
        var hit=result.get(10,TimeUnit.SECONDS);
        if(hit!=null)hit.close();
        return hit;
    }

    private static void close(LodDiskCache cache) throws Exception {
        cache.close();
        cache.stopped().get(10,TimeUnit.SECONDS);
    }

    private static long sql(Path file,String sql) throws Exception {
        try(var db=new org.sqlite.JDBC().connect("jdbc:sqlite:"+file,new java.util.Properties());
            var query=db.createStatement();var rows=query.executeQuery(sql)) {
            require(rows.next(),"Expected SQLite result");
            return rows.getLong(1);
        }
    }

    private static void require(boolean condition,String message) {
        if(!condition)throw new AssertionError(message);
    }
}
