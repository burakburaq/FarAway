package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import dev.faraway.k7q4m9.diagnostics.Diagnostics;
import dev.faraway.k7q4m9.lod.ByteBudget;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL46C;
import org.lwjgl.opengl.ARBIndirectParameters;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL43C.*;

/** Stable GPU command compaction, GPU-owned draw counts, and independent asynchronous statistics. */
public final class CommandCompactor implements AutoCloseable {
    public record Stats(long candidates,long live,long submitted,long sampledAt,boolean available){
        public static final Stats EMPTY=new Stats(0,0,0,0,false);
        public double emptyPercent(){return candidates==0?0:100.0*(candidates-live)/candidates;}
    }
    private record Sample(int candidates,int live,boolean compacted,long sampledAt){}
    private static final int PHASES=4,FRAMES=3;
    private static CommandCompactor drawing;
    private final ByteBudget budget;
    private final Diagnostics.GpuTimer timer=new Diagnostics.GpuTimer(Diagnostics.Metric.COMPACTION);
    private GpuBuffer counts,packed,prefix;
    private ByteBudget.Reservation countLease,packedLease;
    private int program,capacity,headerStride,frame,phases,revision;
    private final int[] candidates=new int[PHASES];
    private final boolean[] compacted=new boolean[PHASES];
    private final long[] nextSample=new long[PHASES];
    private final Sample[] samples=new Sample[PHASES];
    private final ArrayList<Job> jobs=new ArrayList<>();
    private long nextPoll,drawCountOffset,drawOffset;
    private int sourceCapacity;
    private boolean configured,unavailable,previousDiagnostics=true;
    CommandCompactor(ByteBudget budget){this.budget=budget;}
    public static boolean supported(){try{var c=GL.getCapabilities();return PackedArena.supported()&&(c.OpenGL46||c.GL_ARB_indirect_parameters);}catch(IllegalStateException e){return false;}}
    private static int handle(GpuBuffer buffer){return ((GlBuffer)buffer).handle();}
    private static GpuBuffer buffer(String name,int usage,int bytes){return RenderSystem.getDevice().createBuffer(()->name,usage|GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_COPY_SRC,bytes);}
    void beginFrame(int required,boolean enabled){
        frame=(frame+1)%FRAMES;phases=0;
        if(configured!=enabled||sourceCapacity!=required){revision++;configured=enabled;sourceCapacity=required;Arrays.fill(samples,null);Arrays.fill(nextSample,0);}
        if(!enabled&&packed!=null)releasePacked();
        boolean diagnosticState=Diagnostics.enabled();if(previousDiagnostics&&!diagnosticState)timer.close();previousDiagnostics=diagnosticState;
        if(diagnosticState&&System.nanoTime()>=nextPoll){nextPoll=System.nanoTime()+Diagnostics.period();poll();}
        if(unavailable||!enabled&&!Diagnostics.enabled())return;
        try{
            if(program==0)program=new HiZ().program("quad_compact");
            if(counts==null){headerStride=Math.max(16,glGetInteger(GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT));int bytes=headerStride*FRAMES*PHASES;var lease=budget.tryReserve(bytes);if(lease==null)return;try{counts=buffer("FarAway GPU draw counts",GpuBuffer.USAGE_INDIRECT_PARAMETERS,bytes);countLease=lease;}catch(RuntimeException e){lease.close();throw e;}}
            if(enabled&&supported()&&(packed==null||capacity<required)){
                long output=(long)required*40*FRAMES*PHASES,scratch=(long)(required+(required+255)/256)*8;
                if(output>Integer.MAX_VALUE||scratch>Integer.MAX_VALUE||required*40L>glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE))return;
                var lease=budget.tryReserve(output+scratch);if(lease==null)return;
                GpuBuffer outputBuffer=null,scratchBuffer=null;
                try{outputBuffer=buffer("FarAway compact draw commands",GpuBuffer.USAGE_INDIRECT_PARAMETERS,(int)output);scratchBuffer=buffer("FarAway draw prefix sums",0,(int)scratch);}
                catch(RuntimeException e){if(outputBuffer!=null)outputBuffer.close();if(scratchBuffer!=null)scratchBuffer.close();lease.close();throw e;}
                releasePacked();packed=outputBuffer;prefix=scratchBuffer;packedLease=lease;capacity=required;
            }else if(!enabled&&packed!=null)releasePacked();
        }catch(RuntimeException e){unavailable=true;dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("GPU command compaction unavailable; fixed draw commands remain active",e);}
    }

    private int countLocation=-2,inputLocation,outputLocation,modeLocation;
    private void locations(){if(countLocation!=-2)return;countLocation=glGetUniformLocation(program,"Count");inputLocation=glGetUniformLocation(program,"InputCapacity");outputLocation=glGetUniformLocation(program,"OutputCapacity");modeLocation=glGetUniformLocation(program,"Mode");}
    boolean process(GpuBufferSlice fixed,GpuBuffer groups,int count,int inputCapacity,int phase,boolean paint,boolean wanted){
        if(phase>=PHASES)throw new IllegalArgumentException("Too many compact command phases");
        candidates[phase]=count;boolean use=wanted&&supported()&&!unavailable&&counts!=null&&packed!=null&&capacity>=inputCapacity;
        compacted[phase]=use;phases=Math.max(phases,phase+1);
        if(unavailable||counts==null||program==0)return false;
        long now=System.nanoTime();Job job=null;
        if(Diagnostics.enabled()&&now>=nextSample[phase]){for(var j:jobs)if(j.fence==0){job=j;break;}if(job==null&&jobs.size()<PHASES*3){job=new Job(budget);if(job.readback!=null)jobs.add(job);else job=null;}}
        if(!use&&job==null)return false;
        long header=(long)(frame*PHASES+phase)*headerStride;
        long output=(long)(frame*PHASES+phase)*capacity*40;
        try(var state=new HiZ.BufferState()){
            locations();glUseProgram(program);
            glBindBufferRange(GL_SHADER_STORAGE_BUFFER,0,handle(fixed.buffer()),fixed.offset(),fixed.length());
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,handle(use?prefix:counts));
            if(use)glBindBufferRange(GL_SHADER_STORAGE_BUFFER,2,handle(packed),output,capacity*40L);else glBindBufferBase(GL_SHADER_STORAGE_BUFFER,2,handle(counts));
            glBindBufferRange(GL_SHADER_STORAGE_BUFFER,3,handle(counts),header,16);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER,4,handle(groups));
            glUniform1ui(countLocation,count);glUniform1ui(inputLocation,inputCapacity);glUniform1ui(outputLocation,capacity);
            if(use){timer.begin();try{
                glUniform1ui(modeLocation,0);glDispatchCompute((count+255)/256,1,1);glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
                glUniform1ui(modeLocation,1);glDispatchCompute(1,1,1);glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
                glUniform1ui(modeLocation,2);glDispatchCompute((count+255)/256,1,1);
                glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT|GL_COMMAND_BARRIER_BIT|GL_BUFFER_UPDATE_BARRIER_BIT);
            }finally{timer.end();}}
            else {glBindBuffer(GL_SHADER_STORAGE_BUFFER,handle(counts));glClearBufferSubData(GL_SHADER_STORAGE_BUFFER,GL_R32UI,header,16,GL_RED_INTEGER,GL_UNSIGNED_INT,(ByteBuffer)null);glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);glUniform1ui(modeLocation,3);glDispatchCompute((count+255)/256,1,1);glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT|GL_BUFFER_UPDATE_BARRIER_BIT);}
            if(job!=null){
                glBindBuffer(GL_COPY_READ_BUFFER,handle(counts));glBindBuffer(GL_COPY_WRITE_BUFFER,handle(job.readback));glCopyBufferSubData(GL_COPY_READ_BUFFER,GL_COPY_WRITE_BUFFER,header,0,16);
                job.phase=phase;job.revision=revision;job.epoch=Diagnostics.epoch();job.candidates=count;job.compacted=use;job.paint=paint;job.fence=glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE,0);nextSample[phase]=now+Diagnostics.period();
            }
        }
        if(use){drawOffset=output+(paint?capacity*20L:0);drawCountOffset=header+(paint?4:0);}return use;
    }
    void draw(RenderPass pass,int maximum){
        if(drawing!=null)throw new IllegalStateException("Nested indirect-count draw");drawing=this;
        try{pass.drawIndexedIndirect(packed.slice(drawOffset,capacity*20L),Math.max(2,maximum));}finally{drawing=null;}
    }
    /** Called only at the native multi-draw operation, after the normal backend has bound its draw state. */
    public static boolean drawElementsCount(int mode,int type,long offset,int maximum,int stride){
        var context=drawing;if(context==null)return false;
        int previous=glGetInteger(ARBIndirectParameters.GL_PARAMETER_BUFFER_BINDING_ARB);
        glBindBuffer(ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB,handle(context.counts));
        try{if(GL.getCapabilities().OpenGL46)GL46C.glMultiDrawElementsIndirectCount(mode,type,offset,context.drawCountOffset,maximum,stride);else ARBIndirectParameters.glMultiDrawElementsIndirectCountARB(mode,type,offset,context.drawCountOffset,maximum,stride);}
        finally{glBindBuffer(ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB,previous);}return true;
    }
    long bytes(){long bytes=(countLease==null?0:countLease.bytes())+(packedLease==null?0:packedLease.bytes());for(var job:jobs)bytes+=job.lease.bytes();return bytes;}
    Stats stats(){long candidate=0,live=0,submitted=0,at=Long.MAX_VALUE;boolean available=phases>0;
        for(int i=0;i<phases;i++){candidate+=candidates[i];var sample=samples[i];if(sample==null||sample.candidates!=candidates[i]||sample.compacted!=compacted[i]){available=false;continue;}live+=sample.live;submitted+=sample.compacted?sample.live:sample.candidates;at=Math.min(at,sample.sampledAt);}
        return new Stats(candidate,live,submitted,at==Long.MAX_VALUE?0:at,available);
    }
    private void poll(){if(jobs.isEmpty())return;try(var state=new HiZ.BufferState()){
        for(var job:jobs)if(job.fence!=0){int result=glClientWaitSync(job.fence,0,0);if(result==GL_WAIT_FAILED)throw new IllegalStateException("Command statistics fence failed");if(result!=GL_ALREADY_SIGNALED&&result!=GL_CONDITION_SATISFIED)continue;
            long start=System.nanoTime();glBindBuffer(GL_COPY_READ_BUFFER,handle(job.readback));job.data.clear();glGetBufferSubData(GL_COPY_READ_BUFFER,0,job.data);
            int live=job.data.getInt(job.paint?4:0);if(live<0||live>job.candidates)throw new IllegalStateException("Invalid GPU command count: "+live+"/"+job.candidates);
            if(job.revision==revision&&job.epoch==Diagnostics.epoch())samples[job.phase]=new Sample(job.candidates,live,job.compacted,System.nanoTime());glDeleteSync(job.fence);job.fence=0;
            Diagnostics.record(Diagnostics.Metric.COMMAND_READBACK,System.nanoTime()-start);
        }
    }}
    private void releasePacked(){var output=packed;var scratch=prefix;var lease=packedLease;packed=prefix=null;packedLease=null;capacity=0;if(output!=null)GpuRetirement.defer(()->{output.close();scratch.close();lease.close();});}
    public void close(){releasePacked();var count=counts;var lease=countLease;counts=null;countLease=null;var old=new ArrayList<>(jobs);jobs.clear();int shader=program;program=0;
        GpuRetirement.defer(()->{if(count!=null){count.close();lease.close();}for(var job:old)job.close();if(shader!=0)glDeleteProgram(shader);timer.close();});
    }
    private static final class Job {
        GpuBuffer readback;ByteBudget.Reservation lease;final ByteBuffer data=MemoryUtil.memAlloc(16).order(ByteOrder.nativeOrder());long fence,epoch;int phase,revision,candidates;boolean compacted,paint;
        Job(ByteBudget budget){lease=budget.tryReserve(16);if(lease==null){MemoryUtil.memFree(data);return;}try{readback=buffer("FarAway command count readback",GpuBuffer.USAGE_MAP_READ,16);}catch(RuntimeException e){lease.close();MemoryUtil.memFree(data);throw e;}}
        void close(){if(fence!=0)glDeleteSync(fence);readback.close();lease.close();MemoryUtil.memFree(data);}
    }
}
