package dev.faraway.k7q4m9.lod.mesh;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Classic greedy rectangle merging. Callers own face classification and geometry output. */
public final class GreedyMesher {
    private GreedyMesher() {}

    @FunctionalInterface public interface Rectangle {
        void emit(int x,int y,int width,int height,long appearance);
    }
    @FunctionalInterface public interface IntRectangle {
        void emit(int x,int y,int width,int height,int appearance);
    }
    @FunctionalInterface public interface FaceRectangle {
        void emit(int face,int plane,int u,int v,int width,int height,int material,int color);
    }

    /** Consumes a row-major mask; zero is empty. Preserves the original width-first scan. */
    public static void merge(long[] mask,int width,int height,BooleanSupplier cancelled,Rectangle emit) {
        for(int y=0;y<height;y++) {
            check(cancelled);
            for(int x=0;x<width;) {
                long appearance=mask[y*width+x];
                if(appearance==0) {x++;continue;}
                int w=1,h=1;
                while(x+w<width && mask[y*width+x+w]==appearance)w++;
                rows:while(y+h<height) {
                    for(int i=0;i<w;i++)if(mask[(y+h)*width+x+i]!=appearance)break rows;
                    h++;
                }
                for(int row=0;row<h;row++)Arrays.fill(mask,(y+row)*width+x,(y+row)*width+x+w,0);
                emit.emit(x,y,w,h,appearance);
                x+=w;
            }
        }
    }

    /** Int masks retain their original storage instead of allocating or widening a copy. */
    public static void merge(int[] mask,int width,int height,BooleanSupplier cancelled,IntRectangle emit) {
        for(int y=0;y<height;y++) {
            check(cancelled);
            for(int x=0;x<width;) {
                int appearance=mask[y*width+x];
                if(appearance==0) {x++;continue;}
                int w=1,h=1;
                while(x+w<width && mask[y*width+x+w]==appearance)w++;
                rows:while(y+h<height) {
                    for(int i=0;i<w;i++)if(mask[(y+h)*width+x+i]!=appearance)break rows;
                    h++;
                }
                for(int row=0;row<h;row++)Arrays.fill(mask,(y+row)*width+x,(y+row)*width+x+w,0);
                emit.emit(x,y,w,h,appearance);
                x+=w;
            }
        }
    }

    /** Sparse decoration faces retain their original group and cell iteration order. */
    public static final class Faces {
        private record Group(int face,int plane,int material,int color) {}
        private final HashMap<Group,HashSet<Long>> groups=new HashMap<>();
        private static final class Spans {final java.util.TreeMap<Integer,it.unimi.dsi.fastutil.ints.IntArrayList> edges=new java.util.TreeMap<>();int min=Integer.MAX_VALUE,max=Integer.MIN_VALUE;
            void add(int u,int v,int w,int h){min=Math.min(min,u);max=Math.max(max,u+w);edge(v,u,w,1);edge(v+h,u,w,-1);}
            void edge(int y,int u,int w,int sign){var list=edges.computeIfAbsent(y,k->new it.unimi.dsi.fastutil.ints.IntArrayList());list.add(u);list.add(w);list.add(sign);}
        }
        private final HashMap<Group,Spans> spans=new HashMap<>();
        public void add(int x,int y,int z,int dx,int dy,int dz,int face,int material,int color){
            int plane=face<2?x:face<4?y:z,u=face<2?z:x,v=face<2||face>=4?y:z,w=face<2?dz:dx,h=face<2||face>=4?dy:dz;
            if(w>0&&h>0)spans.computeIfAbsent(new Group(face,plane,material,color),g->new Spans()).add(u,v,w,h);
        }

        public void add(int x,int y,int z,int face,int material,int color) {
            int plane=face<2?x:face<4?y:z;
            int u=face<2?z:x,v=face<2 || face>=4?y:z;
            groups.computeIfAbsent(new Group(face,plane,material,color),unused -> new HashSet<>()).add(pack(u,v));
        }

        public void emit(BooleanSupplier cancelled,FaceRectangle emit) {
            for(var entry:groups.entrySet()) {
                var group=entry.getKey();var cells=entry.getValue();
                while(!cells.isEmpty()) {
                    check(cancelled);
                    long first=cells.iterator().next();int u=(int)(first>>32),v=(int)first,w=1,h=1;
                    while(cells.contains(pack(u+w,v)))w++;
                    rows:while(true) {
                        for(int i=0;i<w;i++)if(!cells.contains(pack(u+i,v+h)))break rows;
                        h++;
                    }
                    for(int row=0;row<h;row++)for(int i=0;i<w;i++)cells.remove(pack(u+i,v+row));
                    emit.emit(group.face,group.plane,u,v,w,h,group.material,group.color);
                }
            }
            for(var entry:spans.entrySet()){
                var group=entry.getKey();var s=entry.getValue();var edges=new java.util.ArrayList<>(s.edges.entrySet());
                int[] active=new int[s.max-s.min];boolean[] previous=null;int start=0,end=0;
                for(int i=0;i<edges.size()-1;i++){
                    check(cancelled);var values=edges.get(i).getValue();
                    for(int e=0;e<values.size();e+=3)for(int u=values.getInt(e)-s.min;u<values.getInt(e)-s.min+values.getInt(e+1);u++)active[u]+=values.getInt(e+2);
                    var row=new boolean[active.length];for(int u=0;u<row.length;u++)row[u]=active[u]>0;
                    int y=edges.get(i).getKey(),next=edges.get(i+1).getKey();
                    if(previous!=null&&!java.util.Arrays.equals(previous,row)){emitBand(previous,s.min,start,end,group,emit);previous=null;}
                    if(previous==null){previous=row;start=y;}end=next;
                }
                if(previous!=null)emitBand(previous,s.min,start,end,group,emit);
            }
            groups.clear();spans.clear();
        }
        private static void emitBand(boolean[] row,int min,int low,int high,Group g,FaceRectangle emit){for(int u=0;u<row.length;){if(!row[u]){u++;continue;}int end=u+1;while(end<row.length&&row[end])end++;emit.emit(g.face,g.plane,u+min,low,end-u,high-low,g.material,g.color);u=end;}}
        private static long pack(int u,int v) {return ((long)u<<32)|(v&0xffffffffL);}
    }

    private static void check(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean())throw new CancellationException();
    }
}
