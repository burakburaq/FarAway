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
import java.util.List;
import java.util.Map;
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

/** One serial scheduler owner per world. Compute, I/O and render threads send lifecycle events. */
public final class TileScheduler implements AutoCloseable {
    private record Input(SchedulerSnapshot.Camera camera,int radius,int maxTiles,int fps,LodSettings.Values settings,java.util.function.Predicate<TileKey> inView,
                         TileTransitions.RegionView regionsInView,Set<Long> vanillaColumns) {}
    private final java.util.concurrent.atomic.AtomicReference<Input> latestInput=new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean pumpBusy=new java.util.concurrent.atomic.AtomicBoolean();
    private final Object wakeLock=new Object();
    private java.util.concurrent.ScheduledFuture<?> scheduledWake;
    private long wakeDeadline=Long.MAX_VALUE,wakeToken;
    private Input ownerInput;
    private volatile Input processedInput;
    private long nextMaintenance;
    private volatile boolean prefetchEnabled=true;
    private final ConcurrentLinkedQueue<Runnable> events=new ConcurrentLinkedQueue<>();
    private volatile Thread ownerThread;
    private volatile SchedulerSnapshot published=SchedulerSnapshot.EMPTY;
    private volatile SchedulerSnapshot.Camera plannedCamera;
    private volatile long nextCameraAt,retryUntil;
    private Set<TileKey> drawableSource;
    private java.util.List<TileKey> drawableKeys=java.util.List.of();
    private long membershipVersion,readyVersion,lastTransitionReady=-1,publishedMembership=-1,snapshotVersion;
    private long nextDiagnostics,lastPlanTime,planWindowStart=System.nanoTime(),plansInWindow,totalPlans;
    private double measuredHz,planNs,demandNs,transitionNs,dispatchNs,lastTotalNs;
    private String triggerReason="Initial";
    private double triggerPosition,triggerRotation,triggerFov;
    private boolean cameraPlanDue=true,logicalDirty=true;
    private final Set<TileKey> residentKeys=new HashSet<>();
    private DirectLodPlanner.Plan appliedPlan;
    private record Policy(int min,int max,boolean adaptive,int adaptiveMax,boolean prefetch,boolean progressive,boolean planning) {}
    private Policy appliedPolicy;
    private LodSettings.Values settings(){return Thread.currentThread()==ownerThread && ownerInput!=null?ownerInput.settings:LodSettings.get();}
    public SchedulerSnapshot snapshot(){return published;}
    private boolean maintenanceNeeded;
    private TileTransitions.Coverage coverage;
    private volatile boolean prioritizeCoverage;
    private List<TileTransitions.Drawable> coverageSource=List.of();
    private Set<Long> vanillaCoverageSource=Set.of();
    private final Map<TileKey,Integer> viewPriorities=new HashMap<>();
    private final ArrayList<Entry> dispatchCandidates=new ArrayList<>();
    private final Comparator<Entry> dispatchOrder=Comparator.<Entry>comparingInt(e->e.dispatchPriority).thenComparingInt(e->e.viewPriority).thenComparingDouble(e->e.dispatchScore).thenComparingLong(e->e.revision);
    private final java.util.PriorityQueue<Entry> bestCandidates=new java.util.PriorityQueue<>(dispatchOrder.reversed());
    private void event(Runnable action) {
        if(Thread.currentThread()==ownerThread || closed){action.run();return;}
        events.add(action);wake(0);
    }
    private void wake(long delay) {
        var input=latestInput.get();
        if(closed || input==null || !input.settings.asyncLodPlanning())return;
        synchronized(wakeLock) {
            delay=Math.max(delay,retryUntil-System.nanoTime());
            long deadline=System.nanoTime()+Math.max(0,delay);
            if(scheduledWake!=null && !scheduledWake.isDone() && wakeDeadline<=deadline)return;
            if(scheduledWake!=null)scheduledWake.cancel(false);
            long token=++wakeToken;wakeDeadline=deadline;
            try{scheduledWake=planning.executeSerial(()->{
                synchronized(wakeLock){if(token!=wakeToken)return;wakeDeadline=Long.MAX_VALUE;scheduledWake=null;}
                var newest=latestInput.get();
                if(newest!=null && newest.settings.asyncLodPlanning())pump();
            },delay);}catch(RejectedExecutionException stopping){scheduledWake=null;wakeDeadline=Long.MAX_VALUE;}
        }
    }
    private boolean planSettingsChanged(Input input) {
        var previous=processedInput;
        if(previous==null)return true;
        var a=input.settings;var b=previous.settings;
        return a.planTiles()!=b.planTiles() || input.radius!=previous.radius || a.samplePixels()!=b.samplePixels() || a.screenSpaceLod()!=b.screenSpaceLod()
            || a.heapBudgetGiB()!=b.heapBudgetGiB() || a.lodLowerTolerance()!=b.lodLowerTolerance() || a.lodUpperTolerance()!=b.lodUpperTolerance()
            || a.noiseEnabled()!=b.noiseEnabled() || a.scatterMode()!=b.scatterMode() || a.scatterStrength()!=b.scatterStrength()
            || a.scatterScale()!=b.scatterScale() || a.scatterSeedOffset()!=b.scatterSeedOffset()
            || a.noiseTop()!=b.noiseTop() || a.noiseBottom()!=b.noiseBottom();
    }
    /** Client-side latest-value publication; never waits for the scheduler owner. */
    public void publish(SchedulerSnapshot.Camera camera,int radius,int maxTiles,int fps,LodSettings.Values settings,java.util.function.Predicate<TileKey> inView) {
        publish(camera,radius,maxTiles,fps,settings,inView,null,Set.of());
    }

    public void publish(SchedulerSnapshot.Camera camera,int radius,int maxTiles,int fps,LodSettings.Values settings,
                        java.util.function.Predicate<TileKey> inView,TileTransitions.RegionView regionsInView,Set<Long> vanillaColumns) {
        if(closed||!settings.masterEnabled()||!camera.valid())return;
        if(world.mode()==WorldDefinition.Mode.LOADED_CHUNKS)
            radius=Math.min(radius,net.minecraft.client.Minecraft.getInstance().options.getEffectiveRenderDistance()+1);
        var input=new Input(camera,radius,maxTiles,fps,settings,inView,regionsInView,vanillaColumns);
        latestInput.set(input);
        if(!settings.asyncLodPlanning()){pump();return;}
        if(dispatchSettingsChanged(input,processedInput)||!events.isEmpty()||generator.hasTreeChanges())wake(0);
        else if(settings.planTiles() && (settings.enabled()||settings.renderTiles()||settings.genPreview()) && camera.trigger(plannedCamera,settings.generation().scheduler())!=null)wake(Math.max(0,nextCameraAt-System.nanoTime()));
    }
    private static boolean dispatchSettingsChanged(Input input,Input processed) {
        return processed==null || !input.settings.equals(processed.settings)
            || input.settings.generation().p0CoverageActive() && input.vanillaColumns!=processed.vanillaColumns;
    }

    private void pump() {
        if(!pumpBusy.compareAndSet(false,true))return;
        ownerThread=Thread.currentThread();
        long started=System.nanoTime();
        try {
            var input=latestInput.get();
            if(closed||input==null)return;
            ownerInput=input;
            Runnable action;while((action=events.poll())!=null)action.run();
            long now=System.nanoTime();
            if(now<retryUntil)return;
            boolean settingsChanged=planSettingsChanged(input);
            boolean policyChanged=dispatchSettingsChanged(input,processedInput);
            String trigger=input.camera.trigger(plannedCamera,input.settings.generation().scheduler());
            cameraPlanDue=input.settings.planTiles() && (input.settings.enabled()||input.settings.renderTiles()||input.settings.genPreview()) && (settingsChanged||trigger!=null)&&(settingsChanged||now>=nextCameraAt);
            if(cameraPlanDue) {
                triggerReason=plannedCamera==null?"Initial":settingsChanged?"Settings":trigger;
                triggerPosition=plannedCamera==null?0:input.camera.distance(plannedCamera);
                triggerRotation=plannedCamera==null?0:input.camera.angle(plannedCamera);
                triggerFov=plannedCamera==null?0:Math.abs(input.camera.fov()-plannedCamera.fov());
                setProjectionOwned(input.camera.projection());
            }
            if(cameraPlanDue||logicalDirty||policyChanged||generator.hasTreeChanges()||now>=nextMaintenance && (inFlight.get()>0||maintenanceNeeded)) {
                logicalDirty=false;planNs=demandNs=transitionNs=0;
                nextMaintenance=now+200_000_000L;
                long dispatchStart=System.nanoTime();
                updateOwned((int)Math.floor(input.camera.x()),(int)Math.floor(input.camera.y()),(int)Math.floor(input.camera.z()),input.radius,input.maxTiles,input.fps,input.camera.height(),input.camera.fov(),input.settings.samplePixels(),input.inView);
                dispatchNs=Math.max(0,System.nanoTime()-dispatchStart-planNs-demandNs-transitionNs);
                if(cameraPlanDue) {
                    plannedCamera=input.camera;lastPlanTime=now;totalPlans++;plansInWindow++;
                    nextCameraAt=now+(long)(1e9/input.settings.lodPlanHz());
                }
            }
            processedInput=input;
            lastTotalNs=System.nanoTime()-started;
            if(now-planWindowStart>=1_000_000_000L){measuredHz=plansInWindow*1e9/(now-planWindowStart);plansInWindow=0;planWindowStart=now;}
            if(!closed && (cameraPlanDue||membershipVersion!=publishedMembership||published.drawn()!=drawn||published.wanted()!=wanted||published.drawRegions()!=drawRegions||now>=nextDiagnostics)) {
                publishSnapshot(now,now>=nextDiagnostics);
                if(now>=nextDiagnostics)nextDiagnostics=now+dev.faraway.k7q4m9.diagnostics.Diagnostics.period();
            }
        }catch(java.util.concurrent.CancellationException cancelled){
            if(!closed)logicalDirty=true;
        }catch(Exception failure){
            retryUntil=System.nanoTime()+500_000_000L;
            logicalDirty=true;
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.error("FarAway scheduler update failed",failure);
        }finally{
            dev.faraway.k7q4m9.diagnostics.Diagnostics.record(dev.faraway.k7q4m9.diagnostics.Diagnostics.Metric.SCHEDULER,System.nanoTime()-started);
            ownerThread=null;pumpBusy.set(false);
            if(!closed) {
                var input=latestInput.get();
                if(!events.isEmpty())wake(0);
                else if(input!=null) {
                    long delay=Long.MAX_VALUE;
                    if(dispatchSettingsChanged(input,processedInput))delay=0;
                    else if(input.settings.planTiles() && (input.settings.enabled()||input.settings.renderTiles()||input.settings.genPreview()) && input.camera.trigger(plannedCamera,input.settings.generation().scheduler())!=null)
                        delay=Math.max(0,nextCameraAt-System.nanoTime());
                    if(logicalDirty||inFlight.get()>0||maintenanceNeeded && input.settings.generationEnabled())delay=Math.min(delay,200_000_000L);
                    if(delay!=Long.MAX_VALUE)wake(delay);
                }
            }
        }
    }
    private void publishSnapshot(long now,boolean refreshMetrics) {
        Set<TileKey> retained=published.retained();
        if(membershipVersion!=publishedMembership){retained=Set.copyOf(entries.keySet());publishedMembership=membershipVersion;snapshotVersion++;}
        if(published.drawn()!=drawn || published.wanted()!=wanted)snapshotVersion++;
        int residents=published.resident(),failures=published.failures();long oldest=published.oldestCreated();
        boolean ready=published.ready();int[][] progress=published.progress();
        if(refreshMetrics) {
            residents=failures=0;oldest=0;ready=!wanted.isEmpty();progress=new int[19][2];maintenanceNeeded=false;
            for(var e:entries.values()) {
                if(requested.contains(e.key)&&e.state!=State.RESIDENT){ready=false;if(e.failures<3)maintenanceNeeded=true;}
                if(!wanted.contains(e.key)){if(staged.required().contains(e.key)&&e.failures>=3)failures++;continue;}
                int lod=Integer.numberOfTrailingZeros(e.key.spacing());progress[lod][0]++;
                if(e.resident!=null){residents++;progress[lod][1]++;}
                if(e.failures>=3)failures++;
                if(e.state!=State.RESIDENT){ready=false;if(oldest==0||e.created<oldest)oldest=e.created;}
            }
        }
        var diagnostics=new SchedulerSnapshot.Diagnostics(lastPlanTime==0||now-lastPlanTime>1_000_000_000L?0:measuredHz,lastTotalNs/1e6,planNs/1e6,demandNs/1e6,transitionNs/1e6,dispatchNs/1e6,totalPlans,now,triggerReason,triggerPosition,triggerRotation,triggerFov);
        var drawableSet=TileKey.WORLD?drawn:retained;
        if(drawableSet!=drawableSource){drawableSource=drawableSet;drawableKeys=java.util.List.copyOf(drawableSet);}
        var queuedTimings=published.queuedTimings();
        if(refreshMetrics&&dev.faraway.k7q4m9.diagnostics.Diagnostics.enabled()&&settings().tileDetailHud()){
            var copy=new ArrayList<SchedulerSnapshot.Timing>();for(var item:completed)if(item.isCurrent())copy.add(new SchedulerSnapshot.Timing(item.mesh.key(),item.generationNanos,item.mesh.representation()));queuedTimings=java.util.List.copyOf(copy);
        }
        published=new SchedulerSnapshot(snapshotVersion,wanted,drawn,retained,cachedPlan,residents,failures,oldest,ready,parkedTiles,partialTileLimit,parkedBytes,availablePoolBytes(),progress,diagnostics,drawableKeys,queuedTimings,drawRegions,viewWanted,backgroundWanted);
    }
    private void publishCompleted(Completed item){item.entry.trees.clear();item.entry.activeRequest=null;event(()->{if(current(item.entry)){completed.add(item);logicalDirty=true;}else item.close();});}
    private void stage(Entry entry,State state){event(()->{if(current(entry)){entry.state=state;if(state==State.MISSING)logicalDirty=true;}});}
    private Entry createEntry(TileKey key){membershipVersion++;return new Entry(key,++nextRevision);}
    private boolean replaceEntry(Entry old,Entry next){if(!entries.replace(old.key,old,next))return false;old.valid=false;membershipVersion++;logicalDirty=true;return true;}
    private boolean steppedHeightmap=settings().steppedHeightmap();
    private boolean generatePlanes=settings().generatePlaneTiles(),generateVoxels=settings().generateVoxelTiles();
    private boolean generateHeightmaps=settings().generateHeightmapTiles();
    private boolean generateStructures=settings().generateStructures(),generateTrees=settings().generateTrees();
    private boolean opaqueLeaves=settings().opaqueLeaves();
    private TileMesh.Format meshFormat=settings().meshFormat();
    private boolean binaryGreedy=settings().generation().binaryGreedyMeshing();
    private boolean transparentWater=settings().transparentLodWater();
    private LodSettings.VegetationOptions vegetation=settings().generation().vegetation();
    private volatile int planeThreshold=settings().planeThreshold();
    private static final long RESULT_RESERVATION_BYTES=8L*1024*1024;
    private final WorldDefinition world;
    private final LodDiskCache diskCache;
    private final dev.faraway.k7q4m9.lod.cache.BlockPalette blockPalette;
    private final CompletableFuture<String> cacheIdentity;
    private final int cacheBlendMaxLod=settings().biomeBlendMaxLod();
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
    public PoolSnapshot poolSnapshot() {var view=published;return new PoolSnapshot(view.waiting(),view.poolLimit(),view.poolBytes(),view.poolByteLimit());}
    private volatile boolean closed;
    private volatile Set<TileKey> wanted=Set.of();
    private volatile Set<TileKey> requested=Set.of();
    private Set<TileKey> plannedDemand=Set.of();
    private final StagedLodRefinement stagedRefinement=new StagedLodRefinement();
    private volatile StagedLodRefinement.Result staged=StagedLodRefinement.Result.EMPTY;
    private volatile java.util.Map<TileKey,TileKey> p1Sources=java.util.Map.of();
    private volatile LodSettings.GenerationPriority priorityMode=LodSettings.GenerationPriority.VIEW_FIRST;
    private volatile Set<TileKey> viewWanted=Set.of(),backgroundWanted=Set.of();
    private volatile boolean p0DispatchPending;
    public static int workPriority(TileKey key,Set<TileKey> primary,java.util.Map<TileKey,TileKey> secondary){return primary.contains(key)?0:secondary.containsKey(key)?1:2;}
    public static int planPriority(TileKey key,Set<TileKey> view,Set<TileKey> background,java.util.Map<TileKey,TileKey> held,LodSettings.GenerationPriority mode){
        if(mode==LodSettings.GenerationPriority.COMBINED && (view.contains(key)||background.contains(key)))return 0;
        var first=mode==LodSettings.GenerationPriority.DISTANCE_FIRST?background:view;var second=mode==LodSettings.GenerationPriority.DISTANCE_FIRST?view:background;
        return first.contains(key)?0:second.contains(key)?1:held.containsKey(key)?2:3;
    }
    private boolean held(Entry entry){return !wanted.contains(entry.key)&&p1Sources.containsKey(entry.key);}
    private int workPriority(Entry entry){
        if(!TileKey.WORLD)return wanted.contains(entry.key)?0:p1Sources.containsKey(entry.key)?2:3;
        int tier=planPriority(entry.key,viewWanted,backgroundWanted,p1Sources,priorityMode);
        var owners=staged.owners().get(entry.key);
        if(owners!=null)for(var owner:owners)tier=Math.min(tier,planPriority(owner,viewWanted,backgroundWanted,p1Sources,priorityMode));
        return tier;
    }

    private void prepareP0Coverage(LodSettings.GenerationOptions generation) {
        viewPriorities.clear();
        prioritizeCoverage=TileKey.WORLD && generation.p0CoverageActive() && ownerInput.regionsInView!=null;
        if(!prioritizeCoverage) {
            coverage=null;
            coverageSource=List.of();
            vanillaCoverageSource=Set.of();
        }else if(coverage==null || coverageSource!=drawRegions || vanillaCoverageSource!=ownerInput.vanillaColumns) {
            coverageSource=drawRegions;
            vanillaCoverageSource=ownerInput.vanillaColumns;
            coverage=new TileTransitions.Coverage(coverageSource,vanillaCoverageSource);
        }
    }

    private int p0TargetPriority(TileKey key) {
        if(!viewWanted.contains(key))return 0;
        return viewPriorities.computeIfAbsent(key,target->coverage.priority(target,
            ownerInput.settings.generation().p0MinLodGap(),ownerInput.regionsInView));
    }

    private int viewPriority(TileKey key) {
        if(!prioritizeCoverage)return 0;
        int priority=p0TargetPriority(key);
        var owners=staged.owners().get(key);
        if(owners!=null)for(var owner:owners)priority=Math.min(priority,p0TargetPriority(owner));
        return priority;
    }

    private int queuePriority(Entry entry) {
        int tier=workPriority(entry);
        return tier==0 && prioritizeCoverage?entry.viewPriority:tier;
    }
    private boolean p1SourceReady(Entry entry){var key=p1Sources.get(entry.key);var source=key==null?null:entries.get(key);return source!=null&&source.state==State.RESIDENT;}
    private boolean primaryRunnable(long now){return higherRunnable(now,1);}
    private boolean higherRunnable(long now,int tier){
        for(var key:requested){var e=entries.get(key);if(e==null||e.failures>=3||e.retryAt>now||workPriority(e)>=tier)continue;
            if(e.state==State.MISSING)return true;
            if(e.state==State.WAITING)synchronized(publicationLock){var partial=partialTiles.get(e);if(partial!=null&&partial.pause!=null&&partial.pause.readyAt!=0)return true;}
        }
        return false;
    }
    private long nextRevision;
    private volatile double cameraX,cameraZ;
    private long lastVramBudget;
    private boolean lastAdaptiveLods;
    private Set<TileKey> drawn=Set.of();
    private java.util.List<TileTransitions.Drawable> drawRegions=java.util.List.of();
    private final TileCoordinator planning = new TileCoordinator();
    public DirectLodPlanner.Plan acceptedPlan() { return published.plan(); }
    private LodScatter.Config scatterConfig;
    private DirectLodPlanner.Plan cachedPlan;
    private volatile Estimate workingSet;
    public Estimate workingSet() { return workingSet; }
    private volatile ScreenSpaceLod clientProjection;
    public void setProjection(ScreenSpaceLod value){clientProjection=value;}
    private void setProjectionOwned(ScreenSpaceLod value) {
        planning.setProjection(value!=null && world.volumeTerrain()
            ?value.withVerticalBounds(world.lodMinY(),world.lodMaxY()+1):value);
    }
    private volatile boolean budgetLimited;
    private double cameraY;

    public TileScheduler(WorldDefinition world,LodDiskCache diskCache,CompletableFuture<String> cacheIdentity) {
        blockPalette=diskCache==null?new dev.faraway.k7q4m9.lod.cache.BlockPalette(null):diskCache.blockPalette();
        this.world=world;
        this.diskCache=diskCache;
        this.cacheIdentity=cacheIdentity;
        var settings=settings();
        scatterConfig=new LodScatter.Config(settings.scatterStrength(),settings.scatterScale(),settings.scatterSeedOffset(),settings.noiseBottom(),settings.noiseTop(),settings.scatterMode(),settings.noiseEnabled());
        retainedSamples.setLimit(Math.max(1,LodSettings.toBytes(LodSettings.effectiveHeapGiB())/2));
        surfaceCache=new WorldTerrainSampler.Shared(world,() -> closed);
        generator=new TileGenerator(world,surfaceCache,diskCache,()->cacheIdentity.getNow(null));
    }
    /** Replan only changed representations; the previous resident stays drawable. */
    public void setPlaneThreshold(int threshold) {event(()->{setRepresentation(threshold,settings().generatePlaneTiles(),settings().generateVoxelTiles());logicalDirty=true;});}
    private void setRepresentation(int threshold,boolean planes,boolean voxels) {
        boolean structures=settings().generateStructures(),trees=settings().generateTrees();
        boolean opaque=settings().opaqueLeaves();
        boolean heightmaps=settings().generateHeightmapTiles(),stepped=settings().steppedHeightmap();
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
                    enableVolume,structures,trees,opaque,settings().transparentLodWater());
                if(!needsBuild && old.state==State.RESIDENT)continue;
                var next=new Entry(old.key,++nextRevision,threshold);
                next.resident=resident;next.lastUsedNanos=old.lastUsedNanos;
                next.state=needsBuild || resident==null?State.MISSING:State.RESIDENT;
                if(replaceEntry(old,next)) discardCacheRead(old);
            }
        }
    }
    private boolean needsReplacement(Entry entry,Resident resident,int threshold,boolean planes,
                                            boolean heightmaps,boolean voxels,boolean stepped,boolean enableVolume,
                                            boolean structures,boolean trees,boolean opaqueLeaves,boolean transparentWater) {
        if(resident==null)return true;
        var current=resident.representation;
        if(world.volumeTerrain())return current!=generator.dimensionType() || trees!=resident.trees
            || supportsStructures(entry.key) && structures!=resident.structures || opaqueLeaves!=resident.opaqueLeaves;
        var desired=desiredRepresentation(entry.key,resident,threshold,planes,heightmaps,voxels,transparentWater);
        if(current!=desired || trees!=resident.trees)return true;
        if(desired==TileRepresentationSelector.Type.PLANE)return false;
        if(desired==TileRepresentationSelector.Type.HEIGHTMAP &&
            (stepped!=resident.stepped || enableVolume && entry.key.spacing()<=2))return true;
        return supportsStructures(entry.key) && structures!=resident.structures
            || (trees || structures) && entry.key.spacing()==1 && opaqueLeaves!=resident.opaqueLeaves;
    }
    private static TileRepresentationSelector.Type desiredRepresentation(TileKey key,Resident resident,int threshold,
                                                                            boolean planes,boolean heightmaps,boolean voxels,
                                                                            boolean transparentWater) {
        boolean volume=resident.representation==TileRepresentationSelector.Type.VOXEL;
        return TileRepresentationSelector.select(key,resident.heights.deviation(transparentWater),threshold,
            planes,heightmaps,voxels,volume,volume);
    }

    private void updateMeshingOptions() {
        var nextFormat=settings().meshFormat();
        boolean nextBinary=settings().generation().binaryGreedyMeshing();
        boolean binaryChanged=nextBinary!=binaryGreedy;
        boolean waterChanged=settings().transparentLodWater()!=transparentWater;
        var nextVegetation=settings().generation().vegetation();
        boolean vegetationChanged=!nextVegetation.equals(vegetation);
        if(nextFormat==meshFormat && !binaryChanged && !waterChanged && !vegetationChanged)return;
        synchronized(publicationLock) {
            boolean solidMeshChanged=nextFormat!=meshFormat || binaryChanged;
            var previousVegetation=vegetation;
            meshFormat=nextFormat;binaryGreedy=nextBinary;transparentWater=settings().transparentLodWater();vegetation=nextVegetation;
            for(var old:entries.values()) {
                boolean needsWaterMesh=waterChanged && !world.volumeTerrain()
                    && (old.state!=State.RESIDENT || old.resident==null || old.resident.hasWater
                        || generatePlanes && (generateHeightmaps || generateVoxels)
                            && desiredRepresentation(old.key,old.resident,planeThreshold,generatePlanes,
                                generateHeightmaps,generateVoxels,transparentWater)!=old.resident.representation);
                boolean needsSolidMesh=solidMeshChanged && (old.state!=State.RESIDENT || old.resident==null
                    || old.resident.representation!=TileRepresentationSelector.Type.PLANE);
                boolean treeChange=old.generateTrees && (previousVegetation.trees()!=nextVegetation.trees()
                    || (old.key.spacing()<=(1<<previousVegetation.treeMaxLod()))!=(old.key.spacing()<=(1<<nextVegetation.treeMaxLod())));
                boolean plantChange=generator.groundPlantsEnabled(old.key,previousVegetation)
                    || generator.groundPlantsEnabled(old.key,nextVegetation);
                boolean needsVegetationMesh=vegetationChanged && !world.volumeTerrain() && (treeChange || plantChange);
                if(!needsWaterMesh && !needsSolidMesh && !needsVegetationMesh)continue;
                var next=new Entry(old.key,++nextRevision,planeThreshold);
                next.resident=old.resident;next.lastUsedNanos=old.lastUsedNanos;
                if(replaceEntry(old,next)) discardCacheRead(old);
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
                settings.generateVoxelTiles(),settings.planeThreshold(),x,z,radius,new long[8],cancelled,cancelled,
                settings.generation().binaryGreedyMeshing(),settings.meshFormat(),new TileGenerator.TreeProgress(),settings.transparentLodWater(),settings.generation().vegetation());
            boolean supported=settings.generateStructures() && supportsStructures(key);
            boolean adapted=supported && (world.volumeTerrain() || settings.generateHeightmapTiles() || settings.generateVoxelTiles())
                && DirectLodPlanner.intersects(key,x,z,radius);
            boolean captureStructures=supported && world.detachedDecorations() && fullDecorationCoverage(request);
            var context=SampleContext.of(settings.generation(),adapted,request.generateTrees(),generator.sourceRevision());
            var diskKey=cacheKey(key,context);
            TileCacheData reusable=null;
            var entry=entries.get(key);
            if(entry!=null) {
                var resident=entry.resident;
                if(resident!=null && resident.surface!=null && context.equals(resident.surface.context)) {
                    var data=resident.surface.data;
                    if(data!=null && !needsReplacement(entry,resident,request.threshold(),request.planes(),request.heightmaps(),
                        request.voxels(),request.stepped(),false,request.generateStructures(),request.generateTrees(),request.opaqueLeaves(),request.transparentWater())
                        && (!captureStructures || data.plane()!=null || data.structures()!=null)) {
                        return data;
                    }
                    reusable=data!=null?data:new TileCacheData(resident.heights.seaLevel(),resident.heights.maximumY(),resident.samples,null,null);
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
        var settings=settings();
        var snapshot=published;
        if(closed || !settings.generationEnabled() || snapshot.wanted().isEmpty())return null;
        int x=(int)cameraX,z=(int)cameraZ;
        var tiles=snapshot.wanted().stream().filter(inView).sorted(Comparator.comparingDouble((TileKey key) -> {
            double dx=key.originX()+key.blocks()/2.0-x,dz=key.originZ()+key.blocks()/2.0-z;
            return dx*dx+dz*dz;
        }).thenComparingInt(TileKey::x).thenComparingInt(TileKey::z)
            .thenComparingInt(TileKey::spacing).thenComparingInt(TileKey::sizeSpacing)).toList();
        return tiles.isEmpty()?null:new CompressionScene(tiles,settings,x,z,structureRadius);
    }

    public String productionStatus() {
        long tiles=sampledTiles.sum();var view=published;
        return "budgetLimited="+budgetLimited+" visibleLevels="+view.drawn().stream().map(TileKey::spacing).collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new))+" visible="+view.drawn().size() +" target="+view.wanted().size()+" stagedGoals="+staged.goals()+" blocked="+staged.blocked().size()+" bridges="+staged.bridges().size()+" workers="+workerCount+" admission="+admissionLimit+" inFlight="+inFlight.get()+" prefetch="+prefetchEnabled+" cancelled="+cancelledTiles.sum()+" produced="+tiles+" sampleMs="+(tiles==0?0:samplingNanos.sum()/tiles/1_000_000)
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
        var camera=new SchedulerSnapshot.Camera(x,y,z,0,0,-1,1,screenHeight,fov,clientProjection);
        publish(camera,radiusChunks,maxTiles,gameFps,settings(),inView);
    }
    private void updateOwned(int x,int y,int z,int radiusChunks,int maxTiles,int gameFps,int screenHeight,double fov,double quality,java.util.function.Predicate<TileKey> inView) {
        if(closed) return;
        var treeChanges=generator.drainTreeChanges();
        if(!treeChanges.isEmpty())for(var old:entries.values()){
            boolean affected=false;for(long changed:treeChanges){var chunk=net.minecraft.world.level.ChunkPos.unpack(changed);
                if(old.key.originX()<=chunk.getMaxBlockX()+1&&old.key.originX()+old.key.blocks()>chunk.getMinBlockX()-1&&old.key.originZ()<=chunk.getMaxBlockZ()+1&&old.key.originZ()+old.key.blocks()>chunk.getMinBlockZ()-1){affected=true;break;}}
            if(affected){var next=new Entry(old.key,++nextRevision,old.threshold);next.resident=old.resident;next.lastUsedNanos=old.lastUsedNanos;if(replaceEntry(old,next))discardCacheRead(old);}
        }
        setRepresentation(settings().planeThreshold(),settings().generatePlaneTiles(),settings().generateVoxelTiles());
        updateMeshingOptions();
        if(lastVramBudget!=settings().vramBudgetBytes() || lastAdaptiveLods!=settings().adaptiveLods()) { prefetchEnabled=true;lastVramBudget=settings().vramBudgetBytes();lastAdaptiveLods=settings().adaptiveLods(); }
        cameraX=x; cameraY=y; cameraZ=z; structureRadius=Math.min(4096,radiusChunks*16);
        if(TileKey.WORLD) {
            if(settings().enabled() || settings().renderTiles() || settings().genPreview()) updateDynamic(x,y,z,radiusChunks,screenHeight,fov,quality);
        } else if(settings().planTiles()) {
        var next=planner.update(x,z,radiusChunks,maxTiles);
        // Prepare one tile beyond the measured disk before it becomes visible. A second
        // tile of retention prevents boundary oscillation from destroying ready buffers.
        // Both rings count against the same working-set limit, never against coverage.
        var prefetch=prefetchEnabled?prefetchPlanner.update(x,z,Math.addExact(radiusChunks,32),maxTiles):next;
        var retention=prefetchEnabled?retentionPlanner.update(x,z,Math.addExact(radiusChunks,64),maxTiles):next;
        var settings=settings();
        var visibleNext=visibleLevels(next,settings.minLodVisible(),settings.maxLodVisible());
        var visiblePrefetch=visibleLevels(prefetch,settings.minLodVisible(),settings.maxLodVisible());
        if(!visibleNext.equals(wanted) || !visiblePrefetch.equals(requested)) {
            workingSet=Estimate.of(visibleNext,visiblePrefetch);
            wanted=visibleNext; requested=visiblePrefetch;
            removeEntries(e -> !retention.contains(e.key) || !inVisibleRange(e.key,settings.minLodVisible(),settings.maxLodVisible()));
            for(TileKey key:visiblePrefetch) entries.computeIfAbsent(key,this::createEntry);
        }
        }
        long cacheNow=System.nanoTime();
        if(!settings().limitRam()) {
            surfaceCache.expire(cacheNow); generator.expire(cacheNow);
        }
        for(var entry:entries.values()) {
            if(requested.contains(entry.key) || drawn.contains(entry.key) || entry.resident==null) entry.lastUsedNanos=cacheNow;
        }
        admissionLimit=LodSettings.activeWorkers();
        long configuredHeap=dev.faraway.k7q4m9.client.LodSettings.toBytes(dev.faraway.k7q4m9.client.LodSettings.effectiveHeapGiB());
        var generation=settings().generation();
        updatePoolLimits(generation,configuredHeap);
        outputs.setLimit(Math.max(RESULT_RESERVATION_BYTES,Math.min(RESULT_RESERVATION_BYTES*workerCount*2,configuredHeap/8)));
        var runtime=Runtime.getRuntime();
        if(runtime.totalMemory()-runtime.freeMemory() >= runtime.maxMemory()*0.95) {logicalDirty=true;return;}
        if(admissionLimit==0 || !settings().generationEnabled()) return;
        if(generation.priority()==LodSettings.GenerationPriority.VIEW_FIRST && inView==null)return;
        if(diskCache!=null && LodSettings.diskCache().enabled() && !cacheIdentity.isDone()){logicalDirty=true;return;}
        long now=System.nanoTime();
        var candidates=dispatchCandidates;candidates.clear();bestCandidates.clear();
        int selectionLimit=Math.max(workerCount,Math.max(16,admissionLimit*2))+workerCount;
        var viewPending=missingInView(inView);
        boolean primaryReady=wanted.stream().allMatch(this::resident);
        boolean deferAdaptive=settings().adaptiveLods() && !primaryReady;
        p0DispatchPending=primaryRunnable(now);
        prepareP0Coverage(generation);
        for(Entry entry:entries.values()) {
            if(!requested.contains(entry.key) || deferAdaptive && workPriority(entry)==3 || held(entry)&&!p1SourceReady(entry)) {
                // An old camera plan must not hold the cache queue ahead of new primary tiles.
                if(entry.cached!=null || entry.state==State.CACHE_LOADING) {
                    synchronized(publicationLock) {
                        if(entry.state==State.MISSING || entry.state==State.CACHE_LOADING)cancelCacheRead(entry);
                    }
                }
                continue;
            }
            var state=entry.state;
            boolean missing=state==State.MISSING && entry.retryAt<=now && entry.failures<3;
            if(!missing && (!prioritizeCoverage || state==State.RESIDENT))continue;
            int tier=workPriority(entry);
            entry.viewPriority=prioritizeCoverage && tier==0?viewPriority(entry.key):0;
            if(missing){
                entry.dispatchPriority=tier;entry.dispatchScore=priority(entry,now);
                WorldgenProfiler.count(WorldgenProfiler.Counter.SCHEDULER_CANDIDATES,1);
                if(bestCandidates.size()<selectionLimit)bestCandidates.add(entry);
                else if(dispatchOrder.compare(entry,bestCandidates.peek())<0){bestCandidates.poll();bestCandidates.add(entry);}
            }
        }
        candidates.addAll(bestCandidates);bestCandidates.clear();
        if(prioritizeCoverage)collectReadyP0(candidates,now);
        candidates.sort(dispatchOrder);
        WorldgenProfiler.count(WorldgenProfiler.Counter.SCHEDULER_SELECTED,candidates.size());
        int submitted=0,cacheReads=0;
        for(int tier=0;tier<4;tier++){
            if(tier==3&&deferAdaptive)break;
            if(tier>0){p0DispatchPending=primaryRunnable(now);if(higherRunnable(now,tier))break;}
            if(tier!=0 || !prioritizeCoverage)submitted+=dispatchReadyTiles(now,tier,workerCount-submitted);
            for(Entry entry:candidates) {
                if(entry.dispatchPriority!=tier)continue;
                if(submitted>=workerCount || inFlight.get()>=admissionLimit || executor.getQueue().remainingCapacity()==0) break;
                if(entry.state==State.WAITING) {
                    if(resumeReadyP0(entry))submitted++;
                    continue;
                }
                if(entry.state!=State.MISSING)continue;
                if(entry.cacheAttempt==null && cacheReads>=Math.max(16,admissionLimit*2))continue;
                if(!prepareCacheRead(entry,generation)) { cacheReads++;continue; }
                boolean tryPool=!world.volumeTerrain() && generation.poolEnabled() && !entry.poolFallback;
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
                var reservation=reserveOutput(entry);
                if(reservation==null) break;
                entry.p1Job=held(entry);entry.state=State.QUEUED; inFlight.incrementAndGet();
                long queuedAt=WorldgenProfiler.enabled()?System.nanoTime():0;
                try { executor.execute(() -> generate(entry,reservation,queuedAt,null,generation)); submitted++; }
                catch(RejectedExecutionException stopping) { entry.state=State.MISSING; inFlight.decrementAndGet(); reservation.close(); break; }
            }
        }
        p0DispatchPending=primaryRunnable(now);
    }

    private Set<TileKey> missingInView(java.util.function.Predicate<TileKey> inView) {
        if(inView==null)return Set.of();
        var pending=new HashSet<TileKey>();
        for(var key:requested) {
            var entry=entries.get(key);boolean visible=inView.test(key);var owners=staged.owners().get(key);
            if(owners!=null)for(var owner:owners)if(inView.test(owner)){visible=true;break;}
            if(entry!=null && entry.state!=State.RESIDENT && entry.failures<3 && visible)pending.add(key);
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
            if(!diskCache.read(key,token,() -> current(entry) && requested.contains(entry.key) && entry.cacheAttempt==attempt,() -> queuePriority(entry),hit -> event(() -> {
                synchronized(publicationLock) {
                    if(!current(entry) || entry.cacheAttempt!=attempt || token!=diskCache.epoch()) {
                        if(hit!=null)hit.close();
                        if(entry.cacheAttempt==attempt)cancelCacheRead(entry);
                        return;
                    }
                    entry.cached=hit;
                    entry.state=State.MISSING;logicalDirty=true;
                }
            }))) cancelCacheRead(entry);
        }
        return false;
    }

    private LodDiskCache.Key cacheKey(Entry entry,LodSettings.GenerationOptions options,boolean adapted) {
        return cacheKey(entry.key,SampleContext.of(options,adapted,entry.generateTrees,generator.sourceRevision()));
    }

    private record SampleContext(LodSettings.ScratchTerrain scratchTerrain,boolean selectedSurface,boolean adapted,boolean trees,long sourceRevision,LodSettings.TreeGeneration treeGeneration,int treeMaxLod) {
        static SampleContext of(LodSettings.GenerationOptions options,boolean adapted,boolean trees,long sourceRevision) {
            return new SampleContext(options.scratchTerrain(),options.selectedSurface(),adapted,trees,sourceRevision,
                options.vegetation().trees(),options.vegetation().treeMaxLod());
        }
    }

    private LodDiskCache.Key cacheKey(TileKey key,SampleContext context) {
        if(diskCache==null || !LodSettings.diskCache().enabled() || world.mode()==WorldDefinition.Mode.LOADED_CHUNKS
            || world.gpuSamplingCompatible() && key.spacing()>=2) return null;
        if(generator.hasSource(key))return null;
        int stride=key.blocks()/key.spacing()+2;
        if((long)stride*stride*64>8L*1024*1024)return null;
        var identity=cacheIdentity.getNow(null);
        if(identity==null)return null;
        var scope=world.volumeTerrain()?identity+(world.terrainShape()==WorldDefinition.TerrainShape.NETHER?"/nether-volume-2/":"/end-cells-2/")+context.adapted+"/"+context.trees:identity+"/"+cacheBlendMaxLod+"/"+context.scratchTerrain
            +"/"+context.selectedSurface+"/"+context.adapted+"/"+context.trees;
        if(!world.volumeTerrain() && context.trees && generator.registeredTrees(context.treeGeneration))
            scope+="/registered-trees-v1/"+context.treeMaxLod;
        return new LodDiskCache.Key(world.sourceLevel().dimension().identifier().toString(),scope,key);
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
            && (WorldTerrainSampler.resumableSurface(world,entry.key.spacing()) || (entry.generateTrees&&entry.key.spacing()<=(1<<entry.vegetation.treeMaxLod())&&world.detachedDecorations()
                || generator.groundPlantsEnabled(entry.key,entry.vegetation)));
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
                if(partial.pause==null)continue;
                if(poolAllowed(partial)&&resizePartial(partial))continue;
                partial.entry.poolFallback=true;
                iterator.remove();
                discardPartial(partial);
            }
            adjustSampleLimit();
        }
    }

    private boolean poolAllowed(PartialTile partial) {
        return workAllowed(partial.entry) && requested.contains(partial.entry.key) && settings().generation().poolEnabled();
    }

    private boolean startPartial(Entry entry,LodSettings.GenerationOptions options,long bytes) {
        synchronized(publicationLock) {
            if(partialTiles.containsKey(entry) || partialTiles.size()>=partialTileLimit || bytes>availablePoolBytes()-partialReservedBytes) return false;
            var partial=new PartialTile(entry,options,adaptStructures(entry),bytes);
            if(entry.cached!=null){partial.samples=entry.cached.data().cells();partial.nextSample=partial.samples.length;}
            partialTiles.put(entry,partial);
            partialReservedBytes+=bytes;
            adjustSampleLimit();
            if(submitPartial(partial,null)) return true;
            partialTiles.remove(entry);
            discardPartial(partial);
            return false;
        }
    }

    private void collectReadyP0(List<Entry> candidates,long now) {
        synchronized(publicationLock) {
            for(var partial:partialTiles.values()) {
                var entry=partial.entry;
                if(entry.state!=State.WAITING || entry.retryAt>now || entry.failures>=3
                    || !readyPartial(partial) || workPriority(entry)!=0)continue;
                entry.dispatchPriority=0;
                entry.dispatchScore=priority(entry,now);
                candidates.add(entry);
            }
        }
    }

    private boolean resumeReadyP0(Entry entry) {
        synchronized(publicationLock) {
            var partial=partialTiles.get(entry);
            if(partial==null || !readyPartial(partial))return false;
            var output=partial.surfaceReady()?reserveOutput(entry):null;
            if(partial.surfaceReady() && output==null)return false;
            if(submitPartial(partial,output))return true;
            if(output!=null)output.close();
            return false;
        }
    }

    private boolean readyPartial(PartialTile partial) {
        return partial.pause!=null && partial.pause.readyAt!=0 && poolAllowed(partial)
            && (!held(partial.entry)||p1SourceReady(partial.entry));
    }

    private int dispatchReadyTiles(long now,int tier,int allowance) {
        synchronized(publicationLock) {
            if(partialTiles.isEmpty()) return 0;
            var ready=new ArrayList<PartialTile>();
            for(var partial:partialTiles.values())
                if(readyPartial(partial) && workPriority(partial.entry)==tier)ready.add(partial);
            ready.sort(Comparator.comparingDouble(partial -> priority(partial.entry,now)));
            int submitted=0;
            for(var partial:ready) {
                if(submitted>=allowance || inFlight.get()>=admissionLimit || executor.getQueue().remainingCapacity()==0) break;
                var output=partial.surfaceReady()?reserveOutput(partial.entry):null;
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
        if(pause!=null){parkedTiles--;parkedBytes-=partial.bytes;}
        entry.p1Job=held(entry);entry.state=State.QUEUED;
        inFlight.incrementAndGet();
        long queuedAt=WorldgenProfiler.enabled()?System.nanoTime():0;
        try {
            executor.execute(() -> {
                partial.chargePause(pause);
                if(output==null) samplePartial(partial,queuedAt);
                else generate(entry,output,queuedAt,partial,partial.options);
            });
            return true;
        } catch(RejectedExecutionException stopping) {
            inFlight.decrementAndGet();
            partial.pause=pause;
            if(pause!=null){parkedTiles++;parkedBytes+=partial.bytes;}
            entry.state=pause==null?State.MISSING:State.WAITING;
            return false;
        }
    }

    private boolean adaptStructures(Entry entry) {
        return entry.generateStructures && (world.volumeTerrain() || entry.generateHeightmaps || entry.generateVoxels) && supportsStructures(entry.key)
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
        try {
            if(!poolAllowed(partial)) return;
            stage(entry,State.SAMPLING);
            var sampler=generator.sampler();
            sampler.prepare(partial.adapted,partial.options);
            int spacing=entry.key.spacing(),stride=entry.key.blocks()/spacing+2;
            if(partial.samples==null) partial.samples=new SurfaceSample[Math.multiplyExact(stride,stride)];
            int ox=entry.key.originX()-spacing,oz=entry.key.originZ()-spacing;
            try(var ignored=CachePause.allow(true);var priority=CachePause.priority(entry.dispatchPriority)) {
                sampler.prepareHeightGrid(ox,oz,stride,stride,spacing);
                while(partial.nextSample<partial.samples.length) {
                    if(!poolAllowed(partial)) return;
                    int width=Math.min(4,stride-partial.groupX),depth=Math.min(4,stride-partial.groupZ);
                    sampler.sampleBatchInto(partial.samples,ox,oz,stride,partial.groupX,partial.groupZ,width,depth,spacing,()->!poolAllowed(partial));
                    partial.nextSample+=width*depth;partial.groupX+=width;
                    if(partial.groupX==stride){partial.groupX=0;partial.groupZ+=depth;}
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
            var parked=next;
            event(()->{
                synchronized(publicationLock) {
                    if(parked!=null && poolAllowed(partial))parkPartial(partial,parked);
                    else {partialTiles.remove(entry);discardPartial(partial);adjustSampleLimit();}
                    inFlight.decrementAndGet();logicalDirty=true;
                }
            });
        }
    }

    private void parkPartial(PartialTile partial,Parked pause) {
        if(!resizePartial(partial)){
            partial.entry.poolFallback=true;partialTiles.remove(partial.entry);discardPartial(partial);adjustSampleLimit();return;
        }
        partial.pause=pause;
        parkedTiles++;
        parkedBytes+=partial.bytes;
        partial.entry.state=State.WAITING;
        adjustSampleLimit();
    }
    private boolean resizePartial(PartialTile partial){
        long required=partialBytes(partial.entry.key)+partial.entry.trees.heapBytes(),extra=required-partial.bytes;
        if(extra>0&&extra>availablePoolBytes()-partialReservedBytes)return false;
        partialReservedBytes+=extra;if(partial.pause!=null)parkedBytes+=extra;partial.bytes=required;return true;
    }

    private void releasePartialSamples(PartialTile partial) {
        if(ownerThread!=Thread.currentThread() && !closed){event(()->releasePartialSamples(partial));return;}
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
        partial.entry.trees.clear();partial.entry.activeRequest=null;
        if(partial.profile!=null) partial.profile.cancelled();
        if(current(partial.entry)) partial.entry.state=State.MISSING;
    }

    private void updateDynamic(int x,int y,int z,int radiusChunks,int height,double fov,double samplePixels) {
        var limits=ownerInput.settings;
        priorityMode=limits.generation().priority();
        planNs=demandNs=transitionNs=0;
        if(limits.planTiles() && (cameraPlanDue || cachedPlan==null)) {
            long started=System.nanoTime();
            scatterConfig=new LodScatter.Config(limits.scatterStrength(),limits.scatterScale(),limits.scatterSeedOffset(),limits.noiseBottom(),limits.noiseTop(),limits.scatterMode(),limits.noiseEnabled());
            var camera=ownerInput.camera;
            planning.setBaseFov(camera.baseFov());
            cachedPlan=planning.updateOwned(camera.x(),camera.y(),camera.z(),world.lodMinY(),world.lodMaxY(),radiusChunks,height,fov,samplePixels,limits,scatterConfig);
            planNs=System.nanoTime()-started;
        }
        if(cachedPlan==null)return;
        boolean currentView=cameraPlanDue||plannedCamera!=null&&ownerInput.camera.trigger(plannedCamera,limits.generation().scheduler())==null;
        if(limits.planTiles()&&currentView&&!cachedPlan.refinements().isEmpty()){
            for(var candidate:cachedPlan.refinements().entrySet()){
                var source=entries.get(candidate.getKey());var finer=entries.get(candidate.getValue());
                int lod=Integer.numberOfTrailingZeros(candidate.getValue().spacing());
                if(lod>=limits.minLodVisible()&&lod<=limits.maxLodVisible()&&source!=null&&source.state==State.RESIDENT&&finer!=null&&finer.state==State.RESIDENT)
                    cachedPlan=planning.acceptRefinement(candidate.getKey(),candidate.getValue());
            }
        }
        var policy=new Policy(limits.minLodVisible(),limits.maxLodVisible(),limits.adaptiveLods(),limits.adaptiveMaxLod(),prefetchEnabled,limits.generation().progressiveTransitions(),limits.planTiles());
        boolean changed=!viewWanted.equals(visibleLevels(planning.viewPlan().leaves(),limits.minLodVisible(),limits.maxLodVisible()))
            ||!backgroundWanted.equals(visibleLevels(planning.backgroundPlan().leaves(),limits.minLodVisible(),limits.maxLodVisible()))||!policy.equals(appliedPolicy) || appliedPlan==null || appliedPlan!=cachedPlan
            && (!appliedPlan.leaves().equals(cachedPlan.leaves()) || !appliedPlan.deferred().equals(cachedPlan.deferred()) || !appliedPlan.refinements().equals(cachedPlan.refinements()));
        appliedPlan=cachedPlan;
        if(!changed && lastTransitionReady==readyVersion)return;
        long started=System.nanoTime();
        var plan=cachedPlan;
        if(changed) {
            viewWanted=visibleLevels(planning.viewPlan().leaves(),limits.minLodVisible(),limits.maxLodVisible());
            backgroundWanted=visibleLevels(planning.backgroundPlan().leaves(),limits.minLodVisible(),limits.maxLodVisible());
            var target=visibleLevels(plan.leaves(),limits.minLodVisible(),limits.maxLodVisible());
            var demand=new HashSet<TileKey>(target);var secondary=new java.util.HashMap<TileKey,TileKey>();
            if(limits.planTiles()&&prefetchEnabled)for(var candidate:plan.refinements().entrySet()){
                var finer=candidate.getValue();int lod=Integer.numberOfTrailingZeros(finer.spacing());
                if(target.contains(candidate.getKey())&&lod>=limits.minLodVisible()&&lod<=limits.maxLodVisible()&&!target.contains(finer)){secondary.put(finer,candidate.getKey());demand.add(finer);}
            }
            p1Sources=java.util.Map.copyOf(secondary);
            if(limits.planTiles()&&limits.adaptiveLods()&&prefetchEnabled)demand.addAll(adaptiveVariants(target,limits.minLodVisible(),limits.maxLodVisible(),limits.adaptiveMaxLod()));
            plannedDemand=Set.copyOf(demand);
            for(var key:demand)entries.computeIfAbsent(key,this::createEntry);
            wanted=Set.copyOf(target);
            budgetLimited=plan.budgetLimited()&&plan.deferred().stream().anyMatch(key->Integer.numberOfTrailingZeros(key.spacing())>=limits.minLodVisible());
            appliedPlan=plan;appliedPolicy=policy;
        }
        if(limits.generation().progressiveTransitions()) {
            var sources=new ArrayList<TileTransitions.Drawable>();
            for(var region:drawRegions)if(inVisibleRange(region.key(),limits.minLodVisible(),limits.maxLodVisible()))sources.add(region);
            staged=stagedRefinement.update(wanted,sources,residentKeys);
        }else {stagedRefinement.clear();staged=StagedLodRefinement.Result.EMPTY;}
        var demand=new HashSet<>(plannedDemand);demand.removeAll(staged.blocked());demand.addAll(staged.owners().keySet());demand.addAll(staged.required());
        for(var key:demand)entries.computeIfAbsent(key,this::createEntry);
        if(!requested.equals(demand))requested=Set.copyOf(demand);
        workingSet=Estimate.of(wanted,requested);p0DispatchPending=primaryRunnable(System.nanoTime());
        demandNs=System.nanoTime()-started;started=System.nanoTime();
        var previous=visibleLevels(drawn,limits.minLodVisible(),limits.maxLodVisible());
        var deferred=visibleLevels(plan.deferred(),limits.minLodVisible(),limits.maxLodVisible());
        java.util.List<TileTransitions.Drawable> regions;
        Set<TileKey> visible;
        Set<TileKey> eligible=residentKeys;
        if(!staged.blocked().isEmpty()){eligible=new HashSet<>(residentKeys);eligible.removeAll(staged.blocked());}
        if(!limits.generation().progressiveTransitions()){
            var allowed=new HashSet<TileKey>();
            var v=resolveTransitions(previous,viewWanted,residentKeys,planning.viewPlan().deferred());v.retainAll(viewWanted);allowed.addAll(v);
            var bg=resolveTransitions(previous,backgroundWanted,residentKeys,planning.backgroundPlan().deferred());bg.retainAll(backgroundWanted);allowed.addAll(bg);
            for(var key:previous)if(residentKeys.contains(key))allowed.add(key);eligible=allowed;
        }
        regions=TileTransitions.resolveDual(previous,viewWanted,backgroundWanted,eligible,deferred,staged.bridges());
        var keys=new HashSet<TileKey>();for(var d:regions)keys.add(d.key());visible=keys;
        if(!drawn.equals(visible))drawn=Set.copyOf(visible);
        if(!drawRegions.equals(regions)){drawRegions=regions;snapshotVersion++;}
        removeEntries(e -> !requested.contains(e.key)&&!wanted.contains(e.key)&&!drawn.contains(e.key)&&e.resident==null);
        lastTransitionReady=readyVersion;
        transitionNs=System.nanoTime()-started;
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
        var source=published.progress();var result=new int[19][2];
        for(int i=Math.max(0,minLevel);i<=Math.min(18,maxLevel);i++)result[i]=source[i].clone();return result;
    }
    public boolean drawable(TileKey key) { return published.drawable(key); }
    public java.util.List<TileKey> missingPreviewTiles() {
        var result=new java.util.ArrayList<TileKey>();
        for(var key:wanted) if(!resident(key)) result.add(key);
        return result;
    }
    private double priority(Entry entry,long now) {
        var owners=staged.owners().get(entry.key);
        if(owners!=null){double score=Double.POSITIVE_INFINITY;for(var owner:owners)score=Math.min(score,distanceScore(owner));return score;}
        return distanceScore(entry.key);
    }
    private double distanceScore(TileKey key) {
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
        var settings=settings();
        return !closed && entry.valid && inVisibleRange(entry.key,settings.minLodVisible(),settings.maxLodVisible());
    }
    private void removeEntries(java.util.function.Predicate<Entry> predicate) {
        synchronized(publicationLock) {
            for(var entry:entries.values()) if(predicate.test(entry) && entries.remove(entry.key,entry)) {
                entry.valid=false;membershipVersion++;residentKeys.remove(entry.key);readyVersion++;
                discardCacheRead(entry);
                if(entry.resident!=null) entry.resident.close();
            }
        }
    }
    private boolean workAllowed(Entry entry) {return current(entry)&&(requested.contains(entry.key)||drawn.contains(entry.key))&&settings().generationEnabled()
        && (!entry.p1Job||wanted.contains(entry.key)||requested.contains(entry.key)&&p1Sources.containsKey(entry.key)&&!p0DispatchPending);}
    private void generate(Entry entry,ByteBudget.Reservation reservation,long queuedAt,PartialTile partial,LodSettings.GenerationOptions options) {
        boolean handedOff=false;
        Parked next=null;
        SurfaceSamples savedSurface=null;
        TileMesh uploadMesh=null;
        var profile=partial==null?WorldgenProfiler.tile(entry.key,entry.created,queuedAt):partial.profile;
        var profileScope=WorldgenProfiler.scope(profile,Phase.OTHER);
        try(var paletteScope=blockPalette.bind()) {
            if(!workAllowed(entry) || partial!=null && !poolAllowed(partial)) return;
            stage(entry,State.SAMPLING);
            java.util.Arrays.fill(entry.decorationPhases,0);
            var sampler=generator.sampler();
            var request=generationRequest(entry);
            long start=partial==null?System.nanoTime():partial.started;
            boolean adapted=partial==null?adaptStructures(entry):partial.adapted;
            sampler.prepare(adapted,options);
            var context=SampleContext.of(options,adapted,entry.generateTrees,generator.sourceRevision());
            var cacheKey=cacheKey(entry.key,context);
            var attempt=entry.cacheAttempt;
            LodDiskCache.Hit diskHit=null;
            synchronized(publicationLock) {
                if(entry.cached!=null && attempt!=null && attempt.token==diskCache.epoch() && Objects.equals(attempt.key,cacheKey))
                    diskHit=entry.cached;
                discardCacheRead(entry);
            }
            var persisted=diskHit==null?null:diskHit.data();
            if(world.volumeTerrain()) {
                handedOff=generateDimension(entry,request,sampler,context,cacheKey,attempt,diskHit,reservation,profile,profileScope,start);
                return;
            }
            TileMesh mesh,preparedDecorations=null;
            var extra=(dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[])null;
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
            PlaneTile.SurfaceHeights heights;
            try(var phase=WorldgenProfiler.scope(Phase.HEIGHTMAPS)) {
                heights=PlaneTile.surfaceHeights(entry.key,sampler.seaLevel(),samples);
            }
            boolean generatedPlane=TileRepresentationSelector.select(entry.key,heights.deviation(entry.transparentWater),
                entry.threshold,entry.generatePlanes,entry.generateHeightmaps,entry.generateVoxels,false,false)==TileRepresentationSelector.Type.PLANE;
            boolean placeDecorations=decorationsNeeded(entry)
                && (!generatedPlane || generator.planeDecorationsNeeded(request));
            if(partial!=null && placeDecorations) {
                // Resolve reusable decoration results before creating a mesh that would have to be parked.
                stage(entry,State.STRUCTURES);
                preparedDecorations=generatedPlane?planeDecorations(entry,request,sampler,true):
                    structures(entry,request,sampler,true,fullCoverage?cachedStructures:null,capture);
                meshStarted=System.nanoTime();
            }
            stage(entry,State.MESHING);
            if(generatedPlane) {
                try(var phase=WorldgenProfiler.scope(Phase.TERRAIN_MESH)) {
                    mesh=plane==null?generator.plane(request,sampler,samples):generator.plane(request,sampler,samples,plane);
                    plane=mesh.plane();
                    entry.representation=TileRepresentationSelector.Type.PLANE;
                }
            } else {
                try(var phase=WorldgenProfiler.scope(Phase.TERRAIN_MESH)) {
                    TileGenerator.TerrainResult result;
                    try(var yielding=CachePause.allow(partial!=null);var priority=CachePause.priority(entry.dispatchPriority)){result=generator.terrain(request,sampler,samples,heights,extra);}
                    mesh=result.mesh();
                    entry.representation=result.type();
                }
            }
            // A tile is not publishable until every supported structure patch is placed
            // and included in the same mesh. No independent, delayed structure stream.
            long terrainMeshDone=System.nanoTime();
            if(preparedDecorations!=null || partial==null && placeDecorations) {
                stage(entry,State.STRUCTURES);
                var decorations=preparedDecorations;
                if(decorations==null) decorations=generatedPlane?planeDecorations(entry,request,sampler,false):
                    structures(entry,request,sampler,false,fullCoverage?cachedStructures:null,capture);
                long appendStart=System.nanoTime();
                try(var phase=WorldgenProfiler.scope(Phase.DECORATION_MESH)) { mesh=mesh.append(decorations); }
                entry.decorationPhases[7]=System.nanoTime()-appendStart;
            }
            if(partial!=null)releasePartialSamples(partial);
            long beforeBytes=mesh.bytes(),beforeVertices=mesh.vertexCount()+mesh.waterVertexCount(),beforeTriangles=mesh.triangleCount();
            long optimizeStart=System.nanoTime();
            try(var phase=WorldgenProfiler.scope(Phase.OPTIMIZE)) {
                mesh=generator.optimize(request,mesh,entry.representation);uploadMesh=mesh;
                prepareUpload(entry,mesh,request,reservation);
            }
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway mesh metrics lod={} type={} key={} beforeBytes={} beforeVertices={} triangles={} meshMs={} optimizedBytes={} vertices={} indexBytes={} format={} optimizeMs={}",
                Integer.numberOfTrailingZeros(entry.key.spacing()),entry.representation,entry.key,beforeBytes,beforeVertices,beforeTriangles,(optimizeStart-sampled)/1_000_000,
                mesh.bytes(),mesh.vertexCount()+mesh.waterVertexCount(),mesh.indices().remaining(),mesh.quadCount()>0?"quad40":mesh.vertexStride()==8?"grid8":"precise16",(System.nanoTime()-optimizeStart)/1_000_000);
            samplingNanos.add(sampled-start); meshingNanos.add(System.nanoTime()-sampled); sampledTiles.increment();
            long finished=System.nanoTime();
            long meshNanos=terrainMeshDone-meshStarted,decorationNanos=finished-sampled-meshNanos;
            dev.faraway.k7q4m9.diagnostics.Diagnostics.record(dev.faraway.k7q4m9.diagnostics.Diagnostics.Metric.MESH,meshNanos);
            if(profile!=null) profile.add(Phase.GENERATION,finished-start);
            double total=Math.max(1,finished-start);
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.debug("FarAway tile timing key={} totalMs={} surfaceMs={} surfacePct={} terrainMeshMs={} terrainMeshPct={} structuresTreesAndMeshMs={} structuresTreesAndMeshPct={} bytes={}",entry.key,
                (finished-start)/1_000_000,(sampled-start)/1_000_000,Math.round(100*(sampled-start)/total),
                meshNanos/1_000_000,Math.round(100*meshNanos/total),
                decorationNanos/1_000_000,Math.round(100*decorationNanos/total),mesh.bytes());
            dev.faraway.k7q4m9.diagnostics.LodTimingStats.TileLogSummary.generated(entry.key,entry.decorationPhases,Integer.numberOfTrailingZeros(entry.key.spacing()),finished-start,sampled-start,meshNanos,decorationNanos,finished-optimizeStart,beforeBytes,mesh.bytes(),beforeVertices,mesh.vertexCount()+mesh.waterVertexCount(),beforeTriangles,mesh.indices().remaining());
            synchronized(publicationLock) {
                if(current(entry)) {
                    var savedStructures=captured==null?null:captured.get();
                    if(cacheKey!=null && attempt!=null && !reuseResident && diskCache.epoch()==attempt.token
                        && (persisted==null || plane!=null && (persisted.plane()==null || plane.rgba()!=persisted.plane().rgba())
                            || savedStructures!=null)) {
                        var prepared=new TileCacheData(heights.seaLevel(),heights.maximumY(),samples,plane,
                            savedStructures!=null?savedStructures:cachedStructures);
                        diskCache.write(cacheKey,attempt.token,prepared,
                            diskHit==null?Double.valueOf((finished-start)/1_000_000.0):diskHit.generationMs());
                    }
                    var payload=new TileCacheData(heights.seaLevel(),heights.maximumY(),samples,mesh.plane(),
                        !generatedPlane && fullCoverage?(savedStructures!=null?savedStructures:cachedStructures):null);
                    var lease=retainedSamples.tryReserve(payload.heapBytes());
                    if(lease!=null)savedSurface=new SurfaceSamples(samples,payload,context,lease);
                    else if(generatedPlane) {
                        lease=retainedSamples.tryReserve(16L+48L*samples.length);
                        if(lease!=null)savedSurface=new SurfaceSamples(samples,null,context,lease);
                        else if(reuseResident && resident.surface.data==null)savedSurface=resident.surface.retain();
                    }
                    stage(entry,State.UPLOAD_PENDING);
                    if(diskHit!=null)diskCache.recordRebuild(finished-start);
                    profileScope.close();
                    long meshReady=profile==null?0:System.nanoTime();
                    publishCompleted(new Completed(entry,mesh,reservation,finished-start,new Resident(entry.representation,entry.stepped,entry.generateStructures,entry.generateTrees,entry.opaqueLeaves,heights,savedSurface,TileGenerator.hasWater(samples)),profile,meshReady,diskHit!=null));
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
            if(!handedOff&&(next==null||partial==null)){entry.trees.clear();entry.activeRequest=null;}
            if(!handedOff) {
                if(uploadMesh!=null)uploadMesh.releaseUpload();
                reservation.close();var parked=next;
                event(()->{
                    synchronized(publicationLock) {
                        if(parked!=null && partial!=null && poolAllowed(partial))parkPartial(partial,parked);
                        else {if(partial!=null)releasePartialSamples(partial);if(profile!=null)profile.cancelled();if(current(entry))entry.state=State.MISSING;}
                        logicalDirty=true;
                    }
                });
            }
            inFlight.decrementAndGet();event(()->logicalDirty=true);
        }
    }

    private boolean generateDimension(Entry entry,TileGenerator.Request request,WorldTerrainSampler sampler,
                                      SampleContext context,LodDiskCache.Key cacheKey,CacheAttempt attempt,LodDiskCache.Hit diskHit,
                                      ByteBudget.Reservation reservation,WorldgenProfiler.Work profile,WorldgenProfiler.Scope profileScope,long start) {
        var previous=diskHit==null?null:diskHit.data();
        var data=generator.dimensionData(request,sampler,previous);
        long sampled=System.nanoTime();
        stage(entry,State.MESHING);
        var type=generator.dimensionType();
        var mesh=WorldgenProfiler.measure(Phase.TERRAIN_MESH,() -> generator.dimensionMesh(request,data));
        long meshed=System.nanoTime();
        dev.faraway.k7q4m9.diagnostics.Diagnostics.record(dev.faraway.k7q4m9.diagnostics.Diagnostics.Metric.MESH,meshed-sampled);
        long beforeBytes=mesh.bytes(),beforeVertices=mesh.vertexCount(),beforeTriangles=mesh.triangleCount();
        mesh=generator.optimize(request,mesh,type);
        boolean published=false;
        try {
        prepareUpload(entry,mesh,request,reservation);
        long finished=System.nanoTime();
        samplingNanos.add(sampled-start);meshingNanos.add(finished-sampled);sampledTiles.increment();
        if(profile!=null)profile.add(Phase.GENERATION,finished-start);
        LodTimingStats.TileLogSummary.generated(entry.key,entry.decorationPhases,Integer.numberOfTrailingZeros(entry.key.spacing()),
            finished-start,sampled-start,meshed-sampled,0,finished-meshed,beforeBytes,mesh.bytes(),beforeVertices,
            mesh.vertexCount(),beforeTriangles,mesh.indices().remaining());
        synchronized(publicationLock) {
            if(!current(entry))return false;
            if(cacheKey!=null && attempt!=null && diskCache.epoch()==attempt.token && previous==null
                && (!request.generateStructures() || !supportsStructures(entry.key) || fullDecorationCoverage(request)))
                diskCache.write(cacheKey,attempt.token,data,(finished-start)/1_000_000.0);
            var lease=retainedSamples.tryReserve(data.heapBytes());
            var samples=lease==null?null:new SurfaceSamples(data.cells(),data,context,lease);
            entry.representation=type;
            stage(entry,State.UPLOAD_PENDING);
            if(diskHit!=null)diskCache.recordRebuild(finished-start);
            profileScope.close();
            long meshReady=profile==null?0:System.nanoTime();
            publishCompleted(new Completed(entry,mesh,reservation,finished-start,
                new Resident(type,entry.stepped,entry.generateStructures,entry.generateTrees,entry.opaqueLeaves,
                    new PlaneTile.SurfaceHeights(data.seaLevel(),data.maximumY(),0),samples,false),profile,meshReady,diskHit!=null));
            published=true;return true;
        }
        }finally{if(!published)mesh.releaseUpload();}
    }

    private ByteBudget.Reservation reserveOutput(Entry entry) {
        return outputs.tryReserve(Math.min(entry.outputEstimate,outputs.limit()));
    }

    private void prepareUpload(Entry entry,TileMesh mesh,TileGenerator.Request request,ByteBudget.Reservation reservation) {
        long estimate=Math.addExact(mesh.heapBytes(),dev.faraway.k7q4m9.lod.mesh.MeshUpload.estimateBytes(mesh));
        reserveMeshBytes(entry,reservation,estimate);
        mesh.prepareUpload(request.cancelled());
        long retained=mesh.heapBytes();
        reserveMeshBytes(entry,reservation,retained);
        reservation.shrinkTo(retained);
    }

    private void reserveMeshBytes(Entry entry,ByteBudget.Reservation reservation,long bytes) {
        if(reservation.tryGrow(bytes))return;
        if(bytes>outputs.limit())throw new IllegalStateException("Tile needs "+bytes+" bytes of upload memory, limit is "+outputs.limit());
        // Retry through normal admission with the measured size when competing uploads drain.
        entry.outputEstimate=Math.max(entry.outputEstimate,bytes);
        throw new CancellationException();
    }

    private void generationFailed(Entry entry,WorldgenProfiler.Work profile,Exception failure) {
        if(ownerThread!=Thread.currentThread() && !closed){event(()->generationFailed(entry,profile,failure));return;}
        if(profile!=null) profile.failed();
        entry.failures++;
        entry.error=failure.toString();
        entry.retryAt=System.nanoTime()+Math.min(30,1L<<entry.failures)*1_000_000_000L;
        entry.state=State.MISSING;
        dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.error("Terrain tile {} failed",entry.key,failure);
    }

    private boolean decorationsNeeded(Entry entry) {
        return world.detachedDecorations() && (entry.generateTrees || entry.generateStructures && supportsStructures(entry.key)
            || generator.groundPlantsEnabled(entry.key,entry.vegetation))
            && DirectLodPlanner.intersects(entry.key,cameraX,cameraZ,structureRadius);
    }

    private TileGenerator.Request generationRequest(Entry entry) {
        if(entry.activeRequest!=null)return entry.activeRequest;
        return entry.activeRequest=new TileGenerator.Request(entry.key,entry.generateStructures,entry.generateTrees,entry.opaqueLeaves,
            entry.stepped,entry.generatePlanes,entry.generateHeightmaps,entry.generateVoxels,entry.threshold,(int)cameraX,(int)cameraZ,structureRadius,entry.decorationPhases,
            () -> !workAllowed(entry),() -> closed || !settings().generationEnabled(),entry.binaryGreedy,entry.meshFormat,entry.trees,entry.transparentWater,entry.vegetation);
    }

    private TileMesh planeDecorations(Entry entry,TileGenerator.Request request,WorldTerrainSampler terrain,boolean resumable) {
        try(var yielding=CachePause.allow(resumable);var priority=CachePause.priority(entry.dispatchPriority)){
            return generator.planeDecorations(request,terrain,resumable);
        }
    }

    private TileMesh structures(Entry entry,TileGenerator.Request request,WorldTerrainSampler terrain,boolean resumable,
                                Map<BlockPos,BlockState> cachedStructures,Consumer<Map<BlockPos,BlockState>> capture) {
        stage(entry,State.STRUCTURES);
        var mesh=generator.decorations(request,terrain,resumable,cachedStructures,capture);
        stage(entry,State.MESHING);
        return mesh;
    }

    /** Structure placement is enabled through LOD 3 (8 blocks per sample). */
    public static boolean supportsStructures(TileKey key) { return TileGenerator.supportsStructures(key); }

    public Completed pollCompleted() {
        Completed best=null;
        for(var item:completed) {
            if(!item.isCurrent()) {if(completed.remove(item))item.close();continue;}
            if(best==null||item.priority()<best.priority())best=item;
        }
        return best!=null&&completed.remove(best)?best:null;
    }
    public boolean hasHigherPriorityCompleted(int priority) {
        for(var item:completed)if(item.isCurrent()&&item.priority()<priority)return true;
        return false;
    }
    public void requeueCompleted(Completed item) {completed.add(item);}
    public Set<TileKey> displayedTiles(){return published.drawn();}
    public Set<TileKey> wanted() { return published.wanted(); }
    public boolean retained(TileKey key) { return published.retained().contains(key); }
    /** Pressure is sticky for this candidate: never regenerate and evict the same prefetch loop. */
    public boolean trimToWanted(){if(!prefetchEnabled)return false;event(this::trimOwned);return true;}
    private void trimOwned() {
        prefetchEnabled=false;var demand=new HashSet<>(wanted);demand.removeAll(staged.blocked());demand.addAll(staged.required());requested=Set.copyOf(demand);p1Sources=java.util.Map.of();
        workingSet=Estimate.of(wanted,requested);
        removeEntries(e -> !wanted.contains(e.key) && !drawn.contains(e.key) && !staged.required().contains(e.key));
        logicalDirty=true;
    }
    public int retainedCount() { return published.retained().size(); }
    public long pendingBytes() { return outputs.used(); }
    /** Completed CPU meshes still queued for upload; active builds have no final triangle count. */
    public long queuedTriangles() { long count=0; for(var item:completed) if(item.isCurrent()) count+=item.mesh().triangleCount(); return count; }
    public void recordQueuedLodTimings(LodTimingStats timings,Set<TileKey> counted) {
        for(var item:completed) item.recordLodTiming(timings,counted);
    }
    public long pendingPeak() { return outputs.peak(); }
    public boolean prefetchReady(){return published.ready();}
    public int residentCount(){return published.resident();}
    public int failures(){return published.failures();}
    public long oldestMissingNanos(){long created=published.oldestCreated();return created==0?0:Math.max(0,System.nanoTime()-created);}
    @Override public void close() {
        if(closed)return;closed=true;published=SchedulerSnapshot.EMPTY;
        var owner=ownerThread;if(owner!=null && owner!=Thread.currentThread())owner.interrupt();
        planning.executeSerial(this::closeOwned,0);
    }
    private void closeOwned() {
        if(!pumpBusy.compareAndSet(false,true)){planning.executeSerial(this::closeOwned,1_000_000L);return;}
        ownerThread=Thread.currentThread();
        synchronized(publicationLock) {
            Runnable action;while((action=events.poll())!=null)action.run(); removeEntries(e -> true); wanted=Set.of(); requested=Set.of();viewWanted=backgroundWanted=Set.of();p1Sources=java.util.Map.of();p0DispatchPending=false;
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
        drawn=Set.of();drawRegions=java.util.List.of();residentKeys.clear();plannedDemand=Set.of();stagedRefinement.clear();staged=StagedLodRefinement.Result.EMPTY;cachedPlan=appliedPlan=null;ownerInput=null;processedInput=null;latestInput.set(null);
        executor.shutdown();planning.close();ownerThread=null;pumpBusy.set(false);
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
        public int priority() {return queuePriority(entry);}
        public boolean isCurrent() { return !released && current(entry) && (requested.contains(entry.key)||drawn.contains(entry.key))
            && (!entry.p1Job||wanted.contains(entry.key)||requested.contains(entry.key)&&p1Sources.containsKey(entry.key)); }
        public long uploadStarted() { return profile==null && !fromDisk?0:System.nanoTime(); }
        public void uploaded(long uploadStart) {
            if(acknowledged || !isCurrent())return;
            acknowledged=true;
            event(()->{
                if(!current(entry)){nextResident.close();return;}
                var old=entry.resident;entry.resident=nextResident;
                if(old!=null)old.close();
                entry.state=State.RESIDENT;residentKeys.add(entry.key);readyVersion++;logicalDirty=true;
                if(profile!=null)profile.ready(meshReady,uploadStart);
                if(fromDisk)diskCache.recordUpload(System.nanoTime()-uploadStart);
            });
        }
        public void uploadFailed(Exception failure) {
            if(profile!=null)profile.failed();
            event(()->{if(current(entry)){entry.error=failure.toString();entry.failures++;entry.retryAt=System.nanoTime()+2_000_000_000L;}});
        }
        @Override public void close() {
            if(released) return;
            released=true;
            if(!acknowledged)stage(entry,State.MISSING);
            if(!acknowledged) nextResident.close();
            if(!acknowledged && profile!=null) profile.cancelled();
            mesh.releaseUpload();
            reservation.close();
        }
    }
    private enum State { MISSING,CACHE_LOADING,QUEUED,SAMPLING,WAITING,STRUCTURES,MESHING,UPLOAD_PENDING,RESIDENT }

    private final class Parked {
        final long since=System.nanoTime();
        volatile long readyAt;

        Parked(CompletableFuture<?> dependency) {
            if(dependency==null) readyAt=since;
            else dependency.whenComplete((result,failure) -> {readyAt=System.nanoTime();event(()->logicalDirty=true);});
        }
    }

    private static final class PartialTile {
        final Entry entry;
        final LodSettings.GenerationOptions options;
        final boolean adapted;
        long bytes;
        SurfaceSample[] samples;
        int nextSample;
        int groupX,groupZ;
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
        final boolean stepped,structures,trees,opaqueLeaves,hasWater;
        final PlaneTile.SurfaceHeights heights;
        final SurfaceSample[] samples;
        final SurfaceSamples surface;

        Resident(TileRepresentationSelector.Type representation,boolean stepped,boolean structures,boolean trees,
                 boolean opaqueLeaves,PlaneTile.SurfaceHeights heights,SurfaceSamples surface,boolean hasWater) {
            this.representation=representation;
            this.stepped=stepped;this.structures=structures;this.trees=trees;this.opaqueLeaves=opaqueLeaves;
            this.heights=heights;this.surface=surface;this.samples=surface==null?null:surface.samples;this.hasWater=hasWater;
        }
        public void close(){if(surface!=null)surface.close();}
    }
    private record CacheAttempt(LodDiskCache.Key key,long token) {}

    private final class Entry {
        final TileKey key;
        final long[] decorationPhases=new long[8];
        final long revision,created=System.nanoTime();
        volatile boolean valid=true,p1Job;
        volatile boolean poolFallback;
        final TileGenerator.TreeProgress trees=new TileGenerator.TreeProgress();
        volatile TileGenerator.Request activeRequest;
        volatile int viewPriority;
        int dispatchPriority;
        double dispatchScore;
        volatile State state=State.MISSING;
        volatile int failures;
        volatile long retryAt;
        volatile long outputEstimate=RESULT_RESERVATION_BYTES;
        volatile long lastUsedNanos=System.nanoTime();
        volatile String error;
        final boolean generatePlanes=settings().generatePlaneTiles(),generateVoxels=settings().generateVoxelTiles();
        final boolean generateHeightmaps=settings().generateHeightmapTiles();
        final boolean stepped=settings().steppedHeightmap();
        volatile TileRepresentationSelector.Type representation=TileRepresentationSelector.Type.HEIGHTMAP;
        final boolean generateStructures=settings().generateStructures(),generateTrees=settings().generateTrees();
        final TileMesh.Format meshFormat=settings().meshFormat();
        final boolean binaryGreedy=settings().generation().binaryGreedyMeshing();
        final boolean transparentWater=settings().transparentLodWater();
        final LodSettings.VegetationOptions vegetation=settings().generation().vegetation();
        final boolean opaqueLeaves=settings().opaqueLeaves();
        final int threshold;
        volatile Resident resident;
        volatile CacheAttempt cacheAttempt;
        volatile LodDiskCache.Hit cached;
        Entry(TileKey key,long revision) { this(key,revision,settings().planeThreshold()); }
        Entry(TileKey key,long revision,int threshold) { this.key=key; this.revision=revision; this.threshold=threshold; }
    }
}
