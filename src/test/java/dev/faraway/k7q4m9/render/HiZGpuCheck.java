package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.backend.opengl.*;
import dev.faraway.k7q4m9.lod.ByteBudget;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.*;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import java.lang.reflect.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import static org.lwjgl.opengl.GL43C.*;

/** Explicit live-context check. Readback here validates GPU output; production never reads visibility. */
public final class HiZGpuCheck {
    private static Class<?> type;
    public static void main(String[] args)throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();net.minecraft.server.Bootstrap.bootStrap();
        if(!org.lwjgl.sdl.SDLInit.SDL_Init(org.lwjgl.sdl.SDLInit.SDL_INIT_VIDEO))throw new IllegalStateException("SDL video unavailable");
        var config=Files.createTempDirectory("faraway-quad-check-");
        var loader=net.fabricmc.loader.api.FabricLoader.getInstance();var configField=loader.getClass().getDeclaredField("configDir");configField.setAccessible(true);configField.set(loader,config);
        var backend=new GlBackend();
        try {
            backend.loadLibrary();RenderSystem.initRenderThread();
            var device=backend.createDevice(new com.mojang.renderpearl.api.device.GpuDebugOptions(3,true,true,false));RenderSystem.initRenderer(device);
            checkPlaneUpload();
            checkAdaptiveBuffer();
            checkVanillaSeam();
            checkFrustumOutline();
            var report=Files.createTempFile("faraway-hiz-", ".txt");
            try{run(report);System.out.println(Files.readString(report));}finally{Files.deleteIfExists(report);RenderSystem.shutdownRenderer();}
        }finally{backend.unloadLibrary();org.lwjgl.sdl.SDLInit.SDL_Quit();Files.deleteIfExists(config);}
    }
    private static void checkAdaptiveBuffer() {
        var budget=new ByteBudget(32L*1024*1024);var owner=new GeometryArena(budget);var stats=new dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats("growth check");
        var b=new AdaptiveBuffer(owner,"growth check",GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,4,65536,196608,stats);
        try {
            b.initialize(1,false);if(b.capacity!=65536)throw new AssertionError("Initial capacity must follow the fixed step");
            var data=MemoryUtil.memAlloc(65536*4).order(ByteOrder.nativeOrder());
            try{for(int i=0;i<65536;i++)data.putInt(i^0x34567890);data.flip();var encoder=RenderSystem.getDevice().createCommandEncoder();encoder.writeToBuffer(b.buffer.slice(),data);encoder.submit();}finally{MemoryUtil.memFree(data);}
            var old=b.buffer;budget.setLimit(budget.used());if(b.ensure(65537,65536,true)!=AdaptiveBuffer.Ready.LIMIT||b.buffer!=old)throw new AssertionError("Budget failure must preserve the active buffer");budget.setLimit(32L*1024*1024);
            if(b.ensure(65537,65536,true)!=AdaptiveBuffer.Ready.COPYING||b.capacity!=65536)throw new AssertionError("Growth must keep rendering from the old buffer");
            for(int frame=0;frame<4;frame++){owner.copyRoom=65536;owner.copyDeadline=Long.MAX_VALUE;b.advance();if(frame<3&&b.buffer!=old)throw new AssertionError("A partial copy must never become active");}
            if(b.capacity!=131072||b.buffer==old)throw new AssertionError("Growth must activate exactly the next fixed step");
            var result=MemoryUtil.memAlloc(65536*4).order(ByteOrder.nativeOrder());int binding=glGetInteger(GL_COPY_READ_BUFFER_BINDING);
            try{glBindBuffer(GL_COPY_READ_BUFFER,((GlBuffer)b.buffer).handle());glGetBufferSubData(GL_COPY_READ_BUFFER,0,result);for(int i=0;i<65536;i++)if(result.getInt(i*4)!=(i^0x34567890))throw new AssertionError("Incremental growth lost buffer data");}finally{glBindBuffer(GL_COPY_READ_BUFFER,binding);MemoryUtil.memFree(result);}
            if(b.ensure(196609,65536,true)!=AdaptiveBuffer.Ready.LIMIT)throw new AssertionError("Hardware/format limits must not wrap capacity");
            if(b.ensure(131073,65536,true)!=AdaptiveBuffer.Ready.COPYING)throw new AssertionError("Third fixed step unavailable");owner.copyRoom=65536;owner.copyDeadline=Long.MAX_VALUE;b.advance();
        }finally{b.close();owner.flushRetiredCommands();RenderSystem.getDevice().createCommandEncoder().submit();glFinish();RenderSystem.executePendingTasks();}
        if(budget.used()!=0)throw new AssertionError("Cancelled growth leaked buffer reservations: "+budget.used());
    }

    private static void checkPlaneUpload()throws Exception {
        var budget=new ByteBudget(1024*1024);var arena=new GeometryArena(budget);
        var mesh=dev.faraway.k7q4m9.lod.mesh.TileMesh.plane(new dev.faraway.k7q4m9.lod.tiles.PlaneTile(new TileKey(0,0,1),63,32,new byte[32*32*4]));
        var type=Class.forName("dev.faraway.k7q4m9.render.PreviewRenderer$GpuTile");
        var constructor=type.getDeclaredConstructor(dev.faraway.k7q4m9.lod.mesh.TileMesh.class,ByteBudget.Reservation.class,long.class,ByteBudget.class,GeometryArena.class);constructor.setAccessible(true);
        var lease=budget.tryReserve(1);
        int rowLength=glGetInteger(GL_UNPACK_ROW_LENGTH),skipRows=glGetInteger(GL_UNPACK_SKIP_ROWS),skipPixels=glGetInteger(GL_UNPACK_SKIP_PIXELS),alignment=glGetInteger(GL_UNPACK_ALIGNMENT);
        try(var tile=(AutoCloseable)constructor.newInstance(mesh,lease,0L,budget,arena)) {
            var plane=type.getDeclaredField("compactQuads");plane.setAccessible(true);
            if(plane.get(tile)==null||mesh.upload()==null||mesh.upload().compact.data().remaining()!=8||arena.packed.pages.size()!=1||dev.faraway.k7q4m9.lod.mesh.MeshUpload.estimateBytes(mesh)<mesh.upload().bytes())throw new AssertionError("Plane upload must use one eight-byte quad in the shared arena");
        }finally{lease.close();GlStateManager._pixelStore(GL_UNPACK_ROW_LENGTH,rowLength);GlStateManager._pixelStore(GL_UNPACK_SKIP_ROWS,skipRows);GlStateManager._pixelStore(GL_UNPACK_SKIP_PIXELS,skipPixels);GlStateManager._pixelStore(GL_UNPACK_ALIGNMENT,alignment);}
        arena.flushRetiredCommands();RenderSystem.getDevice().createCommandEncoder().submit();glFinish();RenderSystem.executePendingTasks();
        if(budget.used()!=0)throw new AssertionError("Plane upload leaked resources");
    }



    private static Object invoke(Object target,String name,Class<?>[] types,Object... args)throws Exception {
        var m=type.getDeclaredMethod(name,types);m.setAccessible(true);return m.invoke(target,args);
    }
    private static void checkQuadPipelines()throws Exception {
        var renderer=Class.forName("dev.faraway.k7q4m9.render.PreviewRenderer");
        try(var source=new com.mojang.renderpearl.api.pipeline.ShaderSource() {
            final Map<net.minecraft.resources.Identifier,CachedIncludeSource> includes=new HashMap<>();
            private String read(String path) {
                try(var in=HiZGpuCheck.class.getClassLoader().getResourceAsStream(path)) {
                    if(in==null)throw new IllegalArgumentException("Missing shader "+path);
                    return new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                }catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}
            }
            public String getShader(net.minecraft.resources.Identifier id,com.mojang.renderpearl.api.pipeline.ShaderType type) {return read("assets/"+id.getNamespace()+"/shaders/"+id.getPath()+(type==com.mojang.renderpearl.api.pipeline.ShaderType.VERTEX?".vsh":".fsh"));}
            public CachedIncludeSource getInclude(net.minecraft.resources.Identifier id) {return includes.computeIfAbsent(id,k->CachedIncludeSource.create(k,read("assets/"+k.getNamespace()+"/shaders/include/"+k.getPath())));}
            public void close(){includes.values().forEach(CachedIncludeSource::close);}
        }) {
            System.out.println("Unified packed quad GPU backend supported="+PackedArena.supported());
            if(PackedArena.supported())for(boolean pull:new boolean[]{false,true})for(boolean paint:new boolean[]{false,true}) {
                var pending=RenderSystem.getDevice().compilePipeline(PackedArena.pipeline(pull,false,false,paint),source,Runnable::run).join();
                try(var compiled=pending.finishCompile()){if(compiled==null)throw new AssertionError("8-byte quad pipeline failed, programmable="+pull);if(!paint)checkPackedArenaDraw(compiled,pull);}finally{GlStateManager._glUseProgram(0);}
            }
            for(String name:new String[]{"VANILLA_SEAM","VANILLA_SEAM_CULL","FRUSTUM_EDGES_OVERLAY","FRUSTUM_ARROW","PLANNED_LODS"}) {
                var owner=name.startsWith("FRUSTUM_") || name.equals("PLANNED_LODS")?DebugOverlayRenderer.class:renderer;
                var field=owner.getDeclaredField(name);field.setAccessible(true);
                var pipeline=(com.mojang.renderpearl.api.pipeline.RenderPipeline)field.get(null);
                var pending=RenderSystem.getDevice().compilePipeline(pipeline,source,Runnable::run).join();
                try(var compiled=pending.finishCompile()) {
                    if(compiled==null)throw new AssertionError("Pipeline failed: "+name);
                    if(name.equals("PLANNED_LODS")) {
                        var binding=pipeline.getVertexFormatBinding(0);
                        if(binding.getVertexSize()!=8 || binding.getStepRate()!=1)
                            throw new AssertionError("Planned LODs must use one 8-byte record per instance");
                        checkPlannedLodDraw(compiled);
                    }
                }finally{GlStateManager._glUseProgram(0);}
            }
        }
    }

    private static void checkPackedArenaDraw(com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline pipeline,boolean pull)throws Exception {
        boolean old=dev.faraway.k7q4m9.lod.mesh.MeshUpload.compactSupported;dev.faraway.k7q4m9.lod.mesh.MeshUpload.compactSupported=true;
        var budget=new ByteBudget(128L*1024*1024);var geometry=new GeometryArena(budget);var arena=geometry.packed;var hiz=new HiZ();
        var meshes=new ArrayList<dev.faraway.k7q4m9.lod.mesh.TileMesh>();var compactSlots=new ArrayList<PackedArena.Slot>();
        budget.setLimit(2L*1024*1024);
        for(int i=0;i<2;i++) {
            dev.faraway.k7q4m9.lod.mesh.TileMesh.Writer writer=new dev.faraway.k7q4m9.lod.mesh.QuadEncoder(new TileKey(468739+i,0,i==0?2:4,2));
            writer.quad(3,0,0,0,64,1,64,writer.color(i==0?0xff0000:0x0000ff,255,3));
            if(i==0)writer.quad(3,0,0,0,16,1,16,writer.color(0xff0000,255,3),writer.color(0x00ff00,255,3),writer.color(0x0000ff,255,3),writer.color(0xffffff,255,3));
            var mesh=writer.finish(new TileKey(468739+i,0,i==0?2:4,2),new byte[0],new byte[0],0,1).prepareUpload(()->false);meshes.add(mesh);
            var slot=arena.upload(mesh);slot.hiZId=i;compactSlots.add(slot);if(mesh.upload().compact==null||mesh.upload().compact.data().remaining()!=(i==0?16:8))throw new AssertionError("Expected an 8-byte quad");
        }
        budget.setLimit(128L*1024*1024);
        var target=new TextureTarget("Compact quad check",32,32,GpuFormat.RGBA8_UNORM,GpuFormat.D32_FLOAT);
        var light=new TextureTarget("Compact quad sampler",16,16,GpuFormat.RGBA8_UNORM,null);
        var device=RenderSystem.getDevice();var buffers=new ArrayList<GpuBuffer>();
        var sampler=device.createSampler(com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,com.mojang.renderpearl.api.textures.FilterMode.NEAREST,com.mojang.renderpearl.api.textures.FilterMode.NEAREST,1,OptionalDouble.empty());
        try(var stack=org.lwjgl.system.MemoryStack.stackPush()) {
            var camera=new CameraRenderState();camera.pos=new Vec3(meshes.getFirst().key().originX(),0,0);camera.viewRotationMatrix.identity();
            var projection=stack.malloc(64);new Matrix4f().zero().m00(1f/64).m21(1f/32).m30(-1).m31(-1).m32(.75f).m33(1).get(0,projection);
            var dynamic=stack.calloc(160);new Matrix4f().get(0,dynamic);new Matrix4f().setColumn(2,new org.joml.Vector4f(0,2,1,1)).get(64,dynamic);for(int i=0;i<4;i++)dynamic.putFloat(128+i*4,1);
            var coverage=stack.calloc(VanillaCoverage.BYTES);var materials=stack.calloc(dev.faraway.k7q4m9.lod.mesh.TextureMaterial.MATERIAL_UNIFORM_BYTES);
            buffers.add(device.createBuffer(()->"Compact transform",GpuBuffer.USAGE_UNIFORM|GpuBuffer.USAGE_COPY_DST,dynamic));buffers.add(device.createBuffer(()->"Compact projection",GpuBuffer.USAGE_UNIFORM,projection));buffers.add(device.createBuffer(()->"Compact coverage",GpuBuffer.USAGE_UNIFORM,coverage));buffers.add(device.createBuffer(()->"Compact materials",GpuBuffer.USAGE_UNIFORM,materials));
            var settings=dev.faraway.k7q4m9.client.LodSettings.class;var current=settings.getDeclaredField("current");current.setAccessible(true);var previous=current.get(null);
            var config=net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("faraway-lod.properties");Files.writeString(config,"vertexFetch="+(pull?"PROGRAMMABLE":"INSTANCED")+"\ngpuBackfaceCulling=false\n");var load=settings.getDeclaredMethod("load");load.setAccessible(true);current.set(null,load.invoke(null));
            try {
                for(int frame=0;frame<5;frame++) {
                    geometry.beginFrame();if(frame==0)hiz.counters.begin(hiz,new long[]{100,200},budget);
                    // Exceed the initial 16-tile command capacity after the first draw. Growth
                    // happens inside the next render pass, while uploads remain outside it.
                    if(frame==1)for(int i=0;i<800;i++){
                        long deadline=System.nanoTime()+5_000_000_000L;
                        for(;;)try{compactSlots.add(arena.upload(meshes.getFirst()));break;}catch(GeometryArena.Growing copying){geometry.beginFrame();if(System.nanoTime()>deadline)throw new AssertionError("Packed growth stalled");}
                    }
                    if(arena.pages.size()!=1)throw new AssertionError("Independent growth must preserve a single packed page");
                    if(frame==2){camera.projectionMatrix.set(new Matrix4f().zero().m00(1f/64).m21(1f/32).m30(-1).m31(-1).m32(.75f).m33(1));hiz.paintEnabled=true;
                        if(!hiz.begin((GlTexture)target.getDepthTexture(),32,32,camera,List.of(new AABB(camera.pos.x,0,0,camera.pos.x+64,1,64),new AABB(camera.pos.x+64,0,0,camera.pos.x+128,1,64)),budget))throw new AssertionError("Hi-Z setup unavailable in compact integration check");
                        var visibility=stack.ints(0,1);int oldCopy=glGetInteger(GL_COPY_WRITE_BUFFER_BINDING);try{glBindBuffer(GL_COPY_WRITE_BUFFER,((GlBuffer)hiz.visibilityBuffer()).handle());glBufferSubData(GL_COPY_WRITE_BUFFER,0,visibility);}finally{glBindBuffer(GL_COPY_WRITE_BUFFER,oldCopy);}
                    }
                    var encoder=device.createCommandEncoder();
                    try(var pass=encoder.createRenderPass(()->"Persistent indexed multi-draw",target.getColorTextureView(),Optional.of(new org.joml.Vector4f(0)),target.getDepthTextureView(),OptionalDouble.of(0))) {
                        pass.setPipeline(pipeline);pass.setUniform("DynamicTransforms",buffers.get(0));pass.setUniform("Projection",buffers.get(1));pass.setUniform("FarAwayCoverage",buffers.get(2));pass.setUniform("FarAwayMaterials",buffers.get(3));pass.setUniform("PackedCamera",arena.cameraUniform(camera));pass.setUniform("Sampler0",light.getColorTextureView(),sampler);pass.setUniform("Sampler2",light.getColorTextureView(),sampler);
                        {compactSlots.get(0).visible=frame!=1;compactSlots.get(1).visible=true;if(compactSlots.getFirst().page.draw(pass,hiz,camera,false)!=1)throw new AssertionError("Packed page must use one API draw");}
                    }
                    encoder.submit();geometry.flushRetiredCommands();
                    if(frame==0){hiz.counters.finish(null);long deadline=System.nanoTime()+2_000_000_000L;while(hiz.counters.snapshot()==null&&System.nanoTime()<deadline){hiz.counters.begin(hiz,null,budget);Thread.sleep(2);}var result=hiz.counters.snapshot();if(result==null||result.preTriangles()!=6||result.postTriangles()!=6||result.preSamples()!=300)throw new AssertionError("GPU face weights were not counted: "+result);}
                    var pixels=stack.malloc(32*32*4);int previousTexture=glGetInteger(GL_TEXTURE_BINDING_2D);try{glBindTexture(GL_TEXTURE_2D,((GlTexture)target.getColorTexture()).glId());glGetTexImage(GL_TEXTURE_2D,0,GL_RGBA,GL_UNSIGNED_BYTE,pixels);}finally{glBindTexture(GL_TEXTURE_2D,previousTexture);}
                    int left=(16*32+8)*4,right=(16*32+24)*4;
                    if(frame!=1 && frame!=2 && (Byte.toUnsignedInt(pixels.get(left))!=255||Byte.toUnsignedInt(pixels.get(left+3))!=255) || Byte.toUnsignedInt(pixels.get(right+2))!=255)throw new AssertionError("DrawID/baseInstance/tile palette mismatch, programmable="+pull+", frame="+frame);
                    if((frame==1||frame==2) && pixels.get(left+3)!=0)throw new AssertionError("Invisible tile retained a stale command");
                    if(frame!=1 && frame!=2){int gradient=(4*32+2)*4;if(Byte.toUnsignedInt(pixels.get(gradient))>=100 || Byte.toUnsignedInt(pixels.get(gradient+1))<30 || Byte.toUnsignedInt(pixels.get(gradient+2))<30)throw new AssertionError("Four-corner tint was lost or a uniform-color descriptor was used");}
                    if(frame==2){if(true){var page=compactSlots.getFirst().page;var values=stack.malloc(8);int previousCopy=glGetInteger(GL_COPY_READ_BUFFER_BINDING);try{glBindBuffer(GL_COPY_READ_BUFFER,((GlBuffer)page.commands).handle());glGetBufferSubData(GL_COPY_READ_BUFFER,page.groupCapacity*20L+4,values);if(values.getInt(0)!=2)throw new AssertionError("Paint must retain both hidden quad instances");glGetBufferSubData(GL_COPY_READ_BUFFER,page.groupCapacity*20L+24,values);if(values.getInt(0)!=0)throw new AssertionError("Paint must not include the visible tile");}finally{glBindBuffer(GL_COPY_READ_BUFFER,previousCopy);}}hiz.end();}

                }
                checkClippedView(pipeline,arena,hiz,camera,compactSlots.getFirst(),target,light,sampler,buffers);
                if(true) {
                    // Terrain, sample-colored water and masked/material-mapped planes share one draw.
                    var waterWriter=new dev.faraway.k7q4m9.lod.mesh.QuadEncoder(meshes.getFirst().key());waterWriter.water(0,3,0,32,64,0xff0000);
                    int[] waterColors=new int[32*32];Arrays.fill(waterColors,0x00ff00);
                    var waterMesh=meshes.getFirst().append(waterWriter.finish(meshes.getFirst().key(),new byte[0],new byte[0],3,3).withWaterColors(new dev.faraway.k7q4m9.lod.mesh.TileMesh.WaterColors(32,waterColors))).prepareUpload(()->false);meshes.add(waterMesh);
                    PackedArena.Slot waterSlot;for(;;)try{waterSlot=arena.upload(waterMesh);break;}catch(GeometryArena.Growing waiting){geometry.beginFrame();}compactSlots.add(waterSlot);
                    checkClippedView(pipeline,arena,hiz,camera,waterSlot,target,light,sampler,buffers);
                    for(boolean canopy:new boolean[]{false,true})for(int bits:new int[]{0,8,16}){
                        byte[] rgba=new byte[16*16*4],ids=new byte[16*16*bits/8];
                        for(int z=0;z<16;z++)for(int x=0;x<16;x++){int i=z*16+x;rgba[i*4+2]=(byte)255;rgba[i*4+3]=(byte)(x<12?255:0);if(bits>0)ids[i*(bits/8)]=(byte)(x>=8?1:0);}
                        int[] tints=canopy?new int[16*16*2]:new int[0];
                        if(canopy)for(int z=0;z<16;z++)for(int x=0;x<16;x++){int i=z*16+x;tints[i*2]=0x804020;tints[i*2+1]=((x<8?255:128)<<24)|0x408020;}
                        int canopyDescriptor=(1<<24)|(7<<16)|512;
                        var material=new dev.faraway.k7q4m9.lod.tiles.PlaneTile.Materials(ids,canopy?(bits==0?new int[]{canopyDescriptor}:new int[]{canopyDescriptor,canopyDescriptor}):(bits==0?new int[]{256}:new int[]{256,768}),bits,tints);
                        var planeMesh=dev.faraway.k7q4m9.lod.mesh.TileMesh.plane(new dev.faraway.k7q4m9.lod.tiles.PlaneTile(meshes.get(1).key(),4,16,rgba,material)).prepareUpload(()->false);meshes.add(planeMesh);
                        PackedArena.Slot planeSlot;for(;;)try{planeSlot=arena.upload(planeMesh);break;}catch(GeometryArena.Growing waiting){geometry.beginFrame();}compactSlots.add(planeSlot);
                        if(!canopy&&bits==0)checkClippedView(pipeline,arena,hiz,camera,planeSlot,target,light,sampler,buffers);
                        geometry.beginFrame();arena.clearVisible();waterSlot.visible=true;planeSlot.visible=true;if(waterSlot.frameCount!=2)throw new AssertionError("A terrain/water tile must retain both coordinate frames");
                        var mat=new Matrix4f().zero().m03(0).m33(1);mat.setColumn(0,new org.joml.Vector4f(0,0,0,0));mat.setColumn(2,new org.joml.Vector4f(0,0,1,1));mat.get(64,dynamic);
                        var encoder=device.createCommandEncoder();encoder.writeToBuffer(buffers.get(0).slice(),dynamic.duplicate().position(0));encoder.clearColorTexture(light.getColorTexture(),new org.joml.Vector4f(1));
                        try(var pass=encoder.createRenderPass(()->"Unified surface batch",target.getColorTextureView(),Optional.of(new org.joml.Vector4f(0)),target.getDepthTextureView(),OptionalDouble.of(0))){
                            pass.setPipeline(pipeline);pass.setUniform("DynamicTransforms",buffers.get(0));pass.setUniform("Projection",buffers.get(1));pass.setUniform("FarAwayCoverage",buffers.get(2));pass.setUniform("FarAwayMaterials",buffers.get(3));pass.setUniform("PackedCamera",arena.cameraUniform(camera));pass.setUniform("Sampler0",light.getColorTextureView(),sampler);pass.setUniform("Sampler2",light.getColorTextureView(),sampler);
                            if(arena.pages.size()!=1||planeSlot.page.draw(pass,hiz,camera,false)!=1)throw new AssertionError("All surface types must share one API draw");
                        }encoder.submit();var pixels=BufferUtils.createByteBuffer(32*32*4);int oldTexture=glGetInteger(GL_TEXTURE_BINDING_2D);
                        try{glBindTexture(GL_TEXTURE_2D,((GlTexture)target.getColorTexture()).glId());glGetTexImage(GL_TEXTURE_2D,0,GL_RGBA,GL_UNSIGNED_BYTE,pixels);}finally{glBindTexture(GL_TEXTURE_2D,oldTexture);}
                        for(int[] sample:new int[][]{{3,0x00ff00},{12,0xff0000},{20,canopy?0x408020:0xffffff},{26,canopy?0x606020:bits==0?0xffffff:0x0000ff}}){int pos=(16*32+sample[0])*4,rgb=(Byte.toUnsignedInt(pixels.get(pos))<<16)|(Byte.toUnsignedInt(pixels.get(pos+1))<<8)|Byte.toUnsignedInt(pixels.get(pos+2));if(rgb!=sample[1]||Byte.toUnsignedInt(pixels.get(pos+3))!=255)throw new AssertionError("Unified material mismatch: canopy="+canopy+", pull="+pull+", bits="+bits+", x="+sample[0]+", rgb="+Integer.toHexString(rgb));}
                        if(pixels.get((16*32+30)*4+3)!=0)throw new AssertionError("Unified plane mask was lost");planeSlot.close();
                    }
                }
                dev.faraway.k7q4m9.diagnostics.Diagnostics.configure(false,5);
                try{
                    hiz.counters.begin(hiz,new long[]{1},budget);
                    if(hiz.counters.collecting()||hiz.counters.due())throw new AssertionError("Diagnostics Off must suppress counter work");
                    if(!hiz.begin((GlTexture)target.getDepthTexture(),32,32,camera,List.of(new AABB(camera.pos.x,0,0,camera.pos.x+64,1,64)),budget))throw new AssertionError("Diagnostics Off must preserve actual Hi-Z culling");
                    hiz.end();
                }finally{dev.faraway.k7q4m9.diagnostics.Diagnostics.configure(true,5);}
                checkSurfaceAppearance(pipeline,geometry,hiz,camera,meshes.getFirst().key(),light,sampler);
                if(true) {
                    // Reuse a tile ID with fewer groups, leaving a stale template in a hole.
                    var writer=new dev.faraway.k7q4m9.lod.mesh.QuadEncoder(meshes.getFirst().key());
                    writer.quad(3,0,4,0,32,1,32,writer.color(0xff0000,255,3));
                    writer.quad(3,0,8,0,32,1,32,writer.color(0xff0000,255,3));
                    var mesh=writer.finish(meshes.getFirst().key(),new byte[0],new byte[0],0,1).prepareUpload(()->false);meshes.add(mesh);
                    var removed=arena.upload(mesh);compactSlots.add(removed);
                    var keeper=arena.upload(meshes.get(1));compactSlots.add(keeper);
                    int staleGroup=removed.group+1,oldTile=removed.tile;
                    while(keeper.group<=staleGroup){keeper=arena.upload(meshes.get(1));compactSlots.add(keeper);}
                    removed.close();
                    var replacement=arena.upload(meshes.get(1));compactSlots.add(replacement);
                    if(removed.groupCount!=2||replacement.tile!=oldTile||replacement.group!=staleGroup-1)throw new AssertionError("Expected tile ID and partial group-range reuse");
                    geometry.beginFrame();arena.clearVisible();replacement.visible=true;
                    var encoder=device.createCommandEncoder();
                    try(var pass=encoder.createRenderPass(()->"Recycled group check",target.getColorTextureView(),Optional.of(new org.joml.Vector4f(0)),target.getDepthTextureView(),OptionalDouble.of(0))) {
                        pass.setPipeline(pipeline);pass.setUniform("DynamicTransforms",buffers.get(0));pass.setUniform("Projection",buffers.get(1));pass.setUniform("FarAwayCoverage",buffers.get(2));pass.setUniform("FarAwayMaterials",buffers.get(3));pass.setUniform("PackedCamera",arena.cameraUniform(camera));pass.setUniform("Sampler0",light.getColorTextureView(),sampler);pass.setUniform("Sampler2",light.getColorTextureView(),sampler);
                        replacement.page.draw(pass,hiz,camera,false);
                    }
                    encoder.submit();var value=stack.malloc(4);int oldCopy=glGetInteger(GL_COPY_READ_BUFFER_BINDING);
                    try{glBindBuffer(GL_COPY_READ_BUFFER,((GlBuffer)replacement.page.commands).handle());glGetBufferSubData(GL_COPY_READ_BUFFER,staleGroup*20L+4,value);if(value.getInt(0)!=0)throw new AssertionError("Freed group revived when its tile ID was reused");}finally{glBindBuffer(GL_COPY_READ_BUFFER,oldCopy);}
                }
                var leafWriter=new dev.faraway.k7q4m9.lod.mesh.QuadEncoder(meshes.getFirst().key());leafWriter.quad(3,0,4,0,1,1,1,leafWriter.color(0x00ff00,8,3));
                var leafMesh=leafWriter.finish(meshes.getFirst().key(),new byte[0],new byte[0],4,5).prepareUpload(()->false);meshes.add(leafMesh);var leafSlot=arena.upload(leafMesh);compactSlots.add(leafSlot);
                for(boolean cull:new boolean[]{true,false}){
                    Files.writeString(config,"vertexFetch="+(pull?"PROGRAMMABLE":"INSTANCED")+"\nopaqueLeaves=true\ngpuBackfaceCulling="+cull+"\n");current.set(null,load.invoke(null));geometry.beginFrame();arena.clearVisible();leafSlot.visible=true;
                    var encoder=device.createCommandEncoder();
                    try(var pass=encoder.createRenderPass(()->"Unified leaf face culling",target.getColorTextureView(),Optional.of(new org.joml.Vector4f(0)),target.getDepthTextureView(),OptionalDouble.of(0))){pass.setPipeline(pipeline);pass.setUniform("DynamicTransforms",buffers.get(0));pass.setUniform("Projection",buffers.get(1));pass.setUniform("FarAwayCoverage",buffers.get(2));pass.setUniform("FarAwayMaterials",buffers.get(3));pass.setUniform("PackedCamera",arena.cameraUniform(camera));pass.setUniform("Sampler0",light.getColorTextureView(),sampler);pass.setUniform("Sampler2",light.getColorTextureView(),sampler);leafSlot.page.draw(pass,hiz,camera,false);}encoder.submit();
                    var value=BufferUtils.createByteBuffer(4);int oldCopy=glGetInteger(GL_COPY_READ_BUFFER_BINDING);try{glBindBuffer(GL_COPY_READ_BUFFER,((GlBuffer)leafSlot.page.commands).handle());glGetBufferSubData(GL_COPY_READ_BUFFER,leafSlot.group*20L+4,value);if(value.getInt(0)!=(cull?0:1))throw new AssertionError("Opaque leaves must follow the shared GPU backface toggle");}finally{glBindBuffer(GL_COPY_READ_BUFFER,oldCopy);}
                }
            }finally{current.set(null,previous);Files.deleteIfExists(config);}
        }finally{for(var slot:compactSlots)slot.close();for(var mesh:meshes)mesh.releaseUpload();hiz.close();for(var b:buffers)b.close();target.destroyBuffers();light.destroyBuffers();sampler.close();dev.faraway.k7q4m9.lod.mesh.MeshUpload.compactSupported=old;}
        geometry.flushRetiredCommands();RenderSystem.getDevice().createCommandEncoder().submit();glFinish();RenderSystem.executePendingTasks();
        if(budget.used()!=0)throw new AssertionError("Arena leaked GPU reservations: "+budget.used());
    }

    private static void checkClippedView(com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline pipeline,PackedArena arena,HiZ hiz,CameraRenderState camera,PackedArena.Slot source,TextureTarget target,TextureTarget light,com.mojang.renderpearl.api.textures.GpuSampler sampler,List<GpuBuffer> uniforms){
        int quads=source.page.qAt,colors=source.page.aAt,appearances=source.page.apAt;ByteBuffer reference=null;
        try{
            for(boolean clipped:new boolean[]{false,true}){
                arena.beginFrame();
                var clips=clipped?List.of(new dev.faraway.k7q4m9.lod.generation.TileTransitions.Clip(8,0,64,8),new dev.faraway.k7q4m9.lod.generation.TileTransitions.Clip(0,8,64,64)):List.of(dev.faraway.k7q4m9.lod.generation.TileTransitions.Clip.full(source.key));
                source.commitViews(source.prepareViews(clips));arena.clearVisible();source.selectVisible(0);
                var encoder=RenderSystem.getDevice().createCommandEncoder();
                try(var pass=encoder.createRenderPass(()->"Progressive clipped mesh views",target.getColorTextureView(),Optional.of(new org.joml.Vector4f(0)),target.getDepthTextureView(),OptionalDouble.of(0))){
                    pass.setPipeline(pipeline);pass.setUniform("DynamicTransforms",uniforms.get(0));pass.setUniform("Projection",uniforms.get(1));pass.setUniform("FarAwayCoverage",uniforms.get(2));pass.setUniform("FarAwayMaterials",uniforms.get(3));pass.setUniform("PackedCamera",arena.cameraUniform(camera));pass.setUniform("Sampler0",light.getColorTextureView(),sampler);pass.setUniform("Sampler2",light.getColorTextureView(),sampler);
                    if(source.page.draw(pass,hiz,camera,false)!=1)throw new AssertionError("Clipped views must share one API draw");
                }encoder.submit();
                var pixels=BufferUtils.createByteBuffer(32*32*4);int binding=glGetInteger(GL_TEXTURE_BINDING_2D);try{glBindTexture(GL_TEXTURE_2D,((GlTexture)target.getColorTexture()).glId());glGetTexImage(GL_TEXTURE_2D,0,GL_RGBA,GL_UNSIGNED_BYTE,pixels);}finally{glBindTexture(GL_TEXTURE_2D,binding);}
                if(reference==null)reference=pixels;else for(int y=0;y<32;y++)for(int x=0;x<32;x++){
                    double localX=(x+.5)*4-(source.key.originX()-camera.pos.x),localZ=(y+.5)*2-(source.key.originZ()-camera.pos.z);boolean hole=localX>=0&&localX<8&&localZ>=0&&localZ<8;int at=(y*32+x)*4;
                    if(hole){if(pixels.get(at+3)!=0)throw new AssertionError("Coarse mesh still covers ready child region");}
                    else for(int c=0;c<4;c++)if(Math.abs(Byte.toUnsignedInt(reference.get(at+c))-Byte.toUnsignedInt(pixels.get(at+c)))>1)throw new AssertionError("Clipping changed remaining geometry/UV/tint at "+x+","+y+" channel="+c);
                }
            }
            if(source.page.qAt!=quads||source.page.aAt!=colors||source.page.apAt!=appearances)throw new AssertionError("Clipped views must not duplicate quad/color/appearance data");
        }finally{source.commitViews(List.of(source));arena.clearVisible();}
    }

    /** Compare the same sampled surface through the actual heightmap builder and a flat plane. */
    private static void checkSurfaceAppearance(com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline pipeline,GeometryArena geometry,HiZ hiz,CameraRenderState camera,TileKey key,TextureTarget light,com.mojang.renderpearl.api.textures.GpuSampler lightSampler){
        var device=RenderSystem.getDevice();var arena=geometry.packed;
        var target=new TextureTarget("Surface equivalence",32,32,GpuFormat.RGBA8_UNORM,GpuFormat.D32_FLOAT);
        int side=key.blocks()/key.spacing(),stride=side+2;
        var samples=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[stride*stride];
        for(int z=-1;z<=side;z++)for(int x=-1;x<=side;x++)samples[(z+1)*stride+x+1]=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)101,(short)0,0,0x204020+((x+1)*5<<16)+((z+1)*4<<8),0,true,false,0,0);
        boolean[] blending={false};
        var sampler=new dev.faraway.k7q4m9.world.SurfaceGridSampler(){
            public boolean biomeBlendEnabled(int spacing){return blending[0];}
            public int minY(){return 0;}public int maxY(){return 128;}public int seaLevel(){return 4;}
            public SurfaceSample[] sampleRegion(int x,int z,int w,int h,int s,java.util.function.BooleanSupplier c){throw new AssertionError("Comparison must reuse samples");}
        };
        var materials=BufferUtils.createByteBuffer(dev.faraway.k7q4m9.lod.mesh.TextureMaterial.MATERIAL_UNIFORM_BYTES);
        for(int material:new int[]{0,7}){
            materials.putFloat(material*16+8,1).putFloat(material*16+12,1);
            int p=254*16+material*16;materials.putInt(p,0).putInt(p+4,4).putInt(p+8,4).putInt(p+12,1<<3);
        }
        for(int i=0;i<4;i++){int p=254*32+i*16;materials.putInt(p,new int[]{0,1,2,4}[i]<<9).putInt(p+4,i+1);}
        var projection=BufferUtils.createByteBuffer(64);var dynamic=BufferUtils.createByteBuffer(160);
        new Matrix4f().get(0,dynamic);new Matrix4f().setColumn(0,new org.joml.Vector4f(1,0,0,1)).setColumn(1,new org.joml.Vector4f(.1f,.2f,.3f,0)).setColumn(2,new org.joml.Vector4f(100,0,1,1)).get(64,dynamic);
        for(int i=0;i<4;i++)dynamic.putFloat(128+i*4,i==3?1:1-i*.1f);
        try(var atlas=device.createTexture("Colored mip/alpha atlas",com.mojang.renderpearl.api.textures.GpuTexture.USAGE_TEXTURE_BINDING|com.mojang.renderpearl.api.textures.GpuTexture.USAGE_COPY_DST,GpuFormat.RGBA8_UNORM,16,16,1,5);
            var atlasView=device.createTextureView(atlas);
            var filtering=device.createSampler(com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,com.mojang.renderpearl.api.textures.FilterMode.LINEAR,com.mojang.renderpearl.api.textures.FilterMode.NEAREST,1,OptionalDouble.of(4));
            var transform=device.createBuffer(()->"Surface transform",GpuBuffer.USAGE_UNIFORM|GpuBuffer.USAGE_COPY_DST,dynamic);
            var proj=device.createBuffer(()->"Surface projection",GpuBuffer.USAGE_UNIFORM|GpuBuffer.USAGE_COPY_DST,64);
            var coverage=device.createBuffer(()->"Surface coverage",GpuBuffer.USAGE_UNIFORM,BufferUtils.createByteBuffer(VanillaCoverage.BYTES));
            var materialBuffer=device.createBuffer(()->"Surface materials",GpuBuffer.USAGE_UNIFORM,materials)){
            var texels=BufferUtils.createByteBuffer(16*16*4);for(int y=0;y<16;y++)for(int x=0;x<16;x++)texels.put((byte)(64+x*10)).put((byte)(80+y*9)).put((byte)(220-x*7)).put((byte)((x+y)%5==0?0:(x+y)%3==0?128:255));texels.flip();
            int previous=glGetInteger(GL_TEXTURE_BINDING_2D);try{glBindTexture(GL_TEXTURE_2D,((GlTexture)atlas).glId());glTexSubImage2D(GL_TEXTURE_2D,0,0,0,16,16,GL_RGBA,GL_UNSIGNED_BYTE,texels);glGenerateMipmap(GL_TEXTURE_2D);}finally{glBindTexture(GL_TEXTURE_2D,previous);}
            for(boolean leaves:new boolean[]{false,true})for(boolean blendedOrOpaque:new boolean[]{false,true}){
                blending[0]=blendedOrOpaque;
                var grid=dev.faraway.k7q4m9.lod.mesh.SurfaceAppearance.fromSamples(key,samples,blendedOrOpaque);
                dev.faraway.k7q4m9.lod.mesh.TileMesh mesh;
                int[] canopy=new int[0];int descriptor=512;
                if(leaves){
                    var writer=new dev.faraway.k7q4m9.lod.mesh.QuadEncoder(key);writer.quad(3,0,111,0,key.blocks(),1,key.blocks(),writer.color(0x509040,8,3));mesh=writer.finish(key,new byte[0],new byte[0],112,112);
                    canopy=new int[side*side*2];int[] heights=new int[side*side];Arrays.fill(heights,112);grid=grid.withCanopyY(heights);descriptor|=(1<<24)|(7<<16);
                    for(int i=0;i<side*side;i++){canopy[2*i]=0x204020;canopy[2*i+1]=0xff509040;}
                }else mesh=new dev.faraway.k7q4m9.lod.mesh.HeightmapMeshBuilder().buildStepped(dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns.fromSamples(key,sampler,()->false,blendedOrOpaque,samples),()->false,true,dev.faraway.k7q4m9.lod.mesh.TileMesh.Format.PACKED_QUADS);
                byte[] rgba=new byte[side*side*4];for(int i=0;i<side*side;i++){int rgb=samples[(i/side+1)*stride+i%side+1].color();rgba[4*i]=0x33;rgba[4*i+1]=0x22;rgba[4*i+2]=0x11;rgba[4*i+3]=(byte)255;}
                var planeData=leaves?new dev.faraway.k7q4m9.lod.tiles.PlaneTile(key,4,side,rgba,new dev.faraway.k7q4m9.lod.tiles.PlaneTile.Materials(new byte[0],new int[]{descriptor},0,canopy,grid)):new dev.faraway.k7q4m9.lod.tiles.PlaneTile(key,4,side,rgba).withMaterials(samples,sampler,false,()->false);
                var plane=dev.faraway.k7q4m9.lod.mesh.TileMesh.plane(planeData);
                PackedArena.Slot blockSlot=null,planeSlot=null;
                try{
                    mesh.prepareUpload(()->false);plane.prepareUpload(()->false);blockSlot=arena.upload(mesh);planeSlot=arena.upload(plane);
                    dynamic.putFloat(64+44,blendedOrOpaque?1:0); // TextureMat[2].w: opaque leaves.
                    for(float extent:new float[]{4,17,64}){
                        new Matrix4f().zero().m00(2f/extent+.003f).m21(2f/extent+.002f).m03(.003f).m23(.002f).m30(-1).m31(-1).m32(.75f).m33(1).get(0,projection);
                        ByteBuffer reference=null;
                        for(var slot:List.of(blockSlot,planeSlot)){
                            geometry.beginFrame();arena.clearVisible();slot.visible=true;var encoder=device.createCommandEncoder();encoder.writeToBuffer(transform.slice(),dynamic.duplicate().position(0));encoder.writeToBuffer(proj.slice(),projection.duplicate().position(0));encoder.clearColorTexture(light.getColorTexture(),new org.joml.Vector4f(.8f,.9f,.7f,1));
                            try(var pass=encoder.createRenderPass(()->"Heightmap-plane equivalence",target.getColorTextureView(),Optional.of(new org.joml.Vector4f(0)),target.getDepthTextureView(),OptionalDouble.of(0))){pass.setPipeline(pipeline);pass.setUniform("DynamicTransforms",transform);pass.setUniform("Projection",proj);pass.setUniform("FarAwayCoverage",coverage);pass.setUniform("FarAwayMaterials",materialBuffer);pass.setUniform("PackedCamera",arena.cameraUniform(camera));pass.setUniform("Sampler0",atlasView,filtering);pass.setUniform("Sampler2",light.getColorTextureView(),lightSampler);if(slot.page.draw(pass,hiz,camera,false)!=1)throw new AssertionError("Shared appearance must not add draws");}encoder.submit();
                            var pixels=BufferUtils.createByteBuffer(32*32*4);int binding=glGetInteger(GL_TEXTURE_BINDING_2D);try{glBindTexture(GL_TEXTURE_2D,((GlTexture)target.getColorTexture()).glId());glGetTexImage(GL_TEXTURE_2D,0,GL_RGBA,GL_UNSIGNED_BYTE,pixels);}finally{glBindTexture(GL_TEXTURE_2D,binding);}
                            if(reference==null)reference=pixels;else{int visible=0;for(int i=0;i<pixels.capacity();i+=4)if(reference.get(i+3)!=0){visible++;for(int channel=0;channel<4;channel++)if(Math.abs(Byte.toUnsignedInt(reference.get(i+channel))-Byte.toUnsignedInt(pixels.get(i+channel)))>1)throw new AssertionError("Heightmap-plane appearance mismatch: leaves="+leaves+", blend/opaque="+blendedOrOpaque+", extent="+extent+", pixel="+(i/4)+", channel="+channel+", block="+Byte.toUnsignedInt(reference.get(i+channel))+", plane="+Byte.toUnsignedInt(pixels.get(i+channel)));}if(visible<100)throw new AssertionError("Surface comparison was empty");}
                        }
                    }
                }finally{if(blockSlot!=null)blockSlot.close();if(planeSlot!=null)planeSlot.close();mesh.releaseUpload();plane.releaseUpload();}
            }
        }finally{target.destroyBuffers();}
    }

    private static void checkPlannedLodDraw(com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline pipeline) {
        var device=RenderSystem.getDevice();
        var target=new TextureTarget("Planned LOD check",64,64,GpuFormat.RGBA8_UNORM,GpuFormat.D32_FLOAT);
        try(var stack=org.lwjgl.system.MemoryStack.stackPush()) {
            var first=new TileKey(-937500,937498,1,1);
            var second=new TileKey(-468749,468749,8,2);
            var data=stack.malloc(16);
            for(var square:List.of(new TileOutlines.Square(first,0),new TileOutlines.Square(second,3))) {
                long packed=TileOutlines.packPreviewTile(square);
                data.putInt((int)packed).putInt((int)(packed>>>32));
            }
            data.flip();
            var dynamic=stack.calloc(160);
            new Matrix4f().zero().m00(1f/64).m21(1f/32).m30(-1).m31(-1).m33(1).get(0,dynamic);
            new Matrix4f().setColumn(0,new org.joml.Vector4f(first.originX()>>4,first.originZ()>>4,0,0)).get(64,dynamic);
            for(int i=0;i<4;i++)dynamic.putFloat(128+i*4,1);
            var projection=stack.malloc(64);
            new Matrix4f().get(0,projection);
            var colors=stack.calloc(80).putInt(0,0x0000ff).putInt(12,0xffff00);
            try(var records=device.createBuffer(()->"Preview records",GpuBuffer.USAGE_VERTEX,data);
                var transform=device.createBuffer(()->"Preview transform",GpuBuffer.USAGE_UNIFORM,dynamic);
                var projectionBuffer=device.createBuffer(()->"Preview projection",GpuBuffer.USAGE_UNIFORM,projection);
                var palette=device.createBuffer(()->"Preview palette",GpuBuffer.USAGE_UNIFORM,colors)) {
                var encoder=device.createCommandEncoder();
                try(var pass=encoder.createRenderPass(()->"Preview instance check",target.getColorTextureView(),
                        Optional.of(new org.joml.Vector4f(0)),target.getDepthTextureView(),OptionalDouble.of(0))) {
                    pass.setPipeline(pipeline);
                    pass.setUniform("DynamicTransforms",transform);
                    pass.setUniform("Projection",projectionBuffer);
                    pass.setUniform("FarAwayLodColors",palette);
                    pass.setVertexBuffer(0,records.slice());
                    pass.draw(4,2,0,0);
                }
                encoder.submit();
                var pixels=stack.malloc(64*64*4);
                int previous=glGetInteger(GL_TEXTURE_BINDING_2D);
                try {
                    glBindTexture(GL_TEXTURE_2D,((GlTexture)target.getColorTexture()).glId());
                    glGetTexImage(GL_TEXTURE_2D,0,GL_RGBA,GL_UNSIGNED_BYTE,pixels);
                } finally { glBindTexture(GL_TEXTURE_2D,previous); }
                if(!hasPreviewColor(pixels,8,16,0x0000ff) || !hasPreviewColor(pixels,48,32,0xffff00))
                    throw new AssertionError("Packed preview instances must draw their own colored diagonals near the world edge");
            }
        } finally { target.destroyBuffers(); }
    }





    private static boolean hasPreviewColor(ByteBuffer pixels,int x,int y,int rgb) {
        for(int row=y-2;row<=y+2;row++)for(int column=x-2;column<=x+2;column++) {
            int i=(row*64+column)*4;
            int value=(Byte.toUnsignedInt(pixels.get(i))<<16) | (Byte.toUnsignedInt(pixels.get(i+1))<<8)
                | Byte.toUnsignedInt(pixels.get(i+2));
            if(value==rgb && Byte.toUnsignedInt(pixels.get(i+3))==255)return true;
        }
        return false;
    }


    private static void checkFrustumOutline() throws Exception {
        var mesh=new TileOutlines.FrustumOutlineMesh(0,0,65);
        mesh.add(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1),null,64);
        mesh.add(new dev.faraway.k7q4m9.lod.tiles.TileKey(1,0,1),null,67);
        var data=mesh.finish().order(ByteOrder.nativeOrder());
        if(data.remaining()!=20*16) throw new AssertionError("Tiles should connect both shared corners at different heights");
        var uploader=Class.forName("dev.faraway.k7q4m9.render.PreviewRenderer$GpuTile")
            .getDeclaredMethod("upload",ByteBuffer.class,int.class);
        uploader.setAccessible(true);
        try(var buffer=(GpuBuffer)uploader.invoke(null,data,GpuBuffer.USAGE_VERTEX)) {
            if(data.remaining()/16!=20) throw new AssertionError("Uploading an outline must preserve its vertex count for drawing");
        }
        for(int at=0;at<data.remaining();at+=16) {
            if(data.getFloat(at+4)<65) throw new AssertionError("No outline vertex may drop below world sea level");
        }
        for(int at=16*16;at<data.remaining();at+=32) {
            if(data.getFloat(at)!=32 || data.getFloat(at+16)!=32 || data.getFloat(at+8)!=data.getFloat(at+24)
                || data.getFloat(at+4)!=65 || data.getFloat(at+20)!=67)
                throw new AssertionError("Frustum corner joins must be vertical and meet both actual edges");
        }
    }

    private static void checkVanillaSeam() {
        var east=net.minecraft.core.Direction.EAST;
        var full=new VanillaSeamMesh.Face(net.minecraft.world.phys.shapes.Shapes.block(),0x03ffffff);
        var air=new VanillaSeamMesh.Face(net.minecraft.world.phys.shapes.Shapes.empty(),0);
        var unedited=new VanillaSeamMesh(List.of());
        unedited.addColumn(0,3,east,64,64,60,false,0x01719850,-1,y -> full);
        if(unedited.data().hasRemaining()) throw new AssertionError("Matching solid columns must share no exposed face");

        var edited=new VanillaSeamMesh(List.of());
        edited.addColumn(0,3,east,64,64,60,false,0x01719850,-1,y -> y==62?air:full);
        var vertices=edited.data().order(ByteOrder.nativeOrder());
        if(vertices.remaining()!=96 || vertices.getFloat(0)!=0
            || vertices.getFloat(4)!=62 || vertices.getFloat(20)!=63)
            throw new AssertionError("Removing a border block below the top must expose precisely that LOD face");

        var half=new VanillaSeamMesh.Face(net.minecraft.world.phys.shapes.Shapes.box(0,0,0,1,.5,1),0x03ffffff);
        var slab=new VanillaSeamMesh(List.of());
        slab.addColumn(0,3,east,64,64,60,false,0x01719850,-1,y -> y==63?half:full);
        var slabVertices=slab.data().order(ByteOrder.nativeOrder());
        if(slabVertices.remaining()!=96 || slabVertices.getFloat(4)!=63.5 || slabVertices.getFloat(20)!=64)
            throw new AssertionError("The shared face must respect partial vanilla block geometry");
    }


    public static void run(Path report)throws Exception {
        type=Class.forName("dev.faraway.k7q4m9.render.HiZ",true,RenderSystem.class.getClassLoader());
        var ctor=type.getDeclaredConstructor();ctor.setAccessible(true);Object hiz=ctor.newInstance();
        var paintEnabled=type.getDeclaredField("paintEnabled");paintEnabled.setAccessible(true);paintEnabled.set(hiz,true);
        var target=new TextureTarget("Hi-Z correctness check",63,35,GpuFormat.RGBA8_UNORM,GpuFormat.D32_FLOAT);
        int old=glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        GpuBuffer input=null;
        try {
            var encoder=RenderSystem.getDevice().createCommandEncoder();encoder.clearDepthTexture(target.getDepthTexture(),.5);encoder.submit();
            var zeroToOne=RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
            var camera=new CameraRenderState();camera.viewRotationMatrix.identity();camera.projectionMatrix.setPerspective((float)Math.toRadians(70),63f/35,90_000_000f,.05f,zeroToOne);
            checkQuadPipelines();
            int cases=0;
            for(var origin:List.of(Vec3.ZERO,new Vec3(29_999_900,100,-29_999_900))) {
                camera.pos=origin;
                var boxes=List.of(new AABB(-.1,-.1,-100,.1,.1,-90),new AABB(-.001,-.001,-.08,.001,.001,-.06),new AABB(-1,-1,1,1,1,2),new AABB(-1,-1,-1,1,1,1),new AABB(-100,-1,-10,1,1,-9),new AABB(-1,-1,-60_000_000,1,1,-59_999_990));
                boxes=boxes.stream().map(b->b.move(origin)).toList();
                if(!(boolean)invoke(hiz,"begin",new Class[]{GlTexture.class,int.class,int.class,CameraRenderState.class,List.class,ByteBudget.class},target.getDepthTexture(),63,35,camera,boxes,new ByteBudget(128L*1024*1024)))throw new AssertionError("Hi-Z inactive");
                var field=type.getDeclaredField("frame");field.setAccessible(true);var frame=field.get(hiz);var visible=frame.getClass().getDeclaredField("visible");visible.setAccessible(true);
                glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);glBindBuffer(GL_SHADER_STORAGE_BUFFER,((GlBuffer)visible.get(frame)).handle());
                int[] flags=new int[6];glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,0,flags);
                if(!Arrays.equals(flags,new int[]{0,1,1,1,0,0}))throw new AssertionError("Visibility "+Arrays.toString(flags)+" at "+origin);
                var first=BufferUtils.createIntBuffer(2).put(new int[]{0,6}).flip();var counts=BufferUtils.createIntBuffer(2).put(new int[]{6,6}).flip();var base=BufferUtils.createIntBuffer(2).put(new int[]{0,0}).flip();PointerBuffer offsets=BufferUtils.createPointerBuffer(2).put(0).put(24).flip();var ids=BufferUtils.createIntBuffer(2).put(new int[]{0,1}).flip();
                var args=(GpuBufferSlice)invoke(hiz,"queue",new Class[]{IntBuffer.class,IntBuffer.class,IntBuffer.class,PointerBuffer.class,IntBuffer.class,boolean.class,int.class},first,counts,base,offsets,ids,true,2);
                var water=(GpuBufferSlice)invoke(hiz,"queue",new Class[]{IntBuffer.class,IntBuffer.class,IntBuffer.class,PointerBuffer.class,IntBuffer.class,boolean.class,int.class},first,counts,base,offsets,ids,false,1);
                var quadFirst=BufferUtils.createIntBuffer(2).put(new int[]{5,9}).flip();
                var quadCounts=BufferUtils.createIntBuffer(2).put(new int[]{3,7}).flip();
                var quads=(GpuBufferSlice)invoke(hiz,"queue",new Class[]{IntBuffer.class,IntBuffer.class,IntBuffer.class,PointerBuffer.class,IntBuffer.class,boolean.class,int.class,boolean.class},quadFirst,quadCounts,base,offsets,ids,false,2,true);
                invoke(hiz,"filterCommands",new Class[]{});glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);glBindBuffer(GL_SHADER_STORAGE_BUFFER,((GlBuffer)args.buffer()).handle());
                int[] words=new int[10];glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,args.offset(),words);if(words[0]!=0||words[5]!=6||words[7]!=6)throw new AssertionError("Indirect commands "+Arrays.toString(words));
                glBindBuffer(GL_SHADER_STORAGE_BUFFER,((GlBuffer)quads.buffer()).handle());int[] quadWords=new int[8];glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,quads.offset(),quadWords);
                if(!Arrays.equals(quadWords,new int[]{0,3,0,5,6,7,0,9}))throw new AssertionError("Quad indirect instance ranges must survive Hi-Z filtering "+Arrays.toString(quadWords));
                var paint=(GpuBufferSlice)invoke(hiz,"painted",new Class[]{GpuBufferSlice.class},args);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER,((GlBuffer)paint.buffer()).handle());int[] paintedWords=new int[10];glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,paint.offset(),paintedWords);
                if(paintedWords[0]!=6||paintedWords[5]!=0)throw new AssertionError("Paint must select hidden commands only "+Arrays.toString(paintedWords));
                if(cases==0) {
                    var cf=type.getDeclaredField("counters");cf.setAccessible(true);Object counter=cf.get(hiz);
                    var rate=counter.getClass().getDeclaredMethod("setPollRate",double.class);rate.setAccessible(true);rate.invoke(counter,5.0);
                    var period=counter.getClass().getDeclaredField("periodNanos");period.setAccessible(true);if(period.getLong(counter)!=200_000_000L)throw new AssertionError("5 Hz must use a 200 ms interval");
                    var begin=counter.getClass().getDeclaredMethod("begin",type,long[].class,ByteBudget.class);begin.setAccessible(true);
                    begin.invoke(counter,hiz,new long[]{100,200,300,400,500,600},new ByteBudget(128L*1024*1024));
                    var plane=counter.getClass().getDeclaredMethod("plane",int.class);plane.setAccessible(true);plane.invoke(counter,0);plane.invoke(counter,2);plane.invoke(counter,5);
                    var add=counter.getClass().getDeclaredMethod("add",int.class,long.class,boolean.class);add.setAccessible(true);
                    add.invoke(counter,0,2L,true);add.invoke(counter,1,3L,true);add.invoke(counter,1,5L,false);add.invoke(counter,2,1L<<32,false);
                    var finish=counter.getClass().getDeclaredMethod("finish",GpuBuffer.class);finish.setAccessible(true);finish.invoke(counter,visible.get(frame));glFlush();
                    long deadline=System.nanoTime()+2_000_000_000L;Object result=null;
                    while(System.nanoTime()<deadline) {begin.invoke(counter,hiz,null,new ByteBudget(128L*1024*1024));result=counter.getClass().getMethod("snapshot").invoke(counter);if(result!=null)break;Thread.sleep(5);}
                    if(result==null)throw new AssertionError("Async HUD counters timed out");
                    String[] names={"preTriangles","postTriangles","preSamples","postSamples","prePlanes","preVoxels","postPlanes","postVoxels"};long[] expected={(1L<<32)+10,(1L<<32)+8,600,500,2,1,1,1};
                    for(int i=0;i<names.length;i++)if((long)result.getClass().getMethod(names[i]).invoke(result)!=expected[i])throw new AssertionError("Counter "+names[i]+" "+result);
                    rate.invoke(counter,2.0);var due=counter.getClass().getDeclaredMethod("due");due.setAccessible(true);
                    if(period.getLong(counter)!=500_000_000L||!(boolean)due.invoke(counter))throw new AssertionError("Changed poll rate must apply immediately");
                }
                invoke(hiz,"end",new Class[]{});cases+=10;
            }
            // Wide, thin tile: coarse square mip cells include empty sky, even though the
            // complete projected tile lies behind a narrow strip of opaque depth.
            var depthData=MemoryUtil.memCallocFloat(63*35);int oldTexture=glGetInteger(GL_TEXTURE_BINDING_2D);
            try {
                for(int y=10;y<=23;y++)for(int x=0;x<63;x++)depthData.put(y*63+x,.5f);
                glBindTexture(GL_TEXTURE_2D,((GlTexture)target.getDepthTexture()).glId());glTexSubImage2D(GL_TEXTURE_2D,0,0,0,63,35,GL_DEPTH_COMPONENT,GL_FLOAT,depthData);
            }finally{glBindTexture(GL_TEXTURE_2D,oldTexture);MemoryUtil.memFree(depthData);}
            camera.pos=Vec3.ZERO;
            var stripBoxes=List.of(new AABB(-5,-.01,-10,5,.01,-9),new AABB(-5,-5,-10,5,5,-9));
            if(!(boolean)invoke(hiz,"begin",new Class[]{GlTexture.class,int.class,int.class,CameraRenderState.class,List.class,ByteBudget.class},target.getDepthTexture(),63,35,camera,stripBoxes,new ByteBudget(128L*1024*1024)))throw new AssertionError("Sparse-depth check inactive");
            var sf=type.getDeclaredField("frame");sf.setAccessible(true);var st=sf.get(hiz);var sv=st.getClass().getDeclaredField("visible");sv.setAccessible(true);glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);glBindBuffer(GL_SHADER_STORAGE_BUFFER,((GlBuffer)sv.get(st)).handle());int[] stripFlags=new int[2];glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,0,stripFlags);
            if(!Arrays.equals(stripFlags,new int[]{0,1}))throw new AssertionError("Sparse strip visibility "+Arrays.toString(stripFlags));invoke(hiz,"end",new Class[]{});cases+=2;
            encoder=RenderSystem.getDevice().createCommandEncoder();encoder.clearDepthTexture(target.getDepthTexture(),0);encoder.submit();
            var openBox=List.of(new AABB(-.1,-.1,-100,.1,.1,-90).move(camera.pos));
            if(!(boolean)invoke(hiz,"begin",new Class[]{GlTexture.class,int.class,int.class,CameraRenderState.class,List.class,ByteBudget.class},target.getDepthTexture(),63,35,camera,openBox,new ByteBudget(128L*1024*1024)))throw new AssertionError("Empty-depth check inactive");
            var ff=type.getDeclaredField("frame");ff.setAccessible(true);var current=ff.get(hiz);var vf=current.getClass().getDeclaredField("visible");vf.setAccessible(true);glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);glBindBuffer(GL_SHADER_STORAGE_BUFFER,((GlBuffer)vf.get(current)).handle());int[] open=new int[1];glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,0,open);if(open[0]!=1)throw new AssertionError("Empty depth hid geometry");cases++;
            int error=glGetError();if(error!=GL_NO_ERROR)throw new AssertionError("OpenGL error "+error);
            Files.writeString(report,"Passed "+cases+" GPU checks: reverse-Z bounds, near/camera/edge fallbacks, 60M precision, indexed/non-indexed/quad-instance indirect filtering, unified eight-byte terrain/water/plane batches, both vertex fetch paths, progressive clipped views without geometry copies, 0/8/16-bit material maps, masks, large-batch growth, empty-depth fallback, asynchronous 64-bit HUD counters, unique samples and hidden-only paint commands/planes; 63x35 depth pyramid.");
        }finally {glBindBuffer(GL_SHADER_STORAGE_BUFFER,old);if(input!=null)input.close();invoke(hiz,"close",new Class[]{});target.destroyBuffers();}
    }
}
