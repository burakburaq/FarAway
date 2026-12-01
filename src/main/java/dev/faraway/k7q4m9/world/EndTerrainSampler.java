package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Kind;
import dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Task;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Counter;
import dev.faraway.k7q4m9.lod.tiles.DimensionTile;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;

/** Vanilla End cells. Every native interpolation request spans at most 8 x 132 x 8 blocks. */
public final class EndTerrainSampler implements AutoCloseable {
    public static final int CELL=8, HEIGHT=128, MAX_NATIVE_POINTS=CELL*(HEIGHT+4)*CELL;
    private static final BooleanSupplier NEVER=()->false;
    private final WorldDefinition world;
    private final BooleanSupplier stopped;
    private final LinkedHashMap<Key,Slot> cache=new LinkedHashMap<>(256,.75f,true);
    private long bytes;
    private volatile boolean closed;
    private record Key(int x,int z,int step) {}
    private record Patch(int step,DimensionTile.End data) {
        long bytes(){return 160+data.bytes();}
    }
    private static final class Slot {
        final Task<Patch> task;
        long bytes;
        Slot(Task<Patch> task){this.task=task;}
    }
    public record Result(DimensionTile.End terrain,Map<BlockPos,BlockState> blocks,Set<Long> sourceChunks) {
        public boolean covers(TileKey key) {
            int x0=key.originX()>>4,z0=key.originZ()>>4,x1=(key.originX()+key.blocks()-1)>>4,z1=(key.originZ()+key.blocks()-1)>>4;
            if((long)(x1-x0+1)*(z1-z0+1)>sourceChunks.size())return false;
            for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++)if(!sourceChunks.contains(ChunkPos.pack(x,z)))return false;
            return true;
        }
        public void replaceSources(Map<BlockPos,BlockState> decorations) {
            if(sourceChunks.isEmpty())return;
            decorations.entrySet().removeIf(e->sourceChunks.contains(ChunkPos.pack(e.getKey().getX()>>4,e.getKey().getZ()>>4)));
            decorations.putAll(blocks);
        }
    }

    public EndTerrainSampler(WorldDefinition world,BooleanSupplier stopped) {
        if(world.terrainShape()!=WorldDefinition.TerrainShape.END || world.terrainMinY()!=0 || world.terrainMaxY()!=127)
            throw new IllegalArgumentException("The End sampler requires vanilla End noise bounds");
        this.world=world;this.stopped=stopped;
    }
    public DimensionTile.End sample(TileKey key,BooleanSupplier cancelled){return sample(key,null,cancelled).terrain();}

    public Result sample(TileKey key,SourceChunks sources,BooleanSupplier cancelled) {
        int step=key.spacing(),side=key.blocks()/step,stride=Math.addExact(side,2);
        int columns=Math.multiplyExact(stride,stride);
        var offsets=new int[Math.addExact(columns,1)];var intervals=new ShortArrayList();
        var actual=new HashMap<Long,ExistingTreeBlocks>();var absent=new HashSet<Long>();
        var blocks=new HashMap<BlockPos,BlockState>();
        int startX=Math.subtractExact(key.originX(),step),startZ=Math.subtractExact(key.originZ(),step);
        Key lastKey=null;Patch last=null;
        for(int z=0;z<stride;z++)for(int x=0;x<stride;x++) {
            check(cancelled);
            int wx=Math.addExact(startX,Math.multiplyExact(x,step)),wz=Math.addExact(startZ,Math.multiplyExact(z,step));
            long chunk=ChunkPos.pack(wx>>4,wz>>4);
            ExistingTreeBlocks source=null;
            if(sources!=null && !absent.contains(chunk)) {
                source=actual.get(chunk);
                if(source==null){source=sources.column(wx,wz);if(source==null)absent.add(chunk);else actual.put(chunk,source);}
            }
            if(source!=null) {
                int open=-1;
                for(int y=0;y<HEIGHT;y++) {
                    boolean solid=source.state(wx,y,wz).is(Blocks.END_STONE);
                    if(solid && open<0)open=y;
                    if(!solid && open>=0){intervals.add(pack(open,y));open=-1;}
                }
                if(open>=0)intervals.add(pack(open,HEIGHT));
                if(x>0 && x<=side && z>0 && z<=side) {
                    int high=Math.min(world.heights().getMaxY(),source.topY(wx,wz));
                    for(int y=world.heights().getMinY();y<=high;y++) {
                        var state=source.state(wx,y,wz);
                        if(!state.isAir() && (!state.is(Blocks.END_STONE) || y<0 || y>=HEIGHT))
                            blocks.put(new BlockPos(wx,y,wz),state);
                    }
                }
            } else {
                var wanted=new Key(Math.floorDiv(wx,CELL),Math.floorDiv(wz,CELL),Math.min(step,CELL));
                if(!wanted.equals(lastKey)){last=get(wanted);lastKey=wanted;}
                int patchSide=CELL/last.step(),column=(Math.floorMod(wz,CELL)/last.step())*patchSide+Math.floorMod(wx,CELL)/last.step();
                for(int i=last.data.offsets()[column];i<last.data.offsets()[column+1];i++)intervals.add(last.data.intervals()[i]);
            }
            offsets[z*stride+x+1]=intervals.size();
            WorldgenProfiler.count(Counter.END_COLUMNS,1);
        }
        var terrain=new DimensionTile.End(offsets,intervals.toShortArray());
        if(terrain.intervals().length==0)WorldgenProfiler.count(Counter.END_EMPTY_TERRAIN_TILES,1);
        return new Result(terrain,Map.copyOf(blocks),Set.copyOf(actual.keySet()));
    }

    /** Seed-only placement substrate: player edits must not affect deterministic feature generation. */
    void buildChunk(ProtoChunk chunk,BooleanSupplier cancelled) {
        var pos=chunk.getPos();var at=new BlockPos.MutableBlockPos();
        Patch previous=null;Key previousKey=null;
        for(int z=0;z<16;z++)for(int x=0;x<16;x++) {
            check(cancelled);int wx=pos.getMinBlockX()+x,wz=pos.getMinBlockZ()+z;
            var key=new Key(Math.floorDiv(wx,CELL),Math.floorDiv(wz,CELL),1);
            if(!key.equals(previousKey)){previous=get(key);previousKey=key;}
            int c=Math.floorMod(wz,CELL)*CELL+Math.floorMod(wx,CELL);
            for(int i=previous.data.offsets()[c];i<previous.data.offsets()[c+1];i++) {
                short value=previous.data.intervals()[i];
                for(int y=DimensionTile.End.bottom(value);y<DimensionTile.End.top(value);y++)
                    chunk.setBlockState(at.set(wx,y,wz),Blocks.END_STONE.defaultBlockState());
            }
        }
        Heightmap.primeHeightmaps(chunk,EnumSet.of(Heightmap.Types.OCEAN_FLOOR_WG,Heightmap.Types.WORLD_SURFACE_WG));
    }

    private Patch get(Key key) {
        check(NEVER);Slot slot;
        synchronized(this) {
            for(int finer=1;finer<=key.step;finer*=2) {
                var ready=cache.get(new Key(key.x,key.z,finer));
                if(ready!=null && ready.task.isDone() && !ready.task.isCancelled()) {
                    try{var result=ready.task.get();WorldgenProfiler.count(Counter.END_PATCH_HITS,1);return result;}
                    catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new CancellationException();}
                    catch(ExecutionException failed){/* Failed slots are removed by their requesting caller. */}
                }
            }
            slot=cache.computeIfAbsent(key,k->new Slot(new Task<>(Kind.END_TERRAIN,()->build(k))));
        }
        try {
            var result=slot.task.read(key);
            synchronized(this) {
                if(cache.get(key)==slot && slot.bytes==0){slot.bytes=result.bytes();bytes+=slot.bytes;}
                long limit=Math.max(65536,Math.min(64L*1024*1024,LodSettings.toBytes(LodSettings.effectiveHeapGiB())/32));
                var it=cache.entrySet().iterator();
                while((bytes>limit || cache.size()>16384) && it.hasNext()) {
                    var old=it.next().getValue();if(!old.task.isDone())continue;
                    bytes-=old.bytes;it.remove();
                }
            }
            return result;
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new CancellationException();}
        catch(ExecutionException failed) {
            synchronized(this){if(cache.remove(key,slot))bytes-=slot.bytes;}
            var cause=failed.getCause();if(cause instanceof RuntimeException r)throw r;if(cause instanceof Error e)throw e;
            throw new IllegalStateException("End cell sampling failed",cause);
        }
    }

    private Patch build(Key key) {
        check(NEVER);WorldgenProfiler.count(Counter.END_PATCH_BUILDS,1);
        int side=CELL/key.step,nodes=HEIGHT/4+1,x=Math.multiplyExact(key.x,CELL),z=Math.multiplyExact(key.z,CELL);
        var area=new DensityVolume(side,nodes,side,x,0,z,key.step,4,key.step);
        var settings=world.noiseGenerator().generatorSettings().value();
        var offsets=new int[side*side+1];var spans=new ShortArrayList();
        try(var noise=new NoiseChunk(world.randomState(),null,settings,
                ((dev.faraway.k7q4m9.mixin.NoiseGeneratorAccess)(Object)world.noiseGenerator()).faraway$globalFluidPicker().get(),Blender.empty(),area)) {
            var density=noise.cachingSamplers().get(settings.noiseRouter().finalDensity());
            WorldgenProfiler.count(Counter.DENSITY_REQUESTED_POINTS,area.size());WorldgenProfiler.count(Counter.DENSITY_BANDS,1);
            try(var samples=density.sampleVolume(area)) {
                for(int cz=0;cz<side;cz++)for(int cx=0;cx<side;cx++) {
                    check(NEVER);int open=-1;
                    for(int node=0;node<nodes-1;node++) {
                        boolean low=samples.get(area.indexUnchecked(cx,node,cz))>0,high=samples.get(area.indexUnchecked(cx,node+1,cz))>0;
                        int y=node*4;
                        if(low==high) {
                            if(low && open<0)open=y;
                            if(!low && open>=0){spans.add(pack(open,y));open=-1;}
                        } else {
                            var band=new DensityVolume(1,4,1,area.blockX(cx),y,area.blockZ(cz));
                            WorldgenProfiler.count(Counter.DENSITY_REQUESTED_POINTS,4);WorldgenProfiler.count(Counter.DENSITY_BANDS,1);
                            try(var exact=density.sampleVolume(band)) {
                                for(int dy=0;dy<4;dy++) {
                                    boolean solid=exact.get(dy)>0;
                                    if(solid && open<0)open=y+dy;
                                    if(!solid && open>=0){spans.add(pack(open,y+dy));open=-1;}
                                }
                            }
                        }
                    }
                    if(open>=0)spans.add(pack(open,HEIGHT));
                    offsets[cz*side+cx+1]=spans.size();
                }
            }
        }
        return new Patch(key.step,new DimensionTile.End(offsets,spans.toShortArray()));
    }
    private static short pack(int bottom,int top){return (short)(bottom|(top<<8));}
    private void check(BooleanSupplier cancelled){if(closed||stopped.getAsBoolean()||cancelled.getAsBoolean()||Thread.currentThread().isInterrupted())throw new CancellationException();}
    public synchronized long cacheBytes(){return bytes;}
    @Override public synchronized void close(){closed=true;for(var slot:cache.values())slot.task.cancel(false);cache.clear();bytes=0;}
}
