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
    private final TreeRegions treeRegions;
    private final WorldTerrainSampler.Shared shared;
    private final DecorationCache decorationCache=new DecorationCache();
    private final DetachedTerrainCache terrainCache=new DetachedTerrainCache();
    private final ThreadLocal<WorldTerrainSampler> workerSampler;
    private final ThreadLocal<DetachedDecorationSampler> structureSampler;

    public record Request(TileKey key, boolean generateStructures, boolean generateTrees,
                          boolean opaqueLeaves, boolean stepped, boolean planes, boolean heightmaps, boolean voxels, int threshold, int cameraX, int cameraZ, int radius,
                          long[] decorationPhases, BooleanSupplier cancelled, BooleanSupplier stopped,boolean binaryGreedy,TileMesh.Format meshFormat,TreeProgress trees,boolean transparentWater,LodSettings.VegetationOptions vegetation) {
        public Request(TileKey key,boolean generateStructures,boolean generateTrees,boolean opaqueLeaves,boolean stepped,boolean planes,boolean heightmaps,boolean voxels,int threshold,int cameraX,int cameraZ,int radius,long[] phases,BooleanSupplier cancelled,BooleanSupplier stopped,boolean binary,TileMesh.Format format){this(key,generateStructures,generateTrees,opaqueLeaves,stepped,planes,heightmaps,voxels,threshold,cameraX,cameraZ,radius,phases,cancelled,stopped,binary,format,new TreeProgress(),false,LodSettings.defaults().generation().vegetation());}
    }
    /** Retained only while a tile is paused/running; mesh arrays are immutable region-cache references. */
    public static final class TreeProgress {
        volatile TileMesh result;
        volatile Map<BlockPos,BlockState> structures;
        java.util.List<TileKey> regions=java.util.List.of();int next;
        Set<Long> structureRegions=Set.of();
        volatile java.util.concurrent.CompletableFuture<ExistingTreeBlocks> snapshot;
        volatile java.util.concurrent.CompletableFuture<ExistingTreeBlocks> volume;
        final long[] phases=new long[8];long treeNanos;
        private static long bytes(java.util.concurrent.CompletableFuture<ExistingTreeBlocks> pending){if(pending!=null&&pending.isDone()&&!pending.isCompletedExceptionally()){var data=pending.getNow(null);if(data!=null)return data.heapBytes();}return 0;}
        public long heapBytes(){var mesh=result;var blocks=structures;return 256+(mesh==null?0:mesh.heapBytes())+(blocks==null?0:96L*blocks.size())+56L*structureRegions.size()+bytes(snapshot)+bytes(volume);}
        public void clear(){result=null;structures=null;snapshot=null;volume=null;regions=java.util.List.of();structureRegions=Set.of();next=0;treeNanos=0;}
    }

    public TileGenerator(WorldDefinition world, WorldTerrainSampler.Shared surfaceCache) {
        this(world,surfaceCache,null,()->null);
    }
    public TileGenerator(WorldDefinition world, WorldTerrainSampler.Shared surfaceCache,dev.faraway.k7q4m9.lod.cache.LodDiskCache disk,java.util.function.Supplier<String> identity) {
        this.world=world;
        shared=surfaceCache;
        existingTrees=surfaceCache.sources()==null?null:surfaceCache.sources().trees;
        treeRegions=new TreeRegions(world,disk,identity);
        workerSampler=ThreadLocal.withInitial(() -> new WorldTerrainSampler(world,surfaceCache));
        structureSampler=ThreadLocal.withInitial(() -> new DetachedDecorationSampler(world,surfaceCache.structureIndex(),terrainCache,workerSampler.get()));
    }

    public WorldTerrainSampler sampler() { return workerSampler.get(); }
    public void expire(long now) { decorationCache.expire(now);terrainCache.expire(now); }
    public String status() { return terrainCache.status()+" "+treeRegions.status(); }
    public boolean hasTreeChanges(){return existingTrees!=null && (existingTrees.hasChanges() || shared.sources().blocks.hasChanges());}
    public long sourceRevision(){return shared.sources()==null?0:shared.sources().revision();}
    public boolean hasSource(TileKey key){return shared.sources()!=null&&shared.sources().possible(key);}
    public Set<Long> drainTreeChanges(){
        if(existingTrees==null)return Set.of();
        var changed=existingTrees.drainChanges();
        if(existingTrees!=shared.sources().blocks)changed.addAll(shared.sources().blocks.drainChanges());
        for(long chunk:changed)treeRegions.invalidate(chunk);
        return changed;
    }
    public static boolean supportsStructures(TileKey key) { return key.spacing()<=8; }

    public TileMesh plane(Request request,WorldTerrainSampler sampler,SurfaceSample[] samples) {
        var plane=PlaneTile.fromSamples(request.key,sampler,samples,planeCanopy(request),request.cancelled);
        return plane(request,sampler,samples,plane);
    }

    TileMesh plane(Request request,WorldTerrainSampler sampler,SurfaceSample[] samples,PlaneTile plane) {
        return TileMesh.plane(plane.withMaterials(samples,sampler,planeCanopy(request),request.cancelled)
            .withWaterBed(samples,request.transparentWater,request.cancelled));
    }

    static boolean hasWater(SurfaceSample[] samples) {
        for(var sample:samples)if(sample.water())return true;
        return false;
    }

    private VoxelTile.VerticalRange voxelRange(TileKey key,int maxSurfaceY) {
        var heights=world.heights();
        int minY=heights.getMinY();
        int step=Math.min(key.spacing(),16);
        int upper=Math.min(Math.incrementExact(heights.getMaxY()),Math.max(minY+step,maxSurfaceY+step));
        return new VoxelTile.VerticalRange(minY,upper,step);
    }

    public boolean groundPlantsEnabled(TileKey key,LodSettings.VegetationOptions vegetation) {
        return world.detachedDecorations() && !world.volumeTerrain() && shared.groundPlants(vegetation.plants())
            && key.spacing()<=(1<<vegetation.plantMaxLod());
    }

    private boolean detailedTrees(Request request) {
        return !world.volumeTerrain() && request.generateTrees && request.key.spacing()<=(1<<request.vegetation.treeMaxLod());
    }

    boolean registeredTrees(LodSettings.TreeGeneration mode){return shared.registeredTrees(mode);}
    private boolean planeCanopy(Request request) {
        return request.generateTrees && !(planeSupportsDecorations(request) && detailedTrees(request) && registeredTrees(request.vegetation.trees()));
    }

    private static boolean planeSupportsDecorations(Request request){return request.heightmaps || request.voxels;}

    boolean planeDecorationsNeeded(Request request) {
        return planeSupportsDecorations(request) && (groundPlantsEnabled(request.key,request.vegetation)
            || detailedTrees(request) && registeredTrees(request.vegetation.trees()));
    }

    TileMesh planeDecorations(Request request,WorldTerrainSampler terrain,boolean resumable) {
        return decorations(request,terrain,resumable,null,null,false,true);
    }

    public record TerrainResult(TileMesh mesh,TileRepresentationSelector.Type type) {}

    public TerrainResult terrain(Request request,WorldTerrainSampler sampler,SurfaceSample[] samples,
                                 PlaneTile.SurfaceHeights heights,SurfaceSample[] cachedHalo) {
        int deviation=heights.deviation(request.transparentWater);
        int maxY=heights.maximumY();
        var type=TileRepresentationSelector.select(request.key,deviation,request.threshold,
            request.planes,request.heightmaps,request.voxels,false,false);
        if(type==TileRepresentationSelector.Type.NONE)throw new CancellationException();
        if(type==TileRepresentationSelector.Type.PLANE)return new TerrainResult(plane(request,sampler,samples),type);
        var columns=Columns.fromSamples(request.key,sampler,request.cancelled,sampler.biomeBlendEnabled(request.key.spacing()),samples,
            request.transparentWater && hasWater(samples));
        boolean forcedVoxel=request.voxels && !request.heightmaps && !request.planes;
        boolean inspectVolume=!world.surfaceOnlyOverworld() && request.voxels && request.key.spacing()<=2 && columns.cells()<=64;
        VoxelTile volume=null;
        if(inspectVolume || forcedVoxel) {
            var range=voxelRange(request.key,maxY);
            ExistingTreeBlocks snapshot=null;
            if(inspectVolume){if(request.trees.volume==null)request.trees.volume=sampler.volumeSource(request.key,request.cancelled);CachePause.waitFor(request.trees.volume);snapshot=WorldgenProfiler.await(request.trees.volume::join);}
            if(snapshot!=null || forcedVoxel || !request.heightmaps) {
                volume=VoxelTile.generate(columns,range,snapshot==null?null:snapshot::state,request.cancelled);
                type=TileRepresentationSelector.select(request.key,deviation,request.threshold,
                    request.planes,request.heightmaps,request.voxels,snapshot!=null,volume.exposedVolume());
            }
        }
        if(type==TileRepresentationSelector.Type.VOXEL) {
            if(volume==null) {
                volume=VoxelTile.generate(columns,voxelRange(request.key,maxY),null,request.cancelled);
            }
            return new TerrainResult(new VoxelMeshBuilder().build(volume,request.cancelled,request.binaryGreedy,request.meshFormat,sampler.blockTint(Map.of())),type);
        }
        var builder=new HeightmapMeshBuilder();
        return new TerrainResult(builder.buildStepped(columns,request.cancelled,request.binaryGreedy,request.meshFormat,sampler.blockTint(Map.of())),type);
    }

    public dev.faraway.k7q4m9.lod.cache.TileCacheData captureCacheTile(Request request,LodSettings.GenerationOptions options,
                                                                     boolean adapted,boolean captureStructures,
                                                                     dev.faraway.k7q4m9.lod.cache.TileCacheData cached) {
        var sampler=sampler();
        sampler.prepare(adapted,options);
        if(world.volumeTerrain())return dimensionData(request,sampler,cached);
        var samples=cached==null?Columns.sampleSurface(request.key,sampler,request.cancelled):cached.cells();
        int sea=sampler.seaLevel();
        var heights=PlaneTile.surfaceHeights(request.key,sea,samples);
        int maxY=heights.maximumY();
        var type=TileRepresentationSelector.select(request.key,heights.deviation(request.transparentWater),request.threshold,request.planes,
            request.heightmaps,request.voxels,false,false);
        if(type==TileRepresentationSelector.Type.NONE)throw new CancellationException();
        if(type==TileRepresentationSelector.Type.PLANE) {
            var plane=cached!=null && cached.plane()!=null?cached.plane():
                PlaneTile.fromSamples(request.key,sampler,samples,planeCanopy(request),request.cancelled);
            return new dev.faraway.k7q4m9.lod.cache.TileCacheData(sea,maxY,samples,plane,null);
        }
        SurfaceSample[] halo=null;
        Map<BlockPos,BlockState> blocks=captureStructures && cached!=null?cached.structures():null;
        if(captureStructures && blocks==null) {
            var structures=new java.util.concurrent.atomic.AtomicReference<Map<BlockPos,BlockState>>();
            decorations(request,sampler,false,null,structures::set,true,false);
            blocks=structures.get();
        }
        return new dev.faraway.k7q4m9.lod.cache.TileCacheData(sea,maxY,samples,null,blocks);
    }

    public TileRepresentationSelector.Type dimensionType() {
        return world.terrainShape()==WorldDefinition.TerrainShape.END
            ?TileRepresentationSelector.Type.HEIGHTMAP:TileRepresentationSelector.Type.VOXEL;
    }

    public dev.faraway.k7q4m9.lod.cache.TileCacheData dimensionData(Request request,WorldTerrainSampler terrain,
                        dev.faraway.k7q4m9.lod.cache.TileCacheData cached) {
        if(cached!=null && cached.dimension()!=null)return cached;
        boolean islands=world.terrainShape()==WorldDefinition.TerrainShape.END;
        var end=islands?WorldgenProfiler.measure(Phase.NOISE,()->terrain.sampleEnd(request.key,request.cancelled)):null;
        var volume=end==null?WorldgenProfiler.measure(Phase.NOISE,() -> terrain.sampleDimension(request.key,request.cancelled)):end.terrain();
        var blocks=new HashMap<BlockPos,BlockState>();
        boolean authoritative=end!=null && end.covers(request.key);
        if(!authoritative && request.generateStructures && supportsStructures(request.key))
            decorations(request,terrain,false,null,blocks::putAll,true,false);
        if(!authoritative && request.key.spacing()<=(islands?4:2) && (islands || request.generateTrees)) {
            int minX=request.key.originX(),minZ=request.key.originZ(),maxX=minX+request.key.blocks()-1,maxZ=minZ+request.key.blocks()-1;
            var sampler=structureSampler.get();
            int size=DetachedDecorationSampler.TREE_REGION_BLOCKS,margin=DetachedDecorationSampler.TREE_WRITE_MARGIN;
            long limit=Math.max(1,LodSettings.toBytes(LodSettings.effectiveHeapGiB())/8);
            for(int z=Math.floorDiv(minZ-margin,size);z<=Math.floorDiv(maxZ+margin,size);z++)
                for(int x=Math.floorDiv(minX-margin,size);x<=Math.floorDiv(maxX+margin,size);x++) {
                    if(request.cancelled.getAsBoolean())throw new CancellationException();
                    var region=new TileKey(x,z,1,size/TileKey.CELLS);
                    var result=decorationCache.get(region,request.generateStructures,islands?request.generateTrees:true,terrain.scratchTerrainMode(),limit,
                        () -> islands?sampler.generateEndRegion(region,request.generateStructures,request.generateTrees,request.stopped)
                            :sampler.generateTreeRegion(region,request.generateStructures,request.stopped)).result();
                    for(var block:result.blocks().entrySet()) {
                        var pos=block.getKey();
                        if(pos.getX()<minX || pos.getX()>maxX || pos.getZ()<minZ || pos.getZ()>maxZ)continue;
                        if(request.generateTrees || block.getValue().is(net.minecraft.world.level.block.Blocks.END_STONE))
                            blocks.putIfAbsent(pos,block.getValue());
                    }
                }
        }
        if(end!=null){end.replaceSources(blocks);if(!request.generateTrees)blocks.entrySet().removeIf(e->e.getValue().is(net.minecraft.world.level.block.Blocks.CHORUS_PLANT)||e.getValue().is(net.minecraft.world.level.block.Blocks.CHORUS_FLOWER));}
        return dev.faraway.k7q4m9.lod.cache.TileCacheData.dimension(volume,Map.copyOf(blocks));
    }

    public TileMesh dimensionMesh(Request request,dev.faraway.k7q4m9.lod.cache.TileCacheData data) {
        var mesh=new dev.faraway.k7q4m9.lod.mesh.DimensionMeshBuilder().build(request.key,data.dimension(),request.cancelled,request.binaryGreedy,request.meshFormat);
        if(data.structures()!=null && !data.structures().isEmpty()) {
            var builder=new DecorationMeshBuilder();
            mesh=mesh.append(request.key.spacing()==1
                ?builder.buildDetailed(request.key,data.structures(),(x,z) -> 0xffffff,request.opaqueLeaves,request.cancelled,request.binaryGreedy,request.meshFormat)
                :builder.buildGrid(request.key,data.structures(),(x,z) -> 0xffffff,request.cancelled,request.binaryGreedy,request.meshFormat));
        }
        return mesh;
    }

    public TileMesh optimize(Request request,TileMesh mesh,TileRepresentationSelector.Type type) {
        if(mesh.bytes()==0)return mesh.withRepresentation(type);
        boolean grid=type==TileRepresentationSelector.Type.VOXEL || request.stepped;
        return mesh.optimize(grid && request.key.spacing()>1,request.cancelled).withRepresentation(type);
    }

    public TileMesh decorations(Request entry,WorldTerrainSampler terrain,boolean resumable,
                                Map<BlockPos,BlockState> cachedStructures,Consumer<Map<BlockPos,BlockState>> retainStructures) {
        return decorations(entry,terrain,resumable,cachedStructures,retainStructures,false,false);
    }

    private TileMesh decorations(Request entry,WorldTerrainSampler terrain,boolean resumable,
                                 Map<BlockPos,BlockState> cachedStructures,Consumer<Map<BlockPos,BlockState>> retainStructures,
                                 boolean payloadOnly,boolean vegetationOnly) {
        long decorationStart=System.nanoTime();
        boolean includeStructures=!vegetationOnly && entry.generateStructures && supportsStructures(entry.key);
        boolean registered=terrain.registeredTrees(entry.vegetation.trees());
        boolean exactTrees=detailedTrees(entry) && (!vegetationOnly || registered);
        boolean plants=!payloadOnly && groundPlantsEnabled(entry.key,entry.vegetation);
        var selection=new DetachedDecorationSampler.Vegetation(exactTrees,registered,
            plants?entry.vegetation.plants():LodSettings.GroundPlants.OFF);
        var sampler=includeStructures || exactTrees || plants?structureSampler.get():null;
        if(!payloadOnly&&(exactTrees||plants)&&entry.trees.result!=null){
            if(includeStructures&&retainStructures!=null)retainStructures.accept(entry.trees.structures);
            System.arraycopy(entry.trees.phases,0,entry.decorationPhases,0,8);
            return finishTrees(entry,terrain,sampler,includeStructures,resumable,selection);
        }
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
            var hiddenBelow=new int[32*32];
            java.util.Arrays.fill(hiddenBelow,Integer.MIN_VALUE);
            try(var profilePhase=WorldgenProfiler.scope(Phase.STRUCTURE_FILTER)) {
                for(var block:timed.result().blocks().entrySet()) {
                    blockCount++;
                    if(dev.faraway.k7q4m9.lod.mesh.DecorationMeshBuilder.skipUnsupportedDecoration(block.getValue())) continue;
                    var p=block.getKey();
                    if(p.getX()<entry.key.originX() || p.getX()>=entry.key.originX()+entry.key.blocks()
                        || p.getZ()<entry.key.originZ() || p.getZ()>=entry.key.originZ()+entry.key.blocks()) continue;
                    if(world.volumeTerrain()) { blocks.put(p,block.getValue());continue; }
                    int column=(p.getZ()-patch.originZ())*32+p.getX()-patch.originX();
                    int cutoff=hiddenBelow[column];
                    if(cutoff==Integer.MIN_VALUE) {
                        var surface=terrain.placementSurface(p.getX(),p.getZ());
                        cutoff=surface.water()?surface.waterTopY():Integer.MIN_VALUE+1;
                        if(world.surfaceOnlyOverworld() && surface.terrain()){
                            // Keep a foundation skirt and any side facing a lower terrain column.
                            int bx=p.getX(),bz=p.getZ(),floor=surface.terrainTopY()-4;
                            floor=Math.min(floor,terrain.placementSurface(bx-1,bz).terrainTopY());
                            floor=Math.min(floor,terrain.placementSurface(bx+1,bz).terrainTopY());
                            floor=Math.min(floor,terrain.placementSurface(bx,bz-1).terrainTopY());
                            floor=Math.min(floor,terrain.placementSurface(bx,bz+1).terrainTopY());
                            cutoff=Math.max(cutoff,floor);
                        }
                        hiddenBelow[column]=cutoff;
                    }
                    if(p.getY()+1<=cutoff) continue;
                    blocks.put(p,block.getValue());
                }
            }
            filterNs+=System.nanoTime()-phase;
        }
        if(cachedStructures!=null)blocks.putAll(cachedStructures);
        else if(includeStructures && retainStructures!=null)retainStructures.accept(Map.copyOf(blocks));
        if(payloadOnly)return null;
        long meshStart=System.nanoTime();
        var foliage=(java.util.function.IntBinaryOperator)(bx,bz) -> terrain.sample(bx,bz,entry.key.spacing()).foliageColor();
        var builder=new DecorationMeshBuilder();
        var tint=terrain.blockTint(blocks);
        var structures=WorldgenProfiler.measure(Phase.STRUCTURE_MESH,() -> entry.stepped && entry.key.spacing()>1
            ?builder.buildGrid(entry.key,blocks,foliage,entry.cancelled,entry.binaryGreedy,entry.meshFormat,tint)
            :builder.buildDetailed(entry.key,blocks,foliage,entry.opaqueLeaves,entry.cancelled,entry.binaryGreedy,entry.meshFormat,tint));
        long structuresDone=System.nanoTime();
        dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway structure detail key={} indexUs={} patchGenerateUs={} patchWaitUs={} patchHitUs={} filterSurfaceUs={} structureMeshUs={} patches={} generated={} waited={} hits={} inputBlocks={} keptBlocks={} structureBytes={}",entry.key,
            (indexDone-decorationStart)/1000,generatedNs/1000,waitNs/1000,hitNs/1000,filterNs/1000,(structuresDone-meshStart)/1000,selected,generatedCount,waitCount,hitCount,blockCount,blocks.size(),structures.bytes());
        entry.decorationPhases[0]=indexDone-decorationStart;
        entry.decorationPhases[1]=generatedNs;entry.decorationPhases[2]=waitNs;entry.decorationPhases[3]=hitNs;
        entry.decorationPhases[4]=filterNs;entry.decorationPhases[5]=structuresDone-meshStart;
        var result=structures;
        if(!plants && !registered && exactTrees && blocks.isEmpty() && terrain.approximateSeedTrees(entry.key))exactTrees=false;
        if(!exactTrees && entry.generateTrees && !vegetationOnly) {
            long vegetationStart=System.nanoTime();
            var vegetation=new DecorationMeshBuilder.ApproxTreeMeshBuilder();
            try(var phase=WorldgenProfiler.scope(Phase.TREES)) {
                result=structures.append(vegetation.build(entry.key,world,terrain,x,z,radius,entry.cancelled,entry.binaryGreedy,
                    entry.meshFormat,!detailedTrees(entry)));
            }
            entry.decorationPhases[6]=System.nanoTime()-vegetationStart;
            var stats=vegetation.stats();
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway vegetation timing key={} lod={} generationUs={} meshUs={} surfaceSamples={} candidates={} voxels={} triangles={}",entry.key,
                Integer.numberOfTrailingZeros(entry.key.spacing()),stats.generationNs()/1000,stats.meshNs()/1000,stats.surfaceSamples(),stats.candidates(),stats.voxels(),stats.triangles());
        }
        if(exactTrees || plants) {
            entry.trees.result=result;entry.trees.structures=Map.copyOf(blocks);
            if(entry.key.spacing()>1){
                var occupied=new java.util.HashSet<Long>();
                for(var block:blocks.keySet()){
                    for(int rz=(block.getZ()-24)>>6;rz<=(block.getZ()+24)>>6;rz++)
                        for(int rx=(block.getX()-24)>>6;rx<=(block.getX()+24)>>6;rx++)
                            occupied.add(net.minecraft.world.level.ChunkPos.pack(rx,rz));
                }
                entry.trees.structureRegions=occupied;
            }
            var regions=new java.util.ArrayList<TileKey>();for(int rz=Math.floorDiv(minZ,64);rz<=Math.floorDiv(maxZ,64);rz++)for(int rx=Math.floorDiv(minX,64);rx<=Math.floorDiv(maxX,64);rx++)regions.add(new TileKey(rx,rz,1,2));
            entry.trees.regions=java.util.List.copyOf(regions);System.arraycopy(entry.decorationPhases,0,entry.trees.phases,0,8);
            result=finishTrees(entry,terrain,sampler,includeStructures,resumable,selection);
        }
        dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway decoration timing key={} exactTrees={} structuresMs={} treesMs={} bytes={}",entry.key,exactTrees,
            (structuresDone-decorationStart)/1_000_000,(System.nanoTime()-structuresDone)/1_000_000,result.bytes());
        return result;
    }
    private TileMesh finishTrees(Request entry,WorldTerrainSampler terrain,DetachedDecorationSampler sampler,boolean structures,boolean resumable,
                                 DetachedDecorationSampler.Vegetation selection){
        var progress=entry.trees;long start=System.nanoTime();
        try(var phase=WorldgenProfiler.scope(Phase.TREES);var yielding=CachePause.allow(resumable)){
            while(progress.next<progress.regions.size()){
                if(entry.cancelled.getAsBoolean())throw new CancellationException();var region=progress.regions.get(progress.next);
                if(selection.trees() && !selection.registered() && selection.plants()==LodSettings.GroundPlants.OFF
                    && entry.key.spacing()>1 && !progress.structureRegions.contains(net.minecraft.world.level.ChunkPos.pack(region.x(),region.z()))){
                    var coarse=new TileKey(region.x(),region.z(),entry.key.spacing(),region.sizeSpacing());
                    if(progress.snapshot==null && terrain.approximateSeedTrees(coarse)){
                        var vegetation=new DecorationMeshBuilder.ApproxTreeMeshBuilder().build(coarse,world,terrain,
                            entry.cameraX,entry.cameraZ,entry.radius,entry.cancelled,entry.binaryGreedy,TileMesh.Format.PACKED_QUADS);
                        progress.result=progress.result.append(vegetation.regionView(entry.key));
                        progress.next++;
                        continue;
                    }
                }
                if(progress.snapshot==null)progress.snapshot=existingTrees.captureAsync(region.originX()-1,region.originZ()-1,region.originX()+64,region.originZ()+64,entry.cancelled);
                CachePause.waitFor(progress.snapshot);var future=progress.snapshot;var existing=WorldgenProfiler.await(future::join);
                var geometry=treeRegions.mesh(region,existing,sampler,terrain,structures,terrain.scratchTerrainMode(),entry.opaqueLeaves,entry.binaryGreedy,progress.structures,entry.cancelled,entry.stopped,selection,entry.vegetation.plantDensity());
                progress.result=progress.result.append(geometry.regionView(entry.key));progress.snapshot=null;progress.next++;
            }
            return progress.result;
        }catch(java.util.concurrent.CompletionException failure){
            Throwable cause=failure;while(cause instanceof java.util.concurrent.CompletionException&&cause.getCause()!=null)cause=cause.getCause();
            if(cause instanceof CancellationException stopped)throw stopped;throw failure;
        }finally{progress.treeNanos+=System.nanoTime()-start;entry.decorationPhases[6]=progress.treeNanos;}
    }
    @Override public void close() {
        decorationCache.clear();
        shared.close();
        treeRegions.close();
        terrainCache.clear();
    }
}
