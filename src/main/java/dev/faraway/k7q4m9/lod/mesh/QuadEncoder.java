package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.nio.*;
import java.util.*;
import it.unimi.dsi.fastutil.longs.LongArrayList;

/** Worker-owned encoder. Geometry is always eight bytes; coordinate frames and appearances are shared. */
public final class QuadEncoder implements TileMesh.Writer {
    public static final int BLOCK=0,WATER=1,PLANE=2;
    public record Frame(float x,float y,float z,float step,float verticalStep,int kind) {}
    public record Appearance(int a,int b,int c,int d,int shade) {}
    private record Plane(int face,float d) implements Comparable<Plane> {
        public int compareTo(Plane other){int n=Integer.compare(face,other.face);return n!=0?n:Float.compare(d,other.d);}
    }
    public record Batch(Frame frame,byte[] records,List<Appearance> appearances,List<MeshUpload.FaceSelection.Run> runs,float minY,float maxY) {
        public int count(){return records.length/8;}
        public long bytes(){return records.length+appearances.size()*24L+runs.size()*32L+48;}
    }
    private static final class Part {
        final Frame frame;
        final LinkedHashMap<Appearance,Integer> appearances=new LinkedHashMap<>();
        final TreeMap<Plane,LongArrayList> groups=new TreeMap<>();
        int count;float low=Float.POSITIVE_INFINITY,high=Float.NEGATIVE_INFINITY;
        Part(Frame frame){this.frame=frame;}
        Batch finish(){
            var data=ByteBuffer.allocate(count*8).order(ByteOrder.nativeOrder());
            var runs=new ArrayList<MeshUpload.FaceSelection.Run>();int first=0;
            for(var entry:groups.entrySet()){
                var p=entry.getKey();int axis=p.face/2,sign=(p.face&1)==0?-1:1;
                runs.add(new MeshUpload.FaceSelection.Run(first,entry.getValue().size(),axis==0?sign:0,axis==1?sign:0,axis==2?sign:0,p.d));
                for(int i=0;i<entry.getValue().size();i++)data.putLong(entry.getValue().getLong(i));first+=entry.getValue().size();
            }
            return new Batch(frame,data.array(),List.copyOf(appearances.keySet()),List.copyOf(runs),low,high);
        }
    }
    private final int spacing;
    private final Map<Frame,Part> current=new HashMap<>();
    private final ArrayList<Part> parts=new ArrayList<>();
    private int shade,kind;
    private Float yBase;
    public QuadEncoder(TileKey key){spacing=key.spacing();}
    @Override public int color(int rgb,int material,int face){shade=1;return TileMesh.rgba(rgb,material,1);}
    @Override public int dimensionColor(int material,int face,boolean emissive){shade=emissive?0:2;return TileMesh.rgba(0xffffff,material,1);}
    public void copyQuad(int face,float x,float y,float z,float dx,float dy,float dz,Appearance appearance){shade=appearance.shade();quad(face,x,y,z,dx,dy,dz,appearance.a(),appearance.b(),appearance.c(),appearance.d());}
    public void water(float x,float y,float z,float width,float depth,int rgb){kind=WATER;quad(3,x,y,z,width,0,depth,TileMesh.rgba(rgb,(TextureMaterial.planeWater()&255)+1,1));}
    public void plane(float y,float size){kind=PLANE;quad(3,0,y,0,size,0,size,TileMesh.rgba(0xffffff,255,1));}
    @Override public void quad(int face,float x,float y,float z,float dx,float dy,float dz,int a,int b,int c,int d){
        int mode=shade,type=kind;shade=0;kind=0;
        if(face<0||face>5)throw new IllegalArgumentException("Invalid face");
        float[] start={x,y,z},length={dx,dy,dz};int n=face/2,u=n==0?2:0,v=n==1?2:1;
        if(length[u]<=0||length[v]<=0)return;
        for(float value:new float[]{x,y,z,dx,dy,dz})if(!Float.isFinite(value))throw new IllegalArgumentException("Non-finite quad");
        float step=n==1?quantum(spacing,dx,dz):quantum(spacing,length[u]),ys=n==1?1:quantum(1,dy);
        // Only the face plane matters on the normal axis; the owning-cell boundary is reconstructed.
        float plane=start[n]+((face&1)!=0?length[n]:0);
        start[n]=plane-((face&1)!=0?(n==1?ys:step):0);
        if(yBase==null)yBase=(float)Math.floor(start[1]);
        int width=exact(length[u]/step),height=exact(length[v]/(v==1?ys:step));
        for(int iv=0;iv<height;){
            float[] p=start.clone();p[v]+=iv*(v==1?ys:step);
            long yCell=(long)Math.floor((p[1]-yBase)/ys),zCell=(long)Math.floor(p[2]/step);
            int h=Math.min(height-iv,Math.min(n==1?128:4096,(v==1?4096-Math.floorMod(yCell,4096):128-Math.floorMod(zCell,128))));
            for(int iu=0;iu<width;){
                float[] q=p.clone();q[u]+=iu*step;
                long xCell=(long)Math.floor(q[0]/step),zzCell=(long)Math.floor(q[2]/step),yyCell=(long)Math.floor((q[1]-yBase)/ys);
                int w=Math.min(width-iu,Math.min(128,128-Math.floorMod(u==0?xCell:zzCell,128)));
                var frame=new Frame(Math.floorDiv(xCell,128)*128f*step+(q[0]-xCell*step),yBase+Math.floorDiv(yyCell,4096)*4096f*ys+(q[1]-yBase-yyCell*ys),Math.floorDiv(zzCell,128)*128f*step+(q[2]-zzCell*step),step,ys,type);
                var appearance=new Appearance(a,b,c,d,mode);var part=current.get(frame);
                if(part==null || (!part.appearances.containsKey(appearance)&&part.appearances.size()>=Math.min(65536,MeshUpload.maxPaletteEntries))){part=new Part(frame);parts.add(part);current.put(frame,part);}
                int id=part.appearances.computeIfAbsent(appearance,ignored->partSize(current.get(frame)));
                long word=(long)Math.floorMod(xCell,128)|((long)Math.floorMod(zzCell,128)<<7)|((long)Math.floorMod(yyCell,4096)<<14)|((long)(w-1)<<26)|((long)(h-1)<<33)|((long)face<<45)|((long)id<<48);
                float relativePlane=plane-(n==0?frame.x:n==1?frame.y:frame.z);
                part.groups.computeIfAbsent(new Plane(face,relativePlane*((face&1)==0?-1:1)),ignored->new LongArrayList()).add(word);part.count++;
                float bottom=n==1?plane:q[1],top=n==1?plane:q[1]+h*ys;part.low=Math.min(part.low,bottom);part.high=Math.max(part.high,top);
                iu+=w;
            }
            iv+=h;
        }
    }
    private static int partSize(Part part){return part.appearances.size();}
    private static int exact(float value){if(value<1||value>Integer.MAX_VALUE||value!=Math.rint(value))throw new IllegalArgumentException("Invalid quad extent: "+value);return (int)value;}
    private static float quantum(float initial,float... values){
        float step=initial;
        for(;;){boolean fits=true;for(float value:values)if(value/step!=Math.rint(value/step)){fits=false;break;}if(fits)return step;step*=.5f;if(step<0x1p-20f)throw new IllegalArgumentException("Quad precision exceeds float geometry contract");}
    }
    @Override public TileMesh finish(TileKey key,byte[] fallback,byte[] water,int minY,int maxY){
        if(fallback.length!=0||water.length!=0)throw new IllegalArgumentException("Quad producers must not expand triangles");
        var batches=new ArrayList<Batch>();for(var part:parts)batches.add(part.finish());
        return new TileMesh(key,new byte[0],new byte[0],new byte[0],minY,maxY).withPacked(batches);
    }
}
