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
        final Future<DetachedDecorationSampler.Result> result=new Future<>();
        CompletableFuture<TileCacheData> disk;
        boolean producing;long bytes;
    }
    private record MeshKey(TileKey region,long snapshot,boolean structures,LodSettings.ScratchTerrain scratch,
                           boolean opaque,boolean binary,int palette,int blend,Set<BlockPos> excluded,DetachedDecorationSampler.Vegetation vegetation,int density) {}
    private static final class Mesh {
        final Future<TileMesh> result=new Future<>();
        CompletableFuture<Void> changed=CompletableFuture.completedFuture(null);
        CompletableFuture<?> dependency;
        Preparation preparation;
        boolean busy;long bytes;
    }
    /** Incomplete shared work survives a tile yielding its worker to a cache dependency. */
    private static final class Preparation {
        final Map<BlockPos,BlockState> blocks=new HashMap<>();
        final Map<Long,Integer> colors=new HashMap<>();
        final Map<BlockPos,DetachedDecorationSampler.Plant> plants=new HashMap<>();
        final List<TileKey> sources=new ArrayList<>();
        int nextSource,nextColor;
        long[] columns;
        Preparation(TileKey region,ExistingTreeBlocks existing) {
            if(!existing.covers(region.originX(),region.originZ(),region.originX()+63,region.originZ()+63)){
                int margin=DetachedDecorationSampler.TREE_WRITE_MARGIN,size=DetachedDecorationSampler.TREE_REGION_BLOCKS;
                for(int z=Math.floorDiv(region.originZ()-margin,size);z<=Math.floorDiv(region.originZ()+63+margin,size);z++)
                    for(int x=Math.floorDiv(region.originX()-margin,size);x<=Math.floorDiv(region.originX()+63+margin,size);x++){
                        var source=new TileKey(x,z,1,2);
                        if(!existing.covers(Math.max(region.originX(),source.originX()-margin),Math.max(region.originZ(),source.originZ()-margin),
                            Math.min(region.originX()+63,source.originX()+size+margin-1),Math.min(region.originZ()+63,source.originZ()+size+margin-1)))sources.add(source);
                    }
            }
        }
        long bytes(){return 256+96L*(blocks.size()+plants.size())+48L*colors.size()+32L*sources.size()+(columns==null?0:8L*columns.length);}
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

    private DetachedDecorationSampler.Result raw(TileKey region,boolean structures,LodSettings.ScratchTerrain scratch,
                                                  DetachedDecorationSampler.Vegetation vegetation,
                                                  Supplier<DetachedDecorationSampler.Result> generate) {
        String fingerprint=identity.get();
        String scope=(fingerprint==null?"memory":fingerprint)+(vegetation.registered()?"/registered-trees-v1/":"/trees-v1/")
            +structures+"/"+scratch+(vegetation.hasPlants()?"/"+vegetation.trees()+"/"+vegetation.plants():"");
        long epoch=disk==null?0:disk.epoch();var key=new RawKey(region,structures,scratch,scope,epoch);
        boolean persistent=!vegetation.hasPlants()&&disk!=null&&fingerprint!=null&&LodSettings.diskCache().enabled();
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
                DetachedDecorationSampler.Result data;
                if(stored!=null&&stored.treeRegion()!=null){data=new DetachedDecorationSampler.Result(stored.treeRegion(),0,0);diskHits.increment();}
                else {
                    data=WorldgenProfiler.measure(Phase.TREE_REGION_GENERATE,generate);generated.increment();
                    if(persistent&&!closed&&disk.epoch()==epoch)disk.write(diskKey,epoch,TileCacheData.trees(data.blocks()),null);
                }
                synchronized(this){if(raw.get(key)==item){item.bytes=128+96L*(data.blocks().size()+data.plants().size());bytes+=item.bytes;trim();}}
                item.result.complete(data);synchronized(this){trim();}
            }catch(Throwable failure){synchronized(this){if(raw.remove(key,item))bytes-=item.bytes;}item.result.completeExceptionally(failure);}
            return owner?item.result.join():item.result.read(Kind.TREE_REGION,key);
        }
    }

    /** All inputs are world-space; one canonical 64-block spatial region owns each tree face. */
    public TileMesh mesh(TileKey region,ExistingTreeBlocks existing,DetachedDecorationSampler sampler,WorldTerrainSampler terrain,
                         boolean structures,LodSettings.ScratchTerrain scratch,boolean opaque,boolean binary,
                         Map<BlockPos,BlockState> structureBlocks,BooleanSupplier cancelled,BooleanSupplier stopped,
                         DetachedDecorationSampler.Vegetation vegetation,int density) {
        var excluded=new HashSet<BlockPos>();
        for(var pos:structureBlocks.keySet())if(inside(region,pos))excluded.add(pos);
        var key=new MeshKey(region,existing.fingerprint(),structures,scratch,opaque,binary,TextureMaterial.revision(),LodSettings.get().biomeBlendMaxLod(),Set.copyOf(excluded),vegetation,density);
        for(;;){
            check(cancelled);Mesh item;CompletableFuture<?> wait;
            synchronized(this){
                if(closed)throw new CancellationException();
                item=meshes.get(key);
                if(item==null){item=new Mesh();item.preparation=new Preparation(region,existing);meshes.put(key,item);WorldgenProfiler.count(WorldgenProfiler.Counter.TREE_PREPARATIONS,1);}
                else meshHits.increment();
                if(item.result.isDone())return item.result.read(Kind.TREE_MESH,key);
                wait=item.busy?item.changed:item.dependency!=null&&!item.dependency.isDone()?item.dependency:null;
                if(wait==null){item.busy=true;item.changed=new CompletableFuture<>();item.dependency=null;}
            }
            if(wait!=null){CachePause.waitFor(wait);var dependency=wait;WorldgenProfiler.await(dependency::join);continue;}
            try(var flight=item.result.build(Kind.TREE_MESH)){
                var progress=item.preparation;
                prepare(progress,region,existing,sampler,terrain,structures,scratch,excluded,stopped,vegetation);
                TileMesh result;
                try(var guard=CachePause.producing();var phase=WorldgenProfiler.scope(Phase.TREE_MESH)){
                    var builder=new DecorationMeshBuilder();
                    var tint=vegetation.registered()?terrain.decorationTint(progress.blocks):null;
                    result=builder.buildTrees(region,progress.blocks,
                        (x,z)->progress.colors.getOrDefault(net.minecraft.world.level.ChunkPos.pack(x,z),0xffffff),opaque,stopped,binary,
                        TileMesh.Format.PACKED_QUADS,tint==null?null:tint::resolve);
                    if(!progress.plants.isEmpty()){
                        var visible=new HashMap<BlockPos,BlockState>();
                        var context=new HashMap<>(progress.blocks);
                        for(var plant:progress.plants.entrySet()){
                            context.put(plant.getKey(),plant.getValue().state());
                            if(plant.getValue().visible(density))visible.put(plant.getKey(),plant.getValue().state());
                        }
                        result=result.append(builder.buildGroundPlants(region,visible,terrain.decorationTint(context)::resolve,stopped));
                    }
                }
                synchronized(this){
                    if(meshes.get(key)==item){bytes-=item.bytes;item.bytes=result.heapBytes()+128+32L*key.excluded().size();bytes+=item.bytes;}
                    item.preparation=null;meshBuilds.increment();
                }
                item.result.complete(result);return result;
            }catch(CachePause.Pending pending){
                synchronized(this){
                    item.dependency=pending.result();
                    if(meshes.get(key)==item){bytes-=item.bytes;item.bytes=item.preparation.bytes();bytes+=item.bytes;}
                }
                throw pending;
            }catch(Throwable failure){
                synchronized(this){if(meshes.remove(key,item))bytes-=item.bytes;}
                item.result.completeExceptionally(failure);
                return item.result.read(Kind.TREE_MESH,key);
            }finally{
                CompletableFuture<Void> wake;
                synchronized(this){item.busy=false;wake=item.changed;trim();}
                wake.complete(null);
            }
        }
    }
    private void prepare(Preparation progress,TileKey region,ExistingTreeBlocks existing,DetachedDecorationSampler sampler,
                         WorldTerrainSampler terrain,boolean structures,LodSettings.ScratchTerrain scratch,Set<BlockPos> excluded,BooleanSupplier stopped,
                         DetachedDecorationSampler.Vegetation vegetation){
        while(progress.nextSource<progress.sources.size()){
            check(stopped);var source=progress.sources.get(progress.nextSource);
            var data=raw(source,structures,scratch,vegetation,()->sampler.generateTreeRegion(source,structures,vegetation,stopped));
            try(var phase=WorldgenProfiler.scope(Phase.TREE_FILTER)){
                if(vegetation.trees())for(var block:data.blocks().entrySet())
                    if(inside(region,block.getKey())&&!existing.contains(block.getKey()))progress.blocks.put(block.getKey(),block.getValue());
                for(var plant:data.plants().entrySet())
                    if(inside(region,plant.getKey())&&!existing.contains(plant.getKey()))progress.plants.put(plant.getKey(),plant.getValue());
            }
            progress.nextSource++;
        }
        if(progress.columns==null){
            try(var phase=WorldgenProfiler.scope(Phase.TREE_FILTER)){
                if(vegetation.trees())existing.addTo(progress.blocks,region.originX()-1,region.originZ()-1,region.originX()+64,region.originZ()+64,stopped);
                progress.plants.keySet().removeAll(excluded);
                progress.blocks.keySet().removeAll(excluded);
                for(var block:progress.blocks.entrySet())if(block.getValue().is(net.minecraft.tags.BlockTags.LEAVES)){
                    var pos=block.getKey();
                    progress.colors.merge(net.minecraft.world.level.ChunkPos.pack(pos.getX(),pos.getZ()),pos.getY(),Math::min);
                }
                progress.columns=progress.colors.keySet().stream().mapToLong(Long::longValue).toArray();
            }
        }
        while(progress.nextColor<progress.columns.length){
            check(stopped);long column=progress.columns[progress.nextColor];var pos=net.minecraft.world.level.ChunkPos.unpack(column);
            progress.colors.put(column,terrain.treeFoliage(pos.x(),progress.colors.get(column),pos.z()));progress.nextColor++;
        }
    }
    private static boolean inside(TileKey region,BlockPos pos){return pos.getX()>=region.originX()-1&&pos.getX()<=region.originX()+64&&pos.getZ()>=region.originZ()-1&&pos.getZ()<=region.originZ()+64;}
    private static void check(BooleanSupplier cancelled){if(cancelled.getAsBoolean())throw new CancellationException();}
    private void trim(){
        long limit=limit();var ri=raw.entrySet().iterator();while(bytes>limit&&ri.hasNext()){var item=ri.next().getValue();if(item.result.isDone()){bytes-=item.bytes;ri.remove();}}
        var mi=meshes.entrySet().iterator();while(bytes>limit&&mi.hasNext()){var item=mi.next().getValue();if(!item.busy&&item.result.isDone()){bytes-=item.bytes;mi.remove();}}
        // Under pressure unfinished preparations can be discarded; callers await their dependency/change signal, never this unfinished result.
        mi=meshes.entrySet().iterator();while(bytes>limit&&mi.hasNext()){var item=mi.next().getValue();if(!item.busy&&!item.result.isDone()){bytes-=item.bytes;mi.remove();}}
    }
    public synchronized void invalidate(long chunk){
        var pos=net.minecraft.world.level.ChunkPos.unpack(chunk);var it=meshes.entrySet().iterator();
        while(it.hasNext()){var entry=it.next();var region=entry.getKey().region();if(region.originX()<=pos.getMaxBlockX()&&region.originX()+64>pos.getMinBlockX()&&region.originZ()<=pos.getMaxBlockZ()&&region.originZ()+64>pos.getMinBlockZ()){bytes-=entry.getValue().bytes;it.remove();}}
    }
    public synchronized void close(){closed=true;for(var item:raw.values())item.result.completeExceptionally(new CancellationException());for(var item:meshes.values()){item.result.completeExceptionally(new CancellationException());item.changed.completeExceptionally(new CancellationException());}raw.clear();meshes.clear();bytes=0;}
}
