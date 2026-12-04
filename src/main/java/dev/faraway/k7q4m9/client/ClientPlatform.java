package dev.faraway.k7q4m9.client;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.nio.file.Path;
import java.util.Map;

/** Loader services used before the client entry point and by the shared renderer. */
public interface ClientPlatform {
    Path configDirectory();
    Path gameDirectory();
    boolean development();
    boolean isModLoaded(String id);
    Map<String,String> mods();
    RenderPipeline registerPipeline(RenderPipeline pipeline);

    static ClientPlatform get() { return Holder.INSTANCE; }

    final class Holder {
        private static final ClientPlatform INSTANCE=load();
        private Holder() {}

        private static ClientPlatform load() {
            try {
                Class.forName("net.neoforged.fml.loading.FMLLoader",false,ClientPlatform.class.getClassLoader());
                return NeoForgeClient.platform();
            } catch(ClassNotFoundException absent) {
                return FabricClient.platform();
            }
        }
    }
}
