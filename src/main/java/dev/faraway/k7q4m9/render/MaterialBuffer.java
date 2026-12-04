package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.faraway.k7q4m9.lod.mesh.TextureMaterial;
import java.util.Arrays;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.lwjgl.system.MemoryUtil;

/** Render-thread copy of the session's material IDs and atlas coordinates. */
final class MaterialBuffer implements AutoCloseable {
    private GpuBuffer buffer;
    private GpuTextureView atlasView;
    private int revision=-1,capacity;
    private byte[] uploaded=new byte[0];

    void update(TextureAtlas atlas) {
        var view=atlas.getTextureView();
        if(buffer!=null && atlasView==view && revision==TextureMaterial.revision())return;
        var table=TextureMaterial.gpuTable(atlas);
        upload(table.data());
        atlasView=view;
        revision=table.revision();
    }

    void upload(byte[] data) {
        boolean grow=data.length>capacity;
        var device=RenderSystem.getDevice();
        if(grow) {
            int nextCapacity=Integer.highestOneBit(data.length-1)<<1;
            var replacement=device.createBuffer(()->"FarAway material table",
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER|GpuBuffer.USAGE_COPY_DST,nextCapacity);
            try {
                write(replacement,data,0,data.length,false);
            } catch(RuntimeException|Error failure) {
                replacement.close();
                throw failure;
            }
            if(buffer!=null)GpuRetirement.defer(buffer::close);
            buffer=replacement;
            capacity=nextCapacity;
        } else {
            boolean headerChanged=!Arrays.equals(uploaded,0,16,data,0,16);
            int mismatch=Arrays.mismatch(uploaded,16,uploaded.length,data,16,data.length);
            if(headerChanged || mismatch>=0 && mismatch+16<data.length) {
                int offset=16,end=16;
                if(mismatch>=0 && mismatch+16<data.length) {
                    offset=(mismatch+16)&~15;
                    end=data.length;
                    while(end>offset && end<=uploaded.length &&
                        Arrays.equals(uploaded,end-16,end,data,end-16,end))end-=16;
                }
                write(buffer,data,offset,end,headerChanged);
            }
        }
        uploaded=data;
    }

    private static void write(GpuBuffer target,byte[] data,int offset,int end,boolean headerChanged) {
        int headerBytes=headerChanged?16:0,bodyBytes=end-offset;
        var staging=MemoryUtil.memAlloc(headerBytes+bodyBytes);
        try {
            if(headerChanged)staging.put(data,0,16);
            staging.put(data,offset,bodyBytes).flip();
            var encoder=RenderSystem.getDevice().createCommandEncoder();
            if(headerChanged)encoder.writeToBuffer(target.slice(0,16),staging.slice(0,16));
            if(bodyBytes>0)encoder.writeToBuffer(target.slice(offset,bodyBytes),staging.slice(headerBytes,bodyBytes));
            encoder.submit();
        }finally{MemoryUtil.memFree(staging);}
    }

    GpuBufferSlice slice(){return buffer.slice(0,uploaded.length);}

    @Override public void close() {
        if(buffer!=null)GpuRetirement.defer(buffer::close);
        buffer=null;
        atlasView=null;
        revision=-1;
        capacity=0;
        uploaded=new byte[0];
    }
}
