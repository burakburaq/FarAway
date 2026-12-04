package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.*;
import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.lod.ByteBudget;
import dev.faraway.k7q4m9.lod.mesh.*;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.lod.generation.TileTransitions.Clip;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.resources.Identifier;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import java.nio.*;
import java.util.*;
import static org.lwjgl.opengl.GL43C.*;

/** Large shared quad arenas. Immutable group templates; GPU writes frame-local indexed commands. */
public final class PackedArena {
    public static final com.mojang.renderpearl.api.vertex.VertexFormat FORMAT=com.mojang.renderpearl.api.vertex.VertexFormat.builder(1)
        .addAttribute("QuadLow",GpuFormat.R32_UINT).addAttribute("QuadHigh",GpuFormat.R32_UINT).build();
    private static final RenderPipeline[][][][] PIPELINES=new RenderPipeline[2][2][2][2];
    private static final RenderPipeline[][] WATER_PIPELINES=new RenderPipeline[2][2];
    static {
        for(int p=0;p<2;p++)for(int w=0;w<2;w++){
            for(int c=0;c<2;c++)for(int paint=0;paint<2;paint++)
                PIPELINES[p][w][c][paint]=createPipeline(p,w,c,paint,false);
            WATER_PIPELINES[p][w]=createPipeline(p,w,0,0,true);
        }
    }
    private static RenderPipeline createPipeline(int p,int w,int c,int paint,boolean water) {
        var b=RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
            .withLocation(Identifier.parse("faraway:pipeline/quad8_"+p+"_"+w+"_"+c+"_"+paint+(water?"_water":"")))
            .withVertexShader(Identifier.parse(p==0?"faraway:core/terrain_quad8":"faraway:core/terrain_quad8_pull"))
            .withFragmentShader(Identifier.parse("faraway:core/terrain_quad8")).withShaderDefine("FARAWAY_QUAD_SURFACES")
            .withBindGroupLayout(BindGroupLayout.builder().withUniform("FarAwayCoverage",UniformType.UNIFORM_BUFFER).withUniform("FarAwayMaterials",UniformType.TEXEL_BUFFER,GpuFormat.RGBA32_UINT).withUniform("PackedCamera",UniformType.UNIFORM_BUFFER)
                .withUniform("QuadGroups",UniformType.TEXEL_BUFFER,GpuFormat.RGBA32_UINT).withUniform("QuadTiles",UniformType.TEXEL_BUFFER,GpuFormat.RGBA32_UINT).withUniform("QuadColors",UniformType.TEXEL_BUFFER,GpuFormat.R32_UINT).withUniform("QuadAppearances",UniformType.TEXEL_BUFFER,GpuFormat.RG32_UINT).withUniform("SurfaceMaps",UniformType.TEXEL_BUFFER,GpuFormat.R32_UINT).build())
            .withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.SAMPLER0_SAMPLER2)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withPolygonMode(w==1?PolygonMode.WIREFRAME:PolygonMode.FILL).withCull(c==1)
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL,paint==0 && !water));
        if(water)b.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT));
        if(p==0)b.withVertexBinding(0,FORMAT);else b.withVertexBinding(0,com.mojang.renderpearl.api.vertex.VertexFormat.builder(0).build()).withBindGroupLayout(BindGroupLayout.builder().withUniform("QuadRecords",UniformType.TEXEL_BUFFER,GpuFormat.RG32_UINT).build());
        return dev.faraway.k7q4m9.client.ClientPlatform.get().registerPipeline(b.build());
    }
    static RenderPipeline waterPipeline(boolean pull,boolean wire){return WATER_PIPELINES[pull?1:0][wire?1:0];}
    static RenderPipeline pipeline(boolean pull,boolean wire,boolean cull,boolean paint){return PIPELINES[pull?1:0][wire?1:0][cull?1:0][paint?1:0];}
    public static boolean supported() {
        try {if(ByteOrder.nativeOrder()!=ByteOrder.LITTLE_ENDIAN)return false;if(!RenderSystem.getDevice().getDeviceInfo().backendName().equals("OpenGL"))return false;
            var c=GL.getCapabilities();var f=RenderSystem.getDevice().getDeviceInfo().features();
            return (c.OpenGL46||c.GL_ARB_shader_draw_parameters)&&(c.OpenGL43||c.GL_ARB_compute_shader&&c.GL_ARB_shader_storage_buffer_object&&c.GL_ARB_shading_language_420pack)&&(f.multiDrawIndirect()&&f.drawIndirect());
        }catch(IllegalStateException|NullPointerException e){return false;}
    }
    final ArrayList<Page> pages=new ArrayList<>();
    private int transparentSources;
    boolean hasTransparentWater(){return transparentSources>0;}
    private final dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats pageStats=new dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats("quad8");
    void logPages(){dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.info("FarAway GPU pages {}",pageStats.report(pages.stream().map(Page::usage).toList()));}
    private final ByteBudget budget;
    private final GeometryArena owner;
    private int compute;
    private final Map<String,Integer> uniformLocations=new HashMap<>();
    private int location(String name){return uniformLocations.computeIfAbsent(name,n->glGetUniformLocation(compute,n));}
    private GpuBuffer cameraBuffer;
    private ByteBudget.Reservation cameraLease;
    private boolean cameraReady;
    private int cameraFrame,cameraPhase,cameraOffset,cameraStride;
    private ByteBuffer cameraStaging;
    private net.minecraft.world.phys.Vec3 cameraPosition;
    private void ensureCameraBuffer(){
        if(cameraBuffer!=null)return;
        cameraStride=Math.max(32,RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment());
        cameraLease=budget.tryReserve(cameraStride*12L);if(cameraLease==null)throw new GeometryArena.BudgetUnavailable();
        try{cameraBuffer=buffer("FarAway packed camera",GpuBuffer.USAGE_UNIFORM,cameraStride*12);cameraStaging=MemoryUtil.memAlloc(32).order(ByteOrder.nativeOrder());}
        catch(RuntimeException|Error e){if(cameraBuffer!=null){cameraBuffer.close();cameraBuffer=null;}cameraLease.close();throw e;}
    }
    private void releaseCamera(){if(cameraBuffer!=null){cameraBuffer.close();cameraBuffer=null;cameraLease.close();MemoryUtil.memFree(cameraStaging);cameraReady=false;cameraPhase=0;}}
    GpuBufferSlice cameraUniform(CameraRenderState camera) {
        ensureCameraBuffer();
        if(!cameraReady || !camera.pos.equals(cameraPosition)){
            if(cameraPhase>=4)throw new IllegalStateException("Too many distinct packed cameras in one frame");
            cameraOffset=(cameraFrame*4+cameraPhase++)*cameraStride;cameraPosition=camera.pos;
            var b=cameraStaging.clear();var p=camera.pos;
            b.putInt((int)Math.floor(p.x)).putInt((int)Math.floor(p.y)).putInt((int)Math.floor(p.z)).putInt(0).putFloat((float)(p.x-Math.floor(p.x))).putFloat((float)(p.y-Math.floor(p.y))).putFloat((float)(p.z-Math.floor(p.z))).putFloat(0).flip();
            try(var state=new HiZ.State()){glBindBuffer(GL_COPY_WRITE_BUFFER,handle(cameraBuffer));glBufferSubData(GL_COPY_WRITE_BUFFER,cameraOffset,b);}cameraReady=true;
        }
        return cameraBuffer.slice(cameraOffset,32);
    }
    PackedArena(GeometryArena owner,ByteBudget budget){this.owner=owner;this.budget=budget;}
    void releaseIdleCamera(){if(pages.isEmpty()){releaseCamera();owner.releaseSurfaces();}}
    void beginFrame(){cameraFrame=(cameraFrame+1)%3;cameraPhase=0;cameraReady=false;for(var p:pages){p.refresh();p.compactor.beginFrame(p.groupCapacity,LodSettings.get().generation().commandCompaction());p.usedCommands=false;p.commandAt=0;}}
    private static GpuBuffer buffer(String label,int usage,int size){return RenderSystem.getDevice().createBuffer(()->label,usage|GpuBuffer.USAGE_COPY_DST,size);}
    private static int handle(GpuBuffer b){return ((com.mojang.renderpearl.backend.opengl.GlBuffer)b).handle();}
    final class Slot implements AutoCloseable {
        final Slot parent;
        final Map<Clip,Slot> aliases=new LinkedHashMap<>();
        private List<Slot> selectedViews;
        private byte[] headerTemplate,groupTemplate;
        final Page page;final int vertex,colors,appearance,group,tile,tag,vertexRoom,colorRoom,appearanceRoom,groupRoom;
        final int count,colorCount,appearanceCount,groupCount;final float minY,maxY;final int frameCount;final boolean transparentWater;SurfaceDataBuffer.Slot surface;final int[] blockStates;final TileKey key;boolean closed,visible;int hiZId=-1;
        Slot(Page p,MeshUpload.Compact data,TileKey key,java.util.List<MeshUpload.Frame> uploadFrames){
            parent=null;selectedViews=List.of(this);page=p;this.key=key;count=data.count();colorCount=data.colors().remaining()/4;appearanceCount=data.appearances().remaining()/8;groupCount=data.runs().size();frameCount=Math.max(1,uploadFrames.size());
            transparentWater=uploadFrames.stream().anyMatch(frame->frame.geometry().kind()==QuadEncoder.TRANSPARENT_WATER);
            vertexRoom=count;colorRoom=colorCount;appearanceRoom=appearanceCount;groupRoom=groupCount;
            vertex=p.qRange.allocate(count);colors=p.colorRange.allocate(colorCount);appearance=p.appearanceRange.allocate(appearanceCount);group=p.groupRange.allocate(groupCount);tile=p.tileRange.allocate(frameCount);
            tag=++p.nextTag;minY=data.minY();maxY=data.maxY();blockStates=data.blockStates();p.updateEnds();
        }
        private Slot(Slot source,Clip clip){
            parent=source;selectedViews=List.of(this);page=source.page;key=source.key;
            vertex=source.vertex;colors=source.colors;appearance=source.appearance;
            count=source.count;colorCount=source.colorCount;appearanceCount=source.appearanceCount;
            groupCount=source.groupCount;frameCount=source.frameCount;vertexRoom=colorRoom=appearanceRoom=0;groupRoom=groupCount;
            group=page.groupRange.allocate(groupCount);tile=page.tileRange.allocate(frameCount);tag=++page.nextTag;
            minY=source.minY;maxY=source.maxY;blockStates=source.blockStates;transparentWater=source.transparentWater;
            page.slots.add(this);page.references++;page.updateEnds();
            try{
                var headers=ByteBuffer.wrap(source.headerTemplate.clone()).order(ByteOrder.nativeOrder());
                var groups=ByteBuffer.wrap(source.groupTemplate.clone()).order(ByteOrder.nativeOrder());
                for(int i=0;i<frameCount;i++){int at=i*MeshUpload.TILE_BYTES;headers.putInt(at+28,tag).putInt(at+80,clip.minX()).putInt(at+84,clip.minZ()).putInt(at+88,clip.maxX()).putInt(at+92,clip.maxZ());}
                for(int i=0;i<groupCount;i++)groups.putInt(i*32+8,tile+groups.getInt(i*32+8)-source.tile).putInt(i*32+12,tag);
                var h=MemoryUtil.memAlloc(headers.remaining());var g=MemoryUtil.memAlloc(groups.remaining());
                try{h.put(headers).flip();g.put(groups).flip();var encoder=RenderSystem.getDevice().createCommandEncoder();encoder.writeToBuffer(page.tiles.slice(tile*(long)MeshUpload.TILE_BYTES,h.remaining()),h);encoder.writeToBuffer(page.groups.slice(group*32L,g.remaining()),g);encoder.submit();}finally{MemoryUtil.memFree(h);MemoryUtil.memFree(g);}
            }catch(RuntimeException|Error failure){close();throw failure;}
        }
        List<Slot> prepareViews(List<Clip> clips){
            if(clips.size()==1&&clips.getFirst().equals(Clip.full(key)))return List.of(this);
            for(var entry:new ArrayList<>(aliases.entrySet()))if(!clips.contains(entry.getKey())&&!selectedViews.contains(entry.getValue())){aliases.remove(entry.getKey());var stale=entry.getValue();RenderSystem.queueFencedTask(stale::close);}
            var result=new ArrayList<Slot>(clips.size());
            for(var clip:clips){var alias=aliases.get(clip);if(alias==null){if(!page.ensureRoom(0,0,0,groupCount,frameCount))throw new GeometryArena.BudgetUnavailable();alias=new Slot(this,clip);aliases.put(clip,alias);}result.add(alias);}
            return List.copyOf(result);
        }
        void commitViews(List<Slot> views){
            selectedViews=views;
            for(var entry:new ArrayList<>(aliases.entrySet()))if(!views.contains(entry.getValue())){aliases.remove(entry.getKey());var stale=entry.getValue();stale.visible=false;RenderSystem.queueFencedTask(stale::close);}
        }
        void selectVisible(int id){for(var view:selectedViews){view.visible=true;view.hiZId=id;}}
        int viewCount(){return selectedViews.size();}
        boolean hasRegionViews(){return !aliases.isEmpty()||selectedViews.size()!=1||selectedViews.getFirst()!=this;}
        public void close(){
            if(closed)return;closed=true;visible=false;for(var alias:new ArrayList<>(aliases.values()))alias.close();aliases.clear();page.slots.remove(this);
            if(parent==null){if(transparentWater)transparentSources--;page.qRange.release(vertex,vertexRoom);page.colorRange.release(colors,colorRoom);page.appearanceRange.release(appearance,appearanceRoom);}page.groupRange.release(group,groupRoom);page.tileRange.release(tile,frameCount);if(surface!=null)surface.close();page.updateEnds();
            if(--page.references==0){pages.remove(page);page.close();if(pages.isEmpty()){if(compute!=0){glDeleteProgram(compute);compute=0;uniformLocations.clear();}releaseIdleCamera();}}
        }
    }
    Slot upload(TileMesh mesh) {
        if(mesh.upload()==null)mesh.prepareUpload(()->false);var upload=mesh.upload();var d=upload.compact;if(d==null || d.count()==0)return null;ensureCameraBuffer();
        var frames=upload.frames;
        var maps=owner.surfaces();maps.buffer();var surface=maps.upload(upload.surface);
        try {
            int a=d.colors().remaining()/4,ap=d.appearances().remaining()/8,g=d.runs().size();Page page=null;
            for(var candidate:pages)if(candidate.ensureRoom(d.count(),a,ap,g,frames.size())){page=candidate;break;}
            if(page==null){
                if(pages.size()>=2){pageStats.budgetFailed();throw new GeometryArena.BudgetUnavailable();}
                var before=pages.stream().map(Page::usage).toList();
                try{page=new Page(d.count(),a,ap,g,frames.size());pageStats.opened(new long[]{d.count(),a,ap,g,frames.size()},before,page.usage(),page.budgetReduced);pages.add(page);}
                catch(RuntimeException|Error e){if(e instanceof GeometryArena.BudgetUnavailable)pageStats.budgetFailed();if(pages.isEmpty()&&!(e instanceof GeometryArena.Growing))releaseIdleCamera();throw e;}
            }
            var slot=new Slot(page,d,mesh.key(),frames);page.slots.add(slot);page.references++;if(slot.transparentWater)transparentSources++;slot.surface=surface;surface=null;
            var tile=upload.tileHeaders.duplicate().order(ByteOrder.nativeOrder());var groups=upload.groupTemplates.duplicate().order(ByteOrder.nativeOrder());
            try {
                // Workers prepare all immutable bytes. Only GPU allocation addresses are relocated here.
                for(int i=0;i<frames.size();i++){int at=i*MeshUpload.TILE_BYTES;tile.putInt(at+16,slot.appearance+frames.get(i).appearance()).putInt(at+20,slot.colors).putInt(at+24,PreviewRenderer.LodColors.forSpacing(mesh.key().spacing())).putInt(at+28,slot.tag).putInt(at+48,slot.surface==null?0:slot.surface.header);}
                for(int i=0;i<d.runs().size();i++){var run=d.runs().get(i);groups.putInt(i*32,slot.vertex+run.first()).putInt(i*32+8,slot.tile+run.frame()).putInt(i*32+12,slot.tag);}
                slot.headerTemplate=new byte[tile.remaining()];tile.duplicate().get(slot.headerTemplate);slot.groupTemplate=new byte[groups.remaining()];groups.duplicate().get(slot.groupTemplate);
                var encoder=RenderSystem.getDevice().createCommandEncoder();encoder.writeToBuffer(page.quads.slice(slot.vertex*8L,d.count()*8L),d.data().duplicate());encoder.writeToBuffer(page.colors.slice(slot.colors*4L,a*4L),d.colors().duplicate());encoder.writeToBuffer(page.appearances.slice(slot.appearance*8L,ap*8L),d.appearances().duplicate());encoder.writeToBuffer(page.tiles.slice(slot.tile*(long)MeshUpload.TILE_BYTES,tile.remaining()),tile);encoder.writeToBuffer(page.groups.slice(slot.group*32L,groups.remaining()),groups);encoder.submit();return slot;
            }catch(RuntimeException e){slot.close();throw e;}
        }finally{if(surface!=null)surface.close();}
    }
    CommandCompactor.Stats commandStats(){long candidates=0,live=0,submitted=0,at=Long.MAX_VALUE;boolean any=false,available=true;for(var page:pages){var s=page.compactor.stats();if(s.candidates()==0)continue;any=true;candidates+=s.candidates();live+=s.live();submitted+=s.submitted();at=Math.min(at,s.sampledAt());available&=s.available();}return new CommandCompactor.Stats(candidates,live,LodSettings.get().drawCalls()?submitted:0,at==Long.MAX_VALUE?0:at,any&&available);}
    void clearVisible(){for(var p:pages)for(var slot:p.slots)slot.visible=false;}
    final class Page implements AutoCloseable {
        int quadCapacity,colorCapacity,appearanceCapacity,groupCapacity,tileCapacity;
        final CommandCompactor compactor=new CommandCompactor(budget);
        final boolean budgetReduced;
        GpuBuffer quads,colors,appearances,tiles,groups,commands,states;
        final GpuBuffer index;final ByteBudget.Reservation indexLease;
        final AdaptiveBuffer[] storage;
        final AdaptiveBuffer.Ranges qRange=new AdaptiveBuffer.Ranges(),colorRange=new AdaptiveBuffer.Ranges(),appearanceRange=new AdaptiveBuffer.Ranges(),groupRange=new AdaptiveBuffer.Ranges(),tileRange=new AdaptiveBuffer.Ranges();
        final ArrayList<Slot> slots=new ArrayList<>();
        ByteBuffer stateData;byte[][] uploadedStates;ByteBuffer[] uploadedStateViews;
        int qAt,aAt,apAt,gAt,tAt,references,commandAt,nextTag,lastIndirectCount;boolean usedCommands;
        Page(int q,int a,int ap,int g,int frameCount) {
            int texels=glGetInteger(GL_MAX_TEXTURE_BUFFER_SIZE);
            long block=glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE);
            int[] strides={8,4,8,32,MeshUpload.TILE_BYTES,176,64},steps={1048576,65536,65536,65536,256,65536,256};
            int[] limits={texels,texels,texels,(int)Math.min(texels/2,block/32),(int)Math.min(texels/6,block/MeshUpload.TILE_BYTES),(int)Math.min(Integer.MAX_VALUE,block/44),(int)Math.min(Integer.MAX_VALUE,block/16)};
            String[] names={"quads","colors","appearances","groups","tiles","quad commands","quad candidates"};
            int[] usage={GpuBuffer.USAGE_VERTEX|GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,GpuBuffer.USAGE_INDIRECT_PARAMETERS,0};
            int[] required={q,a,ap,g,frameCount,g,frameCount};AdaptiveBuffer[] prepared=null;boolean small=false;
            try {
                for(;;) {
                    prepared=new AdaptiveBuffer[7];
                    try{for(int i=0;i<7;i++){prepared[i]=new AdaptiveBuffer(owner,names[i],usage[i],strides[i],steps[i],Math.min(limits[i],AdaptiveBuffer.maxRecords(strides[i])),pageStats);prepared[i].initialize(required[i],small);}break;}
                    catch(GeometryArena.BudgetUnavailable pressure){for(var b:prepared)if(b!=null)b.close();if(small)throw pressure;small=true;}
                }
                storage=prepared;budgetReduced=small;
                var lease=budget.tryReserve(24);if(lease==null)throw new GeometryArena.BudgetUnavailable();indexLease=lease;
                GpuBuffer indices=null;
                try{indices=buffer("FarAway shared quad indices",GpuBuffer.USAGE_INDEX,24);var data=MemoryUtil.memAlloc(24).order(ByteOrder.nativeOrder());try{for(int v:new int[]{0,1,2,2,1,3})data.putInt(v);data.flip();var enc=RenderSystem.getDevice().createCommandEncoder();enc.writeToBuffer(indices.slice(),data);enc.submit();}finally{MemoryUtil.memFree(data);}index=indices;}
                catch(RuntimeException|Error failure){if(indices!=null)indices.close();lease.close();throw failure;}
                try{refresh();}catch(RuntimeException|Error failure){index.close();indexLease.close();throw failure;}
            }catch(RuntimeException|Error failure){if(prepared!=null)for(var b:prepared)if(b!=null)b.close();throw failure;}
        }
        void updateEnds(){qAt=qRange.end();aAt=colorRange.end();apAt=appearanceRange.end();gAt=groupRange.end();tAt=tileRange.end();}
        void refresh(){
            quads=storage[0].buffer;colors=storage[1].buffer;appearances=storage[2].buffer;groups=storage[3].buffer;tiles=storage[4].buffer;commands=storage[5].buffer;states=storage[6].buffer;
            quadCapacity=storage[0].capacity;colorCapacity=storage[1].capacity;appearanceCapacity=storage[2].capacity;groupCapacity=storage[5].capacity;
            if(tileCapacity!=storage[6].capacity){int nextCapacity=storage[6].capacity;var nextData=MemoryUtil.memCalloc(nextCapacity*16).order(ByteOrder.nativeOrder());byte[][] nextStates;try{nextStates=new byte[4][nextCapacity*16];}catch(RuntimeException|Error failure){MemoryUtil.memFree(nextData);throw failure;}if(stateData!=null)MemoryUtil.memFree(stateData);stateData=nextData;uploadedStates=nextStates;uploadedStateViews=new ByteBuffer[4];for(int i=0;i<4;i++)uploadedStateViews[i]=ByteBuffer.wrap(nextStates[i]);tileCapacity=nextCapacity;}
        }
        boolean ensureRoom(int q,int a,int ap,int g,int frames){
            int[] required={qRange.required(q),colorRange.required(a),appearanceRange.required(ap),groupRange.required(g),tileRange.required(frames)};
            int[] used={qAt,aAt,apAt,gAt,tAt};boolean copying=false,limited=false;
            for(int i=0;i<5;i++){var result=storage[i].ensure(required[i],used[i],true);copying|=result==AdaptiveBuffer.Ready.COPYING;limited|=result==AdaptiveBuffer.Ready.LIMIT;}
            if(copying)throw new GeometryArena.Growing();
            var args=storage[5].ensure(required[3],0,false);var candidates=storage[6].ensure(required[4],0,false);limited|=args==AdaptiveBuffer.Ready.LIMIT||candidates==AdaptiveBuffer.Ready.LIMIT;
            refresh();return !limited;
        }
        dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats.Usage usage(){
            long[] live=new long[5];for(var s:slots){if(s.parent==null){live[0]+=s.count;live[1]+=s.colorCount;live[2]+=s.appearanceCount;}live[3]+=s.groupCount;live[4]+=s.frameCount;}
            String[] names={"quads","colors","appearances","groups","tiles"};AdaptiveBuffer.Ranges[] ranges={qRange,colorRange,appearanceRange,groupRange,tileRange};
            var resources=new ArrayList<dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats.Resource>();
            for(int i=0;i<5;i++)resources.add(new dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats.Resource(names[i],storage[i].capacity,ranges[i].end(),live[i],live[i],ranges[i].largestHole()));
            long bytes=24+compactor.bytes();for(var b:storage)bytes+=b.bytes();return new dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats.Usage(bytes,slots.size(),resources);
        }
        int draw(RenderPass pass,HiZ hiZ,CameraRenderState camera,boolean paint,boolean water) {
            lastIndirectCount=0;
            boolean any=false;for(var s:slots)if(s.visible){any=true;break;}if(!any||gAt==0)return 0;
            int phase=commandAt/(groupCapacity*44);if(phase>=4)throw new IllegalStateException("Too many quad phases in one frame");
            stateData.clear();for(int i=0;i<tileCapacity;i++)stateData.putInt(0).putInt(-1).putInt(0).putInt(0);
            for(var s:slots)if(s.visible)for(int i=0;i<s.frameCount;i++){stateData.putInt((s.tile+i)*16,1);stateData.putInt((s.tile+i)*16+4,s.hiZId);}
            stateData.position(0).limit(tileCapacity*16);var state=states.slice((long)phase*tileCapacity*16,tileCapacity*16L);
            if(stateData.mismatch(uploadedStateViews[phase])>=0){try(var saved=new HiZ.BufferState()){glBindBuffer(GL_COPY_WRITE_BUFFER,handle(state.buffer()));glBufferSubData(GL_COPY_WRITE_BUFFER,state.offset(),stateData);}stateData.duplicate().get(uploadedStates[phase],0,stateData.remaining());}
            var output=commands.slice(commandAt,groupCapacity*44L);
            var selection=dev.faraway.k7q4m9.client.Freecam.anchorOr(camera.pos);
            hiZ.profile.point(3);commandTimer.begin();
            try(var saved=new HiZ.BufferState()) {
                if(compute==0)compute=hiZ.program("quad_commands");
                glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);
                glUseProgram(compute);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,handle(groups));glBindBufferRange(GL_SHADER_STORAGE_BUFFER,1,handle(state.buffer()),state.offset(),state.length());glBindBufferBase(GL_SHADER_STORAGE_BUFFER,2,handle(hiZ.active()?hiZ.visibilityBuffer():groups));glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,handle(tiles));glBindBufferRange(GL_SHADER_STORAGE_BUFFER,4,handle(output.buffer()),output.offset(),output.length());
                uniform("Mode",0);uniform("TileStride",6);uniform("Count",gAt);uniform("Capacity",groupCapacity);uniform("UseHiZ",hiZ.active()?1:0);uniform("CullFaces",!water&&LodSettings.get().gpuBackfaceCulling()?1:0);uniform("Paint",hiZ.paintAvailable()?1:0);
                uniform("WaterPass",water?1:paint?2:0);
                glUniform3i(location("SelectionOrigin"),(int)Math.floor(selection.x),(int)Math.floor(selection.y),(int)Math.floor(selection.z));glUniform3f(location("SelectionFraction"),(float)(selection.x-Math.floor(selection.x)),(float)(selection.y-Math.floor(selection.y)),(float)(selection.z-Math.floor(selection.z)));
                glDispatchCompute((gAt+63)/64,1,1);glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);
            }
            commandTimer.end();hiZ.profile.point(4);
            if(!paint && hiZ.counters.collecting())hiZ.counters.addPacked(output,groups,state,gAt,groupCapacity*10,hiZ.active());
            boolean compact=compactor.process(output,groups,gAt,groupCapacity,phase,paint,LodSettings.get().generation().commandCompaction());
            pass.setIndexBuffer(index,IndexType.INT);boolean pull=LodSettings.get().generation().vertexFetch()==LodSettings.VertexFetch.PROGRAMMABLE;
            pass.setVertexBuffer(0,quads.slice());if(pull)pass.setUniform("QuadRecords",quads.slice());
            pass.setUniform("QuadGroups",groups.slice());pass.setUniform("QuadTiles",tiles.slice());pass.setUniform("QuadColors",colors.slice());pass.setUniform("QuadAppearances",appearances.slice());pass.setUniform("SurfaceMaps",owner.surfaces().buffer().slice());
            if(LodSettings.get().drawCalls()){if(compact)compactor.draw(pass,gAt);else pass.drawIndexedIndirect(output.buffer().slice(output.offset()+(paint?groupCapacity*20L:0),gAt*20L),gAt);}
            lastIndirectCount=LodSettings.get().drawCalls()?gAt:0;commandAt+=groupCapacity*44;usedCommands=true;return LodSettings.get().drawCalls()?1:0;
        }
        private final dev.faraway.k7q4m9.diagnostics.Diagnostics.GpuTimer commandTimer=new dev.faraway.k7q4m9.diagnostics.Diagnostics.GpuTimer(dev.faraway.k7q4m9.diagnostics.Diagnostics.Metric.COMMANDS);
        private void uniform(String name,int value){glUniform1i(location(name),value);}
        public void close(){compactor.close();commandTimer.close();for(var b:storage)b.close();index.close();indexLease.close();if(stateData!=null)MemoryUtil.memFree(stateData);}
    }
}
