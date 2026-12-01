package dev.faraway.k7q4m9.client;

import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayDeque;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public final class FarAwayClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("FarAway");

    private static ClientSession session;
    private static DiagnosticsCommands diagnostics;
    public static void prepareFrame() {
        if(!LodSettings.active())return;
        long start=System.nanoTime();
        dev.faraway.k7q4m9.world.GpuSurfaceSampler.pump();
        dev.faraway.k7q4m9.diagnostics.RenderProfile.INSTANCE.add(dev.faraway.k7q4m9.diagnostics.RenderProfile.Stage.GPU_PUMP,System.nanoTime()-start);
        if(LodSettings.active() && session!=null) {
            diagnostics.prepareFrame();
            session.renderer().prepareFrame();
        }
    }
    public static void tickBlockTextures() { if(LodSettings.active() && session!=null) session.renderer().tickBlockTextures(); }
    public static void renderPreviewOverlay(com.mojang.blaze3d.pipeline.RenderTarget target,net.minecraft.client.renderer.state.level.CameraRenderState camera) { if(LodSettings.active() && session!=null) session.renderer().renderPreviewOverlay(target,camera); }
    public static void renderDeferred(com.mojang.blaze3d.pipeline.RenderTarget target,net.minecraft.client.renderer.state.level.CameraRenderState camera) { if(LodSettings.active() && session!=null) session.renderer().renderDeferred(target,camera); }
    public static void renderOpaque(com.mojang.renderpearl.api.commands.RenderPass pass,net.minecraft.client.renderer.state.level.CameraRenderState camera) {
        if(LodSettings.active() && session!=null) session.renderer().renderOpaque(pass,camera);
    }

    public static void settingsApplied(LodSettings.Values previous) {
        var settings=LodSettings.get();var options=settings.generation().diagnostics();
        dev.faraway.k7q4m9.diagnostics.Diagnostics.configure(settings.masterEnabled()&&options.enabled(),options.hz());
        if(session!=null)session.setEnabled(settings.masterEnabled());
        if(!settings.masterEnabled()) {
            Freecam.disable();
            if(diagnostics!=null)diagnostics.disabled();
        }
    }

    @Override
    public void onInitializeClient() {
        LOGGER.info("Build identity: {}",dev.faraway.k7q4m9.diagnostics.FrameRecorder.BuildIdentity.CURRENT);
        session=new ClientSession();
        diagnostics=new DiagnosticsCommands(session);
        session.register(diagnostics::onLevelChanged);
        diagnostics.register();
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            try { diagnostics.finishOnStop(client); }
            finally {
                try { session.close(); }
                finally { diagnostics.close(); }
            }
        });
        var options=LodSettings.get().generation().diagnostics();
        dev.faraway.k7q4m9.diagnostics.Diagnostics.configure(LodSettings.active()&&options.enabled(),options.hz());
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STOPPING.register(
            client -> dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.stop());
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if(!LodSettings.active())return;
            Freecam.tick();
            dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.poll();
        });
        LOGGER.info("FarAway initialized for Minecraft 26.3; terrain development in progress.");
    }

    /** Modifier-aware shortcuts; actions retain the modifiers present at the key-down event. */
    public static final class KeyBindings {
        public enum Action { FREECAM, DEBUGCAM, SETTINGS }
        private static KeyMapping freecam,debugcam,settings;
        private static final ArrayDeque<Action> pending=new ArrayDeque<>();
        private KeyBindings() {}
        public static void register() {
            var category=KeyMapping.Category.register(Identifier.parse("faraway:general"));
            freecam=KeyMappingHelper.registerKeyMapping(new Shortcut("key.faraway.freecam",InputConstants.UNKNOWN.getValue(),category,false));
            debugcam=KeyMappingHelper.registerKeyMapping(new Shortcut("key.faraway.debugcam",InputConstants.UNKNOWN.getValue(),category,true));
            settings=KeyMappingHelper.registerKeyMapping(new Shortcut("key.faraway.open_settings",InputConstants.KEY_H,category,true));
        }
        public static Action poll() { return pending.pollFirst(); }
        public static boolean handle(long window,int action,KeyEvent event) {
            var client=Minecraft.getInstance();
            if(freecam==null || window!=client.getWindow().handle() || client.level==null || client.gui.screen()!=null || action==InputConstants.RELEASE)return false;
            Action selected=settings.matches(event)?Action.SETTINGS:debugcam.matches(event)?Action.DEBUGCAM:freecam.matches(event)?Action.FREECAM:null;
            if(selected==null || !LodSettings.active() && selected!=Action.SETTINGS)return false;
            if(action==InputConstants.PRESS)pending.addLast(selected);
            // Consume repeats without toggling repeatedly while the key is held.
            return true;
        }
        private static final class Shortcut extends KeyMapping {
            private final boolean control;
            Shortcut(String name,int key,Category category,boolean control) { super(name,key,category);this.control=control; }
            @Override public boolean matches(KeyEvent event) { return event.hasControlDown()==control && super.matches(event); }
            @Override public Component getTranslatedKeyMessage() { return control&&!isUnbound()?Component.literal("Ctrl + ").append(super.getTranslatedKeyMessage()):super.getTranslatedKeyMessage(); }
            @Override public boolean same(KeyMapping other) { return (other instanceof Shortcut s?control==s.control:!control) && super.same(other); }
        }
    }
}
