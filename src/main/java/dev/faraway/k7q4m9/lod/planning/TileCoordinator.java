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
                          LodScatter.Config scatter, ScreenSpaceLod projection, int lower, int upper) {
        public Request { roots = Set.copyOf(roots); }

        private boolean compatible(Request other) {
            return other != null && roots.equals(other.roots)
                && minY == other.minY && maxY == other.maxY && height == other.height
                && fov == other.fov && pixels == other.pixels && budget == other.budget
                && radius == other.radius && scatter.equals(other.scatter)
                && lower == other.lower && upper == other.upper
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
    private Future<DirectLodPlanner.Plan> future;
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
            settings.lodLowerTolerance(), settings.lodUpperTolerance());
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
                accepted = future.get();
                acceptedInput = running;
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
            Set<TileKey> previous = accepted == null ? Set.of() : accepted.leaves();
            nextStart = now + (long) (1_000_000_000.0 / hz);
            if (async) {
                if (executor == null) {
                    serialExecutor();
                }

                running = latest;
                future = executor.submit(() -> calculate(latest, previous));
            } else {
                accepted = calculate(latest, previous);
                acceptedInput = latest;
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
        var request=new Request(roots,x,y,z,minY,maxY,height,fov,pixels,budget,radius*16.0,scatter,projection,settings.lodLowerTolerance(),settings.lodUpperTolerance());
        accepted=calculate(request,accepted==null?Set.of():accepted.leaves());acceptedInput=request;return accepted;
    }
    /** Scheduler-owner commit: subsequent hysteresis uses the refinement that actually reached the GPU. */
    public DirectLodPlanner.Plan acceptRefinement(TileKey source,TileKey finer){
        if(accepted!=null)accepted=accepted.acceptRefinement(source,finer);
        return accepted;
    }
    private static DirectLodPlanner.Plan calculate(Request request, Set<TileKey> previous) {
        var planner = new DirectLodPlanner(request.scatter());
        planner.setProjection(request.projection());
        planner.setHistory(previous, request.lower(), request.upper());
        return planner.plan(request.roots(), request.x(), request.y(), request.z(),
            request.minY(), request.maxY(), request.height(), request.fov(),
            request.pixels(), request.budget(), request.radius());
    }

    @Override public void close() {
        closed = true;
        if (future != null) future.cancel(true);
        if (executor != null) executor.shutdownNow();
        accepted = null;
    }
}
