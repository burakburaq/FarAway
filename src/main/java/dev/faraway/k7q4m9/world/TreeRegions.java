package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;
import dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Future;
import dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Kind;
import dev.faraway.k7q4m9.lod.cache.LodDiskCache;
import dev.faraway.k7q4m9.lod.cache.TileCacheData;
import dev.faraway.k7q4m9.lod.mesh.DecorationMeshBuilder;
import dev.faraway.k7q4m9.lod.mesh.TextureMaterial;
import dev.faraway.k7q4m9.lod.mesh.TileMesh;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.*;

/** Session-owned, budgeted tree data and CPU geometry shared across terrain LODs. No GL work. */
public final class TreeRegions implements AutoCloseable {
    private record RawKey(TileKey region,boolean structures,LodSettings.ScratchTerrain scratch,String scope,long epoch) {}
    private static final class Raw {
        final Future<Map<BlockPos,BlockState>> result=new Future<>();
        CompletableFuture<TileCacheData> disk;
        boolean producing;long bytes;
    }
    private record MeshKey(TileKey region,long snapshot,boolean structures,LodSettings.ScratchTerrain scratch,
                           boolean opaque,boolean binary,int palette,int blend,Set<BlockPos> excluded) {}
    private static final class Mesh {
        final Future<TileMesh> result=new Future<>();long bytes;
    }
    private final WorldDefinition world;
    private final LodDiskCache disk;
    private final Supplier<String> identity;
    private final LinkedHashMap<RawKey,Raw> raw=new LinkedHashMap<>(64,.75f,true);
    private final LinkedHashMap<MeshKey,Mesh> meshes=new LinkedHashMap<>(64,.75f,true);
    private long bytes;
    private volatile boolean closed;
    private final LongAdder hits=new LongAdder(),misses=new LongAdder(),generated=new LongAdder(),diskHits=new LongAdder(),meshHits=new LongAdder(),meshBuilds=new LongAdder();

    public TreeRegions(WorldDefinition world,LodDiskCache disk,Supplier<String> identity){this.world=world;this.disk=disk;this.identity=identity;}
    private long limit(){return Math.max(1,LodSettings.toBytes(LodSettings.effectiveHeapGiB())/8);}
    public synchronized String status(){return "treeRegions{bytes="+bytes+", data="+raw.size()+", meshes="+meshes.size()+", reused="+hits.sum()+", misses="+misses.sum()+", generated="+generated.sum()+", diskHits="+diskHits.sum()+", meshHits="+meshHits.sum()+", meshBuilds="+meshBuilds.sum()+"}";}

    private Map<BlockPos,BlockState> raw(TileKey region,boolean structures,LodSettings.ScratchTerrain scratch,
                                          Supplier<DetachedDecorationSampler.Result> generate) {
        String fingerprint=identity.get();String scope=fingerprint==null?"memory":fingerprint+"/trees-v1/"+structures+"/"+scratch;
        long epoch=disk==null?0:disk.epoch();var key=new RawKey(region,structures,scratch,scope,epoch);
        boolean persistent=disk!=null&&fingerprint!=null&&LodSettings.diskCache().enabled();
        var diskKey=new LodDiskCache.Key(world.sourceLevel().dimension().identifier().toString(),scope,region,LodDiskCache.Kind.TREES);
        Raw item;
        synchronized(this){
            if(closed)throw new CancellationException();
            item=raw.get(key);
            if(item==null){item=new Raw();item.disk=persistent?disk.readShared(diskKey,()->!closed&&disk.epoch()==epoch):CompletableFuture.completedFuture(null);raw.put(key,item);misses.increment();}
            else hits.increment();
        }
        try(var phase=WorldgenProfiler.scope(Phase.TREE_REGION_READ)){
            CachePause.waitFor(item.disk);
            var read=item.disk;var stored=WorldgenProfiler.await(read::join);
            boolean owner;
            synchronized(this){owner=!item.producing&&!item.result.isDone();if(owner)item.producing=true;}
            if(owner)try(var guard=CachePause.producing();var flight=item.result.build(Kind.TREE_REGION)){
                Map<BlockPos,BlockState> data;
                if(stored!=null&&stored.treeRegion()!=null){data=stored.treeRegion();diskHits.increment();}
                else {
                    data=WorldgenProfiler.measure(Phase.TREE_REGION_GENERATE,()->Map.copyOf(generate.get().blocks()));generated.increment();
                    if(persistent&&!closed&&disk.epoch()==epoch)disk.write(diskKey,epoch,TileCacheData.trees(data),null);
                }
                synchronized(this){if(raw.get(key)==item){item.bytes=128+96L*data.size();bytes+=item.bytes;trim();}}
                item.result.complete(data);synchronized(this){trim();}
            }catch(Throwable failure){synchronized(this){if(raw.remove(key,item))bytes-=item.bytes;}item.result.completeExceptionally(failure);}
            return owner?item.result.join():item.result.read(Kind.TREE_REGION,key);
        }
    }

    /** All inputs are world-space; one canonical 64-block spatial region owns each tree face. */
    public TileMesh mesh(TileKey region,ExistingTreeBlocks existing,DetachedDecorationSampler sampler,WorldTerrainSampler terrain,
                         boolean structures,LodSettings.ScratchTerrain scratch,boolean opaque,boolean binary,
                         Map<BlockPos,BlockState> structureBlocks,BooleanSupplier cancelled,BooleanSupplier stopped) {
        var excluded=new HashSet<BlockPos>();
        for(var pos:structureBlocks.keySet())if(inside(region,pos))excluded.add(pos);
        var key=new MeshKey(region,existing.fingerprint(),structures,scratch,opaque,binary,TextureMaterial.revision(),LodSettings.get().biomeBlendMaxLod(),Set.copyOf(excluded));
        Mesh item;
        synchronized(this){item=meshes.get(key);}
        if(item!=null){meshHits.increment();try(var phase=WorldgenProfiler.scope(Phase.TREE_MESH_HIT)){return item.result.read(Kind.TREE_MESH,key);}}

        var blocks=new HashMap<BlockPos,BlockState>();
        if(!existing.covers(region.originX(),region.originZ(),region.originX()+63,region.originZ()+63)){
            int margin=DetachedDecorationSampler.TREE_WRITE_MARGIN,size=DetachedDecorationSampler.TREE_REGION_BLOCKS;
            for(int z=Math.floorDiv(region.originZ()-margin,size);z<=Math.floorDiv(region.originZ()+63+margin,size);z++)
                for(int x=Math.floorDiv(region.originX()-margin,size);x<=Math.floorDiv(region.originX()+63+margin,size);x++){
                    check(cancelled);var source=new TileKey(x,z,1,2);
                    if(existing.covers(Math.max(region.originX(),source.originX()-margin),Math.max(region.originZ(),source.originZ()-margin),
                        Math.min(region.originX()+63,source.originX()+size+margin-1),Math.min(region.originZ()+63,source.originZ()+size+margin-1)))continue;
                    var data=raw(source,structures,scratch,()->sampler.generateTreeRegion(source,structures,stopped));
                    try(var phase=WorldgenProfiler.scope(Phase.TREE_FILTER)){
                        for(var block:data.entrySet())if(inside(region,block.getKey())&&!existing.contains(block.getKey()))blocks.put(block.getKey(),block.getValue());
                    }
                }
        }
        try(var phase=WorldgenProfiler.scope(Phase.TREE_FILTER)){
            existing.addTo(blocks,region.originX()-1,region.originZ()-1,region.originX()+64,region.originZ()+64,cancelled);blocks.keySet().removeAll(excluded);
        }
        // Resolve yielding surface dependencies before claiming the mesh producer.
        var colors=new HashMap<Long,Integer>();
        for(var block:blocks.entrySet())if(block.getValue().is(net.minecraft.tags.BlockTags.LEAVES)){
            check(cancelled);var pos=block.getKey();long column=net.minecraft.world.level.ChunkPos.pack(pos.getX(),pos.getZ());
            if(!colors.containsKey(column))colors.put(column,terrain.sample(pos.getX(),pos.getZ(),1).foliageColor());
        }
        boolean owner=false;
        synchronized(this){if(closed)throw new CancellationException();item=meshes.get(key);if(item==null){item=new Mesh();meshes.put(key,item);owner=true;}else meshHits.increment();}
        if(owner)try(var guard=CachePause.producing();var flight=item.result.build(Kind.TREE_MESH);var phase=WorldgenProfiler.scope(Phase.TREE_MESH)){
            var result=new DecorationMeshBuilder().buildTrees(region,blocks,(x,z)->colors.getOrDefault(net.minecraft.world.level.ChunkPos.pack(x,z),0xffffff),opaque,stopped,binary,TileMesh.Format.PACKED_QUADS);
            synchronized(this){if(meshes.get(key)==item){item.bytes=result.heapBytes()+128+32L*key.excluded().size();bytes+=item.bytes;trim();}}
            item.result.complete(result);meshBuilds.increment();synchronized(this){trim();}
        }catch(Throwable failure){synchronized(this){if(meshes.remove(key,item))bytes-=item.bytes;}item.result.completeExceptionally(failure);}
        return owner?item.result.join():item.result.read(Kind.TREE_MESH,key);
    }
    private static boolean inside(TileKey region,BlockPos pos){return pos.getX()>=region.originX()-1&&pos.getX()<=region.originX()+64&&pos.getZ()>=region.originZ()-1&&pos.getZ()<=region.originZ()+64;}
    private static void check(BooleanSupplier cancelled){if(cancelled.getAsBoolean())throw new CancellationException();}
    private void trim(){
        long limit=limit();var ri=raw.entrySet().iterator();while(bytes>limit&&ri.hasNext()){var item=ri.next().getValue();if(item.result.isDone()){bytes-=item.bytes;ri.remove();}}
        var mi=meshes.entrySet().iterator();while(bytes>limit&&mi.hasNext()){var item=mi.next().getValue();if(item.result.isDone()){bytes-=item.bytes;mi.remove();}}
    }
    public synchronized void invalidate(long chunk){
        var pos=net.minecraft.world.level.ChunkPos.unpack(chunk);var it=meshes.entrySet().iterator();
        while(it.hasNext()){var entry=it.next();var region=entry.getKey().region();if(region.originX()<=pos.getMaxBlockX()&&region.originX()+64>pos.getMinBlockX()&&region.originZ()<=pos.getMaxBlockZ()&&region.originZ()+64>pos.getMinBlockZ()){bytes-=entry.getValue().bytes;it.remove();}}
    }
    public synchronized void close(){closed=true;for(var item:raw.values())item.result.completeExceptionally(new CancellationException());for(var item:meshes.values())item.result.completeExceptionally(new CancellationException());raw.clear();meshes.clear();bytes=0;}
}
