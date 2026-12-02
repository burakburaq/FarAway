package dev.faraway.k7q4m9.world;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import net.minecraft.world.level.levelgen.densityfunction.*;
import dev.faraway.k7q4m9.client.LodSettings;

/** Session-owned density jobs. Workers relinquish execution instead of waiting for GL. */
final class WorldgenExecution implements AutoCloseable {
    private static final long BUDGET=16*1024*1024;
    private final BooleanSupplier stopped;
    private final boolean enabled;
    private final LinkedHashMap<DensityVolume,Pending> jobs=new LinkedHashMap<>(32,.75f,true);
    private final LongAdder cpu=new LongAdder(),gpu=new LongAdder(),reused=new LongAdder();
    private final CompletableFuture<Void> verified=new CompletableFuture<>();
    private volatile boolean closed,disabled;
    private WorldgenProgram program;
    private int validating,validated;
    private long bytes,epoch,referenceNs,gpuNs;
    private record Reference(float[] values,long nanos) {}
    private static final class Pending {
        final CompletableFuture<GpuWorldgen.Result> result;
        final CompletableFuture<Reference> reference=new CompletableFuture<>();
        final CompletableFuture<Void> ready;
        final boolean calibrate;
        final long epoch;
        final CompletableFuture<Boolean> accepted=new CompletableFuture<>();
        Pending(CompletableFuture<GpuWorldgen.Result> result,boolean calibrate,long epoch,CompletableFuture<Void> verified){
            this.result=result;this.calibrate=calibrate;this.epoch=epoch;
            if(!calibrate)reference.complete(null);
            ready=calibrate?accepted.thenApply(ok->null):CompletableFuture.allOf(result,verified,accepted);
        }
    }
    WorldgenExecution(BooleanSupplier stopped,boolean enabled){this.stopped=stopped;this.enabled=enabled;}
    ScopedDensityBuffer sample(DensitySampler.Bound density,DensityVolume volume) {
        check();
        if(!enabled||disabled||!CachePause.allowed()||volume.size()<128||volume.size()>32768||LodSettings.get().generation().backend()==LodSettings.GenerationBackend.CPU||GpuWorldgen.unavailable())return cpu(density,volume);
        Pending pending=null;boolean created=false;
        synchronized(this) {
            if(closed)throw new CancellationException();
            if(!disabled) {
                if(program==null)try{program=new WorldgenProgram(density);}catch(RuntimeException|StackOverflowError unsupported){disable(unsupported.getMessage());}
                if(!disabled&&GpuWorldgen.rejected(program))disable("GPU compiler rejected this graph");
                if(!disabled) {
                    pending=jobs.get(volume);
                    if(pending==null) {
                        trim();
                        if(jobs.size()<32&&bytes+(long)volume.size()*8<=BUDGET) {
                            var result=GpuWorldgen.submit(program,volume);
                            if(result!=null){pending=new Pending(result,validating<3,epoch,verified);if(pending.calibrate)validating++;jobs.put(volume,pending);bytes+=(long)volume.size()*8;created=true;}
                        }
                    }else {reused.increment();GpuWorldgen.promote(pending.result,CachePause.priority());}
                }
            }
        }
        if(pending==null)return cpu(density,volume);
        if(created){var task=pending;CompletableFuture.allOf(task.result,task.reference).thenRunAsync(()->validate(task));}
        // No worldgen calculation or GPU wait runs under the cache lock.
        if(created&&pending.calibrate) {
            long start=System.nanoTime();
            try(var values=density.sampleVolume(volume)){pending.reference.complete(new Reference(copy(values),System.nanoTime()-start));}
            catch(Throwable failed){pending.reference.complete(null);pending.result.complete(null);synchronized(this){disable("CPU reference could not be evaluated");}throw failed;}
        }
        CachePause.waitFor(pending.ready);
        check();if(pending.epoch!=epoch)throw new CancellationException();
        var result=pending.result.getNow(null);
        if(result==null){synchronized(this){if(!disabled)disable("GPU program rejected, timed out or unavailable");}return cpu(density,volume);}
        if(disabled)return cpu(density,volume);
        float[] values=result.values();
        if(!pending.accepted.getNow(false))return cpu(density,volume);
        var output=density.context().acquireBuffer(volume);for(int i=0;i<values.length;i++)output.set(i,values[i]);gpu.increment();return output;
    }
    /** Validation is independent of the requesting tile: cancellation must not strand calibration. */
    private void validate(Pending pending){
        var result=pending.result.getNow(null);var reference=pending.reference.getNow(null);
        boolean finite=result!=null;
        if(result!=null)for(float value:result.values())if(!Float.isFinite(value)){finite=false;break;}
        boolean exact=!pending.calibrate||(reference!=null&&result!=null&&equal(reference.values,result.values()));
        synchronized(this){
            if(closed||disabled||pending.epoch!=epoch){pending.accepted.complete(false);return;}
            if(!finite||!exact){disable(!finite?"GPU result rejected or non-finite":"Density self-test differs from CPU");pending.accepted.complete(false);return;}
            if(pending.calibrate){
                validated++;referenceNs+=reference.nanos;gpuNs+=result.gpuNs();
                if(validated==3){
                    if(LodSettings.get().generation().backend()==LodSettings.GenerationBackend.AUTO&&gpuNs>referenceNs*1.25)disable("GPU density is slower than CPU reference");
                    else{verified.complete(null);dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("GPU density self-test passed: 3 exact volumes, CPU={}ms GPU={}ms",referenceNs/1e6,gpuNs/1e6);}
                }
            }
            pending.accepted.complete(!disabled);
        }
    }
    private void check(){if(closed||stopped.getAsBoolean()||Thread.currentThread().isInterrupted())throw new CancellationException();}
    private ScopedDensityBuffer cpu(DensitySampler.Bound density,DensityVolume volume){check();cpu.increment();return density.sampleVolume(volume);}
    private void disable(String why){disabled=true;dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("Worldgen CPU fallback: {}",why);verified.complete(null);for(var p:jobs.values()){p.accepted.complete(false);p.reference.complete(null);p.result.complete(null);}jobs.clear();bytes=0;}
    private void trim(){var iterator=jobs.entrySet().iterator();while((jobs.size()>24||bytes>BUDGET/2)&&iterator.hasNext()){var entry=iterator.next();if(entry.getValue().accepted.isDone()&&entry.getValue().ready.isDone()){bytes-=(long)entry.getKey().size()*8;iterator.remove();}}}
    private static float[] copy(DensityBuffer buffer){float[] data=new float[buffer.size()];for(int i=0;i<data.length;i++)data[i]=buffer.get(i);return data;}
    private static boolean equal(float[] a,float[] b){if(a.length!=b.length)return false;for(int i=0;i<a.length;i++)if(Float.floatToIntBits(a[i])!=Float.floatToIntBits(b[i]))return false;return true;}
    synchronized String status(){return "density{cpu="+cpu.sum()+", gpu="+gpu.sum()+", reuse="+reused.sum()+", validated="+validated+", disabled="+disabled+", jobs="+jobs.size()+"}";}
    @Override public synchronized void close(){closed=true;epoch++;verified.complete(null);for(var p:jobs.values()){p.accepted.complete(false);p.reference.complete(null);p.result.complete(null);}jobs.clear();bytes=0;GpuWorldgen.retire(program);program=null;}
}
