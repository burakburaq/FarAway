package dev.faraway.k7q4m9.client;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.faraway.k7q4m9.mixin.RenderPipelinesAccess;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.AddClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;

@Mod(value="faraway",dist=Dist.CLIENT)
public final class NeoForgeClient {
    public NeoForgeClient(IEventBus modBus) {
        FarAwayClient.initialize();
        modBus.addListener((RegisterKeyMappingsEvent event) -> FarAwayClient.KeyBindings.register(event::register,id -> {
            var category=new KeyMapping.Category(id);
            event.registerCategory(category);
            return category;
        }));
        modBus.addListener((AddClientReloadListenersEvent event) -> event.addListener(Identifier.parse("faraway:render_revision"),
            (ResourceManagerReloadListener) resources -> FarAwayClient.reloadTextures(Minecraft.getInstance())));
        var bus=NeoForge.EVENT_BUS;
        bus.addListener((ClientTickEvent.Post event) -> FarAwayClient.tick(Minecraft.getInstance()));
        bus.addListener((GameShuttingDownEvent event) -> FarAwayClient.stop(Minecraft.getInstance()));
        bus.addListener((RenderGuiEvent.Post event) -> FarAwayClient.diagnostics().renderHud(event.getGuiGraphics()));
        bus.addListener((RegisterClientCommandsEvent event) -> FarAwayClient.diagnostics()
            .registerCommands(event.getDispatcher(),CommandSourceStack::sendSystemMessage,CommandSourceStack::sendFailure));
    }

    static ClientPlatform platform() {
        return new ClientPlatform() {
            @Override public Path configDirectory() { return FMLPaths.CONFIGDIR.get(); }
            @Override public Path gameDirectory() { return FMLPaths.GAMEDIR.get(); }
            @Override public boolean development() { return !FMLEnvironment.isProduction(); }
            @Override public boolean isModLoaded(String id) { return ModList.get().isLoaded(id); }
            @Override public RenderPipeline registerPipeline(RenderPipeline pipeline) {
                return RenderPipelinesAccess.faraway$register(pipeline);
            }
            @Override public Map<String,String> mods() {
                return ModList.get().getMods().stream()
                    .collect(Collectors.toUnmodifiableMap(mod -> mod.getModId(),mod -> mod.getVersion().toString()));
            }
        };
    }
}
