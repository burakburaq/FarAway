package dev.faraway.k7q4m9.lod.generation;

import dev.faraway.k7q4m9.lod.ByteBudget;
import dev.faraway.k7q4m9.lod.cache.LodDiskCache;
import dev.faraway.k7q4m9.lod.cache.TileCacheData;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import dev.faraway.k7q4m9.lod.tiles.TileRepresentationSelector;

import dev.faraway.k7q4m9.lod.planning.DirectLodPlanner;
import dev.faraway.k7q4m9.lod.planning.TileCoordinator;
import dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod;
import dev.faraway.k7q4m9.lod.planning.LodScatter;
import dev.faraway.k7q4m9.lod.planning.CoveragePlanner;
import dev.faraway.k7q4m9.lod.tiles.PlaneTile;
import dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns;
import dev.faraway.k7q4m9.lod.tiles.TileKey.WorldGrid;
import dev.faraway.k7q4m9.diagnostics.LodTimingStats;
import dev.faraway.k7q4m9.lod.planning.CoveragePlanner.Estimate;

import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;

import dev.faraway.k7q4m9.lod.mesh.TileMesh;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;
import dev.faraway.k7q4m9.world.CachePause;
import dev.faraway.k7q4m9.world.WorldTerrainSampler;
import dev.faraway.k7q4m9.world.WorldDefinition;
import dev.faraway.k7q4m9.client.LodSettings;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Set;
import java.util.HashSet;
import java.util.HashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One scheduler per world session. update/poll/upload acknowledgement belong to the client owner. */
public final class TileScheduler implements AutoCloseable {
    private boolean steppedHeightmap=dev.faraway.k7q4m9.client.LodSettings.get().steppedHeightmap();
    private boolean generatePlanes=LodSettings.get().generatePlaneTiles(),generateVoxels=LodSettings.get().generateVoxelTiles();
    private boolean generateHeightmaps=LodSettings.get().generateHeightmapTiles();
    private boolean generateStructures=LodSettings.get().generateStructures(),generateTrees=LodSettings.get().generateTrees();
    private boolean opaqueLeaves=LodSettings.get().opaqueLeaves();
    private boolean packedQuadMesh=LodSettings.get().packedQuadMesh();
    private volatile int planeThreshold=dev.faraway.k7q4m9.client.LodSettings.get().planeThreshold();
    private static final long RESULT_RESERVATION_BYTES=8L*1024*1024;
    private final WorldDefinition world;
    private final LodDiskCache diskCache;
    private final CompletableFuture<String> cacheIdentity;
    private final int cacheBlendMaxLod=LodSettings.get().biomeBlendMaxLod();
    private final CoveragePlanner planner=new CoveragePlanner();
    private final CoveragePlanner prefetchPlanner=new CoveragePlanner();
    private final CoveragePlanner retentionPlanner=new CoveragePlanner();
    private final ByteBudget outputs=new ByteBudget(32L*1024*1024);
    private final ByteBudget retainedSamples=new ByteBudget(1);
    private final ConcurrentHashMap<TileKey,Entry> entries=new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Completed> completed=new ConcurrentLinkedQueue<>();
    private final Object publicationLock=new Object();
    // Pool accounting and entry ownership are protected by publicationLock.
    private final HashMap<Entry,PartialTile> partialTiles=new HashMap<>();
    private long partialReservedBytes,parkedBytes,partialByteLimit,sampleAndPoolBytes;
    private int parkedTiles,partialTileLimit;
    private final int workerCount=Math.max(1,Runtime.getRuntime().availableProcessors());
    private final ThreadPoolExecutor executor=new ThreadPoolExecutor(workerCount,workerCount,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(workerCount),r -> {
        var thread=new Thread(r,"FarAway terrain"); thread.setDaemon(true); thread.setPriority(Thread.NORM_PRIORITY-1); return thread;
    });
    private final WorldTerrainSampler.Shared surfaceCache;
    private final TileGenerator generator;
    private volatile int structureRadius=4096;
    private final java.util.concurrent.atomic.LongAdder sampledTiles=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder samplingNanos=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder meshingNanos=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.AtomicInteger inFlight=new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.LongAdder cancelledTiles=new java.util.concurrent.atomic.LongAdder();
    private volatile int admissionLimit;
    public int activeWorkerLimit() { return admissionLimit; }
    public int runningWorkers() { return executor.getActiveCount(); }
    public int queuedUploads() { return completed.size(); }
    public int queuedBuilds() { return executor.getQueue().size(); }
    public int inFlightBuilds() { return inFlight.get(); }
    public record PoolSnapshot(int waiting,int limit,long bytes,long byteLimit) {}
    public PoolSnapshot poolSnapshot() {
        synchronized(publicationLock) {
            return new PoolSnapshot(parkedTiles,partialTileLimit,parkedBytes,availablePoolBytes());
        }
    }
    private volatile boolean closed;
    private Set<TileKey> wanted=Set.of();
    private volatile Set<TileKey> requested=Set.of();
    private long nextRevision;
    private volatile double cameraX,cameraZ;
    private boolean prefetchEnabled=true;
    private double lastVramMode=Double.NaN;
    private boolean lastAdaptiveLods;
    private Set<TileKey> drawn=Set.of();
    private final TileCoordinator planning = new TileCoordinator();
    public DirectLodPlanner.Plan acceptedPlan() { return cachedPlan; }
    private LodScatter.Config scatterConfig;
    private DirectLodPlanner.Plan cachedPlan;
    private volatile Estimate workingSet;
    public Estimate workingSet() { return workingSet; }
    public void setProjection(ScreenSpaceLod value) { planning.setProjection(value); }
    private volatile boolean budgetLimited;
    private double cameraY;

    public TileScheduler(WorldDefinition world,LodDiskCache diskCache,CompletableFuture<String> cacheIdentity) {
        this.world=world;
        this.diskCache=diskCache;
        this.cacheIdentity=cacheIdentity;
        var settings=LodSettings.get();
        scatterConfig=new LodScatter.Config(settings.scatterStrength(),settings.scatterScale(),settings.scatterSeedOffset(),settings.noiseBottom(),settings.noiseTop(),settings.scatterMode(),settings.noiseEnabled());
        retainedSamples.setLimit(Math.max(1,LodSettings.toBytes(LodSettings.effectiveHeapGiB())/2));
        surfaceCache=new WorldTerrainSampler.Shared(world,() -> closed);
        generator=new TileGenerator(world,surfaceCache);
    }
    /** Replan only changed representations; the previous resident stays drawable. */
    public void setPlaneThreshold(int threshold) {setRepresentation(threshold,LodSettings.get().generatePlaneTiles(),LodSettings.get().generateVoxelTiles());}
    private void setRepresentation(int threshold,boolean planes,boolean voxels) {
        boolean structures=LodSettings.get().generateStructures(),trees=LodSettings.get().generateTrees();
        boolean opaque=LodSettings.get().opaqueLeaves();
        boolean heightmaps=LodSettings.get().generateHeightmapTiles(),stepped=LodSettings.get().steppedHeightmap();
        boolean changed=generateHeightmaps!=heightmaps || steppedHeightmap!=stepped || generatePlanes!=planes || generateVoxels!=voxels || generateStructures!=structures || generateTrees!=trees || opaqueLeaves!=opaque;
        if(!changed && planeThreshold==threshold)return;
        if(!changed && (!planes || !heightmaps && !voxels)){planeThreshold=threshold;return;}
        boolean enableVolume=voxels && !generateVoxels;
        synchronized(publicationLock) {
            planeThreshold=threshold;steppedHeightmap=stepped;generateHeightmaps=heightmaps;generatePlanes=planes;generateVoxels=voxels;generateStructures=structures;generateTrees=trees;opaqueLeaves=opaque;
            boolean allowed=planes || heightmaps || voxels;
            for(var old:entries.values()) {
                var resident=old.resident;
                boolean needsBuild=allowed && needsReplacement(old,resident,threshold,planes,heightmaps,voxels,stepped,
                    enableVolume,structures,trees,opaque);
                if(!needsBuild && old.state==State.RESIDENT)continue;
                var next=new Entry(old.key,++nextRevision,threshold);
                next.resident=resident;next.lastUsedNanos=old.lastUsedNanos;
                next.state=needsBuild || resident==null?State.MISSING:State.RESIDENT;
                if(entries.replace(old.key,old,next)) discardCacheRead(old);
            }
        }
    }
    private static boolean needsReplacement(Entry entry,Resident resident,int threshold,boolean planes,
                                            boolean heightmaps,boolean voxels,boolean stepped,boolean enableVolume,
                                            boolean structures,boolean trees,boolean opaqueLeaves) {
        if(resident==null)return true;
        var current=resident.representation;
        boolean volume=current==TileRepresentationSelector.Type.VOXEL;
        var desired=TileRepresentationSelector.select(entry.key,resident.seaLevel,resident.maxY,threshold,
            planes,heightmaps,voxels,volume,volume);
        if(current!=desired || trees!=resident.trees)return true;
        if(desired==TileRepresentationSelector.Type.PLANE)return false;
        if(desired==TileRepresentationSelector.Type.HEIGHTMAP &&
            (stepped!=resident.stepped || enableVolume && entry.key.spacing()<=2))return true;
        return supportsStructures(entry.key) && structures!=resident.structures
            || (trees || structures) && entry.key.spacing()==1 && opaqueLeaves!=resident.opaqueLeaves;
    }
    private void updateQuadFormat() {
        boolean nextFormat=LodSettings.get().packedQuadMesh();if(nextFormat==packedQuadMesh)return;
        synchronized(publicationLock) {
            packedQuadMesh=nextFormat;
            if(!generateVoxels && (!generateHeightmaps || !steppedHeightmap))return;
            for(var old:entries.values()) {
                if(old.key.spacing()==1 || (old.resident!=null && old.resident.representation==TileRepresentationSelector.Type.PLANE && old.state==State.RESIDENT))continue;
                var next=new Entry(old.key,++nextRevision,planeThreshold);
                next.resident=old.resident;next.lastUsedNanos=old.lastUsedNanos;
                if(entries.replace(old.key,old,next)) discardCacheRead(old);
            }
        }
    }
    public final class CompressionScene {
        private final java.util.List<TileKey> tiles;
        private final LodSettings.Values settings;
        private final int x,z,radius;
        private boolean diskReadTimedOut;

        private CompressionScene(java.util.List<TileKey> tiles,LodSettings.Values settings,int x,int z,int radius) {
            this.tiles=tiles;this.settings=settings;this.x=x;this.z=z;this.radius=radius;
        }

        public WorldDefinition world() { return world; }
        public java.util.List<TileKey> tiles() { return tiles; }
        public LodSettings.Values settings() { return settings; }

        public TileCacheData prepare(TileGenerator generator,TileKey key,java.util.function.BooleanSupplier cancelled)
                throws InterruptedException,java.util.concurrent.ExecutionException {
            var request=new TileGenerator.Request(key,settings.generateStructures(),settings.generateTrees(),
                settings.opaqueLeaves(),settings.steppedHeightmap(),settings.generatePlaneTiles(),settings.generateHeightmapTiles(),
                settings.generateVoxelTiles(),settings.planeThreshold(),x,z,radius,new long[8],cancelled,cancelled);
            boolean supported=settings.generateStructures() && supportsStructures(key);
            boolean adapted=supported && (settings.generateHeightmapTiles() || settings.generateVoxelTiles())
                && DirectLodPlanner.intersects(key,x,z,radius);
            boolean captureStructures=supported && world.detachedDecorations() && fullDecorationCoverage(request);
            var context=SampleContext.of(settings.generation(),adapted,request.generateTrees());
            var diskKey=cacheKey(key,context);
            TileCacheData reusable=null;
            var entry=entries.get(key);
            if(entry!=null) {
                var resident=entry.resident;
                if(resident!=null && resident.surface!=null && context.equals(resident.surface.context)) {
                    var data=resident.surface.data;
                    if(data!=null && !needsReplacement(entry,resident,request.threshold(),request.planes(),request.heightmaps(),
                        request.voxels(),request.stepped(),false,request.generateStructures(),request.generateTrees(),request.opaqueLeaves())
                        && (!captureStructures || data.plane()!=null || data.structures()!=null)) {
                        return data;
                    }
                    reusable=data!=null?data:new TileCacheData(resident.seaLevel,resident.maxY,resident.samples,null,null,null);
                }
                synchronized(publicationLock) {
                    var attempt=entry.cacheAttempt;
                    if(diskKey!=null && entry.cached!=null && attempt!=null && diskKey.equals(attempt.key)
                        && attempt.token==diskCache.epoch())reusable=entry.cached.data();
                }
            }
            if(diskKey!=null && !diskReadTimedOut && (reusable==null || captureStructures
                && reusable.plane()==null && reusable.structures()==null)) {
                var pending=diskCache.readForBenchmark(diskKey,() -> !closed && !cancelled.getAsBoolean());
                try {
                    var data=pending.get(2,TimeUnit.SECONDS);
                    if(data!=null)reusable=data;
                } catch(java.util.concurrent.TimeoutException busy) {
                    diskReadTimedOut=true;
                } finally {
                    pending.cancel(false);
                }
            }
            return generator.captureCacheTile(request,settings.generation(),adapted,captureStructures,reusable);
        }
    }

    public CompressionScene compressionScene(java.util.function.Predicate<TileKey> inView) {
        var settings=LodSettings.get();
        if(closed || !settings.generationEnabled() || wanted.isEmpty())return null;
        int x=(int)cameraX,z=(int)cameraZ;
        var tiles=wanted.stream().filter(inView).sorted(Comparator.comparingDouble((TileKey key) -> {
            double dx=key.originX()+key.blocks()/2.0-x,dz=key.originZ()+key.blocks()/2.0-z;
            return dx*dx+dz*dz;
        }).thenComparingInt(TileKey::x).thenComparingInt(TileKey::z)
            .thenComparingInt(TileKey::spacing).thenComparingInt(TileKey::sizeSpacing)).toList();
        return tiles.isEmpty()?null:new CompressionScene(tiles,settings,x,z,structureRadius);
    }

    public String productionStatus() {
        long tiles=sampledTiles.sum();
        return "budgetLimited="+budgetLimited+" visibleLevels="+drawn.stream().map(TileKey::spacing).collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new))+" visible="+drawn.size()+" target="+requested.size()+" workers="+workerCount+" admission="+admissionLimit+" inFlight="+inFlight.get()+" prefetch="+prefetchEnabled+" cancelled="+cancelledTiles.sum()+" produced="+tiles+" sampleMs="+(tiles==0?0:samplingNanos.sum()/tiles/1_000_000)
            +" meshMs="+(tiles==0?0:meshingNanos.sum()/tiles/1_000_000)+" "+surfaceCache.status()+" "+generator.status();
    }

    public void update(int x,int z,int radiusChunks,int maxTiles,int gameFps) {
        update(x,0,z,radiusChunks,maxTiles,gameFps,1080,70,1);
    }
    public void update(int x,int y,int z,int radiusChunks,int maxTiles,int gameFps,int screenHeight,double fov,double quality) {
        update(x,y,z,radiusChunks,maxTiles,gameFps,screenHeight,fov,quality,null);
    }
    public void update(int x,int y,int z,int radiusChunks,int maxTiles,int gameFps,int screenHeight,double fov,double quality,
                       java.util.function.Predicate<TileKey> inView) {
        if(closed) return;
        if(world.mode()==WorldDefinition.Mode.LOADED_CHUNKS)
            radiusChunks=Math.min(radiusChunks,net.minecraft.client.Minecraft.getInstance().options.getEffectiveRenderDistance()+1);
        setRepresentation(LodSettings.get().planeThreshold(),LodSettings.get().generatePlaneTiles(),LodSettings.get().generateVoxelTiles());
        updateQuadFormat();
        if(lastVramMode!=LodSettings.get().vramGiB() || lastAdaptiveLods!=LodSettings.get().adaptiveLods()) { prefetchEnabled=true;lastVramMode=LodSettings.get().vramGiB();lastAdaptiveLods=LodSettings.get().adaptiveLods(); }
        cameraX=x; cameraY=y; cameraZ=z; structureRadius=Math.min(4096,radiusChunks*16);
        if(TileKey.WORLD) {
            if(LodSettings.get().enabled() || LodSettings.get().renderTiles() || LodSettings.get().genPreview()) updateDynamic(x,y,z,radiusChunks,screenHeight,fov,quality);
        } else {
        var next=planner.update(x,z,radiusChunks,maxTiles);
        // Prepare one tile beyond the measured disk before it becomes visible. A second
        // tile of retention prevents boundary oscillation from destroying ready buffers.
        // Both rings count against the same working-set limit, never against coverage.
        var prefetch=prefetchEnabled?prefetchPlanner.update(x,z,Math.addExact(radiusChunks,32),maxTiles):next;
        var retention=prefetchEnabled?retentionPlanner.update(x,z,Math.addExact(radiusChunks,64),maxTiles):next;
        var settings=dev.faraway.k7q4m9.client.LodSettings.get();
        var visibleNext=visibleLevels(next,settings.minLodVisible(),settings.maxLodVisible());
        var visiblePrefetch=visibleLevels(prefetch,settings.minLodVisible(),settings.maxLodVisible());
        if(!visibleNext.equals(wanted) || !visiblePrefetch.equals(requested)) {
            workingSet=Estimate.of(visibleNext,visiblePrefetch);
            wanted=visibleNext; requested=visiblePrefetch;
            removeEntries(e -> !retention.contains(e.key) || !inVisibleRange(e.key,settings.minLodVisible(),settings.maxLodVisible()));
            for(TileKey key:visiblePrefetch) entries.computeIfAbsent(key,k -> new Entry(k,++nextRevision));
        }
        }
        long cacheNow=System.nanoTime();
        if(LodSettings.get().heapGiB()==0) {
            surfaceCache.expire(cacheNow); generator.expire(cacheNow);
        }
        for(var entry:entries.values()) {
            if(requested.contains(entry.key) || drawn.contains(entry.key) || entry.resident==null) entry.lastUsedNanos=cacheNow;
        }
        admissionLimit=LodSettings.activeWorkers();
        long configuredHeap=dev.faraway.k7q4m9.client.LodSettings.toBytes(dev.faraway.k7q4m9.client.LodSettings.effectiveHeapGiB());
        var generation=LodSettings.get().generation();
        updatePoolLimits(generation,configuredHeap);
        outputs.setLimit(Math.max(RESULT_RESERVATION_BYTES,Math.min(RESULT_RESERVATION_BYTES*workerCount*2,configuredHeap/8)));
        var runtime=Runtime.getRuntime();
        if(runtime.totalMemory()-runtime.freeMemory() >= runtime.maxMemory()*0.95) return;
        if(admissionLimit==0 || !LodSettings.get().generationEnabled()) return;
        if(generation.priority()==LodSettings.GenerationPriority.VIEW_FIRST && inView==null)return;
        if(diskCache!=null && LodSettings.diskCache().enabled() && !cacheIdentity.isDone())return;
        long now=System.nanoTime();
        var candidates=new ArrayList<Entry>();
        var viewPending=missingInView(inView);
        boolean primaryReady=wanted.stream().allMatch(this::resident);
        boolean deferAdaptive=LodSettings.get().adaptiveLods() && !primaryReady;
        for(Entry entry:entries.values()) {
            if(!requested.contains(entry.key) || deferAdaptive && !wanted.contains(entry.key)
                || !viewPending.isEmpty() && !viewPending.contains(entry.key)) {
                // An old camera plan must not hold the cache queue ahead of new primary tiles.
                if(entry.cached!=null || entry.state==State.CACHE_LOADING) {
                    synchronized(publicationLock) {
                        if(entry.state==State.MISSING || entry.state==State.CACHE_LOADING)cancelCacheRead(entry);
                    }
                }
                continue;
            }
            if(entry.state==State.MISSING && entry.retryAt<=now && entry.failures<3)candidates.add(entry);
        }
        candidates.sort(Comparator.<Entry>comparingInt(entry -> wanted.contains(entry.key)?0:1)
            .thenComparingDouble(entry -> priority(entry,now)));
        int submitted=dispatchReadyTiles(now,viewPending),cacheReads=0;
        for(Entry entry:candidates) {
            if(submitted==workerCount || inFlight.get()>=admissionLimit || executor.getQueue().remainingCapacity()==0) break;
            if(entry.cacheAttempt==null && cacheReads>=Math.max(16,admissionLimit*2))continue;
            if(!prepareCacheRead(entry,generation)) { cacheReads++;continue; }
            boolean tryPool=generation.poolEnabled() && entry.cached==null;
            if(tryPool && partialPoolFull()) {
                if(viewPending.isEmpty())break;
                // Parked background tiles retain their samples while visible tiles use the regular path.
                tryPool=false;
            }
            if(tryPool && usePool(entry)) {
                long bytes=partialBytes(entry.key);
                if(canUsePartialBudget(bytes)) {
                    if(startPartial(entry,generation,bytes)) {
                        submitted++;
                        continue;
                    }
                    if(viewPending.isEmpty())break;
                }
            }
            var reservation=outputs.tryReserve(RESULT_RESERVATION_BYTES);
            if(reservation==null) break;
            entry.state=State.QUEUED; inFlight.incrementAndGet();
            long queuedAt=WorldgenProfiler.enabled()?System.nanoTime():0;
            try { executor.execute(() -> generate(entry,reservation,queuedAt,null,generation)); submitted++; }
            catch(RejectedExecutionException stopping) { entry.state=State.MISSING; inFlight.decrementAndGet(); reservation.close(); break; }
        }
    }

    private Set<TileKey> missingInView(java.util.function.Predicate<TileKey> inView) {
        if(inView==null)return Set.of();
        var pending=new HashSet<TileKey>();
        for(var key:wanted) {
            var entry=entries.get(key);
            if(entry!=null && entry.state!=State.RESIDENT && entry.failures<3 && inView.test(key))pending.add(key);
        }
        return pending;
    }

    private boolean prepareCacheRead(Entry entry,LodSettings.GenerationOptions options) {
        if(diskCache==null || !LodSettings.diskCache().enabled())return true;
        if(!cacheIdentity.isDone())return false;
        var key=cacheKey(entry,options,adaptStructures(entry));
        if(key==null)return true;
        long token=diskCache.epoch();
        synchronized(publicationLock) {
            if(!current(entry))return false;
            var old=entry.cacheAttempt;
            if(old!=null && old.token==token && old.key.equals(key))return true;
            cancelCacheRead(entry);
            var attempt=new CacheAttempt(key,token);
            entry.cacheAttempt=attempt;
            entry.state=State.CACHE_LOADING;
            if(!diskCache.read(key,token,() -> current(entry) && entry.cacheAttempt==attempt,hit -> {
                synchronized(publicationLock) {
                    if(!current(entry) || entry.cacheAttempt!=attempt || token!=diskCache.epoch()) {
                        if(hit!=null)hit.close();
                        if(entry.cacheAttempt==attempt)cancelCacheRead(entry);
                        return;
                    }
                    entry.cached=hit;
                    entry.state=State.MISSING;
                }
            })) cancelCacheRead(entry);
        }
        return false;
    }

    private LodDiskCache.Key cacheKey(Entry entry,LodSettings.GenerationOptions options,boolean adapted) {
        return cacheKey(entry.key,SampleContext.of(options,adapted,entry.generateTrees));
    }

    private record SampleContext(LodSettings.ScratchTerrain scratchTerrain,boolean selectedSurface,boolean adapted,boolean trees) {
        static SampleContext of(LodSettings.GenerationOptions options,boolean adapted,boolean trees) {
            return new SampleContext(options.scratchTerrain(),options.selectedSurface(),adapted,trees);
        }
    }

    private LodDiskCache.Key cacheKey(TileKey key,SampleContext context) {
        if(diskCache==null || !LodSettings.diskCache().enabled() || world.mode()==WorldDefinition.Mode.LOADED_CHUNKS
            || world.gpuSamplingCompatible() && key.spacing()>=2) return null;
        int stride=key.blocks()/key.spacing()+2;
        if((long)stride*stride*64>8L*1024*1024)return null;
        var identity=cacheIdentity.getNow(null);
        if(identity==null)return null;
        var scope=identity+"/"+cacheBlendMaxLod+"/"+context.scratchTerrain
            +"/"+context.selectedSurface+"/"+context.adapted+"/"+context.trees;
        return new LodDiskCache.Key(scope,key);
    }

    private static boolean fullDecorationCoverage(TileGenerator.Request request) {
        var key=request.key();
        long dx=Math.max(Math.abs((long)key.originX()-32-request.cameraX()),
            Math.abs((long)key.originX()+key.blocks()+32-request.cameraX()));
        long dz=Math.max(Math.abs((long)key.originZ()-32-request.cameraZ()),
            Math.abs((long)key.originZ()+key.blocks()+32-request.cameraZ()));
        return dx*dx+dz*dz<=(long)request.radius()*request.radius();
    }

    private static void discardCacheRead(Entry entry) {
        if(entry.cached!=null) {
            entry.cached.close();
            entry.cached=null;
        }
    }

    private static void cancelCacheRead(Entry entry) {
        discardCacheRead(entry);
        entry.cacheAttempt=null;
        if(entry.state==State.CACHE_LOADING)entry.state=State.MISSING;
    }

    private boolean usePool(Entry entry) {
        return (entry.resident==null || entry.resident.representation!=TileRepresentationSelector.Type.PLANE
            || entry.resident.samples==null || entry.generateStructures!=entry.resident.structures)
            && WorldTerrainSampler.resumableSurface(world,entry.key.spacing());
    }

    private static long partialBytes(TileKey key) {
        long stride=key.blocks()/key.spacing()+2L;
        return 512+48*stride*stride;
    }

    private long availablePoolBytes() {
        return Math.max(0,Math.min(partialByteLimit,sampleAndPoolBytes-retainedSamples.used()));
    }

    private boolean canUsePartialBudget(long bytes) {
        synchronized(publicationLock) {
            // A tile larger than the available pool can still use the ordinary worker path.
            return bytes<=partialByteLimit && (!partialTiles.isEmpty() || bytes<=availablePoolBytes());
        }
    }

    private boolean partialPoolFull() {
        synchronized(publicationLock) {
            return !partialTiles.isEmpty()
                && (partialTiles.size()>=partialTileLimit || partialReservedBytes>=availablePoolBytes());
        }
    }

    private void adjustSampleLimit() {
        retainedSamples.setLimit(Math.max(1,sampleAndPoolBytes-partialReservedBytes));
    }

    private void updatePoolLimits(LodSettings.GenerationOptions options,long heap) {
        synchronized(publicationLock) {
            sampleAndPoolBytes=heap/2;
            partialTileLimit=options.poolEnabled()?admissionLimit*options.poolMultiplier():0;
            partialByteLimit=options.poolEnabled()?Math.min(options.effectivePoolBytes(heap),sampleAndPoolBytes):0;
            var iterator=partialTiles.values().iterator();
            while(iterator.hasNext()) {
                var partial=iterator.next();
                if(partial.pause==null || poolAllowed(partial)) continue;
                iterator.remove();
                discardPartial(partial);
            }
            adjustSampleLimit();
        }
    }

    private boolean poolAllowed(PartialTile partial) {
        return workAllowed(partial.entry) && requested.contains(partial.entry.key) && LodSettings.get().generation().poolEnabled();
    }

    private boolean startPartial(Entry entry,LodSettings.GenerationOptions options,long bytes) {
        synchronized(publicationLock) {
            if(partialTiles.containsKey(entry) || partialTiles.size()>=partialTileLimit || bytes>availablePoolBytes()-partialReservedBytes) return false;
            var partial=new PartialTile(entry,options,adaptStructures(entry),bytes);
            partialTiles.put(entry,partial);
            partialReservedBytes+=bytes;
            adjustSampleLimit();
            if(submitPartial(partial,null)) return true;
            partialTiles.remove(entry);
            discardPartial(partial);
            return false;
        }
    }

    private int dispatchReadyTiles(long now,Set<TileKey> viewPending) {
        synchronized(publicationLock) {
            if(partialTiles.isEmpty()) return 0;
            var ready=new ArrayList<PartialTile>();
            for(var partial:partialTiles.values())
                if(partial.pause!=null && partial.pause.readyAt!=0 && poolAllowed(partial)
                    && (viewPending.isEmpty() || viewPending.contains(partial.entry.key)))ready.add(partial);
            ready.sort(Comparator.<PartialTile>comparingInt(partial -> wanted.contains(partial.entry.key)?0:1)
                .thenComparingDouble(partial -> priority(partial.entry,now)));
            int submitted=0;
            for(var partial:ready) {
                if(submitted==workerCount || inFlight.get()>=admissionLimit || executor.getQueue().remainingCapacity()==0) break;
                var output=partial.surfaceReady()?outputs.tryReserve(RESULT_RESERVATION_BYTES):null;
                if(partial.surfaceReady() && output==null) continue;
                if(!submitPartial(partial,output)) {
                    if(output!=null) output.close();
                    break;
                }
                submitted++;
            }
            return submitted;
        }
    }

    private boolean submitPartial(PartialTile partial,ByteBudget.Reservation output) {
        var pause=partial.pause;
        var entry=partial.entry;
        partial.pause=null;
        entry.state=State.QUEUED;
        inFlight.incrementAndGet();
        long queuedAt=WorldgenProfiler.enabled()?System.nanoTime():0;
        try {
            executor.execute(() -> {
                // A submitted stage takes ownership before it accesses the retained array.
                synchronized(publicationLock) {
                    if(pause!=null) {
                        parkedTiles--;
                        parkedBytes-=partial.bytes;
                    }
                }
                partial.chargePause(pause);
                if(output==null) samplePartial(partial,queuedAt);
                else generate(entry,output,queuedAt,partial,partial.options);
            });
            return true;
        } catch(RejectedExecutionException stopping) {
            inFlight.decrementAndGet();
            partial.pause=pause;
            entry.state=pause==null?State.MISSING:State.WAITING;
            return false;
        }
    }

    private boolean adaptStructures(Entry entry) {
        return entry.generateStructures && (entry.generateHeightmaps || entry.generateVoxels) && supportsStructures(entry.key)
            && DirectLodPlanner.intersects(entry.key,cameraX,cameraZ,structureRadius);
    }

    private void samplePartial(PartialTile partial,long queuedAt) {
        var entry=partial.entry;
        if(partial.started==0) {
            partial.started=System.nanoTime();
            partial.profile=WorldgenProfiler.tile(entry.key,entry.created,queuedAt);
        }
        var scope=WorldgenProfiler.scope(partial.profile,Phase.OTHER);
        Parked next=null;
        ByteBudget.Reservation output=null;
        try {
            if(!poolAllowed(partial)) return;
            entry.state=State.SAMPLING;
            var sampler=generator.sampler();
            sampler.prepare(partial.adapted,partial.options);
            int spacing=entry.key.spacing(),stride=entry.key.blocks()/spacing+2;
            if(partial.samples==null) partial.samples=new SurfaceSample[Math.multiplyExact(stride,stride)];
            int ox=entry.key.originX()-spacing,oz=entry.key.originZ()-spacing;
            try(var ignored=CachePause.allow(true)) {
                for(;partial.nextSample<partial.samples.length;partial.nextSample++) {
                    if(!poolAllowed(partial)) return;
                    int i=partial.nextSample;
                    partial.samples[i]=sampler.sample(ox+i%stride*spacing,oz+i/stride*spacing,spacing);
                }
            }
            partial.sampledAt=System.nanoTime();
            next=new Parked(null);
        } catch(CachePause.Pending pending) {
            next=new Parked(pending.result());
        } catch(CancellationException cancelled) {
            // A replan or world change releases the partial array below.
        } catch(Exception failure) {
            scope.close();
            generationFailed(entry,partial.profile,failure);
        } finally {
            scope.close();
            synchronized(publicationLock) {
                if(next!=null && poolAllowed(partial)) {
                    if(partial.surfaceReady()) output=outputs.tryReserve(RESULT_RESERVATION_BYTES);
                    if(output==null) parkPartial(partial,next);
                } else {
                    partialTiles.remove(entry);
                    discardPartial(partial);
                    adjustSampleLimit();
                }
                if(output==null) inFlight.decrementAndGet();
            }
        }
        if(output!=null) generate(entry,output,queuedAt,partial,partial.options);
    }

    private void parkPartial(PartialTile partial,Parked pause) {
        partial.pause=pause;
        parkedTiles++;
        parkedBytes+=partial.bytes;
        partial.entry.state=State.WAITING;
    }

    private void releasePartialSamples(PartialTile partial) {
        synchronized(publicationLock) {
            if(partialTiles.remove(partial.entry,partial)) {
                partialReservedBytes-=partial.bytes;
                adjustSampleLimit();
            }
        }
    }

    private void discardPartial(PartialTile partial) {
        if(partial.pause!=null) {
            parkedTiles--;
            parkedBytes-=partial.bytes;
            partial.chargePause(partial.pause);
        }
        partialReservedBytes-=partial.bytes;
        if(partial.profile!=null) partial.profile.cancelled();
        if(current(partial.entry)) partial.entry.state=State.MISSING;
    }

    private void updateDynamic(int x,int y,int z,int radiusChunks,int height,double fov,double samplePixels) {
        var limits=dev.faraway.k7q4m9.client.LodSettings.get();
        var nextScatter=new LodScatter.Config(limits.scatterStrength(),limits.scatterScale(),limits.scatterSeedOffset(),limits.noiseBottom(),limits.noiseTop(),limits.scatterMode(),limits.noiseEnabled());
        if(!nextScatter.equals(scatterConfig)) { scatterConfig=nextScatter; cachedPlan=null; }
        cachedPlan=planning.update(x,y,z,world.heights().getMinY(),world.heights().getMaxY(),
            radiusChunks,height,fov,samplePixels,limits,scatterConfig);
        if(cachedPlan==null)return;
        var plan=cachedPlan;
        var target=visibleLevels(plan.leaves(),limits.minLodVisible(),limits.maxLodVisible());
        budgetLimited=plan.budgetLimited() && plan.deferred().stream().anyMatch(key -> Integer.numberOfTrailingZeros(key.spacing())>=limits.minLodVisible());
        var demand=new HashSet<TileKey>(target);
        if(limits.adaptiveLods() && prefetchEnabled) demand.addAll(adaptiveVariants(target,limits.minLodVisible(),limits.maxLodVisible(),limits.adaptiveMaxLod()));
        if(workingSet==null || !target.equals(wanted) || !demand.equals(requested))
            workingSet=Estimate.of(target,demand);
        for(var key:demand) entries.computeIfAbsent(key,k -> new Entry(k,++nextRevision));
        var ready=new HashSet<TileKey>();
        for(var e:entries.values()) if(e.resident!=null) ready.add(e.key);
        var previous=visibleLevels(drawn,limits.minLodVisible(),limits.maxLodVisible());
        var visible=resolveTransitions(previous,target,ready,visibleLevels(plan.deferred(),limits.minLodVisible(),limits.maxLodVisible()));
        var keep=new HashSet<TileKey>(demand); keep.addAll(visible);
        // Distance changes only change demand. Keep completed meshes as an idle cache
        // until byte-budget pressure evicts them, so shrinking then growing reuses work.
        for(var e:entries.values()) if(e.resident!=null) keep.add(e.key);
        removeEntries(e -> !keep.contains(e.key));
        wanted=target; requested=Set.copyOf(demand);
        if(!drawn.equals(visible))drawn=Set.copyOf(visible);
    }
    /** Only primary targets spawn variants; equal footprint, no recursive prefetch. */
    public static Set<TileKey> adaptiveVariants(Set<TileKey> targets,int min,int max) { return adaptiveVariants(targets,min,max,6); }
    public static Set<TileKey> adaptiveVariants(Set<TileKey> targets,int min,int max,int limit) {
        var variants=new HashSet<TileKey>();
        for(var key:targets) {
            int lod=Integer.numberOfTrailingZeros(key.spacing());if(lod>limit)continue;
            for(int adjacent:new int[]{lod-1,lod+1}) if(adjacent>=Math.max(0,min)&&adjacent<=Math.min(18,max) && (1L<<adjacent)<=key.blocks())
                variants.add(new TileKey(key.x(),key.z(),1<<adjacent,key.sizeSpacing()));
        }
        variants.removeAll(targets);return Set.copyOf(variants);
    }
    private static TileKey parent(TileKey key) {
        if(key.sizeSpacing()>=WorldGrid.SPACING) return null;
        int size=key.sizeSpacing()*2;
        return new TileKey(Math.floorDiv(key.x(),2),Math.floorDiv(key.z(),2),size,size);
    }
    private static TileKey region(TileKey key) { return new TileKey(key.x(),key.z(),key.sizeSpacing(),key.sizeSpacing()); }
    /** Commit overlapping replacement tiles together only after all are resident. */
    public static Set<TileKey> resolveTransitions(Set<TileKey> previous,Set<TileKey> target,Set<TileKey> resident,Set<TileKey> deferred) {
        var old=new HashSet<TileKey>(previous); old.retainAll(resident); old.removeAll(target);
        var missing=new HashSet<TileKey>(target); missing.removeAll(resident); missing.addAll(deferred);
        var missingAncestors=ancestors(missing);
        var missingRegions=regions(missing);
        var held=new HashSet<TileKey>();
        for(var key:old) if(overlaps(key,missingRegions,missingAncestors)) held.add(key);
        var ready=new HashSet<TileKey>(target); ready.retainAll(resident);
        Set<TileKey> withheld;
        boolean changed;
        do {
            var heldAncestors=ancestors(held);
            var heldRegions=regions(held);
            withheld=new HashSet<>();
            for(var key:ready) if(overlaps(key,heldRegions,heldAncestors)) withheld.add(key);
            var withheldAncestors=ancestors(withheld);
            var withheldRegions=regions(withheld);
            changed=false;
            for(var key:old) if(!held.contains(key) && overlaps(key,withheldRegions,withheldAncestors)) changed|=held.add(key);
        } while(changed);
        ready.removeAll(withheld); ready.addAll(held);
        return ready;
    }
    private static Set<TileKey> ancestors(Set<TileKey> keys) {
        var result=new HashSet<TileKey>();
        for(var key:keys) for(TileKey k=region(key);k!=null;k=parent(k)) result.add(k);
        return result;
    }
    private static boolean overlaps(TileKey key,Set<TileKey> keys,Set<TileKey> keyAncestors) {
        if(keyAncestors.contains(region(key))) return true;
        for(TileKey k=region(key);k!=null;k=parent(k)) if(keys.contains(k)) return true;
        return false;
    }
    private static Set<TileKey> regions(Set<TileKey> keys) { var result=new HashSet<TileKey>(); for(var key:keys) result.add(region(key)); return result; }
    private boolean resident(TileKey key) { var e=entries.get(key); return e!=null && e.resident!=null; }
    public int[][] lodProgress(int minLevel,int maxLevel) {
        int[][] progress=new int[19][2];
        for(var key:wanted) {
            int level=Integer.numberOfTrailingZeros(key.spacing());
            if(level<minLevel || level>maxLevel || level>=progress.length) continue;
            progress[level][0]++;
            if(resident(key)) progress[level][1]++;
        }
        return progress;
    }
    public Set<TileKey> displayedTiles() {
        if(TileKey.WORLD)return drawn;
        var visible=new HashSet<TileKey>();for(var key:wanted)if(resident(key))visible.add(key);return Set.copyOf(visible);
    }
    public boolean drawable(TileKey key) { return !TileKey.WORLD || drawn.contains(key); }
    public java.util.List<TileKey> missingPreviewTiles() {
        var result=new java.util.ArrayList<TileKey>();
        for(var key:wanted) if(!resident(key)) result.add(key);
        return result;
    }
    private double priority(Entry entry,long now) {
        var key=entry.key;
        double dx=Math.max(0,Math.max(key.originX()-cameraX,cameraX-((double)key.originX()+key.blocks())));
        double dz=Math.max(0,Math.max(key.originZ()-cameraZ,cameraZ-((double)key.originZ()+key.blocks())));
        double dy=Math.max(0,Math.max(world.heights().getMinY()-cameraY,cameraY-world.heights().getMaxY()));
        return dx*dx+dy*dy+dz*dz;
    }
    public static boolean inVisibleRange(TileKey key,int minLevel,int maxLevel) {
        int level=Integer.numberOfTrailingZeros(key.spacing());
        return level>=minLevel && level<=maxLevel;
    }
    public static Set<TileKey> visibleLevels(Set<TileKey> keys,int minLevel,int maxLevel) {
        var result=new HashSet<TileKey>();
        for(var key:keys) if(inVisibleRange(key,minLevel,maxLevel)) result.add(key);
        return result;
    }
    private boolean current(Entry entry) {
        var settings=dev.faraway.k7q4m9.client.LodSettings.get();
        return !closed && entries.get(entry.key)==entry && inVisibleRange(entry.key,settings.minLodVisible(),settings.maxLodVisible());
    }
    private void removeEntries(java.util.function.Predicate<Entry> predicate) {
        synchronized(publicationLock) {
            for(var entry:entries.values()) if(predicate.test(entry) && entries.remove(entry.key,entry)) {
                discardCacheRead(entry);
                if(entry.resident!=null) entry.resident.close();
            }
        }
    }
    private boolean workAllowed(Entry entry) { return current(entry) && LodSettings.get().generationEnabled(); }
    private void generate(Entry entry,ByteBudget.Reservation reservation,long queuedAt,PartialTile partial,LodSettings.GenerationOptions options) {
        boolean handedOff=false;
        Parked next=null;
        SurfaceSamples savedSurface=null;
        var profile=partial==null?WorldgenProfiler.tile(entry.key,entry.created,queuedAt):partial.profile;
        var profileScope=WorldgenProfiler.scope(profile,Phase.OTHER);
        try {
            if(!workAllowed(entry) || partial!=null && !poolAllowed(partial)) return;
            entry.state=State.SAMPLING;
            java.util.Arrays.fill(entry.decorationPhases,0);
            var sampler=generator.sampler();
            var request=generationRequest(entry);
            long start=partial==null?System.nanoTime():partial.started;
            boolean adapted=partial==null?adaptStructures(entry):partial.adapted;
            sampler.prepare(adapted,options);
            var context=SampleContext.of(options,adapted,entry.generateTrees);
            var cacheKey=cacheKey(entry.key,context);
            var attempt=entry.cacheAttempt;
            LodDiskCache.Hit diskHit=null;
            synchronized(publicationLock) {
                if(entry.cached!=null && attempt!=null && attempt.token==diskCache.epoch() && Objects.equals(attempt.key,cacheKey))
                    diskHit=entry.cached;
                discardCacheRead(entry);
            }
            var persisted=diskHit==null?null:diskHit.data();
            TileMesh mesh,preparedDecorations=null;
            var extra=persisted==null?null:persisted.smoothHalo();
            var plane=persisted==null?null:persisted.plane();
            boolean fullCoverage=entry.generateStructures && supportsStructures(entry.key) && fullDecorationCoverage(request);
            var cachedStructures=persisted==null?null:persisted.structures();
            boolean collect=fullCoverage && cachedStructures==null && ((cacheKey!=null && attempt!=null)
                || retainedSamples.limit()-retainedSamples.used()>=partialBytes(entry.key));
            var captured=collect?new java.util.concurrent.atomic.AtomicReference<Map<BlockPos,BlockState>>():null;
            Consumer<Map<BlockPos,BlockState>> capture=collect?captured::set:null;

            var resident=entry.resident;
            boolean reuseResident=persisted==null && resident!=null && resident.representation==TileRepresentationSelector.Type.PLANE
                && resident.surface!=null && context.equals(resident.surface.context)
                && entry.generateStructures==resident.structures;
            var samples=persisted!=null?TileCacheData.resolveMaterials(persisted.cells()):partial!=null?partial.samples:
                reuseResident?resident.samples:Columns.sampleSurface(entry.key,sampler,() -> !workAllowed(entry));
            long sampled=partial==null?System.nanoTime():partial.sampledAt;
            long meshStarted=System.nanoTime();
            int sampledSea=sampler.seaLevel(),sampledMaximum;
            try(var phase=WorldgenProfiler.scope(Phase.HEIGHTMAPS)) {
                sampledMaximum=persisted==null?PlaneTile.maxSurfaceY(entry.key,sampledSea,samples):persisted.maximumY();
            }
            boolean generatedPlane=TileRepresentationSelector.select(entry.key,sampledSea,sampledMaximum,entry.threshold,entry.generatePlanes,entry.generateHeightmaps,entry.generateVoxels,false,false)==TileRepresentationSelector.Type.PLANE;
            if(partial!=null) {
                // Resolve reusable decoration results before creating a mesh that would have to be parked.
                if(!generatedPlane && decorationsNeeded(entry)) {
                    entry.state=State.STRUCTURES;
                    preparedDecorations=structures(entry,request,sampler,true,fullCoverage?cachedStructures:null,capture);
                    meshStarted=System.nanoTime();
                }
                releasePartialSamples(partial);
            }
            entry.state=State.MESHING;
            if(generatedPlane) {
                try(var phase=WorldgenProfiler.scope(Phase.TERRAIN_MESH)) {
                    mesh=plane==null?generator.plane(request,sampler,samples):TileMesh.plane(plane);
                    plane=mesh.plane();
                    entry.representation=TileRepresentationSelector.Type.PLANE;
                }
            } else {
                try(var phase=WorldgenProfiler.scope(Phase.TERRAIN_MESH)) {
                    var result=generator.terrain(request,sampler,samples,sampledMaximum,extra);
                    mesh=result.mesh();
                    if(result.smoothHalo()!=null)extra=result.smoothHalo();
                    entry.representation=result.type();
                }
            }
            // A tile is not publishable until every supported structure patch is placed
            // and included in the same mesh. No independent, delayed structure stream.
            long terrainMeshDone=System.nanoTime();
            if(preparedDecorations!=null || partial==null && mesh.plane()==null && decorationsNeeded(entry)) {
                entry.state=State.STRUCTURES;
                var decorations=preparedDecorations!=null?preparedDecorations:structures(entry,request,sampler,false,fullCoverage?cachedStructures:null,capture);
                long appendStart=System.nanoTime();
                try(var phase=WorldgenProfiler.scope(Phase.DECORATION_MESH)) { mesh=mesh.append(decorations); }
                entry.decorationPhases[7]=System.nanoTime()-appendStart;
            }
            long beforeBytes=mesh.bytes(),beforeVertices=mesh.vertexCount()+mesh.waterVertexCount(),beforeTriangles=mesh.triangleCount();
            long optimizeStart=System.nanoTime();
            try(var phase=WorldgenProfiler.scope(Phase.OPTIMIZE)) {
                mesh=generator.optimize(request,mesh,entry.packedQuadMesh,entry.representation);
            }
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway mesh metrics lod={} type={} key={} beforeBytes={} beforeVertices={} triangles={} meshMs={} optimizedBytes={} vertices={} indexBytes={} format={} optimizeMs={}",
                Integer.numberOfTrailingZeros(entry.key.spacing()),entry.representation,entry.key,beforeBytes,beforeVertices,beforeTriangles,(optimizeStart-sampled)/1_000_000,
                mesh.bytes(),mesh.vertexCount()+mesh.waterVertexCount(),mesh.indices().remaining(),mesh.quadCount()>0?"quad40":mesh.vertexStride()==8?"grid8":"precise16",(System.nanoTime()-optimizeStart)/1_000_000);
            samplingNanos.add(sampled-start); meshingNanos.add(System.nanoTime()-sampled); sampledTiles.increment();
            long finished=System.nanoTime();
            long meshNanos=terrainMeshDone-meshStarted,decorationNanos=finished-sampled-meshNanos;
            if(profile!=null) profile.add(Phase.GENERATION,finished-start);
            double total=Math.max(1,finished-start);
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway tile timing key={} totalMs={} surfaceMs={} surfacePct={} terrainMeshMs={} terrainMeshPct={} structuresTreesAndMeshMs={} structuresTreesAndMeshPct={} bytes={}",entry.key,
                (finished-start)/1_000_000,(sampled-start)/1_000_000,Math.round(100*(sampled-start)/total),
                meshNanos/1_000_000,Math.round(100*meshNanos/total),
                decorationNanos/1_000_000,Math.round(100*decorationNanos/total),mesh.bytes());
            dev.faraway.k7q4m9.diagnostics.LodTimingStats.TileLogSummary.generated(entry.key,entry.decorationPhases,Integer.numberOfTrailingZeros(entry.key.spacing()),finished-start,sampled-start,meshNanos,decorationNanos,finished-optimizeStart,beforeBytes,mesh.bytes(),beforeVertices,mesh.vertexCount()+mesh.waterVertexCount(),beforeTriangles,mesh.indices().remaining());
            if(mesh.heapBytes()>reservation.bytes() && !reservation.tryGrow(mesh.heapBytes())) throw new IllegalStateException("Terrain and structures exceed the pending-result byte budget");
            synchronized(publicationLock) {
                if(current(entry)) {
                    var savedStructures=captured==null?null:captured.get();
                    if(cacheKey!=null && attempt!=null && !reuseResident && diskCache.epoch()==attempt.token
                        && (persisted==null || plane!=persisted.plane() || extra!=persisted.smoothHalo() || savedStructures!=null)) {
                        var prepared=new TileCacheData(sampledSea,sampledMaximum,samples,extra,plane,
                            savedStructures!=null?savedStructures:cachedStructures);
                        diskCache.write(cacheKey,attempt.token,prepared,
                            diskHit==null?Double.valueOf((finished-start)/1_000_000.0):diskHit.generationMs());
                    }
                    var payload=new TileCacheData(sampledSea,sampledMaximum,samples,
                        entry.representation==TileRepresentationSelector.Type.HEIGHTMAP && !entry.stepped?extra:null,mesh.plane(),
                        !generatedPlane && fullCoverage?(savedStructures!=null?savedStructures:cachedStructures):null);
                    var lease=retainedSamples.tryReserve(payload.heapBytes());
                    if(lease!=null)savedSurface=new SurfaceSamples(samples,payload,context,lease);
                    else if(generatedPlane) {
                        lease=retainedSamples.tryReserve(16L+48L*samples.length);
                        if(lease!=null)savedSurface=new SurfaceSamples(samples,null,context,lease);
                        else if(reuseResident && resident.surface.data==null)savedSurface=resident.surface.retain();
                    }
                    entry.state=State.UPLOAD_PENDING;
                    if(diskHit!=null)diskCache.recordRebuild(finished-start);
                    profileScope.close();
                    long meshReady=profile==null?0:System.nanoTime();
                    completed.add(new Completed(entry,mesh,reservation,finished-start,new Resident(entry.representation,entry.stepped,entry.generateStructures,entry.generateTrees,entry.opaqueLeaves,sampledSea,sampledMaximum,savedSurface),profile,meshReady,diskHit!=null));
                    savedSurface=null;
                    handedOff=true;
                }
            }
        } catch(CachePause.Pending pending) {
            next=new Parked(pending.result());
        } catch(CancellationException cancelled) {
            cancelledTiles.increment();
            // Entry identity invalidates queued, in-flight, and completed work together.
        } catch(Exception failure) {
            profileScope.close();
            generationFailed(entry,profile,failure);
        } finally {
            profileScope.close();
            if(savedSurface!=null) savedSurface.close();
            if(!handedOff) {
                reservation.close();
                synchronized(publicationLock) {
                    if(next!=null && partial!=null && poolAllowed(partial)) parkPartial(partial,next);
                    else {
                        if(partial!=null) releasePartialSamples(partial);
                        if(profile!=null) profile.cancelled();
                        if(current(entry)) entry.state=State.MISSING;
                    }
                }
            }
            inFlight.decrementAndGet();
        }
    }

    private void generationFailed(Entry entry,WorldgenProfiler.Work profile,Exception failure) {
        if(profile!=null) profile.failed();
        entry.failures++;
        entry.error=failure.toString();
        entry.retryAt=System.nanoTime()+Math.min(30,1L<<entry.failures)*1_000_000_000L;
        entry.state=State.MISSING;
        dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.error("Terrain tile {} failed",entry.key,failure);
    }

    private boolean decorationsNeeded(Entry entry) {
        return world.detachedDecorations() && (entry.generateTrees || entry.generateStructures && supportsStructures(entry.key))
            && DirectLodPlanner.intersects(entry.key,cameraX,cameraZ,structureRadius);
    }

    private TileGenerator.Request generationRequest(Entry entry) {
        return new TileGenerator.Request(entry.key,entry.generateStructures,entry.generateTrees,entry.opaqueLeaves,
            entry.stepped,entry.generatePlanes,entry.generateHeightmaps,entry.generateVoxels,entry.threshold,(int)cameraX,(int)cameraZ,structureRadius,entry.decorationPhases,
            () -> !workAllowed(entry),() -> closed || !LodSettings.get().generationEnabled());
    }

    private TileMesh structures(Entry entry,TileGenerator.Request request,WorldTerrainSampler terrain,boolean resumable,
                                Map<BlockPos,BlockState> cachedStructures,Consumer<Map<BlockPos,BlockState>> capture) {
        entry.state=State.STRUCTURES;
        var mesh=generator.decorations(request,terrain,resumable,cachedStructures,capture);
        entry.state=State.MESHING;
        return mesh;
    }

    /** Structure placement is enabled through LOD 3 (8 blocks per sample). */
    public static boolean supportsStructures(TileKey key) { return TileGenerator.supportsStructures(key); }

    public Completed pollCompleted() {
        Completed result;
        while((result=completed.poll())!=null) {
            if(current(result.entry)) return result;
            result.close();
        }
        return null;
    }
    public Set<TileKey> wanted() { return wanted; }
    public boolean retained(TileKey key) { return entries.containsKey(key); }
    /** Pressure is sticky for this candidate: never regenerate and evict the same prefetch loop. */
    public boolean trimToWanted() {
        boolean changed=prefetchEnabled || entries.keySet().stream().anyMatch(key -> !wanted.contains(key) && !drawn.contains(key));
        prefetchEnabled=false; requested=wanted;
        workingSet=Estimate.of(wanted,wanted);
        removeEntries(e -> !wanted.contains(e.key) && !drawn.contains(e.key));
        return changed;
    }
    public int retainedCount() { return entries.size(); }
    public long pendingBytes() { return outputs.used(); }
    /** Completed CPU meshes still queued for upload; active builds have no final triangle count. */
    public long queuedTriangles() { long count=0; for(var item:completed) if(item.isCurrent()) count+=item.mesh().triangleCount(); return count; }
    public void recordQueuedLodTimings(LodTimingStats timings,Set<TileKey> counted) {
        for(var item:completed) item.recordLodTiming(timings,counted);
    }
    public long pendingPeak() { return outputs.peak(); }
    public boolean prefetchReady() {
        for(TileKey key:requested) { var e=entries.get(key); if(e==null || e.state!=State.RESIDENT) return false; }
        return !requested.isEmpty();
    }
    public int residentCount() { return (int)entries.values().stream().filter(e -> wanted.contains(e.key) && e.resident!=null).count(); }
    public int failures() { return (int)entries.values().stream().filter(e -> wanted.contains(e.key) && e.failures>=3).count(); }
    public long oldestMissingNanos() {
        long now=System.nanoTime(),oldest=0;
        for(Entry e:entries.values()) if(wanted.contains(e.key) && e.state!=State.RESIDENT) oldest=Math.max(oldest,now-e.created);
        return oldest;
    }
    @Override public void close() {
        synchronized(publicationLock) {
            closed=true; planning.close(); removeEntries(e -> true); wanted=Set.of(); requested=Set.of();
            var iterator=partialTiles.values().iterator();
            while(iterator.hasNext()) {
                var partial=iterator.next();
                if(partial.pause!=null) {
                    iterator.remove();
                    discardPartial(partial);
                }
            }
            generator.close();
            Completed item; while((item=completed.poll())!=null) item.close();
        }
        // Queued jobs must still execute their cancellation/finally path to release reservations.
        executor.shutdown();
    }

    public final class Completed implements AutoCloseable {
        private final Entry entry;
        private final TileMesh mesh;
        private final ByteBudget.Reservation reservation;
        private final long generationNanos;
        private final Resident nextResident;
        private final WorldgenProfiler.Work profile;
        private final long meshReady;
        private final boolean fromDisk;
        private boolean acknowledged;
        private boolean released;
        private Completed(Entry entry,TileMesh mesh,ByteBudget.Reservation reservation,long generationNanos,Resident nextResident,WorldgenProfiler.Work profile,long meshReady,boolean fromDisk) {
            this.entry=entry; this.mesh=mesh; this.reservation=reservation; this.generationNanos=generationNanos; this.nextResident=nextResident;
            this.profile=profile; this.meshReady=meshReady;this.fromDisk=fromDisk;
        }
        public TileMesh mesh() { return mesh; }
        public long generationNanos() { return generationNanos; }
        public void recordLodTiming(LodTimingStats timings,Set<TileKey> counted) {
            if(isCurrent() && counted.add(mesh.key())) timings.record(mesh.key(),generationNanos,mesh.representation());
        }
        public long revision() { return entry.revision; }
        public boolean isCurrent() { return !released && current(entry); }
        public long uploadStarted() { return profile==null && !fromDisk?0:System.nanoTime(); }
        public void uploaded(long uploadStart) {
            if(!isCurrent()) return;
            var old=entry.resident;
            entry.resident=nextResident;
            if(old!=null) old.close();
            entry.state=State.RESIDENT;
            acknowledged=true;
            if(profile!=null) profile.ready(meshReady,uploadStart);
            if(fromDisk)diskCache.recordUpload(System.nanoTime()-uploadStart);
        }
        public void uploadFailed(Exception failure) {
            if(profile!=null) profile.failed();
            if(isCurrent()) {
                entry.error=failure.toString(); entry.failures++;
                entry.retryAt=System.nanoTime()+2_000_000_000L;
            }
        }
        @Override public void close() {
            if(released) return;
            released=true;
            if(!acknowledged && current(entry)) entry.state=State.MISSING;
            if(!acknowledged) nextResident.close();
            if(!acknowledged && profile!=null) profile.cancelled();
            reservation.close();
        }
    }
    private enum State { MISSING,CACHE_LOADING,QUEUED,SAMPLING,WAITING,STRUCTURES,MESHING,UPLOAD_PENDING,RESIDENT }

    private static final class Parked {
        final long since=System.nanoTime();
        volatile long readyAt;

        Parked(CompletableFuture<?> dependency) {
            if(dependency==null) readyAt=since;
            else dependency.whenComplete((result,failure) -> readyAt=System.nanoTime());
        }
    }

    private static final class PartialTile {
        final Entry entry;
        final LodSettings.GenerationOptions options;
        final boolean adapted;
        final long bytes;
        SurfaceSample[] samples;
        int nextSample;
        long started,sampledAt;
        WorldgenProfiler.Work profile;
        Parked pause;

        PartialTile(Entry entry,LodSettings.GenerationOptions options,boolean adapted,long bytes) {
            this.entry=entry;
            this.options=options;
            this.adapted=adapted;
            this.bytes=bytes;
        }

        boolean surfaceReady() { return samples!=null && nextSample==samples.length; }

        void chargePause(Parked parked) {
            if(parked==null || profile==null) return;
            long now=System.nanoTime(),ready=parked.readyAt;
            profile.add(Phase.POOL_WAIT,(ready==0?now:ready)-parked.since);
            if(ready!=0) profile.add(Phase.POOL_READY_QUEUE,now-ready);
        }
    }
    private static final class SurfaceSamples implements AutoCloseable {
        final SurfaceSample[] samples;final ByteBudget.Reservation lease;
        final TileCacheData data;
        final SampleContext context;
        final java.util.concurrent.atomic.AtomicInteger references=new java.util.concurrent.atomic.AtomicInteger(1);
        SurfaceSamples(SurfaceSample[] samples,TileCacheData data,SampleContext context,ByteBudget.Reservation lease) {
            this.samples=samples;this.data=data;this.context=context;this.lease=lease;
        }
        SurfaceSamples retain(){references.incrementAndGet();return this;}
        public void close(){if(references.decrementAndGet()==0)lease.close();}
    }
    private static final class Resident implements AutoCloseable {
        final TileRepresentationSelector.Type representation;
        final boolean stepped,structures,trees,opaqueLeaves;final int seaLevel,maxY;final SurfaceSample[] samples;final SurfaceSamples surface;
        Resident(TileRepresentationSelector.Type representation,boolean stepped,boolean structures,boolean trees,boolean opaqueLeaves,int seaLevel,int maxY,SurfaceSamples surface){this.representation=representation;this.stepped=stepped;this.structures=structures;this.trees=trees;this.opaqueLeaves=opaqueLeaves;this.seaLevel=seaLevel;this.maxY=maxY;this.surface=surface;this.samples=surface==null?null:surface.samples;}
        public void close(){if(surface!=null)surface.close();}
    }
    private record CacheAttempt(LodDiskCache.Key key,long token) {}

    private static final class Entry {
        final TileKey key;
        final long[] decorationPhases=new long[8];
        final long revision,created=System.nanoTime();
        volatile State state=State.MISSING;
        volatile int failures;
        volatile long retryAt;
        volatile long lastUsedNanos=System.nanoTime();
        volatile String error;
        final boolean generatePlanes=LodSettings.get().generatePlaneTiles(),generateVoxels=LodSettings.get().generateVoxelTiles();
        final boolean generateHeightmaps=LodSettings.get().generateHeightmapTiles();
        final boolean stepped=LodSettings.get().steppedHeightmap();
        volatile TileRepresentationSelector.Type representation=TileRepresentationSelector.Type.HEIGHTMAP;
        final boolean generateStructures=LodSettings.get().generateStructures(),generateTrees=LodSettings.get().generateTrees();
        final boolean packedQuadMesh=LodSettings.get().packedQuadMesh();
        final boolean opaqueLeaves=LodSettings.get().opaqueLeaves();
        final int threshold;
        volatile Resident resident;
        volatile CacheAttempt cacheAttempt;
        volatile LodDiskCache.Hit cached;
        Entry(TileKey key,long revision) { this(key,revision,LodSettings.get().planeThreshold()); }
        Entry(TileKey key,long revision,int threshold) { this.key=key; this.revision=revision; this.threshold=threshold; }
    }
}
