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
        }
        private static long pack(int u,int v) {return ((long)u<<32)|(v&0xffffffffL);}
    }

    private static void check(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean())throw new CancellationException();
    }
}
