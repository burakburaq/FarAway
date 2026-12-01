package dev.faraway.k7q4m9.client;

import dev.faraway.k7q4m9.diagnostics.RenderProfile;
import dev.faraway.k7q4m9.lod.cache.LodDiskCache;
import dev.faraway.k7q4m9.lod.cache.WorldCacheIdentity;
import dev.faraway.k7q4m9.lod.mesh.TextureMaterial;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.render.PreviewRenderer;
import dev.faraway.k7q4m9.world.GpuSurfaceSampler;
import dev.faraway.k7q4m9.world.WorldDefinition;
import java.util.Objects;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.level.storage.LevelResource;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;

/** Owns the renderer and its coverage for the current client world. */
final class ClientSession implements AutoCloseable {
    private final PreviewRenderer preview = new PreviewRenderer();
    private ClientLevel level;
    private net.minecraft.server.packs.resources.ResourceManager worldResources;
    private LodDiskCache diskCache;
    private Path cacheSave;
    private final java.util.Map<Path,CompletableFuture<Void>> closingCaches=new java.util.HashMap<>();
    private long worldSession;
    private boolean autoStarted,closed;
    private boolean enabled=LodSettings.active();
    private CompletableFuture<Void> cacheClear;
    private boolean observedGpuSampling=LodSettings.get().gpuSurfaceSampling();
    private boolean observedGpuUnavailable;
    private int observedBlendMaxLod=LodSettings.get().biomeBlendMaxLod();
    private int observedPlaneThreshold=LodSettings.get().planeThreshold();

    PreviewRenderer renderer() {
        return preview;
    }

    void setEnabled(boolean value) {
        if(closed || enabled==value)return;
        enabled=value;
        if(!value) {
            worldSession++;worldResources=null;level=null;autoStarted=false;
            CompressionTest.cancel();Freecam.disable();
            preview.close();
            if(diskCache!=null)diskCache.suspend();
            closeDiskCache();GpuSurfaceSampler.close();
            RenderProfile.INSTANCE.reset();
        } else {
            changeLevel(Minecraft.getInstance().level);
            autoStarted=false;
        }
    }

    void register(Consumer<Minecraft> onLevelChanged) {
        preview.register();
        ResourceLoader.get(PackType.CLIENT_RESOURCES).registerReloadListener(
            Identifier.parse("faraway:render_revision"),
            (ResourceManagerReloadListener) resources -> {
                if(!LodSettings.active())return;
                var client=Minecraft.getInstance();
                client.execute(() -> reloadTextures(client));
            });
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((client,next) -> {
            if(!closed && LodSettings.active() && changeLevel(next)) onLevelChanged.accept(client);
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if(closed) return;
            if(enabled!=LodSettings.active())setEnabled(LodSettings.active());
            if(!enabled)return;
            // Returning to the title screen can clear client.level without firing the level-change event.
            if(changeLevel(client.level)) onLevelChanged.accept(client);
            tick(client);
        });
    }

    private boolean changeLevel(ClientLevel next) {
        if(next==level) return false;
        level=next;
        worldResources=null;
        worldSession++;
        if(next==null) {
            closeDiskCache();
            RenderProfile.INSTANCE.reset();
        }
        Freecam.disable();
        clearTiles();
        TextureMaterial.beginWorld(next!=null && net.minecraft.world.level.Level.NETHER.equals(next.dimension()));
        return true;
    }

    void clearTiles() {
        CompressionTest.cancel();
        preview.reset();
        autoStarted=false;
    }

    CompletableFuture<Void> clearTilesAndMetrics() {
        clearTiles();
        RenderProfile.INSTANCE.reset();
        return diskCache==null?CompletableFuture.completedFuture(null):diskCache.resetMetrics();
    }

    private LodDiskCache localCache(Minecraft client) {
        var server=client.getSingleplayerServer();
        if(!enabled || server==null || client.level==null)return null;
        var save=server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        if(!save.equals(cacheSave)) {
            closeDiskCache();
            cacheSave=save;
            var previous=closingCaches.getOrDefault(save,CompletableFuture.completedFuture(null));
            closingCaches.values().removeIf(CompletableFuture::isDone);
            diskCache=new LodDiskCache(save,LodSettings::diskCache,previous);
        }
        return diskCache;
    }

    private void closeDiskCache() {
        if(diskCache!=null) {
            diskCache.close();
            closingCaches.put(cacheSave,diskCache.stopped());
        }
        diskCache=null;
        cacheSave=null;
    }

    boolean clearingDiskCache() { return cacheClear!=null && !cacheClear.isDone(); }

    CompletableFuture<Void> clearDiskCache(Minecraft client) {
        if(clearingDiskCache())return cacheClear;
        var cache=localCache(client);
        if(cache==null)return CompletableFuture.failedFuture(new IllegalStateException("A local world is required"));
        var testStopped=CompressionTest.stopForCacheClear();
        cacheClear=cache.clear(testStopped);
        clearTiles();
        return cacheClear;
    }

    LodDiskCache.HudStats diskCacheHudStats() { return diskCache==null?null:diskCache.hudStats(); }

    String diskCacheStatus() {
        if(diskCache==null)return "";
        var s=diskCache.stats();
        var reads=diskCache.readStats();
        return " diskCache="+s.physicalBytes()+"/"+(s.limitBytes()==Long.MAX_VALUE?"unlimited":s.limitBytes())
            +" bytes, pages="+s.pages()+" freePages="+s.freePages()+" pageSize="+s.pageSize()
            +" tiles="+s.tiles()+" byLod="+java.util.Arrays.toString(s.byLod())
            +" walBytes="+s.walBytes()+" diskFree="+s.diskFree()+" hits="+s.hits()+" misses="+s.misses()
            +" lastCleanupEpoch="+s.lastCleanupEpochSeconds()+" lastEvicted="+s.lastEvicted()
            +" lastFreedPages="+s.lastFreedPages()+" lastCleanupMs="+s.lastCleanupMs()
            +String.format(java.util.Locale.ROOT," readQueue=%.1f/%.0fMiB readWait=%.2fms SQLite/batch=%.2fms decode/tile=%.2fms rebuild/tile=%.2fms upload/tile=%.2fms",
                reads.queueBytes()/1048576.0,reads.budgetBytes()/1048576.0,reads.queueMs(),reads.queryBatchMs(),reads.decodeMs(),reads.rebuildMs(),reads.uploadMs());
    }

    private void reloadTextures(Minecraft client) {
        if(closed || !enabled || !LodSettings.active()) return;
        boolean resume=preview.isStreaming();
        int radius=preview.metrics().radiusChunks();
        clearTiles();
        TextureMaterial.resetModels();
        if(resume && client.level!=null) {
            autoStarted=true;
            startCoverage(client,radius);
        }
    }

    private void tick(Minecraft client) {
        var server=client.getSingleplayerServer();
        if(worldResources!=null && server!=null && worldResources!=server.getResourceManager()) {
            worldResources=null;
            clearTiles();
        }
        if(CompressionTest.camera()!=null || clearingDiskCache())return;
        var settings=LodSettings.get();
        if(observedBlendMaxLod!=settings.biomeBlendMaxLod()) {
            observedBlendMaxLod=settings.biomeBlendMaxLod();
            preview.close();
            autoStarted=false;
        }
        if(observedPlaneThreshold!=settings.planeThreshold()) {
            observedPlaneThreshold=settings.planeThreshold();
            preview.setPlaneThreshold(observedPlaneThreshold);
        }
        boolean gpuUnavailable=GpuSurfaceSampler.unavailable();
        if(observedGpuSampling!=settings.gpuSurfaceSampling() || gpuUnavailable!=observedGpuUnavailable) {
            observedGpuUnavailable=gpuUnavailable;
            observedGpuSampling=settings.gpuSurfaceSampling();
            preview.close();
            autoStarted=false;
        }
        if((settings.enabled() || settings.renderTiles() || settings.planTiles()) && !Boolean.getBoolean("faraway.streamingSmoke")
            && level!=null && client.player!=null && client.getSingleplayerServer()!=null && !autoStarted) {
            autoStarted=true;
            FarAwayClient.LOGGER.info("Automatically starting FarAway world coverage for session {}",worldSession);
            startCoverage(client,settings.renderDistance());
        }
    }

    void startCoverage(Minecraft client,int radius) {
        if(closed || !enabled || !LodSettings.active() || clearingDiskCache()) return;
        if(TileKey.WORLD && preview.isStreaming()) {
            preview.setRadius(radius);
            FarAwayClient.LOGGER.info("FarAway draw radius changed to {} chunks; resident LODs retained",radius);
            return;
        }
        var server=client.getSingleplayerServer();
        var activeLevel=client.level;
        if(server==null || activeLevel==null) return;
        var dimension=activeLevel.dimension();
        long token=preview.reset(), expectedSession=worldSession;
        server.submit(() -> WorldDefinition.capture(Objects.requireNonNull(server.getLevel(dimension))))
            .whenComplete((world,failure) -> client.execute(() -> {
                if(closed || !enabled || !LodSettings.active() || client.level!=activeLevel || worldSession!=expectedSession || preview.epoch()!=token) return;
                if(failure!=null) { FarAwayClient.LOGGER.error("Terrain start rejected",failure); return; }
                var cache=localCache(client);
                var clientResources=client.getResourceManager();
                var serverResources=server.getResourceManager();
                worldResources=serverResources;
                var identity=world.mode()==WorldDefinition.Mode.LOADED_CHUNKS
                    ?CompletableFuture.<String>completedFuture(null)
                    :CompletableFuture.supplyAsync(() -> {
                        try { return WorldCacheIdentity.compute(world,serverResources,clientResources); }
                        catch(Exception error) {
                            FarAwayClient.LOGGER.warn("Disk cache unavailable for this world session",error);
                            return null;
                        }
                    });
                preview.startStreaming(world,radius,cache,identity);
                FarAwayClient.LOGGER.info("Streaming started: radius={} dimension={} generator={} biomeSource={} sampler={} fingerprint={}",
                    preview.metrics().radiusChunks(),dimension.identifier(),world.generator().getClass().getName(),world.generator().getBiomeSource().getClass().getName(),
                    world.mode(),world.fingerprint());
            }));
    }

    @Override public void close() {
        CompressionTest.cancel();
        closed=true;
        level=null;
        try { preview.close(); }
        finally {
            closeDiskCache();
            try {
                CompletableFuture.allOf(closingCaches.values().toArray(CompletableFuture[]::new))
                    .get(2,java.util.concurrent.TimeUnit.SECONDS);
            } catch(InterruptedException stop) { Thread.currentThread().interrupt(); }
            catch(java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                FarAwayClient.LOGGER.warn("FarAway disk cache did not close within the shutdown budget",failure);
            }
            GpuSurfaceSampler.close();
        }
    }
}
