package dev.faraway.k7q4m9.lod.mesh;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns;
import dev.faraway.k7q4m9.lod.tiles.PlaneTile;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.lod.tiles.TileRepresentationSelector.Type;
import java.io.ByteArrayOutputStream;
import java.util.function.BooleanSupplier;

/** Owned byte arrays are never exposed for mutation. GPU format: float xyz + RGBA8. */
public final class TileMesh {
    private final TileKey key;
    private final byte[] vertices, indices, waterVertices;
    private final int minY, maxY;
    private final int vertexStride,indexStride;
    private PlaneTile plane;
    private byte[] quads=new byte[0];
    private VoxelSurface voxelSurface;
    private MeshPerimeter perimeter;
    private Type representation=Type.HEIGHTMAP;
    public Type representation() { return representation; }
    public TileMesh withRepresentation(Type type) { representation=type;return this; }
    public MeshPerimeter perimeter() { return perimeter; }
    TileMesh withPerimeter(MeshPerimeter value) { perimeter=value;return this; }
    public VoxelSurface voxelSurface() { return voxelSurface; }
    TileMesh withVoxelSurface(VoxelSurface surface) { voxelSurface=surface;return this; }
    public long heapBytes() { return bytes()+(voxelSurface==null?0:voxelSurface.bytes())+(perimeter==null?0:perimeter.bytes()); }
    public ByteBuffer quads() { return ByteBuffer.wrap(quads).asReadOnlyBuffer(); }
    public int quadCount() { return quads.length/PackedQuads.STRIDE; }
    private TileMesh withQuads(byte[] data) { quads=data;return this; }
    public TileMesh packQuads(java.util.function.BooleanSupplier cancelled) {
        if(plane!=null || quads.length>0 || key.spacing()==1 || vertexStride!=16 || indices.length!=0) return this;
        var packed=PackedQuads.pack(vertices,cancelled);
        return new TileMesh(key,packed.fallback(),indices,waterVertices,minY,maxY).withQuads(packed.quads()).withVoxelSurface(voxelSurface).withPerimeter(perimeter);
    }
    public static TileMesh plane(PlaneTile plane) {
        var mesh=new TileMesh(plane.key(),new byte[0],new byte[0],new byte[0],plane.planeY(),plane.planeY());
        mesh.plane=plane; return mesh.withRepresentation(Type.PLANE);
    }
    public PlaneTile plane() { return plane; }
    public TileMesh(TileKey key, byte[] vertices, byte[] indices, byte[] waterVertices, int minY, int maxY) {
        this(key,vertices,indices,waterVertices,minY,maxY,16,2);
    }
    private TileMesh(TileKey key, byte[] vertices, byte[] indices, byte[] waterVertices, int minY, int maxY,int vertexStride,int indexStride) {
        this.key = key; this.vertices = vertices; this.indices = indices; this.waterVertices = waterVertices;
        this.minY = minY; this.maxY = maxY; this.vertexStride=vertexStride; this.indexStride=indexStride;
    }
    public TileKey key() { return key; }
    public ByteBuffer vertices() { return ByteBuffer.wrap(vertices).asReadOnlyBuffer(); }
    public ByteBuffer indices() { return ByteBuffer.wrap(indices).asReadOnlyBuffer(); }
    public ByteBuffer waterVertices() { return ByteBuffer.wrap(waterVertices).asReadOnlyBuffer(); }
    public int indexCount() { return indices.length / indexStride; }
    public int indexStride() { return indexStride; }
    public int vertexStride() { return vertexStride; }
    public int vertexCount() { return vertices.length/vertexStride; }
    public int waterVertexCount() { return waterVertices.length / 16; }
    public long triangleCount() { return plane!=null?2:(indices.length==0?vertexCount():indexCount())/3L+waterVertexCount()/3L+quadCount()*2L; }
    public long bytes() { return (long)vertices.length + indices.length + waterVertices.length+quads.length+(plane==null?0:plane.rgba().length); }
    public int minY() { return minY; }
    public int maxY() { return maxY; }
    private record Vertex(int x,int y,int z,int color) {}
    /** Pack exact grid vertices and share identical vertices; never quantizes geometry. */
    public TileMesh optimize(boolean packGrid,java.util.function.BooleanSupplier cancelled) {
        if(plane!=null) return this;
        if(vertexStride!=16 || indexStride!=2) throw new IllegalStateException("Mesh already optimized");
        var source=ByteBuffer.wrap(vertices).order(java.nio.ByteOrder.nativeOrder());
        boolean packed=packGrid && key.spacing()>1;
        for(int i=0;packed && i<vertices.length;i+=16) {
            float x=source.getFloat(i)/key.spacing(),y=source.getFloat(i+4)*16,z=source.getFloat(i+8)/key.spacing();
            packed=Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z) && x>=0 && x<=32 && z>=0 && z<=32
                && x==Math.rint(x) && z==Math.rint(z) && y>=Short.MIN_VALUE && y<=Short.MAX_VALUE && y==Math.rint(y);
        }
        var unique=new java.util.HashMap<Vertex,Integer>();
        var data=new java.io.ByteArrayOutputStream();
        int count=indices.length==0?vertices.length/16:indices.length/2;
        int[] refs=new int[count]; var sourceIndices=ByteBuffer.wrap(indices).order(java.nio.ByteOrder.nativeOrder());
        var temp=ByteBuffer.allocate(16).order(java.nio.ByteOrder.nativeOrder());
        for(int i=0;i<count;i++) {
            if((i&4095)==0 && cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            int off=(indices.length==0?i:Short.toUnsignedInt(sourceIndices.getShort(i*2)))*16;
            var v=new Vertex(source.getInt(off),source.getInt(off+4),source.getInt(off+8),source.getInt(off+12));
            Integer index=unique.get(v);
            if(index==null) {
                index=unique.size(); unique.put(v,index); temp.clear();
                if(packed) {
                    int x=(int)(Float.intBitsToFloat(v.x())/key.spacing()),z=(int)(Float.intBitsToFloat(v.z())/key.spacing());
                    int y=(int)(Float.intBitsToFloat(v.y())*16);
                    temp.putInt(x|(z<<6)|((y&65535)<<12)).putInt(v.color());
                    data.write(temp.array(),0,8);
                } else { temp.putInt(v.x()).putInt(v.y()).putInt(v.z()).putInt(v.color()); data.write(temp.array(),0,16); }
            }
            refs[i]=index;
        }
        int indexSize=unique.size()<=65536?2:4;
        var outputIndices=ByteBuffer.allocate(count*indexSize).order(java.nio.ByteOrder.nativeOrder());
        for(int index:refs) if(indexSize==2) outputIndices.putShort((short)index); else outputIndices.putInt(index);
        byte[] out=data.toByteArray();
        // Indexing can cost more for meshes with no reusable vertices.
        if(out.length+outputIndices.capacity()>count*(packed?8:16)) {
            var unindexed=ByteBuffer.allocate(count*(packed?8:16));
            for(int index:refs) unindexed.put(out,index*(packed?8:16),packed?8:16);
            return new TileMesh(key,unindexed.array(),new byte[0],waterVertices,minY,maxY,packed?8:16,2).withQuads(quads).withVoxelSurface(voxelSurface).withPerimeter(perimeter);
        }
        return new TileMesh(key,out,outputIndices.array(),waterVertices,minY,maxY,packed?8:16,indexSize).withQuads(quads).withVoxelSurface(voxelSurface).withPerimeter(perimeter);
    }
    /** Publish terrain and required structures as one atomic tile payload. */
    public TileMesh append(TileMesh extra) {
        if(!key.equals(extra.key)) throw new IllegalArgumentException("Different tile origins");
        if(extra.bytes()==0) return this;
        byte[] expanded;
        if(indices.length==0) expanded=vertices;
        else {
            expanded=new byte[indexCount()*16];
            var in=ByteBuffer.wrap(indices).order(java.nio.ByteOrder.nativeOrder());
            for(int i=0;i<indexCount();i++) System.arraycopy(vertices,Short.toUnsignedInt(in.getShort())*16,expanded,i*16,16);
        }
        byte[] joined=java.util.Arrays.copyOf(expanded,expanded.length+extra.vertices.length);
        System.arraycopy(extra.vertices,0,joined,expanded.length,extra.vertices.length);
        return new TileMesh(key,joined,new byte[0],waterVertices,Math.min(minY,extra.minY),Math.max(maxY,extra.maxY)).withVoxelSurface(voxelSurface).withPerimeter(perimeter);
    }

    /** Ground perimeter in clockwise order, with an independent height at each end of a segment. */
    public static final class MeshPerimeter {
        public static final int NORTH=0,EAST=1,SOUTH=2,WEST=3;
        private final int cells;
        private final int[] heights;

        MeshPerimeter(int cells) {
            this.cells=cells;
            heights=new int[4*cells];
        }

        public int cells() { return cells; }
        public int startY(int side,int cell) { return (short)heights[side*cells+cell]; }
        public int endY(int side,int cell) { return heights[side*cells+cell]>>16; }
        long bytes() { return heights.length*4L; }

        void set(int side,int cell,int startY,int endY) {
            heights[side*cells+cell]=(endY<<16)|(startY&0xffff);
        }
        void lower(int side,int first,int count,int y) {
            for(int i=first;i<first+count;i++) {
                set(side,i,Math.min(y,startY(side,i)),Math.min(y,endY(side,i)));
            }
        }
    }

    /** Compact sampled surface for matching voxel terrain to loaded vanilla chunks. */
    public static final class VoxelSurface {
        private final TileKey key;
        private final int side;
        private final short[] heights;
        private final int[] appearances;

        VoxelSurface(Columns tile) {
            key=tile.key();
            side=tile.cells();
            heights=new short[side*side];
            appearances=new int[heights.length];
            for(int z=0;z<side;z++) for(int x=0;x<side;x++) {
                int index=z*side+x;
                boolean wet=tile.wet(x,z);
                heights[index]=(short)(wet?tile.waterSurface(x,z):tile.terrainSurface(x,z));
                int material=wet?0:tile.material(x,z)+1;
                int rgb=wet?tile.waterColor(x,z):material==1?tile.surfaceColor(x,z):0xffffff;
                appearances[index]=(material<<24)|(rgb&0xffffff);
            }
        }

        private int index(int x,int z) {
            return (z-key.originZ())/key.spacing()*side+(x-key.originX())/key.spacing();
        }
        public int height(int x,int z) { return heights[index(x,z)]; }
        public int appearance(int x,int z) { return appearances[index(x,z)]; }
        public long bytes() { return heights.length*6L; }
    }

    /** Exact axis-aligned rectangles: origin, two signed extents, axes and four RGBA8 corners. */
    public static final class PackedQuads {
        public static final int STRIDE=40;
        public record Result(byte[] quads,byte[] fallback) {}
        private PackedQuads() {}
        public static Result pack(byte[] vertices,BooleanSupplier cancelled) {
            var in=ByteBuffer.wrap(vertices).order(ByteOrder.nativeOrder());
            var quads=new ByteArrayOutputStream();var fallback=new ByteArrayOutputStream();
            var record=ByteBuffer.allocate(STRIDE).order(ByteOrder.nativeOrder());
            int at=0;
            for(;at+96<=vertices.length;at+=96) {
                if((at&65535)==0 && cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
                int u=axis(in,at,at+16),v=axis(in,at,at+32);
                boolean valid=u>=0 && v>=0 && u!=v;
                for(int c=0;valid && c<3;c++) {
                    float a=in.getFloat(at+c*4),b=in.getFloat(at+16+c*4),d=in.getFloat(at+32+c*4),e=in.getFloat(at+80+c*4);
                    valid=Float.isFinite(a)&&Float.isFinite(b)&&Float.isFinite(d)&&Float.isFinite(e)
                        && e==b+(d-a) && in.getInt(at+48+c*4)==in.getInt(at+32+c*4) && in.getInt(at+64+c*4)==in.getInt(at+16+c*4);
                }
                // The fragment material must remain identical over both triangles.
                int material=Byte.toUnsignedInt(vertices[at+15]);
                for(int c=1;valid && c<6;c++) valid=Byte.toUnsignedInt(vertices[at+c*16+15])==material;
                valid=valid && in.getInt(at+60)==in.getInt(at+44) && in.getInt(at+76)==in.getInt(at+28);
                if(!valid) {fallback.write(vertices,at,96);continue;}
                record.clear();record.putFloat(in.getFloat(at)).putFloat(in.getFloat(at+4)).putFloat(in.getFloat(at+8));
                record.putFloat(in.getFloat(at+16+u*4)-in.getFloat(at+u*4));
                record.putFloat(in.getFloat(at+32+v*4)-in.getFloat(at+v*4));record.putInt(u|(v<<2));
                record.putInt(in.getInt(at+12)).putInt(in.getInt(at+28)).putInt(in.getInt(at+44)).putInt(in.getInt(at+92));
                quads.writeBytes(record.array());
            }
            fallback.write(vertices,at,vertices.length-at);
            return new Result(quads.toByteArray(),fallback.toByteArray());
        }
        private static int axis(ByteBuffer in,int a,int b) {
            int axis=-1;
            for(int c=0;c<3;c++)if(in.getFloat(a+c*4)!=in.getFloat(b+c*4)) {if(axis>=0)return -1;axis=c;}
            return axis;
        }
    }
}
