package dev.faraway.k7q4m9.lod.mesh;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Shared bit-mask visibility and rectangle merging; geometry output belongs to callers. */
public final class BinaryGreedyMesher {
    private static final int MAX_RETAINED_WORDS=131072;
    private static final ThreadLocal<Plane> WORKSPACE=ThreadLocal.withInitial(Plane::new);
    private static final ThreadLocal<Volume> VOLUMES=ThreadLocal.withInitial(Volume::new);

    private BinaryGreedyMesher() {}

    @FunctionalInterface public interface Appearance { long at(int x,int y); }
    @FunctionalInterface public interface Rectangle { void emit(int x,int y,int width,int height,long appearance); }

    public static Plane plane(int width,int height) {
        if(width<1 || height<1)throw new IllegalArgumentException("Invalid face plane");
        int words=Math.multiplyExact(Math.ceilDiv(width,64),height);
        var plane=words<=MAX_RETAINED_WORDS?WORKSPACE.get():new Plane();
        plane.width=width;plane.height=height;plane.stride=Math.ceilDiv(width,64);
        if(plane.bits.length<words)plane.bits=new long[words];
        else Arrays.fill(plane.bits,0,words,0);
        return plane;
    }

    public static final class Plane {
        private long[] bits=new long[0];
        private int width,height,stride;

        public void add(int x,int y) { bits[y*stride+(x>>>6)]|=1L<<(x&63); }
        public void addRun(int x,int y,int length) {
            while(length>0) {
                int shift=x&63,count=Math.min(length,64-shift);
                bits[y*stride+(x>>>6)]|=mask(count)<<shift;
                x+=count;length-=count;
            }
        }

        public void mergeUniform(long appearance,BooleanSupplier cancelled,Rectangle emit) {
            merge(null,appearance,cancelled,emit);
        }
        public void merge(Appearance appearance,BooleanSupplier cancelled,Rectangle emit) {
            merge(appearance,0,cancelled,emit);
        }

        private void merge(Appearance appearance,long uniform,BooleanSupplier cancelled,Rectangle emit) {
            for(int y=0;y<height;y++) {
                check(cancelled);
                for(int word=0;word<stride;word++) {
                    int index=y*stride+word;
                    while(bits[index]!=0) {
                        int x=(word<<6)+Long.numberOfTrailingZeros(bits[index]);
                        long value=appearance==null?uniform:appearance.at(x,y);
                        int w=0,cursor=x;
                        while(cursor<width) {
                            long candidates=bits[y*stride+(cursor>>>6)]>>>(cursor&63);
                            int count=Math.min(width-cursor,64-(cursor&63));
                            count=Math.min(count,Long.numberOfTrailingZeros(~candidates));
                            if(count==0)break;
                            int same=appearance==null?count:0;
                            if(appearance!=null)while(same<count && appearance.at(cursor+same,y)==value)same++;
                            w+=same;cursor+=same;
                            if(same<count || count<64-((cursor-count)&63))break;
                        }
                        int h=1;
                        rows:while(y+h<height && contains(x,y+h,w)) {
                            if((h&63)==0)check(cancelled);
                            if(appearance!=null)for(int i=0;i<w;i++)if(appearance.at(x+i,y+h)!=value)break rows;
                            h++;
                        }
                        for(int row=0;row<h;row++)clear(x,y+row,w);
                        emit.emit(x,y,w,h,value);
                    }
                }
            }
        }

        private boolean contains(int x,int y,int length) {
            while(length>0) {
                int shift=x&63,count=Math.min(length,64-shift);
                long mask=mask(count)<<shift;
                if((bits[y*stride+(x>>>6)]&mask)!=mask)return false;
                x+=count;length-=count;
            }
            return true;
        }
        private void clear(int x,int y,int length) {
            while(length>0) {
                int shift=x&63,count=Math.min(length,64-shift);
                bits[y*stride+(x>>>6)]&=~(mask(count)<<shift);
                x+=count;length-=count;
            }
        }
        private static long mask(int count) { return count==64?-1L:(1L<<count)-1; }
    }

    @FunctionalInterface public interface Cell { boolean test(int x,int y,int z); }

    public static Volume volume(int cells,int layers,Cell solid,Cell visibleAir,BooleanSupplier cancelled) {
        int stride=cells+2,words=Math.ceilDiv(layers,64),length=Math.multiplyExact(stride*stride,words);
        var volume=length<=MAX_RETAINED_WORDS?VOLUMES.get():new Volume();
        volume.stride=stride;volume.words=words;volume.layers=layers;
        if(volume.solid.length<length) { volume.solid=new long[length];volume.air=new long[length]; }
        else { Arrays.fill(volume.solid,0,length,0);Arrays.fill(volume.air,0,length,0); }
        for(int z=-1;z<=cells;z++)for(int x=-1;x<=cells;x++) {
            check(cancelled);
            int column=((z+1)*stride+x+1)*words;
            for(int y=0;y<layers;y++) {
                long bit=1L<<(y&63);int index=column+(y>>>6);
                if(solid.test(x,y,z))volume.solid[index]|=bit;
                if(visibleAir.test(x,y,z))volume.air[index]|=bit;
            }
            if((layers&63)!=0)volume.air[column+words-1]|=-1L<<(layers&63);
        }
        return volume;
    }

    public static final class Volume {
        private long[] solid=new long[0],air=new long[0];
        private int stride,words,layers;
        public int words() { return words; }
        public long exposed(int x,int z,int face,int word) {
            int base=((z+1)*stride+x+1)*words,index=base+word;
            long adjacent=switch(face) {
                case 0 -> air[index-words];
                case 1 -> air[index+words];
                case 4 -> air[index-stride*words];
                case 5 -> air[index+stride*words];
                case 2 -> (air[index]<<1)|(word==0?1:air[index-1]>>>63);
                default -> (air[index]>>>1)|(word+1==words?Long.MIN_VALUE:air[index+1]<<63);
            };
            return solid[index]&adjacent;
        }
    }

    /** Sparse faces grouped without per-cell boxed coordinates or hash sets. */
    public static final class Faces {
        private record Key(int face,int plane,int material,int rgb) {}
        private static final class Group {
            final IntArrayList rectangles=new IntArrayList();
            int minU=Integer.MAX_VALUE,minV=Integer.MAX_VALUE,maxU=Integer.MIN_VALUE,maxV=Integer.MIN_VALUE;
            void add(int u,int v,int w,int h) {
                rectangles.add(u);rectangles.add(v);rectangles.add(w);rectangles.add(h);
                minU=Math.min(minU,u);minV=Math.min(minV,v);maxU=Math.max(maxU,u+w);maxV=Math.max(maxV,v+h);
            }
        }
        private final Map<Key,Group> groups=new LinkedHashMap<>();
        public void add(int x,int y,int z,int face,int material,int rgb) { add(x,y,z,1,1,1,face,material,rgb); }
        public void add(int x,int y,int z,int dx,int dy,int dz,int face,int material,int rgb) {
            int plane=face<2?x:face<4?y:z,u=face<2?z:x,v=face<2 || face>=4?y:z;
            int w=face<2?dz:dx,h=face<2 || face>=4?dy:dz;
            if(w>0 && h>0)groups.computeIfAbsent(new Key(face,plane,material,rgb),unused -> new Group()).add(u,v,w,h);
        }
        public void emit(BooleanSupplier cancelled,GreedyMesher.FaceRectangle emit) {
            for(var entry:groups.entrySet()) {
                check(cancelled);
                var key=entry.getKey();var g=entry.getValue();
                var plane=plane(g.maxU-g.minU,g.maxV-g.minV);
                for(int i=0;i<g.rectangles.size();i+=4) {
                    int u=g.rectangles.getInt(i)-g.minU,v=g.rectangles.getInt(i+1)-g.minV;
                    int w=g.rectangles.getInt(i+2),h=g.rectangles.getInt(i+3);
                    for(int row=0;row<h;row++)plane.addRun(u,v+row,w);
                }
                plane.mergeUniform(1,cancelled,(u,v,w,h,unused) ->
                    emit.emit(key.face,key.plane,u+g.minU,v+g.minV,w,h,key.material,key.rgb));
            }
            groups.clear();
        }
    }

    private static void check(BooleanSupplier cancelled) { if(cancelled.getAsBoolean())throw new CancellationException(); }
}
