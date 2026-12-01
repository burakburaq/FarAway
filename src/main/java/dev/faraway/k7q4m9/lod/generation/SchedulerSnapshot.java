package dev.faraway.k7q4m9.lod.generation;

import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.lod.planning.DirectLodPlanner;
import dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod;
import java.util.Set;

/** Immutable client/worker boundary. Published sets are never subsequently mutated. */
public record SchedulerSnapshot(long version,Set<TileKey> wanted,Set<TileKey> drawn,Set<TileKey> retained,
                                DirectLodPlanner.Plan plan,int resident,int failures,long oldestCreated,
                                boolean ready,int waiting,int poolLimit,long poolBytes,long poolByteLimit,
                                int[][] progress,Diagnostics diagnostics,java.util.List<TileKey> drawableKeys,java.util.List<Timing> queuedTimings,java.util.List<TileTransitions.Drawable> drawRegions,Set<TileKey> viewWanted,Set<TileKey> backgroundWanted) {
    public SchedulerSnapshot {
        viewWanted=Set.copyOf(viewWanted);backgroundWanted=Set.copyOf(backgroundWanted);
        wanted=Set.copyOf(wanted);drawn=Set.copyOf(drawn);retained=Set.copyOf(retained);
        progress=copyProgress(progress);drawableKeys=java.util.List.copyOf(drawableKeys);queuedTimings=java.util.List.copyOf(queuedTimings);drawRegions=java.util.List.copyOf(drawRegions);
    }
    private static int[][] copyProgress(int[][] source){return java.util.Arrays.stream(source).map(int[]::clone).toArray(int[][]::new);}
    @Override public int[][] progress(){return copyProgress(progress);}
    public static final SchedulerSnapshot EMPTY=new SchedulerSnapshot(0,Set.of(),Set.of(),Set.of(),null,0,0,0,false,0,0,0,0,new int[19][2],Diagnostics.EMPTY,java.util.List.of(),java.util.List.of(),java.util.List.of(),Set.of(),Set.of());
    public record Timing(TileKey key,long nanos,dev.faraway.k7q4m9.lod.tiles.TileRepresentationSelector.Type type) {}
    public record Diagnostics(double hz,double totalMs,double planMs,double demandMs,double transitionMs,
                              double dispatchMs,long calculations,long publishedAt,String reason,
                              double positionDelta,double rotationDelta,double fovDelta) {
        public static final Diagnostics EMPTY=new Diagnostics(0,0,0,0,0,0,0,0,"Idle",0,0,0);
    }
    public record Camera(double x,double y,double z,double dx,double dy,double dz,int width,int height,
                         double fov,ScreenSpaceLod projection,double baseFov) {
        public Camera(double x,double y,double z,double dx,double dy,double dz,int width,int height,double fov,ScreenSpaceLod projection){this(x,y,z,dx,dy,dz,width,height,fov,projection,Double.NaN);}
        public Camera {
            double length=Math.hypot(Math.hypot(dx,dy),dz);
            if(Double.isFinite(length)&&length>0){dx/=length;dy/=length;dz/=length;}
        }
        public boolean valid(){return width>0&&height>0&&Double.isFinite(x)&&Double.isFinite(y)&&Double.isFinite(z)&&Double.isFinite(dx)&&Double.isFinite(dy)&&Double.isFinite(dz)&&(dx!=0||dy!=0||dz!=0)&&Double.isFinite(fov)&&fov>0&&fov<180;}
        public double distance(Camera b){return Math.hypot(Math.hypot(x-b.x,y-b.y),z-b.z);}
        public double angle(Camera b){return Math.toDegrees(Math.acos(Math.clamp(dx*b.dx+dy*b.dy+dz*b.dz,-1,1)));}
        public String trigger(Camera b,LodSettings.SchedulerOptions limits) {
            if(!valid())return null;
            if(b==null)return "Initial";
            if(Double.isFinite(baseFov)&&Double.isFinite(b.baseFov)&&baseFov!=b.baseFov)return "Base FOV";
            if(width!=b.width||height!=b.height||(projection==null)!=(b.projection==null))return "Viewport / projection";
            double distance=distance(b);
            if(distance>0&&distance>=limits.position())return "Position";
            double dot=Math.clamp(dx*b.dx+dy*b.dy+dz*b.dz,-1,1);
            if(dot<1-1e-12 && dot<=Math.cos(Math.toRadians(limits.rotation())))return "Rotation";
            double change=Math.abs(fov-b.fov);
            if(change>0&&change>=Math.abs(b.fov)*limits.fovPercent()/100)return "FOV";
            return null;
        }
    }
    public boolean drawable(TileKey key){return !TileKey.WORLD||drawn.contains(key);}
}
