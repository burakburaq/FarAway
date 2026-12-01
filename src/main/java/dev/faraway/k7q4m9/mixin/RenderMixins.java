package dev.faraway.k7q4m9.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FogRenderer.class)
abstract class FogRendererMixin {
    // Run after vanilla's final distance assignment, before RETURN callbacks such
    // as Sodium's copy into its independent FogParameters record.
    @Inject(method="setupFog",at=@At(value="FIELD",target="Lnet/minecraft/client/renderer/fog/FogData;renderDistanceEnd:F",opcode=181,shift=At.Shift.AFTER),require=1,allow=1)
    private void farawayPrepareDistanceFog(Camera camera,int renderDistance,DeltaTracker delta,float darken,ClientLevel level,CallbackInfoReturnable<FogData> cir,@Local FogData fog) {
        farawayApplyDistanceFog(fog,camera);
    }
    private static void farawayApplyDistanceFog(FogData fog,Camera camera) {
        if(LodSettings.active() && LodSettings.get().disableDistanceFog()) {
            fog.renderDistanceStart=10_000_000.0f;
            fog.renderDistanceEnd=20_000_000.0f;
            // Atmospheric fog is combined with distance fog in both vanilla and Sodium.
            // Leave water, lava and powdered-snow fog under their own environment rules.
            var type=camera.getFluidInCamera();
            if(type==net.minecraft.world.level.material.FogType.NONE || type==net.minecraft.world.level.material.FogType.ATMOSPHERIC) {
                fog.environmentalStart=10_000_000.0f;
                fog.environmentalEnd=20_000_000.0f;
            }
        }
    }
}

@Mixin(GameRenderer.class)
abstract class ColorByLodHandMixin {
    @Inject(method="renderItemInHand",at=@At("HEAD"),cancellable=true)
    private void farawayHideHand(CallbackInfo ci) { if(LodSettings.active() && (LodSettings.get().colorByLod() || dev.faraway.k7q4m9.client.Freecam.active())) ci.cancel(); }
}

@Mixin(CloudRenderer.class)
abstract class ColorByLodCloudMixin {
    @Inject(method="render(Lnet/minecraft/client/CloudStatus;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",at=@At("HEAD"),cancellable=true)
    private void farawayHideClouds(CallbackInfo ci) { if(LodSettings.active() && LodSettings.get().colorByLod()) ci.cancel(); }
    @Inject(method="renderOit",at=@At("HEAD"),cancellable=true)
    private void farawayHideOitClouds(CallbackInfo ci) { if(LodSettings.active() && LodSettings.get().colorByLod()) ci.cancel(); }
}

/** Times actual backend draw submission for the entire world-render interval. */
@Mixin(targets="com.mojang.renderpearl.backend.opengl.GlRenderPass",remap=false)
abstract class DrawSubmissionTimingMixin {
    @Inject(method={"draw","drawIndexed","multiDraw","multiDrawIndexed","drawIndirect","drawIndexedIndirect"},at=@At("HEAD"))
    private void farawaySubmissionStart(CallbackInfo ci){AdvancedRenderTiming.beginSubmission();}
    @Inject(method={"draw","drawIndexed","multiDraw","multiDrawIndexed","drawIndirect","drawIndexedIndirect"},at=@At("RETURN"))
    private void farawaySubmissionEnd(CallbackInfo ci){AdvancedRenderTiming.endSubmission();}
}

/** Retains the frontend validation and backend draw-state setup for FarAway GPU-counted draws. */
@Mixin(targets="com.mojang.renderpearl.backend.opengl.GlCommandEncoder",remap=false)
abstract class IndirectCountDrawMixin {
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method="executeDrawIndirect",at=@At(value="INVOKE",target="Lorg/lwjgl/opengl/ARBMultiDrawIndirect;glMultiDrawElementsIndirect(IIJII)V"))
    private void faraway$countedDraw(int mode,int type,long offset,int count,int stride,com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original){
        if(!dev.faraway.k7q4m9.render.CommandCompactor.drawElementsCount(mode,type,offset,count,stride))original.call(mode,type,offset,count,stride);
    }
}

/** Also drains cleanup when FarAway is disabled or the client is on a menu screen. */
@Mixin(com.mojang.blaze3d.systems.RenderSystem.class)
abstract class GpuRetirementMixin {
    @Inject(method="executePendingTasks",at=@At("TAIL"))
    private static void faraway$flushRetirements(CallbackInfo ci){dev.faraway.k7q4m9.render.GpuRetirement.flush();}
}
