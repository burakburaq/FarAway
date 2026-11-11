package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.faraway.k7q4m9.client.ClientOptionLocks.Mipmap;
import dev.faraway.k7q4m9.client.FarAwayClient;
import dev.faraway.k7q4m9.client.LodSettings.MipmapMode;
import dev.faraway.k7q4m9.client.LodSettings;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;

/** A separate block atlas is needed only while the shared one has too few levels. */
public final class MipmappedBlockAtlas implements AutoCloseable {
    public static final Identifier LOCATION=Identifier.fromNamespaceAndPath("faraway","textures/atlas/lod_blocks.png");

    private GpuTextureView sourceView;
    private TextureAtlas atlas;
    private CompletableFuture<SpriteLoader.Preparations> pending;

    void update() {
        var settings=LodSettings.get();
        if(Mipmap.effectiveMode(settings)!=MipmapMode.LOD_ONLY || !settings.renderTiles()) {
            close();
            return;
        }
        var client=Minecraft.getInstance();
        var shared=(TextureAtlas)client.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
        var view=shared.getTextureView();
        if(view.mipLevels()>Mipmap.LEVEL) {
            close();
            return;
        }
        if(view!=sourceView) {
            close();
            sourceView=view;
            // Use the vanilla source definitions so pack overrides, palette
            // permutations, model sprites and animated water remain available.
            pending=new SpriteLoader(LOCATION,shared.maxSupportedTextureSize())
                .loadAndStitch(client.getResourceManager(),AtlasIds.BLOCKS,Mipmap.LEVEL,
                    Util.backgroundExecutor().forName("FarAway LOD textures"),Set.of())
                .thenCompose(prepared -> prepared.readyForUpload().handle((ignored,failure) -> {
                    if(failure!=null) {
                        dispose(prepared);
                        throw new java.util.concurrent.CompletionException(failure);
                    }
                    return prepared;
                }));
        }
        if(pending==null || !pending.isDone()) return;
        try {
            var prepared=pending.join();
            if(prepared.mipLevel()!=Mipmap.LEVEL) {
                dispose(prepared);
                throw new IllegalStateException("LOD block atlas has only "+prepared.mipLevel()+" mip levels");
            }
            var replacement=new TextureAtlas(LOCATION);
            try {
                replacement.upload(prepared);
            } catch(RuntimeException | Error failure) {
                replacement.close();
                dispose(prepared);
                throw failure;
            }
            atlas=replacement;
        } catch(RuntimeException failure) {
            FarAwayClient.LOGGER.error("FarAway could not build its mipmap atlas; using the shared block atlas",failure);
        } finally {
            pending=null;
        }
    }

    TextureAtlas select(TextureAtlas shared) {
        return atlas!=null && shared.getTextureView()==sourceView && Mipmap.effectiveMode(LodSettings.get())==MipmapMode.LOD_ONLY
            ?atlas:shared;
    }

    void tick() {
        if(atlas!=null && Mipmap.effectiveMode(LodSettings.get())==MipmapMode.LOD_ONLY) atlas.tick();
    }

    @Override public void close() {
        if(pending!=null) {
            pending.thenAccept(MipmappedBlockAtlas::dispose);
            pending=null;
        }
        if(atlas!=null) {
            var retired=atlas;
            atlas=null;
            RenderSystem.queueFencedTask(retired::close);
        }
        sourceView=null;
    }

    private static void dispose(SpriteLoader.Preparations prepared) {
        prepared.regions().values().forEach(TextureAtlasSprite::close);
    }

    /** Render-thread-owned samplers; never mutate Minecraft's atlas or lightmap sampler. */
    static final class BlockTextureFiltering implements AutoCloseable {
        private record Key(int maxMip,int anisotropy) {}
        private final Map<Key,GpuSampler> samplers=new HashMap<>();
        private Key logged;

        GpuSampler sampler(TextureAtlas atlas) {
            var device=RenderSystem.getDevice();
            var settings=LodSettings.get();
            int requested=settings.anisotropicFiltering();
            int supported=Math.max(1,device.getDeviceInfo().limits().maxAnisotropy());
            int anisotropy=Integer.highestOneBit(Math.min(requested,supported));
            int desiredMip=Mipmap.effectiveMode(settings)==MipmapMode.OFF?Minecraft.getInstance().options.mipmapLevels().get():Mipmap.LEVEL;
            int maxMip=Math.min(atlas.getTextureView().mipLevels()-1,desiredMip);
            var key=new Key(maxMip,anisotropy);
            var sampler=samplers.get(key);
            if(sampler==null) {
                try {
                    // Linear minification blends within/between mips; magnification stays pixel-sharp.
                    sampler=device.createSampler(AddressMode.CLAMP_TO_EDGE,AddressMode.CLAMP_TO_EDGE,
                        FilterMode.LINEAR,FilterMode.NEAREST,anisotropy,OptionalDouble.of(maxMip));
                } catch(RuntimeException failure) {
                    if(anisotropy==1)throw failure;
                    FarAwayClient.LOGGER.warn("FarAway anisotropic filtering unavailable at {}x; retaining mipmaps without anisotropy",anisotropy,failure);
                    var fallback=new Key(maxMip,1);
                    sampler=samplers.get(fallback);
                    if(sampler==null) {
                        sampler=device.createSampler(AddressMode.CLAMP_TO_EDGE,AddressMode.CLAMP_TO_EDGE,
                            FilterMode.LINEAR,FilterMode.NEAREST,1,OptionalDouble.of(maxMip));
                        samplers.put(fallback,sampler);
                    }
                }
                samplers.put(key,sampler);
            }
            if(!key.equals(logged)) {
                logged=key;
                FarAwayClient.LOGGER.info("FarAway block/water filtering maxMip={} availableMips={} anisotropy={}x requested={}x supported={}x{}",
                    maxMip,atlas.getTextureView().mipLevels(),sampler.getMaxAnisotropy(),requested,supported,
                    maxMip==0?" (Minecraft mipmaps are disabled or atlas has no lower mips)":"");
            }
            return sampler;
        }

        @Override public void close() {
            var retired=new HashSet<>(samplers.values());samplers.clear();logged=null;
            // Old draws may still reference a sampler when settings, world or resources change.
            if(!retired.isEmpty())RenderSystem.queueFencedTask(()->retired.forEach(GpuSampler::close));
        }
    }

    /** Applied only to fresh sprites that are about to be stitched into a forced atlas. */
    public interface MipmapSpriteContents {
        boolean faraway$alignFramesForMipmaps(int level);
    }
}
