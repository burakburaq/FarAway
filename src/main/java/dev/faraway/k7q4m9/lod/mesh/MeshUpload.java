package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.nio.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.lwjgl.system.MemoryUtil;

/** Immutable CPU-prepared upload. Owned staging buffers are released after upload or cancellation. */
public final class MeshUpload implements AutoCloseable {
    public static final int TILE_BYTES=96;
    public static volatile boolean compactSupported;
    public static volatile int maxCompactQuads=1<<20,maxPaletteEntries=65536;
    public static long estimateBytes(TileMesh mesh){
        long quads=mesh.quadCount(),maps=mesh.waterColors()==null?0:64+mesh.waterColors().bytes();
        if(mesh.plane()!=null){long parts=(mesh.plane().side()+127L)/128;quads+=parts*parts;maps=64+mesh.plane().bytes();}
        if(mesh.surfaceAppearance().bytes()!=0)maps+=mesh.surfaceAppearance().bytes()+(maps==0?64:0);
        return quads*256L+maps;
    }
    private static final java.lang.ref.Cleaner CLEANER=java.lang.ref.Cleaner.create();
    public record Geometry(ByteBuffer data,ByteBuffer indices,List<FaceSelection.Run> runs,float minY,float maxY,int vertices,int count) {
        public Geometry {data=data.asReadOnlyBuffer().order(ByteOrder.nativeOrder());if(indices!=null)indices=indices.asReadOnlyBuffer().order(ByteOrder.nativeOrder());runs=List.copyOf(runs);}
    }
    public record Compact(ByteBuffer data,ByteBuffer colors,ByteBuffer appearances,List<FaceSelection.Run> runs,int baseY,float minY,float maxY,int count,int[] blockStates) {
        public Compact {data=data.asReadOnlyBuffer().order(ByteOrder.nativeOrder());colors=colors.asReadOnlyBuffer().order(ByteOrder.nativeOrder());appearances=appearances.asReadOnlyBuffer().order(ByteOrder.nativeOrder());runs=List.copyOf(runs);}
    }
    public record Frame(QuadEncoder.Frame geometry,int appearance) {}
    public List<Frame> frames=List.of();
    public ByteBuffer surface;
    public ByteBuffer tileHeaders,groupTemplates;
    public final Geometry terrain,water,legacyQuads;
    public final Compact compact;
    private final long surfaceColorBytes;
    private final ArrayList<ByteBuffer> owned=new ArrayList<>();
    private java.lang.ref.Cleaner.Cleanable cleanup;
    private boolean closed;
    private MeshUpload(TileMesh mesh,BooleanSupplier cancel) {
        surfaceColorBytes=mesh.waterColors()==null?0:64+mesh.waterColors().bytes();
        try {
            if(mesh.packed().isEmpty() && mesh.plane()==null){
                if(mesh.vertexCount()!=0||mesh.waterVertexCount()!=0)throw new IllegalStateException("Tile producer did not emit packed quads");
                compact=null;
            }else compact=direct(mesh,cancel);
            terrain=null;water=null;legacyQuads=null;
            var buffers=owned.toArray(ByteBuffer[]::new);cleanup=CLEANER.register(this,()->{for(var data:buffers)MemoryUtil.memFree(data);});
        }catch(RuntimeException|Error e){for(var data:owned)MemoryUtil.memFree(data);throw e;}
    }
    public static MeshUpload prepare(TileMesh mesh,BooleanSupplier cancel) {return new MeshUpload(mesh,cancel);}
    private ByteBuffer allocate(int bytes) {var b=MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());owned.add(b);return b;}
    public long gpuBytes(){long n=surface!=null?surface.remaining():surfaceColorBytes;n+=frames.size()*TILE_BYTES+(groupTemplates==null?0:groupTemplates.remaining());for(var g:new Geometry[]{terrain,water,legacyQuads})if(g!=null)n+=g.data().remaining()+(g.indices()==null?0:g.indices().remaining())+((g.vertices()+63L)/64)*32;if(compact!=null)n+=compact.data().remaining()+compact.colors().remaining()+compact.appearances().remaining();return n;}
    public long bytes(){long n=0;for(var b:owned)n+=b.capacity();return n+(compact==null?0:compact.blockStates().length*4L);}
    public void close(){if(!closed){closed=true;if(cleanup!=null)cleanup.clean();}}
    private Compact direct(TileMesh mesh,BooleanSupplier cancel){
        var batches=mesh.packed();
        if(mesh.plane()!=null){
            var encoder=new QuadEncoder(mesh.key());
            encoder.plane(mesh.plane().planeY(),mesh.key().blocks());
            var combined=new ArrayList<>(encoder.finish(mesh.key(),new byte[0],new byte[0],mesh.minY(),mesh.maxY()).packed());
            combined.addAll(batches);
            batches=combined;
        }
        int count=0,appearanceCount=0,colorsCount=0;
        for(var b:batches){count=Math.addExact(count,b.count());appearanceCount=Math.addExact(appearanceCount,b.appearances().size());for(var a:b.appearances())colorsCount+=(a.a()==a.b()&&a.a()==a.c()&&a.a()==a.d()?1:4)+a.overlayColors().size();}
        var records=allocate(count*8);var colors=allocate(colorsCount*4);var appearances=allocate(appearanceCount*8);
        var frameList=new ArrayList<Frame>();var runs=new ArrayList<FaceSelection.Run>();var blockStates=new ArrayList<net.minecraft.world.level.block.state.BlockState>();
        float low=Float.POSITIVE_INFINITY,high=Float.NEGATIVE_INFINITY;int first=0;
        for(var b:batches){
            if(cancel.getAsBoolean())throw new java.util.concurrent.CancellationException();
            int frame=frameList.size();frameList.add(new Frame(b.frame(),appearances.position()/8));records.put(b.records());
            for(var r:b.runs())runs.add(new FaceSelection.Run(first+r.first(),r.count(),r.x(),r.y(),r.z(),r.d(),frame));
            for(var a:b.appearances()){
                boolean uniform=a.a()==a.b()&&a.a()==a.c()&&a.a()==a.d();
                int materialAndTint=a.material()|(a.overlayColors().isEmpty()?0:1<<16);
                appearances.putInt(colors.position()/4|(uniform?0:0x80000000)|(a.shade()<<29)).putInt(materialAndTint);
                colors.putInt(a.a());if(!uniform)colors.putInt(a.b()).putInt(a.c()).putInt(a.d());
                for(int rgb:a.overlayColors())colors.putInt(TileMesh.rgba(rgb,255,1));
                int material=a.material()-1;
                blockStates.add(b.frame().kind()==QuadEncoder.BLOCK?TextureMaterial.stateForMaterial(material):null);
            }
            low=Math.min(low,b.minY());high=Math.max(high,b.maxY());first+=b.count();
        }
        int[] identities=dev.faraway.k7q4m9.lod.cache.BlockPalette.current().intern(blockStates);
        records.flip();colors.flip();appearances.flip();frames=List.copyOf(frameList);prepareSurface(mesh);
        tileHeaders=allocate(frames.size()*TILE_BYTES);groupTemplates=allocate(runs.size()*32);
        for(var frame:frames){var f=frame.geometry();int ox=(int)Math.floor(f.x()),oy=(int)Math.floor(f.y()),oz=(int)Math.floor(f.z());
            tileHeaders.putInt(mesh.key().originX()+ox).putInt(mesh.key().originZ()+oz).putInt(oy).putFloat(f.step());
            tileHeaders.putInt(frame.appearance()).putInt(0).putInt(0).putInt(0);
            tileHeaders.putFloat(f.verticalStep()).putFloat(f.x()-ox).putFloat(f.y()-oy).putFloat(f.z()-oz);
            tileHeaders.putInt(0).putInt(mesh.plane()!=null?mesh.plane().side():mesh.waterColors()!=null?mesh.waterColors().side():mesh.surfaceAppearance().side()).putInt(0).putInt(f.kind());
            tileHeaders.putInt(mesh.key().originX()).putInt(mesh.key().originZ()).putInt(mesh.key().spacing()).putInt(0);
            tileHeaders.putInt(0).putInt(0).putInt(0).putInt(0);
        }
        for(var run:runs)groupTemplates.putInt(run.first()).putInt(run.count()).putInt(run.frame()).putInt(0).putFloat(run.x()).putFloat(run.y()).putFloat(run.z()).putFloat(run.d());
        tileHeaders.flip();groupTemplates.flip();
        return new Compact(records,colors,appearances,List.copyOf(runs),mesh.minY(),low,high,count,identities);
    }
    private void prepareSurface(TileMesh mesh){
        var p=mesh.plane();var w=mesh.waterColors();var material=p==null?null:p.materials();
        var grid=material!=null?material.appearance():mesh.surfaceAppearance();
        if(p==null&&w==null&&grid.bytes()==0)return;
        int side=p!=null?p.side():w!=null?w.side():grid.side(),samples=p!=null||w!=null?side*side:0;
        int idWords=material==null?0:(material.ids().length+3)/4,paletteWords=material==null?0:material.palette().length,canopyWords=material==null?0:material.canopyTints().length;
        int ids=16+samples,palette=ids+idWords,canopy=palette+paletteWords,corners=canopy+canopyWords,ground=corners+grid.cornerTints().length,leaves=ground+grid.groundY().length;
        int waterBed=leaves+grid.canopyY().length,bedWords=material==null?0:material.waterBed().length;
        int waterHeights=waterBed+bedWords,heightWords=w==null?0:w.heights().length;
        surface=allocate((waterHeights+heightWords)*4);for(int i=0;i<surface.capacity();i+=4)surface.putInt(i,0);
        surface.putInt(samples==0?0:16).putInt(ids).putInt(palette).putInt(material==null?0:material.bits()).putInt(side).putInt(mesh.key().spacing()).putInt(canopyWords==0?0:canopy).putInt(material==null?0:1)
            .putInt(grid.cornerTints().length==0?0:corners).putInt(grid.groundY().length==0?0:ground).putInt(grid.canopyY().length==0?0:leaves).putInt(grid.blend()?1:0).putInt(bedWords==0?0:waterBed).putInt(heightWords==0?0:waterHeights).putInt(0).putInt(0);
        if(p!=null)surface.put(p.rgba());else if(w!=null)for(int rgb:w.rgb())surface.putInt(rgb);
        if(material!=null){surface.put(material.ids());surface.position(palette*4);for(int value:material.palette())surface.putInt(value);for(int value:material.canopyTints())surface.putInt(value);}
        for(int value:grid.cornerTints())surface.putInt(value);for(int value:grid.groundY())surface.putInt(value);for(int value:grid.canopyY())surface.putInt(value);
        if(bedWords!=0)for(int value:material.waterBed())surface.putInt(value);
        if(heightWords!=0)for(int value:w.heights())surface.putInt(value);
        surface.position(0).limit(surface.capacity());
    }
    public static final class FaceSelection {
        private record Plane(float x,float y,float z,float d) {}
        public record Run(int first,int count,float x,float y,float z,float d,int frame) {
            public Run(int first,int count,float x,float y,float z,float d){this(first,count,x,y,z,d,0);}
            public boolean visible(double cx,double cy,double cz) {return x*cx+y*cy+z*cz>=d-0.0001;}
        }
        public record Packed(int[] indices,List<Run> runs) {}
        public static Packed pack(ByteBuffer vertices,int[] indices) {return pack(vertices,indices,()->false);}
        public static Packed pack(ByteBuffer vertices,int[] indices,BooleanSupplier cancelled) {
            var groups=new HashMap<Plane,IntArrayList>();
            for(int i=0;i<indices.length;i+=3) {
                if((i&4095)==0&&cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
                int a=indices[i]*16,b=indices[i+1]*16,c=indices[i+2]*16;
                double ax=vertices.getFloat(a),ay=vertices.getFloat(a+4),az=vertices.getFloat(a+8);
                double ux=vertices.getFloat(b)-ax,uy=vertices.getFloat(b+4)-ay,uz=vertices.getFloat(b+8)-az;
                double vx=vertices.getFloat(c)-ax,vy=vertices.getFloat(c+4)-ay,vz=vertices.getFloat(c+8)-az;
                double nx=uy*vz-uz*vy,ny=uz*vx-ux*vz,nz=ux*vy-uy*vx,len=Math.sqrt(nx*nx+ny*ny+nz*nz);
                float x=len==0?0:(float)(nx/len),y=len==0?0:(float)(ny/len),z=len==0?0:(float)(nz/len);
                // Canonical positive zero keeps identical axis-aligned faces in one group.
                if(x==0)x=0;if(y==0)y=0;if(z==0)z=0;
                float d=(float)(x*ax+y*ay+z*az);if(d==0)d=0;
                var group=groups.computeIfAbsent(new Plane(x,y,z,d),ignored->new IntArrayList());
                group.add(indices[i]);group.add(indices[i+1]);group.add(indices[i+2]);
            }
            var planes=new ArrayList<>(groups.keySet());
            planes.sort(Comparator.comparingDouble(Plane::x).thenComparingDouble(Plane::y).thenComparingDouble(Plane::z).thenComparingDouble(Plane::d));
            var output=new int[indices.length];var runs=new ArrayList<Run>();int at=0;
            for(var plane:planes) {
                var group=groups.get(plane);runs.add(new Run(at,group.size(),plane.x,plane.y,plane.z,plane.d));
                for(int index:group)output[at++]=index;
            }
            return new Packed(output,List.copyOf(runs));
        }
    }
}
