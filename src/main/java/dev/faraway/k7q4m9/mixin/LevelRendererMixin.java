package dev.faraway.k7q4m9.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import dev.faraway.k7q4m9.client.ClientOptionLocks;
import dev.faraway.k7q4m9.client.FarAwayClient;
import dev.faraway.k7q4m9.render.VanillaCoverage;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

/** Native 26.3 backend. Iris integration remains a separate adapter milestone. */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin implements VanillaCoverage.VanillaSections {
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;
    @Shadow private SectionRenderDispatcher sectionRenderDispatcher;

    @Override
    public void faraway$collectDrawableSections(LongOpenHashSet sections) {
        var dispatcher=sectionRenderDispatcher;
        if(dispatcher==null || visibleSections.isEmpty())return;
        var layers=ChunkSectionLayer.values();
        dispatcher.lock();
        try {
            for(var section:visibleSections) {
                var mesh=section.getSectionMesh();
                if(!mesh.hasRenderableLayers())continue;
                for(var layer:layers) {
                    var draw=mesh.getSectionDraw(layer);
                    if(draw==null)continue;
                    var slice=dispatcher.getRenderSectionSlice(mesh,layer);
                    if(slice!=null && (!draw.hasCustomIndexBuffer() || slice.indexBuffer()!=null)) {
                        sections.add(section.getSectionNode());
                        break;
                    }
                }
            }
        } finally { dispatcher.unlock(); }
    }

    @Inject(method="render",at=@At("HEAD"))
    private void farawayPrepare(CallbackInfo ci) {
        if(!dev.faraway.k7q4m9.client.LodSettings.active())return;
        var options=dev.faraway.k7q4m9.client.LodSettings.get().generation().diagnostics();dev.faraway.k7q4m9.diagnostics.Diagnostics.configure(options.enabled(),options.hz());
        dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.begin(dev.faraway.k7q4m9.client.LodSettings.get().advancedHud());
        dev.faraway.k7q4m9.diagnostics.RenderProfile.INSTANCE.begin();
        FarAwayClient.prepareFrame();
    }
    @Inject(method="render",at=@At("RETURN"))
    private void farawayProfileEnd(CallbackInfo ci) { if(!dev.faraway.k7q4m9.client.LodSettings.active())return; FarAwayClient.afterMain(); FarAwayClient.renderPreviewOverlay(net.minecraft.client.Minecraft.getInstance().gameRenderer.mainRenderTarget(),levelRenderState.cameraRenderState); dev.faraway.k7q4m9.diagnostics.RenderProfile.INSTANCE.end(); dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.end(); }

    @ModifyVariable(method="render",at=@At("HEAD"),argsOnly=true)
    private org.joml.Vector4f farawayWhiteBackground(org.joml.Vector4f color) {
        return (dev.faraway.k7q4m9.client.LodSettings.active() && dev.faraway.k7q4m9.client.LodSettings.get().colorByLod())?new org.joml.Vector4f(1,1,1,1):color;
    }
    @Inject(method="addSkyPass",at=@At("HEAD"),cancellable=true)
    private void farawayHideSky(com.mojang.blaze3d.framegraph.FrameGraphBuilder frame,CameraRenderState camera,
                                com.mojang.renderpearl.api.buffers.GpuBufferSlice fog,CallbackInfo ci) {
        if((dev.faraway.k7q4m9.client.LodSettings.active() && dev.faraway.k7q4m9.client.LodSettings.get().colorByLod())) ci.cancel();
    }

    @Inject(method="executeSolid",at=@At("TAIL"))
    private void farawayOpaque(ChunkSectionsToRender sections,FeatureRenderDispatcher.PreparedFrame features,
                               RenderPass pass,CallbackInfo ci) {
        if(!dev.faraway.k7q4m9.client.LodSettings.hiZActive())FarAwayClient.renderOpaque(pass,levelRenderState.cameraRenderState);
    }
    @org.spongepowered.asm.mixin.gen.Invoker("executeClassicTransparency")
    protected abstract void farawayTransparency(ChunkSectionsToRender sections,FeatureRenderDispatcher.PreparedFrame features,RenderPass pass);

    // With Hi-Z, keep transparent geometry after both the occluder pass and the final LOD pass.
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method="lambda$addMainPass$0",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/LevelRenderer;executeClassicTransparency(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;)V"))
    private void farawayDeferTransparency(LevelRenderer owner,ChunkSectionsToRender sections,FeatureRenderDispatcher.PreparedFrame features,RenderPass pass,com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
        if(!dev.faraway.k7q4m9.client.LodSettings.hiZActive())original.call(owner,sections,features,pass);
    }
    @Inject(method="lambda$addMainPass$0",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/commands/RenderPass;close()V",ordinal=0,shift=At.Shift.AFTER))
    private void farawayHiZ(com.mojang.renderpearl.api.buffers.GpuBufferSlice fog,boolean oit,ChunkSectionsToRender sections,FeatureRenderDispatcher.PreparedFrame features,boolean blockOutline,boolean outline,CallbackInfo ci,@com.llamalad7.mixinextras.sugar.Local com.mojang.blaze3d.pipeline.RenderTarget target) {
        FarAwayClient.renderDeferred(target,levelRenderState.cameraRenderState);
        if(!oit&&dev.faraway.k7q4m9.client.LodSettings.hiZActive()) {
            var encoder=com.mojang.blaze3d.systems.RenderSystem.getDevice().createCommandEncoder();
            try(var pass=encoder.createRenderPass(()->"FarAway post-Hi-Z transparency",target.getColorTextureView(),java.util.Optional.empty(),target.getDepthTextureView(),java.util.OptionalDouble.empty())) {
                com.mojang.blaze3d.systems.RenderSystem.bindDefaultUniforms(pass);farawayTransparency(sections,features,pass);
            }
            encoder.submit();
        }
    }

    @ModifyArgs(method="lambda$addMainPass$0",at=@At(value="INVOKE",
        target="Lcom/mojang/renderpearl/api/device/GpuDevice;createSampler(Lcom/mojang/renderpearl/api/textures/AddressMode;Lcom/mojang/renderpearl/api/textures/AddressMode;Lcom/mojang/renderpearl/api/textures/FilterMode;Lcom/mojang/renderpearl/api/textures/FilterMode;ILjava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/textures/GpuSampler;"))
    private void faraway$useNearestTexels(Args args) {
        if(!ClientOptionLocks.enabled()) return;
        args.set(2,ClientOptionLocks.TEXEL_INTERPOLATION);
        args.set(3,ClientOptionLocks.TEXEL_INTERPOLATION);
    }
}
