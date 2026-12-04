package dev.faraway.k7q4m9.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming;
import dev.faraway.k7q4m9.render.AtmosphericFogAccess;
import dev.faraway.k7q4m9.render.FogShaderSource;
import java.nio.ByteBuffer;
import org.joml.Vector4f;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import net.minecraft.client.renderer.fog.environment.FogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FogData.class)
abstract class FogDataMixin implements AtmosphericFogAccess {
    @org.spongepowered.asm.mixin.Unique private boolean faraway$atmospheric=true;

    @Override public boolean faraway$isAtmospheric(){return faraway$atmospheric;}
    @Override public void faraway$setAtmospheric(boolean atmospheric){faraway$atmospheric=atmospheric;}
}

@Mixin(FogRenderer.class)
abstract class FogRendererMixin {
    private static final float DISABLED_START=1_000_000_000f,DISABLED_END=2_000_000_000f;

    @ModifyExpressionValue(method="<clinit>",at=@At(value="INVOKE",
        target="Lcom/mojang/blaze3d/buffers/Std140SizeCalculator;get()I"))
    private static int faraway$extendFogBuffer(int bytes){return Math.max(bytes,FogShaderSource.BUFFER_SIZE);}

    @Inject(method="updateBuffer(Ljava/nio/ByteBuffer;ILorg/joml/Vector4f;FFFFFF)V",at=@At("RETURN"))
    private void faraway$defaultCap(ByteBuffer data,int offset,Vector4f color,float envStart,float envEnd,
                                     float distanceStart,float distanceEnd,float skyEnd,float cloudEnd,CallbackInfo ci) {
        // The constructor flips this buffer before uploading it. Include the cap
        // and the std140 padding in the uploaded range.
        data.position(offset+FogShaderSource.CAP_OFFSET);
        data.putFloat(1f).putInt(0);
    }

    @WrapOperation(method="updateBuffer(Lnet/minecraft/client/renderer/fog/FogData;)V",at=@At(value="INVOKE",
        target="Lnet/minecraft/client/renderer/fog/FogRenderer;updateBuffer(Ljava/nio/ByteBuffer;ILorg/joml/Vector4f;FFFFFF)V"))
    private void faraway$writeAtmosphericCap(FogRenderer renderer,ByteBuffer data,int offset,Vector4f color,float envStart,
                                             float envEnd,float distanceStart,float distanceEnd,float skyEnd,float cloudEnd,
                                             Operation<Void> original,@Local(argsOnly=true) FogData fog) {
        original.call(renderer,data,offset,color,envStart,envEnd,distanceStart,distanceEnd,skyEnd,cloudEnd);
        data.putFloat(offset+FogShaderSource.CAP_OFFSET,AtmosphericFogAccess.cap(fog,LodSettings.get()));
    }

    @WrapOperation(method="setupFog",at=@At(value="INVOKE",
        target="Lnet/minecraft/client/renderer/fog/environment/FogEnvironment;setupFog(Lnet/minecraft/client/renderer/fog/FogData;Lnet/minecraft/client/Camera;Lnet/minecraft/client/multiplayer/ClientLevel;FLnet/minecraft/client/DeltaTracker;)V"))
    private void farawaySelectEnvironment(FogEnvironment environment,FogData fog,Camera camera,ClientLevel level,
                                           float viewDistance,DeltaTracker delta,Operation<Void> original) {
        original.call(environment,fog,camera,level,viewDistance,delta);
        boolean atmospheric=environment instanceof AtmosphericFogEnvironment;
        ((AtmosphericFogAccess)fog).faraway$setAtmospheric(atmospheric);
        var settings=LodSettings.get();
        if(!settings.masterEnabled() || !atmospheric)return;
        switch(settings.atmosphericFog()) {
            case VANILLA -> {}
            case FARAWAY -> {
                float end=settings.atmosphericFogDistance()*16f;
                fog.environmentalStart=Math.min(fog.environmentalStart,end-16f);
                fog.environmentalEnd=end;
            }
            case OFF -> {
                fog.environmentalStart=DISABLED_START;
                fog.environmentalEnd=DISABLED_END;
            }
        }
    }

    // Mutate the same FogData that Sodium copies in its return callback.
    @Inject(method="setupFog",at=@At(value="FIELD",
        target="Lnet/minecraft/client/renderer/fog/FogData;renderDistanceEnd:F",opcode=181,shift=At.Shift.AFTER),require=1,allow=1)
    private void farawayPrepareDistanceFog(Camera camera,int renderDistance,DeltaTracker delta,float darken,ClientLevel level,CallbackInfoReturnable<FogData> cir,@Local FogData fog) {
        var settings=LodSettings.get();
        if(!settings.masterEnabled())return;
        switch(settings.renderDistanceFog()) {
            case VANILLA -> {}
            case FARAWAY -> {
                float end=LodSettings.renderDistance(settings,level.dimension())*16f;
                fog.renderDistanceStart=end*(settings.distanceFogStart()/100f);
                fog.renderDistanceEnd=end;
            }
            case OFF -> {
                fog.renderDistanceStart=DISABLED_START;
                fog.renderDistanceEnd=DISABLED_END;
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
    private void farawayHideClouds(CallbackInfo ci) { if(farawayCloudsHidden()) ci.cancel(); }
    @Inject(method="renderOit",at=@At("HEAD"),cancellable=true)
    private void farawayHideOitClouds(CallbackInfo ci) { if(farawayCloudsHidden()) ci.cancel(); }

    private static boolean farawayCloudsHidden() {
        var settings=LodSettings.get();
        return settings.masterEnabled() && (settings.disableVanillaCloud() || settings.colorByLod());
    }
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
