package dev.faraway.k7q4m9.lod.planning;

import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Owns the accepted camera plan for one world session. */
public final class TileCoordinator implements AutoCloseable {
    public record Request(Set<TileKey> roots, double x, double y, double z, int minY, int maxY,
                          int height, double fov, double pixels, int budget, double radius,
                          LodScatter.Config scatter, ScreenSpaceLod projection, int lower, int upper,double baseFov,int backgroundLower,int backgroundUpper,boolean screenSpace,LodSettings.GenerationPriority order) {
        public Request(Set<TileKey> roots,double x,double y,double z,int minY,int maxY,int height,double fov,double pixels,int budget,double radius,LodScatter.Config scatter,ScreenSpaceLod projection,int lower,int upper,double baseFov,int backgroundLower,int backgroundUpper,boolean screenSpace){this(roots,x,y,z,minY,maxY,height,fov,pixels,budget,radius,scatter,projection,lower,upper,baseFov,backgroundLower,backgroundUpper,screenSpace,LodSettings.GenerationPriority.VIEW_FIRST);}
        public Request(Set<TileKey> roots,double x,double y,double z,int minY,int maxY,int height,double fov,double pixels,int budget,double radius,LodScatter.Config scatter,ScreenSpaceLod projection,int lower,int upper){this(roots,x,y,z,minY,maxY,height,fov,pixels,budget,radius,scatter,projection,lower,upper,fov,14,14,true);}
        public Request { roots = Set.copyOf(roots); }

        private boolean compatible(Request other) {
            return other != null && roots.equals(other.roots)
                && minY == other.minY && maxY == other.maxY && height == other.height
                && fov == other.fov && pixels == other.pixels && budget == other.budget
                && radius == other.radius && scatter.equals(other.scatter)
                && lower == other.lower && upper == other.upper && baseFov==other.baseFov && backgroundLower==other.backgroundLower && backgroundUpper==other.backgroundUpper && screenSpace==other.screenSpace && order==other.order
                && (projection == null) == (other.projection == null);
        }

        private boolean same(Request other) {
            return compatible(other) && x == other.x && y == other.y && z == other.z
                && (projection == null || projection.sameView(other.projection));
        }
    }

    // Bound transient plan sets and queues independently of generated geometry.
    // Reserve at most 1/16 of the configured heap, allowing 1 KiB per plan entry.
    public static int planningTileLimit(long heapBytes) {
        if (heapBytes < 1) throw new IllegalArgumentException("Heap budget must be positive");
        return (int) Math.max(64, Math.min(Integer.MAX_VALUE - 3L, heapBytes / 16 / 1024));
    }

    private final CoveragePlanner coverage = new CoveragePlanner();
    private ScreenSpaceLod projection;
    private java.util.concurrent.ScheduledThreadPoolExecutor executor;
    private record Bundle(Request input,DirectLodPlanner.Plan view,DirectLodPlanner.Plan background,DirectLodPlanner.Plan combined) {}
    private Bundle bundle;
    private double baseFov=Double.NaN;
    public void setBaseFov(double value){baseFov=value;}
    public DirectLodPlanner.Plan acceptedPlan(){return accepted;}
    public DirectLodPlanner.Plan viewPlan(){return bundle==null?null:bundle.view();}
    public DirectLodPlanner.Plan backgroundPlan(){return bundle==null?null:bundle.background();}
    private Future<Bundle> future;
    private Request running;
    private Request acceptedInput;
    private DirectLodPlanner.Plan accepted;
    private long nextStart;
    private boolean closed;

    public void setProjection(ScreenSpaceLod value) {
        projection = value;
    }

    public DirectLodPlanner.Plan update(int x, int y, int z, int minY, int maxY,
                                        int radiusChunks,
                                        int height, double fov, double pixels,
                                        LodSettings.Values settings, LodScatter.Config scatter) {
        if (closed) return null;
        int tileBudget = planningTileLimit(LodSettings.toBytes(
            settings.heapGiB() == 0 ? LodSettings.maxHeapGiB() : settings.heapGiB()));
        var roots = coverage.update((int)Math.floor(x), (int)Math.floor(z), TileKey.WORLD ? 1 : radiusChunks, Math.max(64, tileBudget));
        if (tileBudget < roots.size()) {
            return new DirectLodPlanner.Plan(Set.of(), roots, List.of(), true);
        }
        var request = new Request(roots, x, y, z, minY, maxY, height, fov, pixels,
            tileBudget, radiusChunks * 16.0, scatter, projection,
            settings.lodLowerTolerance(), settings.lodUpperTolerance(),Double.isFinite(baseFov)?baseFov:fov,settings.generation().scheduler().backgroundCoarsen(),settings.generation().scheduler().backgroundRefine(),settings.screenSpaceLod(),settings.generation().priority());
        return update(request, settings.asyncLodPlanning(), settings.lodPlanHz());
    }

    public DirectLodPlanner.Plan update(Request latest, boolean async, double hz) {
        if (closed) return null;
        long now = System.nanoTime();
        if (future != null && (!async || !latest.compatible(running))) {
            future.cancel(true);
            future = null;
            executor.getQueue().clear();
        }
        if (future != null && future.isDone()) {
            try {
                var result=future.get();
                if(latest.same(result.input()))adopt(result);
            } catch (CancellationException ignored) {
                // Cancelled work does not replace the accepted plan.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException failed) {
                throw new IllegalArgumentException("LOD planning failed", failed.getCause());
            } finally {
                future = null;
            }
        }
        boolean hardChange = !latest.compatible(acceptedInput);
        if (future == null && !latest.same(acceptedInput) && (hardChange || now >= nextStart)) {
            Bundle previous=bundle;
            nextStart = now + (long) (1_000_000_000.0 / hz);
            if (async) {
                if (executor == null) {
                    serialExecutor();
                }

                running = latest;
                future = executor.submit(() -> calculate(latest, previous));
            } else {
                adopt(calculate(latest, previous));
            }
        }
        return accepted;
    }

    private synchronized java.util.concurrent.ScheduledThreadPoolExecutor serialExecutor() {
        if(executor==null) {
            executor=new java.util.concurrent.ScheduledThreadPoolExecutor(1,task -> {
                var thread=new Thread(task,"FarAway scheduler");thread.setDaemon(true);return thread;
            });
            executor.setRemoveOnCancelPolicy(true);
        }
        return executor;
    }
    public java.util.concurrent.ScheduledFuture<?> executeSerial(Runnable task,long delayNanos) {
        return serialExecutor().schedule(task,Math.max(0,delayNanos),TimeUnit.NANOSECONDS);
    }
    /** Called only by the scheduler owner; no nested task/future wait on the same executor. */
    public DirectLodPlanner.Plan updateOwned(double x,double y,double z,int minY,int maxY,int radius,int height,double fov,double pixels,LodSettings.Values settings,LodScatter.Config scatter) {
        int budget=planningTileLimit(LodSettings.toBytes(settings.heapGiB()==0?LodSettings.maxHeapGiB():settings.heapGiB()));
        var roots=coverage.update((int)Math.floor(x),(int)Math.floor(z),TileKey.WORLD?1:radius,Math.max(64,budget));
        var request=new Request(roots,x,y,z,minY,maxY,height,fov,pixels,budget,radius*16.0,scatter,projection,settings.lodLowerTolerance(),settings.lodUpperTolerance(),Double.isFinite(baseFov)?baseFov:fov,settings.generation().scheduler().backgroundCoarsen(),settings.generation().scheduler().backgroundRefine(),settings.screenSpaceLod(),settings.generation().priority());
        if(bundle==null||!request.same(bundle.input()))adopt(calculate(request,bundle));return accepted;
    }
    /** Scheduler-owner commit: subsequent hysteresis uses the refinement that actually reached the GPU. */
    public DirectLodPlanner.Plan acceptRefinement(TileKey source,TileKey finer){
        if(bundle!=null)adopt(new Bundle(bundle.input(),bundle.view().acceptRefinement(source,finer),bundle.background().acceptRefinement(source,finer),null));
        return accepted;
    }
    private void adopt(Bundle result){
        if(result.combined()==null)result=new Bundle(result.input(),result.view(),result.background(),combine(result.view(),result.background()));
        bundle=result;accepted=result.combined();acceptedInput=result.input();
    }
    private static DirectLodPlanner.Plan combine(DirectLodPlanner.Plan view,DirectLodPlanner.Plan background){
        var leaves=new java.util.HashSet<>(background.leaves());leaves.addAll(view.leaves());
        var deferred=new java.util.HashSet<>(background.deferred());deferred.addAll(view.deferred());
        var refinements=new java.util.HashMap<>(background.refinements());refinements.putAll(view.refinements());
        var order=new java.util.ArrayList<>(view.nearestFirst());for(var key:background.nearestFirst())if(!view.leaves().contains(key))order.add(key);
        return new DirectLodPlanner.Plan(leaves,deferred,order,view.budgetLimited()||background.budgetLimited(),refinements);
    }
    private static boolean sameBackground(Request a,Request b){
        return b!=null&&a.roots().equals(b.roots())&&a.x()==b.x()&&a.y()==b.y()&&a.z()==b.z()&&a.minY()==b.minY()&&a.maxY()==b.maxY()&&a.height()==b.height()&&a.pixels()==b.pixels()&&a.budget()==b.budget()&&a.radius()==b.radius()&&a.baseFov()==b.baseFov()&&a.scatter().equals(b.scatter())&&a.backgroundLower()==b.backgroundLower()&&a.backgroundUpper()==b.backgroundUpper();
    }
    private static Bundle calculate(Request request,Bundle previous){
        int budget=Math.max(64,request.budget()/2);
        var oldView=previous==null?null:previous.view();var oldBackground=previous==null?null:previous.background();
        DirectLodPlanner.Plan background=request.order()==LodSettings.GenerationPriority.REVERSE?background(request,previous,budget):null;
        var viewPlanner=new DirectLodPlanner(request.scatter());
        if(request.screenSpace())viewPlanner.setProjection(request.projection());
        if(request.projection()!=null)viewPlanner.setCoverage(key->request.projection().intersects(key,request.minY(),request.maxY()));
        viewPlanner.setHistory(oldView==null?Set.of():oldView.leaves(),request.lower(),request.upper());
        var view=viewPlanner.plan(request.roots(),request.x(),request.y(),request.z(),request.minY(),request.maxY(),request.height(),request.screenSpace()?request.fov():request.baseFov(),request.pixels(),budget,request.radius());
        if(background==null)background=background(request,previous,budget);
        return new Bundle(request,view,background,combine(view,background));
    }
    private static DirectLodPlanner.Plan background(Request request,Bundle previous,int budget){
        if(previous!=null&&sameBackground(request,previous.input()))return previous.background();
        var bg=new DirectLodPlanner(request.scatter());bg.setHistory(previous==null?Set.of():previous.background().leaves(),request.backgroundLower(),request.backgroundUpper());
        return bg.plan(request.roots(),request.x(),request.y(),request.z(),request.minY(),request.maxY(),request.height(),request.baseFov(),request.pixels(),budget,request.radius());
    }
    @Override public void close() {
        closed = true;
        if (future != null) future.cancel(true);
        if (executor != null) executor.shutdownNow();
        accepted = null;
    }
}
