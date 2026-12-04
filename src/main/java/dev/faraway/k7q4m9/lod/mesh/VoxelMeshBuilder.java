package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.VoxelTile;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Emits visible interval boundaries directly; no dense 3D occupancy/material rebuild. */
public final class VoxelMeshBuilder {
    static final int[][] DIRECTIONS={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
    static final int[] TRIANGLES={0,1,2,2,1,3};
    static final int[][][] FACE={{{0,0,1},{0,1,1},{0,0,0},{0,1,0}},{{1,0,0},{1,1,0},{1,0,1},{1,1,1}},{{0,0,0},{1,0,0},{0,0,1},{1,0,1}},{{0,1,1},{1,1,1},{0,1,0},{1,1,0}},{{0,0,0},{0,1,0},{1,0,0},{1,1,0}},{{1,0,1},{1,1,1},{0,0,1},{0,1,1}}};
    private static final class Materials {int revision=-1;final java.util.IdentityHashMap<net.minecraft.world.level.block.state.BlockState,int[]> states=new java.util.IdentityHashMap<>();}
    private static final ThreadLocal<Materials> MATERIALS=ThreadLocal.withInitial(Materials::new);
    public TileMesh build(VoxelTile tile,BooleanSupplier cancelled){return build(tile,cancelled,false);}
    public TileMesh build(VoxelTile tile,BooleanSupplier cancelled,boolean binary){return build(tile,cancelled,binary,TileMesh.Format.INDEXED);}
    public TileMesh build(VoxelTile tile,BooleanSupplier cancelled,boolean binary,TileMesh.Format format){
        return build(tile,cancelled,binary,format,null);
    }
    public TileMesh build(VoxelTile tile,BooleanSupplier cancelled,boolean binary,TileMesh.Format format,
                          DecorationMeshBuilder.BlockTint layerTint){
        var output=format.writer(tile.key(),layerTint);var greedy=binary?null:new GreedyMesher.Faces();var bits=binary?new BinaryGreedyMesher.Faces():null;
        var cache=MATERIALS.get();int revision=TextureMaterial.revision();if(cache.revision!=revision||cache.states.size()>4096){cache.states.clear();cache.revision=revision;}
        int cells=tile.surface().cells(),step=tile.range().step(),spacing=tile.key().spacing();
        for(int z=0;z<cells;z++)for(int x=0;x<cells;x++){
            if(cancelled.getAsBoolean())throw new CancellationException();int low=0;
            for(int r=tile.firstRun(x,z);r<tile.afterRun(x,z);r++){
                int high=tile.runEnd(r);if(tile.airRun(r)){low=high;continue;}
                int[] materials;
                if(tile.synthetic()){materials=null;}else {var state=net.minecraft.world.level.block.Block.stateById(tile.runState(r));materials=cache.states.computeIfAbsent(state,s->{var a=new int[6];for(int f=0;f<6;f++)a[f]=TextureMaterial.block(s,f);return a;});}
                for(int face=0;face<6;face++){
                    int material=materials==null?tile.surface().material(x,z,face):materials[face],color=material==0?tile.surface().surfaceColor(x,z):0xffffff;
                    if(face==2||face==3){
                        int y=face==2?low:high-1,air=face==2?low-1:high;
                        if((face!=2||low>0)&&tile.visibleAir(x,air,z))add(greedy,bits,x,y,z,1,1,1,face,material+1,color);
                    }else {
                        var d=DIRECTIONS[face];int nx=x+d[0],nz=z+d[2],first=tile.runAt(nx,low,nz),start=first==tile.firstRun(nx,nz)?0:tile.runEnd(first-1);
                        for(int n=first;n<tile.afterRun(nx,nz);n++){
                            int end=tile.runEnd(n);if(start>=high)break;
                            if(end>low&&tile.airRun(n)&&tile.exteriorRun(n)){int bottom=Math.max(low,start),top=Math.min(high,end);if(top>bottom)add(greedy,bits,x,bottom,z,1,top-bottom,1,face,material+1,color);}
                            start=end;
                        }
                    }
                }
                low=high;
            }
        }
        GreedyMesher.FaceRectangle emit=(f,plane,u,v,w,h,material,color)->{
            int x=f<2?plane:u,y=f<2||f>=4?v:plane,z=f<2?u:f>=4?plane:v;
            output.quad(f,x*(float)spacing,tile.range().minY()+y*(float)step,z*(float)spacing,
                (f<2?1:w)*(float)spacing,(f<2||f>=4?h:1)*(float)step,(f<2?w:f>=4?1:h)*(float)spacing,output.color(color,material,f));
        };
        if(binary)bits.emit(cancelled,emit);else greedy.emit(cancelled,emit);
        var caps=new HeightmapMeshBuilder().buildStepped(tile.surface(),cancelled,false,false,format);byte[] water=new byte[caps.waterVertices().remaining()];caps.waterVertices().get(water);
        var mesh=output.finish(tile.key(),new byte[0],format==TileMesh.Format.PACKED_QUADS?new byte[0]:water,tile.range().minY(),tile.range().maxY());
        if(format==TileMesh.Format.PACKED_QUADS)mesh=mesh.append(caps);
        return mesh.withVoxelSurface(caps.voxelSurface()).withPerimeter(caps.perimeter()).withWaterColors(caps.waterColors());
    }
    private static void add(GreedyMesher.Faces greedy,BinaryGreedyMesher.Faces binary,int x,int y,int z,int dx,int dy,int dz,int f,int material,int color){if(binary!=null)binary.add(x,y,z,dx,dy,dz,f,material,color);else greedy.add(x,y,z,dx,dy,dz,f,material,color);}
}
