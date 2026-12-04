package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.nio.*;
import java.util.*;
import it.unimi.dsi.fastutil.longs.LongArrayList;

/** Worker-owned encoder. Geometry is always eight bytes; coordinate frames and appearances are shared. */
public final class QuadEncoder implements TileMesh.Writer {
    public static final int BLOCK=0,WATER=1,PLANE=2,TRANSPARENT_WATER=3,GROUND_PLANT=4;
    public record Frame(float x,float y,float z,float step,float verticalStep,int kind) {}
    public record Appearance(int a,int b,int c,int d,int shade,int material,List<Integer> overlayColors) {}
    private record Plane(int face,float d) implements Comparable<Plane> {
        public int compareTo(Plane other){int n=Integer.compare(face,other.face);return n!=0?n:Float.compare(d,other.d);}
    }
    public record Batch(Frame frame,byte[] records,List<Appearance> appearances,List<MeshUpload.FaceSelection.Run> runs,float minY,float maxY) {
        public int count(){return records.length/8;}
        public long bytes(){
            long bytes=records.length+runs.size()*32L+48;
            for(var appearance:appearances)bytes+=32+appearance.overlayColors().size()*16L;
            return bytes;
        }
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
                boolean directional=frame.kind()!=GROUND_PLANT;
                runs.add(new MeshUpload.FaceSelection.Run(first,entry.getValue().size(),directional&&axis==0?sign:0,
                    directional&&axis==1?sign:0,directional&&axis==2?sign:0,directional?p.d:0));
                for(int i=0;i<entry.getValue().size();i++)data.putLong(entry.getValue().getLong(i));first+=entry.getValue().size();
            }
            return new Batch(frame,data.array(),List.copyOf(appearances.keySet()),List.copyOf(runs),low,high);
        }
    }
    private final TileKey key;
    private final int spacing;
    private final DecorationMeshBuilder.BlockTint layerTint;
    private final Map<Frame,Part> current=new HashMap<>();
    private final ArrayList<Part> parts=new ArrayList<>();
    private int shade,kind,material;
    private Float yBase;
    private List<Integer> overlayColors;
    public QuadEncoder(TileKey key){this(key,null);}
    QuadEncoder(TileKey key,DecorationMeshBuilder.BlockTint layerTint){this.key=key;spacing=key.spacing();this.layerTint=layerTint;}
    @Override public int color(int rgb,int material,int face){shade=1;this.material=material;return TileMesh.rgba(rgb,255,1);}
    @Override public int dimensionColor(int material,int face,boolean emissive){shade=emissive?0:2;this.material=material;return TileMesh.rgba(0xffffff,255,1);}
    int layeredColor(TextureMaterial.LayerColors colors,int material,int face){
        overlayColors=colors.overlays();
        return color(colors.base(),material,face);
    }
    void copyQuad(int kind,int face,float x,float y,float z,float dx,float dy,float dz,Appearance appearance){
        this.kind=kind;shade=appearance.shade();material=appearance.material();overlayColors=appearance.overlayColors();
        quad(face,x,y,z,dx,dy,dz,appearance.a(),appearance.b(),appearance.c(),appearance.d());
    }
    public void water(float x,float y,float z,float width,float depth,int rgb){water(x,y,z,width,depth,rgb,false);}
    void water(float x,float y,float z,float width,float depth,int rgb,boolean transparent){
        kind=transparent?TRANSPARENT_WATER:WATER;
        material=TextureMaterial.planeWaterMaterial()+1;
        quad(3,x,y,z,width,0,depth,TileMesh.rgba(rgb,255,1));
    }
    private static final int[] PLANT_FACES={0,1,4,5};
    void groundPlant(float x,float y,float z,int texture,int rgb){
        int rgba=TileMesh.rgba(rgb,255,1);
        for(int face:PLANT_FACES) {
            kind=GROUND_PLANT;material=texture+1;
            quad(face,x,y,z,1,1,1,rgba);
        }
    }
    public void plane(float y,float size){kind=PLANE;quad(3,0,y,0,size,0,size,TileMesh.rgba(0xffffff,255,1));}
    @Override public void quad(int face,float x,float y,float z,float dx,float dy,float dz,int a,int b,int c,int d){
        int mode=shade,type=kind,materialCode=material;shade=0;kind=0;material=0;
        var layerColors=overlayColors;overlayColors=null;
        if(face<0||face>5)throw new IllegalArgumentException("Invalid face");
        int n=face/2,u=n==0?2:0,v=n==1?2:1;
        float lengthU=u==0?dx:dz,lengthV=v==1?dy:dz;
        if(lengthU<=0||lengthV<=0)return;
        if(!Float.isFinite(x)||!Float.isFinite(y)||!Float.isFinite(z)||!Float.isFinite(dx)||!Float.isFinite(dy)||!Float.isFinite(dz))throw new IllegalArgumentException("Non-finite quad");
        float step=n==1?quantum(spacing,dx,dz):quantum(spacing,lengthU,lengthU),ys=n==1?1:quantum(1,dy,dy);
        // Only the face plane matters on the normal axis; the owning-cell boundary is reconstructed.
        float plane=(n==0?x:n==1?y:z)+((face&1)!=0?(n==0?dx:n==1?dy:dz):0);
        float normalStart=plane-((face&1)!=0?(n==1?ys:step):0);
        if(n==0)x=normalStart;else if(n==1)y=normalStart;else z=normalStart;
        if(yBase==null)yBase=(float)Math.floor(y);
        int width=exact(lengthU/step),height=exact(lengthV/(v==1?ys:step));
        if(layerColors==null && TextureMaterial.isLayered(materialCode-1)){
            float bx=face==1?plane-1:x,by=face==3?plane-1:y,bz=face==5?plane-1:z;
            var pos=new net.minecraft.core.BlockPos(key.originX()+(int)Math.floor(bx),(int)Math.floor(by),key.originZ()+(int)Math.floor(bz));
            int fallback=(a&255)<<16|(a&0xff00)|((a>>>16)&255);
            var colors=TextureMaterial.layerColors(materialCode-1,fallback,layerTint,pos);
            if(colors!=null){
                a=b=c=d=TileMesh.rgba(colors.base(),255,1);
                layerColors=colors.overlays();
            }
        }
        var appearance=new Appearance(a,b,c,d,mode,materialCode,layerColors==null?List.of():layerColors);
        for(int iv=0;iv<height;){
            float py=y+(v==1?iv*ys:0),pz=z+(v==2?iv*step:0);
            long yCell=(long)Math.floor((py-yBase)/ys),zCell=(long)Math.floor(pz/step);
            int h=Math.min(height-iv,Math.min(n==1?128:4096,(v==1?4096-Math.floorMod(yCell,4096):128-Math.floorMod(zCell,128))));
            for(int iu=0;iu<width;){
                float qx=x+(u==0?iu*step:0),qz=pz+(u==2?iu*step:0);
                long xCell=(long)Math.floor(qx/step),zzCell=(long)Math.floor(qz/step),yyCell=(long)Math.floor((py-yBase)/ys);
                int w=Math.min(width-iu,Math.min(128,128-Math.floorMod(u==0?xCell:zzCell,128)));
                var frame=new Frame(Math.floorDiv(xCell,128)*128f*step+(qx-xCell*step),yBase+Math.floorDiv(yyCell,4096)*4096f*ys+(py-yBase-yyCell*ys),Math.floorDiv(zzCell,128)*128f*step+(qz-zzCell*step),step,ys,type);
                var part=current.get(frame);
                if(part==null || (!part.appearances.containsKey(appearance)&&part.appearances.size()>=Math.min(65536,MeshUpload.maxPaletteEntries))){part=new Part(frame);parts.add(part);current.put(frame,part);}
                var known=part.appearances.get(appearance);int id=known==null?part.appearances.size():known;if(known==null)part.appearances.put(appearance,id);
                long word=(long)Math.floorMod(xCell,128)|((long)Math.floorMod(zzCell,128)<<7)|((long)Math.floorMod(yyCell,4096)<<14)|((long)(w-1)<<26)|((long)(h-1)<<33)|((long)face<<45)|((long)id<<48);
                float relativePlane=plane-(n==0?frame.x:n==1?frame.y:frame.z);
                var group=type==GROUND_PLANT?new Plane(0,0):new Plane(face,relativePlane*((face&1)==0?-1:1));
                part.groups.computeIfAbsent(group,ignored->new LongArrayList()).add(word);part.count++;
                float bottom=n==1?plane:py,top=n==1?plane:py+h*ys;part.low=Math.min(part.low,bottom);part.high=Math.max(part.high,top);
                iu+=w;
            }
            iv+=h;
        }
    }
    private static int exact(float value){if(value<1||value>Integer.MAX_VALUE||value!=Math.rint(value))throw new IllegalArgumentException("Invalid quad extent: "+value);return (int)value;}
    private static float quantum(float initial,float first,float second){
        float step=initial;
        for(;;){if(first/step==Math.rint(first/step)&&second/step==Math.rint(second/step))return step;step*=.5f;if(step<0x1p-20f)throw new IllegalArgumentException("Quad precision exceeds float geometry contract");}
    }
    @Override public TileMesh finish(TileKey key,byte[] fallback,byte[] water,int minY,int maxY){
        if(fallback.length!=0||water.length!=0)throw new IllegalArgumentException("Quad producers must not expand triangles");
        var batches=new ArrayList<Batch>();for(var part:parts)batches.add(part.finish());
        return new TileMesh(key,new byte[0],new byte[0],new byte[0],minY,maxY).withPacked(batches);
    }
}
