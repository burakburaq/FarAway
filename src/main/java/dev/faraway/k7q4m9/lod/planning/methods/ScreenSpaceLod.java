package dev.faraway.k7q4m9.lod.planning.methods;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import org.joml.Matrix4f;

/** Corner Jacobians on the reference plane or on both bounds of a volumetric dimension. */
public final class ScreenSpaceLod implements dev.faraway.k7q4m9.lod.planning.methods.LodMethod {
    private final Matrix4f m;
    private final double x,y,z,lowY,highY;
    private final int width,height;
    private final dev.faraway.k7q4m9.lod.planning.methods.LodMethod distance;
    public ScreenSpaceLod(Matrix4f matrix,double x,double y,double z,double sea,int width,int height) {
        this(matrix,x,y,z,sea,sea,width,height,null);
    }
    private ScreenSpaceLod(Matrix4f matrix,double x,double y,double z,double lowY,double highY,int width,int height,
                          dev.faraway.k7q4m9.lod.planning.methods.LodMethod distance) {
        m=new Matrix4f(matrix);this.x=x;this.y=y;this.z=z;this.lowY=lowY;this.highY=highY;this.width=width;this.height=height;
        this.distance=distance;
    }
    public boolean intersects(TileKey key,double minY,double maxY){
        int behind=0,left=0,right=0,top=0,bottom=0;
        for(int i=0;i<8;i++){
            double px=key.originX()+((i&1)==0?0:key.blocks())-x,py=((i&4)==0?minY:maxY)-y,pz=key.originZ()+((i&2)==0?0:key.blocks())-z;
            double u=m.m00()*px+m.m10()*py+m.m20()*pz+m.m30(),v=m.m01()*px+m.m11()*py+m.m21()*pz+m.m31(),w=m.m03()*px+m.m13()*py+m.m23()*pz+m.m33();
            if(w<=0)behind++;if(u< -w)left++;if(u>w)right++;if(v< -w)bottom++;if(v>w)top++;
        }
        return behind<8&&left<8&&right<8&&top<8&&bottom<8;
    }
    public boolean sameView(ScreenSpaceLod other) {
        return other!=null && width==other.width && height==other.height && lowY==other.lowY && highY==other.highY && m.equals(other.m,0.00001f);
    }
    public double allowed(TileKey key,double pixels,double fallback) {
        double max=0;int behind=0,left=0,right=0,top=0,bottom=0;boolean invalid=false;
        int corners=lowY==highY?4:8;
        for(int i=0;i<corners;i++) {
            double px=key.originX()+((i&1)==0?0:key.blocks())-x,py=((i&4)==0?lowY:highY)-y,pz=key.originZ()+((i&2)==0?0:key.blocks())-z;
            double u=m.m00()*px+m.m10()*py+m.m20()*pz+m.m30();
            double v=m.m01()*px+m.m11()*py+m.m21()*pz+m.m31();
            double w=m.m03()*px+m.m13()*py+m.m23()*pz+m.m33();
            if(w<=0)behind++;
            if(u< -w)left++;if(u>w)right++;if(v< -w)bottom++;if(v>w)top++;
            if(!Double.isFinite(w)||w<=0.1) {invalid=true;continue;}
            double ux=(m.m00()*w-u*m.m03())/(w*w)*width*.5;
            double uz=(m.m20()*w-u*m.m23())/(w*w)*width*.5;
            double vx=(m.m01()*w-v*m.m03())/(w*w)*height*.5;
            double vz=(m.m21()*w-v*m.m23())/(w*w)*height*.5;
            double k=Math.max(Math.abs(ux)+Math.abs(uz),Math.abs(vx)+Math.abs(vz));
            if(!Double.isFinite(k))invalid=true;else max=Math.max(max,k);
        }
        // Offscreen regions retain the normal radial plan instead of refining the entire world behind the eye.
        if(behind==corners || left==corners || right==corners || top==corners || bottom==corners)return fallback;
        if(invalid)return 0;
        return max>0?pixels/max:fallback;
    }
    public ScreenSpaceLod withFallback(dev.faraway.k7q4m9.lod.planning.methods.LodMethod fallback) {
        return new ScreenSpaceLod(m,x,y,z,lowY,highY,width,height,fallback);
    }
    public ScreenSpaceLod withVerticalBounds(double minY,double maxY) {
        return new ScreenSpaceLod(m,x,y,z,minY,maxY,width,height,distance);
    }
    @Override public double allowed(TileKey key,double pixels) {
        if(distance==null) throw new IllegalStateException("Screen-space LOD needs a distance fallback");
        return allowed(key,pixels,distance.allowed(key,pixels));
    }
}
