package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.faraway.k7q4m9.client.Freecam;
import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.diagnostics.RenderProfile;
import dev.faraway.k7q4m9.lod.ByteBudget;
import dev.faraway.k7q4m9.lod.mesh.TileMesh.MeshPerimeter;
import dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.Plan;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable;
import dev.faraway.k7q4m9.render.PreviewRenderer.LodColors;
import dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.MemoryStack;

import static dev.faraway.k7q4m9.render.PreviewRenderer.profiledTransform;

/** Draws planned LODs, culling edges and the frozen camera frustum. */
final class DebugOverlayRenderer {
    private static final RenderPipeline GEN_PREVIEW=dev.faraway.k7q4m9.client.ClientPlatform.get().registerPipeline(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
        .withLocation(Identifier.parse("faraway:pipeline/gen_preview"))
        .withVertexShader(Identifier.parse("faraway:core/gen_preview"))
        .withFragmentShader(Identifier.parse("faraway:core/gen_preview"))
        .withPrimitiveTopology(PrimitiveTopology.DEBUG_LINES).withCull(false)
        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL,false)).build());
    private static final RenderPipeline FRUSTUM_EDGES_OVERLAY=dev.faraway.k7q4m9.client.ClientPlatform.get().registerPipeline(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
        .withLocation(Identifier.parse("faraway:pipeline/frustum_edges_overlay"))
        .withVertexShader(Identifier.parse("faraway:core/gen_preview"))
        .withFragmentShader(Identifier.parse("faraway:core/gen_preview"))
        .withPrimitiveTopology(PrimitiveTopology.DEBUG_LINES).withCull(false)
        .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS,false)).build());
    private static final RenderPipeline PLANNED_LODS=dev.faraway.k7q4m9.client.ClientPlatform.get().registerPipeline(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
        .withLocation(Identifier.parse("faraway:pipeline/planned_lods"))
        .withVertexShader(Identifier.parse("faraway:core/planned_lods"))
        .withFragmentShader(Identifier.parse("faraway:core/gen_preview"))
        .withBindGroupLayout(BindGroupLayout.builder().withUniform("FarAwayLodColors",UniformType.UNIFORM_BUFFER).build())
        .withVertexBinding(0,VertexFormat.builder(1).addAttribute("PackedLow",GpuFormat.R32_UINT)
            .addAttribute("PackedHigh",GpuFormat.R32_UINT).build())
        .withPrimitiveTopology(PrimitiveTopology.DEBUG_LINES).withCull(false)
        .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS,false)).build());
    private static final RenderPipeline FRUSTUM_ARROW=dev.faraway.k7q4m9.client.ClientPlatform.get().registerPipeline(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
        .withLocation(Identifier.parse("faraway:pipeline/frustum_arrow"))
        .withVertexShader(Identifier.parse("faraway:core/gen_preview"))
        .withFragmentShader(Identifier.parse("faraway:core/gen_preview"))
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
        .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS,false)).build());

    private GpuBuffer frustumEdgeLines;
    private ByteBudget.Reservation frustumEdgeLease;
    private final ArrayList<FrustumTile> frustumEdgeSelection=new ArrayList<>();
    private List<FrustumTile> uploadedFrustumEdges=List.of();
    private List<TileKey> frustumEdgeVisibleKeys=List.of();
    private final ArrayList<TileKey> frustumEdgeVisibleScratch=new ArrayList<>();
    private TileFootprintEdges frustumEdgeNeighbours;
    private int frustumEdgeCount,uploadedFrustumEdgeSeaLevel;
    private double frustumEdgeOriginX,frustumEdgeOriginZ;
    private GpuBuffer previewLines;
    private ByteBudget.Reservation previewLineLease;
    private GpuBuffer previewTiles,previewPalette;
    private ByteBudget.Reservation previewTileLease;
    private List<TileOutlines.Square> uploadedPreviewSquares;
    private List<TileOutlines.Edge> uploadedPreviewEdges;
    private int uploadedPreviewMode=-1,previewLineCount;
    private int uploadedPreviewMin=-1,uploadedPreviewMax=-1,previewTileCount;
    private int previewChunkX,previewChunkZ,previewSeaLevel;
    private double previewAnchorX,previewAnchorZ;
    private GpuBuffer frustumLines,frustumArrow;
    private int frustumLineVertices,frustumFrameVertices;
    private Freecam.Frustum.Shape uploadedFrustum;

    interface FrustumTile {
        TileKey key();
        AABB bounds();
        MeshPerimeter perimeter();
    }

    private record PlannedOutlines(List<TileOutlines.Square> squares,List<TileOutlines.Edge> edges,
                                   int x,int z,int seaLevel) {
        private static final PlannedOutlines EMPTY=new PlannedOutlines(List.of(),List.of(),0,0,0);
    }

    private final ByteBudget gpuMemory;
    private volatile PlannedOutlines plannedOutlines=PlannedOutlines.EMPTY;
    private Plan acceptedPlan;
    private List<Drawable> displayedRegions=List.of();
    private boolean showPlannedLods;
    private int outlineMode=-1,minLod=-1,maxLod=-1;

    DebugOverlayRenderer(ByteBudget gpuMemory) {
        this.gpuMemory=gpuMemory;
    }

    void updatePlan(Plan plan,List<Drawable> displayed,LodSettings.Values settings,int x,int z,int seaLevel) {
        if(plan==null) {
            clearPlan();
            return;
        }
        boolean show=settings.showPlannedLods();
        int mode=settings.previewMode(),min=settings.minLodVisible(),max=settings.maxLodVisible();
        if(plan==acceptedPlan && (!show || displayed==displayedRegions) && show==showPlannedLods
            && mode==outlineMode && min==minLod && max==maxLod && seaLevel==plannedOutlines.seaLevel()) return;
        var planned=TileOutlines.squares(plan.leaves());
        var squares=!show?List.<TileOutlines.Square>of():displayed.isEmpty()?planned:TileOutlines.pendingOnly(planned,displayed);
        var edges=plan==acceptedPlan && mode==outlineMode && min==minLod && max==maxLod
            ?plannedOutlines.edges():mode>=2?TileOutlines.build(planned,min,max):List.<TileOutlines.Edge>of();
        plannedOutlines=new PlannedOutlines(squares,edges,x,z,seaLevel);
        acceptedPlan=plan;
        displayedRegions=displayed;
        showPlannedLods=show;
        outlineMode=mode;
        minLod=min;
        maxLod=max;
    }

    void clearPlan() {
        acceptedPlan=null;
        displayedRegions=List.of();
        plannedOutlines=PlannedOutlines.EMPTY;
    }

    void prepareFrame(LodSettings.Values settings) {
        var plan=plannedOutlines;
        preparePreviewTiles(plan,settings);
        preparePreviewLines(plan,settings.previewMode());
        prepareFreecamFrustum();
    }

    private void prepareFreecamFrustum() {
        var shape=Freecam.frustum();
        if(shape==uploadedFrustum) return;
        if(shape==null) {
            releaseFreecamFrustum();
            return;
        }
        var geometry=Freecam.frustumGeometry();
        var linePoints=geometry.wire();
        var lines=ByteBuffer.allocateDirect(linePoints.size()*16).order(java.nio.ByteOrder.nativeOrder());
        for(var point:linePoints) frustumVertex(lines,point);
        lines.flip();
        var arrow=ByteBuffer.allocateDirect(3*16).order(java.nio.ByteOrder.nativeOrder());
        for(var point:shape.arrow()) frustumVertex(arrow,point);
        arrow.flip();
        var replacement=RenderSystem.getDevice().createBuffer(()->"FarAway frustum lines",GpuBuffer.USAGE_VERTEX,lines);
        GpuBuffer replacementArrow;
        try {
            replacementArrow=RenderSystem.getDevice().createBuffer(()->"FarAway frustum arrow",GpuBuffer.USAGE_VERTEX,arrow);
        } catch(RuntimeException error) {
            replacement.close();
            throw error;
        }
        releaseFreecamFrustum();
        frustumLines=replacement;
        frustumArrow=replacementArrow;
        frustumLineVertices=linePoints.size();
        frustumFrameVertices=geometry.frameVertices();
        uploadedFrustum=shape;
    }

    private static GpuBuffer uploadCullingEdges(ByteBuffer data) {
        long start=System.nanoTime();
        var nativeData=MemoryUtil.memAlloc(data.remaining());
        try {
            nativeData.put(data.duplicate()).flip();
            return RenderSystem.getDevice().createBuffer(()->"FarAway frustum culling edges",GpuBuffer.USAGE_VERTEX,nativeData);
        } finally {
            MemoryUtil.memFree(nativeData);
            RenderProfile.INSTANCE.add(RenderProfile.Stage.UPLOAD_BUFFER,System.nanoTime()-start);
        }
    }

    private static void retire(GpuBuffer buffer,ByteBudget.Reservation lease) {
        if(buffer==null) {
            if(lease!=null) lease.close();
            return;
        }
        RenderSystem.queueFencedTask(()->{
            try { buffer.close(); }
            finally { if(lease!=null) lease.close(); }
        });
    }

    private void releaseFreecamFrustum() {
        retire(frustumLines,null);
        retire(frustumArrow,null);
        frustumLines=frustumArrow=null;
        frustumLineVertices=frustumFrameVertices=0;
        uploadedFrustum=null;
    }

    void reset() {
        clearPlan();
        releaseFrustumEdges();
        releaseFreecamFrustum();
        releasePreviewLines();
        releasePreviewTiles();
        retire(previewPalette,null);
        previewPalette=null;
    }

    /** Build outside a render pass, so buffer retirement can safely insert an engine fence. */
    void renderCullingEdges(RenderTarget target,CameraRenderState camera,List<? extends FrustumTile> visible,
                            LodSettings.Values settings,int seaLevel,boolean currentFrame) {
        if(!settings.frustumCulling()||!settings.frustumCullingEdges()||!settings.renderTiles()||!currentFrame){releaseFrustumEdges();return;}
        var eye=Freecam.anchorOr(camera.pos);
        var clip=new Matrix4f(Freecam.projectionOr(camera.projectionMatrix)).mul(Freecam.viewOr(camera.viewRotationMatrix));
        frustumEdgeVisibleScratch.clear();for(var tile:visible)frustumEdgeVisibleScratch.add(tile.key());
        if(frustumEdgeNeighbours==null||!frustumEdgeVisibleKeys.equals(frustumEdgeVisibleScratch)){
            frustumEdgeVisibleKeys=List.copyOf(frustumEdgeVisibleScratch);frustumEdgeNeighbours=new TileFootprintEdges(frustumEdgeVisibleKeys);
        }
        frustumEdgeSelection.clear();
        for(var tile:visible){
            int outward=TileVisibility.horizontalBoundaryDirections(tile.bounds(),eye.x,eye.y,eye.z,clip);
            if(outward!=0&&frustumEdgeNeighbours.hasExposedEdge(tile.key(),outward))frustumEdgeSelection.add(tile);
        }
        if(frustumEdgeSelection.isEmpty()){releaseFrustumEdges();return;}
        if(frustumEdgeLines==null || uploadedFrustumEdgeSeaLevel!=seaLevel || !uploadedFrustumEdges.equals(frustumEdgeSelection)) {
            int originX=(int)Math.floor(eye.x),originZ=(int)Math.floor(eye.z);
            var contour=new TileOutlines.FrustumOutlineMesh(originX,originZ,seaLevel);
            for(var tile:frustumEdgeSelection) contour.add(tile.key(),tile.perimeter(),(float)tile.bounds().minY);
            var data=contour.finish();
            var lease=gpuMemory.tryReserve(data.remaining());
            if(lease==null) return;
            GpuBuffer replacement;
            try { replacement=uploadCullingEdges(data); }
            catch(RuntimeException failure) { lease.close();throw failure; }
            releaseFrustumEdgeBuffer();
            frustumEdgeLines=replacement;
            frustumEdgeLease=lease;
            frustumEdgeCount=data.remaining()/16;
            uploadedFrustumEdges=List.copyOf(frustumEdgeSelection);
            uploadedFrustumEdgeSeaLevel=seaLevel;
            frustumEdgeOriginX=originX;frustumEdgeOriginZ=originZ;
        }
        var encoder=RenderSystem.getDevice().createCommandEncoder();
        try(var pass=encoder.createRenderPass(()->"FarAway frustum culling edges",target.getColorTextureView(),java.util.Optional.empty(),target.getDepthTextureView(),java.util.OptionalDouble.empty())){
            pass.setPipeline(RenderSystem.getCompiledPipeline(FRUSTUM_EDGES_OVERLAY));RenderSystem.bindDefaultUniforms(pass);
            var model=new Matrix4f(camera.viewRotationMatrix).translate((float)(frustumEdgeOriginX-camera.pos.x),(float)-camera.pos.y,(float)(frustumEdgeOriginZ-camera.pos.z));
            pass.setUniform("DynamicTransforms",profiledTransform(model,new Vector4f(1,1,1,1),new Vector3f(),new Matrix4f()));
            pass.setVertexBuffer(0,frustumEdgeLines.slice());pass.draw(frustumEdgeCount,1,0,0);
        }
        encoder.submit();
    }
    private void releaseFrustumEdgeBuffer(){
        var buffer=frustumEdgeLines;var lease=frustumEdgeLease;frustumEdgeLines=null;frustumEdgeLease=null;frustumEdgeCount=0;
        retire(buffer,lease);
    }
    private void releaseFrustumEdges(){releaseFrustumEdgeBuffer();uploadedFrustumEdges=List.of();frustumEdgeSelection.clear();frustumEdgeVisibleKeys=List.of();frustumEdgeVisibleScratch.clear();frustumEdgeNeighbours=null;}

    private void preparePreviewTiles(PlannedOutlines plan,LodSettings.Values settings) {
        var squares=plan.squares();
        if(!settings.showPlannedLods() || squares.isEmpty()) {releasePreviewTiles();return;}
        int min=settings.minLodVisible(),max=settings.maxLodVisible();
        if(previewTiles!=null && uploadedPreviewSquares==squares && uploadedPreviewMin==min && uploadedPreviewMax==max)return;
        int count=0;
        for(var square:squares)if(square.lod()>=min && square.lod()<=max)count++;
        if(count==0) {releasePreviewTiles();return;}
        int bytes=Math.multiplyExact(count,2*Integer.BYTES);
        var lease=gpuMemory.tryReserve(bytes);
        if(lease==null) {releasePreviewTiles();return;}
        var data=MemoryUtil.memAlloc(bytes).order(java.nio.ByteOrder.nativeOrder());
        GpuBuffer replacement;
        try {
            if(previewPalette==null)try(var stack=MemoryStack.stackPush()) {
                var colors=stack.malloc(20*Integer.BYTES);
                for(int lod=0;lod<19;lod++)colors.putInt(LodColors.forSpacing(1<<lod));
                colors.putInt(0).flip();
                previewPalette=RenderSystem.getDevice().createBuffer(()->"FarAway LOD preview colors",GpuBuffer.USAGE_UNIFORM,colors);
            }
            for(var square:squares) {
                if(square.lod()<min || square.lod()>max)continue;
                long packed=TileOutlines.packPreviewTile(square);
                data.putInt((int)packed).putInt((int)(packed>>>32));
            }
            data.flip();
            replacement=RenderSystem.getDevice().createBuffer(()->"FarAway planned LOD tiles",GpuBuffer.USAGE_VERTEX,data);
        } catch(RuntimeException e){lease.close();throw e;} finally{MemoryUtil.memFree(data);}
        releasePreviewTiles();
        previewTiles=replacement;previewTileLease=lease;previewTileCount=count;
        uploadedPreviewSquares=squares;uploadedPreviewMin=min;uploadedPreviewMax=max;
        previewChunkX=plan.x()>>4;previewChunkZ=plan.z()>>4;previewSeaLevel=plan.seaLevel();
    }

    private void releasePreviewTiles() {
        retire(previewTiles,previewTileLease);
        previewTiles=null;previewTileLease=null;previewTileCount=0;uploadedPreviewSquares=null;
    }

    private void preparePreviewLines(PlannedOutlines plan,int mode) {
        var edges=plan.edges();
        if(mode<2 || edges.isEmpty()) {releasePreviewLines();return;}
        if(previewLines!=null && uploadedPreviewMode==mode && uploadedPreviewEdges==edges)return;
        int count=edges.size()*2;
        int bytes=Math.multiplyExact(count,16);var lease=gpuMemory.tryReserve(bytes);if(lease==null)return;
        double anchorX=plan.x(),anchorZ=plan.z();int seaLevel=plan.seaLevel();
        var data=MemoryUtil.memAlloc(bytes).order(java.nio.ByteOrder.nativeOrder());
        GpuBuffer replacement;
        try {
            for(var edge:edges) {
                if(mode==2 && !edge.outer())continue;
                int y=edge.outer()?0:seaLevel,color=edge.outer()?0xff0000:0xff008c;
                previewPoint(data,edge.x1()-anchorX,y,edge.z1()-anchorZ,color);previewPoint(data,edge.x2()-anchorX,y,edge.z2()-anchorZ,color);
            }
            data.flip();count=data.remaining()/16;
            if(count==0){lease.close();releasePreviewLines();return;}
            replacement=RenderSystem.getDevice().createBuffer(()->"FarAway batched preview",GpuBuffer.USAGE_VERTEX,data);
        } catch(RuntimeException e){lease.close();throw e;} finally{MemoryUtil.memFree(data);}
        releasePreviewLines();
        previewLines=replacement;previewLineLease=lease;previewLineCount=count;previewAnchorX=anchorX;previewAnchorZ=anchorZ;
        uploadedPreviewEdges=edges;uploadedPreviewMode=mode;
    }
    private void releasePreviewLines() {
        retire(previewLines,previewLineLease);
        previewLines=null;previewLineLease=null;previewLineCount=0;uploadedPreviewEdges=null;
    }
    private static void previewPoint(ByteBuffer data,double x,double y,double z,int color) {
        data.putFloat((float)x).putFloat((float)y).putFloat((float)z).put((byte)(color>>16)).put((byte)(color>>8)).put((byte)color).put((byte)255);
    }

    /** Executed after the complete world render, including transparency and Hi-Z paint. */
    void renderOverlay(RenderTarget target,CameraRenderState camera) {
        var settings=LodSettings.get();
        boolean plannedTiles=settings.showPlannedLods() && previewTiles!=null && previewTileCount>0;
        boolean plannedEdges=settings.previewMode()>=2 && previewLines!=null && previewLineCount>0;
        boolean debugFrustum=uploadedFrustum!=null && uploadedFrustum==Freecam.frustum();
        if(!plannedTiles && !plannedEdges && !debugFrustum)return;
        var encoder=RenderSystem.getDevice().createCommandEncoder();
        try(var pass=encoder.createRenderPass(()->"FarAway outline overlay",target.getColorTextureView(),java.util.Optional.empty(),target.getDepthTextureView(),java.util.OptionalDouble.empty())) {
            if(plannedTiles) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(PLANNED_LODS));RenderSystem.bindDefaultUniforms(pass);
                var transform=new Matrix4f(camera.viewRotationMatrix).translate((float)(16.0*previewChunkX-camera.pos.x),
                    (float)(previewSeaLevel-camera.pos.y),(float)(16.0*previewChunkZ-camera.pos.z));
                var anchor=new Matrix4f().setColumn(0,new Vector4f(previewChunkX,previewChunkZ,0,0));
                pass.setUniform("DynamicTransforms",profiledTransform(transform,new Vector4f(1),new Vector3f(),anchor));
                pass.setUniform("FarAwayLodColors",previewPalette);
                pass.setVertexBuffer(0,previewTiles.slice());pass.draw(8,previewTileCount,0,0);
            }
            if(plannedEdges) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(FRUSTUM_EDGES_OVERLAY));RenderSystem.bindDefaultUniforms(pass);
                var transform=new Matrix4f(camera.viewRotationMatrix).translate((float)(previewAnchorX-camera.pos.x),(float)-camera.pos.y,(float)(previewAnchorZ-camera.pos.z));
                pass.setUniform("DynamicTransforms",profiledTransform(transform,new Vector4f(1,1,1,1),new Vector3f(),new Matrix4f()));
                pass.setVertexBuffer(0,previewLines.slice());pass.draw(previewLineCount,1,0,0);
            }
            if(debugFrustum) drawFreecamFrustum(pass,camera,true);
        }
        encoder.submit();
    }

    void drawFreecamFrustum(RenderPass pass,CameraRenderState camera,boolean overlay) {
        var shape=uploadedFrustum;
        if(shape==null || shape!=Freecam.frustum()) return;
        int first=overlay?0:frustumFrameVertices;
        int count=overlay?frustumFrameVertices:frustumLineVertices-frustumFrameVertices;
        if(count==0) return;
        var origin=shape.origin();
        var transform=new Matrix4f(camera.viewRotationMatrix).translate((float)(origin.x-camera.pos.x),(float)(origin.y-camera.pos.y),(float)(origin.z-camera.pos.z));
        var uniform=profiledTransform(transform,new Vector4f(1,1,0,1),new Vector3f(),new Matrix4f());
        pass.setPipeline(RenderSystem.getCompiledPipeline(overlay?FRUSTUM_EDGES_OVERLAY:GEN_PREVIEW)); RenderSystem.bindDefaultUniforms(pass);
        pass.setUniform("DynamicTransforms",uniform); pass.setVertexBuffer(0,frustumLines.slice()); pass.draw(count,1,first,0);
        if(overlay) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(FRUSTUM_ARROW)); RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms",uniform); pass.setVertexBuffer(0,frustumArrow.slice()); pass.draw(3,1,0,0);
        }
    }
    private static void frustumVertex(ByteBuffer buffer,net.minecraft.world.phys.Vec3 point) {
        buffer.putFloat((float)point.x).putFloat((float)point.y).putFloat((float)point.z).putInt(-1);
    }
}
