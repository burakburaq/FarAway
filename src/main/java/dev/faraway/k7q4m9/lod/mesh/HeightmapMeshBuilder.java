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
    public TileMesh buildSmooth(HeightmapTile tile, BooleanSupplier cancelled) {
        int cells=tile.cells(),side=tile.verticesPerSide();
        ByteBuffer vertices = buffer((side*side + cells*cells*4 + cells*16) * 16);
        ByteBuffer indices = buffer((cells*cells*12 + cells*24) * 2);
        ByteBuffer water = buffer((cells*cells*12 + cells*24) * 16);
        for (int z = 0; z < side; z++) for (int x = 0; x < side; x++) {
            float nx = (tile.haloHeight(x - 1, z) - tile.haloHeight(x + 1, z)) / (2f * tile.key().spacing());
            float nz = (tile.haloHeight(x, z - 1) - tile.haloHeight(x, z + 1)) / (2f * tile.key().spacing());
            double length = Math.sqrt(nx * nx + nz * nz + 1);
            float light = (float)(.55 + .45 * Math.max(0, (nx * .35 + .87 + nz * .35) / length));
            emit(vertices, x * tile.key().spacing(), tile.height(x,z), z * tile.key().spacing(), shade(tile.material(x,z).terrainColor(), light));
        }
        for (int z = 0; z < cells; z++) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            for (int x = 0; x < cells; x++) {
                int a = z * side + x, b = a + 1, c = a + side, d = c + 1;
                triangle(vertices, indices, tile, a, c, b);
                triangle(vertices, indices, tile, b, c, d);
                waterTriangle(water, tile, a, c, b);
                waterTriangle(water, tile, b, c, d);
            }
        }
        // Downward edge curtains cover the height mismatch between independent LOD grids.
        // They do not alter sample quality or require regenerating a neighboring tile.
        var perimeter=new MeshPerimeter(cells);
        for(int i=0;i<cells;i++) {
            skirt(vertices,indices,tile,perimeter,MeshPerimeter.NORTH,i,i,0,i+1,0);
            skirt(vertices,indices,tile,perimeter,MeshPerimeter.EAST,i,cells,i,cells,i+1);
            skirt(vertices,indices,tile,perimeter,MeshPerimeter.SOUTH,i,cells-i,cells,cells-1-i,cells);
            skirt(vertices,indices,tile,perimeter,MeshPerimeter.WEST,i,0,cells-i,0,cells-1-i);
        }
        return new TileMesh(tile.key(), indices.position()==0?new byte[0]:Arrays.copyOf(vertices.array(),vertices.position()), Arrays.copyOf(indices.array(), indices.position()),
            Arrays.copyOf(water.array(), water.position()), -64, tile.maxY()).withPerimeter(perimeter);
    }
    private static void skirt(ByteBuffer vertices,ByteBuffer indices,HeightmapTile tile,MeshPerimeter perimeter,
                              int side,int cell,int ax,int az,int bx,int bz) {
        perimeter.set(side,cell,tile.wet(ax,az)?tile.waterHeight(ax,az):tile.height(ax,az),
            tile.wet(bx,bz)?tile.waterHeight(bx,bz):tile.height(bx,bz));
        if(!tile.terrain(ax,az) || !tile.terrain(bx,bz) || tile.wet(ax,az) || tile.wet(bx,bz)) return;
        float aX=ax*tile.key().spacing(),aZ=az*tile.key().spacing(),bX=bx*tile.key().spacing(),bZ=bz*tile.key().spacing();
        int ox=az==bz?0:ax==0?-1:1,oz=ax==bx?0:az==0?-1:1;
        int floor=-64;
        if(tile.haloWet(ax+ox,az+oz)) floor=Math.max(floor,tile.haloWaterHeight(ax+ox,az+oz));
        if(tile.haloWet(bx+ox,bz+oz)) floor=Math.max(floor,tile.haloWaterHeight(bx+ox,bz+oz));
        if(Math.min(tile.height(ax,az),tile.height(bx,bz))<=floor) return;
        perimeter.set(side,cell,floor,floor);
        int base=vertices.position()/16;
        emit(vertices,aX,tile.height(ax,az),aZ,tile.material(ax,az).terrainColor());
        emit(vertices,bX,tile.height(bx,bz),bZ,tile.material(bx,bz).terrainColor());
        emit(vertices,aX,floor,aZ,tile.material(ax,az).terrainColor());
        emit(vertices,bX,floor,bZ,tile.material(bx,bz).terrainColor());
        for(int n:new int[]{0,1,2,1,3,2}) indices.putShort((short)(base+n));
    }
    private static void triangle(ByteBuffer vertices,ByteBuffer out,HeightmapTile tile,int a,int b,int c) {
        if(!tile.terrain(a%tile.verticesPerSide(),a/tile.verticesPerSide()) || !tile.terrain(b%tile.verticesPerSide(),b/tile.verticesPerSide()) || !tile.terrain(c%tile.verticesPerSide(),c/tile.verticesPerSide())) return;
        int[] ids={a,b,c}; float level=0; int wet=0;
        for(int id:ids) if(tile.wet(id%tile.verticesPerSide(),id/tile.verticesPerSide())) { level+=tile.waterHeight(id%tile.verticesPerSide(),id/tile.verticesPerSide()); wet++; }
        if(wet==3) return; // No seabed geometry underneath opaque water.
        if(wet==0) { out.putShort((short)a).putShort((short)b).putShort((short)c); return; }
        level/=wet;
        float[] depth=new float[3];
        for(int i=0;i<3;i++) {
            int x=ids[i]%tile.verticesPerSide(),z=ids[i]/tile.verticesPerSide();
            depth[i]=tile.wet(x,z)?tile.height(x,z)-tile.waterHeight(x,z):Math.max(.01f,tile.height(x,z)-level);
        }
        int[] polygon=new int[4]; int count=0;
        for(int i=0;i<3;i++) {
            int prev=(i+2)%3;
            if((depth[prev]>0)!=(depth[i]>0)) {
                float t=depth[prev]/(depth[prev]-depth[i]);
                int pa=ids[prev]*16,pb=ids[i]*16,newIndex=vertices.position()/16;
                float x=vertices.getFloat(pa)+(vertices.getFloat(pb)-vertices.getFloat(pa))*t;
                float z=vertices.getFloat(pa+8)+(vertices.getFloat(pb+8)-vertices.getFloat(pa+8))*t;
                int color=0;
                for(int ch=0;ch<3;ch++) color=(color<<8)|Math.round(Byte.toUnsignedInt(vertices.get(pa+12+ch))+(Byte.toUnsignedInt(vertices.get(pb+12+ch))-Byte.toUnsignedInt(vertices.get(pa+12+ch)))*t);
                emit(vertices,x,level,z,color); polygon[count++]=newIndex;
            }
            if(depth[i]>0) polygon[count++]=ids[i];
        }
        for(int i=1;i+1<count;i++) out.putShort((short)polygon[0]).putShort((short)polygon[i]).putShort((short)polygon[i+1]);
    }
    private static void waterTriangle(ByteBuffer out, HeightmapTile tile, int a, int b, int c) {
        int[] ids = {a,b,c};
        float level = 0;
        int wet = 0, color = 0;
        for (int id : ids) if (tile.wet(id%tile.verticesPerSide(),id/tile.verticesPerSide())) {
            level += tile.waterHeight(id%tile.verticesPerSide(),id/tile.verticesPerSide()); wet++; color = tile.material(id%tile.verticesPerSide(),id/tile.verticesPerSide()).waterColor();
        }
        if (wet == 0) return;
        level /= wet;
        Point[] input = new Point[3];
        for (int i = 0; i < 3; i++) {
            int x = ids[i]%tile.verticesPerSide(), z = ids[i]/tile.verticesPerSide();
            float surface = tile.wet(x,z) ? tile.waterHeight(x,z) : level;
            float depth = tile.wet(x,z) ? surface - tile.height(x,z) : Math.min(-.01f, surface - tile.height(x,z));
            input[i] = new Point(x*tile.key().spacing(), surface, z*tile.key().spacing(), depth);
        }
        Point[] clipped = new Point[4];
        int count = 0;
        for (int i = 0; i < 3; i++) {
            Point prev = input[(i+2)%3], current = input[i];
            if ((prev.depth > 0) != (current.depth > 0)) {
                float t = prev.depth / (prev.depth-current.depth);
                clipped[count++] = new Point(prev.x+(current.x-prev.x)*t, prev.y+(current.y-prev.y)*t,
                    prev.z+(current.z-prev.z)*t, 0);
            }
            if (current.depth > 0) clipped[count++] = current;
        }
        for (int i = 1; i+1 < count; i++) {
            for (Point p : new Point[]{clipped[0],clipped[i],clipped[i+1]}) emit(out,p.x,p.y,p.z,color);
        }
    }
    private static int shade(int rgb, float light) {
        int r = Math.min(255,Math.round((rgb>>16&255)*light));
        int g = Math.min(255,Math.round((rgb>>8&255)*light));
        int b = Math.min(255,Math.round((rgb&255)*light));
        return r<<16 | g<<8 | b;
    }
    private static void emit(ByteBuffer out, float x, float y, float z, int rgb) {
        out.putFloat(x).putFloat(y).putFloat(z).put((byte)(rgb>>16)).put((byte)(rgb>>8)).put((byte)rgb).put((byte)255);
    }
    private static ByteBuffer buffer(int bytes) { return ByteBuffer.allocate(bytes).order(ByteOrder.nativeOrder()); }
    private record Point(float x,float y,float z,float depth) {}

    private static final int[][] DIR={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
    private static final int[] TRIANGLES={0,1,2,2,1,3};
    private static final int[][][] FACE={{{0,0,1},{0,1,1},{0,0,0},{0,1,0}},{{1,0,0},{1,1,0},{1,0,1},{1,1,1}},
        {{0,0,0},{1,0,0},{0,0,1},{1,0,1}},{{0,1,1},{1,1,1},{0,1,0},{1,1,0}},
        {{0,0,0},{0,1,0},{1,0,0},{1,1,0}},{{1,0,1},{1,1,1},{0,0,1},{0,1,1}}};
    public TileMesh buildStepped(Columns tile,BooleanSupplier cancelled) {
        return buildStepped(tile,cancelled,true);
    }
    TileMesh buildStepped(Columns tile,BooleanSupplier cancelled,boolean includeTerrain) {
        var terrain=new ByteArrayOutputStream(); var water=new ByteArrayOutputStream();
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
        for(int f=0;f<(includeTerrain?6:0);f++) {
            int planes=f<2 || f>=4?cells:tile.layers();
            int width=cells,height=f<2 || f>=4?tile.layers():cells;
            long[] mask=new long[width*height];
            for(int plane=0;plane<planes;plane++) {
                if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                for(int v=0;v<height;v++) for(int u=0;u<width;u++) {
                    int x=f<2?plane:u,y=f<2 || f>=4?v:plane,z=f<2?u:f>=4?plane:v;
                    int kind=tile.kind(x,y,z); long key=0;
                    if(kind==1 && !tile.wet(x,z)) {
                        var d=DIR[f]; int neighbor=tile.kind(x+d[0],y+d[1],z+d[2]);
                        int surfaceTop=tile.terrainSurface(x,z);
                        int neighborTop=d[1]==0?tile.terrainSurface(x+d[0],z+d[2]):surfaceTop;
                        int clipBottom=d[1]==0?neighborTop:tile.bottom();
                        if(d[1]==0 && tile.wet(x+d[0],z+d[2])) clipBottom=Math.max(clipBottom,tile.waterSurface(x+d[0],z+d[2]));
                        boolean heightStep=d[1]==0 && neighbor==kind && surfaceTop>neighborTop
                            && tile.bottom()+(y+1)*tile.stepY()>neighborTop && tile.bottom()+y*tile.stepY()<surfaceTop;
                        if(f!=2 && (heightStep || (neighbor!=kind && neighbor!=1)) && Math.min(surfaceTop,tile.bottom()+(y+1)*tile.stepY())>clipBottom) {
                            int top=surfaceTop;
                            if(top<=tile.bottom()+y*tile.stepY()) top=tile.bottom()+(y+1)*tile.stepY();
                            // Include the water clip floor in the greedy key; unequal shoreline
                            // clipping must never merge into a submerged rectangle.
                            key=((long)(tile.material(x,z)+1)<<56)|((long)(clipBottom+32768)<<40)|((long)(top+32768)<<24);
                        }
                    }
                    mask[v*width+u]=key;
                }
                for(int v=0;v<height;v++) for(int u=0;u<width;) {
                    long key=mask[v*width+u]; if(key==0) {u++;continue;}
                    int w=1,h=1;
                    while(u+w<width && mask[v*width+u+w]==key) w++;
                    outer:while(v+h<height) { for(int j=0;j<w;j++) if(mask[(v+h)*width+u+j]!=key) break outer; h++; }
                    for(int j=0;j<h;j++) java.util.Arrays.fill(mask,(v+j)*width+u,(v+j)*width+u+w,0);
                    int x=f<2?plane:u,y=f<2 || f>=4?v:plane,z=f<2?u:f>=4?plane:v;
                    int dx=f<2?1:w,dy=f<2 || f>=4?h:1,dz=f<2?w:f>=4?1:h;
                    int material=(int)(key>>>56)-1,color=tile.surfaceColor(x,z),waterTop=(int)((key>>>24)&65535)-32768,clipBottom=(int)((key>>>40)&65535)-32768;
                    float shade=f==3?1:f==2?.5f:f<2?.72f:.86f;
                    if(material!=0) color=0xffffff;
                    int r=Math.round((color>>16&255)*shade),g=Math.round((color>>8&255)*shade),b=Math.round((color&255)*shade);
                    int lowerY=Math.max(clipBottom,Math.min(tile.bottom()+y*tile.stepY(),waterTop));
                    switch(f) {
                        case 0 -> { if(x==0) perimeter.lower(MeshPerimeter.WEST,cells-z-w,w,lowerY); }
                        case 1 -> { if(x==cells-1) perimeter.lower(MeshPerimeter.EAST,z,w,lowerY); }
                        case 4 -> { if(z==0) perimeter.lower(MeshPerimeter.NORTH,x,w,lowerY); }
                        case 5 -> { if(z==cells-1) perimeter.lower(MeshPerimeter.SOUTH,cells-x-w,w,lowerY); }
                    }
                    var out=terrain;
                    for(int corner:TRIANGLES) {
                        var p=FACE[f][corner]; vertex.clear();
                        int vr=r,vg=g,vb=b;
                        if(material==0 && f==3 && tile.blendColors()) {
                            int vx=x+p[0]*dx,vz=z+p[2]*dz;
                            int blended=cornerColor(tile,vx,vz);
                            vr=(blended>>16)&255; vg=(blended>>8)&255; vb=blended&255;
                        }
                        float py=tile.bottom()+(y+p[1]*dy)*tile.stepY();
                        py=Math.max(clipBottom,Math.min(py,waterTop));
                        vertex.putFloat((x+p[0]*dx)*(float)spacing).putFloat(py).putFloat((z+p[2]*dz)*(float)spacing)
                            .put((byte)vr).put((byte)vg).put((byte)vb).put((byte)(material+1));
                        out.writeBytes(vertex.array());
                    }
                    u+=w;
                }
            }
        }
        // Surface water is independent of the vertical sampling lattice. A shallow sea
        // layer must survive even when no coarse voxel sample lands inside the water.
        // These caps replace grid-water top faces; identical heights meet exactly at LOD edges.
        long[] surface=new long[cells*cells];
        for(int z=0;z<cells;z++) for(int x=0;x<cells;x++) surface[z*cells+x]=waterKey(tile,x,z);
        for(int z=0;z<cells;z++) for(int x=0;x<cells;) {
            if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            long key=surface[z*cells+x]; if(key==0) { x++; continue; }
            int w=1,h=1;
            while(x+w<cells && surface[z*cells+x+w]==key) w++;
            outer:while(z+h<cells) { for(int j=0;j<w;j++) if(surface[(z+h)*cells+x+j]!=key) break outer; h++; }
            for(int j=0;j<h;j++) java.util.Arrays.fill(surface,(z+j)*cells+x,(z+j)*cells+x+w,0);
            int top=tile.waterSurface(x,z);
            surfaceQuad(water,vertex,tile,x,z,w,h,spacing,top);
            x+=w;
        }
        return new TileMesh(tile.key(),terrain.toByteArray(),new byte[0],water.toByteArray(),tile.oceanOnly()?tile.waterSurface(0,0):tile.bottom(),tile.oceanOnly()?tile.waterSurface(0,0):tile.bottom()+tile.layers()*tile.stepY()).withVoxelSurface(surfaceProfile).withPerimeter(perimeter);
    }
    private static int surfaceY(Columns tile,int x,int z) {
        return tile.wet(x,z)?tile.waterSurface(x,z):tile.terrainSurface(x,z);
    }
    private static int cornerColor(Columns tile,int x,int z) {
        int r=0,g=0,b=0,n=0;
        for(int dz=-1;dz<=0;dz++) for(int dx=-1;dx<=0;dx++) {
            int sx=x+dx,sz=z+dz;
            if(tile.material(sx,sz)!=0) continue;
            int color=tile.surfaceColor(sx,sz); r+=color>>16&255;g+=color>>8&255;b+=color&255;n++;
        }
        if(n==0) return tile.surfaceColor(Math.min(tile.cells(),x),Math.min(tile.cells(),z));
        return (r/n<<16)|(g/n<<8)|b/n;
    }
    private static long waterKey(Columns tile,int x,int z) {
        return tile.wet(x,z)?(long)(tile.waterSurface(x,z)+32768)+1:0;
    }
    private static void surfaceQuad(ByteArrayOutputStream out,ByteBuffer vertex,Columns tile,int x,int z,int width,int height,int spacing,int top) {
        for(int corner:TRIANGLES) {
            var p=FACE[3][corner]; vertex.clear();
            int vx=x+p[0]*width,vz=z+p[2]*height;
            int color=!tile.blendColors()?tile.waterColor(x,z):waterCornerColor(tile,vx,vz);
            vertex.putFloat(vx*(float)spacing).putFloat(top).putFloat(vz*(float)spacing)
                .put((byte)(color>>16)).put((byte)(color>>8)).put((byte)color).put((byte)255);
            out.writeBytes(vertex.array());
        }
    }
    private static int waterCornerColor(Columns tile,int x,int z) {
        int r=0,g=0,b=0,n=0;
        for(int dz=-1;dz<=0;dz++) for(int dx=-1;dx<=0;dx++) {
            int sx=x+dx,sz=z+dz;
            if(!tile.wet(sx,sz)) continue;
            int c=tile.waterColor(sx,sz);r+=c>>16&255;g+=c>>8&255;b+=c&255;n++;
        }
        return n==0?0xffffff:(r/n<<16)|(g/n<<8)|b/n;
    }
}
