package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LevelChunk;

/** Copies already-loaded sections on the server thread; workers read only the copies. */
public final class LoadedVoxelSnapshot {
    private record Column(int minY,LevelChunkSection[] sections) {}
    private final Map<Long,Column> chunks;

    private LoadedVoxelSnapshot(Map<Long,Column> chunks) {
        this.chunks=Map.copyOf(chunks);
    }

    public static LoadedVoxelSnapshot capture(WorldDefinition world,TileKey key,int minY,int maxY,BooleanSupplier cancelled) {
        var level=world.sourceLevel();
        if(level==null)return null;
        int spacing=key.spacing();
        var task=level.getServer().submit(() -> {
            var ready=new HashMap<Long,LevelChunk>();
            int minX=key.originX()-spacing,minZ=key.originZ()-spacing;
            int maxX=key.originX()+key.blocks(),maxZ=key.originZ()+key.blocks();
            for(int cz=Math.floorDiv(minZ,16);cz<=Math.floorDiv(maxZ,16);cz++) {
                for(int cx=Math.floorDiv(minX,16);cx<=Math.floorDiv(maxX,16);cx++) {
                    if(cancelled.getAsBoolean())throw new CancellationException();
                    var chunk=level.getChunkSource().getChunkNow(cx,cz);
                    if(chunk==null)return null;
                    ready.put(ChunkPos.pack(cx,cz),chunk);
                }
            }
            var chunks=new HashMap<Long,Column>();
            for(var entry:ready.entrySet()) {
                if(cancelled.getAsBoolean())throw new CancellationException();
                var chunk=entry.getValue();
                var sections=new LevelChunkSection[chunk.getSections().length];
                int first=Math.max(0,Math.floorDiv(minY-chunk.getMinY(),16));
                int last=Math.min(sections.length-1,Math.floorDiv(maxY-1-chunk.getMinY(),16));
                for(int i=first;i<=last;i++) {
                    var section=chunk.getSection(i);
                    if(!section.hasOnlyAir())sections[i]=section.copy();
                }
                chunks.put(entry.getKey(),new Column(chunk.getMinY(),sections));
            }
            return new LoadedVoxelSnapshot(chunks);
        });
        try { return task.join(); }
        catch(CompletionException failure) {
            if(failure.getCause() instanceof CancellationException cancelledCapture)throw cancelledCapture;
            throw failure;
        }
    }

    public BlockState state(int x,int y,int z) {
        var column=chunks.get(ChunkPos.pack(Math.floorDiv(x,16),Math.floorDiv(z,16)));
        if(column==null)return Blocks.AIR.defaultBlockState();
        int index=Math.floorDiv(y-column.minY,16);
        if(index<0 || index>=column.sections.length || column.sections[index]==null)return Blocks.AIR.defaultBlockState();
        return column.sections[index].getBlockState(Math.floorMod(x,16),Math.floorMod(y,16),Math.floorMod(z,16));
    }
}
