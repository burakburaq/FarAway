package dev.faraway.k7q4m9.lod.mesh;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import dev.faraway.k7q4m9.lod.tiles.HeightmapTile;
import dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns;
import dev.faraway.k7q4m9.lod.mesh.TileMesh.MeshPerimeter;
import dev.faraway.k7q4m9.lod.mesh.TileMesh.VoxelSurface;
import dev.faraway.k7q4m9.lod.tiles.TileKey;

public final class HeightmapMeshBuilder {
    private static final int[][] DIR={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
    private static final int[] TRIANGLES={0,1,2,2,1,3};
    private static final int[][][] FACE={{{0,0,1},{0,1,1},{0,0,0},{0,1,0}},{{1,0,0},{1,1,0},{1,0,1},{1,1,1}},
        {{0,0,0},{1,0,0},{0,0,1},{1,0,1}},{{0,1,1},{1,1,1},{0,1,0},{1,1,0}},
        {{0,0,0},{0,1,0},{1,0,0},{1,1,0}},{{1,0,1},{1,1,1},{0,0,1},{0,1,1}}};
    public TileMesh buildStepped(Columns tile,BooleanSupplier cancelled) {
        return buildStepped(tile,cancelled,true,false);
    }
    public TileMesh buildStepped(Columns tile,BooleanSupplier cancelled,boolean binary) {
        return buildStepped(tile,cancelled,true,binary);
    }
    public TileMesh buildStepped(Columns tile,BooleanSupplier cancelled,boolean binary,TileMesh.Format format) {
        return buildStepped(tile,cancelled,true,binary,format);
    }
    TileMesh buildStepped(Columns tile,BooleanSupplier cancelled,boolean includeTerrain,boolean binary) {
        return buildStepped(tile,cancelled,includeTerrain,binary,TileMesh.Format.INDEXED);
    }
    TileMesh buildStepped(Columns tile,BooleanSupplier cancelled,boolean includeTerrain,boolean binary,TileMesh.Format format) {
        return buildStepped(tile,cancelled,includeTerrain,binary,format,null);
    }
    public TileMesh buildStepped(Columns tile,BooleanSupplier cancelled,boolean binary,TileMesh.Format format,
                                 DecorationMeshBuilder.BlockTint layerTint) {
        return buildStepped(tile,cancelled,true,binary,format,layerTint);
    }
    private TileMesh buildStepped(Columns tile,BooleanSupplier cancelled,boolean includeTerrain,boolean binary,
                                  TileMesh.Format format,DecorationMeshBuilder.BlockTint layerTint) {
        var writer=format.writer(tile.key(),layerTint);
        var water=new ByteArrayOutputStream();
        var vertex=ByteBuffer.allocate(16).order(ByteOrder.nativeOrder());
        int spacing=tile.key().spacing(),cells=tile.cells();
        var surfaceProfile=new VoxelSurface(tile);
        var perimeter=new MeshPerimeter(cells);
        for(int i=0;i<cells;i++) {
            int last=cells-1,opposite=last-i;
            int north=surfaceY(tile,i,0),east=surfaceY(tile,last,i);
            int south=surfaceY(tile,opposite,last),west=surfaceY(tile,0,opposite);
            perimeter.set(MeshPerimeter.NORTH,i,north,north);
            perimeter.set(MeshPerimeter.EAST,i,east,east);
            perimeter.set(MeshPerimeter.SOUTH,i,south,south);
            perimeter.set(MeshPerimeter.WEST,i,west,west);
        }
        for(int face=0;face<(includeTerrain?6:0);face++) {
            int planes=face<2 || face>=4?cells:tile.layers();
            int width=cells,height=face<2 || face>=4?tile.layers():cells;
            long[] mask=new long[width*height];
            for(int slice=0;slice<planes;slice++) {
                if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                for(int v=0;v<height;v++) for(int u=0;u<width;u++) {
                    int x=face<2?slice:u,y=face<2 || face>=4?v:slice,z=face<2?u:face>=4?slice:v;
                    int kind=tile.kind(x,y,z); long key=0;
                    if(kind==1) {
                        var d=DIR[face]; int neighbor=tile.kind(x+d[0],y+d[1],z+d[2]);
                        int surfaceTop=tile.terrainSurface(x,z);
                        int neighborTop=d[1]==0?tile.terrainSurface(x+d[0],z+d[2]):surfaceTop;
                        int clipBottom=d[1]==0?neighborTop:tile.bottom();
                        if(!tile.transparentWater() && d[1]==0 && tile.wet(x+d[0],z+d[2])) clipBottom=Math.max(clipBottom,tile.waterSurface(x+d[0],z+d[2]));
                        boolean heightStep=d[1]==0 && neighbor==kind && surfaceTop>neighborTop
                            && tile.bottom()+(y+1)*tile.stepY()>neighborTop && tile.bottom()+y*tile.stepY()<surfaceTop;
                        if(face!=2 && (heightStep || (neighbor!=kind && neighbor!=1)) && Math.min(surfaceTop,tile.bottom()+(y+1)*tile.stepY())>clipBottom) {
                            int top=surfaceTop;
                            if(top<=tile.bottom()+y*tile.stepY()) top=tile.bottom()+(y+1)*tile.stepY();
                            // Include the water clip floor in the greedy key; unequal shoreline
                            // clipping must never merge into a submerged rectangle.
                            key=((long)(tile.material(x,z,face)+1)<<32)|((long)(clipBottom+32768)<<16)|(top+32768);
                        }
                    }
                    mask[v*width+u]=key;
                }
                int direction=face,position=slice;
                BinaryGreedyMesher.Rectangle emit=(u,v,w,h,key) -> {
                    int f=direction,plane=position;
                    int x=f<2?plane:u,y=f<2 || f>=4?v:plane,z=f<2?u:f>=4?plane:v;
                    int dx=f<2?1:w,dy=f<2 || f>=4?h:1,dz=f<2?w:f>=4?1:h;
                    int material=(int)(key>>>32)-1,color=tile.surfaceColor(x,z),waterTop=(int)(key&65535)-32768,clipBottom=(int)((key>>>16)&65535)-32768;
                    float shade=f==3?1:f==2?.5f:f<2?.72f:.86f;
                    if(material!=0) color=0xffffff;
                    int lowerY=Math.max(clipBottom,Math.min(tile.bottom()+y*tile.stepY(),waterTop));
                    switch(f) {
                        case 0 -> { if(x==0) perimeter.lower(MeshPerimeter.WEST,cells-z-w,w,lowerY); }
                        case 1 -> { if(x==cells-1) perimeter.lower(MeshPerimeter.EAST,z,w,lowerY); }
                        case 4 -> { if(z==0) perimeter.lower(MeshPerimeter.NORTH,x,w,lowerY); }
                        case 5 -> { if(z==cells-1) perimeter.lower(MeshPerimeter.SOUTH,cells-x-w,w,lowerY); }
                    }
                    int c=writer.color(color,material+1,f);
                    int colorA=c,colorB=c,colorC=c,colorD=c;
                    if(material==0 && f==3 && tile.blendColors()) {
                        var corners=FACE[f];
                        int[] colors=new int[4];
                        for(int corner=0;corner<4;corner++)
                            colors[corner]=writer.color(cornerColor(tile,x+corners[corner][0]*dx,z+corners[corner][2]*dz),material+1,f);
                        colorA=colors[0];colorB=colors[1];colorC=colors[2];colorD=colors[3];
                    }
                    float low=Math.max(clipBottom,Math.min(tile.bottom()+y*tile.stepY(),waterTop));
                    float high=Math.max(clipBottom,Math.min(tile.bottom()+(y+dy)*tile.stepY(),waterTop));
                    writer.quad(f,x*(float)spacing,low,z*(float)spacing,dx*(float)spacing,high-low,dz*(float)spacing,colorA,colorB,colorC,colorD);
                };
                if(binary) {
                    var bits=BinaryGreedyMesher.plane(width,height);
                    for(int v=0;v<height;v++)for(int u=0;u<width;u++)if(mask[v*width+u]!=0)bits.add(u,v);
                    bits.merge((u,v) -> mask[v*width+u],cancelled,emit);
                } else GreedyMesher.merge(mask,width,height,cancelled,emit::emit);
            }
        }
        // Surface water is independent of the vertical sampling lattice. A shallow sea
        // layer must survive even when no coarse voxel sample lands inside the water.
        // These caps replace grid-water top faces; identical heights meet exactly at LOD edges.
        long[] surface=new long[cells*cells];
        int highestWater=tile.bottom();
        for(int z=0;z<cells;z++) for(int x=0;x<cells;x++) {
            surface[z*cells+x]=waterKey(tile,x,z);
            if(tile.wet(x,z))highestWater=Math.max(highestWater,tile.waterSurface(x,z));
        }
        GreedyMesher.merge(surface,cells,cells,cancelled,(x,z,w,h,key) -> {
            int top=tile.waterSurface(x,z);
            if(writer instanceof QuadEncoder q)q.water(x*(float)spacing,top,z*(float)spacing,w*(float)spacing,h*(float)spacing,tile.waterColor(x,z),tile.transparentWater());
            else surfaceQuad(water,vertex,tile,x,z,w,h,spacing,top);
        });
        int maxY=tile.oceanOnly()?tile.waterSurface(0,0):tile.bottom()+tile.layers()*tile.stepY();
        if(tile.transparentWater())maxY=Math.max(maxY,highestWater);
        return writer.finish(tile.key(),new byte[0],water.toByteArray(),tile.oceanOnly()?tile.waterSurface(0,0):tile.bottom(),maxY)
            .withVoxelSurface(surfaceProfile).withPerimeter(perimeter)
            .withWaterColors(cells,(x,z)->{
                int color=tile.waterColor(x,z)&0xffffff;
                if(!tile.transparentWater() || !tile.wet(x,z))return color;
                return color|(Math.clamp(tile.waterSurface(x,z)-tile.terrainSurface(x,z),1,255)<<24);
            },tile.transparentWater()?(x,z)->tile.wet(x,z)?tile.waterSurface(x,z):Integer.MIN_VALUE:null).withSurfaceAppearance(SurfaceAppearance.fromColumns(tile));
    }
    private static int surfaceY(Columns tile,int x,int z) {
        return tile.wet(x,z)?tile.waterSurface(x,z):tile.terrainSurface(x,z);
    }
    private static int cornerColor(Columns tile,int x,int z){return SurfaceAppearance.cornerTint(tile,x,z);}
    private static long waterKey(Columns tile,int x,int z) {
        return tile.wet(x,z)?(long)(tile.waterSurface(x,z)+32768)+1:0;
    }
    private static void surfaceQuad(ByteArrayOutputStream out,ByteBuffer vertex,Columns tile,int x,int z,int width,int height,int spacing,int top) {
        for(int corner:TRIANGLES) {
            var p=FACE[3][corner]; vertex.clear();
            int vx=x+p[0]*width,vz=z+p[2]*height;
            int color=tile.waterColor(x,z); // Fallback only; the shader reads the full sample grid.
            vertex.putFloat(vx*(float)spacing).putFloat(top).putFloat(vz*(float)spacing)
                .put((byte)(color>>16)).put((byte)(color>>8)).put((byte)color).put((byte)255);
            out.writeBytes(vertex.array());
        }
    }
}
