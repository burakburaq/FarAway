package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.*;
import dev.faraway.k7q4m9.client.Freecam;
import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.diagnostics.RenderProfile.GpuPassProfile;
import dev.faraway.k7q4m9.diagnostics.Diagnostics;
import dev.faraway.k7q4m9.diagnostics.LodTimingStats;
import dev.faraway.k7q4m9.diagnostics.RenderProfile;
import dev.faraway.k7q4m9.lod.ByteBudget;
import dev.faraway.k7q4m9.lod.generation.TileScheduler;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.lod.mesh.TileMesh;
import dev.faraway.k7q4m9.world.WorldDefinition;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import dev.faraway.k7q4m9.render.MipmappedBlockAtlas.BlockTextureFiltering;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;
import static dev.faraway.k7q4m9.diagnostics.RenderProfile.Stage.*;

/** Fixed-spacing terrain preview and bounded M1 streaming renderer. */
public final class PreviewRenderer {
    private static final RenderPipeline VANILLA_SEAM=seamPipeline(false,false),VANILLA_SEAM_CULL=seamPipeline(true,false),
        WATER_SEAM=seamPipeline(false,true);
    private static RenderPipeline seamPipeline(boolean cull,boolean water){
        var builder=RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
            .withLocation(Identifier.parse(water?"faraway:pipeline/water_seam":"faraway:pipeline/vanilla_seam"+(cull?"_cull":"")))
            .withVertexShader(Identifier.parse("faraway:core/terrain")).withFragmentShader(Identifier.parse(water?"faraway:core/water_seam":"faraway:core/terrain"))
            .withBindGroupLayout(BindGroupLayout.builder().withUniform("FarAwayCoverage",UniformType.UNIFORM_BUFFER).withUniform("FarAwayMaterials",UniformType.TEXEL_BUFFER,GpuFormat.RGBA32_UINT).build())
            .withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.SAMPLER0_SAMPLER2)
            .withVertexBinding(0,com.mojang.renderpearl.api.vertex.VertexFormat.builder(0)
                .addAttribute("Position",com.mojang.renderpearl.api.GpuFormat.RGB32_FLOAT)
                .addAttribute("Color",com.mojang.renderpearl.api.GpuFormat.RGBA8_UNORM)
                .addAttribute("Material",com.mojang.renderpearl.api.GpuFormat.R32_UINT).build())
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(cull)
            .withDepthStencilState(new DepthStencilState(water?CompareOp.GREATER_THAN_OR_EQUAL:CompareOp.GREATER_THAN,!water));
        if(water)builder.withShaderDefine("FARAWAY_WATER_SEAM").withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT));
        return RenderPipelines.register(builder.build());
    }
    private final HiZ hiZ=new HiZ();
    private final java.util.IdentityHashMap<GpuTile,Integer> hiZIds=new java.util.IdentityHashMap<>();
    private final java.util.Set<GpuTile> occluders=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final ArrayList<AABB> hiZBounds=new ArrayList<>();
    private final java.util.PriorityQueue<GpuTile> nearestOccluders=new java.util.PriorityQueue<>(64,java.util.Comparator.comparingDouble((GpuTile t)->t.occluderDistance).reversed());
    private boolean hiZResources;
    private boolean occluderPass,skipOccluders,deferOutlines;
    private com.mojang.blaze3d.pipeline.RenderTarget anchorDepth;
    private net.minecraft.client.renderer.MappableRingBuffer anchorProjection;
    private ByteBudget.Reservation anchorDepthLease;
    private long hiZFrames,hiZCpuNanos,hiZNextLog;
    private final java.util.Map<TileKey,GpuTile> residentIndex=new java.util.HashMap<>();
    private final ArrayList<GpuTile> drawableTiles=new ArrayList<>();
    private java.util.List<dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable> drawableSource;
    private final java.util.Set<GpuTile> activeDrawableSources=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final java.util.Map<TileKey,dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable> appliedRegions=new java.util.HashMap<>();
    private volatile java.util.List<dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable> appliedPreviewRegions=java.util.List.of();
    private final java.util.Set<GpuTile> regionOwners=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private boolean retentionCleanupNeeded;
    private final java.util.List<GpuTile> pinnedRetirements=new ArrayList<>();
    private boolean drawableDirty=true,timingMetadataDirty=true,hiZMetadataDirty=true;
    private long[] hiZSamples=new long[0];
    private final Matrix4f cullingMatrix=new Matrix4f(),occluderMatrix=new Matrix4f();
    private final java.util.Map<TileKey,dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Timing> residentTimingIndex=new java.util.HashMap<>();
    private java.util.List<dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Timing> residentTimingList=java.util.List.of();
    private int cachedSampleMin=-1,cachedSampleMax=-1;
    private final java.util.LinkedHashMap<TileKey,GpuTile> uploadBatch=new java.util.LinkedHashMap<>();
    private final GpuTile[] screenOccluders=new GpuTile[32];
    private final Diagnostics.GpuTimer uploadTimer=new Diagnostics.GpuTimer(Diagnostics.Metric.GPU_UPLOAD);
    private final GpuPassProfile gpuProfile=new GpuPassProfile();
    private final java.util.ArrayDeque<Runnable> deferredPlaneRetirements=new java.util.ArrayDeque<>();
    private long nextWorkloadSample;
    private int sampledActiveWorkers,sampledUploadQueue,sampledBuildQueue,sampledInFlight;
    private final List<GpuTile> tiles = new ArrayList<>();
    private final ArrayList<GpuTile> visibleScratch=new ArrayList<>();
    private boolean visibleCacheValid;
    private boolean visibleCacheFrustumCulling;
    private final Matrix4f visibleCacheMatrix=new Matrix4f();
    private double visibleCacheX,visibleCacheY,visibleCacheZ;
    private int visibleCacheMinLod,visibleCacheMaxLod;
    private long visibleCacheTriangles,visibleCacheSamples;
    private volatile long epoch;
    private long uploadedEpoch;
    private volatile String status = "preview disabled";
    private final ByteBudget gpuMemory = new ByteBudget(1024L*1024*1024);
    private final DebugOverlayRenderer debugOverlay = new DebugOverlayRenderer(gpuMemory);
    private final GeometryArena geometryArena=new GeometryArena(gpuMemory);
    private volatile TileScheduler streaming;
    private volatile int radiusChunks=256;
    private boolean nether,volumeTerrain;
    private TileScheduler.Completed heldUpload;
    private long uploadRetryAt;
    private long uploadBlockedBytes, uploadBlockedLimit;
    private volatile boolean resourceLimit;
    private final java.util.concurrent.atomic.AtomicLong retiringBytes=new java.util.concurrent.atomic.AtomicLong();
    private volatile int drawnTiles;
    private volatile int hudResidentTiles;
    private volatile long residentTriangles,drawnTriangles;
    private long frameIndirectCommands;
    public CommandCompactor.Stats commandStats(){return geometryArena.packed.commandStats();}
    public long indirectCommandsPerFrame(){return frameIndirectCommands;}
    private long activeTriangles,frustumTriangles,backfaceTriangles,frameDrawCalls,cachedActiveTriangles,cachedFrustumTriangles;
    private final dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.DrawCallWindow drawCallWindow=new dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.DrawCallWindow();
    private final dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.DrawCallWindow drawCallWindow10=new dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.DrawCallWindow(10_000_000_000L);
    public long drawCallsLast10Seconds() {return drawCallWindow10.sum(System.nanoTime());}
    public long drawCallsPerSecond() { return drawCallWindow.sum(System.nanoTime()); }
    private long prePlaneTiles,preVoxelTiles;
    public long prePlaneTiles() {var sample=hiZ.counters.snapshot();return geometryArena!=null&&PackedArena.supported()&&sample!=null?sample.prePlanes():prePlaneTiles;}
    public long preVoxelTiles() {var sample=hiZ.counters.snapshot();return geometryArena!=null&&PackedArena.supported()&&sample!=null?sample.preVoxels():preVoxelTiles;}
    public record TriangleStages(long active,long frustum,long backface,long calls) {}
    public TriangleStages triangleStages() {var sample=hiZ.counters.snapshot();return new TriangleStages(activeTriangles,frustumTriangles,geometryArena!=null && PackedArena.supported() && sample!=null?sample.preTriangles():backfaceTriangles,frameDrawCalls);}
    private volatile long residentSamples,displayedSamples,renderedSamples;
    private record TimingSnapshot(long owner,long diagnostics,LodTimingStats.Summary[] lod,LodTimingStats.TypeSummary[] types){
        static final TimingSnapshot EMPTY=new TimingSnapshot(-1,-1,new LodTimingStats.Summary[0],new LodTimingStats.TypeSummary[0]);
    }
    private volatile TimingSnapshot timingSnapshot=TimingSnapshot.EMPTY;
    private volatile long lastUploadNanos;
    private final VanillaCoverage vanillaCoverage=new VanillaCoverage();
    private CoverageBuffer coverageBuffer,emptyCoverageBuffer;
    private ByteBuffer lastCoverage;
    private CoverageBuffer preparedCoverage;
    private VanillaSeam vanillaSeam;
    private WaterSeam waterSeam;
    private List<VanillaCoverage.Edge> waterSeamEdges=List.of();
    private List<dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable> waterSeamRegions;
    private long waterNeighborRevision,nextWaterNeighborPoll;
    private boolean waterSeamDirty=true;
    private it.unimi.dsi.fastutil.longs.LongOpenHashSet patchedSeamChunks=new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private List<VanillaCoverage.Edge> seamEdges=List.of();
    private List<GpuTile> seamSources=List.of();
    private java.util.Set<TileKey> seamDrawn;
    private boolean seamDirty=true,seamColored;
    private int seamMinLod=-1,seamMaxLod=-1;
    private final MaterialBuffer materialBuffer=new MaterialBuffer();
    private final BlockTextureFiltering blockTextureFiltering=new BlockTextureFiltering();
    private final MipmappedBlockAtlas mipmappedBlockAtlas=new MipmappedBlockAtlas();
    private int previewSeaLevel=63;
    private dev.faraway.k7q4m9.lod.planning.TileCoordinator previewPlanning=new dev.faraway.k7q4m9.lod.planning.TileCoordinator();
    private long tickProfileStart,tickPlanNs,tickPlanMaxNs,tickPreviewNs,tickPreviewMaxNs,tickProfileCount;
    private long preparedEpoch;
    private long nextStatusNanos;
    private long nextTimingSnapshotNanos,renderProfileStart,profileFrames,profilePrepareFrames,profileCoverageNs,profileCoverageMaxNs,profileRenderNs,profileRenderMaxNs,profileUploadNs,profileUploadMaxNs;
    private long profileTerrainNs,profileTerrainMaxNs,profileWaterNs,profileWaterMaxNs;

    // Upload before LevelRenderer opens its pass; draw inside its existing opaque pass.
    public void register() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }
    public long reset() {
        debugOverlay.reset();hiZ.counters.close();gpuProfile.reset(); nextWorkloadSample=0;
        visibleScratch.clear();drawableTiles.clear();activeDrawableSources.clear();regionOwners.clear();flushPinnedRetirements();appliedRegions.clear();appliedPreviewRegions=java.util.List.of();retentionCleanupNeeded=false;residentIndex.clear();residentTimingIndex.clear();residentTimingList=java.util.List.of();timingMetadataDirty=hiZMetadataDirty=true;hiZIds.clear();hiZBounds.clear();hiZSamples=new long[0];drawableSource=null;drawableDirty=true;uploadTimer.close();Diagnostics.reset();
        tickProfileStart=tickPlanNs=tickPlanMaxNs=tickPreviewNs=tickPreviewMaxNs=tickProfileCount=0;
        nextTimingSnapshotNanos=renderProfileStart=profileFrames=profilePrepareFrames=profileCoverageNs=profileCoverageMaxNs=profileRenderNs=profileRenderMaxNs=profileUploadNs=profileUploadMaxNs=0;
        profileTerrainNs=profileTerrainMaxNs=profileWaterNs=profileWaterMaxNs=0;
        activeTriangles=frustumTriangles=backfaceTriangles=frameDrawCalls=prePlaneTiles=preVoxelTiles=frameIndirectCommands=0;
        dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.reset();
        drawCallWindow.clear();drawCallWindow10.clear();
        hudResidentTiles=0; residentTriangles=0; drawnTiles=0; drawnTriangles=0; residentSamples=displayedSamples=renderedSamples=0;
        timingSnapshot=TimingSnapshot.EMPTY;
        vanillaCoverage.reset(); lastCoverage=null; preparedCoverage=null;
        releaseVanillaSeam();releaseWaterSeam();
        previewPlanning.close();previewPlanning=new dev.faraway.k7q4m9.lod.planning.TileCoordinator();
        TileScheduler old=streaming; streaming=null;
        frameScheduler=dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.EMPTY;frameSchedulerOwner=null;
        if(old!=null) old.close();
        if(heldUpload!=null) { heldUpload.close(); heldUpload=null; }
        uploadRetryAt=0;
        retire(); // World exit must release meshes even if no further level frame is drawn.
        geometryArena.packed.releaseIdleCamera();
        FarAwayView.distanceBlocks=0;
        nether=volumeTerrain=false;
        resourceLimit=false; status = "preview disabled"; return ++epoch;
    }
    public void startStreaming(WorldDefinition world,int radius,dev.faraway.k7q4m9.lod.cache.LodDiskCache diskCache,
                               java.util.concurrent.CompletableFuture<String> cacheIdentity) {
        dev.faraway.k7q4m9.lod.mesh.MeshUpload.compactSupported=PackedArena.supported();
        if(dev.faraway.k7q4m9.lod.mesh.MeshUpload.compactSupported){int limit=Integer.highestOneBit(org.lwjgl.opengl.GL31C.glGetInteger(org.lwjgl.opengl.GL31C.GL_MAX_TEXTURE_BUFFER_SIZE));dev.faraway.k7q4m9.lod.mesh.MeshUpload.maxCompactQuads=limit/2;dev.faraway.k7q4m9.lod.mesh.MeshUpload.maxPaletteEntries=Math.min(65536,limit/4);}
        if(radius<1) throw new IllegalArgumentException("Radius must be positive");
        reset();
        volumeTerrain=world.volumeTerrain();
        nether=world.sourceLevel()!=null && net.minecraft.world.level.Level.NETHER.equals(world.sourceLevel().dimension());
        var settings=LodSettings.get();
        int effectiveDistance=settings.renderDistanceOverride()!=0?settings.renderDistanceOverride():radius;
        radiusChunks=nether?Math.min(effectiveDistance,settings.generation().netherRenderCap()):effectiveDistance;
        gpuMemory.setLimit(LodSettings.get().vramBudgetBytes());
        gpuMemory.resetPeak(); streaming=new TileScheduler(world,diskCache,cacheIdentity);
        previewSeaLevel=world.generator().getSeaLevel();
        FarAwayView.distanceBlocks=TileKey.WORLD && !nether ? 90_000_000 : Math.addExact(Math.multiplyExact(radiusChunks,16),512);
        status="streaming requested radiusChunks="+radius;
    }
    public void setRadius(int radius) {
        if(radius<1 || radius>6_000_000) throw new IllegalArgumentException("Invalid radius");
        radiusChunks=radius;
        dev.faraway.k7q4m9.client.LodSettings.setRenderDistance(radius);
    }
    public boolean isStreaming() { return streaming!=null; }
    public void setPlaneThreshold(int threshold) { var active=streaming; if(active!=null) active.setPlaneThreshold(threshold); }
    public int activeWorkerLimit() { var active=streaming; return active==null?LodSettings.activeWorkers():active.activeWorkerLimit(); }
    public TileScheduler.PoolSnapshot tileGenPoolSnapshot() {
        var active=streaming;
        if(active!=null) return active.poolSnapshot();
        var options=LodSettings.get().generation();
        long heap=LodSettings.toBytes(LodSettings.effectiveHeapGiB());
        return new TileScheduler.PoolSnapshot(0,LodSettings.activeWorkers()*options.poolMultiplier(),0,
            Math.min(options.effectivePoolBytes(heap),heap/2));
    }
    public dev.faraway.k7q4m9.lod.planning.CoveragePlanner.Estimate workingSet() {
        var active=streaming;
        return active==null?null:active.workingSet();
    }
    public TileScheduler.CompressionScene compressionScene() {
        var active=streaming;
        var client=Minecraft.getInstance();
        if(active==null || client.level==null)return null;
        var view=Freecam.selectionView();
        if(view==null)return null;
        var boundsByKey=new java.util.HashMap<TileKey,AABB>();
        for(var tile:tiles)boundsByKey.put(tile.key,tile.bounds);
        int minY=client.level.getMinY(),maxY=client.level.getMaxY()+1;
        return active.compressionScene(key -> {
            var bounds=boundsByKey.get(key);
            return inSelectionView(bounds==null?tileBounds(key,minY,maxY):bounds,view);
        });
    }
    private static AABB tileBounds(TileKey key,int minY,int maxY) {
        int x=key.originX(),z=key.originZ(),size=key.blocks();
        return new AABB(x,minY,z,x+size,maxY,z+size);
    }
    private static boolean inSelectionView(AABB bounds,Freecam.SelectionView view) {
        var position=view.position();
        return !TileVisibility.entirelyBehind(bounds,position.x,position.y,position.z,view.rotation())
            && TileVisibility.intersectsScreen(bounds,position.x,position.y,position.z,view.clip());
    }
    public boolean prefetchReady() { var active=streaming; return active!=null && active.prefetchReady(); }
    private dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot frameScheduler=dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.EMPTY;
    private TileScheduler frameSchedulerOwner;
    private void publishSchedulerInput(Minecraft client,TileScheduler active) {
        if(client.level==null||client.player==null||dev.faraway.k7q4m9.client.CompressionTest.camera()!=null)return;
        var settings=LodSettings.get();var view=Freecam.selectionView();
        if(view==null)return;
        radiusChunks=LodSettings.renderDistance(settings,client.level.dimension());
        var p=view.position();var r=view.rotation();
        var camera=new dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Camera(p.x,p.y,p.z,-r.m02(),-r.m12(),-r.m22(),
            Freecam.planWidth(client.getWindow().getWidth()),Freecam.planHeight(client.getWindow().getHeight()),
            Freecam.planFov(client.gameRenderer.mainCamera().getFov()),Freecam.lodProjection(),client.options.fov().get());
        int minY=client.level.getMinY(),maxY=client.level.getMaxY()+1;
        active.publish(camera,radiusChunks,4096,client.getFps(),settings,
            key->inSelectionView(tileBounds(key,minY,maxY),view),
            (x,z,maxX,maxZ)->inSelectionView(new AABB(x,minY,z,maxX,maxY,maxZ),view),
            settings.generation().p0CoverageActive()?vanillaCoverage.surfaceColumns():Set.of());
    }
    public dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot schedulerSnapshot(){var active=streaming;return active==null?dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.EMPTY:active.snapshot();}
    private void tick(Minecraft client) {
        if(!LodSettings.active())return;
        var settings=dev.faraway.k7q4m9.client.LodSettings.get();
        gpuMemory.setLimit(LodSettings.get().vramBudgetBytes());
        var active=streaming;
        if(active==null || client.level==null || client.player==null) {updateGenPreview(client,null);FarAwayView.distanceBlocks=settings.genPreview()&&client.level!=null?90_000_000:0;return;}
        if(dev.faraway.k7q4m9.client.CompressionTest.camera()!=null)return;
        radiusChunks=LodSettings.renderDistance(settings,client.level.dimension());
        if(nether)FarAwayView.distanceBlocks=radiusChunks*16+512;
        var camera=dev.faraway.k7q4m9.client.Freecam.planPosition(client.gameRenderer.mainCamera().blockPosition());
        long tickStart=System.nanoTime();
        try { publishSchedulerInput(client,active); }
        catch(IllegalArgumentException limit) { resourceLimit=true;status=limit.getMessage(); }
        long planElapsed=System.nanoTime()-tickStart;
        updateGenPreview(client,active);
        long previewElapsed=System.nanoTime()-tickStart-planElapsed;
        tickPlanNs+=planElapsed; tickPlanMaxNs=Math.max(tickPlanMaxNs,planElapsed);
        tickPreviewNs+=previewElapsed; tickPreviewMaxNs=Math.max(tickPreviewMaxNs,previewElapsed); tickProfileCount++;
        if(tickProfileStart==0) tickProfileStart=tickStart;
        if(tickStart-tickProfileStart>=10_000_000_000L) {
            var scheduler=active.snapshot().diagnostics();
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("FarAway tick CPU profile ticks={} publishAvgMs={} publishMaxMs={} previewAvgMs={} previewMaxMs={} schedulerHz={} schedulerMs={} planMs={} demandMs={} transitionMs={} dispatchMs={} trigger={} camera={},{},{}",
                tickProfileCount,tickPlanNs/1_000_000.0/tickProfileCount,tickPlanMaxNs/1_000_000.0,tickPreviewNs/1_000_000.0/tickProfileCount,tickPreviewMaxNs/1_000_000.0,
                scheduler.hz(),scheduler.totalMs(),scheduler.planMs(),scheduler.demandMs(),scheduler.transitionMs(),scheduler.dispatchMs(),scheduler.reason(),camera.getX(),camera.getY(),camera.getZ());
            dev.faraway.k7q4m9.diagnostics.LodTimingStats.TileLogSummary.flush();
            tickProfileStart=tickStart; tickPlanNs=tickPlanMaxNs=tickPreviewNs=tickPreviewMaxNs=tickProfileCount=0;
        }
    }
    private void updateGenPreview(Minecraft client,TileScheduler active) {
        var settings=dev.faraway.k7q4m9.client.LodSettings.get();
        if(!settings.genPreview() || client.level==null || client.player==null) { debugOverlay.clearPlan(); return; }
        var camera=dev.faraway.k7q4m9.client.Freecam.planPosition(client.gameRenderer.mainCamera().blockPosition());
        try {
            dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.Plan shared;
            if(active!=null) shared=active.acceptedPlan();
            else if(!settings.planTiles()) shared=previewPlanning.acceptedPlan();
            else {
                var scatter=new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(settings.scatterStrength(),
                    settings.scatterScale(),settings.scatterSeedOffset(),settings.noiseBottom(),settings.noiseTop(),
                    settings.scatterMode(),settings.noiseEnabled());
                int screenHeight=dev.faraway.k7q4m9.client.Freecam.planHeight(client.getWindow().getHeight());
                double fov=dev.faraway.k7q4m9.client.Freecam.planFov(client.gameRenderer.mainCamera().getFov());
                previewPlanning.setBaseFov(client.options.fov().get());
                previewPlanning.setProjection(dev.faraway.k7q4m9.client.Freecam.lodProjection());
                shared=previewPlanning.update(camera.getX(),camera.getY(),camera.getZ(),client.level.getMinY(),
                    client.level.getMaxY(),LodSettings.renderDistance(settings,client.level.dimension()),screenHeight,fov,settings.samplePixels(),
                    settings,scatter);
            }
            var displayed=active!=null&&settings.renderTiles()&&settings.drawCalls()?appliedPreviewRegions:java.util.List.<dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable>of();
            previewSeaLevel=client.level.getSeaLevel();
            debugOverlay.updatePlan(shared,displayed,settings,camera.getX(),camera.getZ(),previewSeaLevel);
        } catch(IllegalArgumentException invalid) { debugOverlay.clearPlan(); }
    }
    public long epoch() { return epoch; }
    public String status() { return status+" vanillaReadyColumns="+vanillaCoverage.readyColumns(); }
    public void prepareFrame() {
        var diagnostics=LodSettings.get().generation().diagnostics();Diagnostics.configure(diagnostics.enabled(),diagnostics.hz());
        long start=System.nanoTime();
        try { prepareFrameContents(); }
        finally {
            Diagnostics.record(Diagnostics.Metric.PREPARATION,System.nanoTime()-start);
            RenderProfile.INSTANCE.add(PREPARE,System.nanoTime()-start);
            var active=streaming;
            if(active!=null && start>=nextWorkloadSample) {
                sampledActiveWorkers=active.runningWorkers(); sampledUploadQueue=active.queuedUploads();
                sampledBuildQueue=active.queuedBuilds(); sampledInFlight=active.inFlightBuilds();
                nextWorkloadSample=start+100_000_000L;
            }
            RenderProfile.INSTANCE.workload(LodSettings.get().enabled(),active==null?0:sampledActiveWorkers,
                active==null?0:active.activeWorkerLimit(),active==null?0:sampledUploadQueue,active==null?0:active.pendingBytes(),
                active==null?0:sampledBuildQueue,active==null?0:sampledInFlight);
        }
    }
    public void tickBlockTextures() { mipmappedBlockAtlas.tick(); }

    private net.minecraft.client.renderer.texture.TextureAtlas blockAtlas() {
        var shared=(net.minecraft.client.renderer.texture.TextureAtlas)Minecraft.getInstance().getTextureManager()
            .getTexture(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS);
        return mipmappedBlockAtlas.select(shared);
    }

    private long drawableSamples(GpuTile tile){var region=appliedRegions.get(tile.key);return region==null?horizontalSamples(tile.key):region.samples();}
    private long drawableTriangles(GpuTile tile){return tile.triangles()*(tile.compactQuads==null?1:tile.compactQuads.viewCount());}
    private void refreshDrawable(){
        var settings=LodSettings.get();var source=frameScheduler.drawRegions();boolean changed=drawableDirty||drawableSource!=source;
        if(changed){
            var candidate=new ArrayList<GpuTile>();var prepared=new java.util.IdentityHashMap<GpuTile,java.util.List<PackedArena.Slot>>();
            var regions=new java.util.HashMap<TileKey,dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable>();
            try{
                if(streaming==null){for(var tile:tiles){candidate.add(tile);if(tile.compactQuads!=null)prepared.put(tile,tile.compactQuads.prepareViews(java.util.List.of(dev.faraway.k7q4m9.lod.generation.TileTransitions.Clip.full(tile.key))));}}
                else for(var region:source){var tile=residentIndex.get(region.key());if(tile==null){drawableDirty=true;return;}candidate.add(tile);regions.put(tile.key,region);if(tile.compactQuads!=null){if(region.clips().size()!=1||!region.clips().getFirst().equals(dev.faraway.k7q4m9.lod.generation.TileTransitions.Clip.full(tile.key)))regionOwners.add(tile);prepared.put(tile,tile.compactQuads.prepareViews(region.clips()));}}
            }catch(GeometryArena.Growing|GeometryArena.BudgetUnavailable pending){drawableDirty=true;return;}
            for(var tile:regionOwners)if(!prepared.containsKey(tile))tile.compactQuads.commitViews(java.util.List.of(tile.compactQuads));
            for(var entry:prepared.entrySet())entry.getKey().compactQuads.commitViews(entry.getValue());
            regionOwners.removeIf(tile->!tile.compactQuads.hasRegionViews());
            drawableTiles.clear();drawableTiles.addAll(candidate);activeDrawableSources.clear();activeDrawableSources.addAll(candidate);appliedRegions.clear();appliedRegions.putAll(regions);
            // Publish only after all region views have committed; no per-tick copy or GPU-readback.
            appliedPreviewRegions=streaming==null?java.util.List.of():source;
            flushPinnedRetirements();drawableSource=source;drawableDirty=false;hiZMetadataDirty=true;retentionCleanupNeeded=true;visibleCacheValid=false;
        }
        if(hiZMetadataDirty){
            hiZIds.clear();hiZBounds.clear();hiZSamples=new long[tiles.size()];
            for(int i=0;i<tiles.size();i++){var tile=tiles.get(i);hiZIds.put(tile,i);hiZBounds.add(tile.bounds);hiZSamples[i]=drawableSamples(tile)|(tile.planeTile?Long.MIN_VALUE:0);}
            hiZMetadataDirty=false;
        }
        if(changed||cachedSampleMin!=settings.minLodVisible()||cachedSampleMax!=settings.maxLodVisible()){
            cachedSampleMin=settings.minLodVisible();cachedSampleMax=settings.maxLodVisible();displayedSamples=0;
            for(var tile:drawableTiles){int lod=Integer.numberOfTrailingZeros(tile.key.spacing());if(lod>=cachedSampleMin&&lod<=cachedSampleMax)displayedSamples+=drawableSamples(tile);}
        }
    }

    private boolean previousDiagnostics=true;
    private void prepareFrameContents() {
        var preparationSettings=LodSettings.get();
        if(!LodSettings.hiZActive()||preparationSettings.wireframe())releaseHiZ();
        boolean diagnosticState=Diagnostics.enabled();
        if(previousDiagnostics&&!diagnosticState){hiZ.counters.close();gpuProfile.reset();}
        previousDiagnostics=diagnosticState;
        GpuRetirement.flush();
        mipmappedBlockAtlas.update();
        geometryArena.beginFrame();
        debugOverlay.prepareFrame(LodSettings.get());

        if (uploadedEpoch != epoch) { retire(); uploadedEpoch = epoch; }
        var active=streaming;
        if(active!=null)publishSchedulerInput(Minecraft.getInstance(),active);
        var snapshot=active==null?dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.EMPTY:active.snapshot();
        boolean retentionChanged=frameSchedulerOwner!=active||frameScheduler.retained()!=snapshot.retained();
        if(frameSchedulerOwner!=active||frameScheduler.version()!=snapshot.version())visibleCacheValid=false;
        frameSchedulerOwner=active;frameScheduler=snapshot;
        if(active!=null) {
            if(retentionChanged||retentionCleanupNeeded) {
                retentionCleanupNeeded=false;
                var removed=new ArrayList<GpuTile>();
                tiles.removeIf(tile -> { if(!frameScheduler.retained().contains(tile.key)&&!activeDrawableSources.contains(tile)) { removed.add(tile); return true; } return false; });
                if(!removed.isEmpty())visibleCacheValid=false;
                retire(removed);
            }
            long uploadStart=System.nanoTime();
            uploadStreaming(active);
            long uploadElapsed=System.nanoTime()-uploadStart;
            profileUploadNs+=uploadElapsed; profileUploadMaxNs=Math.max(profileUploadMaxNs,uploadElapsed);
            if(!resourceLimit && System.nanoTime()>=nextStatusNanos) {
                nextStatusNanos=System.nanoTime()+250_000_000L;
                status="streaming radiusChunks="+radiusChunks+" resident="+active.residentCount()+"/"+active.wanted().size()
                +" "+active.productionStatus()+" retained="+active.retainedCount()+" gpuBytes="+gpuMemory.used()+" retiringBytes="+retiringBytes.get()+" pendingBytes="+active.pendingBytes()+" failed="+active.failures();
            }
        }
        if(LodSettings.get().renderTiles())refreshDrawable();
        hudResidentTiles=tiles.size();
        var sampleSettings=LodSettings.get();
        long timingNow=System.nanoTime();
        if(Diagnostics.enabled()&&sampleSettings.tileDetailHud()&&timingNow>=nextTimingSnapshotNanos){
            if(timingMetadataDirty){residentTimingList=java.util.List.copyOf(residentTimingIndex.values());timingMetadataDirty=false;}
            var resident=residentTimingList;var queued=frameScheduler.queuedTimings();
            dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Timing held=null;
            if(heldUpload!=null&&heldUpload.isCurrent())held=new dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Timing(heldUpload.mesh().key(),heldUpload.generationNanos(),heldUpload.mesh().representation());
            var pending=held;long ownerEpoch=epoch,diagnosticsEpoch=Diagnostics.epoch();
            Diagnostics.offerPreparation(()->{
                var timings=new LodTimingStats();var counted=new java.util.HashSet<TileKey>();
                for(var list:java.util.List.of(resident,queued))for(var t:list)if(t.nanos()>=0&&counted.add(t.key()))timings.record(t.key(),t.nanos(),t.type());
                if(pending!=null&&pending.nanos()>=0&&counted.add(pending.key()))timings.record(pending.key(),pending.nanos(),pending.type());
                if(ownerEpoch==epoch&&diagnosticsEpoch==Diagnostics.epoch()&&Diagnostics.enabled()){timingSnapshot=new TimingSnapshot(ownerEpoch,diagnosticsEpoch,timings.snapshot(),timings.snapshotByType());}
            });
            nextTimingSnapshotNanos=timingNow+Diagnostics.period();
        }else if(!sampleSettings.tileDetailHud()){timingSnapshot=TimingSnapshot.EMPTY;}
        activeTriangles=frustumTriangles=backfaceTriangles=frameDrawCalls=prePlaneTiles=preVoxelTiles=frameIndirectCommands=0;
        drawnTiles=0; drawnTriangles=0; renderedSamples=0; preparedEpoch=epoch;
        if(!sampleSettings.renderTiles()) {
            visibleCacheValid=false;visibleScratch.clear();releaseVanillaSeam();releaseWaterSeam();
            return;
        }
        long coverageStart=System.nanoTime();
        if((!tiles.isEmpty() || streaming!=null && sampleSettings.generation().p0CoverageActive())
            && (!Freecam.debugCamActive() || preparedCoverage==null)) {
            vanillaCoverage.update(Minecraft.getInstance(),volumeTerrain);
        }
        prepareVanillaSeam(sampleSettings);
        if(!tiles.isEmpty())materialBuffer.update(blockAtlas());
        preparedCoverage=tiles.isEmpty()?null:updateCoverageBuffer();
        long coverageElapsed=System.nanoTime()-coverageStart;
        RenderProfile.INSTANCE.add(COVERAGE,coverageElapsed);
        profileCoverageNs+=coverageElapsed; profileCoverageMaxNs=Math.max(profileCoverageMaxNs,coverageElapsed);
        profilePrepareFrames++;
    }
    /** Runs between the closed vanilla solid pass and subsequent transparency passes. */
    public void renderDeferred(com.mojang.blaze3d.pipeline.RenderTarget target,CameraRenderState camera) {
        var settings=LodSettings.get();hiZ.paintEnabled=settings.hiZPaint();hiZ.counters.setPollRate(LodSettings.get().generation().diagnostics().hz());
        if(!LodSettings.hiZActive()) { hiZ.counters.finish(null,activeTriangles,frustumTriangles,frameDrawCalls);renderFrustumCullingEdges(target,camera);return; }
        dev.faraway.k7q4m9.client.Freecam.captureView(camera);
        boolean enabled=settings.renderTiles()&&settings.drawCalls()&&!settings.wireframe()&&hiZ.supported()&&preparedCoverage!=null&&!tiles.isEmpty();
        if(!settings.renderTiles()||!settings.drawCalls()||settings.wireframe())releaseHiZ();
        var source=target;
        var selection=camera;
        boolean freecam=dev.faraway.k7q4m9.client.Freecam.debugCamActive();
        occluders.clear();
        long start=System.nanoTime();
        try {
            if(enabled) {try {
                if(!freecam)releaseAnchorDepth();
                selection=new CameraRenderState();
                selection.pos=dev.faraway.k7q4m9.client.Freecam.anchorOr(camera.pos);
                selection.projectionMatrix.set(dev.faraway.k7q4m9.client.Freecam.projectionOr(camera.projectionMatrix));
                selection.viewRotationMatrix.set(dev.faraway.k7q4m9.client.Freecam.viewOr(camera.viewRotationMatrix));
                selection.cullFrustum=camera.cullFrustum;selection.fogData=camera.fogData;
                hiZResources=true;nearestOccluders.clear();
                long[] samples=null;
                if((settings.triangleHudMode()!=LodSettings.TriangleHudMode.OFF || settings.hiZDetailsHud()) && hiZ.counters.due()) {
                    samples=hiZSamples;
                }
                hiZ.counters.begin(hiZ,samples,gpuMemory);
                var selectionMatrix=occluderMatrix.set(selection.projectionMatrix).mul(selection.viewRotationMatrix);
                // Reserve half of the occluder budget for screen coverage. Nearest-only
                // selection concentrates depth in the foreground and misses distant ridges.
                java.util.Arrays.fill(screenOccluders,null);
                for(var tile:drawableTiles)if((tile.compactQuads!=null)&&!vanillaCoverage.covers(tile.bounds)
                    &&Integer.numberOfTrailingZeros(tile.key.spacing())>=settings.minLodVisible()&&Integer.numberOfTrailingZeros(tile.key.spacing())<=settings.maxLodVisible()
                    &&TileVisibility.intersectsScreen(tile.bounds,selection.pos.x,selection.pos.y,selection.pos.z,selectionMatrix)) {
                    tile.occluderDistance=tile.bounds.distanceToSqr(selection.pos);
                    if(nearestOccluders.size()<32)nearestOccluders.add(tile);
                    else if(tile.occluderDistance<nearestOccluders.peek().occluderDistance){nearestOccluders.poll();nearestOccluders.add(tile);}
                    double cx=(tile.bounds.minX+tile.bounds.maxX)*.5-selection.pos.x,cy=(tile.bounds.minY+tile.bounds.maxY)*.5-selection.pos.y,cz=(tile.bounds.minZ+tile.bounds.maxZ)*.5-selection.pos.z;
                    double w=selectionMatrix.m03()*cx+selectionMatrix.m13()*cy+selectionMatrix.m23()*cz+selectionMatrix.m33();
                    if(w>0.0001){
                        double sx=((selectionMatrix.m00()*cx+selectionMatrix.m10()*cy+selectionMatrix.m20()*cz+selectionMatrix.m30())/w*.5+.5);
                        double sy=((selectionMatrix.m01()*cx+selectionMatrix.m11()*cy+selectionMatrix.m21()*cz+selectionMatrix.m31())/w*.5+.5);
                        if(sx>=0&&sx<1&&sy>=0&&sy<1){int bin=(int)(sy*4)*8+(int)(sx*8);var old=screenOccluders[bin];if(old==null||tile.occluderDistance<old.occluderDistance)screenOccluders[bin]=tile;}
                    }
                }
                occluders.addAll(nearestOccluders);for(var tile:screenOccluders)if(tile!=null)occluders.add(tile);
                if(freecam) {
                    ensureAnchorDepth(target.getDepthTexture().getWidth(0),target.getDepthTexture().getHeight(0));source=anchorDepth;
                    var encoder=RenderSystem.getDevice().createCommandEncoder();
                    try(var map=anchorProjection.currentBuffer().slice().map(false,true)) {selection.projectionMatrix.get(0,map.data());}encoder.submit();
                    RenderSystem.backupProjectionMatrix();
                    RenderSystem.setProjectionMatrix(anchorProjection.currentBuffer().slice(),com.mojang.blaze3d.ProjectionType.PERSPECTIVE);
                }
                occluderPass=true;hiZ.counters.suppressed=freecam;visibleCacheValid=false;
                var encoder=RenderSystem.getDevice().createCommandEncoder();
                try(var pass=encoder.createRenderPass(()->"FarAway Hi-Z occluders",source.getColorTextureView(),freecam?java.util.Optional.of(new Vector4f()):java.util.Optional.empty(),source.getDepthTextureView(),freecam?java.util.OptionalDouble.of(0):java.util.OptionalDouble.empty())) {renderOpaqueContents(pass,selection);}
                finally {occluderPass=false;hiZ.counters.suppressed=false;if(freecam){RenderSystem.restoreProjectionMatrix();anchorProjection.rotate();}}
                encoder.submit();
                if(source.getDepthTexture() instanceof com.mojang.renderpearl.backend.opengl.GlTexture depth)hiZ.begin(depth,depth.getWidth(0),depth.getHeight(0),selection,hiZBounds,gpuMemory);
                skipOccluders=!freecam;visibleCacheValid=false;
            }catch(RuntimeException failure){hiZ.fail(failure);occluderPass=false;skipOccluders=false;visibleCacheValid=false;}
            }
            drawnTiles=0;drawnTriangles=0;renderedSamples=0;
            deferOutlines=hiZ.paintAvailable();
            var encoder=RenderSystem.getDevice().createCommandEncoder();
            try(var pass=encoder.createRenderPass(()->"FarAway Hi-Z final",target.getColorTextureView(),java.util.Optional.empty(),target.getDepthTextureView(),java.util.OptionalDouble.empty())) {renderOpaque(pass,camera);}
            encoder.submit();
            if(hiZ.paintAvailable()) {
                // Rotating a mapped ring inserts an engine fence. It must be outside a render pass.
                var atlas=blockAtlas();
                float clipRadius=(nether || settings.clipDistance())?radiusChunks*16f:0;
                hiZ.paintDrawing=true;hiZ.counters.suppressed=true;
                var paintEncoder=RenderSystem.getDevice().createCommandEncoder();
                try(var pass=paintEncoder.createRenderPass(()->"FarAway Hi-Z culled paint",target.getColorTextureView(),java.util.Optional.empty(),target.getDepthTextureView(),java.util.OptionalDouble.empty())) {
                    drawPackedGeometry(pass,camera,atlas,visibleScratch,false,-1,clipRadius,false);
                    // Paint does not write depth: draw outlines last against normal scene depth.
                    deferOutlines=false;renderGenPreview(pass,camera);
                }finally{hiZ.paintDrawing=false;hiZ.counters.suppressed=false;}
                paintEncoder.submit();
            }
            renderFrustumCullingEdges(target,camera);
        } finally {
            hiZ.counters.finish(hiZ.active()?hiZ.visibilityBuffer():null,activeTriangles,frustumTriangles,frameDrawCalls);hiZ.end();deferOutlines=skipOccluders=occluderPass=false;occluders.clear();nearestOccluders.clear();
            if(enabled) {
                hiZFrames++;hiZCpuNanos+=System.nanoTime()-start;
                if(start>=hiZNextLog){dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("FarAway Hi-Z frames={} CPU totalSubmitAvgMs={} resident={} tested={} indirectCommands={} occluderLimit=64 freecam={} visibilityReadback=HUD-{}Hz counters={} {}",hiZFrames,hiZCpuNanos/1e6/hiZFrames,tiles.size(),hiZ.testedTiles,frameIndirectCommands,freecam,settings.generation().diagnostics().hz(),hiZ.counters.snapshot(),hiZ.profile.summary());hiZFrames=hiZCpuNanos=0;hiZNextLog=start+10_000_000_000L;}
            }
        }
    }
    private void renderFrustumCullingEdges(com.mojang.blaze3d.pipeline.RenderTarget target,CameraRenderState camera) {
        var level=Minecraft.getInstance().level;
        debugOverlay.renderCullingEdges(target,camera,visibleScratch,LodSettings.get(),
            level==null?previewSeaLevel:level.getSeaLevel(),preparedEpoch==epoch);
    }
    private void ensureAnchorDepth(int w,int h) {
        if(anchorDepth!=null&&anchorDepth.getDepthTexture().getWidth(0)==w&&anchorDepth.getDepthTexture().getHeight(0)==h)return;
        releaseAnchorDepth();
        var lease=gpuMemory.tryReserve((long)w*h*8+192);
        if(lease==null)throw new GeometryArena.BudgetUnavailable();
        try {
            anchorDepth=new com.mojang.blaze3d.pipeline.TextureTarget("FarAway frozen-camera Hi-Z",w,h,com.mojang.renderpearl.api.GpuFormat.RGBA8_UNORM,com.mojang.renderpearl.api.GpuFormat.D32_FLOAT);

            anchorProjection=new net.minecraft.client.renderer.MappableRingBuffer(()->"FarAway Hi-Z projection",GpuBuffer.USAGE_UNIFORM|GpuBuffer.USAGE_MAP_WRITE,64);
            anchorDepthLease=lease;
        }catch(RuntimeException e){lease.close();releaseAnchorDepth();throw e;}
    }
    private void releaseAnchorDepth() {
        var target=anchorDepth;var projection=anchorProjection;var lease=anchorDepthLease;
        anchorDepth=null;anchorProjection=null;anchorDepthLease=null;
        if(target!=null||projection!=null)RenderSystem.queueFencedTask(()->{if(target!=null)target.destroyBuffers();if(projection!=null)projection.close();if(lease!=null)lease.close();});
    }
    private void releaseHiZ(){if(hiZResources){hiZ.close();hiZResources=false;}releaseAnchorDepth();}
    public void renderOpaque(RenderPass pass,CameraRenderState camera) {
        if(!LodSettings.get().renderTiles()) {dev.faraway.k7q4m9.client.Freecam.captureView(camera);renderGenPreview(pass,camera);return;}
        if(!LodSettings.hiZActive() && geometryArena!=null && PackedArena.supported()) {
            long[] samples=null;if(LodSettings.get().triangleHudMode()!=LodSettings.TriangleHudMode.OFF && hiZ.counters.due()){samples=hiZSamples;}
            hiZ.counters.begin(hiZ,samples,gpuMemory);
        }
        gpuProfile.begin(pass);
        try { renderOpaqueContents(pass,camera); }
        finally { gpuProfile.end(pass); }
    }
    private void renderOpaqueContents(RenderPass pass,CameraRenderState camera) {
        dev.faraway.k7q4m9.client.Freecam.captureView(camera);
        if(!LodSettings.get().renderTiles()) { renderGenPreview(pass,camera); return; }
        if(preparedEpoch!=epoch) { return; }
        if(preparedCoverage==null || tiles.isEmpty()) { renderGenPreview(pass,camera); return; }
            long renderStart=System.nanoTime();
            var selectionView=dev.faraway.k7q4m9.client.Freecam.viewOr(camera.viewRotationMatrix);
            var selectionPos=dev.faraway.k7q4m9.client.Freecam.anchorOr(camera.pos);
            var screenMatrix=cullingMatrix.set(dev.faraway.k7q4m9.client.Freecam.projectionOr(camera.projectionMatrix)).mul(selectionView);
            var atlas=blockAtlas();
            var visibleSettings=dev.faraway.k7q4m9.client.LodSettings.get();
            boolean frustumCulling=visibleSettings.frustumCulling();
            long visibilityStart=System.nanoTime();
            int rejectLevel=0,rejectCoverage=0,rejectBehind=0,rejectScreen=0,rejectFrustum=0;
            var visible=visibleScratch;
            boolean cached=!occluderPass && !skipOccluders && TileKey.WORLD && !dev.faraway.k7q4m9.client.Freecam.active() && visibleCacheValid
                && visibleCacheX==selectionPos.x && visibleCacheY==selectionPos.y && visibleCacheZ==selectionPos.z
                && visibleCacheMinLod==visibleSettings.minLodVisible() && visibleCacheMaxLod==visibleSettings.maxLodVisible()
                && visibleCacheFrustumCulling==frustumCulling
                && visibleCacheMatrix.equals(screenMatrix);
            if(cached) { drawnTiles=visible.size(); drawnTriangles=visibleCacheTriangles; renderedSamples=visibleCacheSamples;activeTriangles=cachedActiveTriangles;frustumTriangles=cachedFrustumTriangles; }
            else {
            long frustumStart=System.nanoTime();
            if(!occluderPass){activeTriangles=frustumTriangles=0;}
            visible.clear();
            for(GpuTile tile:drawableTiles) {
                if(occluderPass&&!occluders.contains(tile))continue;
                int level=Integer.numberOfTrailingZeros(tile.key.spacing());
                if(level<visibleSettings.minLodVisible() || level>visibleSettings.maxLodVisible()) { rejectLevel++; continue; }
                if(!occluderPass)activeTriangles+=drawableTriangles(tile);
                if(frustumCulling) {
                    if(TileVisibility.entirelyBehind(tile.bounds,selectionPos.x,selectionPos.y,selectionPos.z,selectionView)) { rejectBehind++; continue; }
                    if(!TileVisibility.intersectsScreen(tile.bounds,selectionPos.x,selectionPos.y,selectionPos.z,screenMatrix)) { rejectScreen++; continue; }
                    if(!TileKey.WORLD && !dev.faraway.k7q4m9.client.Freecam.debugCamActive() && !camera.cullFrustum.isVisible(tile.bounds)) { rejectFrustum++; continue; }
                }
                if(!occluderPass)frustumTriangles+=drawableTriangles(tile);
                if(tile.triangles()==0) continue;
                if(tile.planeTile && selectionPos.y<tile.bounds.minY) continue;
                visible.add(tile); drawnTiles++; drawnTriangles+=drawableTriangles(tile); renderedSamples+=drawableSamples(tile);
            }
            visibleCacheValid=!occluderPass && !skipOccluders && TileKey.WORLD && !dev.faraway.k7q4m9.client.Freecam.active();
            visibleCacheX=selectionPos.x; visibleCacheY=selectionPos.y; visibleCacheZ=selectionPos.z;
            visibleCacheMinLod=visibleSettings.minLodVisible(); visibleCacheMaxLod=visibleSettings.maxLodVisible();
            Diagnostics.record(Diagnostics.Metric.FRUSTUM,System.nanoTime()-frustumStart);
            visibleCacheFrustumCulling=frustumCulling;
            if(!occluderPass){cachedActiveTriangles=activeTriangles;cachedFrustumTriangles=frustumTriangles;}
            visibleCacheMatrix.set(screenMatrix); visibleCacheTriangles=drawnTriangles; visibleCacheSamples=renderedSamples;
            if(!occluderPass)RenderProfile.INSTANCE.visibility(tiles.size(),rejectLevel,rejectCoverage,rejectBehind,rejectScreen,rejectFrustum,visible.size());
            }
            RenderProfile.INSTANCE.add(VISIBILITY,System.nanoTime()-visibilityStart);
            boolean wireframe=visibleSettings.wireframe();
            float colorMode=visibleSettings.colorByLod()?1:0;
            float clipRadius=(nether || visibleSettings.clipDistance())?radiusChunks*16f:0;
            int terrainCalls=0,waterCalls=0,pipelineChanges=0;
            long terrainStart=System.nanoTime();

            gpuProfile.startStage(pass,0);
            terrainCalls=drawPackedGeometry(pass,camera,atlas,visible,wireframe,colorMode,clipRadius,false);
            if(!occluderPass && !wireframe && vanillaSeam!=null && preparedCoverage!=emptyCoverageBuffer) {
                terrainCalls+=drawVanillaSeam(pass,camera,atlas,clipRadius,visibleSettings);
            }
            if(terrainCalls>0)pipelineChanges++;
            gpuProfile.endStage(pass,0);
            if(occluderPass){frameDrawCalls+=terrainCalls;return;}
            long terrainElapsed=System.nanoTime()-terrainStart;
            RenderProfile.INSTANCE.add(TERRAIN_SUBMIT,terrainElapsed);
            profileTerrainNs+=terrainElapsed;profileTerrainMaxNs=Math.max(profileTerrainMaxNs,terrainElapsed);
            long waterStart=System.nanoTime();
            backfaceTriangles=!wireframe && vanillaSeam!=null && preparedCoverage!=emptyCoverageBuffer?vanillaSeam.vertices()/3:0;
            prePlaneTiles=preVoxelTiles=0;
            for(var tile:visible) {
                long triangles=drawableTriangles(tile);
                backfaceTriangles+=triangles;
                if(visibleSettings.drawCalls() && triangles>0){if(tile.planeTile)prePlaneTiles++;else preVoxelTiles++;}
            }

            if(geometryArena!=null && geometryArena.packed.hasTransparentWater()) {
                gpuProfile.startStage(pass,2);
                waterCalls=drawPackedGeometry(pass,camera,atlas,visible,wireframe,colorMode,clipRadius,true);
                if(waterCalls>0)pipelineChanges++;
            }
            if(waterSeam!=null && preparedCoverage!=emptyCoverageBuffer){
                gpuProfile.startStage(pass,2);
                waterCalls+=drawWaterSeam(pass,camera,atlas,clipRadius,visibleSettings);
                pipelineChanges++;
            }
            if(waterCalls>0)gpuProfile.markTransparentWater();
            gpuProfile.endStage(pass,2);
            long waterElapsed=System.nanoTime()-waterStart;
            RenderProfile.INSTANCE.add(WATER_SUBMIT,waterElapsed);
            if(visibleSettings.drawCalls())frameDrawCalls+=terrainCalls+waterCalls;
            RenderProfile.INSTANCE.draws(terrainCalls+waterCalls,pipelineChanges);
            profileWaterNs+=waterElapsed; profileWaterMaxNs=Math.max(profileWaterMaxNs,waterElapsed);
            renderGenPreview(pass,camera);
            long elapsed=System.nanoTime()-renderStart; profileRenderNs+=elapsed; profileRenderMaxNs=Math.max(profileRenderMaxNs,elapsed);
            profileFrames++;
            if(renderProfileStart==0) renderProfileStart=renderStart;
            if(renderStart-renderProfileStart>=10_000_000_000L) {
                dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("FarAway render CPU profile frames={} coverageAvgMs={} coverageMaxMs={} uploadAvgMs={} uploadMaxMs={} submitAvgMs={} submitMaxMs={} terrainAvgMs={} terrainMaxMs={} waterAvgMs={} waterMaxMs={} resident={} drawn={} drawnTriangles={} terrainCalls={} waterCalls={} pipelineChanges={} genPreview={}",
                    profileFrames,profileCoverageNs/1_000_000.0/Math.max(1,profilePrepareFrames),profileCoverageMaxNs/1_000_000.0,profileUploadNs/1_000_000.0/Math.max(1,profilePrepareFrames),profileUploadMaxNs/1_000_000.0,
                    profileRenderNs/1_000_000.0/profileFrames,profileRenderMaxNs/1_000_000.0,profileTerrainNs/1_000_000.0/profileFrames,profileTerrainMaxNs/1_000_000.0,
                    profileWaterNs/1_000_000.0/profileFrames,profileWaterMaxNs/1_000_000.0,tiles.size(),drawnTiles,drawnTriangles,terrainCalls,waterCalls,pipelineChanges,visibleSettings.genPreview());
                geometryArena.logPages();
                renderProfileStart=renderStart; profileFrames=profilePrepareFrames=profileCoverageNs=profileCoverageMaxNs=profileRenderNs=profileRenderMaxNs=profileUploadNs=profileUploadMaxNs=0;
                profileTerrainNs=profileTerrainMaxNs=profileWaterNs=profileWaterMaxNs=0;
            }
    }
    private int drawPackedGeometry(RenderPass pass,CameraRenderState camera,net.minecraft.client.renderer.texture.TextureAtlas atlas,List<GpuTile> visible,boolean wire,float colors,float clip,boolean water) {
        if(geometryArena==null || geometryArena.packed.pages.isEmpty())return 0;
        var arena=geometryArena.packed;arena.clearVisible();boolean any=false;
        for(var tile:visible) {
            var slot=tile.compactQuads;
            if(slot==null || (water?!slot.transparentWater:skipOccluders&&occluders.contains(tile)))continue;
            slot.selectVisible(hiZIds.getOrDefault(tile,-1));any=true;
        }
        if(!any)return 0;
        var settings=LodSettings.get();boolean paint=hiZ.paintDrawing;
        boolean pull=settings.generation().vertexFetch()==LodSettings.VertexFetch.PROGRAMMABLE;
        var pipeline=water?PackedArena.waterPipeline(pull,wire):PackedArena.pipeline(pull,wire,settings.gpuBackfaceCulling(),paint);
        pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
        RenderSystem.bindDefaultUniforms(pass);pass.setUniform("FarAwayCoverage",preparedCoverage.buffer.slice());pass.setUniform("FarAwayMaterials",materialBuffer.slice());pass.setUniform("PackedCamera",arena.cameraUniform(camera));
        pass.setUniform("Sampler0",atlas.getTextureView(),blockTextureFiltering.sampler(atlas));pass.setUniform("Sampler2",Minecraft.getInstance().gameRenderer.levelLightmap(),atlas.getSampler());
        int seamMask=!paint && waterSeam!=null && preparedCoverage!=emptyCoverageBuffer?waterSeam.mask().header:0;
        var texture=terrainParameters(camera,settings,0,seamMask&65535,seamMask>>>16,colors,clip);
        pass.setUniform("DynamicTransforms",profiledTransform(new Matrix4f(camera.viewRotationMatrix),terrainTint(camera,settings),new Vector3f(),texture));
        int calls=0;for(var page:arena.pages){calls+=page.draw(pass,hiZ,camera,paint,water);if(!paint)frameIndirectCommands+=page.lastIndirectCount;}return calls;
    }
    private static Vector4f terrainTint(CameraRenderState camera,LodSettings.Values settings) {
        // Terrain color is opaque; the unused tint alpha carries the atmospheric cap.
        return new Vector4f(1,1,1,AtmosphericFogAccess.cap(camera.fogData,settings));
    }
    private Matrix4f terrainParameters(CameraRenderState camera,LodSettings.Values settings,float seam,
                                      float cameraX,float cameraZ,float colors,float clip) {
        var fog=camera.fogData;
        boolean atmospheric=!(fog instanceof AtmosphericFogAccess access) || access.faraway$isAtmospheric();
        boolean environment=!atmospheric || settings.atmosphericFog()==LodSettings.FogMode.FARAWAY;
        boolean distance=settings.renderDistanceFog()==LodSettings.FogMode.FARAWAY;
        // Pack both fog ranges into the existing per-draw uniform.
        return new Matrix4f()
            .setColumn(0,new Vector4f(settings.randomizedTextures()?1:0,seam,
                nether?1:0,environment?fog.environmentalStart:0))
            .setColumn(1,fog.color)
            .setColumn(2,new Vector4f(environment?fog.environmentalEnd:0,colors,distance?fog.renderDistanceStart:0,settings.opaqueLeaves()?1:0))
            .setColumn(3,new Vector4f(cameraX,cameraZ,clip,distance?fog.renderDistanceEnd:0));
    }
    static com.mojang.renderpearl.api.buffers.GpuBufferSlice profiledTransform(Matrix4f model,Vector4f color,Vector3f offset,Matrix4f texture) {
        long start=System.nanoTime();
        try { return RenderSystem.getDynamicUniforms().writeTransform(UniformTransforms.snapshot(model,color,offset,texture)); }
        finally { RenderProfile.INSTANCE.add(DYNAMIC_UNIFORMS,System.nanoTime()-start); }
    }
    private void renderGenPreview(RenderPass pass,CameraRenderState camera) {
        if(deferOutlines)return;
        long start=System.nanoTime();
        gpuProfile.startStage(pass,3);
        try { debugOverlay.drawFreecamFrustum(pass,camera,false); }
        finally { gpuProfile.endStage(pass,3); RenderProfile.INSTANCE.add(DEBUG_SUBMIT,System.nanoTime()-start); }
    }
    public void renderPreviewOverlay(com.mojang.blaze3d.pipeline.RenderTarget target,CameraRenderState camera) {
        long callTime=System.nanoTime();
        if(Diagnostics.enabled())drawCallWindow.add(callTime,frameDrawCalls);
        if(Diagnostics.enabled())drawCallWindow10.add(callTime,frameDrawCalls);
        debugOverlay.renderOverlay(target,camera);
    }

    private void prepareVanillaSeam(LodSettings.Values settings) {
        if(volumeTerrain || tiles.isEmpty() || settings.wireframe() || vanillaCoverage.readyColumns()==0) {
            releaseVanillaSeam();releaseWaterSeam();
            return;
        }

        var edges=vanillaCoverage.edges();
        prepareWaterSeam(settings,edges);
        var drawn=streaming!=null && TileKey.WORLD?frameScheduler.drawn():null;
        if(!seamDirty && seamDrawn==drawn && seamColored==settings.colorByLod()
            && seamMinLod==settings.minLodVisible() && seamMaxLod==settings.maxLodVisible()
            && seamEdges.equals(edges)) return;

        var geometry=new VanillaSeamMesh(edges);
        var sources=new ArrayList<GpuTile>();
        for(var tile:tiles) {
            if(tile.voxelSurface==null || !geometry.intersects(tile.key) || drawn!=null && !drawn.contains(tile.key)) continue;
            int lod=Integer.numberOfTrailingZeros(tile.key.spacing());
            if(lod>=settings.minLodVisible() && lod<=settings.maxLodVisible()) sources.add(tile);
        }
        if(seamColored==settings.colorByLod() && seamEdges.equals(edges) && seamSources.equals(sources)) {
            rememberSeamPlan(settings,edges,sources,drawn);
            return;
        }
        for(var tile:sources) geometry.addTile(tile.key,tile.voxelSurface,settings.colorByLod());
        var data=geometry.data();
        releaseVanillaSeam();
        if(data.hasRemaining()) {
            var lease=gpuMemory.tryReserve(data.remaining());
            if(lease==null) return;
            try {
                vanillaSeam=new VanillaSeam(GpuTile.upload(data,GpuBuffer.USAGE_VERTEX),lease,
                    geometry.originX(),geometry.originZ(),data.remaining()/VanillaSeamMesh.VERTEX_BYTES);
            } catch(RuntimeException failure) {
                lease.close();
                throw failure;
            }
        }
        patchedSeamChunks=geometry.patchedChunks();
        rememberSeamPlan(settings,edges,sources,drawn);
    }

    private void prepareWaterSeam(LodSettings.Values settings,List<VanillaCoverage.Edge> edges) {
        var level=Minecraft.getInstance().level;
        if(!settings.transparentLodWater() || settings.colorByLod() || edges.isEmpty() || geometryArena==null || level==null){
            releaseWaterSeam();
            return;
        }
        boolean changed=waterSeamDirty || waterSeamRegions!=appliedPreviewRegions || !waterSeamEdges.equals(edges);
        long now=System.nanoTime();
        if(changed || now>=nextWaterNeighborPoll){
            long revision=0;
            for(var edge:edges)revision=31*revision+WaterSeamMesh.neighborRevision(level,edge);
            changed|=revision!=waterNeighborRevision;
            waterNeighborRevision=revision;
            nextWaterNeighborPoll=now+50_000_000L;
        }
        if(!changed)return;
        var sources=new ArrayList<WaterSeamMesh.Source>();
        for(var tile:drawableTiles){
            if(tile.waterSurface==null)continue;
            var region=appliedRegions.get(tile.key);
            if(region!=null)sources.add(new WaterSeamMesh.Source(tile.waterSurface,region.clips()));
        }
        var payload=WaterSeamMesh.build(level,edges,sources);
        releaseWaterSeam();
        waterSeamEdges=edges;waterSeamRegions=appliedPreviewRegions;waterSeamDirty=false;
        if(payload==null)return;
        var lease=gpuMemory.tryReserve(payload.vertices().remaining());
        if(lease==null){waterSeamDirty=true;return;}
        SurfaceDataBuffer.Slot mask=null;
        try {
            mask=geometryArena.surfaces().upload(payload.mask());
            var mesh=new VanillaSeam(GpuTile.upload(payload.vertices(),GpuBuffer.USAGE_VERTEX),lease,
                payload.originX(),payload.originZ(),payload.vertices().remaining()/VanillaSeamMesh.VERTEX_BYTES);
            waterSeam=new WaterSeam(mesh,mask);
        }catch(GeometryArena.BudgetUnavailable|GeometryArena.Growing retry){
            if(mask!=null)mask.close();
            lease.close();waterSeamDirty=true;
        }catch(RuntimeException|Error failure){
            if(mask!=null)mask.close();
            lease.close();
            throw failure;
        }
    }

    private int drawWaterSeam(RenderPass pass,CameraRenderState camera,net.minecraft.client.renderer.texture.TextureAtlas atlas,
                              float radius,LodSettings.Values settings) {
        var seam=waterSeam.geometry();
        int x=seam.originX(),z=seam.originZ();
        var model=new Matrix4f(camera.viewRotationMatrix).translate((float)(x-camera.pos.x),(float)-camera.pos.y,(float)(z-camera.pos.z));
        int waterMaterial=dev.faraway.k7q4m9.lod.mesh.TextureMaterial.planeWaterMaterial();
        var texture=terrainParameters(camera,settings,waterMaterial+1,(float)(camera.pos.x-x),(float)(camera.pos.z-z),0,radius);
        pass.setPipeline(RenderSystem.getCompiledPipeline(WATER_SEAM));
        RenderSystem.bindDefaultUniforms(pass);
        pass.setUniform("FarAwayCoverage",preparedCoverage.buffer.slice());
        pass.setUniform("FarAwayMaterials",materialBuffer.slice());
        pass.setUniform("Sampler0",atlas.getTextureView(),blockTextureFiltering.sampler(atlas));
        pass.setUniform("Sampler2",Minecraft.getInstance().gameRenderer.levelLightmap(),atlas.getSampler());
        pass.setUniform("DynamicTransforms",profiledTransform(model,terrainTint(camera,settings),new Vector3f(x/16f,0,z/16f),texture));
        pass.setVertexBuffer(0,seam.buffer().slice());
        if(!settings.drawCalls())return 0;
        pass.draw(seam.vertices(),1,0,0);
        return 1;
    }

    private void releaseWaterSeam() {
        var old=waterSeam;
        waterSeam=null;waterSeamDirty=true;waterSeamEdges=List.of();waterSeamRegions=null;
        if(old!=null)RenderSystem.queueFencedTask(old::close);
    }

    private record WaterSeam(VanillaSeam geometry,SurfaceDataBuffer.Slot mask) {
        void close(){try{geometry.close();}finally{mask.close();}}
    }

    private void rememberSeamPlan(LodSettings.Values settings,List<VanillaCoverage.Edge> edges,List<GpuTile> sources,
                                  java.util.Set<TileKey> drawn) {
        seamEdges=edges;
        seamSources=sources;
        seamDrawn=drawn;
        seamColored=settings.colorByLod();
        seamMinLod=settings.minLodVisible();
        seamMaxLod=settings.maxLodVisible();
        seamDirty=false;
    }

    private int drawVanillaSeam(RenderPass pass,CameraRenderState camera,net.minecraft.client.renderer.texture.TextureAtlas atlas,
                                float clipRadius,LodSettings.Values settings) {
        var seam=vanillaSeam;
        int x=seam.originX(),z=seam.originZ();
        var model=new Matrix4f(camera.viewRotationMatrix).translate((float)(x-camera.pos.x),(float)-camera.pos.y,(float)(z-camera.pos.z));
        var texture=terrainParameters(camera,settings,1,(float)(camera.pos.x-x),(float)(camera.pos.z-z),settings.colorByLod()?2:0,clipRadius);
        pass.setPipeline(RenderSystem.getCompiledPipeline(settings.gpuBackfaceCulling()?VANILLA_SEAM_CULL:VANILLA_SEAM));
        RenderSystem.bindDefaultUniforms(pass);
        pass.setUniform("FarAwayCoverage",preparedCoverage.buffer.slice());
        pass.setUniform("FarAwayMaterials",materialBuffer.slice());
        pass.setUniform("Sampler0",atlas.getTextureView(),blockTextureFiltering.sampler(atlas));
        pass.setUniform("Sampler2",Minecraft.getInstance().gameRenderer.levelLightmap(),atlas.getSampler());
        pass.setUniform("DynamicTransforms",profiledTransform(model,terrainTint(camera,settings),new Vector3f(x/16f,0,z/16f),texture));
        pass.setVertexBuffer(0,seam.buffer().slice());
        if(settings.drawCalls()) pass.draw(seam.vertices(),1,0,0);
        long triangles=seam.vertices()/3L;
        activeTriangles+=triangles;
        frustumTriangles+=triangles;
        drawnTriangles+=triangles;
        hiZ.counters.add(-1,triangles,false);
        return 1;
    }

    private void releaseVanillaSeam() {
        var old=vanillaSeam;
        vanillaSeam=null;
        patchedSeamChunks.clear();
        seamEdges=List.of();
        seamSources=List.of();
        seamDrawn=null;
        seamDirty=true;
        if(old!=null) RenderSystem.queueFencedTask(old::close);
    }

    private record VanillaSeam(GpuBuffer buffer,ByteBudget.Reservation lease,int originX,int originZ,int vertices) {
        void close() { try { buffer.close(); } finally { lease.close(); } }
    }

    private CoverageBuffer updateCoverageBuffer() {
        if(emptyCoverageBuffer==null) {
            emptyCoverageBuffer=coverageBuffer(ByteBuffer.allocate(VanillaCoverage.BYTES));
            if(emptyCoverageBuffer==null) { resourceLimit=true; status="GPU coverage buffer budget exhausted"; return null; }
        }
        var next=vanillaCoverage.data(patchedSeamChunks);
        if(coverageBuffer!=null && next.equals(lastCoverage)) return coverageBuffer;
        var replacement=coverageBuffer(next);
        if(replacement==null) return emptyCoverageBuffer; // Keep LOD while retirement frees space.
        var old=coverageBuffer;
        coverageBuffer=replacement; lastCoverage=ByteBuffer.allocate(next.remaining()).put(next.duplicate()).flip();
        retireCoverage(old);
        return replacement;
    }
    private CoverageBuffer coverageBuffer(ByteBuffer data) {
        var lease=gpuMemory.tryReserve(data.remaining());
        if(lease==null) return null;
        try { return new CoverageBuffer(GpuTile.upload(data.duplicate(),GpuBuffer.USAGE_UNIFORM),lease); }
        catch(RuntimeException failure) { lease.close(); throw failure; }
    }
    private void retireCoverage(CoverageBuffer old) {
        if(old==null) return;
        retiringBytes.addAndGet(VanillaCoverage.BYTES);
        RenderSystem.queueFencedTask(() -> {
            try { old.close(); } finally { retiringBytes.addAndGet(-VanillaCoverage.BYTES); }
        });
    }
    private record CoverageBuffer(GpuBuffer buffer,ByteBudget.Reservation memory) implements AutoCloseable {
        public void close() { try { buffer.close(); } finally { memory.close(); } }
    }

    private void uploadStreaming(TileScheduler active) {
        long start=System.nanoTime(),uploaded=0;
        var newTiles=uploadBatch;newTiles.clear();
        var uploadLimits=LodSettings.get().generation().scheduler();
        long uploadBudget=(long)(uploadLimits.uploadMs()*1_000_000);
        long uploadByteBudget=uploadLimits.uploadMiB()*1024L*1024;
        while(System.nanoTime()-start<uploadBudget) {
            if(heldUpload!=null&&active.hasHigherPriorityCompleted(heldUpload.priority())) {
                active.requeueCompleted(heldUpload);heldUpload=null;uploadRetryAt=0;
            }
            if(heldUpload==null) heldUpload=active.pollCompleted();
            if(heldUpload==null) break;
            if(!heldUpload.isCurrent()) { heldUpload.close(); heldUpload=null; continue; }
            if(System.nanoTime()<uploadRetryAt && gpuMemory.used()==uploadBlockedBytes
                && gpuMemory.limit()==uploadBlockedLimit) break;
            TileMesh mesh=heldUpload.mesh();
            if(uploaded>0 && uploaded+mesh.uploadBytes()>uploadByteBudget) break;
            var lease=gpuMemory.tryReserve(1);
            if(lease==null) {
                deferUpload(active);
                break;
            }
            boolean deferred=false;
            try {
                long uploadStart=heldUpload.uploadStarted();
                long submissionStart=System.nanoTime();uploadTimer.begin();
                GpuTile gpu;try{gpu=new GpuTile(mesh,lease,heldUpload.generationNanos(),gpuMemory,geometryArena);}finally{uploadTimer.end();Diagnostics.record(Diagnostics.Metric.UPLOAD,System.nanoTime()-submissionStart);}
                if(!heldUpload.isCurrent()){retire(java.util.List.of(gpu));continue;}
                var duplicate=newTiles.put(mesh.key(),gpu);
                if(duplicate!=null) retire(java.util.List.of(duplicate));
                heldUpload.uploaded(uploadStart); uploaded+=mesh.uploadBytes(); RenderProfile.INSTANCE.uploaded(mesh.uploadBytes());
                if(throughputUploads!=null)throughputUploads.add(mesh.key());
                dev.faraway.k7q4m9.diagnostics.LodTimingStats.TileLogSummary.uploaded(Integer.numberOfTrailingZeros(mesh.key().spacing()),mesh.uploadBytes());
                dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway GPU upload lod={} key={} bytes={} vertices={} triangles={} format={}",Integer.numberOfTrailingZeros(mesh.key().spacing()),mesh.key(),mesh.uploadBytes(),mesh.vertexCount()+mesh.waterVertexCount(),mesh.triangleCount(),mesh.uploadFormat());
            } catch(GeometryArena.Growing copying) {
                deferred=true; // Keep the CPU result; growth advances before the next frame's uploads.
            } catch(GeometryArena.BudgetUnavailable waiting) {
                deferred=true;
                deferUpload(active);
            } catch(RuntimeException failure) {
                heldUpload.uploadFailed(failure);
                dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.error("Terrain upload failed",failure);
            } finally {
                if(!deferred && heldUpload!=null) { heldUpload.close(); heldUpload=null; }
            }
            if(deferred) break;
        }
        if(!newTiles.isEmpty()) {
            // Trimming can invalidate work that was uploaded earlier in this same batch.
            var discarded=new ArrayList<GpuTile>();
            newTiles.values().removeIf(tile -> { if(!active.retained(tile.key)) { discarded.add(tile); return true; } return false; });
            retire(discarded);
            if(!newTiles.isEmpty()) {
                visibleCacheValid=false;
                var replaced=new ArrayList<GpuTile>();
                tiles.removeIf(old -> { if(newTiles.containsKey(old.key)) { replaced.add(old); return true; } return false; });
                retire(replaced);for(var added:newTiles.values()){tiles.add(added);residentIndex.put(added.key,added);residentTimingIndex.put(added.key,new dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Timing(added.key,added.generationNanos,added.representation));timingMetadataDirty=hiZMetadataDirty=true;residentTriangles+=added.triangles();residentSamples+=horizontalSamples(added.key);}drawableDirty=true;seamDirty=true;
            }
        }
        newTiles.clear();
        lastUploadNanos=System.nanoTime()-start; RenderProfile.INSTANCE.add(UPLOAD,lastUploadNanos);
    }
    /** Keep the finished CPU result while idle GPU pages retire or the limit changes. */
    private void deferUpload(TileScheduler active) {
        if(active.trimToWanted()) {
            var idle=new ArrayList<GpuTile>();
            tiles.removeIf(tile -> {
                if(!active.retained(tile.key) && !frameScheduler.retained().contains(tile.key)) { idle.add(tile); return true; }
                return false;
            });
            if(!idle.isEmpty()) visibleCacheValid=false;
            retire(idle);
        }
        if(heldUpload!=null && !heldUpload.isCurrent()) {
            heldUpload.close(); heldUpload=null;
        }
        uploadBlockedBytes=gpuMemory.used();
        uploadBlockedLimit=gpuMemory.limit();
        uploadRetryAt=System.nanoTime()+250_000_000L;
        status="Waiting for GPU memory; completed tile retained";
    }

    public Metrics metrics() {
        var active=streaming;
        return new Metrics(radiusChunks,active==null?0:active.wanted().size(),active==null?0:active.residentCount(),
            drawnTiles,gpuMemory.used(),active==null?0:active.pendingBytes(),active==null?0:active.oldestMissingNanos(),
            active==null?0:active.failures(),resourceLimit,lastUploadNanos,gpuMemory.peak(),active==null?0:active.pendingPeak(),prefetchReady(),vanillaCoverage.readyColumns());
    }
    public HiZ.Counters.Snapshot hiZCounters(){return hiZ.counters.snapshot();}
    public HudMetrics hudMetrics() {
        var active=streaming;
        long ramTriangles=active==null?0:active.queuedTriangles();
        if(heldUpload!=null && heldUpload.isCurrent()) ramTriangles+=heldUpload.mesh().triangleCount();
        return new HudMetrics(hudResidentTiles,drawnTiles,ramTriangles,residentTriangles,drawnTriangles,residentSamples,displayedSamples,renderedSamples);
    }
    private java.util.Set<TileKey> throughputUploads;
    public void startThroughputCapture(){throughputUploads=new java.util.HashSet<>();}
    public int[] finishThroughputCapture(){
        var counts=new int[Integer.numberOfTrailingZeros(TileKey.WorldGrid.SPACING)+1];
        for(var key:throughputUploads)counts[Integer.numberOfTrailingZeros(key.spacing())]++;
        throughputUploads=null;
        return counts;
    }
    public LodTimingStats.TypeSummary[] representationTimingSnapshot() {var t=timingSnapshot;return t.owner==epoch&&t.diagnostics==Diagnostics.epoch()?t.types:TimingSnapshot.EMPTY.types;}
    public LodTimingStats.Summary[] lodTimingSnapshot() {
        var t=timingSnapshot;return t.owner==epoch&&t.diagnostics==Diagnostics.epoch()?t.lod:TimingSnapshot.EMPTY.lod;
    }
    public int[][] lodProgress() {
        var active=streaming;
        var settings=dev.faraway.k7q4m9.client.LodSettings.get();
        return active==null?new int[19][2]:active.lodProgress(settings.minLodVisible(),settings.maxLodVisible());
    }
    private static long horizontalSamples(TileKey key) { long side=key.blocks()/key.spacing(); return side*side; }
    public record HudMetrics(int residentTiles,int drawnTiles,long ramTriangles,long residentTriangles,long drawnTriangles,long residentSamples,long displayedSamples,long renderedSamples) {}
    public record Metrics(int radiusChunks,int wanted,int resident,int drawn,long gpuBytes,long pendingBytes,
                          long oldestMissingNanos,int failed,boolean resourceLimit,long uploadNanos,long gpuPeakBytes,long pendingPeakBytes,
                          boolean prefetchReady,int vanillaReadyColumns) {
        public boolean fullCoverage() { return wanted>0 && resident==wanted && failed==0 && !resourceLimit; }
    }
    private void retire() {
        visibleCacheValid=false;
        if (tiles.isEmpty()) return;
        var old = List.copyOf(tiles); tiles.clear();
        retire(old);
    }
    private void retire(List<GpuTile> old) {
        if(old.isEmpty())return;seamDirty=true;waterSeamDirty=true;var ready=new ArrayList<GpuTile>();
        for(var tile:old){
            if(residentIndex.remove(tile.key,tile)){residentTimingIndex.remove(tile.key);timingMetadataDirty=hiZMetadataDirty=true;residentTriangles-=tile.triangles();residentSamples-=horizontalSamples(tile.key);drawableDirty=true;}
            if(activeDrawableSources.contains(tile)){if(!pinnedRetirements.contains(tile))pinnedRetirements.add(tile);}else ready.add(tile);
        }
        retireGpu(ready);
    }
    private void flushPinnedRetirements(){
        if(pinnedRetirements.isEmpty())return;var ready=new ArrayList<GpuTile>();
        pinnedRetirements.removeIf(tile->{if(!activeDrawableSources.contains(tile)){ready.add(tile);return true;}return false;});retireGpu(ready);
    }
    private void retireGpu(List<GpuTile> old){
        if(old.isEmpty())return;long sum=0;for(var tile:old)sum+=tile.bytes;final long bytes=sum;retiringBytes.addAndGet(bytes);
        RenderSystem.queueFencedTask(()->{try{for(var tile:old)tile.close();}finally{retiringBytes.addAndGet(-bytes);}});
    }
    public void close() {
        materialBuffer.close();
        blockTextureFiltering.close();
        mipmappedBlockAtlas.close();
        geometryArena.flushRetiredCommands();
        releaseHiZ();reset(); FarAwayView.distanceBlocks=0; retire();
        retireCoverage(coverageBuffer); retireCoverage(emptyCoverageBuffer);
        coverageBuffer=null; emptyCoverageBuffer=null;
        GpuRetirement.flush();
    }

    private static final class GpuTile implements AutoCloseable,DebugOverlayRenderer.FrustumTile {
        double occluderDistance;
        final TileKey key;
        final dev.faraway.k7q4m9.lod.mesh.TileMesh.VoxelSurface voxelSurface;
        final WaterSeamMesh.Surface waterSurface;
        final dev.faraway.k7q4m9.lod.mesh.TileMesh.MeshPerimeter perimeter;
        AABB bounds;
        final int quadCount;
        final boolean planeTile;
        final long bytes;
        final long generationNanos;
        final dev.faraway.k7q4m9.lod.tiles.TileRepresentationSelector.Type representation;
        final ByteBudget.Reservation memory;

        PackedArena.Slot compactQuads;
        @Override public TileKey key() { return key; }
        @Override public AABB bounds() { return bounds; }
        @Override public TileMesh.MeshPerimeter perimeter() { return perimeter; }
        long triangles() { return quadCount*2L; }
        GpuTile(TileMesh mesh,ByteBudget.Reservation memory,long generationNanos,ByteBudget budget,GeometryArena arena) {
            this.memory=memory;
            this.generationNanos=generationNanos;
            representation=mesh.representation();planeTile=mesh.plane()!=null;
            key = mesh.key(); voxelSurface=mesh.voxelSurface();waterSurface=WaterSeamMesh.Surface.of(mesh); perimeter=mesh.perimeter(); bytes=mesh.uploadBytes();
            bounds=new AABB(key.originX(),mesh.minY(),key.originZ(),key.originX()+key.blocks(),mesh.maxY()+1,key.originZ()+key.blocks());
            try {
                long geometryStart=System.nanoTime();
                try {
                    if(mesh.upload()==null)mesh.prepareUpload(() -> false);
                    quadCount=mesh.upload().compact==null?0:mesh.upload().compact.count();
                    compactQuads=arena.packed.upload(mesh);
                    if(compactQuads!=null){
                        float low=Float.POSITIVE_INFINITY,high=Float.NEGATIVE_INFINITY;
                        if(compactQuads!=null){low=Math.min(low,compactQuads.minY);high=Math.max(high,compactQuads.maxY);}
                        // Storage allocation height is not a geometry bound. Keep only the
                        // actual uploaded geometry, including water, structures and foliage.
                        bounds=new AABB(key.originX(),low,key.originZ(),key.originX()+key.blocks(),high,key.originZ()+key.blocks());
                    }
                } finally { RenderProfile.INSTANCE.add(UPLOAD_BUFFER,System.nanoTime()-geometryStart); }
            } catch(RuntimeException e) { close(); throw e; }
        }
        private static GpuBuffer upload(ByteBuffer source,int usage) {
            long start=System.nanoTime();
            ByteBuffer nativeData=MemoryUtil.memAlloc(source.remaining());
            try {
                nativeData.put(source.duplicate()).flip();
                return RenderSystem.getDevice().createBuffer(() -> "FarAway tile",usage,nativeData);
            } finally { MemoryUtil.memFree(nativeData); RenderProfile.INSTANCE.add(UPLOAD_BUFFER,System.nanoTime()-start); }
        }
        public void close() {
            if(compactQuads!=null){compactQuads.close();compactQuads=null;}
            memory.close();
        }
    }

    /** Requested native-renderer range; no shader compatibility is implied. */
    public static final class FarAwayView {
        private FarAwayView() {}
        public static volatile int distanceBlocks;
    }

    /** The engine retains the last Transform for equality checks; caller-owned mutable values must not escape. */
    public static final class UniformTransforms {
        private UniformTransforms() {}
        public static DynamicGpuData.Transform snapshot(Matrix4f model,Vector4f color,Vector3f offset,Matrix4f texture) {
            return new DynamicGpuData.Transform(new Matrix4f(model),new Vector4f(color),new Vector3f(offset),new Matrix4f(texture));
        }
    }

    public static final class LodColors {
        private static final int[] RGB={0x0000FF,0x00FFCC,0x00FF00,0xFFFF00,0xFF8000,0xFF0000,0x0000FF,0x00FFCC,0x00FF00,0xFFFF00,0xFF8000,0xFF0000,0x0000FF,0x00FFCC,0x00FF00,0xFFFF00,0xFF8000,0xFF0000,0x0000FF};
        private LodColors() {}
        public static int forSpacing(int spacing) { return RGB[Integer.numberOfTrailingZeros(spacing)]; }
    }
}
