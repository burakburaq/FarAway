package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Future;
import dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Kind;

import java.util.LinkedHashMap;
import java.util.concurrent.*;
import java.util.function.Supplier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.ticks.ProtoChunkTicks;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ProtoChunk;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStep;

/** Immutable section snapshots; each caller receives a private mutable chunk. */
public final class DetachedTerrainCache {
    private static final long ESTIMATED_BYTES=512L*1024;
    private static final java.util.EnumSet<Heightmap.Types> MAPS=java.util.EnumSet.of(Heightmap.Types.OCEAN_FLOOR_WG,Heightmap.Types.WORLD_SURFACE_WG,
        Heightmap.Types.MOTION_BLOCKING,Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,Heightmap.Types.OCEAN_FLOOR,Heightmap.Types.WORLD_SURFACE);
    private record Snapshot(LevelChunkSection[] sections,java.util.Map<Heightmap.Types,long[]> heightmaps) {}
    private record Key(long chunk,boolean adapted) {
        @Override public String toString() { return "chunk "+ChunkPos.unpack(chunk)+(adapted?" adapted":""); }
    }
    private final LinkedHashMap<Key,Future<Snapshot>> entries=new LinkedHashMap<>(64,.75f,true);
    private final java.util.HashMap<Key,Long> lastUsed=new java.util.HashMap<>();
    private final java.util.concurrent.atomic.LongAdder hits=new java.util.concurrent.atomic.LongAdder(),misses=new java.util.concurrent.atomic.LongAdder();
    public ProtoChunk get(ChunkPos pos,WorldDefinition world,PalettedContainerFactory containers,long limit,boolean adapted,Supplier<ProtoChunk> build) {
        var key=new Key(pos.pack(),adapted); Future<Snapshot> future; boolean owner=false;
        synchronized(this) {
            lastUsed.put(key,System.nanoTime());
            future=entries.get(key);
            if(future==null) { future=new Future<>(); entries.put(key,future); owner=true; misses.increment(); }
            else hits.increment();
        }
        if(owner) {
            try {
                Snapshot snapshot;
                try(var guard=CachePause.producing();var profile=future.build(Kind.DETACHED_TERRAIN)) {
                    var built=build.get();
                    var source=built.getSections();
                    var sections=new LevelChunkSection[source.length];
                    // The producer transfers its private scratch chunk; only consumers need mutable copies.
                    System.arraycopy(source,0,sections,0,source.length);
                    var missing=java.util.EnumSet.copyOf(MAPS);missing.removeIf(built::hasPrimedHeightmap);
                    if(!missing.isEmpty())Heightmap.primeHeightmaps(built,missing);
                    var heightmaps=new java.util.EnumMap<Heightmap.Types,long[]>(Heightmap.Types.class);
                    for(var type:MAPS) heightmaps.put(type,built.getOrCreateHeightmapUnprimed(type).getRawData().clone());
                    snapshot=new Snapshot(sections,heightmaps);
                }
                future.complete(snapshot);
                synchronized(this) {
                    var it=entries.entrySet().iterator();
                    while((long)entries.size()*ESTIMATED_BYTES>limit && it.hasNext()) {
                        var e=it.next(); if(e.getKey().equals(key) || !e.getValue().isDone()) continue; lastUsed.remove(e.getKey()); it.remove();
                    }
                }
            } catch(Throwable error) {
                synchronized(this) { entries.remove(key,future); lastUsed.remove(key); }
                future.completeExceptionally(error);
            }
        }
        Snapshot snapshot;
        try { snapshot=owner?future.join():future.read(Kind.DETACHED_TERRAIN,key); }
        catch(CompletionException error) {
            if(error.getCause() instanceof RuntimeException runtime) throw runtime;
            throw error;
        }
        var sections=new LevelChunkSection[snapshot.sections().length];
        for(int i=0;i<sections.length;i++){var section=snapshot.sections()[i];sections[i]=section.hasOnlyAir()
            ?new LevelChunkSection(containers.createForBlockStates(),section.getBiomes().copy()):section.copy();}
        var result=new ProtoChunk(pos,UpgradeData.EMPTY,sections,new ProtoChunkTicks<>(),new ProtoChunkTicks<>(),world.heights(),containers,null);
        result.setPersistedStatus(ChunkStatus.TERRAIN);
        for(var type:MAPS) result.setHeightmap(type,snapshot.heightmaps().get(type));
        return result;
    }
    public synchronized void clear() { entries.clear(); lastUsed.clear(); }
    public synchronized void expire(long now) {
        var it=entries.entrySet().iterator();
        while(it.hasNext()) { var item=it.next(); if(item.getValue().isDone() && now-lastUsed.getOrDefault(item.getKey(),now)>=10_000_000_000L) { lastUsed.remove(item.getKey()); it.remove(); } }
    }
    public synchronized String status() { return "terrainCacheHits="+hits.sum()+" terrainCacheMisses="+misses.sum()+" terrainCacheEntries="+entries.size(); }

    /** Disposable placement substrate: shared native surface profiles, shallow ground and water surfaces. */
    public static final class SurfaceTerrainBuilder {
        public static final int GROUND_DEPTH=8;
        private SurfaceTerrainBuilder() {}
        public static int bottom(int top,int minY) { return Math.max(minY,top-GROUND_DEPTH); }
        public static ProtoChunk build(ProtoChunk target,WorldTerrainSampler sampler,BooleanSupplier cancelled) {
            return build(target,sampler,sampler.placementColumns(target.getPos(),cancelled),cancelled);
        }
        static ProtoChunk build(ProtoChunk target,WorldTerrainSampler sampler,WorldTerrainSampler.Surface[] columns,BooleanSupplier cancelled) {
            var pos=new BlockPos.MutableBlockPos();int min=sampler.minY(),max=sampler.maxY();
            int ox=target.getPos().x()*16,oz=target.getPos().z()*16;
            for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
                if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                var column=columns[z*16+x];
                var sample=column.sample();
                int terrainY=sample.terrainTopY();
                if(sample.terrain()) {
                    int top=Math.min(max+1,terrainY);
                    var surface=column.state();
                    for(int y=bottom(top,min);y<top;y++) {
                        var block=y==top-1?surface:y>=top-4?Blocks.DIRT.defaultBlockState():Blocks.STONE.defaultBlockState();
                        target.setBlockState(pos.set(ox+x,y,oz+z),block,0);
                    }
                }
                if(sample.water()) {
                    int top=Math.min(max+1,sample.waterTopY());
                    for(int y=Math.max(Math.max(min,terrainY),top-2);y<top;y++) target.setBlockState(pos.set(ox+x,y,oz+z),Blocks.WATER.defaultBlockState(),0);
                }
            }
            return target;
        }
    }

    /** A detached feature region whose outer metadata dependencies can be backed by lazy terrain. */
    abstract static class ScratchWorldGenRegion extends WorldGenRegion {
        private static final ChunkStep FEATURES=
            ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);
        private final ChunkPos center;
        private final BiFunction<Integer,Integer,ProtoChunk> terrain;
        private final boolean onDemand;

        ScratchWorldGenRegion(WorldDefinition world,ChunkPos center,BiFunction<Integer,Integer,ProtoChunk> terrain,boolean onDemand) {
            super(world.sourceLevel(),holders(center,terrain,onDemand),FEATURES,terrain.apply(center.x(),center.z()));
            this.center=center;
            this.terrain=terrain;
            this.onDemand=onDemand;
        }

        private static StaticCache2D<GenerationChunkHolder> holders(ChunkPos center,BiFunction<Integer,Integer,ProtoChunk> terrain,boolean onDemand) {
            return StaticCache2D.create(center.x(),center.z(),FEATURES.directDependencies().size()-1,(x,z) -> new GenerationChunkHolder(new ChunkPos(x,z)) {
                @Override public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
                    // WorldGenRegion's eager map accepts null. Actual reads are resolved below.
                    return onDemand && status.isBefore(ChunkStatus.TERRAIN)?null:terrain.apply(x,z);
                }
                @Override protected void addSaveDependency(CompletableFuture<?> sync) {}
                @Override public int getTicketLevel() { return 0; }
                @Override public int getQueueLevel() { return 0; }
            });
        }

        @Override public ChunkAccess getChunk(int x,int z,ChunkStatus status,boolean loadOrGenerate) {
            if(onDemand) {
                int distance=center.getChessboardDistance(x,z);
                var dependencies=FEATURES.directDependencies();
                if(distance<dependencies.size() && status.isOrBefore(dependencies.get(distance))) return terrain.apply(x,z);
            }
            return super.getChunk(x,z,status,loadOrGenerate);
        }
    }
}
