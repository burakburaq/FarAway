package dev.faraway.k7q4m9.render;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.util.*;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4fc;

/** Camera-relative double precision avoids losing distant world coordinates. */
public final class TileVisibility {
    private TileVisibility() {}
    public static boolean entirelyBehind(AABB box,double x,double y,double z,Matrix4fc view) {
        double nx=view.m02(),ny=view.m12(),nz=view.m22();
        double cx=(box.minX+box.maxX)*.5-x,cy=(box.minY+box.maxY)*.5-y,cz=(box.minZ+box.maxZ)*.5-z;
        double radius=Math.abs(nx)*(box.maxX-box.minX)*.5+Math.abs(ny)*(box.maxY-box.minY)*.5+Math.abs(nz)*(box.maxZ-box.minZ)*.5;
        // View space looks along -Z; retain boxes touching the camera plane.
        return nx*cx+ny*cy+nz*cz-radius>0.0625;
    }
    /** Tests only side planes; the far plane is intentionally omitted for world-scale tiles. */
    public static boolean intersectsScreen(AABB box,double x,double y,double z,Matrix4fc clip) {
        double cx=(box.minX+box.maxX)*.5-x,cy=(box.minY+box.maxY)*.5-y,cz=(box.minZ+box.maxZ)*.5-z;
        double ex=(box.maxX-box.minX)*.5,ey=(box.maxY-box.minY)*.5,ez=(box.maxZ-box.minZ)*.5;
        return inside(clip.m03()+clip.m00(),clip.m13()+clip.m10(),clip.m23()+clip.m20(),clip.m33()+clip.m30(),cx,cy,cz,ex,ey,ez)
            && inside(clip.m03()-clip.m00(),clip.m13()-clip.m10(),clip.m23()-clip.m20(),clip.m33()-clip.m30(),cx,cy,cz,ex,ey,ez)
            && inside(clip.m03()+clip.m01(),clip.m13()+clip.m11(),clip.m23()+clip.m21(),clip.m33()+clip.m31(),cx,cy,cz,ex,ey,ez)
            && inside(clip.m03()-clip.m01(),clip.m13()-clip.m11(),clip.m23()-clip.m21(),clip.m33()-clip.m31(),cx,cy,cz,ex,ey,ez);
    }
    /** Only left/right boundaries; caller supplies the tiles already retained by frustum culling. */
    public static boolean touchesHorizontalBoundary(AABB box,double x,double y,double z,Matrix4fc clip) {
        return horizontalBoundaryDirections(box,x,y,z,clip)!=0;
    }
    /** Horizontal directions pointing out of the intersected left/right side planes. */
    public static int horizontalBoundaryDirections(AABB box,double x,double y,double z,Matrix4fc clip) {
        double cx=(box.minX+box.maxX)*.5-x,cy=(box.minY+box.maxY)*.5-y,cz=(box.minZ+box.maxZ)*.5-z;
        double ex=(box.maxX-box.minX)*.5,ey=(box.maxY-box.minY)*.5,ez=(box.maxZ-box.minZ)*.5;
        int directions=0;
        for(int side=-1;side<=1;side+=2){
            double a=clip.m03()+side*clip.m00(),b=clip.m13()+side*clip.m10(),c=clip.m23()+side*clip.m20(),d=clip.m33()+side*clip.m30();
            if(!crosses(a,b,c,d,cx,cy,cz,ex,ey,ez))continue;
            double epsilon=Math.hypot(a,c)*1e-6;
            if(a>epsilon)directions|=TileFootprintEdges.NEG_X;else if(a< -epsilon)directions|=TileFootprintEdges.POS_X;
            if(c>epsilon)directions|=TileFootprintEdges.NEG_Z;else if(c< -epsilon)directions|=TileFootprintEdges.POS_Z;
        }
        return directions;
    }
    private static boolean crosses(double a,double b,double c,double d,double x,double y,double z,double ex,double ey,double ez) {
        double center=a*x+b*y+c*z+d,radius=Math.abs(a)*ex+Math.abs(b)*ey+Math.abs(c)*ez;
        return center-radius<=0.0625&&center+radius>0.0625;
    }
    private static boolean inside(double a,double b,double c,double d,double x,double y,double z,double ex,double ey,double ez) {
        return a*x+b*y+c*z+d+Math.abs(a)*ex+Math.abs(b)*ey+Math.abs(c)*ez>=-0.0625;
    }

    /** Neighbour coverage of retained tile footprints, including unequal tile sizes. */
    public static final class TileFootprintEdges {
        public static final int NEG_X=1,POS_X=2,NEG_Z=4,POS_Z=8;
        private record Span(long from,long to) {}
        private final Map<Long,List<Span>> left=new HashMap<>(),right=new HashMap<>(),bottom=new HashMap<>(),top=new HashMap<>();
        public TileFootprintEdges(List<TileKey> keys){
            for(var key:keys){long x=key.originX(),z=key.originZ(),b=key.blocks();
                add(left,x,z,z+b);add(right,x+b,z,z+b);add(bottom,z,x,x+b);add(top,z+b,x,x+b);
            }
            for(var map:List.of(left,right,bottom,top))for(var spans:map.values())spans.sort(Comparator.comparingLong(Span::from));
        }
        private static void add(Map<Long,List<Span>> map,long at,long from,long to){map.computeIfAbsent(at,k->new ArrayList<>()).add(new Span(from,to));}
        public boolean hasExposedEdge(TileKey key,int directions){
            long x=key.originX(),z=key.originZ(),b=key.blocks();
            return ((directions&NEG_X)!=0&&!covered(right.get(x),z,z+b))
                ||((directions&POS_X)!=0&&!covered(left.get(x+b),z,z+b))
                ||((directions&NEG_Z)!=0&&!covered(top.get(z),x,x+b))
                ||((directions&POS_Z)!=0&&!covered(bottom.get(z+b),x,x+b));
        }
        private static boolean covered(List<Span> spans,long from,long to){
            if(spans==null)return false;long cursor=from;
            for(var span:spans){if(span.to<=cursor)continue;if(span.from>cursor)return false;cursor=Math.max(cursor,span.to);if(cursor>=to)return true;}
            return false;
        }
    }
}
