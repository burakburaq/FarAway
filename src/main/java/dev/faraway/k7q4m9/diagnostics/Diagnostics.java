package dev.faraway.k7q4m9.diagnostics;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.lwjgl.opengl.GL33C.*;

/** Bounded producers, one statistics/HUD worker, immutable latest-value publication. */
public final class Diagnostics {
    public enum Domain { FRAME, TASK, GPU }
    public enum Metric {
        PREPARATION("Frame preparation",Domain.FRAME), CPU_RENDER("CPU render time",Domain.FRAME),
        GPU_RENDER("GPU render time",Domain.FRAME), SUBMISSION("Draw submission time",Domain.FRAME), FRAME_TIME("Total frame time",Domain.FRAME),
        UPLOAD("GPU upload submission (CPU)",Domain.TASK), GPU_UPLOAD("GPU upload transfer",Domain.TASK),
        SCHEDULER("Scheduler",Domain.TASK), MESH("Mesh generation",Domain.TASK), READBACK("Hi-Z readback (CPU)",Domain.TASK),
        PYRAMID("Hi-Z depth pyramid",Domain.GPU), OCCLUSION("Occlusion culling",Domain.GPU),
        COMPACTION("Draw command compaction",Domain.GPU), COMMAND_READBACK("Command statistics readback (CPU)",Domain.TASK),
        COMMANDS("Backface / draw commands",Domain.GPU), OPAQUE("Opaque rendering + commands",Domain.GPU),
        TRANSPARENT_WATER("Transparent water + commands",Domain.GPU),
        FRUSTUM("Frustum selection (CPU)",Domain.TASK);
        public final String label;public final Domain domain;
        Metric(String label,Domain domain){this.label=label;this.domain=domain;}
    }
    public record Summary(int count,double average,long p95,long p99,long p999) {
        public String text(){return count==0?"N/A":String.format(Locale.ROOT,"%.3f / %.3f / %.3f / %.3f ms (n=%d)",average/1e6,p95/1e6,p99/1e6,p999/1e6,count);}
    }
    public record Snapshot(long epoch,long created,List<Summary> values,List<String> lines) {
        static final Snapshot EMPTY=new Snapshot(0,0,List.of(),List.of());
        public Summary get(Metric metric){return values.isEmpty()?new Summary(0,0,0,0,0):values.get(metric.ordinal());}
    }
    /** A writer never waits for the statistics worker. Stamps reject torn/overwritten slots. */
    public static final class Window {
        private final AtomicLong cursor=new AtomicLong();
        private final AtomicLongArray values=new AtomicLongArray(1000),stamps=new AtomicLongArray(1000);
        public void add(long ns){if(ns<0)return;long ticket=cursor.incrementAndGet();int at=(int)((ticket-1)%1000);long old=stamps.get(at);if(old<0||old>=ticket||!stamps.compareAndSet(at,old,-ticket))return;values.set(at,ns);stamps.set(at,ticket);}
        public Summary summary(){
            long end=cursor.get(),floor=Math.max(1,end-999);long[] copy=new long[1000];int count=0;double sum=0;
            for(int i=0;i<1000;i++){long stamp=stamps.get(i);if(stamp<floor||stamp>end)continue;long value=values.get(i);if(stamp!=stamps.get(i))continue;copy[count++]=value;sum+=value;}
            Arrays.sort(copy,0,count);return new Summary(count,count==0?0:sum/count,percentile(copy,count,.95),percentile(copy,count,.99),percentile(copy,count,.999));
        }
        private static long percentile(long[] values,int count,double p){return count==0?0:values[(int)Math.ceil(count*p)-1];}
    }
    private record State(long epoch,Window[] windows) {}
    private static State fresh(long epoch){var windows=new Window[Metric.values().length];Arrays.setAll(windows,i->new Window());return new State(epoch,windows);}
    private static volatile State state=fresh(1);
    private static volatile boolean enabled=true;
    private static volatile double rate=5;
    private static volatile Snapshot snapshot=Snapshot.EMPTY;
    private static final ScheduledExecutorService WORKER=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"FarAway diagnostics snapshots");t.setDaemon(true);return t;});
    private static final AtomicReference<Runnable> hud=new AtomicReference<>(),preparation=new AtomicReference<>();
    private static long nextLog;
    private static volatile ScheduledFuture<?> scheduled;
    private static boolean configured;
    private Diagnostics(){}
    public static boolean enabled(){return enabled;}
    public static long period(){return (long)(1e9/rate);}
    public static long epoch(){return state.epoch;}
    public static Snapshot snapshot(){return snapshot;}
    public static void record(Metric metric,long ns){if(enabled&&ns>=0)state.windows[metric.ordinal()].add(ns);}
    public static void offerPreparation(Runnable task){if(enabled)preparation.set(task);}
    public static void offerHud(Runnable formatting){if(enabled)hud.set(formatting);}
    public static void configure(boolean active,double hz){
        if(configured&&enabled==active&&rate==hz)return;
        boolean clear=!configured||enabled!=active;configured=true;enabled=active;rate=hz;restart(clear);
        WorldgenProfiler.setEnabled(active&&dev.faraway.k7q4m9.client.LodSettings.get().worldgenProfiling());

    }
    public static void reset(){restart(true);}
    private static void restart(boolean clear){state=clear?fresh(state.epoch+1):new State(state.epoch+1,state.windows);snapshot=Snapshot.EMPTY;hud.set(null);preparation.set(null);var old=scheduled;if(old!=null)old.cancel(false);if(configured&&enabled){long token=epoch();scheduled=WORKER.schedule(()->refresh(token),period(),TimeUnit.NANOSECONDS);}}
    private static void refresh(long token){
        if(!enabled||token!=epoch())return;
        try{
            var prep=preparation.getAndSet(null);if(prep!=null)prep.run();
            var captured=state;var values=new ArrayList<Summary>();var lines=new ArrayList<String>();
            for(var window:captured.windows)values.add(window.summary());
            lines.add("Average / P95 / P99 / P99.9 (last 1000)");
            for(var domain:Domain.values()){
                lines.add("");lines.add(switch(domain){case FRAME->"Per frame";case TASK->"Per task";case GPU->"GPU stages";});
                for(var metric:Metric.values())if(metric.domain==domain){lines.add(metric.label+": "+values.get(metric.ordinal()).text());}
                if(domain==Domain.GPU){lines.add("Frustum culling: CPU task above");lines.add("Hardware backface: included in rendering");}
            }
            if(token==epoch()&&enabled){snapshot=new Snapshot(token,System.nanoTime(),List.copyOf(values),List.copyOf(lines));if(System.nanoTime()>=nextLog){nextLog=System.nanoTime()+10_000_000_000L;dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("FarAway diagnostics {}",snapshot.lines());}var work=hud.getAndSet(null);if(work!=null)work.run();}
        }catch(RuntimeException failure){dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("Diagnostics snapshot failed",failure);}
        finally{if(enabled&&token==epoch())scheduled=WORKER.schedule(()->refresh(token),period(),TimeUnit.NANOSECONDS);}
    }
    /** Render-thread owner. Timestamps can nest; unread slots are never reused. */
    public static final class GpuTimer implements AutoCloseable {
        private final int[] queries=new int[64];private final boolean[] pending=new boolean[32];
        private final long[] epochs=new long[32];private final Metric metric;private int active=-1;
        public GpuTimer(Metric metric){this.metric=metric;}
        public void begin(){
            if(!enabled){if(queries[0]!=0)close();return;}
            for(int i=0;i<32;i++)if(pending[i]&&glGetQueryObjecti(queries[i*2],GL_QUERY_RESULT_AVAILABLE)!=0&&glGetQueryObjecti(queries[i*2+1],GL_QUERY_RESULT_AVAILABLE)!=0){
                long start=glGetQueryObjecti64(queries[i*2],GL_QUERY_RESULT),end=glGetQueryObjecti64(queries[i*2+1],GL_QUERY_RESULT);
                if(epochs[i]==epoch())record(metric,end-start);pending[i]=false;
            }
            if(queries[0]==0)for(int i=0;i<queries.length;i++)queries[i]=glGenQueries();
            for(int i=0;i<32;i++)if(!pending[i]){active=i;epochs[i]=epoch();glQueryCounter(queries[i*2],GL_TIMESTAMP);return;}
        }
        public void end(){if(active>=0){glQueryCounter(queries[active*2+1],GL_TIMESTAMP);pending[active]=true;active=-1;}}
        public void close(){for(int q:queries)if(q!=0)glDeleteQueries(q);Arrays.fill(queries,0);Arrays.fill(pending,false);active=-1;}
    }
}
