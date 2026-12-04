package dev.faraway.k7q4m9.lod.cache;

import com.mojang.serialization.JsonOps;
import dev.faraway.k7q4m9.world.WorldDefinition;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.chunk.ChunkGenerator;

public final class WorldCacheIdentity {
    // Increment when terrain sampling, canopy colors or detached structure placement change.
    private static final String GENERATION_SCHEMA="26.3/lod-generation-3";
    private WorldCacheIdentity() {}

    public static String compute(WorldDefinition world,ResourceManager server,ResourceManager client) throws IOException {
        var hash=sha256();
        add(hash,GENERATION_SCHEMA);
        if(world.usesNativeBiomeResolver())add(hash,"native-biome-resolver-v1");
        if(world.surfaceOnlyOverworld())add(hash,"overworld-surface-only-v3/"+Boolean.getBoolean("faraway.exactSeedSurface"));
        if(world.surfaceOnlyOverworld() && Boolean.getBoolean("faraway.vulkanSurface"))add(hash,"vulkan-fp32-surface-v1");
        if(world.terrainShape()==WorldDefinition.TerrainShape.END)add(hash,"end-cells-2");
        add(hash,world.sourceLevel().dimension().identifier().toString());
        add(hash,world.seed()+":"+world.heights().getMinY()+":"+world.heights().getHeight());
        add(hash,ChunkGenerator.CODEC.encodeStart(RegistryOps.create(JsonOps.INSTANCE,world.registries()),world.generator()).getOrThrow().toString());
        var biomes=world.registries().lookupOrThrow(Registries.BIOME);
        biomes.entrySet().stream().sorted(Comparator.comparingInt(e -> biomes.getId(e.getValue())))
            .forEach(e -> add(hash,e.getKey().identifier().toString()));
        FabricLoader.getInstance().getAllMods().stream().map(m -> m.getMetadata())
            .sorted(Comparator.comparing(m -> m.getId()))
            .forEach(m -> add(hash,m.getId()+":"+m.getVersion().getFriendlyString()));
        var packs=server.listPacks().map(p -> p.packId()).toList();
        for(var pack:packs)add(hash,pack);
        for(var prefix:List.of("worldgen","dimension","dimension_type","tags/worldgen","tags/block","structure")) {
            var stack=server.listResourceStacks(prefix,id -> true);
            for(var entry:stack.entrySet().stream().sorted(Comparator.comparing(e -> e.getKey().toString())).toList()) {
                add(hash,entry.getKey().toString());
                for(var resource:entry.getValue()) {
                    add(hash,resource.sourcePackId());
                    // Vanilla content is covered by the pinned game version.
                    if(!resource.sourcePackId().equals("vanilla")) {
                        try(var input=resource.open()) { add(hash,hashStream(input)); }
                    }
                }
            }
        }
        for(var path:List.of("textures/colormap/grass.png","textures/colormap/foliage.png","textures/colormap/dry_foliage.png")) {
            var resource=client.getResource(Identifier.withDefaultNamespace(path));
            if(resource.isPresent())try(var input=resource.get().open()) { add(hash,hashStream(input)); }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static byte[] hashStream(java.io.InputStream input) throws IOException {
        var hash=sha256();
        var buffer=new byte[16*1024];
        int read;
        while((read=input.read(buffer))!=-1)hash.update(buffer,0,read);
        return hash.digest();
    }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static void add(MessageDigest hash,String value) { add(hash,value.getBytes(StandardCharsets.UTF_8)); }
    private static void add(MessageDigest hash,byte[] value) {
        hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
        hash.update(value);
    }
}
