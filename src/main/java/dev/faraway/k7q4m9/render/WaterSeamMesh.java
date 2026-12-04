package dev.faraway.k7q4m9.render;

import dev.faraway.k7q4m9.lod.generation.TileTransitions.Clip;
import dev.faraway.k7q4m9.lod.mesh.TileMesh;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.phys.shapes.Shapes;

/** Replaces one block of LOD water along drawable vanilla water edges. */
final class WaterSeamMesh {
    private static final int[] TRIANGLES={0,2,1,1,2,3};
    private static final int[] EMPTY_HEIGHTS=new int[0];

    record Surface(TileKey key,int side,int planeY,int[] heights,int[] colors,byte[] planeTint,int[] planeBed) {
        static Surface of(TileMesh mesh) {
            var water=mesh.waterColors();
            if(water!=null && water.heights().length!=0)
                return new Surface(mesh.key(),water.side(),0,water.heights(),water.rgb(),null,null);
            var plane=mesh.plane();
            if(plane==null || plane.materials()==null || plane.materials().waterBed().length==0)return null;
            return new Surface(mesh.key(),plane.side(),plane.planeY(),EMPTY_HEIGHTS,null,plane.rgba(),plane.materials().waterBed());
        }

        private Cell waterAt(int x,int z) {
            int i=z/key.spacing()*side+x/key.spacing();
            if(heights.length!=0)
                return heights[i]==Integer.MIN_VALUE?null:new Cell(heights[i],colors[i]&0xffffff,0);
            int bed=planeBed[i];
            if(bed==0)return null;
            int p=i*4,rgb=((planeTint[p]&255)<<16)|((planeTint[p+1]&255)<<8)|(planeTint[p+2]&255);
            return new Cell(planeY,rgb,bed);
        }
    }

    record Source(Surface surface,List<Clip> clips) {}
    record Payload(ByteBuffer vertices,ByteBuffer mask,int originX,int originZ) {}
    private static final class Cell {
        final float[] corners;
        final int tint,bed;
        int edges;
        Cell(float y,int tint,int bed){corners=new float[]{y,y,y,y};this.tint=tint;this.bed=bed;}
    }

    static Payload build(ClientLevel level,List<VanillaCoverage.Edge> edges,List<Source> sources) {
        if(edges.isEmpty()||sources.isEmpty())return null;
        var cells=new HashMap<Long,Cell>();
        var at=new BlockPos.MutableBlockPos();
        for(var edge:edges)for(int along=0;along<16;along++){
            int x=edge.insideX(along),z=edge.insideZ(along),y=edge.height(along)-1;
            var state=edge.block(along,y,at);
            var fluid=state.getFluidState();
            if(!fluid.is(FluidTags.WATER) || state.isSolidRender())continue;
            at.set(x,y+1,z);
            var above=level.getBlockState(at);
            if(fluid.getType().isSame(above.getFluidState().getType()) ||
                above.canOcclude() && above.getFaceOcclusionShape(Direction.DOWN)==Shapes.block())continue;
            int lodX=x+edge.dx(),lodZ=z+edge.dz();
            // A coarse wet sample can straddle a dry bank. Use the live halo to confirm continuity.
            if(!level.hasChunk(lodX>>4,lodZ>>4)
                || !level.getFluidState(at.set(lodX,y,lodZ)).is(FluidTags.WATER)
                && !level.getFluidState(at.set(lodX,y-1,lodZ)).is(FluidTags.WATER))continue;
            long key=key(lodX,lodZ);
            var cell=cells.get(key);
            if(cell==null){cell=lodCell(sources,lodX,lodZ);if(cell==null)continue;}
            int across=edge.dx()>0||edge.dz()>0?0:1;
            int first=edge.dx()!=0?across:across*2,second=first+(edge.dx()!=0?2:1);
            // At the common boundary, the vanilla and LOD corner coordinates are identical.
            int other=1-across;
            int ax=edge.dx()!=0?other*2-1:-1,az=edge.dz()!=0?other*2-1:-1;
            int bx=edge.dx()!=0?ax:1,bz=edge.dz()!=0?az:1;
            float start=corner(level,fluid.getType(),x,y,z,ax,az);
            float end=corner(level,fluid.getType(),x,y,z,bx,bz);
            if(!Float.isFinite(start)||!Float.isFinite(end))continue;
            cell.corners[first]=y+start-.001f;
            cell.corners[second]=y+end-.001f;
            cell.edges|=1<<side(edge.face().getOpposite());
            cells.put(key,cell);
        }
        if(cells.isEmpty())return null;
        return encode(cells,edges.getFirst().x()*16,edges.getFirst().z()*16);
    }

    private static Cell lodCell(List<Source> sources,int x,int z){
        for(var source:sources){
            var surface=source.surface;
            int lx=x-surface.key.originX(),lz=z-surface.key.originZ();
            if(lx<0||lz<0||lx>=surface.key.blocks()||lz>=surface.key.blocks())continue;
            for(var clip:source.clips)if(lx>=clip.minX()&&lx<clip.maxX()&&lz>=clip.minZ()&&lz<clip.maxZ())
                return surface.waterAt(lx,lz);
        }
        return null;
    }

    private static int side(Direction face) {
        return switch(face){case WEST->0;case EAST->1;case NORTH->2;case SOUTH->3;default->throw new IllegalArgumentException();};
    }
    private static long key(int x,int z){return ((long)x<<32)|(z&0xffffffffL);}

    private static Payload encode(Map<Long,Cell> cells,int originX,int originZ) {
        int minX=Integer.MAX_VALUE,minZ=Integer.MAX_VALUE,maxX=Integer.MIN_VALUE,maxZ=Integer.MIN_VALUE;
        for(long key:cells.keySet()){
            int x=(int)(key>>32)>>4,z=(int)key>>4;
            minX=Math.min(x,minX);minZ=Math.min(z,minZ);maxX=Math.max(x,maxX);maxZ=Math.max(z,maxZ);
        }
        int width=maxX-minX+1,height=maxZ-minZ+1;
        var mask=ByteBuffer.allocate((4+width*height*2)*4).order(ByteOrder.nativeOrder());
        mask.putInt(minX).putInt(minZ).putInt(width).putInt(height);
        var data=ByteBuffer.allocate(cells.size()*6*VanillaSeamMesh.VERTEX_BYTES).order(ByteOrder.nativeOrder());
        for(var entry:cells.entrySet()){
            int x=(int)(entry.getKey()>>32),z=entry.getKey().intValue();
            var cell=entry.getValue();
            int chunk=((z>>4)-minZ)*width+(x>>4)-minX;
            for(int side=0;side<4;side++)if((cell.edges&(1<<side))!=0){
                int along=side<2?z&15:x&15,at=16+(chunk*2+side/2)*4;
                mask.putInt(at,mask.getInt(at)|(1<<(along+(side&1)*16)));
            }
            for(int vertex:TRIANGLES){
                data.putFloat(x-originX+(vertex&1)).putFloat(cell.corners[vertex]).putFloat(z-originZ+(vertex>>1));
                data.put((byte)(cell.tint>>16)).put((byte)(cell.tint>>8)).put((byte)cell.tint).put((byte)255).putInt(cell.bed);
            }
        }
        return new Payload(data.flip(),mask.position(0),originX,originZ);
    }

    static long neighborRevision(ClientLevel level,VanillaCoverage.Edge edge){
        long revision=0;
        for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
            LevelChunk chunk=level.getChunkSource().getChunk(edge.x()+dx,edge.z()+dz,ChunkStatus.FULL,false);
            if(chunk==null){revision*=31;continue;}
            revision=31*revision+System.identityHashCode(chunk);
            revision=31*revision+((VanillaCoverage.ChunkBorderRevision)chunk).faraway$stateRevision();
        }
        return revision;
    }

    /** Vanilla weights tall fluid neighbors ten times as much as low fluid or air. */
    static float corner(BlockGetter level,Fluid type,int x,int y,int z,int dx,int dz) {
        var at=new BlockPos.MutableBlockPos();
        float own=height(level,type,at,x,y,z);
        float a=height(level,type,at,x+dx,y,z),b=height(level,type,at,x,y,z+dz);
        float c=a>0 || b>0?height(level,type,at,x+dx,y,z+dz):-1;
        return weightedCorner(own,a,b,c);
    }

    static float weightedCorner(float own,float a,float b,float diagonal) {
        if(own>=1||a>=1||b>=1||diagonal>=1)return 1;
        float wa=weight(a),wb=weight(b),wc=weight(diagonal),self=weight(own);
        return (own*self+a*wa+b*wb+diagonal*wc)/(self+wa+wb+wc);
    }

    private static float weight(float height){return height>=.8f?10:height>=0?1:0;}
    private static float height(BlockGetter level,Fluid type,BlockPos.MutableBlockPos at,int x,int y,int z){
        if(level instanceof ClientLevel client && !client.hasChunk(x>>4,z>>4))return Float.NaN;
        var state=level.getBlockState(at.set(x,y,z));var fluid=state.getFluidState();
        if(!type.isSame(fluid.getType()))return state.isSolid()?-1:0;
        return type.isSame(level.getFluidState(at.set(x,y+1,z)).getType())?1:fluid.getOwnHeight();
    }
}
