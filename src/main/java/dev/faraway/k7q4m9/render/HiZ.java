package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.opengl.*;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import dev.faraway.k7q4m9.lod.ByteBudget;
import dev.faraway.k7q4m9.client.LodSettings;
import java.nio.*;
import java.util.*;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL43C.*;

/** Current-frame reverse-Z culling. Visibility never crosses back to the CPU. */
public final class HiZ implements AutoCloseable {
    private static final int COMMAND_BYTES=4*1024*1024, META_BYTES=1024*1024;
    private final ArrayList<Frame> frames=new ArrayList<>();
    private int pyramid,levels,width,height,paddedWidth,paddedHeight,sampler,reduce,test,commands;
    private boolean unavailable;
    boolean paintEnabled,paintDrawing;
    private Frame frame;
    final Counters counters=new Counters();
    final Profile profile=new Profile();
    int testedTiles,drawCommands;
    private ByteBuffer commandData,idData;
    private ByteBudget.Reservation textureMemory;
    private final Map<String,Integer> uniforms=new HashMap<>();
    private static final class Frame implements AutoCloseable {
        GpuBuffer bounds,visible,args,ids,paint;ByteBudget.Reservation lease,paintLease,commandLease;
        final ByteBudget budget;
        long fence;int tileCapacity,argAt,idAt;
        Frame(int n,ByteBudget budget) {
            this.budget=budget;tileCapacity=n;long bytes=36L*n;
            lease=budget.tryReserve(bytes);if(lease==null)throw new GeometryArena.BudgetUnavailable();
            try {bounds=buffer(n*32);visible=buffer(n*4);}
            catch(RuntimeException e){close();throw e;}
        }
        public void close(){if(fence!=0)glDeleteSync(fence);for(var b:new GpuBuffer[]{bounds,visible,args,ids,paint})if(b!=null)b.close();if(lease!=null)lease.close();if(paintLease!=null)paintLease.close();if(commandLease!=null)commandLease.close();}
    }
    private static GpuBuffer buffer(int bytes,int... extra){int usage=GpuBuffer.USAGE_COPY_DST;for(int u:extra)usage|=u;return RenderSystem.getDevice().createBuffer(()->"FarAway Hi-Z",usage,bytes);}
    boolean supported(){if(!RenderSystem.getDevice().getDeviceInfo().backendName().equals("OpenGL"))return false;var c=GL.getCapabilities();var f=RenderSystem.getDevice().getDeviceInfo().features();return !unavailable&&(c.OpenGL43||(c.GL_ARB_compute_shader&&c.GL_ARB_shader_storage_buffer_object&&c.GL_ARB_shader_image_load_store&&c.GL_ARB_shading_language_420pack&&c.GL_ARB_texture_storage))&&f.drawIndirect()&&f.multiDrawIndirect();}
    boolean active(){return frame!=null;}
    GpuBufferSlice painted(GpuBufferSlice normal){return frame==null||frame.paint==null||normal==null?null:frame.paint.slice(normal.offset(),normal.length());}
    boolean paintAvailable(){return active()&&paintEnabled;}
    GpuBuffer visibilityBuffer(){return frame.visible;}
    boolean begin(GlTexture depth,int w,int h,CameraRenderState camera,List<AABB> bounds,ByteBudget budget) {
        frame=null;testedTiles=drawCommands=0;if(!supported()||bounds.isEmpty())return false;
        try(var state=new State()) {
            init();
            int n=1024;while(n<bounds.size())n*=2;
            Frame chosen=null;
            for(var f:frames){if(f.fence!=0){int status=glClientWaitSync(f.fence,0,0);if(status==GL_ALREADY_SIGNALED||status==GL_CONDITION_SATISFIED){glDeleteSync(f.fence);f.fence=0;}}if(f.fence==0&&f.tileCapacity>=n){chosen=f;break;}}
            if(chosen==null){for(var it=frames.iterator();it.hasNext();){var old=it.next();if(old.fence==0&&old.tileCapacity<n){old.close();it.remove();}}if(frames.size()>=3)return false;chosen=new Frame(n,budget);frames.add(chosen);}
            frame=chosen;
            frame.argAt=frame.idAt=0;
            resize(w,h,budget);
            glActiveTexture(GL_TEXTURE0);
            var matrix=new Matrix4f(camera.projectionMatrix).mul(camera.viewRotationMatrix);
            var data=MemoryUtil.memAlloc(bounds.size()*32).order(ByteOrder.nativeOrder());
            try {for(var b:bounds){putBounds(data,b,camera.pos.x,camera.pos.y,camera.pos.z);}data.flip();upload(frame.bounds,0,data);}finally{MemoryUtil.memFree(data);}
            profile.begin();profile.point(0);
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT|GL_TEXTURE_FETCH_BARRIER_BIT);
            glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,depth.glId());glBindSampler(0,sampler);glUseProgram(reduce);i(reduce,"SourceDepth",0);i(reduce,"CopyDepth",1);glUniform2i(u(reduce,"ViewSize"),w,h);
            for(int mip=0;mip<levels;mip++){
                glUniform2i(u(reduce,"SourceSize"),Math.max(1,paddedWidth>>Math.max(0,mip-1)),Math.max(1,paddedHeight>>Math.max(0,mip-1)));glUniform2i(u(reduce,"DestinationSize"),Math.max(1,paddedWidth>>mip),Math.max(1,paddedHeight>>mip));
                glBindImageTexture(0,pyramid,Math.max(0,mip-1),false,0,GL_READ_ONLY,GL_R32F);glBindImageTexture(1,pyramid,mip,false,0,GL_WRITE_ONLY,GL_R32F);
                i(reduce,"CopyDepth",mip==0?1:0);glDispatchCompute((Math.max(1,paddedWidth>>mip)+7)/8,(Math.max(1,paddedHeight>>mip)+7)/8,1);glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT|GL_TEXTURE_FETCH_BARRIER_BIT);
            }
            profile.point(1);
            glUseProgram(test);glBindTexture(GL_TEXTURE_2D,pyramid);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,handle(frame.bounds));glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,handle(frame.visible));
            i(test,"Pyramid",0);i(test,"TileCount",bounds.size());i(test,"MaxMip",levels-1);i(test,"ZeroToOne",RenderSystem.getDevice().getDeviceInfo().isZZeroToOne()?1:0);glUniform2i(u(test,"ViewSize"),w,h);
            try(var stack=org.lwjgl.system.MemoryStack.stackPush()){glUniformMatrix4fv(u(test,"ViewProjection"),false,matrix.get(stack.mallocFloat(16)));}
            glDispatchCompute((bounds.size()+63)/64,1,1);glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            profile.point(2);testedTiles=bounds.size();return true;
        }catch(GeometryArena.BudgetUnavailable e){end();return false;}catch(RuntimeException e){fail(e);return false;}
    }
    static void putBounds(ByteBuffer out,AABB b,double x,double y,double z){
        double lx=b.minX-x,ly=b.minY-y,lz=b.minZ-z,hx=b.maxX-x,hy=b.maxY-y,hz=b.maxZ-z;
        double px=Math.max(Math.ulp((float)lx),Math.ulp((float)hx))*4+0.001;
        double py=Math.max(Math.ulp((float)ly),Math.ulp((float)hy))*4+0.001;
        double pz=Math.max(Math.ulp((float)lz),Math.ulp((float)hz))*4+0.001;
        out.putFloat((float)(lx-px)).putFloat((float)(ly-py)).putFloat((float)(lz-pz)).putFloat(0);
        out.putFloat((float)(hx+px)).putFloat((float)(hy+py)).putFloat((float)(hz+pz)).putFloat(0);
    }
    /** Prepare all page commands on the CPU, then filter them with one GPU dispatch. */
    GpuBufferSlice queue(IntBuffer first,IntBuffer counts,IntBuffer bases,org.lwjgl.PointerBuffer offsets,IntBuffer tileIds,boolean indexed,int n){return queue(first,counts,bases,offsets,tileIds,indexed,n,false);}
    GpuBufferSlice queue(IntBuffer first,IntBuffer counts,IntBuffer bases,org.lwjgl.PointerBuffer offsets,IntBuffer tileIds,boolean indexed,int n,boolean quads){
        if(frame==null)return null;
        if(frame.args==null){var lease=frame.budget.tryReserve(COMMAND_BYTES+META_BYTES);if(lease==null)return null;try{frame.args=buffer(COMMAND_BYTES,GpuBuffer.USAGE_INDIRECT_PARAMETERS);frame.ids=buffer(META_BYTES);frame.commandLease=lease;}catch(RuntimeException failure){if(frame.args!=null)frame.args.close();frame.args=null;lease.close();throw failure;}}
        if(paintEnabled&&frame.paint==null){var lease=frame.budget.tryReserve(COMMAND_BYTES);if(lease!=null){try{frame.paint=buffer(COMMAND_BYTES,GpuBuffer.USAGE_INDIRECT_PARAMETERS);frame.paintLease=lease;}catch(RuntimeException failure){lease.close();throw failure;}}}
        int stride=indexed?20:16,bytes=n*stride;
        if(frame.argAt+bytes>COMMAND_BYTES||frame.idAt+n*8>META_BYTES)return null;
        if(commandData==null){commandData=MemoryUtil.memAlloc(COMMAND_BYTES).order(ByteOrder.nativeOrder());idData=MemoryUtil.memAlloc(META_BYTES).order(ByteOrder.nativeOrder());}
        int arg=frame.argAt;commandData.position(arg);idData.position(frame.idAt);
        for(int j=0;j<n;j++){
            idData.putInt(tileIds.get(j)).putInt(commandData.position()/4);
            commandData.putInt(quads?6:counts.get(j)).putInt(quads?counts.get(j):1).putInt(quads?0:indexed?(int)(offsets.get(j)/4):first.get(j));if(indexed)commandData.putInt(bases.get(j));commandData.putInt(quads?first.get(j):0);
        }
        frame.argAt+=bytes;frame.idAt+=n*8;drawCommands+=n;
        return frame.args.slice(arg,bytes);
    }
    void filterCommands(){
        if(frame==null||frame.idAt==0)return;
        try(var state=new State()){
            profile.point(3);
            commandData.limit(frame.argAt).position(0);idData.limit(frame.idAt).position(0);
            upload(frame.args,0,commandData);if(paintEnabled&&frame.paint!=null)upload(frame.paint,0,commandData);upload(frame.ids,0,idData);
            glUseProgram(commands);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,handle(frame.visible));glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,handle(frame.args));glBindBufferBase(GL_SHADER_STORAGE_BUFFER,2,handle(frame.ids));
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,handle(frame.paint==null?frame.args:frame.paint));i(commands,"Paint",paintEnabled&&frame.paint!=null?1:0);
            i(commands,"Count",frame.idAt/8);glDispatchCompute((frame.idAt/8+63)/64,1,1);glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);profile.point(4);
        }finally{commandData.clear();idData.clear();}
    }
    void end(){if(frame!=null){profile.end();frame.fence=glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE,0);frame=null;}}
    private void init(){if(reduce!=0)return;reduce=program("hiz_pyramid");test=program("hiz_test");commands=program("hiz_commands");sampler=glGenSamplers();glSamplerParameteri(sampler,GL_TEXTURE_MIN_FILTER,GL_NEAREST_MIPMAP_NEAREST);glSamplerParameteri(sampler,GL_TEXTURE_MAG_FILTER,GL_NEAREST);glSamplerParameteri(sampler,GL_TEXTURE_COMPARE_MODE,GL_NONE);}
    private void resize(int w,int h,ByteBudget budget){
        if(pyramid!=0&&width==w&&height==h)return;
        int pw=1,ph=1;while(pw<w)pw*=2;while(ph<h)ph*=2;int lv=1;for(int size=Math.max(pw,ph);size>1;size>>=1)lv++;
        long bytes=0;for(int m=0;m<lv;m++)bytes+=4L*Math.max(1,pw>>m)*Math.max(1,ph>>m);
        var lease=budget.tryReserve(bytes);if(lease==null)throw new GeometryArena.BudgetUnavailable();
        int replacement=glGenTextures();try{glBindTexture(GL_TEXTURE_2D,replacement);glTexStorage2D(GL_TEXTURE_2D,lv,GL_R32F,pw,ph);glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAX_LEVEL,lv-1);}catch(RuntimeException e){glDeleteTextures(replacement);lease.close();throw e;}
        int old=pyramid;var oldLease=textureMemory;if(old!=0)glDeleteTextures(old);if(oldLease!=null)GpuRetirement.defer(oldLease::close);pyramid=replacement;textureMemory=lease;width=w;height=h;paddedWidth=pw;paddedHeight=ph;levels=lv;
    }
    int program(String name){
        int shader=glCreateShader(GL_COMPUTE_SHADER),p=glCreateProgram();
        try(var in=HiZ.class.getResourceAsStream("/assets/faraway/shaders/compute/"+name+".comp")){
            if(in==null)throw new IllegalStateException("Missing Hi-Z shader "+name);glShaderSource(shader,new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));glCompileShader(shader);if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new IllegalStateException(glGetShaderInfoLog(shader));glAttachShader(p,shader);glLinkProgram(p);if(glGetProgrami(p,GL_LINK_STATUS)==0)throw new IllegalStateException(glGetProgramInfoLog(p));return p;
        }catch(Exception e){glDeleteProgram(p);throw new IllegalStateException("Hi-Z shader "+name,e);}finally{glDeleteShader(shader);}
    }
    private int u(int p,String name){return uniforms.computeIfAbsent(p+":"+name,k->glGetUniformLocation(p,name));}
    private void i(int p,String name,int value){glUniform1i(u(p,name),value);}
    private static int handle(GpuBuffer b){return ((GlBuffer)b).handle();}
    private static void upload(GpuBuffer b,long offset,ByteBuffer data){glBindBuffer(GL_COPY_WRITE_BUFFER,handle(b));glBufferSubData(GL_COPY_WRITE_BUFFER,offset,data);}
    void fail(RuntimeException e){close();unavailable=true;dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("Hi-Z disabled; direct drawing retained",e);}
    public void close(){
        end();profile.close();counters.close();
        if(commandData!=null){MemoryUtil.memFree(commandData);MemoryUtil.memFree(idData);commandData=idData=null;}
        var retired=new ArrayList<>(frames);frames.clear();var lease=textureMemory;textureMemory=null;
        if(!retired.isEmpty()||lease!=null)GpuRetirement.defer(()->{for(var f:retired)f.close();if(lease!=null)lease.close();});
        if(pyramid!=0)glDeleteTextures(pyramid);pyramid=0;
        for(int p:new int[]{reduce,test,commands})if(p!=0)glDeleteProgram(p);reduce=test=commands=0;
        if(sampler!=0)glDeleteSamplers(sampler);sampler=0;uniforms.clear();unavailable=false;
    }
    /** Restore every GL binding touched by compute; engine state caches remain valid. */
    static final class State implements AutoCloseable {
        final int program=glGetInteger(GL_CURRENT_PROGRAM),active=glGetInteger(GL_ACTIVE_TEXTURE),read=glGetInteger(GL_COPY_READ_BUFFER_BINDING),copy=glGetInteger(GL_COPY_WRITE_BUFFER_BINDING),generic=glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        final int texture,sampler;final int[] ssbo=new int[5],images=new int[2],mips=new int[2],access=new int[2],format=new int[2],layered=new int[2],layer=new int[2];final long[] start=new long[5],size=new long[5];
        State(){glActiveTexture(GL_TEXTURE0);texture=glGetInteger(GL_TEXTURE_BINDING_2D);sampler=glGetIntegeri(GL_SAMPLER_BINDING,0);for(int i=0;i<5;i++){ssbo[i]=glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING,i);start[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START,i);size[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE,i);}for(int i=0;i<2;i++){images[i]=glGetIntegeri(GL_IMAGE_BINDING_NAME,i);mips[i]=glGetIntegeri(GL_IMAGE_BINDING_LEVEL,i);access[i]=glGetIntegeri(GL_IMAGE_BINDING_ACCESS,i);format[i]=glGetIntegeri(GL_IMAGE_BINDING_FORMAT,i);layered[i]=glGetIntegeri(GL_IMAGE_BINDING_LAYERED,i);layer[i]=glGetIntegeri(GL_IMAGE_BINDING_LAYER,i);}}
        public void close(){for(int i=0;i<5;i++){if(ssbo[i]!=0&&size[i]>0)glBindBufferRange(GL_SHADER_STORAGE_BUFFER,i,ssbo[i],start[i],size[i]);else glBindBufferBase(GL_SHADER_STORAGE_BUFFER,i,ssbo[i]);}glBindBuffer(GL_SHADER_STORAGE_BUFFER,generic);for(int i=0;i<2;i++)glBindImageTexture(i,images[i],mips[i],layered[i]!=0,layer[i],access[i],format[i]);glBindBuffer(GL_COPY_READ_BUFFER,read);glBindBuffer(GL_COPY_WRITE_BUFFER,copy);glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,texture);glBindSampler(0,sampler);glActiveTexture(active);glUseProgram(program);}
    }

    static final class BufferState implements AutoCloseable {
        final int program=glGetInteger(GL_CURRENT_PROGRAM),read=glGetInteger(GL_COPY_READ_BUFFER_BINDING),copy=glGetInteger(GL_COPY_WRITE_BUFFER_BINDING),generic=glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        final int[] buffers=new int[5];final long[] starts=new long[5],sizes=new long[5];
        BufferState(){for(int i=0;i<5;i++){buffers[i]=glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING,i);starts[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START,i);sizes[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE,i);}}
        public void close(){for(int i=0;i<5;i++)if(buffers[i]!=0&&sizes[i]>0)glBindBufferRange(GL_SHADER_STORAGE_BUFFER,i,buffers[i],starts[i],sizes[i]);else glBindBufferBase(GL_SHADER_STORAGE_BUFFER,i,buffers[i]);glBindBuffer(GL_SHADER_STORAGE_BUFFER,generic);glBindBuffer(GL_COPY_READ_BUFFER,read);glBindBuffer(GL_COPY_WRITE_BUFFER,copy);glUseProgram(program);}
    }

    /** Configurable asynchronous HUD sampling. Only completed, dedicated 64-byte result buffers are read. */
    public static final class Counters implements AutoCloseable {
        public record Snapshot(long preTriangles,long postTriangles,long preSamples,long postSamples,long activeTriangles,long frustumTriangles,long drawCalls,long prePlanes,long preVoxels,long postPlanes,long postVoxels) {
            public double triangleCulled(){return percent(preTriangles,postTriangles);}
            public double sampleCulled(){return percent(preSamples,postSamples);}
            private static double percent(long pre,long post){return pre==0?0:100.0*Math.max(0,pre-post)/pre;}
        }
        private double pollRate=LodSettings.DEFAULT_HIZ_DATA_POLL_RATE;
        private long periodNanos=(long)(1_000_000_000L/LodSettings.DEFAULT_HIZ_DATA_POLL_RATE);
        void setPollRate(double hz){
            if(!Double.isFinite(hz) || hz<=0)throw new IllegalArgumentException("Hi-Z poll rate must be positive");
            if(hz!=pollRate){pollRate=hz;periodNanos=Math.clamp((long)(1_000_000_000L/hz),1,Long.MAX_VALUE/2);nextSample=0;}
        }
        private static final class Job implements AutoCloseable {
            GpuBuffer input,output,readback;ByteBudget.Reservation lease;int capacity,persistent;java.nio.ByteBuffer mapped;long fence,sequence,activeTriangles,frustumTriangles,drawCalls,diagnosticsEpoch;
            Job(int n,ByteBudget budget){
                capacity=n;lease=budget.tryReserve(24L*n+128);if(lease==null)throw new GeometryArena.BudgetUnavailable();
                try {input=RenderSystem.getDevice().createBuffer(()->"FarAway Hi-Z HUD weights",GpuBuffer.USAGE_COPY_DST,24L*n);output=RenderSystem.getDevice().createBuffer(()->"FarAway Hi-Z HUD result",GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_COPY_SRC,64);
                    var caps=org.lwjgl.opengl.GL.getCapabilities();
                    if(caps.OpenGL44||caps.GL_ARB_buffer_storage){
                        int before=glGetInteger(GL_COPY_READ_BUFFER_BINDING);try{persistent=glGenBuffers();glBindBuffer(GL_COPY_READ_BUFFER,persistent);int flags=GL_MAP_READ_BIT|org.lwjgl.opengl.GL44C.GL_MAP_PERSISTENT_BIT|org.lwjgl.opengl.GL44C.GL_MAP_COHERENT_BIT;org.lwjgl.opengl.GL44C.glBufferStorage(GL_COPY_READ_BUFFER,64,flags);mapped=glMapBufferRange(GL_COPY_READ_BUFFER,0,64,flags);if(mapped==null)throw new IllegalStateException("Hi-Z persistent readback mapping failed");mapped.order(ByteOrder.nativeOrder());}finally{glBindBuffer(GL_COPY_READ_BUFFER,before);}
                    }else readback=RenderSystem.getDevice().createBuffer(()->"FarAway Hi-Z staging",GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_MAP_READ,64);
                }
                catch(RuntimeException e){close();throw e;}
            }
            public void close(){if(fence!=0)glDeleteSync(fence);if(input!=null)input.close();if(output!=null)output.close();if(readback!=null)readback.close();if(persistent!=0){glDeleteBuffers(persistent);persistent=0;mapped=null;}if(lease!=null)lease.close();}
        }
        private final ArrayList<Job> jobs=new ArrayList<>();
        boolean suppressed;private long sequence,lastRead;
        private long nextSample;private int program,count;private boolean disabled;
        private long[] fixed=new long[0],tested=new long[0],samples;
        private Job collecting;
        private record PackedWeights(GpuBufferSlice commands,GpuBuffer groups,GpuBufferSlice states,int count,int preBase,boolean filtered) {}
        private final ArrayList<PackedWeights> packedWeights=new ArrayList<>();
        private int packedProgram;
        void addPacked(GpuBufferSlice commands,GpuBuffer groups,GpuBufferSlice states,int count,int preBase,boolean filtered){if(collecting() )packedWeights.add(new PackedWeights(commands,groups,states,count,preBase,filtered));}
        private Snapshot snapshot;
        public Snapshot snapshot(){return snapshot;}
        boolean due(){return dev.faraway.k7q4m9.diagnostics.Diagnostics.enabled()&&!disabled&&System.nanoTime()>=nextSample;}
        boolean collecting(){return collecting!=null&&!suppressed;}
        void begin(HiZ owner,long[] samples,ByteBudget budget){
            collecting=null;packedWeights.clear();if(!dev.faraway.k7q4m9.diagnostics.Diagnostics.enabled())return;if(disabled||System.nanoTime()<nextSample)return;
            try(var state=new HiZ.BufferState()){
                poll();nextSample=System.nanoTime()+periodNanos;if(samples==null)return;
                if(program==0)program=owner.program("hiz_counters");
                count=samples.length;this.samples=samples;
                if(fixed.length<count){fixed=new long[count];tested=new long[count];}else {Arrays.fill(fixed,0,count,0);Arrays.fill(tested,0,count,0);}
                for(var job:jobs)if(job.fence==0&&job.capacity>=count){collecting=job;return;}
                for(var it=jobs.iterator();it.hasNext();){var old=it.next();if(old.fence==0){old.close();it.remove();}}
                if(jobs.size()<3){collecting=new Job(Math.max(1,count),budget);jobs.add(collecting);}
            }catch(GeometryArena.BudgetUnavailable pressure){collecting=null;}catch(RuntimeException e){disable(e);}
        }
        void plane(int id) { if(collecting!=null && samples!=null && id>=0 && id<count)samples[id]|=Long.MIN_VALUE; }
        void add(int id,long triangles,boolean filtered){
            if(collecting==null||suppressed||id<0||id>=count||triangles<=0)return;
            if(filtered)tested[id]+=triangles;else fixed[id]+=triangles;
        }
        void finish(GpuBuffer visibility){finish(visibility,0,0,0);}
        void finish(GpuBuffer visibility,long active,long frustum,long calls){
            var job=collecting;collecting=null;if(job==null)return;job.diagnosticsEpoch=dev.faraway.k7q4m9.diagnostics.Diagnostics.epoch();job.sequence=++sequence;job.activeTriangles=active;job.frustumTriangles=frustum;job.drawCalls=calls;
            var data=MemoryUtil.memAlloc(count*24).order(ByteOrder.nativeOrder());
            try(var state=new HiZ.BufferState()){
                for(int i=0;i<count;i++)data.putLong(fixed[i]).putLong(tested[i]).putLong(samples[i]);data.flip();
                glBindBuffer(GL_COPY_WRITE_BUFFER,((GlBuffer)job.input).handle());glBufferSubData(GL_COPY_WRITE_BUFFER,0,data);
                if(!packedWeights.isEmpty()) {
                    if(packedProgram==0)packedProgram=new HiZ().program("quad_counter_weights");
                    glUseProgram(packedProgram);
                    for(var p:packedWeights){glBindBufferRange(GL_SHADER_STORAGE_BUFFER,0,handle(p.commands.buffer()),p.commands.offset(),p.commands.length());glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,handle(p.groups));glBindBufferRange(GL_SHADER_STORAGE_BUFFER,2,handle(p.states.buffer()),p.states.offset(),p.states.length());glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,handle(job.input));
                        glUniform1i(glGetUniformLocation(packedProgram,"Count"),p.count);glUniform1i(glGetUniformLocation(packedProgram,"PreBase"),p.preBase);glUniform1i(glGetUniformLocation(packedProgram,"Filtered"),p.filtered?1:0);glUniform1i(glGetUniformLocation(packedProgram,"TileCount"),count);glDispatchCompute((p.count+63)/64,1,1);}
                    glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);packedWeights.clear();
                }
                glUseProgram(program);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,((GlBuffer)(visibility==null?job.input:visibility)).handle());glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,((GlBuffer)job.input).handle());glBindBufferBase(GL_SHADER_STORAGE_BUFFER,2,((GlBuffer)job.output).handle());
                glUniform1i(glGetUniformLocation(program,"TileCount"),count);glUniform1i(glGetUniformLocation(program,"UseVisibility"),visibility==null?0:1);
                glDispatchCompute(1,1,1);glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
                glBindBuffer(GL_COPY_READ_BUFFER,handle(job.output));glBindBuffer(GL_COPY_WRITE_BUFFER,job.persistent!=0?job.persistent:handle(job.readback));glCopyBufferSubData(GL_COPY_READ_BUFFER,GL_COPY_WRITE_BUFFER,0,0,64);
                if(job.persistent!=0)glMemoryBarrier(org.lwjgl.opengl.GL44C.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT);job.fence=glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE,0);
            }catch(RuntimeException e){disable(e);}finally{MemoryUtil.memFree(data);samples=null;}
        }
        private void poll(){
            // Poll only on the configured schedule; never ask for an unfinished buffer's contents.
            if(System.nanoTime()<nextSample)return;
            for(var job:jobs)if(job.fence!=0){int status=glClientWaitSync(job.fence,0,0);if(status==GL_WAIT_FAILED)throw new IllegalStateException("Hi-Z HUD fence failed");if(status!=GL_ALREADY_SIGNALED&&status!=GL_CONDITION_SATISFIED)continue;
                long readStart=System.nanoTime();boolean temporary=job.persistent==0;
                java.nio.ByteBuffer data=job.mapped;
                try{
                    if(temporary){glBindBuffer(GL_COPY_READ_BUFFER,handle(job.readback));data=glMapBufferRange(GL_COPY_READ_BUFFER,0,64,GL_MAP_READ_BIT);if(data==null)throw new IllegalStateException("Hi-Z staging mapping failed");data.order(ByteOrder.nativeOrder());}
                    if(job.sequence>lastRead&&job.diagnosticsEpoch==dev.faraway.k7q4m9.diagnostics.Diagnostics.epoch()){snapshot=new Snapshot(data.getLong(0),data.getLong(8),data.getLong(16),data.getLong(24),job.activeTriangles,job.frustumTriangles,job.drawCalls,data.getLong(32),data.getLong(40),data.getLong(48),data.getLong(56));lastRead=job.sequence;}
                }finally{if(temporary&&data!=null)glUnmapBuffer(GL_COPY_READ_BUFFER);}
                glDeleteSync(job.fence);job.fence=0;
                dev.faraway.k7q4m9.diagnostics.Diagnostics.record(dev.faraway.k7q4m9.diagnostics.Diagnostics.Metric.READBACK,System.nanoTime()-readStart);
            }
        }
        private void disable(RuntimeException e){close();disabled=true;dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("Hi-Z HUD counters unavailable; culling remains enabled",e);}
        public void close(){if(packedProgram!=0){glDeleteProgram(packedProgram);packedProgram=0;}packedWeights.clear();collecting=null;samples=null;snapshot=null;nextSample=0;disabled=suppressed=false;sequence=lastRead=0;
            var retired=new ArrayList<>(jobs);jobs.clear();if(!retired.isEmpty())GpuRetirement.defer(()->retired.forEach(Job::close));
            if(program!=0)glDeleteProgram(program);program=0;
        }
    }

    /** Optional timestamp samples. Neither query polling nor visibility testing blocks for GPU results. */
    static final class Profile implements AutoCloseable {
        private final int[] queries=new int[64];
        private final boolean[] pending=new boolean[8],written=new boolean[8];
        private final long[] issued=new long[8],sum=new long[4],epochs=new long[8];
        private final long[] values=new long[8];
        private int active=-1;
        private long frame,samples;
        private boolean disabled;
        void begin() {
            active=-1;if(!dev.faraway.k7q4m9.diagnostics.Diagnostics.enabled()){if(queries[0]!=0)close();return;}if(disabled)return;frame++;
            try {
                for(int slot=0;slot<8;slot++)if(pending[slot]&&frame-issued[slot]>=4&&glGetQueryObjecti(queries[slot*8+7],GL_QUERY_RESULT_AVAILABLE)!=0) {
                    // Last timestamp available: all earlier timestamps in this ordered command stream are ready.
                    boolean ready=true;for(int i=0;i<8;i++)if(glGetQueryObjecti(queries[slot*8+i],GL_QUERY_RESULT_AVAILABLE)==0){ready=false;break;}if(!ready)continue;
                    for(int i=0;i<8;i++)values[i]=glGetQueryObjecti64(queries[slot*8+i],GL_QUERY_RESULT);
                    if(epochs[slot]!=dev.faraway.k7q4m9.diagnostics.Diagnostics.epoch()){pending[slot]=false;continue;}
                    int[][] stages={{0,1},{1,2},{3,4},{5,6}};
                    for(int i=0;i<4;i++)sum[i]+=Math.max(0,values[stages[i][1]]-values[stages[i][0]]);
                    dev.faraway.k7q4m9.diagnostics.Diagnostics.record(dev.faraway.k7q4m9.diagnostics.Diagnostics.Metric.PYRAMID,values[1]-values[0]);
                    dev.faraway.k7q4m9.diagnostics.Diagnostics.record(dev.faraway.k7q4m9.diagnostics.Diagnostics.Metric.OCCLUSION,values[2]-values[1]);
                    samples++;pending[slot]=false;
                }

                if(queries[0]==0)for(int i=0;i<queries.length;i++)queries[i]=glGenQueries();
                for(int slot=0;slot<8;slot++)if(!pending[slot]){active=slot;epochs[slot]=dev.faraway.k7q4m9.diagnostics.Diagnostics.epoch();Arrays.fill(written,false);break;}
            }catch(RuntimeException failure){disabled=true;active=-1;}
        }
        void point(int i){if(active>=0&&!written[i]){glQueryCounter(queries[active*8+i],GL_TIMESTAMP);written[i]=true;}}
        void end(){if(active<0)return;for(int i=0;i<8;i++)point(i);pending[active]=true;issued[active]=frame;active=-1;}
        String summary(){
            String result=String.format(Locale.ROOT,"GPU samples=%d pyramidAvgMs=%.3f testAvgMs=%.3f commandsAvgMs=%.3f",samples,sum[0]/1e6/Math.max(1,samples),sum[1]/1e6/Math.max(1,samples),sum[2]/1e6/Math.max(1,samples));
            Arrays.fill(sum,0);samples=0;return result;
        }
        public void close(){active=-1;for(int q:queries)if(q!=0)glDeleteQueries(q);Arrays.fill(queries,0);Arrays.fill(pending,false);Arrays.fill(sum,0);samples=frame=0;disabled=false;}
    }
}
