package dev.faraway.k7q4m9.client;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/** Detached camera modes: DebugCam freezes LOD selection; FreeCam follows the flying camera. */
public final class Freecam {
    private static boolean active,debugCam;
    private static Vec3 position,anchor,playerAnchor;
    private static float yaw,pitch,anchorFov;
    private static int anchorHeight,anchorWidth;
    private static long lastFrame;
    private static Motion motion;
    private static Matrix4f anchorView,anchorProjection,liveView,liveProjection;
    private static Frustum.Shape frustum;
    private static Frustum.Geometry frustumGeometry;
    private Freecam() {}
    public static boolean active() { return active; }
    private static Vec3 livePosition;
    private static float liveFov;
    private static int liveWidth,liveHeight;
    public static boolean debugCamActive() { return active && debugCam; }
    public static boolean freecamActive() { return active && !debugCam; }
    public static void disable() { active=false; debugCam=false; motion=null; anchorView=null; anchorProjection=null; frustum=null; frustumGeometry=null; }
    public static boolean toggle() { return toggleMode(true); }
    public static boolean toggleFreecam() { return toggleMode(false); }
    static void resetFrameClock() { lastFrame=System.nanoTime(); }
    private static boolean toggleMode(boolean debug) {
        if(!LodSettings.active() || CompressionTest.camera()!=null)return active;
        if(active && debugCam==debug) { disable(); return false; }
        var mc=Minecraft.getInstance();
        if(mc.player==null || mc.level==null) return false;
        if(active) disable();
        debugCam=debug;
        anchorView=liveView==null?null:new Matrix4f(liveView);
        anchorProjection=liveProjection==null?null:new Matrix4f(liveProjection);
        var camera=mc.gameRenderer.mainCamera(); position=livePosition==null?camera.position():livePosition; anchor=position; playerAnchor=mc.player.position();
        yaw=camera.yRot(); pitch=camera.xRot(); anchorFov=liveFov>0?liveFov:camera.getFov(); anchorHeight=liveHeight>0?liveHeight:mc.getWindow().getHeight(); anchorWidth=liveWidth>0?liveWidth:mc.getWindow().getWidth();
        var f=camera.forwardVector(); var l=camera.leftVector(); var u=camera.upVector();
        if(anchorView!=null){f=new org.joml.Vector3f(-anchorView.m02(),-anchorView.m12(),-anchorView.m22());l=new org.joml.Vector3f(-anchorView.m00(),-anchorView.m10(),-anchorView.m20());u=new org.joml.Vector3f(anchorView.m01(),anchorView.m11(),anchorView.m21());}
        if(debug) { frustum=Frustum.create(anchor,new Vec3(f.x(),f.y(),f.z()),new Vec3(-l.x(),-l.y(),-l.z()),new Vec3(u.x(),u.y(),u.z()),anchorFov,(double)anchorWidth/anchorHeight,mc.level.getSeaLevel(),-30_000_000,30_000_000);
        frustumGeometry=Frustum.geometry(frustum); }
        motion=new Motion(); motion.updateHeightDifference(position.y-mc.level.getSeaLevel()); lastFrame=System.nanoTime(); active=true; return true;
    }
    public static void captureView(net.minecraft.client.renderer.state.level.CameraRenderState state) {
        if(liveView==null) { liveView=new Matrix4f(); liveProjection=new Matrix4f(); }
        liveView.set(state.viewRotationMatrix); liveProjection.set(state.projectionMatrix);
        livePosition=Minecraft.getInstance().gameRenderer.mainCamera().position();liveFov=(float)Math.toDegrees(2*Math.atan(1.0/Math.abs(liveProjection.m11())));liveWidth=Minecraft.getInstance().getWindow().getWidth();liveHeight=Minecraft.getInstance().getWindow().getHeight();
        if(debugCamActive() && anchorView==null) { anchorView=new Matrix4f(liveView); anchorProjection=new Matrix4f(liveProjection); }
    }
    public static Matrix4f viewOr(Matrix4f fallback) { return debugCamActive() && anchorView!=null?anchorView:fallback; }
    public static Matrix4f projectionOr(Matrix4f fallback) { return debugCamActive() && anchorProjection!=null?anchorProjection:fallback; }
    public static Vec3 anchorOr(Vec3 fallback) { return debugCamActive()?anchor:fallback; }
    public static BlockPos planPosition(BlockPos fallback) { return active?BlockPos.containing(debugCam?anchor:position):fallback; }
    public static float planFov(float fallback) { return debugCamActive()?anchorFov:liveFov>0?liveFov:fallback; }
    public static int planWidth(int fallback) { return debugCamActive()?anchorWidth:fallback; }
    public static int planHeight(int fallback) { return debugCamActive()?anchorHeight:fallback; }
    public record SelectionView(Vec3 position,Matrix4f rotation,Matrix4f clip) {}
    public static SelectionView selectionView() {
        if(liveProjection==null)return null;
        var camera=Minecraft.getInstance().gameRenderer.mainCamera();
        var rotation=debugCamActive()?new Matrix4f(viewOr(liveView)):new Matrix4f(liveView);
        return new SelectionView(anchorOr(livePosition==null?camera.position():livePosition),rotation,new Matrix4f(projectionOr(liveProjection)).mul(rotation));
    }
    public static dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod lodProjection() {
        var mc=Minecraft.getInstance();var camera=mc.gameRenderer.mainCamera();
        if(mc.level==null || liveProjection==null)return null;
        var pos=anchorOr(livePosition==null?camera.position():livePosition);
        var view=debugCamActive()?viewOr(liveView):new Matrix4f(liveView);
        return new dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod(new Matrix4f(projectionOr(liveProjection)).mul(view),pos.x,pos.y,pos.z,
            mc.level.getSeaLevel(),debugCamActive()?anchorWidth:mc.getWindow().getWidth(),planHeight(mc.getWindow().getHeight()));
    }
    public static void turn(double dx,double dy) { yaw+=(float)(dx*0.15); pitch=(float)Math.max(-90,Math.min(90,pitch+dy*0.15)); }
    public static void scroll(double delta) { if(active) motion.scroll(delta); }
    public static Vec3 position() { return position; }
    public static double speedExponent() { return motion==null?0:motion.exponent(); }
    public static double speed() { return motion==null?0:motion.speed(); }
    public static Frustum.Shape frustum() { return frustum; }
    public static Frustum.Geometry frustumGeometry() { return frustumGeometry; }
    public static float yaw() { return yaw; }
    public static float pitch() { return pitch; }
    public static void tick() {
        var level=Minecraft.getInstance().level;
        if(active && motion!=null && level!=null) {
            motion.updateDistance(position.x-anchor.x,position.z-anchor.z);
            motion.updateHeightDifference(position.y-level.getSeaLevel());
        }
    }
    public static void frame() {
        if(!active) return;
        var mc=Minecraft.getInstance(); if(mc.level==null || mc.player==null) { disable(); return; }
        mc.player.setPos(playerAnchor); mc.player.setDeltaMovement(Vec3.ZERO);
        long now=System.nanoTime(); double dt=(now-lastFrame)/1e9; lastFrame=now;
        var o=mc.options; boolean canMove=mc.gui.screen()==null;
        double forward=canMove?((o.keyUp.isDown()?1:0)-(o.keyDown.isDown()?1:0)):0;
        double strafe=canMove?((o.keyRight.isDown()?1:0)-(o.keyLeft.isDown()?1:0)):0;
        double vertical=canMove?((o.keyJump.isDown()?1:0)-(o.keyShift.isDown()?1:0)):0;
        double[] move=motion.advance(forward,strafe,vertical,yaw,dt);
        position=position.add(move[0],move[1],move[2]);
    }

    /** Frame-rate-independent free camera velocity and movement. */
    public static final class Motion {
        private double distance=1, heightDifference=1, vx,vy,vz,scrollRemainder;
        private int multiplierStep=0;
        public double exponent() { return multiplierStep*0.05; }
        public double multiplier() { return Math.pow(2,exponent()); }
        public double speed() { return Math.max(16,distance*Math.pow(2,exponent()-2)); }
        public double verticalSpeed() { return Math.max(8,Math.sqrt(heightDifference))*Math.pow(2,exponent()+2); }
        public void updateHeightDifference(double dy) {
            if(Double.isFinite(dy))heightDifference=Math.abs(dy);
        }
        public void updateDistance(double dx,double dz) {
            double next=Math.hypot(dx,dz);
            if(Double.isFinite(next))distance=Math.max(1,next);
        }
        public void scroll(double steps) {
            if(!Double.isFinite(steps))return;
            scrollRemainder+=steps;
            double whole=scrollRemainder>0?Math.floor(scrollRemainder):Math.ceil(scrollRemainder);
            scrollRemainder-=whole;
            multiplierStep=(int)Math.max(-40,Math.min(40,multiplierStep+whole));
        }
        public double[] advance(double forward,double strafe,double vertical,float yaw,double seconds) {
            double speed=speed();
            double magnitude=Math.hypot(forward,strafe);
            if(magnitude>1) { forward/=magnitude; strafe/=magnitude; }
            double radians=Math.toRadians(yaw),sin=Math.sin(radians),cos=Math.cos(radians);
            double tx=(-strafe*cos-forward*sin)*speed, tz=(forward*cos-strafe*sin)*speed;
            double ty=Math.max(-1,Math.min(1,vertical))*verticalSpeed();
            double dt=Math.max(0,Math.min(0.25,seconds));
            double oldX=vx,oldY=vy,oldZ=vz;
            vx=smooth(vx,tx,dt); vy=smooth(vy,ty,dt); vz=smooth(vz,tz,dt);
            return new double[]{(oldX+vx)*dt/2,(oldY+vy)*dt/2,(oldZ+vz)*dt/2};
        }
        private static double smooth(double current,double target,double dt) {
            // Approximately 95% of a step in 1 second; release reaches 95% in 0.15 s.
            double tau=target==0 || current*target<0?0.15/3:1.0/3;
            double result=target+(current-target)*Math.exp(-dt/tau);
            return target==0 && Math.abs(result)<1e-5?0:result;
        }
    }

    /** Frustum geometry captured when freecam starts; points are relative to origin. */
    public static final class Frustum {
        public record Shape(Vec3 origin,List<Vec3> corners,List<Vec3> arrow,double distance,double seaLevel,double worldMin,double worldMax) {}
        public record Geometry(List<Vec3> wire,int frameVertices) {}
        private Frustum() {}
        public static Geometry geometry(Shape shape) {
            var result=new ArrayList<Vec3>(); var c=shape.corners();
            for(var corner:c) { result.add(Vec3.ZERO); result.add(corner); }
            for(double scale:new double[]{0.5,0.75,1.0}) for(int i=0;i<4;i++) {
                result.add(c.get(i).scale(scale)); result.add(c.get((i+1)%4).scale(scale));
            }
            int frameVertices=result.size();
            // Keep each border endpoint while starting the strip at the lower corner.
            double bottom=shape.seaLevel()-shape.origin().y;
            var leftSea=seaIntersection(c.get(3),bottom);
            var rightSea=seaIntersection(c.get(2),bottom);
            boolean seaEndpoints=leftSea!=null && rightSea!=null && (insideWorld(shape,leftSea) || insideWorld(shape,rightSea));
            Vec3 leftEnd=seaEndpoints?leftSea:borderEndpoint(shape,c.get(0),c.get(3));
            Vec3 rightEnd=seaEndpoints?rightSea:borderEndpoint(shape,c.get(1),c.get(2));
            if(leftEnd==null || rightEnd==null) return new Geometry(List.copyOf(result),frameVertices);
            double maxHeight=Math.min(1_000_000,Math.hypot(rightEnd.x-leftEnd.x,rightEnd.z-leftEnd.z)*0.04);
            double endTop=bottom+maxHeight;
            Vec3[] stripEnds=new Vec3[2];
            double[] stripEndTops=new double[2];
            {
                for(int sign:new int[]{-1,1}) {
                    var lower=c.get(sign<0?0:1); var upper=c.get(sign<0?3:2);
                    double stripEndTop=seaEndpoints?Math.min(endTop,bottom+upper.subtract(lower).length()):endTop;
                    double top=Math.min(upper.y,stripEndTop);
                    double height=top-bottom;
                    if(height<=1e-6) continue;
                    var endpoint=sign<0?leftEnd:rightEnd;
                    double endpointX=endpoint.x,endpointZ=endpoint.z;
                    var midpoint=lower;
                    double dx=endpointX-midpoint.x,dz=endpointZ-midpoint.z;
                    double end=Math.hypot(dx,dz);
                    if(end<=1e-6) continue;
                    dx/=end; dz/=end;
                    double start=0;
                    double slope=(stripEndTop-top)/end;
                    result.add(new Vec3(midpoint.x+dx*start,bottom,midpoint.z+dz*start)); result.add(new Vec3(midpoint.x+dx*end,bottom,midpoint.z+dz*end));
                    result.add(new Vec3(midpoint.x+dx*start,top,midpoint.z+dz*start)); result.add(new Vec3(midpoint.x+dx*end,stripEndTop,midpoint.z+dz*end));
                    double t=0;
                    for(int lines=0;lines<65536;lines++) {
                        double currentTop=top+slope*t;
                        result.add(new Vec3(midpoint.x+dx*t,bottom,midpoint.z+dz*t)); result.add(new Vec3(midpoint.x+dx*t,currentTop,midpoint.z+dz*t));
                        if(slope>=1) break;
                        double step=(currentTop-bottom)/(slope>0?1-slope:1);
                        if(!Double.isFinite(step) || step<=1e-6 || t+step>=end) break;
                        t+=step;
                    }
                    result.add(new Vec3(midpoint.x+dx*end,bottom,midpoint.z+dz*end)); result.add(new Vec3(midpoint.x+dx*end,stripEndTop,midpoint.z+dz*end));
                    if(seaEndpoints) { int side=sign<0?0:1; stripEnds[side]=new Vec3(endpointX,bottom,endpointZ); stripEndTops[side]=stripEndTop; }
                }
            }
            if(stripEnds[0]!=null && stripEnds[1]!=null && endTop>bottom) {
                var left=stripEnds[0]; var right=stripEnds[1];
                double length=Math.hypot(right.x-left.x,right.z-left.z);
                if(length>1e-6) {
                    double height=(stripEndTops[0]+stripEndTops[1])*0.5-bottom,ideal=length/height;
                    int low=(int)Math.max(1,Math.min(65536,Math.floor(ideal)));
                    int high=Math.min(65536,low+1);
                    int cells=Math.abs(length/low-height)<=Math.abs(length/high-height)?low:high;
                    result.add(left); result.add(right);
                    result.add(new Vec3(left.x,stripEndTops[0],left.z)); result.add(new Vec3(right.x,stripEndTops[1],right.z));
                    // End lines already belong to the two side strips.
                    for(int i=1;i<cells;i++) {
                        double t=(double)i/cells,x=left.x+(right.x-left.x)*t,z=left.z+(right.z-left.z)*t;
                        result.add(new Vec3(x,bottom,z)); result.add(new Vec3(x,stripEndTops[0]+(stripEndTops[1]-stripEndTops[0])*t,z));
                    }
                }
            }
            return new Geometry(List.copyOf(result),frameVertices);
        }
        private static Vec3 borderEndpoint(Shape shape,Vec3 lower,Vec3 upper) {
            double dy=upper.y-lower.y;
            double fraction=Math.abs(dy)<1e-12?(Math.abs(lower.y)<=Math.abs(upper.y)?0:1):Math.max(0,Math.min(1,-lower.y/dy));
            var midpoint=lower.add(upper.subtract(lower).scale(fraction));
            double length=Math.hypot(midpoint.x,midpoint.z);
            if(length<=1e-9) return null;
            double dx=midpoint.x/length,dz=midpoint.z/length;
            double[] interval={0,Double.POSITIVE_INFINITY};
            if(!clip(shape.origin().x+midpoint.x,dx,shape.worldMin(),shape.worldMax(),interval)
                || !clip(shape.origin().z+midpoint.z,dz,shape.worldMin(),shape.worldMax(),interval)
                || interval[0]>1e-6 || !Double.isFinite(interval[1]) || interval[1]<=1e-6) return null;
            return new Vec3(midpoint.x+dx*interval[1],0,midpoint.z+dz*interval[1]);
        }
        private static Vec3 seaIntersection(Vec3 ray,double seaOffset) {
            if(ray.y>=-1e-12) return null;
            double scale=seaOffset/ray.y;
            return scale>0 && Double.isFinite(scale)?ray.scale(scale):null;
        }
        private static boolean insideWorld(Shape shape,Vec3 point) {
            double x=shape.origin().x+point.x,z=shape.origin().z+point.z;
            return x>=shape.worldMin() && x<=shape.worldMax() && z>=shape.worldMin() && z<=shape.worldMax();
        }
        public static Shape create(Vec3 origin,Vec3 forward,Vec3 right,Vec3 up,double fov,double aspect,double sea,double min,double max) {
            double halfHeight=Math.tan(Math.toRadians(fov)/2),halfWidth=halfHeight*aspect;
            Vec3 lowerLeft=forward.add(right.scale(-halfWidth)).add(up.scale(-halfHeight));
            Vec3 lowerRight=forward.add(right.scale(halfWidth)).add(up.scale(-halfHeight));
            double leftDistance=10_000_000,rightDistance=10_000_000;
            if(Math.abs(lowerLeft.y)>1e-12 && Math.abs(lowerRight.y)>1e-12) {
                double left=(sea-origin.y)/lowerLeft.y,rightDistanceCandidate=(sea-origin.y)/lowerRight.y;
                if(left>0 && rightDistanceCandidate>0 && Double.isFinite(left) && Double.isFinite(rightDistanceCandidate)) {
                    var a=origin.add(lowerLeft.scale(left)); var b=origin.add(lowerRight.scale(rightDistanceCandidate));
                    if(intersects(a.x,a.z,b.x,b.z,min,max)) { leftDistance=left; rightDistance=rightDistanceCandidate; }
                }
            }
            var upperLeft=forward.add(right.scale(-halfWidth)).add(up.scale(halfHeight));
            var upperRight=forward.add(right.scale(halfWidth)).add(up.scale(halfHeight));
            var corners=List.of(lowerLeft.scale(leftDistance),lowerRight.scale(rightDistance),upperRight.scale(rightDistance),upperLeft.scale(leftDistance));
            var base=forward.scale(2).add(up.scale(2*halfHeight));
            var arrow=List.of(base.add(right.scale(-0.35)),base.add(right.scale(0.35)),base.add(up.scale(0.8)));
            return new Shape(origin,corners,arrow,Math.max(leftDistance,rightDistance),sea,min,max);
        }
        private static boolean intersects(double x1,double z1,double x2,double z2,double min,double max) {
            double[] interval={0,1};
            return clip(x1,x2-x1,min,max,interval) && clip(z1,z2-z1,min,max,interval);
        }
        private static boolean clip(double start,double delta,double min,double max,double[] interval) {
            if(Math.abs(delta)<1e-12) return start>=min && start<=max;
            double a=(min-start)/delta,b=(max-start)/delta;
            interval[0]=Math.max(interval[0],Math.min(a,b)); interval[1]=Math.min(interval[1],Math.max(a,b));
            return interval[0]<=interval[1];
        }
    }
}
