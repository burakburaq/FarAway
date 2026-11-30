package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.VoxelTile;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Greedy meshing of all six exposed directions, including cave ceilings and floors. */
public final class VoxelMeshBuilder {
    static final int[][] DIRECTIONS={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
    static final int[] TRIANGLES={0,1,2,2,1,3};
    static final int[][][] FACE={
        {{0,0,1},{0,1,1},{0,0,0},{0,1,0}},{{1,0,0},{1,1,0},{1,0,1},{1,1,1}},
        {{0,0,0},{1,0,0},{0,0,1},{1,0,1}},{{0,1,1},{1,1,1},{0,1,0},{1,1,0}},
        {{0,0,0},{0,1,0},{1,0,0},{1,1,0}},{{1,0,1},{1,1,1},{0,0,1},{0,1,1}}
    };

    public TileMesh build(VoxelTile tile,BooleanSupplier cancelled) { return build(tile,cancelled,false); }
    public TileMesh build(VoxelTile tile,BooleanSupplier cancelled,boolean binary) {return build(tile,cancelled,binary,TileMesh.Format.INDEXED);}
    public TileMesh build(VoxelTile tile,BooleanSupplier cancelled,boolean binary,TileMesh.Format format) {
        if(binary)return buildBinary(tile,cancelled,format);
        var surface=tile.surface();
        int cells=surface.cells(),layers=tile.range().layers(),spacing=tile.key().spacing();
        var writer=format.writer(tile.key());
        for(int face=0;face<6;face++) {
            boolean vertical=face<2 || face>=4;
            int planes=vertical?cells:layers,width=cells,height=vertical?layers:cells;
            long[] mask=new long[width*height];
            for(int plane=0;plane<planes;plane++) {
                if(cancelled.getAsBoolean())throw new CancellationException();
                for(int v=0;v<height;v++)for(int u=0;u<width;u++) {
                    int x=face<2?plane:u,y=vertical?v:plane,z=face<2?u:face>=4?plane:v;
                    var d=DIRECTIONS[face];
                    long appearance=0;
                    if(tile.solid(x,y,z) && tile.visibleAir(x+d[0],y+d[1],z+d[2])) {
                        // The lower dimension boundary is outside the represented terrain.
                        if(face!=2 || y>0) {
                            int material=tile.synthetic()?surface.material(x,z):TextureMaterial.block(tile.state(x,y,z),face);
                            int color=material==0?surface.surfaceColor(x,z):0xffffff;
                            appearance=((long)(material+1)<<24)|(color&0xffffff);
                        }
                    }
                    mask[v*width+u]=appearance;
                }
                int direction=face,position=plane;
                GreedyMesher.merge(mask,width,height,cancelled,(u,v,w,h,appearance) -> {
                    int x=direction<2?position:u,y=vertical?v:position,z=direction<2?u:direction>=4?position:v;
                    int dx=direction<2?1:w,dy=vertical?h:1,dz=direction<2?w:direction>=4?1:h;
                    int color=writer.color((int)appearance&0xffffff,(int)(appearance>>>24),direction);
                    writer.quad(direction,x*(float)spacing,tile.range().minY()+y*(float)tile.range().step(),z*(float)spacing,
                        dx*(float)spacing,dy*(float)tile.range().step(),dz*(float)spacing,color);
                });
            }
        }
        // Water caps and the compact vanilla-boundary profile share the existing surface path.
        var caps=new HeightmapMeshBuilder().buildStepped(surface,cancelled,false,false,format);
        var water=new byte[caps.waterVertices().remaining()];caps.waterVertices().get(water);
        return writer.finish(tile.key(),new byte[0],water,tile.range().minY(),tile.range().maxY())
            .withVoxelSurface(caps.voxelSurface()).withPerimeter(caps.perimeter()).withWaterColors(caps.waterColors());
    }
    private TileMesh buildBinary(VoxelTile tile,BooleanSupplier cancelled,TileMesh.Format format) {
        var surface=tile.surface();
        int cells=surface.cells(),layers=tile.range().layers(),spacing=tile.key().spacing(),step=tile.range().step();
        var volume=BinaryGreedyMesher.volume(cells,layers,tile::solid,tile::visibleAir,cancelled);
        var output=format.writer(tile.key());
        var materials=new java.util.HashMap<net.minecraft.world.level.block.state.BlockState,int[]>();
        for(int face=0;face<6;face++) {
            boolean vertical=face<2 || face>=4;
            int planes=vertical?cells:layers;
            for(int plane=0;plane<planes;plane++) {
                if(cancelled.getAsBoolean())throw new CancellationException();
                var mask=BinaryGreedyMesher.plane(cells,vertical?layers:cells);
                if(vertical) {
                    for(int u=0;u<cells;u++)for(int word=0;word<volume.words();word++) {
                        long bits=volume.exposed(face<2?plane:u,face<2?u:plane,face,word);
                        while(bits!=0) {
                            int y=(word<<6)+Long.numberOfTrailingZeros(bits);
                            mask.add(u,y);bits&=bits-1;
                        }
                    }
                } else if(face!=2 || plane>0) {
                    for(int z=0;z<cells;z++)for(int x=0;x<cells;x++)
                        if((volume.exposed(x,z,face,plane>>>6)&(1L<<(plane&63)))!=0)mask.add(x,z);
                }
                int f=face,position=plane;
                mask.merge((u,v) -> {
                    int x=f<2?position:u,y=vertical?v:position,z=f<2?u:f>=4?position:v;
                    int material;
                    if(tile.synthetic())material=surface.material(x,z);
                    else {
                        var state=tile.state(x,y,z);
                        int[] faces=materials.computeIfAbsent(state,block -> {
                            int[] result=new int[6];
                            for(int direction=0;direction<6;direction++)result[direction]=TextureMaterial.block(block,direction);
                            return result;
                        });
                        material=faces[f];
                    }
                    return ((long)(material+1)<<24)|(material==0?surface.surfaceColor(x,z)&0xffffffL:0xffffffL);
                },cancelled,(u,v,w,h,appearance) -> {
                    int x=f<2?position:u,y=vertical?v:position,z=f<2?u:f>=4?position:v;
                    int color=output.color((int)appearance&0xffffff,(int)(appearance>>>24),f);
                    output.quad(f,x*(float)spacing,tile.range().minY()+y*(float)step,z*(float)spacing,
                        (f<2?1:w)*(float)spacing,(vertical?h:1)*(float)step,(f<2?w:f>=4?1:h)*(float)spacing,color);
                });
            }
        }
        var caps=new HeightmapMeshBuilder().buildStepped(surface,cancelled,false,false,format);
        byte[] water=new byte[caps.waterVertices().remaining()];caps.waterVertices().get(water);
        return output.finish(tile.key(),new byte[0],format==TileMesh.Format.PACKED_QUADS?new byte[0]:water,tile.range().minY(),tile.range().maxY()).append(format==TileMesh.Format.PACKED_QUADS?caps:new TileMesh(tile.key(),new byte[0],new byte[0],new byte[0],0,0)).withVoxelSurface(caps.voxelSurface()).withPerimeter(caps.perimeter()).withWaterColors(caps.waterColors());
    }

}
