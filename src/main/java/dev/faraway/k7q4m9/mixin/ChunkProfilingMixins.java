package dev.faraway.k7q4m9.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkMap.class)
abstract class ChunkLoadProfilingMixin {
    @Shadow @Final private ServerLevel level;

    @Inject(method="scheduleGenerationTask",at=@At("HEAD"))
    private void faraway$profileRequest(ChunkStatus target,ChunkPos pos,CallbackInfoReturnable<ChunkGenerationTask> callback) {
        if(WorldgenProfiler.enabled()) WorldgenProfiler.chunk(level,pos);
    }

    @WrapMethod(method="scheduleChunkLoad")
    private CompletableFuture<ChunkAccess> faraway$profileDiskLoad(ChunkPos pos,Operation<CompletableFuture<ChunkAccess>> original) {
        var work=WorldgenProfiler.chunk(level,pos);
        if(work==null) return original.call(pos);
        long start=System.nanoTime();
        WorldgenProfiler.startLoad(work,start);
        try {
            return original.call(pos).whenComplete((chunk,failure) -> WorldgenProfiler.loaded(work,chunk,start,failure));
        } catch(RuntimeException | Error failure) {
            WorldgenProfiler.loaded(work,null,start,failure);
            throw failure;
        }
    }
}

@Mixin(ChunkStep.class)
abstract class ChunkStepProfilingMixin {
    @WrapMethod(method="apply")
    private CompletableFuture<ChunkAccess> faraway$profileStep(WorldGenContext context,
        StaticCache2D<GenerationChunkHolder> cache,ChunkAccess chunk,Operation<CompletableFuture<ChunkAccess>> original) {
        if(!WorldgenProfiler.enabled()) return original.call(context,cache,chunk);
        var work=WorldgenProfiler.chunk(context.level(),chunk.getPos());
        if(work==null) return original.call(context,cache,chunk);
        var status=((ChunkStep)(Object)this).targetStatus();
        long start=System.nanoTime(),active=work.active();
        WorldgenProfiler.startStage(chunk,work,start);
        Phase phase=Phase.OTHER;
        if(chunk.getPersistedStatus().isBefore(status)) {
            if(status==ChunkStatus.STRUCTURE_STARTS) phase=Phase.STRUCTURE_STARTS;
            else if(status==ChunkStatus.STRUCTURE_REFERENCES) phase=Phase.STRUCTURE_REFERENCES;
            else if(status==ChunkStatus.BIOMES) phase=Phase.BIOMES;
            else if(status==ChunkStatus.FEATURES) phase=Phase.OTHER_FEATURES;
            else if(status==ChunkStatus.SPAWN) phase=Phase.SPAWN;
        }
        if(status==ChunkStatus.INITIALIZE_LIGHT) phase=Phase.LIGHT_PREP;
        CompletableFuture<ChunkAccess> result;
        try(var scope=WorldgenProfiler.scope(work,phase)) {
            result=original.call(context,cache,chunk);
        } catch(RuntimeException | Error failure) {
            WorldgenProfiler.endStage(chunk,work,status,start,active,failure);
            throw failure;
        }
        return result.whenComplete((value,failure) -> WorldgenProfiler.endStage(chunk,work,status,start,active,failure));
    }
}

@Mixin(ChunkStatusTasks.class)
abstract class ChunkStatusTasksProfilingMixin {
    @WrapOperation(method="full",at=@At(value="INVOKE",target="Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private static CompletableFuture<ChunkAccess> faraway$profileFinalize(Supplier<ChunkAccess> worker,Executor executor,
        Operation<CompletableFuture<ChunkAccess>> original) {
        var work=WorldgenProfiler.activeWork();
        if(work==null) return original.call(worker,executor);
        Supplier<ChunkAccess> measured=() -> {
            try(var scope=WorldgenProfiler.scope(work,Phase.FINALIZE)) { return worker.get(); }
        };
        return original.call(measured,executor);
    }
}

@Mixin(Heightmap.class)
abstract class HeightmapProfilingMixin {
    @WrapMethod(method="primeHeightmaps")
    private static void faraway$profileHeightmaps(ChunkAccess chunk,Set<Heightmap.Types> types,Operation<Void> original) {
        var work=WorldgenProfiler.activeWork();
        if(work==null) work=WorldgenProfiler.chunk(chunk);
        try(var scope=WorldgenProfiler.scope(work,Phase.HEIGHTMAPS)) { original.call(chunk,types); }
    }
}

@Mixin(ThreadedLevelLightEngine.class)
abstract class LightBatchProfilingMixin {
    @WrapOperation(method={"initializeLight","lightChunk"},at=@At(value="INVOKE",
        target="Lnet/minecraft/util/Util;name(Ljava/lang/Runnable;Ljava/util/function/Supplier;)Ljava/lang/Runnable;"))
    private Runnable faraway$profileChunkLight(Runnable action,Supplier<String> name,Operation<Runnable> original,
        ChunkAccess chunk,boolean lighted) {
        var work=WorldgenProfiler.activeWork();
        if(work==null) return original.call(action,name);
        Runnable measured=() -> {
            try(var scope=WorldgenProfiler.scope(work,Phase.LIGHT_PROPAGATE)) { action.run(); }
        };
        return original.call(measured,name);
    }

    @WrapMethod(method="runUpdate")
    private void faraway$profileLightBatch(Operation<Void> original) {
        if(!WorldgenProfiler.enabled()) { original.call(); return; }
        long start=System.nanoTime();
        try { original.call(); }
        finally { WorldgenProfiler.lightBatch(System.nanoTime()-start); }
    }
}
