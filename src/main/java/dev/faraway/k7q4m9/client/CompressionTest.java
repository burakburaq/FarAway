package dev.faraway.k7q4m9.client;

import dev.faraway.k7q4m9.lod.cache.CompressionBenchmark;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings;
import dev.faraway.k7q4m9.lod.generation.TileScheduler.CompressionScene;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

/** Owns the input lock for a compression benchmark in the current local world. */
public final class CompressionTest {
    public record CameraPose(Vec3 position,float yaw,float pitch) {}
    private static volatile Run active;

    private CompressionTest() {}

    public static CameraPose camera() {
        var run=active;
        return run==null || run.cancelled?null:run.camera;
    }

    static int start(Minecraft client,ClientSession session,boolean writeOnly,Consumer<Component> feedback,Consumer<String> error) {
        if(!LodSettings.active()){error.accept("FarAway is disabled.");return 0;}
        if(session.clearingDiskCache()) { error.accept("FarAway is clearing the disk cache.");return 0; }
        if(active!=null) { error.accept("A compression test is already running.");return 0; }
        var server=client.getSingleplayerServer();
        if(server==null || client.player==null || client.level==null) {
            error.accept("The compression test requires an open local world.");
            return 0;
        }
        var config=LodSettings.diskCache();
        List<DiskCacheSettings.Profile> profiles;
        try { profiles=CompressionBenchmark.parseProfiles(config.compressionTestProfiles()); }
        catch(IllegalArgumentException invalid) { error.accept(invalid.getMessage());return 0; }
        var scene=session.renderer().compressionScene();
        if(scene==null) { error.accept("FarAway has no planned tiles in the current view to test.");return 0; }
        var camera=client.gameRenderer.mainCamera();
        var run=new Run(new CameraPose(camera.position(),camera.yRot(),camera.xRot()));
        active=run;
        try {
            Path save=server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            run.thread=new Thread(() -> execute(run,client,save,scene,profiles,config.workers(),writeOnly,feedback,error),
                "FarAway compression test");
            run.thread.setDaemon(true);
            run.thread.setPriority(Thread.NORM_PRIORITY-1);
            run.thread.start();
        } catch(RuntimeException failure) {
            unlock(run);
            error.accept("Could not start the compression test: "+failure.getMessage());
            return 0;
        }
        return 1;
    }

    private static void execute(Run run,Minecraft client,Path save,CompressionScene scene,List<DiskCacheSettings.Profile> profiles,
                                DiskCacheSettings.Workers workers,boolean writeOnly,Consumer<Component> feedback,Consumer<String> error) {
        long start=System.nanoTime();
        Path directory=null;
        try {
            var temporary=Files.createDirectories(save.resolve("faraway-cache").resolve("temp"));
            directory=Files.createTempDirectory(temporary,"compression-");
            var report=CompressionBenchmark.run(directory,scene,profiles,workers,writeOnly,() -> run.cancelled,
                message -> client.execute(() -> { if(active==run && !run.cancelled)feedback.accept(message); }));
            double seconds=(System.nanoTime()-start)/1e9;
            FarAwayClient.LOGGER.info("Compression test files kept in {}",report.directory());
            client.execute(() -> {
                if(!unlock(run) || run.cancelled)return;
                feedback.accept(Component.literal(String.format(Locale.ROOT,
                    "Compression test finished for %d tiles in %.0fs.",report.tiles(),seconds)).withStyle(ChatFormatting.DARK_GREEN));
            });
        } catch(CancellationException | InterruptedException cancelled) {
            client.execute(() -> {
                if(unlock(run) && !run.cancelled)feedback.accept(Component.literal("Compression test cancelled."));
            });
        } catch(Exception | LinkageError failure) {
            Path partial=directory;
            if(!run.cancelled)FarAwayClient.LOGGER.warn("Compression test failed",failure);
            client.execute(() -> {
                if(!unlock(run) || run.cancelled)return;
                error.accept("Compression test failed: "+failure.getMessage());
                if(partial!=null)feedback.accept(Component.literal("Files kept in "+partial));
            });
        } finally {
            run.stopped.complete(null);
            client.execute(() -> unlock(run));
        }
    }

    private static boolean unlock(Run run) {
        if(active!=run)return false;
        active=null;
        if(!run.cancelled)Freecam.resetFrameClock();
        return true;
    }

    static boolean cancel() {
        var run=active;
        if(run==null || run.cancelled)return false;
        run.cancelled=true;
        if(run.thread!=null)run.thread.interrupt();
        Freecam.resetFrameClock();
        return true;
    }

    static java.util.concurrent.CompletableFuture<Void> stopForCacheClear() {
        var run=active;
        if(run==null)return java.util.concurrent.CompletableFuture.completedFuture(null);
        cancel();
        return run.stopped;
    }

    private static final class Run {
        final java.util.concurrent.CompletableFuture<Void> stopped=new java.util.concurrent.CompletableFuture<>();
        final CameraPose camera;
        volatile boolean cancelled;
        Thread thread;
        Run(CameraPose camera) { this.camera=camera; }
    }
}
