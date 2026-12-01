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
            checkBlockPalette(save.resolve("palette-check.dat"));
            checkLegacySurfacePayload();
            var header=java.nio.ByteBuffer.allocate(4096).order(java.nio.ByteOrder.BIG_ENDIAN);header.putInt(0,2<<8|1);header.putInt(1023*4,5<<8|2);header.putInt(31*4,1<<8|1);
            var region=save.resolve("r.-1.-1.mca");Files.write(region,header.array());var present=dev.faraway.k7q4m9.world.SourceChunks.readHeader(region);
            require(present.cardinality()==2&&present.get(0)&&present.get(1023)&&!present.get(31),"MCA location indexing must reject header sectors and preserve region corner entries");
            checkTreeRegions(Files.createDirectory(save.resolve("trees")));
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

    private static void checkTreeRegions(Path save)throws Exception {
        var cfg=new AtomicReference<>(config(NONE,4));var tile=new TileKey(-1,2,1,2);
        var key=new LodDiskCache.Key("minecraft:overworld","tree-test",tile,LodDiskCache.Kind.TREES);
        var terrain=new LodDiskCache.Key("minecraft:overworld","tree-test",tile);
        var data=TileCacheData.trees(java.util.Map.of(new BlockPos(-33,70,130),Blocks.OAK_LEAVES.defaultBlockState(),new BlockPos(-33,69,130),Blocks.OAK_LOG.defaultBlockState()));
        require(TileCacheData.decode(tile,data.encode()).treeRegion().equals(data.treeRegion()),"Tree block states and negative coordinates must round trip without runtime materials");
        var writer=new LodDiskCache(save,cfg::get);writer.write(key,writer.epoch(),data,null);writer.write(terrain,writer.epoch(),payload(tile),1.0);close(writer);
        cfg.set(config(LZ4,4));var reader=new LodDiskCache(save,cfg::get);
        var hit=reader.readShared(key,()->true).get(5,TimeUnit.SECONDS);
        require(hit!=null&&hit.treeRegion().equals(data.treeRegion()),"Shared region reads must reuse and migrate older compression profiles");
        var surface=read(reader,terrain);require(surface!=null&&surface.data().treeRegion()==null,"Tree and terrain records must not collide for the same TileKey");surface.close();close(reader);
        require(Files.notExists(save.resolve("faraway-cache").resolve(overworldFile(NONE))),"Migrated tree rows must release old profile files through the normal cache path");
        reader=new LodDiskCache(save,cfg::get);require(reader.readShared(key,()->true).get(5,TimeUnit.SECONDS)!=null,"A migrated tree region must reopen");reader.clear().get(5,TimeUnit.SECONDS);close(reader);
        require(Files.notExists(save.resolve("faraway-cache")),"Cache clear must remove tree-region data without recreating the directory");
    }

    private static void checkLegacySurfacePayload()throws Exception {
        var key=key(0).tile();var original=payload(key);
        var samples=TileCacheData.class.getDeclaredMethod("writeSamples",java.io.DataOutputStream.class,SurfaceSample[].class,java.util.Map.class);samples.setAccessible(true);
        var structures=TileCacheData.class.getDeclaredMethod("writeStructures",java.io.DataOutputStream.class,java.util.Map.class,java.util.Map.class);structures.setAccessible(true);
        for(boolean smooth:new boolean[]{false,true}){
            var bytes=new java.io.ByteArrayOutputStream();var out=new java.io.DataOutputStream(bytes);var palette=new java.util.HashMap<net.minecraft.world.level.block.state.BlockState,Integer>();
            out.writeInt(1);out.writeInt(original.seaLevel());out.writeInt(original.maximumY());samples.invoke(null,out,original.cells(),palette);out.writeBoolean(smooth);
            if(smooth){var halo=new SurfaceSample[2*(key.blocks()/key.spacing()+2)+1];Arrays.fill(halo,original.cells()[0]);samples.invoke(null,out,halo,palette);}
            out.writeBoolean(original.plane()!=null);if(original.plane()!=null){out.writeInt(original.plane().planeY());out.write(original.plane().rgba());}
            structures.invoke(null,out,original.structures(),palette);out.close();var decoded=TileCacheData.decode(key,bytes.toByteArray());
            require(Arrays.equals(decoded.cells(),original.cells())&&decoded.maximumY()==original.maximumY(),"Old terrain cache must remain usable without resampling");
            require(Arrays.equals(decoded.plane().rgba(),original.plane().rgba())&&decoded.structures().equals(original.structures()),"Retired smooth fields must not shift plane/structure decoding");
        }
    }

    private static void checkBlockPalette(Path file)throws Exception {
        var palette=new BlockPalette(file);if(Files.exists(file))throw new AssertionError("Palette must be lazy");
        var grass=Blocks.GRASS_BLOCK.defaultBlockState();var wood=Blocks.OAK_PLANKS.defaultBlockState();
        if(!Arrays.equals(palette.intern(java.util.List.of(grass,wood)),new int[]{0,1}))throw new AssertionError("Palette identities must start at zero");
        var workers=java.util.concurrent.Executors.newFixedThreadPool(4);
        try {var futures=new java.util.ArrayList<java.util.concurrent.Future<int[]>>();for(int i=0;i<32;i++)futures.add(workers.submit(()->palette.intern(java.util.List.of(wood,grass,Blocks.STONE.defaultBlockState()))));for(var f:futures)if(!Arrays.equals(f.get(),new int[]{1,0,2}))throw new AssertionError("Concurrent palette assignment changed IDs");}finally{workers.shutdown();}
        Files.write(file,new byte[]{0,0},java.nio.file.StandardOpenOption.APPEND);
        var reopened=new BlockPalette(file);if(!Arrays.equals(reopened.intern(java.util.List.of(Blocks.STONE.defaultBlockState(),grass,Blocks.DIRT.defaultBlockState())),new int[]{2,0,3}))throw new AssertionError("Palette must preserve IDs and recover a truncated append");
        var next=new BlockPalette(file);if(!Arrays.equals(next.intern(java.util.List.of(Blocks.DIRT.defaultBlockState())),new int[]{3}))throw new AssertionError("Recovered palette append must be durable");
        palette.invalidate();try{palette.intern(java.util.List.of(grass));throw new AssertionError("Old session palette remained writable");}catch(java.util.concurrent.CancellationException expected){}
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
        require(hit.data().plane().materials()==null,"Disk payload must not persist runtime atlas material IDs");
        var restoredPlane=hit.data().plane().withMaterials(hit.data().cells(),()->false);
        require(restoredPlane.materials()!=null && Arrays.equals(restoredPlane.rgba(),original.plane().rgba()),"Cached canonical samples must rebuild plane metadata without changing baked colors");
        require(Arrays.equals(hit.data().cells(),original.cells()),"Surface samples and material states must round trip");
        require(java.nio.ByteBuffer.wrap(hit.data().encode()).getInt()==3,"New cache rows must use the surface-only payload");
        require(hit.data().structures().equals(original.structures()),"Structure block states must round trip");
        close(cache);
        require(sql(directory.resolve(overworldFile(NONE)),"SELECT count(*) FROM tiles")==1,
            "The benchmark read must leave its tile in the old profile while the normal read migrates");
        require(sql(directory.resolve(overworldFile(NONE)),"PRAGMA freelist_count")>0,"Migrated SQLite pages should become reusable in the old profile");
        require(sql(directory.resolve(overworldFile(LZ4)),"SELECT last_access FROM tiles")>0,"Successful read should carry its timestamp to the new profile");

        settings.set(config(ZSTD,4));
        cache=new LodDiskCache(save,settings::get);
        require(read(cache,first)!=null && read(cache,second)!=null,"Reads must fall back to older profiles");
        close(cache);
        require(Files.notExists(directory.resolve(overworldFile(NONE))) && Files.notExists(directory.resolve(overworldFile(LZ4))),
            "Empty old profile files should be removed");

        cache=new LodDiskCache(save,settings::get);
        require(read(cache,first)!=null && read(cache,second)!=null,"Zstd rows must reopen and decode");
        var tile=new TileKey(0,0,1,1);
        var endKey=new LodDiskCache.Key("minecraft:the_end","same-scope",tile);
        var netherKey=new LodDiskCache.Key("minecraft:the_nether","same-scope",tile);
        int stride=tile.blocks()/tile.spacing()+2,columns=stride*stride;
        var offsets=new int[columns+1];
        Arrays.fill(offsets,stride+2,offsets.length,1);
        var end=new dev.faraway.k7q4m9.lod.tiles.DimensionTile.End(offsets,new short[]{(short)(64<<8|40)});
        var empty=TileCacheData.dimension(new dev.faraway.k7q4m9.lod.tiles.DimensionTile.End(new int[columns+1],new short[0]),java.util.Map.of());
        var emptyBytes=empty.encode();
        require(emptyBytes.length<32,"An empty End tile must use a constant-sized payload");
        require(TileCacheData.decode(tile,emptyBytes).dimension() instanceof dev.faraway.k7q4m9.lod.tiles.DimensionTile.End decodedEmpty
            && decodedEmpty.intervals().length==0 && decodedEmpty.offsets().length==columns+1,"Empty End tiles must retain their grid on decode");
        var stackedOffsets=new int[columns+1];Arrays.fill(stackedOffsets,stride+2,stackedOffsets.length,2);
        var stacked=new dev.faraway.k7q4m9.lod.tiles.DimensionTile.End(stackedOffsets,new short[]{(short)(13<<8|10),(short)(22<<8|20)});
        var endBuilder=new dev.faraway.k7q4m9.lod.mesh.DimensionMeshBuilder();
        for(boolean binary:new boolean[]{false,true})for(var format:dev.faraway.k7q4m9.lod.mesh.TileMesh.Format.values()){
            var stackedMesh=endBuilder.build(tile,stacked,()->false,binary,format);
            require(stackedMesh.triangleCount()==24 && stackedMesh.minY()==10 && stackedMesh.maxY()==22,"End meshes must preserve both islands, lower faces and vertical bounds");
        }
        var solid=new long[columns*2];
        var lava=new long[solid.length];
        solid[(stride+1)*2]=1;
        lava[(stride+1)*2]=2;
        int lavaCell=(stride+1)*128+1;
        var netherMaterials=new byte[columns*64];
        int flowing=dev.faraway.k7q4m9.lod.tiles.DimensionTile.Nether.FLOWING_LAVA;
        netherMaterials[lavaCell>>>1]=(byte)(flowing<<4);
        var nether=new dev.faraway.k7q4m9.lod.tiles.DimensionTile.Nether(1,solid,lava,netherMaterials);
        cache.write(endKey,cache.epoch(),TileCacheData.dimension(end,java.util.Map.of()),1.0);
        cache.write(netherKey,cache.epoch(),TileCacheData.dimension(nether,java.util.Map.of()),2.0);
        close(cache);
        var endFile=directory.resolve("minecraft.the_end.zstd-fast-10.sqlite");
        var netherFile=directory.resolve("minecraft.the_nether.zstd-fast-10.sqlite");
        require(Files.exists(endFile) && Files.exists(netherFile),"Each dimension must have its own database");
        require(sql(netherFile,"SELECT dimension='minecraft:the_nether' FROM cache_meta")==1,"Database metadata must identify its dimension");
        Files.writeString(directory.resolve("lod-none.sqlite"),"obsolete");
        Files.writeString(Files.createDirectories(directory.resolve("temp").resolve("benchmark")).resolve("data"),"test");
        cache=new LodDiskCache(save,settings::get);
        var endHit=read(cache,endKey);
        var netherHit=read(cache,netherKey);
        require(endHit!=null && endHit.data().dimension() instanceof dev.faraway.k7q4m9.lod.tiles.DimensionTile.End decodedEnd
            && Arrays.equals(decodedEnd.offsets(),offsets) && Arrays.equals(decodedEnd.intervals(),end.intervals()),
            "End intervals must round trip and use only the End database");
        require(netherHit!=null && netherHit.data().dimension() instanceof dev.faraway.k7q4m9.lod.tiles.DimensionTile.Nether decodedNether
            && Arrays.equals(decodedNether.solid(),solid) && Arrays.equals(decodedNether.lava(),lava)
            && decodedNether.state(stride+1,1)==flowing,
            "Nether occupancy must round trip and use only the Nether database");
        var builder=new dev.faraway.k7q4m9.lod.mesh.DimensionMeshBuilder();
        var endMesh=builder.build(tile,endHit.data().dimension(),() -> false);
        require(endMesh.triangleCount()==12 && endMesh.minY()==40 && endMesh.maxY()==64,
            "An isolated End interval must retain its top, underside and four walls");
        var netherMesh=builder.build(tile,netherHit.data().dimension(),() -> false);
        require(netherMesh.triangleCount()==20 && netherMesh.minY()==0 && netherMesh.maxY()==2,
            "Adjacent solid and lava cells must omit their hidden shared faces");
        var vertices=netherMesh.vertices().order(java.nio.ByteOrder.nativeOrder());
        int flowMaterial=dev.faraway.k7q4m9.lod.mesh.TextureMaterial.lavaFace(3,false);
        for(int i=0;i<vertices.capacity();i+=16) {
            if(vertices.getFloat(i+4)==2)
                require(Byte.toUnsignedInt(vertices.get(i+15))==flowMaterial+1,"Flowing lava must use the flow sprite");
        }
        require(dev.faraway.k7q4m9.lod.mesh.TextureMaterial.sprite(flowMaterial).getPath().equals("block/lava_flow")
            && dev.faraway.k7q4m9.lod.mesh.TextureMaterial.sprite(dev.faraway.k7q4m9.lod.mesh.TextureMaterial.lavaFace(3,true))
                .getPath().equals("block/lava_still"),"Lava source caps and flowing faces need separate atlas sprites");
        require(read(cache,key(1000))==null && cache.hudStats().misses()>0,"A missing tile must count as a cache miss");
        long stale=cache.epoch();
        cache.resetMetrics().get(5,TimeUnit.SECONDS);
        var reset=cache.hudStats();
        require(reset.hits()==0 && reset.misses()==0 && reset.reads().tilesPerSecond()==0 && reset.writes().tilesPerSecond()==0
            && reset.read().queueMs()==0 && reset.read().queryBatchMs()==0 && reset.read().decodeMs()==0
            && reset.encodeMs()==0 && reset.commitBatchMs()==0,"Reset must clear the cache HUD counters and timing windows");
        require(cache.epoch()==stale && read(cache,endKey)!=null,"Resetting metrics must preserve cached tiles");
        cache.clear().get(5,TimeUnit.SECONDS);
        cache.write(first,stale,original,7.0);
        require(read(cache,first)==null,"A read after clearing must miss");
        close(cache);
        require(Files.notExists(directory),"Clearing must remove the full directory and reject stale writes");
        require("untouched".equals(Files.readString(worldData)),"The world save must remain intact");
    }

    private static void checkQuotaShrink(Path save) throws Exception {
        var settings=new AtomicReference<>(config(NONE,4));
        var file=save.resolve("faraway-cache").resolve(overworldFile(NONE));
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
        var active=directory.resolve(overworldFile(LZ4));
        require(Files.notExists(directory.resolve(overworldFile(NONE))),"Quota pressure must evict the older profile first");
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

    private static String overworldFile(Profile profile) {
        return "minecraft.overworld."+profile.profileName()+".sqlite";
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
        return new TileCacheData(63,64,cells,new PlaneTile(key,63,side,rgba),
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
