package dev.faraway.k7q4m9.world;

import java.util.*;
import java.util.concurrent.*;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL43C.*;
import static org.lwjgl.opengl.ARBParallelShaderCompile.*;

/** Render-thread executor. Neither compilation, fence polling nor consumers wait for the GPU. */
public final class GpuWorldgen {
    record Result(float[] values,long gpuNs) {}
    private static final class Job {
        final WorldgenProgram program;final DensityVolume volume;final CompletableFuture<Result> result;volatile int priority=CachePause.priority();
        Job(WorldgenProgram program,DensityVolume volume,CompletableFuture<Result> result){this.program=program;this.volume=volume;this.result=result;}
    }
    private record Kernel(int program,int permutations) {}
    private static final class Building {
        final WorldgenProgram source;final int shader;final long started=System.nanoTime();
        int linked;boolean abandoned;
        Building(WorldgenProgram source){this.source=source;shader=glCreateShader(GL_COMPUTE_SHADER);}
        void close(){glDeleteShader(shader);if(linked!=0)glDeleteProgram(linked);}
    }
    private static final class Slot {
        final int output=glGenBuffers(),lattice=glGenBuffers(),begin=glGenQueries(),end=glGenQueries();
        long outputCapacity,latticeCapacity,fence;
        Job job;
        void close(){if(fence!=0)glDeleteSync(fence);glDeleteBuffers(output);glDeleteBuffers(lattice);glDeleteQueries(begin);glDeleteQueries(end);}
    }
    private static final ArrayBlockingQueue<Job> queue=new ArrayBlockingQueue<>(16);
    private static final ArrayBlockingQueue<WorldgenProgram> warmup=new ArrayBlockingQueue<>(8);
    private static final ConcurrentHashMap<String,Integer> states=new ConcurrentHashMap<>();
    private static final HashMap<String,Kernel> kernels=new HashMap<>();
    private static final ArrayList<Slot> slots=new ArrayList<>(2);
    private static Building building;
    private static volatile boolean unsupported;
    private static boolean capabilitiesChecked,parallelCompile;
    private static int compilerThreadsBefore;
    private static boolean compilerThreadsChanged;
    private GpuWorldgen() {}
    public static boolean unavailable(){return unsupported;}
    private static synchronized boolean ready(WorldgenProgram program){
        if(unsupported)return false;
        var state=states.get(program.key);
        if(state==null&&states.size()<8){states.put(program.key,0);if(!warmup.offer(program))states.remove(program.key);}
        return state!=null&&state==1;
    }
    static boolean rejected(WorldgenProgram program){return unsupported||states.getOrDefault(program.key,0)<0;}
    static CompletableFuture<Result> submit(WorldgenProgram program,DensityVolume volume) {
        if(volume.size()>32768||!ready(program))return null;
        var result=new CompletableFuture<Result>();
        if(!queue.offer(new Job(program,volume,result)))return null;
        return result.completeOnTimeout(null,10,TimeUnit.SECONDS);
    }
    static void promote(CompletableFuture<Result> result,int priority){for(var job:queue)if(job.result==result)job.priority=Math.min(job.priority,priority);}
    static void retire(WorldgenProgram p){if(p!=null)for(var job:queue)if(job.program==p&&queue.remove(job))job.result.complete(null);}
    public static void close() {
        warmup.clear();states.clear();
        Job job;while((job=queue.poll())!=null)job.result.complete(null);
        for(var slot:slots){if(slot.job!=null)slot.job.result.complete(null);slot.close();}slots.clear();
        if(building!=null){boolean ready=!parallelCompile||(building.linked==0?glGetShaderi(building.shader,GL_COMPLETION_STATUS_ARB):glGetProgrami(building.linked,GL_COMPLETION_STATUS_ARB))!=0;building.close();building=null;if(ready)restoreCompilerThreads();}else restoreCompilerThreads();
        for(var kernel:kernels.values()){glDeleteProgram(kernel.program);glDeleteBuffers(kernel.permutations);}kernels.clear();
        unsupported=false;capabilitiesChecked=false;
    }
    public static void pump() {
        if(unsupported)return;
        boolean busy=false;for(var slot:slots)if(slot.job!=null){busy=true;break;}
        if(queue.isEmpty()&&warmup.isEmpty()&&building==null&&!busy)return;
        try {
            if(!capabilitiesChecked){
                var caps=GL.getCapabilities();
                if((!caps.OpenGL43&&!(caps.GL_ARB_compute_shader&&caps.GL_ARB_shader_storage_buffer_object&&caps.GL_ARB_shading_language_420pack))||!(caps.OpenGL40||caps.GL_ARB_gpu_shader_fp64)||glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE)<4*1024*1024L)throw new IllegalStateException("Compute/SSBO/FP64 limits are insufficient");
                parallelCompile=caps.GL_ARB_parallel_shader_compile;capabilitiesChecked=true;
            }
        }catch(Throwable failure){unsupported=true;Job job;while((job=queue.poll())!=null)job.result.complete(null);dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("Worldgen CPU fallback: {}",failure.toString());return;}
        int oldProgram=glGetInteger(GL_CURRENT_PROGRAM),oldBuffer=glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        long[] oldStarts=new long[3],oldSizes=new long[3];int[] oldBindings=new int[3];
        for(int i=0;i<3;i++){oldBindings[i]=glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING,i);oldStarts[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START,i);oldSizes[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE,i);}
        try {

            for(var slot:slots) {
                if(slot.job==null)continue;
                int complete=glClientWaitSync(slot.fence,0,0);
                if(complete==GL_WAIT_FAILED)throw new IllegalStateException("Worldgen fence failed");
                if(complete!=GL_ALREADY_SIGNALED&&complete!=GL_CONDITION_SATISFIED)continue;
                if(glGetQueryObjecti(slot.end,GL_QUERY_RESULT_AVAILABLE)==0)continue;
                try {
                    if(!slot.job.result.isDone()) {
                        float[] data=new float[slot.job.volume.size()];
                        glBindBuffer(GL_SHADER_STORAGE_BUFFER,slot.output);glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,0,data);
                        long ns=glGetQueryObjecti64(slot.end,GL_QUERY_RESULT)-glGetQueryObjecti64(slot.begin,GL_QUERY_RESULT);
                        slot.job.result.complete(new Result(data,ns));
                    }
                }finally{glDeleteSync(slot.fence);slot.fence=0;slot.job=null;}
            }
            prepareKernel();
            // One bounded batch per frame; two reusable in-flight slots.
            Slot free=null;for(var slot:slots)if(slot.job==null){free=slot;break;}
            if(free==null&&slots.size()<2){free=new Slot();slots.add(free);}if(free==null)return;
            Job job=null;for(var candidate:queue){if(candidate.result.isDone()){queue.remove(candidate);continue;}if(job==null||candidate.priority<job.priority)job=candidate;}if(job==null||!queue.remove(job))return;
            Kernel kernel=kernels.get(job.program.key);if(kernel==null){job.result.complete(null);return;}
            try{dispatch(free,job,kernel);}catch(Throwable failure){job.result.complete(null);throw failure;}
        }catch(Throwable failure) {
            unsupported=true;Job job;while((job=queue.poll())!=null)job.result.complete(null);
            for(var slot:slots)if(slot.job!=null)slot.job.result.complete(null);
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("GPU worldgen unavailable; CPU fallback",failure);
        }finally {
            for(int i=0;i<3;i++)if(oldBindings[i]!=0&&oldSizes[i]>0)glBindBufferRange(GL_SHADER_STORAGE_BUFFER,i,oldBindings[i],oldStarts[i],oldSizes[i]);else glBindBufferBase(GL_SHADER_STORAGE_BUFFER,i,oldBindings[i]);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER,oldBuffer);glUseProgram(oldProgram);
        }
    }
    private static void prepareKernel() {
        if(building==null){
            var source=warmup.poll();if(source==null)return;
            if(!parallelCompile&&source.source.length()>16000){states.put(source.key,-1);return;}
            building=new Building(source);
            if(parallelCompile&&!compilerThreadsChanged){compilerThreadsBefore=glGetInteger(GL_MAX_SHADER_COMPILER_THREADS_ARB);glMaxShaderCompilerThreadsARB(1);compilerThreadsChanged=true;}
            glShaderSource(building.shader,source.source);glCompileShader(building.shader);
        }
        var b=building;
        try {
            if(b.abandoned){if(parallelCompile&&(b.linked==0?glGetShaderi(b.shader,GL_COMPLETION_STATUS_ARB):glGetProgrami(b.linked,GL_COMPLETION_STATUS_ARB))==0)return;b.close();building=null;restoreCompilerThreads();return;}
            if(System.nanoTime()-b.started>60_000_000_000L){b.abandoned=true;states.put(b.source.key,-1);dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("GPU shader preparation timed out; CPU continues");return;}
            if(b.linked==0){
                if(parallelCompile&&glGetShaderi(b.shader,GL_COMPLETION_STATUS_ARB)==0)return;
                if(glGetShaderi(b.shader,GL_COMPILE_STATUS)==0)throw new IllegalStateException(glGetShaderInfoLog(b.shader));
                b.linked=glCreateProgram();glAttachShader(b.linked,b.shader);
                glLinkProgram(b.linked);
            }
            if(parallelCompile&&glGetProgrami(b.linked,GL_COMPLETION_STATUS_ARB)==0)return;
            if(glGetProgrami(b.linked,GL_LINK_STATUS)==0)throw new IllegalStateException(glGetProgramInfoLog(b.linked));
            int perms=glGenBuffers();glBindBuffer(GL_SHADER_STORAGE_BUFFER,perms);glBufferData(GL_SHADER_STORAGE_BUFFER,b.source.permutations.length==0?new int[1]:b.source.permutations,GL_STATIC_DRAW);
            kernels.put(b.source.key,new Kernel(b.linked,perms));b.linked=0;states.put(b.source.key,1);
            dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("GPU density program ready: {} nodes, {} interpolation stages, {} Perlin tables",b.source.nodes,b.source.stages.size(),b.source.noiseCount);
            b.close();building=null;
            restoreCompilerThreads();
        }catch(Throwable failure){states.put(b.source.key,-1);b.close();building=null;restoreCompilerThreads();dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("GPU density program rejected; CPU fallback: {}",failure.toString());}
    }
    private static void restoreCompilerThreads(){if(compilerThreadsChanged){glMaxShaderCompilerThreadsARB(compilerThreadsBefore);compilerThreadsChanged=false;}}
    private static void dispatch(Slot slot,Job job,Kernel kernel) {
        var v=job.volume;var p=job.program;glUseProgram(kernel.program);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER,slot.output);
        long bytes=(long)v.size()*4;
        if(bytes>slot.outputCapacity){slot.outputCapacity=round(bytes);glBufferData(GL_SHADER_STORAGE_BUFFER,slot.outputCapacity,GL_STREAM_READ);if(glGetBufferParameteri64(GL_SHADER_STORAGE_BUFFER,GL_BUFFER_SIZE)!=slot.outputCapacity)throw new IllegalStateException("Worldgen output allocation failed");}
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,slot.output);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,kernel.permutations);
        set(kernel,"Origin",v.minBlockX(),v.minBlockY(),v.minBlockZ());set(kernel,"Size",v.sizeX(),v.sizeY(),v.sizeZ());set(kernel,"Step",v.stepBlockX(),v.stepBlockY(),v.stepBlockZ());
        glQueryCounter(slot.begin,GL_TIMESTAMP);
        DensityVolume[] volumes=new DensityVolume[p.stages.size()];int[] offsets=new int[volumes.length];long points=0;
        for(int i=0;i<volumes.length;i++) {
            var stage=p.stages.get(i);var parent=stage.parent<0?v:volumes[stage.parent];int cx=stage.x,cy=stage.y;
            boolean direct=(parent.stepBlockX()==cx||parent.sizeX()==1)&&(parent.stepBlockY()==cy||parent.sizeY()==1)&&(parent.stepBlockZ()==cx||parent.sizeZ()==1)
                && Math.floorMod(parent.minBlockX(),cx)==0 && Math.floorMod(parent.minBlockY(),cy)==0 && Math.floorMod(parent.minBlockZ(),cx)==0;
            int lx=Math.floorDiv(parent.minBlockX(),cx)*cx,ly=Math.floorDiv(parent.minBlockY(),cy)*cy,lz=Math.floorDiv(parent.minBlockZ(),cx)*cx;
            int mx=direct?parent.maxBlockX():parent.minBlockX()+parent.sizeX()*parent.stepBlockX()-1;
            int my=direct?parent.maxBlockY():parent.minBlockY()+parent.sizeY()*parent.stepBlockY()-1;
            int mz=direct?parent.maxBlockZ():parent.minBlockZ()+parent.sizeZ()*parent.stepBlockZ()-1;
            int sx=Math.ceilDiv(mx-lx,cx)+1,sy=Math.ceilDiv(my-ly,cy)+1,sz=Math.ceilDiv(mz-lz,cx)+1;
            volumes[i]=new DensityVolume(sx,sy,sz,lx,ly,lz,cx,cy,cx);offsets[i]=(int)points;points+=volumes[i].size();
            if(points>131072)throw new IllegalStateException("Worldgen lattice budget exceeded");
            set(kernel,"LatticeOrigin["+i+"]",lx,ly,lz);set(kernel,"LatticeSize["+i+"]",sx,sy,sz);set(kernel,"Cell["+i+"]",cx,cy,cx);
            set(kernel,"ParentOrigin["+i+"]",parent.minBlockX(),parent.minBlockY(),parent.minBlockZ());
            glUniform1i(glGetUniformLocation(kernel.program,"DirectGrid["+i+"]"),direct?1:0);glUniform1i(glGetUniformLocation(kernel.program,"LatticeOffset["+i+"]"),offsets[i]);
        }
        glBindBuffer(GL_SHADER_STORAGE_BUFFER,slot.lattice);
        if(Math.max(4,points*4)>slot.latticeCapacity){slot.latticeCapacity=round(Math.max(4,points*4));glBufferData(GL_SHADER_STORAGE_BUFFER,slot.latticeCapacity,GL_DYNAMIC_COPY);}
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,2,slot.lattice);
        for(int i=volumes.length-1;i>=0;i--){glUniform1i(glGetUniformLocation(kernel.program,"Pass"),i);glDispatchCompute(Math.ceilDiv(volumes[i].size(),64),1,1);glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);}
        glUniform1i(glGetUniformLocation(kernel.program,"Pass"),-1);glDispatchCompute(Math.ceilDiv(v.size(),64),1,1);
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);glQueryCounter(slot.end,GL_TIMESTAMP);
        int error=glGetError();if(error!=GL_NO_ERROR)throw new IllegalStateException("Worldgen dispatch GL error "+error);slot.fence=glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE,0);slot.job=job;
    }
    private static long round(long bytes){return Math.ceilDiv(bytes,65536)*65536;}
    private static void set(Kernel k,String name,int x,int y,int z){glUniform3i(glGetUniformLocation(k.program,name),x,y,z);}
}
