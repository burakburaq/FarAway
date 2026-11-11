package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.VoxelTile;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Greedy meshing of all six exposed directions, including cave ceilings and floors. */
public final class VoxelMeshBuilder {
    private static final int[][] DIRECTIONS={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
    private static final int[] TRIANGLES={0,1,2,2,1,3};
    private static final int[][][] FACE={
        {{0,0,1},{0,1,1},{0,0,0},{0,1,0}},{{1,0,0},{1,1,0},{1,0,1},{1,1,1}},
        {{0,0,0},{1,0,0},{0,0,1},{1,0,1}},{{0,1,1},{1,1,1},{0,1,0},{1,1,0}},
        {{0,0,0},{0,1,0},{1,0,0},{1,1,0}},{{1,0,1},{1,1,1},{0,0,1},{0,1,1}}
    };

    public TileMesh build(VoxelTile tile,BooleanSupplier cancelled) {
        var surface=tile.surface();
        int cells=surface.cells(),layers=tile.range().layers(),spacing=tile.key().spacing();
        var terrain=new ByteArrayOutputStream();
        var vertex=ByteBuffer.allocate(16).order(ByteOrder.nativeOrder());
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
                for(int v=0;v<height;v++)for(int u=0;u<width;) {
                    long appearance=mask[v*width+u];
                    if(appearance==0) {u++;continue;}
                    int w=1,h=1;
                    while(u+w<width && mask[v*width+u+w]==appearance)w++;
                    outer:while(v+h<height) {
                        for(int i=0;i<w;i++)if(mask[(v+h)*width+u+i]!=appearance)break outer;
                        h++;
                    }
                    for(int j=0;j<h;j++)java.util.Arrays.fill(mask,(v+j)*width+u,(v+j)*width+u+w,0);
                    int x=face<2?plane:u,y=vertical?v:plane,z=face<2?u:face>=4?plane:v;
                    int dx=face<2?1:w,dy=vertical?h:1,dz=face<2?w:face>=4?1:h;
                    float shade=face==3?1:face==2?.5f:face<2?.72f:.86f;
                    int r=Math.round(((appearance>>16)&255)*shade);
                    int g=Math.round(((appearance>>8)&255)*shade);
                    int b=Math.round((appearance&255)*shade);
                    for(int corner:TRIANGLES) {
                        var p=FACE[face][corner];
                        vertex.clear();
                        vertex.putFloat((x+p[0]*dx)*(float)spacing)
                            .putFloat(tile.range().minY()+(y+p[1]*dy)*(float)tile.range().step())
                            .putFloat((z+p[2]*dz)*(float)spacing)
                            .put((byte)r).put((byte)g).put((byte)b).put((byte)(appearance>>>24));
                        terrain.writeBytes(vertex.array());
                    }
                    u+=w;
                }
            }
        }
        // Water caps and the compact vanilla-boundary profile share the existing surface path.
        var caps=new HeightmapMeshBuilder().buildStepped(surface,cancelled,false);
        var water=new byte[caps.waterVertices().remaining()];caps.waterVertices().get(water);
        return new TileMesh(tile.key(),terrain.toByteArray(),new byte[0],water,tile.range().minY(),tile.range().maxY())
            .withVoxelSurface(caps.voxelSurface()).withPerimeter(caps.perimeter());
    }
}
