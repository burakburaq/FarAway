package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;

/** One integer buffer for plane samples, material IDs and water tints. Payloads are prepared by workers. */
final class SurfaceDataBuffer {
    private final GeometryArena owner;
    private final AdaptiveBuffer.Ranges ranges=new AdaptiveBuffer.Ranges();
    private final AdaptiveBuffer storage;
    private int references;
    SurfaceDataBuffer(GeometryArena owner){
        this.owner=owner;
        int max=org.lwjgl.opengl.GL11C.glGetInteger(org.lwjgl.opengl.GL31C.GL_MAX_TEXTURE_BUFFER_SIZE);
        storage=new AdaptiveBuffer(owner,"surface maps",GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,4,65536,Math.min(max,AdaptiveBuffer.maxRecords(4)),new dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats("surface"));
    }
    GpuBuffer buffer(){
        if(storage.buffer==null){storage.initialize(1,false);var zero=MemoryUtil.memCalloc(4);try{var enc=RenderSystem.getDevice().createCommandEncoder();enc.writeToBuffer(storage.buffer.slice(0,4),zero);enc.submit();ranges.allocate(1);}finally{MemoryUtil.memFree(zero);}}
        return storage.buffer;
    }
    final class Slot implements AutoCloseable {
        final int header,words;boolean closed;
        Slot(int at,int words){header=at;this.words=words;references++;}
        public void close(){if(closed)return;closed=true;ranges.release(header,words);references--;}
    }
    Slot upload(ByteBuffer data){
        if(data==null)return null;buffer();int words=data.remaining()/4;
        var result=storage.ensure(ranges.required(words),ranges.end(),true);
        if(result==AdaptiveBuffer.Ready.COPYING)throw new GeometryArena.Growing();
        if(result==AdaptiveBuffer.Ready.LIMIT)throw new GeometryArena.BudgetUnavailable();
        int at=ranges.allocate(words);var slot=new Slot(at,words);
        ByteBuffer staging=null;
        try {
            var source=data.duplicate();
            // RenderPearl forwards the address to OpenGL, so heap buffers need native staging.
            if(!source.isDirect()) {
                staging=MemoryUtil.memAlloc(source.remaining());
                source=staging.put(source).flip();
            }
            var encoder=RenderSystem.getDevice().createCommandEncoder();
            encoder.writeToBuffer(storage.buffer.slice(at*4L,source.remaining()),source);
            encoder.submit();
            return slot;
        } catch(RuntimeException|Error failure) {
            slot.close();
            throw failure;
        } finally {
            if(staging!=null)MemoryUtil.memFree(staging);
        }
    }
    void close(){storage.close();}
}
