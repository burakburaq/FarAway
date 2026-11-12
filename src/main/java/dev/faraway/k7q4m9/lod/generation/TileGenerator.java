package dev.faraway.k7q4m9.lod.generation;

import dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns;

import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;
import dev.faraway.k7q4m9.lod.tiles.*;
import dev.faraway.k7q4m9.lod.mesh.*;
import dev.faraway.k7q4m9.lod.planning.DirectLodPlanner;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.world.*;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;
import dev.faraway.k7q4m9.world.DetachedDecorationSampler.DecorationCache;

/** Worker-local terrain and decoration generation backed by session-shared caches. */
public final class TileGenerator implements AutoCloseable {
    private final WorldDefinition world;
    private final ExistingTreeBlocks.Storage existingTrees;
    private final DecorationCache decorationCache=new DecorationCache();
    private final DetachedTerrainCache terrainCache=new DetachedTerrainCache();
    private final ThreadLocal<WorldTerrainSampler> workerSampler;
    private final ThreadLocal<DetachedDecorationSampler> structureSampler;

    public record Request(TileKey key, boolean generateStructures, boolean generateTrees,
                          boolean opaqueLeaves, boolean stepped, boolean planes, boolean heightmaps, boolean voxels, int threshold, int cameraX, int cameraZ, int radius,
                          long[] decorationPhases, BooleanSupplier cancelled, BooleanSupplier stopped) {}

    public TileGenerator(WorldDefinition world, WorldTerrainSampler.Shared surfaceCache) {
        this.world=world;
        existingTrees=world.detachedDecorations()?new ExistingTreeBlocks.Storage(world):null;
        workerSampler=ThreadLocal.withInitial(() -> new WorldTerrainSampler(world,surfaceCache));
        structureSampler=ThreadLocal.withInitial(() -> new DetachedDecorationSampler(world,surfaceCache.structureIndex(),terrainCache,workerSampler.get()));
    }

    public WorldTerrainSampler sampler() { return workerSampler.get(); }
    public void expire(long now) { decorationCache.expire(now);terrainCache.expire(now); }
    public String status() { return terrainCache.status(); }
    public static boolean supportsStructures(TileKey key) { return key.spacing()<=8; }

    public TileMesh plane(Request request,WorldTerrainSampler sampler,SurfaceSample[] samples) {
        return TileMesh.plane(PlaneTile.fromSamples(request.key,sampler,samples,request.generateTrees,request.cancelled));
    }

    private VoxelTile.VerticalRange voxelRange(TileKey key,int maxSurfaceY) {
        var heights=world.heights();
        int minY=heights.getMinY();
        int step=Math.min(key.spacing(),16);
        int upper=Math.min(Math.incrementExact(heights.getMaxY()),Math.max(minY+step,maxSurfaceY+step));
        return new VoxelTile.VerticalRange(minY,upper,step);
    }

    public record TerrainResult(TileMesh mesh,TileRepresentationSelector.Type type,SurfaceSample[] smoothHalo) {}

    public TerrainResult terrain(Request request,WorldTerrainSampler sampler,SurfaceSample[] samples,int maxY,SurfaceSample[] cachedHalo) {
        var type=TileRepresentationSelector.select(request.key,sampler.seaLevel(),maxY,request.threshold,
            request.planes,request.heightmaps,request.voxels,false,false);
        if(type==TileRepresentationSelector.Type.NONE)throw new CancellationException();
        if(type==TileRepresentationSelector.Type.PLANE)return new TerrainResult(plane(request,sampler,samples),type,null);
        var columns=Columns.fromSamples(request.key,sampler,request.cancelled,sampler.biomeBlendEnabled(request.key.spacing()),samples);
        boolean forcedVoxel=request.voxels && !request.heightmaps && !request.planes;
        boolean inspectVolume=request.voxels && request.key.spacing()<=2 && columns.cells()<=64;
        VoxelTile volume=null;
        if(inspectVolume || forcedVoxel) {
            var range=voxelRange(request.key,maxY);
            var snapshot=inspectVolume?LoadedVoxelSnapshot.capture(world,request.key,range.minY(),range.maxY(),request.cancelled):null;
            if(snapshot!=null || forcedVoxel || !request.heightmaps) {
                volume=VoxelTile.generate(columns,range,snapshot==null?null:snapshot::state,request.cancelled);
                type=TileRepresentationSelector.select(request.key,sampler.seaLevel(),maxY,request.threshold,
                    request.planes,request.heightmaps,request.voxels,snapshot!=null,volume.exposedVolume());
            }
        }
        if(type==TileRepresentationSelector.Type.VOXEL) {
            if(volume==null) {
                volume=VoxelTile.generate(columns,voxelRange(request.key,maxY),null,request.cancelled);
            }
            return new TerrainResult(new VoxelMeshBuilder().build(volume,request.cancelled),type,null);
        }
        var builder=new HeightmapMeshBuilder();
        if(request.stepped)return new TerrainResult(builder.buildStepped(columns,request.cancelled),type,null);
        var halo=cachedHalo!=null?cachedHalo:HeightmapTile.sampleExtraHalo(request.key,sampler,request.cancelled);
        var mesh=builder.buildSmooth(HeightmapTile.fromCellSamples(request.key,samples,halo),request.cancelled);
        return new TerrainResult(mesh,TileRepresentationSelector.Type.HEIGHTMAP,halo);
    }

    public dev.faraway.k7q4m9.lod.cache.TileCacheData captureCacheTile(Request request,LodSettings.GenerationOptions options,
                                                                     boolean adapted,boolean captureStructures,
                                                                     dev.faraway.k7q4m9.lod.cache.TileCacheData cached) {
        var sampler=sampler();
        sampler.prepare(adapted,options);
        var samples=cached==null?Columns.sampleSurface(request.key,sampler,request.cancelled):cached.cells();
        int sea=sampler.seaLevel();
        int maxY=cached==null?PlaneTile.maxSurfaceY(request.key,sea,samples):cached.maximumY();
        var type=TileRepresentationSelector.select(request.key,sea,maxY,request.threshold,request.planes,
            request.heightmaps,request.voxels,false,false);
        if(type==TileRepresentationSelector.Type.NONE)throw new CancellationException();
        if(type==TileRepresentationSelector.Type.PLANE) {
            var plane=cached!=null && cached.plane()!=null?cached.plane():
                PlaneTile.fromSamples(request.key,sampler,samples,request.generateTrees,request.cancelled);
            return new dev.faraway.k7q4m9.lod.cache.TileCacheData(sea,maxY,samples,null,plane,null);
        }
        SurfaceSample[] halo=null;
        if(type==TileRepresentationSelector.Type.HEIGHTMAP && !request.stepped) {
            if(cached!=null && cached.smoothHalo()!=null)halo=cached.smoothHalo();
            else if(request.voxels && request.key.spacing()<=2 && request.key.blocks()/request.key.spacing()<=64)
                halo=terrain(request,sampler,samples,maxY,null).smoothHalo;
            else halo=HeightmapTile.sampleExtraHalo(request.key,sampler,request.cancelled);
        }
        Map<BlockPos,BlockState> blocks=captureStructures && cached!=null?cached.structures():null;
        if(captureStructures && blocks==null) {
            var structures=new java.util.concurrent.atomic.AtomicReference<Map<BlockPos,BlockState>>();
            decorations(request,sampler,false,null,structures::set,true);
            blocks=structures.get();
        }
        return new dev.faraway.k7q4m9.lod.cache.TileCacheData(sea,maxY,samples,halo,null,blocks);
    }

    public TileMesh optimize(Request request,TileMesh mesh,boolean packed,TileRepresentationSelector.Type type) {
        boolean grid=type==TileRepresentationSelector.Type.VOXEL || request.stepped;
        if(grid && packed)mesh=mesh.packQuads(request.cancelled);
        return mesh.optimize(grid && request.key.spacing()>1,request.cancelled).withRepresentation(type);
    }

    public TileMesh decorations(Request entry,WorldTerrainSampler terrain,boolean resumable,
                                Map<BlockPos,BlockState> cachedStructures,Consumer<Map<BlockPos,BlockState>> retainStructures) {
        return decorations(entry,terrain,resumable,cachedStructures,retainStructures,false);
    }

    private TileMesh decorations(Request entry,WorldTerrainSampler terrain,boolean resumable,
                                 Map<BlockPos,BlockState> cachedStructures,Consumer<Map<BlockPos,BlockState>> retainStructures,
                                 boolean payloadOnly) {
        long decorationStart=System.nanoTime();
        boolean includeStructures=entry.generateStructures && supportsStructures(entry.key);
        boolean exactTrees=entry.generateTrees && entry.key.spacing()==1;
        var sampler=includeStructures || exactTrees?structureSampler.get():null;
        int x=entry.cameraX,z=entry.cameraZ,radius=entry.radius;
        var blocks=new java.util.HashMap<net.minecraft.core.BlockPos,net.minecraft.world.level.block.state.BlockState>();
        Set<TileKey> patches;
        try(var ignored=CachePause.allow(resumable)) {
            patches=includeStructures && cachedStructures==null?WorldgenProfiler.measure(Phase.STRUCTURE_STARTS,() -> sampler.patches(entry.key)):Set.of();
        }
        long indexDone=System.nanoTime(),generatedNs=0,waitNs=0,hitNs=0,filterNs=0; int selected=0,blockCount=0,generatedCount=0,waitCount=0,hitCount=0;
        int minX=Math.max(entry.key.originX(),x-radius-32),minZ=Math.max(entry.key.originZ(),z-radius-32);
        int maxX=(int)Math.min((long)entry.key.originX()+entry.key.blocks()-1,(long)x+radius+32);
        int maxZ=(int)Math.min((long)entry.key.originZ()+entry.key.blocks()-1,(long)z+radius+32);
        for(var patch:patches) {
            if(entry.cancelled.getAsBoolean()) throw new CancellationException();
            if(!DirectLodPlanner.intersects(patch,x,z,radius)
                || patch.originX()+32<=entry.key.originX() || patch.originZ()+32<=entry.key.originZ()
                || patch.originX()>=entry.key.originX()+entry.key.blocks() || patch.originZ()>=entry.key.originZ()+entry.key.blocks()) continue;
            selected++;
            long cacheLimit=Math.max(1,dev.faraway.k7q4m9.client.LodSettings.toBytes(dev.faraway.k7q4m9.client.LodSettings.effectiveHeapGiB())/8);
            dev.faraway.k7q4m9.world.DetachedDecorationSampler.DecorationCache.TimedResult timed;
            for(;;) {
                try(var ignored=CachePause.allow(resumable)) {
                    timed=decorationCache.get(patch,true,false,terrain.scratchTerrainMode(),cacheLimit,
                        () -> sampler.generateStructures(patch,() -> entry.cancelled.getAsBoolean()));
                    break;
                }
                catch(CancellationException cancelled) { if(entry.cancelled.getAsBoolean()) throw cancelled; }
            }
            switch(timed.source()) {
                case GENERATED -> { generatedNs+=timed.nanos(); generatedCount++; }
                case HIT -> { hitNs+=timed.nanos(); hitCount++; }
                case WAITED -> { waitNs+=timed.nanos(); waitCount++; }
            }
            long phase=System.nanoTime();
            var waterTops=new int[32*32];
            java.util.Arrays.fill(waterTops,Integer.MIN_VALUE);
            try(var profilePhase=WorldgenProfiler.scope(Phase.STRUCTURE_FILTER)) {
                for(var block:timed.result().blocks().entrySet()) {
                    blockCount++;
                    if(dev.faraway.k7q4m9.lod.mesh.DecorationMeshBuilder.skipUnsupportedDecoration(block.getValue())) continue;
                    var p=block.getKey();
                    if(p.getX()<entry.key.originX() || p.getX()>=entry.key.originX()+entry.key.blocks()
                        || p.getZ()<entry.key.originZ() || p.getZ()>=entry.key.originZ()+entry.key.blocks()) continue;
                    int column=(p.getZ()-patch.originZ())*32+p.getX()-patch.originX();
                    int waterTop=waterTops[column];
                    if(waterTop==Integer.MIN_VALUE) {
                        var surface=terrain.placementSurface(p.getX(),p.getZ());
                        waterTops[column]=waterTop=surface.water()?surface.waterTopY():Integer.MIN_VALUE+1;
                    }
                    if(p.getY()+1<=waterTop) continue;
                    blocks.put(p,block.getValue());
                }
            }
            filterNs+=System.nanoTime()-phase;
        }
        if(cachedStructures!=null)blocks.putAll(cachedStructures);
        else if(includeStructures && retainStructures!=null)retainStructures.accept(Map.copyOf(blocks));
        if(payloadOnly)return null;
        if(exactTrees) {
            long vegetationStart=System.nanoTime();
            try(var phase=WorldgenProfiler.scope(Phase.TREES)) {
                exactTreeBlocks(entry,sampler,terrain.scratchTerrainMode(),includeStructures,minX,minZ,maxX,maxZ,resumable).forEach(blocks::putIfAbsent);
            }
            entry.decorationPhases[6]=System.nanoTime()-vegetationStart;
        }

        long meshStart=System.nanoTime();
        var foliage=(java.util.function.IntBinaryOperator)(bx,bz) -> terrain.sample(bx,bz,entry.key.spacing()).foliageColor();
        var builder=new DecorationMeshBuilder();
        var structures=WorldgenProfiler.measure(Phase.STRUCTURE_MESH,() -> entry.stepped && entry.key.spacing()>1
            ?builder.buildGrid(entry.key,blocks,foliage,entry.cancelled)
            :builder.buildDetailed(entry.key,blocks,foliage,entry.opaqueLeaves,entry.cancelled));
        long structuresDone=System.nanoTime();
        dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway structure detail key={} indexUs={} patchGenerateUs={} patchWaitUs={} patchHitUs={} filterSurfaceUs={} structureMeshUs={} patches={} generated={} waited={} hits={} inputBlocks={} keptBlocks={} structureBytes={}",entry.key,
            (indexDone-decorationStart)/1000,generatedNs/1000,waitNs/1000,hitNs/1000,filterNs/1000,(structuresDone-meshStart)/1000,selected,generatedCount,waitCount,hitCount,blockCount,blocks.size(),structures.bytes());
        entry.decorationPhases[0]=indexDone-decorationStart;
        entry.decorationPhases[1]=generatedNs;entry.decorationPhases[2]=waitNs;entry.decorationPhases[3]=hitNs;
        entry.decorationPhases[4]=filterNs;entry.decorationPhases[5]=structuresDone-meshStart;
        var result=structures;
        if(entry.generateTrees && !exactTrees) {
            long vegetationStart=System.nanoTime();
            var vegetation=new dev.faraway.k7q4m9.lod.mesh.DecorationMeshBuilder.ApproxTreeMeshBuilder();
            try(var phase=WorldgenProfiler.scope(Phase.TREES)) {
                result=structures.append(vegetation.build(entry.key,world,terrain,x,z,radius,() -> entry.cancelled.getAsBoolean()));
            }
            entry.decorationPhases[6]=System.nanoTime()-vegetationStart;
            var stats=vegetation.stats();
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway vegetation timing key={} lod={} generationUs={} meshUs={} surfaceSamples={} candidates={} voxels={} triangles={}",entry.key,
                Integer.numberOfTrailingZeros(entry.key.spacing()),stats.generationNs()/1000,stats.meshNs()/1000,stats.surfaceSamples(),stats.candidates(),stats.voxels(),stats.triangles());
        }
        dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway decoration timing key={} exactTrees={} structuresMs={} approxTreesMs={} bytes={}",entry.key,exactTrees,
            (structuresDone-decorationStart)/1_000_000,(System.nanoTime()-structuresDone)/1_000_000,result.bytes());
        return result;
    }
    private java.util.Map<BlockPos,BlockState> exactTreeBlocks(Request entry,DetachedDecorationSampler sampler,LodSettings.ScratchTerrain scratch,
                                                          boolean structures,int minX,int minZ,int maxX,int maxZ,boolean resumable) {
        var trees=new HashMap<BlockPos,BlockState>();
        if(minX>maxX || minZ>maxZ) return trees;
        var existing=existingTrees.capture(minX,minZ,maxX,maxZ,() -> entry.cancelled.getAsBoolean());
        int size=DetachedDecorationSampler.TREE_REGION_BLOCKS,margin=DetachedDecorationSampler.TREE_WRITE_MARGIN;
        long limit=Math.max(1,LodSettings.toBytes(LodSettings.effectiveHeapGiB())/8);
        if(!existing.covers(minX,minZ,maxX,maxZ)) {
            for(int rz=Math.floorDiv(minZ-margin,size);rz<=Math.floorDiv(maxZ+margin,size);rz++)
                for(int rx=Math.floorDiv(minX-margin,size);rx<=Math.floorDiv(maxX+margin,size);rx++) {
                    if(entry.cancelled.getAsBoolean()) throw new CancellationException();
                    var region=new TileKey(rx,rz,1,size/TileKey.CELLS);
                    if(existing.covers(Math.max(minX,region.originX()-margin),Math.max(minZ,region.originZ()-margin),
                        Math.min(maxX,region.originX()+size+margin-1),Math.min(maxZ,region.originZ()+size+margin-1))) continue;
                    // The region is shared by several tiles. A camera replan can
                    // replace its first requester without invalidating the result.
                    DetachedDecorationSampler.Result result;
                    try(var ignored=CachePause.allow(resumable)) {
                        result=decorationCache.get(region,structures,true,scratch,limit,
                            () -> sampler.generateTreeRegion(region,structures,entry.stopped)).result();
                    }
                    if(entry.cancelled.getAsBoolean()) throw new CancellationException();
                    for(var block:result.blocks().entrySet()) {
                        var pos=block.getKey();
                        if(pos.getX()<minX || pos.getX()>maxX || pos.getZ()<minZ || pos.getZ()>maxZ
                            || existing.contains(pos)) continue;
                        trees.put(pos,block.getValue());
                    }
                }
        }
        existing.addTo(trees,minX,minZ,maxX,maxZ,() -> entry.cancelled.getAsBoolean());
        return trees;
    }

    @Override public void close() {
        decorationCache.clear();
        if(existingTrees!=null)existingTrees.clear();
        terrainCache.clear();
    }
}
