package dev.faraway.k7q4m9.diagnostics;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.sun.management.GarbageCollectionNotificationInfo;
import dev.faraway.k7q4m9.client.FarAwayClient;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.HashMap;
import javax.management.NotificationEmitter;

/** Low-volume, bounded profiling. All mutations are on the render thread. No disk writes per frame. */
public final class RenderProfile {
    public enum Stage { PREPARE, GPU_PUMP, VISIBILITY, TERRAIN_SUBMIT, PLANE_BUILD, PLANE_SUBMIT, WATER_SUBMIT, DEBUG_SUBMIT, UPLOAD, UPLOAD_BUFFER, UPLOAD_TEXTURE, DYNAMIC_UNIFORMS, INSTANCE_FENCE, INSTANCE_MAP, INSTANCE_WRITE, COVERAGE }
    private static final Stage[] STAGES=Stage.values();
    public static final RenderProfile INSTANCE=new RenderProfile();
    private final TimingWindow intervals=new TimingWindow(16384),levelCpu=new TimingWindow(16384);
    private final TimingWindow[] cpu=new TimingWindow[STAGES.length];
    private final TimingWindow[] gpu={new TimingWindow(2048),new TimingWindow(2048),new TimingWindow(2048),new TimingWindow(2048)};
    private final long[] stages=new long[STAGES.length];
    private final Worst[] worst={new Worst(),new Worst(),new Worst(),new Worst(),new Worst()};
    private final java.lang.management.ThreadMXBean threads=ManagementFactory.getThreadMXBean();
    private final com.sun.management.ThreadMXBean allocations=threads instanceof com.sun.management.ThreadMXBean bean?bean:null;
    private final java.util.List<java.lang.management.GarbageCollectorMXBean> collectors=ManagementFactory.getGarbageCollectorMXBeans();
    private final HashMap<Long,long[]> workerBaseline=new HashMap<>();
    private long start,previousEnd,windowStart,allocatedStart,allocatedBytes,frames,over16,over33,gcCount,gcMs;
    private long uploads,uploadBytes,queueMax,queueBytesMax,activeSum,activeMax,workerLimit,generatingFrames,enabledFrames;
    private long considered,rejectedLevel,rejectedCoverage,rejectedBehind,rejectedScreen,rejectedFrustum,drawn,drawCalls,pipelineChanges;
    private long gpuSkipped,gpuInvalid,buildQueueMax,inFlightMax;
    private long frameUploads,frameUploadBytes;
    private int currentActive,currentQueue,currentBuildQueue,currentInFlight;
    private long renderThreadAllocationBaseline;
    private final GcEventProfile gcEvents=new GcEventProfile();
    private boolean allocationSupported,cpuSupported,inside;
    private RenderProfile() {
        for(int i=0;i<cpu.length;i++) cpu[i]=new TimingWindow(4096);
        try {
            if(allocations!=null && allocations.isThreadAllocatedMemorySupported()) {
                if(!allocations.isThreadAllocatedMemoryEnabled()) allocations.setThreadAllocatedMemoryEnabled(true);
                allocationSupported=allocations.isThreadAllocatedMemoryEnabled();
            }
            if(threads.isThreadCpuTimeSupported()) { if(!threads.isThreadCpuTimeEnabled()) threads.setThreadCpuTimeEnabled(true); cpuSupported=threads.isThreadCpuTimeEnabled(); }
        } catch(RuntimeException unavailable) { FarAwayClient.LOGGER.warn("FarAway allocation/thread CPU profiling partially unavailable",unavailable); }
    }
    public void begin() {
        if(!Diagnostics.enabled()||!Boolean.getBoolean("faraway.verboseFrameProfile")){inside=false;return;}
        long now=System.nanoTime();
        if(windowStart==0) { windowStart=now; gcCount=gcCount(); gcMs=gcMs(); workerSnapshot(); renderThreadAllocationBaseline=allocated(); gcEvents.start(); }
        Arrays.fill(stages,0); frameUploads=frameUploadBytes=0; start=now; inside=true; allocatedStart=allocated();
    }
    public void add(Stage stage,long ns) { if(inside) stages[stage.ordinal()]+=Math.max(0,ns); }
    public void uploaded(long bytes) { if(inside) { uploads++; uploadBytes+=bytes; frameUploads++; frameUploadBytes+=bytes; } }
    public void workload(boolean enabled,int active,int limit,int queue,long bytes,int buildQueue,int inFlight) {
        if(!inside) return;
        currentActive=active; currentQueue=queue; currentBuildQueue=buildQueue; currentInFlight=inFlight;
        if(enabled) enabledFrames++; if(active>0) generatingFrames++;
        activeSum+=active; activeMax=Math.max(activeMax,active); workerLimit=limit;
        queueMax=Math.max(queueMax,queue); queueBytesMax=Math.max(queueBytesMax,bytes); buildQueueMax=Math.max(buildQueueMax,buildQueue); inFlightMax=Math.max(inFlightMax,inFlight);
    }
    public void visibility(long total,long level,long coverage,long behind,long screen,long frustum,long visible) {
        if(!inside)return;considered+=total; rejectedLevel+=level; rejectedCoverage+=coverage; rejectedBehind+=behind; rejectedScreen+=screen; rejectedFrustum+=frustum; drawn+=visible;
    }
    public void draws(int calls,int changes) { if(!inside)return;drawCalls+=calls; pipelineChanges+=changes; }
    public void gpu(int stage,long ns) { if(ns>=0) gpu[stage].add(ns); else gpuInvalid++; }
    public void skippedGpu() { gpuSkipped++; }
    public void end() {
        if(!inside) return;
        long now=System.nanoTime(),duration=now-start,interval=previousEnd==0?0:now-previousEnd;
        previousEnd=now; frames++; levelCpu.add(duration);
        if(interval>0) { intervals.add(interval); if(interval>16_666_667L) over16++; if(interval>33_333_333L) over33++; }
        long allocation=allocated(); allocation=allocationSupported && allocation>=allocatedStart && allocatedStart>=0?allocation-allocatedStart:0;
        allocatedBytes+=allocation;
        for(int i=0;i<stages.length;i++) cpu[i].add(stages[i]);
        long score=Math.max(interval,duration);
        for(int i=0;i<worst.length;i++) if(score>worst[i].score) {
            Worst reuse=worst[worst.length-1];
            for(int j=worst.length-1;j>i;j--) worst[j]=worst[j-1];
            worst[i]=reuse; reuse.score=score; reuse.interval=interval; reuse.cpu=duration; reuse.allocated=allocation; reuse.frame=frames; reuse.active=currentActive; reuse.queue=currentQueue; reuse.buildQueue=currentBuildQueue; reuse.inFlight=currentInFlight; reuse.uploads=frameUploads; reuse.uploadBytes=frameUploadBytes;
            System.arraycopy(stages,0,reuse.stages,0,stages.length); break;
        }
        inside=false;
        if(now-windowStart>=10_000_000_000L) flush(now);
    }
    private long allocated() { return allocationSupported?allocations.getThreadAllocatedBytes(Thread.currentThread().threadId()):-1; }
    private long gcCount() { long n=0; for(var bean:collectors) n+=Math.max(0,bean.getCollectionCount()); return n; }
    private long gcMs() { long n=0; for(var bean:collectors) n+=Math.max(0,bean.getCollectionTime()); return n; }
    private long[] workerSnapshot() {
        long cpuDelta=0,allocDelta=0; var live=new java.util.HashSet<Long>();
        for(long id:threads.getAllThreadIds()) {
            var info=threads.getThreadInfo(id); if(info==null || !info.getThreadName().startsWith("FarAway terrain")) continue;
            live.add(id); long cpu=cpuSupported?threads.getThreadCpuTime(id):-1,alloc=allocationSupported?allocations.getThreadAllocatedBytes(id):-1;
            long[] old=workerBaseline.put(id,new long[]{cpu,alloc});
            if(cpu>=0) cpuDelta+=Math.max(0,cpu-(old==null?0:Math.max(0,old[0])));
            if(alloc>=0) allocDelta+=Math.max(0,alloc-(old==null?0:Math.max(0,old[1])));
        }
        workerBaseline.keySet().retainAll(live); return new long[]{cpuDelta,allocDelta};
    }
    private void flush(long now) {
        long snapshotStart=System.nanoTime();
        var log=new ReportLogger(); double seconds=(now-windowStart)/1e9;
        long[] workers=workerSnapshot(); long collections=gcCount(),collectionMs=gcMs();
        log.info("FarAway frame profile frames={} intervalEndToEnd=[{}] levelRenderCpu=[{}] over16ms={} over33ms={}",frames,intervals.summary(),levelCpu.summary(),over16,over33);
        for(int i=0;i<STAGES.length;i++) log.info("FarAway CPU stage {} [{}]",STAGES[i],cpu[i].summary());
        String[] names={"terrain","plane","water","debug"};
        for(int i=0;i<gpu.length;i++) log.info("FarAway GPU stage {} [{}]",names[i],gpu[i].summary());
        var config=dev.faraway.k7q4m9.client.LodSettings.get();
        var client=net.minecraft.client.Minecraft.getInstance();
        log.info("FarAway profile context resolution={}x{} distanceChunks={} samplePx={} workerSetting={} performance={} gpuSampling={} wireframe={} previewMode={} freecam={}",client.getWindow().getWidth(),client.getWindow().getHeight(),config.renderDistance(),config.samplePixels(),config.workers(),config.performance(),config.gpuSurfaceSampling(),config.wireframe(),config.previewMode(),dev.faraway.k7q4m9.client.Freecam.active());
        log.info("FarAway workload enabledFrames={} generatingFrames={} activeWorkersAvg={} activeWorkersMax={} workerLimit={} workerCpuMs={} workerAllocatedBytes={} levelRenderAllocatedBytes={} levelRenderAllocatedBytesPerSec={} allocationSupported={} cpuSupported={} gcCollections={} gcTimeMs={} uploadTiles={} uploadBytes={} queueMax={} queueBytesMax={} buildQueueMax={} inFlightMax={} gpuSkipped={} gpuInvalid={}",enabledFrames,generatingFrames,(double)activeSum/Math.max(1,frames),activeMax,workerLimit,workers[0]/1e6,workers[1],allocatedBytes,(long)(allocatedBytes/seconds),allocationSupported,cpuSupported,collections-gcCount,collectionMs-gcMs,uploads,uploadBytes,queueMax,queueBytesMax,buildQueueMax,inFlightMax,gpuSkipped,gpuInvalid);
        log.info("FarAway visibility totals considered={} lodRejected={} coverageRejected={} behindRejected={} screenRejected={} frustumRejected={} visible={} drawCalls={} pipelineChanges={}",considered,rejectedLevel,rejectedCoverage,rejectedBehind,rejectedScreen,rejectedFrustum,drawn,drawCalls,pipelineChanges);
        for(var w:worst) if(w.score>0) {
            log.info("FarAway slow frame windowFrame={} intervalMs={} levelCpuMs={} outsideLevelMs={} levelAllocatedBytes={} activeWorkers={} uploadQueue={} buildQueue={} inFlight={} uploads={} uploadBytes={} stages=[{}]",w.frame,w.interval/1e6,w.cpu/1e6,Math.max(0,w.interval-w.cpu)/1e6,w.allocated,w.active,w.queue,w.buildQueue,w.inFlight,w.uploads,w.uploadBytes,new StageDetails(w.stages.clone()));
            w.score=0;
        }
        long threadAllocated=allocated();
        log.info("FarAway JVM profile renderThreadAllocatedBytes={} renderThreadAllocatedBytesPerSec={} gcEvents={} reportsDropped={}",allocationSupported?Math.max(0,threadAllocated-renderThreadAllocationBaseline):-1,allocationSupported?(long)(Math.max(0,threadAllocated-renderThreadAllocationBaseline)/seconds):-1,gcEvents.drain(),ReportLogger.DROPPED.get());
        renderThreadAllocationBaseline=threadAllocated;
        intervals.clear(); levelCpu.clear(); for(var stat:cpu) stat.clear(); for(var stat:gpu) stat.clear();
        frames=over16=over33=allocatedBytes=uploads=uploadBytes=queueMax=queueBytesMax=activeSum=activeMax=enabledFrames=generatingFrames=0;
        considered=rejectedLevel=rejectedCoverage=rejectedBehind=rejectedScreen=rejectedFrustum=drawn=drawCalls=pipelineChanges=gpuSkipped=gpuInvalid=buildQueueMax=inFlightMax=0;
        windowStart=now; gcCount=collections; gcMs=collectionMs;
        log.info("FarAway profiler snapshotCpuMs={}",(System.nanoTime()-snapshotStart)/1e6);
        log.submit();
    }
    public void reset() {
        inside=false; start=previousEnd=windowStart=0; gcEvents.stop();
        intervals.clear(); levelCpu.clear(); for(var stat:cpu) stat.clear(); for(var stat:gpu) stat.clear();
        frames=over16=over33=allocatedBytes=uploads=uploadBytes=queueMax=queueBytesMax=activeSum=activeMax=enabledFrames=generatingFrames=0;
        considered=rejectedLevel=rejectedCoverage=rejectedBehind=rejectedScreen=rejectedFrustum=drawn=drawCalls=pipelineChanges=gpuSkipped=gpuInvalid=buildQueueMax=inFlightMax=0;
        workerBaseline.clear(); for(var w:worst) w.score=0;
    }
    private record StageDetails(long[] values) {
        @Override public String toString() {
            var text=new StringBuilder();
            for(int i=0;i<STAGES.length;i++) if(values[i]>0) text.append(STAGES[i]).append('=').append(String.format(java.util.Locale.ROOT,"%.3fms ",values[i]/1e6));
            return text.toString();
        }
    }
    private static final class ReportLogger {
        static final java.util.concurrent.atomic.AtomicLong DROPPED=new java.util.concurrent.atomic.AtomicLong();
        private static final java.util.concurrent.ThreadPoolExecutor WRITER=new java.util.concurrent.ThreadPoolExecutor(1,1,0,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.ArrayBlockingQueue<>(1),r -> {
            var thread=new Thread(r,"FarAway profile log"); thread.setDaemon(true); return thread;
        },(r,executor) -> DROPPED.incrementAndGet());
        private final java.util.ArrayList<Line> lines=new java.util.ArrayList<>(32);
        void info(String format,Object... args) { lines.add(new Line(format,args)); }
        void submit() { WRITER.execute(() -> { for(var line:lines) FarAwayClient.LOGGER.info(line.format(),line.args()); }); }
        private record Line(String format,Object[] args) {}
    }
    private static final class Worst { long score,interval,cpu,allocated,frame,uploads,uploadBytes; int active,queue,buildQueue,inFlight; final long[] stages=new long[STAGES.length]; }

    /** Timestamp one frame in eight; poll old queries without blocking or reusing pending slots. */
    public static final class GpuPassProfile {
        private GpuQueryPool pool;
        private final boolean[] pending=new boolean[8],transparentWater=new boolean[8];
        private final long[] issued=new long[8],values=new long[8],epochs=new long[8];
        private long frame;
        private int active=-1;
        private final boolean[] written=new boolean[8];
        private boolean unavailable;
        public void begin(RenderPass pass) {
            active=-1; frame++;
            if(!Diagnostics.enabled()){if(pool!=null)reset();return;}
            if(unavailable) return;
            try {
                if(pool==null) {
                    pool=RenderSystem.getDevice().createTimestampQueryPool(64);
                    FarAwayClient.LOGGER.info("FarAway GPU profiling enabled: timestamp sampling=1/8, slots=8, readback=nonblocking");
                }
                for(int slot=0;slot<8;slot++) if(pending[slot] && frame-issued[slot]>=4) {
                    // A ready last timestamp does not imply all results are visible on every backend.
                    var last=pool.getValue(slot*8+7); if(last.isEmpty()) continue;
                    values[7]=last.getAsLong(); boolean ready=true;
                    for(int i=0;i<7;i++) {
                        var value=pool.getValue(slot*8+i);
                        if(value.isEmpty()) { ready=false; break; }
                        values[i]=value.getAsLong();
                    }
                    if(!ready) continue;
                    if(epochs[slot]!=Diagnostics.epoch()){pending[slot]=false;continue;}
                    for(int i=0;i<4;i++) if(Boolean.getBoolean("faraway.verboseFrameProfile"))RenderProfile.INSTANCE.gpu(i,values[i*2+1]-values[i*2]);
                    Diagnostics.record(Diagnostics.Metric.OPAQUE,values[1]-values[0]);
                    if(transparentWater[slot])Diagnostics.record(Diagnostics.Metric.TRANSPARENT_WATER,values[5]-values[4]);
                    pending[slot]=false;
                }

                for(int slot=0;slot<8;slot++) if(!pending[slot]) { active=slot;epochs[slot]=Diagnostics.epoch();transparentWater[slot]=false;java.util.Arrays.fill(written,false); return; }
                RenderProfile.INSTANCE.skippedGpu();
            } catch(RuntimeException failure) { disable(failure); }
        }
        public void point(RenderPass pass,int index) {
            if(active<0) return;
            try { if(!written[index]) { pass.writeTimestamp(pool,active*8+index); written[index]=true; } }
            catch(RuntimeException failure) { disable(failure); }
        }
        public void markTransparentWater(){if(active>=0)transparentWater[active]=true;}
        public void startStage(RenderPass pass,int stage) { point(pass,stage*2); }
        public void endStage(RenderPass pass,int stage) { startStage(pass,stage); point(pass,stage*2+1); }
        public void end(RenderPass pass) {
            for(int i=0;i<8;i++) point(pass,i);
            if(active>=0) { pending[active]=true; issued[active]=frame; active=-1; }
        }
        private void disable(RuntimeException failure) {
            unavailable=true; active=-1;
            FarAwayClient.LOGGER.warn("FarAway GPU timestamps unavailable; CPU profiling remains active",failure);
            release();
        }
        private void release() { var old=pool; pool=null; if(old!=null) dev.faraway.k7q4m9.render.GpuRetirement.defer(old::close); }
        public void reset() { release(); java.util.Arrays.fill(pending,false); active=-1; frame=0; unavailable=false; }
    }

    /** Asynchronous collector notifications, bounded event history, no JFR recording required. */
    private static final class GcEventProfile {
        private final java.util.ArrayList<Event> events=new java.util.ArrayList<>(16);
        private boolean active,registered;
        private long count,totalMs,maxMs,dropped;
        synchronized void start() {
            active=true;
            if(registered) return;
            registered=true;
            for(var bean:ManagementFactory.getGarbageCollectorMXBeans()) if(bean instanceof NotificationEmitter emitter) {
                try {
                    emitter.addNotificationListener((notification,handback) -> {
                        if(!dev.faraway.k7q4m9.client.LodSettings.active())return;
                        if(!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) return;
                        var info=GarbageCollectionNotificationInfo.from((javax.management.openmbean.CompositeData)notification.getUserData());
                        var gc=info.getGcInfo();
                        synchronized(this) {
                            if(!active) return;
                            count++; totalMs+=gc.getDuration(); maxMs=Math.max(maxMs,gc.getDuration());
                            var event=new Event(info.getGcName(),info.getGcAction(),info.getGcCause(),gc.getStartTime(),gc.getDuration());
                            if(events.size()<16) events.add(event);
                            else { dropped++; int smallest=0; for(int i=1;i<events.size();i++) if(events.get(i).durationMs()<events.get(smallest).durationMs()) smallest=i; if(event.durationMs()>events.get(smallest).durationMs()) events.set(smallest,event); }
                        }
                    },null,null);
                } catch(RuntimeException failure) {
                    dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("FarAway GC event notifications unavailable for {}",bean.getName(),failure);
                }
            }
        }
        synchronized Snapshot drain() {
            var snapshot=new Snapshot(count,totalMs,maxMs,dropped,java.util.List.copyOf(events));
            count=totalMs=maxMs=dropped=0; events.clear(); return snapshot;
        }
        synchronized void stop() { active=false; drain(); }
        record Event(String collector,String action,String cause,long startUptimeMs,long durationMs) {}
        record Snapshot(long count,long totalMs,long maxMs,long omitted,java.util.List<Event> events) {}
    }

    /** Bounded render-thread samples. Mean/max cover the whole window; percentiles cover retained samples. */
    static final class TimingWindow {
        private final long[] samples;
        private int cursor,size;
        private long count,sum,max;
        public TimingWindow(int capacity) { if(capacity<1) throw new IllegalArgumentException("capacity"); samples=new long[capacity]; }
        public void add(long ns) { ns=Math.max(0,ns); if(size==samples.length)sum-=samples[cursor];samples[cursor]=ns; cursor=(cursor+1)%samples.length; size=Math.min(size+1,samples.length); count++; sum+=ns; max=Math.max(max,ns); }
        public Summary summary() {
            long[] sorted=Arrays.copyOf(samples,size); Arrays.sort(sorted);
            return new Summary(count,size,size==0?0:(double)sum/size,size==0?0:sorted[size-1],percentile(sorted,.5),percentile(sorted,.95),percentile(sorted,.99),percentile(sorted,.999));
        }
        private static long percentile(long[] a,double p) { return a.length==0?0:a[(int)Math.ceil(a.length*p)-1]; }
        public void clear() { cursor=size=0; count=sum=max=0; }
        public record Summary(long count,int retained,double meanNs,long maxNs,long p50Ns,long p95Ns,long p99Ns,long p999Ns) {
            @Override public String toString() { return milliseconds(); }
            public String milliseconds() { return String.format(java.util.Locale.ROOT,"n=%d retained=%d avg=%.3f p50=%.3f p95=%.3f p99=%.3f p999=%.3f max=%.3fms",count,retained,meanNs/1e6,p50Ns/1e6,p95Ns/1e6,p99Ns/1e6,p999Ns/1e6,maxNs/1e6); }
        }
    }
    /** Render-thread allocation diagnostics; no GPU queries and no per-frame sampling. */
    public static final class PageStats {
        public record Resource(String name,long capacity,long end,long live,long reserved,long largestHole) {
            long holes(){return Math.max(0,end-reserved);}
            long tail(){return Math.max(0,capacity-end);}
            private double percent(long value){return capacity==0?0:value*100.0/capacity;}
            String describe(){return String.format(java.util.Locale.ROOT,"%s{cap=%d live=%.1f%% reserved=%.1f%% holes=%.1f%% tail=%.1f%% largestHole=%d}",name,capacity,percent(live),percent(reserved),percent(holes()),percent(tail()),largestHole);}
        }
        public record Usage(long bytes,int tiles,java.util.List<Resource> resources) {
            public Usage{resources=java.util.List.copyOf(resources);}
        }
        private final String type;
        private long opens,intervalOpens,reduced,budgetFailures,lastOpenAt,growths,growthInterval;
        private String lastGrowth="none";
        private String lastOpen="none";
        public PageStats(String type){this.type=type;}
        public void budgetFailed(){budgetFailures++;}
        public void grew(String buffer,int oldCapacity,int capacity,long bytes){growths++;growthInterval++;lastGrowth=buffer+":"+oldCapacity+"->"+capacity+" copiedBytes="+bytes;}
        public void opened(long[] request,java.util.List<Usage> previous,Usage allocation,boolean budgetReduced) {
            opens++;intervalOpens++;lastOpenAt=System.nanoTime();if(budgetReduced)reduced++;
            int n=request.length,fragmented=0;long[] blocked=new long[n],free=new long[n];
            for(var page:previous) {
                boolean fitsTotal=true;
                for(int i=0;i<n;i++) {
                    var r=page.resources().get(i);
                    if(request[i]>r.tail())blocked[i]++;
                    long available=r.tail()+r.holes();free[i]+=available;
                    fitsTotal&=request[i]<=available;
                }
                if(fitsTotal)fragmented++;
            }
            boolean distributed=!previous.isEmpty();for(int i=0;i<n;i++)distributed&=request[i]<=free[i];
            var reason=new StringBuilder("previousPages=").append(previous.size()).append(" request=[");
            for(int i=0;i<n;i++){if(i>0)reason.append(' ');reason.append(allocation.resources().get(i).name()).append('=').append(request[i]);}
            reason.append("] tailBlockedPages=[");
            for(int i=0;i<n;i++){if(i>0)reason.append(' ');reason.append(allocation.resources().get(i).name()).append('=').append(blocked[i]);}
            reason.append("] fragmentedPages=").append(fragmented).append(" distributedFree=").append(distributed)
                .append(" budgetReduced=").append(budgetReduced).append(" allocated=[");
            for(var r:allocation.resources())reason.append(r.name()).append('=').append(r.capacity()).append(' ');
            lastOpen=reason.append(']').toString();
        }
        public String report(java.util.List<Usage> pages) {
            long bytes=0;int tiles=0;for(var p:pages){bytes+=p.bytes();tiles+=p.tiles();}
            var out=new StringBuilder(String.format(java.util.Locale.ROOT,"type=%s pages=%d tiles=%d pageMiB=%.2f opensTotal=%d opensInterval=%d budgetReducedInterval=%d budgetFailuresInterval=%d lastOpenAgeS=%.1f lastOpen={%s} totals=[",type,pages.size(),tiles,bytes/1048576.0,opens,intervalOpens,reduced,budgetFailures,lastOpenAt==0?0:(System.nanoTime()-lastOpenAt)/1e9,lastOpen));
            if(!pages.isEmpty())for(int i=0;i<pages.getFirst().resources().size();i++) {
                long capacity=0,end=0,live=0,reserved=0,largest=0;
                for(var p:pages){var r=p.resources().get(i);capacity+=r.capacity();end+=r.end();live+=r.live();reserved+=r.reserved();largest=Math.max(largest,r.largestHole());}
                out.append(new Resource(pages.getFirst().resources().get(i).name(),capacity,end,live,reserved,largest).describe());
            }
            out.append("] growthsTotal=").append(growths).append(" growthsInterval=").append(growthInterval).append(" lastGrowth={").append(lastGrowth).append("} occupancy=[");
            for(int i=0;i<Math.min(8,pages.size());i++){if(i>0)out.append("; ");out.append('p').append(i).append(':');for(var r:pages.get(i).resources())out.append(r.describe());}
            if(pages.size()>8)out.append("; +").append(pages.size()-8).append(" pages");
            intervalOpens=reduced=budgetFailures=growthInterval=0;return out.append(']').toString();
        }
    }

}
