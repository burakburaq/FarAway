package dev.faraway.k7q4m9.lod.mesh;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns;
import dev.faraway.k7q4m9.lod.tiles.PlaneTile;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.lod.tiles.TileRepresentationSelector.Type;
import java.util.function.BooleanSupplier;

/** Owned byte arrays are never exposed for mutation. GPU format: float xyz + RGBA8. */
public final class TileMesh {
    public enum Format {
        INDEXED, PACKED_QUADS;
        public Writer writer() {return writer(new TileKey(0,0,1));}
        public Writer writer(TileKey key) {return writer(key,null);}
        Writer writer(TileKey key,DecorationMeshBuilder.BlockTint layerTint) {
            return this==PACKED_QUADS?new QuadEncoder(key,layerTint):new IndexedMeshWriter();
        }
    }
    public interface Writer {
        default int color(int rgb,int material,int face){return TileMesh.rgba(rgb,material,shade(face));}
        default int dimensionColor(int material,int face,boolean emissive){int n=emissive||face==3?255:face==2?140:face<2?184:219;return TileMesh.rgba((n<<16)|(n<<8)|n,material,1);}
        default void quad(int face,float x,float y,float z,float dx,float dy,float dz,int color) {
            quad(face,x,y,z,dx,dy,dz,color,color,color,color);
        }
        void quad(int face,float x,float y,float z,float dx,float dy,float dz,int a,int b,int c,int d);
        TileMesh finish(TileKey key,byte[] fallback,byte[] water,int minY,int maxY);
    }
    public static float shade(int face) {return face==3?1:face==2?.5f:face<2?.72f:.86f;}
    public static int rgba(int rgb,int material,float shade) {
        if(material>255)material=TextureMaterial.UNKNOWN+1;
        int r=Math.round((rgb>>>16&255)*shade),g=Math.round((rgb>>>8&255)*shade),b=Math.round((rgb&255)*shade);
        return ByteOrder.nativeOrder()==ByteOrder.LITTLE_ENDIAN?r|(g<<8)|(b<<16)|(material<<24):(r<<24)|(g<<16)|(b<<8)|material;
    }
    private final TileKey key;
    private final byte[] vertices, indices, waterVertices;
    private final int minY, maxY;
    private final int vertexStride,indexStride;
    private PlaneTile plane;
    /** Sample RGB and, for transparent water, depth in the high byte. */
    public record WaterColors(int side,int[] rgb,int[] heights) {
        public WaterColors(int side,int[] rgb){this(side,rgb,new int[0]);}
        public WaterColors {
            if(side<1 || rgb.length!=side*side || heights.length!=0&&heights.length!=rgb.length)
                throw new IllegalArgumentException("Invalid water surface grid");
        }
        public long bytes(){return (rgb.length+(long)heights.length)*4L;}
    }
    private WaterColors waterColors;
    private SurfaceAppearance.Grid surfaceAppearance=SurfaceAppearance.Grid.EMPTY;
    public SurfaceAppearance.Grid surfaceAppearance(){return surfaceAppearance;}
    public TileMesh withSurfaceAppearance(SurfaceAppearance.Grid value){surfaceAppearance=value;return this;}
    private java.util.List<QuadEncoder.Batch> packed=java.util.List.of();
    public java.util.List<QuadEncoder.Batch> packed(){return packed;}
    /** Rebase immutable region records; only tile-boundary fragments need new records. */
    public TileMesh regionView(TileKey target) {
        if(!vertices().hasRemaining()&&plane==null){
            int offsetX=key.originX()-target.originX(),offsetZ=key.originZ()-target.originZ();
            boolean full=key.originX()>=target.originX()&&key.originZ()>=target.originZ()
                &&(long)key.originX()+key.blocks()<=(long)target.originX()+target.blocks()
                &&(long)key.originZ()+key.blocks()<=(long)target.originZ()+target.blocks();
            if(full){var batches=new java.util.ArrayList<QuadEncoder.Batch>();for(var b:packed){var f=b.frame();batches.add(new QuadEncoder.Batch(new QuadEncoder.Frame(f.x()+offsetX,f.y(),f.z()+offsetZ,f.step(),f.verticalStep(),f.kind()),b.records(),b.appearances(),b.runs(),b.minY(),b.maxY()));}
                // Face-selection distances are frame-relative and remain unchanged when rebasing.
                return new TileMesh(target,new byte[0],new byte[0],new byte[0],minY,maxY).withPacked(batches);
            }
            var encoder=new QuadEncoder(target);
            for(var b:packed){var f=b.frame();var words=ByteBuffer.wrap(b.records()).order(ByteOrder.nativeOrder());while(words.hasRemaining()){
                long word=words.getLong();int face=(int)(word>>>45)&7,n=face/2;
                float x=f.x()+(word&127)*f.step()+offsetX,y=f.y()+((word>>>14)&4095)*f.verticalStep(),z=f.z()+((word>>>7)&127)*f.step()+offsetZ;
                float w=(((word>>>26)&127)+1)*f.step(),h=(((word>>>33)&4095)+1)*(n==1?f.step():f.verticalStep());
                float dx=n==0?f.step():w,dy=n==1?f.verticalStep():h,dz=n==0?w:n==1?h:f.step();
                var appearance=b.appearances().get((int)(word>>>48));
                if(f.kind()==QuadEncoder.GROUND_PLANT){
                    if(x>=0 && z>=0 && x<target.blocks() && z<target.blocks())
                        encoder.copyQuad(f.kind(),face,x,y,z,dx,dy,dz,appearance);
                    continue;
                }
                float plane=n==0?x+((face&1)!=0?dx:0):n==2?z+((face&1)!=0?dz:0):0;
                if(n!=1&&(plane<0||plane>target.blocks()||plane==0&&(face&1)!=0||plane==target.blocks()&&(face&1)==0))continue;
                if(n!=0){float end=Math.min(target.blocks(),x+dx);x=Math.max(0,x);dx=end-x;}
                if(n!=2){float end=Math.min(target.blocks(),z+dz);z=Math.max(0,z);dz=end-z;}
                if(dx<=0||dz<=0)continue;
                encoder.copyQuad(f.kind(),face,x,y,z,dx,dy,dz,appearance);
            }}
            return encoder.finish(target,new byte[0],new byte[0],minY,maxY);
        }
        throw new IllegalStateException("Tree region views require packed block geometry");
    }
    TileMesh withPacked(java.util.List<QuadEncoder.Batch> batches){packed=java.util.List.copyOf(batches);return this;}
    public WaterColors waterColors(){return waterColors;}
    public TileMesh withWaterColors(WaterColors colors){waterColors=colors;return this;}
    TileMesh withWaterColors(int side,java.util.function.IntBinaryOperator color,java.util.function.IntBinaryOperator height) {
        if(waterVertices.length==0 && packed.stream().noneMatch(b->b.frame().kind()==QuadEncoder.WATER || b.frame().kind()==QuadEncoder.TRANSPARENT_WATER))return this;
        int[] rgb=new int[side*side];
        for(int z=0;z<side;z++)for(int x=0;x<side;x++)rgb[z*side+x]=color.applyAsInt(x,z);
        var heights=height==null?new int[0]:new int[rgb.length];
        if(height!=null)for(int z=0;z<side;z++)for(int x=0;x<side;x++)heights[z*side+x]=height.applyAsInt(x,z);
        return withWaterColors(new WaterColors(side,rgb,heights));
    }
    private MeshUpload upload;
    public MeshUpload upload() { return upload; }
    public long uploadBytes(){return upload==null?bytes():upload.gpuBytes();}
    public String uploadFormat(){return upload!=null&&upload.compact!=null?"quad8":quadCount()>0?"quad8":"empty";}
    public TileMesh prepareUpload(java.util.function.BooleanSupplier cancel) {if(upload==null)upload=MeshUpload.prepare(this,cancel);return this;}
    public void releaseUpload(){if(upload!=null){upload.close();upload=null;}}
    private VoxelSurface voxelSurface;
    private MeshPerimeter perimeter;
    private Type representation=Type.HEIGHTMAP;
    public Type representation() { return representation; }
    public TileMesh withRepresentation(Type type) { representation=type;return this; }
    public MeshPerimeter perimeter() { return perimeter; }
    TileMesh withPerimeter(MeshPerimeter value) { perimeter=value;return this; }
    public VoxelSurface voxelSurface() { return voxelSurface; }
    TileMesh withVoxelSurface(VoxelSurface surface) { voxelSurface=surface;return this; }
    public long heapBytes() { return bytes()+(upload==null?0:upload.bytes())+(voxelSurface==null?0:voxelSurface.bytes())+(perimeter==null?0:perimeter.bytes()); }
    public int quadCount(){int count=0;for(var batch:packed)count=Math.addExact(count,batch.count());return count;}
    public static TileMesh plane(PlaneTile plane) {
        var mesh=new TileMesh(plane.key(),new byte[0],new byte[0],new byte[0],plane.planeY(),plane.planeY());
        mesh.plane=plane; return mesh.withRepresentation(Type.PLANE);
    }
    public PlaneTile plane() { return plane; }
    public TileMesh(TileKey key, byte[] vertices, byte[] indices, byte[] waterVertices, int minY, int maxY) {
        this(key,vertices,indices,waterVertices,minY,maxY,16,2);
    }
    TileMesh(TileKey key, byte[] vertices, byte[] indices, byte[] waterVertices, int minY, int maxY,int vertexStride,int indexStride) {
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
    public long triangleCount() { return upload!=null&&upload.compact!=null?upload.compact.count()*2L:(plane==null?0:2)+(indices.length==0?vertexCount():indexCount())/3L+waterVertexCount()/3L+quadCount()*2L; }
    public long bytes() { long n=surfaceAppearance.bytes()+(long)vertices.length + indices.length + waterVertices.length+(plane==null?0:plane.bytes())+(waterColors==null?0:waterColors.bytes());for(var batch:packed)n+=batch.bytes();return n; }
    public int minY() { return minY; }
    public int maxY() { return maxY; }
    private record Vertex(int x,int y,int z,int color) {}
    /** Pack exact grid vertices and share identical vertices; never quantizes geometry. */
    public TileMesh optimize(boolean packGrid,java.util.function.BooleanSupplier cancelled) {
        if(!packed.isEmpty())return this;
        if(plane!=null) return this;
        if(vertexStride!=16) throw new IllegalStateException("Mesh already optimized");
        if(vertices.length==0)return this;
        var source=ByteBuffer.wrap(vertices).order(java.nio.ByteOrder.nativeOrder());
        boolean packed=packGrid && key.spacing()>1;
        for(int i=0;packed && i<vertices.length;i+=16) {
            float x=source.getFloat(i)/key.spacing(),y=source.getFloat(i+4)*16,z=source.getFloat(i+8)/key.spacing();
            packed=Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z) && x>=0 && x<=32 && z>=0 && z<=32
                && x==Math.rint(x) && z==Math.rint(z) && y>=Short.MIN_VALUE && y<=Short.MAX_VALUE && y==Math.rint(y);
        }
        var unique=new java.util.HashMap<Vertex,Integer>();
        var data=new java.io.ByteArrayOutputStream();
        int[] remap=new int[vertexCount()];
        var temp=ByteBuffer.allocate(16).order(ByteOrder.nativeOrder());
        for(int i=0;i<remap.length;i++) {
            if((i&4095)==0 && cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
            int off=i*16;
            var v=new Vertex(source.getInt(off),source.getInt(off+4),source.getInt(off+8),source.getInt(off+12));
            Integer index=unique.get(v);
            if(index==null) {
                index=unique.size();unique.put(v,index);temp.clear();
                if(packed) {
                    int x=(int)(Float.intBitsToFloat(v.x())/key.spacing()),z=(int)(Float.intBitsToFloat(v.z())/key.spacing());
                    int y=(int)(Float.intBitsToFloat(v.y())*16);
                    temp.putInt(x|(z<<6)|((y&65535)<<12)).putInt(v.color());data.write(temp.array(),0,8);
                } else {temp.putInt(v.x()).putInt(v.y()).putInt(v.z()).putInt(v.color());data.write(temp.array(),0,16);}
            }
            remap[i]=index;
        }
        int count=indices.length==0?remap.length:indexCount();
        int indexSize=unique.size()<=65536?2:4;
        var outputIndices=ByteBuffer.allocate(count*indexSize).order(java.nio.ByteOrder.nativeOrder());
        var sourceIndices=ByteBuffer.wrap(indices).order(ByteOrder.nativeOrder());
        for(int i=0;i<count;i++) {
            if((i&4095)==0 && cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
            int index=remap[indices.length==0?i:indexStride==2?Short.toUnsignedInt(sourceIndices.getShort()):sourceIndices.getInt()];
            if(indexSize==2)outputIndices.putShort((short)index);else outputIndices.putInt(index);
        }
        byte[] out=data.toByteArray();
        return new TileMesh(key,out,outputIndices.array(),waterVertices,minY,maxY,packed?8:16,indexSize).withPacked(this.packed).withSurfaceAppearance(surfaceAppearance).withVoxelSurface(voxelSurface).withPerimeter(perimeter).withWaterColors(waterColors);
    }
    /** Publish terrain and required structures as one atomic tile payload. */
    public TileMesh append(TileMesh extra) {
        if(!key.equals(extra.key)) throw new IllegalArgumentException("Different tile origins");
        if(extra.bytes()==0) return this;
        if(extra.plane!=null || vertexStride!=16 || extra.vertexStride!=16)
            throw new IllegalStateException("Compose meshes before grid optimization");
        int stride=(long)vertexCount()+extra.vertexCount()<=65536?2:4;
        int first=indices.length==0?vertexCount():indexCount(),second=extra.indices.length==0?extra.vertexCount():extra.indexCount();
        var refs=ByteBuffer.allocate(Math.multiplyExact(Math.addExact(first,second),stride)).order(ByteOrder.nativeOrder());
        appendIndices(refs,stride,0);extra.appendIndices(refs,stride,vertexCount());
        var batches=new java.util.ArrayList<>(packed);batches.addAll(extra.packed);
        var result=new TileMesh(key,join(vertices,extra.vertices),refs.array(),join(waterVertices,extra.waterVertices),
            Math.min(minY,extra.minY),Math.max(maxY,extra.maxY),16,stride)
            .withPacked(batches).withSurfaceAppearance(surfaceAppearance.bytes()!=0?surfaceAppearance:extra.surfaceAppearance).withVoxelSurface(voxelSurface).withPerimeter(perimeter).withWaterColors(waterColors!=null?waterColors:extra.waterColors).withRepresentation(representation);
        result.plane=plane;
        return result;
    }
    private void appendIndices(ByteBuffer out,int targetStride,int offset) {
        var source=ByteBuffer.wrap(indices).order(ByteOrder.nativeOrder());
        int count=indices.length==0?vertexCount():indexCount();
        for(int i=0;i<count;i++) {
            int index=offset+(indices.length==0?i:indexStride==2?Short.toUnsignedInt(source.getShort()):source.getInt());
            if(targetStride==2)out.putShort((short)index);else out.putInt(index);
        }
    }

    private static byte[] join(byte[] first,byte[] second) {
        if(second.length==0)return first;
        if(first.length==0)return second;
        byte[] result=java.util.Arrays.copyOf(first,Math.addExact(first.length,second.length));
        System.arraycopy(second,0,result,first.length,second.length);
        return result;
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
        private final int[] colors;
        private final long[] sideMaterials;

        VoxelSurface(Columns tile) {
            key=tile.key();
            side=tile.cells();
            heights=new short[side*side];
            colors=new int[heights.length];
            sideMaterials=new long[heights.length];
            for(int z=0;z<side;z++) for(int x=0;x<side;x++) {
                int index=z*side+x;
                boolean wet=tile.wet(x,z) && !tile.transparentWater();
                heights[index]=(short)(wet?tile.waterSurface(x,z):tile.terrainSurface(x,z));
                colors[index]=wet?Integer.MIN_VALUE|(tile.waterColor(x,z)&0xffffff):tile.surfaceColor(x,z)&0xffffff;
                if(!wet)sideMaterials[index]=(long)tile.material(x,z,0)
                    |((long)tile.material(x,z,1)<<16)
                    |((long)tile.material(x,z,4)<<32)
                    |((long)tile.material(x,z,5)<<48);
            }
        }

        private int index(int x,int z) {
            return (z-key.originZ())/key.spacing()*side+(x-key.originX())/key.spacing();
        }
        public int height(int x,int z) { return heights[index(x,z)]; }
        public long appearance(int x,int z,int face) {
            int i=index(x,z);
            int color=colors[i];
            if(color<0)return color&0xffffff;
            int shift=(face<2?face:face-2)*16;
            int material=(int)(sideMaterials[i]>>>shift)&65535;
            return ((long)(material+1)<<24)|(material==0?color:0xffffff);
        }
        public long bytes() { return heights.length*14L; }
    }

}
