package dev.faraway.k7q4m9.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.FallenTreeFeature;
import net.minecraft.world.level.levelgen.feature.LakeFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class NoiseWorldgenProfilingMixin {
    @WrapOperation(method="buildTerrain",at=@At(value="INVOKE",target="Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<ChunkAccess> faraway$profileTerrainWorker(Supplier<ChunkAccess> worker,Executor executor,
        Operation<CompletableFuture<ChunkAccess>> original) {
        var work=WorldgenProfiler.activeWork();
        if(work==null) return original.call(worker,executor);
        Supplier<ChunkAccess> measured=() -> {
            try(var scope=WorldgenProfiler.scope(work,Phase.OTHER)) { return worker.get(); }
        };
        return original.call(measured,executor);
    }

    @WrapMethod(method="createNoiseChunk")
    private NoiseChunk faraway$profileNoiseSetup(ChunkAccess chunk,StructureManager structures,Blender blender,RandomState random,
        NoiseSettings settings,Operation<NoiseChunk> original) {
        try(var scope=WorldgenProfiler.scope(Phase.NOISE)) { return original.call(chunk,structures,blender,random,settings); }
    }

    @WrapMethod(method="doFill")
    private void faraway$profileNoise(NoiseChunk noise,ChunkAccess chunk,Operation<Void> original) {
        try(var scope=WorldgenProfiler.scope(Phase.NOISE)) { original.call(noise,chunk); }
    }

    @WrapMethod(method="buildSurface")
    private void faraway$profileSurface(ChunkAccess chunk,NoiseChunk noise,RandomState random,BiomeManager biomes,
        Set<Holder<Biome>> possibleBiomes,MaterialRule rule,Operation<Void> original) {
        try(var scope=WorldgenProfiler.scope(Phase.SURFACE)) { original.call(chunk,noise,random,biomes,possibleBiomes,rule); }
    }

    @WrapMethod(method="generateCarvers")
    private void faraway$profileCarvers(ChunkAccess chunk,Blender blender,NoiseChunk noise,RandomState random,
        BiomeManager biomes,WorldGenRegion region,MaterialRule rule,Operation<Void> original) {
        try(var scope=WorldgenProfiler.scope(Phase.CARVERS)) { original.call(chunk,blender,noise,random,biomes,region,rule); }
    }
}

@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorProfilingMixin {
    @WrapOperation(method="createBiomes",at=@At(value="INVOKE",target="Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<ChunkAccess> faraway$profileBiomeWorker(Supplier<ChunkAccess> worker,Executor executor,
        Operation<CompletableFuture<ChunkAccess>> original) {
        var work=WorldgenProfiler.activeWork();
        if(work==null) return original.call(worker,executor);
        Supplier<ChunkAccess> measured=() -> {
            try(var scope=WorldgenProfiler.scope(work,Phase.BIOMES)) { return worker.get(); }
        };
        return original.call(measured,executor);
    }

    @WrapOperation(method="applyBiomeDecoration",at=@At(value="INVOKE",
        target="Lnet/minecraft/world/level/levelgen/placement/FeaturePlacer;placeWithBiomeCheck(Lnet/minecraft/world/level/levelgen/placement/PlacedFeature;Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z"))
    private boolean faraway$profileFeatureStep(FeaturePlacer placer,PlacedFeature feature,RandomSource random,BlockPos pos,
        Operation<Boolean> original,@Local(name="stepIndex") int stepIndex) {
        Phase phase=stepIndex==GenerationStep.Decoration.VEGETAL_DECORATION.ordinal()?Phase.VEGETATION:Phase.OTHER_FEATURES;
        try(var scope=WorldgenProfiler.scope(phase)) { return original.call(placer,feature,random,pos); }
    }
}

@Mixin(FeaturePlacer.class)
abstract class FeaturePlacementProfilingMixin {
    @WrapOperation(method="place(Lnet/minecraft/world/level/levelgen/placement/PlacedFeature;Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;Z)Z",
        at=@At(value="INVOKE",target="Lnet/minecraft/world/level/levelgen/feature/Feature;place(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z"))
    private boolean faraway$trackPlantPlacement(net.minecraft.world.level.levelgen.feature.Feature feature,
            net.minecraft.world.level.WorldGenLevel level,ChunkGenerator generator,RandomSource random,BlockPos pos,
            Operation<Boolean> original) {
        if(!(level instanceof dev.faraway.k7q4m9.world.DetachedDecorationSampler.PlantPlacement capture)
            || !capture.beginPlantPlacement(pos))return original.call(feature,level,generator,random,pos);
        try{return original.call(feature,level,generator,random,pos);}
        finally{capture.endPlantPlacement();}
    }
    @WrapMethod(method="place(Lnet/minecraft/world/level/levelgen/placement/PlacedFeature;Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;Z)Z")
    private boolean faraway$profileFeature(PlacedFeature placed,RandomSource random,BlockPos pos,boolean biomeCheck,Operation<Boolean> original) {
        if(!WorldgenProfiler.measuring()) return original.call(placed,random,pos,biomeCheck);
        var feature=placed.feature().value();
        Phase phase=switch(feature) {
            case TreeFeature ignored -> Phase.TREES;
            case FallenTreeFeature ignored -> Phase.TREES;
            case AbstractOreFeature ignored -> Phase.ORES;
            case LakeFeature ignored -> Phase.LAKES;
            default -> null;
        };
        if(phase==null) return original.call(placed,random,pos,biomeCheck);
        try(var scope=WorldgenProfiler.scope(phase)) { return original.call(placed,random,pos,biomeCheck); }
    }
}

@Mixin(OreVeinRule.class)
abstract class OreVeinProfilingMixin {
    @WrapMethod(method="compile")
    private RuleEvaluator faraway$profileOreVeins(MaterialRuleContext context,Operation<RuleEvaluator> original) {
        var rule=original.call(context);
        if(!WorldgenProfiler.measuring()) return rule;
        return (x,y,z) -> {
            long start=System.nanoTime();
            try { return rule.tryApply(x,y,z); }
            finally { WorldgenProfiler.oreVein(System.nanoTime()-start); }
        };
    }
}

@Mixin(StructureStart.class)
abstract class StructurePlacementProfilingMixin {
    @WrapMethod(method="placeInChunk")
    private void faraway$profileStructurePlacement(WorldGenLevel level,StructureManager structures,ChunkGenerator generator,
        RandomSource random,BoundingBox bounds,ChunkPos pos,Operation<Void> original) {
        try(var scope=WorldgenProfiler.scope(Phase.STRUCTURE_PLACEMENT)) {
            original.call(level,structures,generator,random,bounds,pos);
        }
    }
}
