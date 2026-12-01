package dev.faraway.k7q4m9.client;

import dev.faraway.k7q4m9.client.LodSettings.MipmapMode;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import com.mojang.renderpearl.api.textures.FilterMode;

/** Effective client values kept separate from the player's serialized preferences. */
public final class ClientOptionLocks {
    public static final int SODIUM_THREADS=0;
    public static final boolean BLOCK_FACE_CULLING=true, ENTITY_CULLING=true;
    public static final FilterMode TEXEL_INTERPOLATION=FilterMode.NEAREST;
    private static final int CLOUD_DISTANCE=32, VANILLA_BIOME_BLEND=0;
    private static final CloudStatus CLOUDS=CloudStatus.FANCY;
    private static final boolean SMOOTH_LIGHTING=true;
    private static final double CHUNK_FADE_SECONDS=0.0;
    private static final ThreadLocal<Boolean> OPTIONS_IO=new ThreadLocal<>();
    private static volatile Map<OptionInstance<?>,Object> vanilla=Map.of();
    private static volatile OptionInstance<Integer> mipmapOption;
    private static volatile OptionInstance<Integer> renderDistanceOption,simulationDistanceOption;

    private ClientOptionLocks() {}

    public static void bind(Options options) {
        var values=new IdentityHashMap<OptionInstance<?>,Object>();
        renderDistanceOption=options.renderDistance();
        simulationDistanceOption=options.simulationDistance();
        values.put(options.cloudStatus(),CLOUDS);
        values.put(options.cloudRange(),CLOUD_DISTANCE);
        values.put(options.biomeBlendRadius(),VANILLA_BIOME_BLEND);
        values.put(options.ambientOcclusion(),SMOOTH_LIGHTING);
        values.put(options.chunkSectionFadeInTime(),CHUNK_FADE_SECONDS);
        mipmapOption=options.mipmapLevels();
        vanilla=values;
    }

    public static boolean enabled() { return LodSettings.active() && LodSettings.get().lockedOptions(); }

    public static boolean hiding() {
        var settings=LodSettings.get();
        return settings.masterEnabled() && settings.lockedOptions() && settings.hideLockedOptions();
    }

    public static void settingsApplied(LodSettings.Values previous) {
        var current=LodSettings.get();
        var old=previous.generation();
        var next=current.generation();
        boolean renderChanged=old.vanillaRenderDistance()!=next.vanillaRenderDistance();
        boolean simulationChanged=old.vanillaSimulationDistance()!=next.vanillaSimulationDistance();
        boolean lockChanged=(previous.masterEnabled()&&previous.lockedOptions())!=(current.masterEnabled()&&current.lockedOptions());
        if(!renderChanged && !simulationChanged && !lockChanged)return;
        var client=Minecraft.getInstance();
        if(current.masterEnabled() && !current.lockedOptions() && (renderChanged || simulationChanged)) {
            if(renderChanged)client.options.renderDistance().set(next.vanillaRenderDistance());
            if(simulationChanged)client.options.simulationDistance().set(next.vanillaSimulationDistance());
            client.options.save();
        }
        client.options.broadcastOptions();
        if(lockChanged || renderChanged) {
            client.levelExtractor.resetSampler();
            if(client.level!=null)client.levelExtractor.allChanged();
        }
    }

    public static Object vanillaValue(Object option) {
        if(!LodSettings.active() || OPTIONS_IO.get()!=null)return null;
        if(enabled()) {
            var generation=LodSettings.get().generation();
            if(option==renderDistanceOption)return generation.vanillaRenderDistance();
            if(option==simulationDistanceOption)return generation.vanillaSimulationDistance();
            var value=vanilla.get(option);
            if(value!=null)return value;
        }
        return option==mipmapOption && Mipmap.global()?Mipmap.LEVEL:null;
    }

    public static Object sodiumValue(Identifier option) {
        if(!option.getNamespace().equals("sodium") || !enabled()) return null;
        return switch(option.getPath()) {
            case "general.simulation_distance" -> LodSettings.get().generation().vanillaSimulationDistance();
            case "general.render_distance" -> LodSettings.get().generation().vanillaRenderDistance();
            case "quality.clouds" -> CLOUDS;
            case "quality.render_cloud_distance" -> CLOUD_DISTANCE;
            case "quality.biome_blend" -> VANILLA_BIOME_BLEND;
            case "quality.ao" -> SMOOTH_LIGHTING;
            case "quality.fade_time" -> 0;
            case "quality.mipmap_levels" -> Mipmap.global()?Mipmap.LEVEL:null;
            case "performance.chunk_update_threads" -> SODIUM_THREADS;
            case "performance.use_block_face_culling" -> BLOCK_FACE_CULLING;
            case "performance.use_entity_culling" -> ENTITY_CULLING;
            case "quality.pixel_filtering_mode" -> TEXEL_INTERPOLATION;
            default -> null;
        };
    }

    public static void withStoredPreferences(Runnable action) {
        if(OPTIONS_IO.get()!=null) {
            action.run();
            return;
        }
        OPTIONS_IO.set(true);
        try { action.run(); }
        finally { OPTIONS_IO.remove(); }
    }

    public interface SodiumOptionIdentity {
        Identifier faraway$optionId();
    }

    /** Coordinates the optional global mipmap override with atlas reloads. */
    public static final class Mipmap {
        public static final int LEVEL=4;
        private static volatile boolean resizedGlobalSprites;

        private Mipmap() {}

        public static MipmapMode effectiveMode(LodSettings.Values settings) {
            if(!settings.masterEnabled())return MipmapMode.OFF;
            var requested=settings.mipmapMode();
            return requested==MipmapMode.GLOBAL && !settings.lockedOptions()?MipmapMode.LOD_ONLY:requested;
        }

        public static boolean global() { return effectiveMode(LodSettings.get())==MipmapMode.GLOBAL; }
        public static int effective(int requested) { return global()?LEVEL:requested; }

        public static void recordGlobalSpriteResize(boolean resized) { resizedGlobalSprites=resized; }

        public static void settingsApplied(LodSettings.Values previous) {
            if((effectiveMode(previous)==MipmapMode.GLOBAL)==global()) return;
            var client=Minecraft.getInstance();
            int mip=client.options.mipmapLevels().get();
            var atlas=(TextureAtlas)client.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
            client.updateMaxMipLevel(mip);
            if(atlas.getTextureView().mipLevels()!=mip+1 || !global() && resizedGlobalSprites) {
                client.delayTextureReload().exceptionally(failure -> {
                    FarAwayClient.LOGGER.error("FarAway mipmap atlas reload failed",failure);
                    return null;
                });
            }
        }
    }
}
