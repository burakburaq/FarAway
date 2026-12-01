package dev.faraway.k7q4m9.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.faraway.k7q4m9.client.FarAwayClient.KeyBindings;
import dev.faraway.k7q4m9.client.Freecam;
import dev.faraway.k7q4m9.client.CompressionTest;
import dev.faraway.k7q4m9.render.PreviewRenderer.FarAwayView;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
abstract class CameraMixin {
    @org.spongepowered.asm.mixin.Shadow protected abstract void setPosition(net.minecraft.world.phys.Vec3 position);
    @org.spongepowered.asm.mixin.Shadow protected abstract void setRotation(float yaw,float pitch);
    @org.spongepowered.asm.mixin.Shadow private boolean detached;
    @Unique private final Projection farawayProjection=new Projection();
    @Inject(method="update",at=@At(value="INVOKE",target="Lnet/minecraft/client/Camera;prepareCullFrustum(Lorg/joml/Matrix4fc;Lorg/joml/Matrix4f;Lnet/minecraft/world/phys/Vec3;)V"))
    private void farawayFreeCamera(DeltaTracker delta,CallbackInfo ci) {
        var locked=CompressionTest.camera();
        if(locked!=null) {
            setPosition(locked.position());
            setRotation(locked.yaw(),locked.pitch());
        } else if(dev.faraway.k7q4m9.client.Freecam.active()) {
            dev.faraway.k7q4m9.client.Freecam.frame();
            setPosition(dev.faraway.k7q4m9.client.Freecam.position());
            setRotation(dev.faraway.k7q4m9.client.Freecam.yaw(),dev.faraway.k7q4m9.client.Freecam.pitch());
            detached=true;
        }
    }
    @Inject(method="extractRenderState",at=@At("TAIL"))
    private void farawayRange(CameraRenderState state,DeltaTracker delta,CallbackInfo ci) {
        if(!dev.faraway.k7q4m9.client.LodSettings.active())return;
        int distance=FarAwayView.distanceBlocks;
        var shape=dev.faraway.k7q4m9.client.Freecam.frustum();
        if(shape!=null) {
            double reach=0;
            for(var point:dev.faraway.k7q4m9.client.Freecam.frustumGeometry().wire()) reach=Math.max(reach,shape.origin().add(point).distanceTo(state.pos));
            distance=(int)Math.min(1_000_000_000,Math.max(distance,Math.ceil(reach+1024)));
        }
        if(distance<=0) return;
        var window=Minecraft.getInstance().getWindow();
        state.depthFar=Math.max(state.depthFar,distance+1024f);
        farawayProjection.setupPerspective(.05f,state.depthFar,((Camera)(Object)this).getFov(),window.getWidth(),window.getHeight());
        farawayProjection.getMatrix(state.projectionMatrix);
        if (dev.faraway.k7q4m9.lod.tiles.TileKey.WORLD) return;
        // Vanilla culls with forward depth, even though Projection reverses near/far
        // for drawing. Feeding the reverse-depth matrix to Frustum reverses its view
        // vector and can make offsetToFullyIncludeCameraCube loop forever.
        float cullFov=Math.max(((Camera)(Object)this).getFov(),Minecraft.getInstance().options.fov().get());
        var cullProjection=new Matrix4f().perspective((float)Math.toRadians(cullFov),
            (float)window.getWidth()/window.getHeight(),.05f,state.depthFar,
            RenderSystem.getDevice().getDeviceInfo().isZZeroToOne());
        var frustum=new Frustum(state.viewRotationMatrix,cullProjection);
        frustum.prepare(state.pos.x,state.pos.y,state.pos.z);
        state.cullFrustum.set(frustum);
    }
}

@Mixin(KeyboardInput.class)
abstract class FreecamInputMixin extends ClientInput {
    @Inject(method="tick",at=@At("TAIL"))
    private void farawayLockMovement(CallbackInfo ci) {
        if(Freecam.active() || CompressionTest.camera()!=null) { keyPresses=Input.EMPTY; moveVector=Vec2.ZERO; }
    }
}

@Mixin(MouseHandler.class)
abstract class FreecamMouseMixin {
    @org.spongepowered.asm.mixin.Shadow private double accumulatedDX;
    @org.spongepowered.asm.mixin.Shadow private double accumulatedDY;
    @org.spongepowered.asm.mixin.Shadow @org.spongepowered.asm.mixin.Final private net.minecraft.client.Minecraft minecraft;
    @Inject(method="turnPlayer",at=@At("HEAD"),cancellable=true)
    private void farawayLockCamera(double delta,CallbackInfo ci) {
        if(CompressionTest.camera()!=null) {
            accumulatedDX=accumulatedDY=0;
            ci.cancel();
        } else if(Freecam.active()) {
            double s=minecraft.options.sensitivity().get()*0.6+0.2, factor=s*s*s*8;
            Freecam.turn(accumulatedDX*factor*(minecraft.options.invertMouseX().get()?-1:1),accumulatedDY*factor*(minecraft.options.invertMouseY().get()?-1:1));
            ci.cancel();
        }
    }
    @Inject(method="onScroll",at=@At("HEAD"),cancellable=true)
    private void farawayScroll(long handle,double x,double y,CallbackInfo ci) {
        if(CompressionTest.camera()==null && Freecam.active() && minecraft.gui.screen()==null && handle==minecraft.getWindow().handle()) {
            Freecam.scroll(y); ci.cancel();
        }
    }
}

@Mixin(KeyboardHandler.class)
abstract class FarAwayKeyboardMixin {
    @Inject(method="keyPress",at=@At("HEAD"),cancellable=true)
    private void farawayShortcuts(long window,int action,KeyEvent event,CallbackInfo ci) {
        if(KeyBindings.handle(window,action,event))ci.cancel();
    }
}
