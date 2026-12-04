package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

/** Authoritative chunk snapshots with a cheap MCA location index before any NBT read. Never generates chunks. */
public final class SourceChunks implements AutoCloseable {
    private record Slot(long revision,CompletableFuture<ExistingTreeBlocks> result) {}
    private final WorldDefinition world;
    public final ExistingTreeBlocks.Storage blocks;
    public final ExistingTreeBlocks.Storage trees;
    private final Path directory;
    private final AtomicBoolean queued=new AtomicBoolean();
    private final AtomicLong metadataVersion=new AtomicLong();
    private final CompletableFuture<Void> firstLoaded=new CompletableFuture<>();
    private volatile Set<Long> loaded=Set.of(),loadedRegions=Set.of();
    private volatile CompletableFuture<Set<Long>> files;
    private volatile long nextLoaded,nextFiles;
    private volatile boolean closed;
    private final LinkedHashMap<Long,Slot> snapshots=new LinkedHashMap<>(64,.75f,true);
    private final Map<Long,CompletableFuture<BitSet>> headers=new HashMap<>();
    public SourceChunks(WorldDefinition world){
        this.world=world;
        blocks=new ExistingTreeBlocks.Storage(world,world.surfaceOnlyOverworld()?ExistingTreeBlocks.Contents.SURFACE:ExistingTreeBlocks.Contents.VOLUME);
        trees=world.surfaceOnlyOverworld()?new ExistingTreeBlocks.Storage(world):blocks;
        directory=DimensionType.getStorageFolder(world.sourceLevel().dimension(),world.sourceLevel().getServer().getWorldPath(LevelResource.ROOT)).resolve("region");
        refresh();
    }
    public long revision(){return metadataVersion.get()+blocks.revision();}
    public void refresh(){
        if(closed)return;long now=System.nanoTime();
        if(now>=nextLoaded&&queued.compareAndSet(false,true)){
            nextLoaded=now+250_000_000L;
            world.sourceLevel().getServer().execute(()->{
                try{if(closed)return;var chunks=new HashSet<Long>();var regions=new HashSet<Long>();
                    world.sourceLevel().getChunkSource().chunkMap.forEachReadyToSendChunk(chunk->{var p=chunk.getPos();chunks.add(p.pack());regions.add(ChunkPos.pack(p.x()>>5,p.z()>>5));});
                    if(!chunks.equals(loaded)){
                        if(world.terrainShape()==WorldDefinition.TerrainShape.END){
                            for(long key:loaded)if(!chunks.contains(key))blocks.chunkAvailabilityChanged(key);
                            for(long key:chunks)if(!loaded.contains(key))blocks.chunkAvailabilityChanged(key);
                        }
                        loaded=Set.copyOf(chunks);loadedRegions=Set.copyOf(regions);metadataVersion.incrementAndGet();synchronized(this){snapshots.clear();}
                    }
                    firstLoaded.complete(null);
                }catch(Throwable failure){firstLoaded.completeExceptionally(failure);}finally{queued.set(false);}
            });
        }
        synchronized(this){if(files==null||now>=nextFiles&&files.isDone()){
            nextFiles=now+5_000_000_000L;headers.clear();snapshots.clear();metadataVersion.incrementAndGet();
            files=CompletableFuture.supplyAsync(()->{
                var result=new HashSet<Long>();if(!Files.isDirectory(directory))return Set.copyOf(result);
                try(var paths=Files.list(directory)){paths.forEach(path->{var parts=path.getFileName().toString().split("\\.");if(parts.length==4&&parts[0].equals("r")&&parts[3].equals("mca"))try{result.add(ChunkPos.pack(Integer.parseInt(parts[1]),Integer.parseInt(parts[2])));}catch(NumberFormatException ignored){}});}
                catch(java.io.IOException failure){dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("FarAway could not index saved chunks at {}",directory,failure);}
                return Set.copyOf(result);
            },Util.backgroundExecutor().forName("FarAway chunk locations"));
        }}
    }
    public ExistingTreeBlocks column(int x,int z){
        refresh();await(firstLoaded);var inventory=await(files);long chunk=ChunkPos.pack(x>>4,z>>4),region=ChunkPos.pack(x>>9,z>>9);
        if(!loaded.contains(chunk)){
            if(!inventory.contains(region))return null;
            if(!await(header(region)).get(((z>>4)&31)*32+((x>>4)&31)))return null;
        }
        long revision=revision();Slot slot;
        synchronized(this){slot=snapshots.get(chunk);if(slot==null||slot.revision()!=revision){int ox=(x>>4)*16,oz=(z>>4)*16;slot=new Slot(revision,blocks.captureAsync(ox,oz,ox+15,oz+15,()->closed));snapshots.put(chunk,slot);var it=snapshots.entrySet().iterator();while(snapshots.size()>512&&it.hasNext())if(it.next().getValue().result().isDone())it.remove();}}
        var result=await(slot.result());return result.hasChunk(x,z)?result:null;
    }
    public boolean possible(TileKey tile){
        return possible(tile.originX()-tile.spacing(),tile.originZ()-tile.spacing(),tile.originX()+tile.blocks(),tile.originZ()+tile.blocks());
    }
    private synchronized CompletableFuture<BitSet> header(long region){
        return headers.computeIfAbsent(region,key->{
            var pos=ChunkPos.unpack(key);
            var path=directory.resolve("r."+pos.x()+"."+pos.z()+".mca");
            return CompletableFuture.supplyAsync(()->readHeader(path),Util.backgroundExecutor().forName("FarAway region headers"));
        });
    }
    /** Small decoration footprints need chunk-level presence even in partially explored regions. */
    public boolean containsChunks(int minX,int minZ,int maxX,int maxZ){
        if(!possible(minX,minZ,maxX,maxZ))return false;
        await(firstLoaded);
        var inventory=await(files);
        int x0=minX>>4,z0=minZ>>4,x1=maxX>>4,z1=maxZ>>4;
        var live=loaded;
        for(int rz=z0>>5;rz<=(z1>>5);rz++){
            for(int rx=x0>>5;rx<=(x1>>5);rx++){
                long region=ChunkPos.pack(rx,rz);
                var saved=inventory.contains(region)?await(header(region)):null;
                for(int z=Math.max(z0,rz*32);z<=Math.min(z1,rz*32+31);z++){
                    for(int x=Math.max(x0,rx*32);x<=Math.min(x1,rx*32+31);x++){
                        if(live.contains(ChunkPos.pack(x,z)) || (saved!=null && saved.get((z&31)*32+(x&31))))return true;
                    }
                }
            }
        }
        return false;
    }
    public boolean possible(int x0,int z0,int x1,int z1){
        refresh();var inventory=files;if(!firstLoaded.isDone()||inventory==null||!inventory.isDone())return true;
        int minX=Math.floorDiv(x0,512),minZ=Math.floorDiv(z0,512),maxX=Math.floorDiv(x1,512),maxZ=Math.floorDiv(z1,512);
        for(long key:loadedRegions){var p=ChunkPos.unpack(key);if(p.x()>=minX&&p.x()<=maxX&&p.z()>=minZ&&p.z()<=maxZ)return true;}
        for(long key:inventory.getNow(Set.of())){var p=ChunkPos.unpack(key);if(p.x()>=minX&&p.x()<=maxX&&p.z()>=minZ&&p.z()<=maxZ)return true;}
        return false;
    }
    public static BitSet readHeader(Path path){
        var bits=new BitSet(1024);var buffer=ByteBuffer.allocate(4096).order(ByteOrder.BIG_ENDIAN);
        try(var channel=FileChannel.open(path,StandardOpenOption.READ)){while(buffer.hasRemaining()){if(channel.read(buffer)<0)break;}buffer.flip();for(int i=0;buffer.remaining()>=4;i++){int location=buffer.getInt();if((location>>>8)>=2&&(location&255)!=0)bits.set(i);}}
        catch(java.io.IOException ignored){}return bits;
    }
    private static <T> T await(CompletableFuture<T> result){CachePause.waitFor(result);return dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.await(result::join);}
    public void close(){closed=true;blocks.clear();if(trees!=blocks)trees.clear();firstLoaded.completeExceptionally(new CancellationException());synchronized(this){snapshots.clear();headers.clear();}}
}
