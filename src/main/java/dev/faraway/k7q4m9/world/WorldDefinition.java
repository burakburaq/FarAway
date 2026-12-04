package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.client.LodSettings;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;

/** Captured on the integrated server thread. Frozen registries are read-only. */
public record WorldDefinition(long seed, String fingerprint, RegistryAccess.Frozen registries,
                              ChunkGenerator generator, RandomState randomState, Mode mode, LevelHeightAccessor heights,
                              net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager templates,
                              boolean gpuSamplingCompatible, ServerLevel sourceLevel,TerrainShape terrainShape) {
    public enum Mode { NOISE_BASED, SUPERFLAT, LOADED_CHUNKS }
    public enum TerrainShape { SURFACE, END, NETHER }

    /** Private climate index: equal-distance biome ties must not inherit a previous worldgen query. */
    static final class StableBiomes {
        private final net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> parameters;
        private final ThreadLocal<?> history;
        final boolean supported;
        StableBiomes(WorldDefinition world) {
            net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> copy=null;
            ThreadLocal<?> last=null;boolean ready=true;
            if(!world.usesNativeBiomeResolver() && world.generator().getBiomeSource() instanceof MultiNoiseBiomeSource source)try{
                // Do not reset or mutate vanilla's index; its ThreadLocal belongs to vanilla generation.
                var accessor=MultiNoiseBiomeSource.class.getDeclaredMethod("parameters");accessor.setAccessible(true);
                @SuppressWarnings("unchecked") var original=(net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>)accessor.invoke(source);
                copy=new net.minecraft.world.level.biome.Climate.ParameterList<>(original.values());
                var index=copy.getClass().getDeclaredField("index");index.setAccessible(true);var tree=index.get(copy);
                var field=tree.getClass().getDeclaredField("lastResult");field.setAccessible(true);last=(ThreadLocal<?>)field.get(tree);
            }catch(ReflectiveOperationException|RuntimeException unavailable){
                ready=false;copy=null;last=null;
                dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("Stable climate lookup unavailable; exact CPU surface path retained",unavailable);
            }
            parameters=copy;history=last;supported=ready&&!world.usesNativeBiomeResolver();
        }
        net.minecraft.world.level.biome.BiomeResolver resolver(WorldDefinition world) {
            if(parameters==null)return world.generator().getBiomeSource().createUncachedResolver(world.randomState());
            var climate=world.randomState().createClimateSampler(net.minecraft.world.level.levelgen.densityfunction.SamplerContext.EMPTY_UNCACHED);
            return (x,y,z)->{history.remove();return parameters.findValue(climate.sample(x,y,z));};
        }
    }

    public boolean usesNativeBiomeResolver() {
        // TerraBlender extends the generator's resolver with positional regions.
        // A private copy of Climate.ParameterList loses that data and bypasses its hooks.
        return net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("terrablender");
    }

    public boolean volumeTerrain() { return terrainShape!=TerrainShape.SURFACE; }
    public boolean surfaceOnlyOverworld() {
        return terrainShape==TerrainShape.SURFACE && sourceLevel!=null && sourceLevel.dimension().equals(Level.OVERWORLD);
    }
    public int terrainMinY() { return volumeTerrain()?noiseGenerator().generatorSettings().value().noiseSettings().minY():heights.getMinY(); }
    public int terrainMaxY() {
        if(!volumeTerrain())return heights.getMaxY();
        var noise=noiseGenerator().generatorSettings().value().noiseSettings();
        return noise.minY()+noise.height()-1;
    }

    public int lodMinY(){return terrainShape==TerrainShape.END?heights.getMinY():terrainMinY();}
    public int lodMaxY(){return terrainShape==TerrainShape.END?heights.getMaxY():terrainMaxY();}

    public boolean detachedDecorations() { return mode!=Mode.LOADED_CHUNKS; }
    public NoiseBasedChunkGenerator noiseGenerator() { return (NoiseBasedChunkGenerator)generator; }

    public static WorldDefinition capture(ServerLevel level) {
        if(!level.getServer().isSameThread()) throw new IllegalStateException("Capture must run on server thread");
        var chunkSource=level.getChunkSource();
        var generator=chunkSource.getGenerator();
        var registries=level.getServer().registryAccess();
        Mode mode;
        if(generator.getClass()==NoiseBasedChunkGenerator.class) mode=Mode.NOISE_BASED;
        else if(generator.getClass()==FlatLevelSource.class) mode=Mode.SUPERFLAT;
        else mode=Mode.LOADED_CHUNKS;
        TerrainShape shape=TerrainShape.SURFACE;
        boolean nether=level.dimension().equals(Level.NETHER),end=level.dimension().equals(Level.END);
        if(nether || end) {
            if(generator instanceof NoiseBasedChunkGenerator noise && mode==Mode.NOISE_BASED
                && noise.stable(nether?NoiseGeneratorSettings.NETHER:NoiseGeneratorSettings.END)
                && !hasWorldgenOverrides(level,BUILTIN_PACKS))shape=nether?TerrainShape.NETHER:TerrainShape.END;
            else mode=Mode.LOADED_CHUNKS;
        }
        if(mode!=Mode.LOADED_CHUNKS) chunkSource.getGeneratorState().ensureStructuresGenerated();
        // Compatibility field retained for existing callers. Backend selection now compiles the actual graph.
        boolean gpuCompatible=mode==Mode.NOISE_BASED;
        String identity="26.3/surface-4/"+level.dimension().identifier()+"/"+level.getSeed()+"/"+java.util.UUID.randomUUID();
        return new WorldDefinition(level.getSeed(),sha256(identity),registries,generator,chunkSource.randomState(),mode,
            LevelHeightAccessor.create(level.getMinY(),level.getHeight()),level.getStructureTemplateManager(),gpuCompatible,level,shape);
    }

    boolean stockOverworld() {
        return mode==Mode.NOISE_BASED && sourceLevel!=null && supportsStockOverworld(sourceLevel,noiseGenerator());
    }

    private static final java.util.Set<String> BUILTIN_PACKS=java.util.Set.of("vanilla","fabric","fabric-convention-tags-v2","fabric-gametest-api-v1");

    private static boolean supportsStockOverworld(ServerLevel level,NoiseBasedChunkGenerator noise) {
        if(!level.dimension().equals(Level.OVERWORLD) || !noise.stable(NoiseGeneratorSettings.OVERWORLD)
            || !(noise.getBiomeSource() instanceof MultiNoiseBiomeSource biomes)
            || !biomes.stable(MultiNoiseBiomeSourceParameterLists.OVERWORLD)) return false;
        var packs=level.getServer().getWorldData().getDataConfiguration().dataPacks().getEnabled();
        return packs.stream().allMatch(BUILTIN_PACKS::contains) || !hasWorldgenOverrides(level,BUILTIN_PACKS);
    }

    private static boolean hasWorldgenOverrides(ServerLevel level,java.util.Set<String> builtinPacks) {
        var resources=level.getServer().getResourceManager();
        for(String path:java.util.List.of("worldgen","dimension","dimension_type","tags/worldgen","tags/block","structure")) {
            if(resources.listResources(path,id -> true).values().stream().anyMatch(resource -> !builtinPacks.contains(resource.sourcePackId()))) {
                return true;
            }
        }
        return false;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
