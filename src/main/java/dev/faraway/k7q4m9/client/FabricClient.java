package dev.faraway.k7q4m9.client;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;

public final class FabricClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        FarAwayClient.initialize();
        FarAwayClient.KeyBindings.register(KeyMappingHelper::registerKeyMapping,KeyMapping.Category::register);
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register(FarAwayClient::onLevelChanged);
        ClientTickEvents.END_CLIENT_TICK.register(FarAwayClient::tick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(FarAwayClient::stop);
        HudElementRegistry.addLast(Identifier.parse("faraway:performance"),
            (graphics,delta) -> FarAwayClient.diagnostics().renderHud(graphics));
        ResourceLoader.get(PackType.CLIENT_RESOURCES).registerReloadListener(Identifier.parse("faraway:render_revision"),
            (ResourceManagerReloadListener) resources -> FarAwayClient.reloadTextures(Minecraft.getInstance()));
        ClientCommandRegistrationCallback.EVENT.register((dispatcher,context) -> FarAwayClient.diagnostics()
            .registerCommands(dispatcher,FabricClientCommandSource::sendFeedback,FabricClientCommandSource::sendError));
    }

    static ClientPlatform platform() {
        var loader=FabricLoader.getInstance();
        return new ClientPlatform() {
            @Override public Path configDirectory() { return loader.getConfigDir(); }
            @Override public Path gameDirectory() { return loader.getGameDir(); }
            @Override public boolean development() { return loader.isDevelopmentEnvironment(); }
            @Override public boolean isModLoaded(String id) { return loader.isModLoaded(id); }
            @Override public RenderPipeline registerPipeline(RenderPipeline pipeline) {
                return net.minecraft.client.renderer.RenderPipelines.register(pipeline);
            }
            @Override public Map<String,String> mods() {
                return loader.getAllMods().stream().map(mod -> mod.getMetadata())
                    .collect(Collectors.toUnmodifiableMap(mod -> mod.getId(),mod -> mod.getVersion().getFriendlyString()));
            }
        };
    }
}
