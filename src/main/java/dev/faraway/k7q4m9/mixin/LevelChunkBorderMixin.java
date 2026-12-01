package dev.faraway.k7q4m9.mixin;

import dev.faraway.k7q4m9.render.VanillaCoverage.ChunkBorderRevision;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunk.class)
public abstract class LevelChunkBorderMixin implements ChunkBorderRevision {
    @Unique private long faraway$revision;
    @Unique private long faraway$trees;
    @Unique private long faraway$states;

    @Shadow public abstract Level getLevel();

    @Override public long faraway$borderRevision() { return faraway$revision; }
    @Override public long faraway$treeRevision() {return faraway$trees;}
    @Override public long faraway$stateRevision() {return faraway$states;}

    @Inject(method="setBlockState",at=@At("RETURN"))
    private void faraway$blockChanged(BlockPos pos,BlockState state,int flags,CallbackInfoReturnable<BlockState> result) {
        if(!dev.faraway.k7q4m9.client.LodSettings.active())return;
        var old=result.getReturnValue();
        if(old!=null&&old!=state){faraway$states++;dev.faraway.k7q4m9.world.ExistingTreeBlocks.changed(getLevel(),pos,old,state);if(old.is(net.minecraft.tags.BlockTags.LOGS)||old.is(net.minecraft.tags.BlockTags.LEAVES)||state.is(net.minecraft.tags.BlockTags.LOGS)||state.is(net.minecraft.tags.BlockTags.LEAVES))faraway$trees++;}
        if(old==null || !(getLevel() instanceof ClientLevel)) return;
        int x=pos.getX()&15,z=pos.getZ()&15;
        if(x==0 || x==15 || z==0 || z==15) faraway$revision++;
    }

    @Inject(method="replaceWithPacketData",at=@At("RETURN"))
    private void faraway$chunkReplaced(int x,int z,ClientboundLevelChunkPacketData data,CallbackInfo ci) {
        if(dev.faraway.k7q4m9.client.LodSettings.active())faraway$revision++;
    }
}
