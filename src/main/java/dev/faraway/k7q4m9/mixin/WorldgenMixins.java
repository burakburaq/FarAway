package dev.faraway.k7q4m9.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.faraway.k7q4m9.world.DetachedDecorationSampler.TreeTrunkSink;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.trunkplacers.TrunkPlacer;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TrunkPlacer.class)
abstract class TreeTrunkPlacementMixin {
    @WrapOperation(
        method="placeLog(Lnet/minecraft/world/level/WorldGenLevel;Ljava/util/function/BiConsumer;Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/levelgen/feature/TreeFeature;Ljava/util/function/Function;)Z",
        at=@At(value="INVOKE",target="Ljava/util/function/BiConsumer;accept(Ljava/lang/Object;Ljava/lang/Object;)V"))
    private void faraway$recordTrunk(BiConsumer<?,?> setter,Object pos,Object state,Operation<Void> original,
                                    @Local(argsOnly=true) WorldGenLevel level) {
        original.call(setter,pos,state);
        if(level instanceof TreeTrunkSink sink) sink.recordTreeTrunk((BlockPos)pos,(BlockState)state);
    }
}

/** Structure templates are shared by world-generation workers. */
@Mixin(StructureTemplate.Palette.class)
abstract class StructurePaletteMixin {
    @Shadow @Final @Mutable private Map<Block,List<StructureTemplate.StructureBlockInfo>> cache;
    @Inject(method="<init>",at=@At("RETURN"))
    private void faraway$concurrentCache(List<StructureTemplate.StructureBlockInfo> blocks,CallbackInfo ci) {
        cache=new ConcurrentHashMap<>();
    }
}
