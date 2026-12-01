package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.util.Util;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/** Tree-bearing sections from live chunks and the current world's completed chunk saves. */
public final class ExistingTreeBlocks {
    private static final java.util.concurrent.atomic.AtomicLong SNAPSHOTS=new java.util.concurrent.atomic.AtomicLong();
    private record Chunk(int minY,LevelChunkSection[] sections,long version) {}
    private static final Map<ServerLevel,java.util.List<java.lang.ref.WeakReference<Storage>>> OWNERS=new java.util.WeakHashMap<>();
    public static void changed(net.minecraft.world.level.Level level,BlockPos pos,BlockState old,BlockState state) {
        if(!(level instanceof ServerLevel server)||old==null||old==state)return;
        var targets=new java.util.ArrayList<Storage>();
        synchronized(OWNERS){var list=OWNERS.get(server);if(list!=null)list.removeIf(ref->{var storage=ref.get();if(storage!=null)targets.add(storage);return storage==null;});}
        for(var storage:targets)if(storage.whole||isTree(old)||isTree(state))storage.invalidate(ChunkPos.pack(pos.getX()>>4,pos.getZ()>>4));
    }
    private final Map<Long,Chunk> chunks;

    private ExistingTreeBlocks(Map<Long,Chunk> chunks) { this.chunks=chunks; }

    /** A completed snapshot with zero tree sections still overrides simulated trees. */
    public static final class Storage {
        private static final int CACHE_LIMIT=512;
        private static final long MISS_TTL_NS=5_000_000_000L;
        private static final long HIT_TTL_NS=30_000_000_000L;
        private record Read(CompletableFuture<Optional<Chunk>> future,long created) {}
        private final ServerLevel level;
        private final PalettedContainerFactory containers;
        private final LinkedHashMap<Long,Read> cache=new LinkedHashMap<>(64,.75f,true);
        private final AtomicBoolean readFailureLogged=new AtomicBoolean();
        private final boolean whole;
        private final java.util.concurrent.atomic.AtomicLong revision=new java.util.concurrent.atomic.AtomicLong();
        private record Live(CompletableFuture<Chunk> future,long created) {}
        private record Snapshot(java.lang.ref.WeakReference<net.minecraft.world.level.chunk.LevelChunk> source,long revision,Chunk chunk) {}
        private final LinkedHashMap<Long,Live> live=new LinkedHashMap<>(64,.75f,true);
        private final LinkedHashMap<Long,Snapshot> snapshots=new LinkedHashMap<>(64,.75f,true);
        private final Map<Long,CompletableFuture<Chunk>> pendingLive=new LinkedHashMap<>();
        private final java.util.Set<Long> dirty=java.util.concurrent.ConcurrentHashMap.newKeySet();
        private boolean liveScheduled;
        private volatile boolean closed;

        public Storage(WorldDefinition world) {
            this(world,false);
        }
        public Storage(WorldDefinition world,boolean whole) {
            this.whole=whole;
            level=world.sourceLevel();
            containers=PalettedContainerFactory.create(world.registries());
            synchronized(OWNERS){OWNERS.computeIfAbsent(level,ignored->new java.util.ArrayList<>()).add(new java.lang.ref.WeakReference<>(this));}
        }

        public ExistingTreeBlocks capture(int minX,int minZ,int maxX,int maxZ,BooleanSupplier cancelled) {
            var future=captureAsync(minX,minZ,maxX,maxZ,cancelled);CachePause.waitFor(future);return WorldgenProfiler.await(future::join);
        }
        public CompletableFuture<ExistingTreeBlocks> captureAsync(int minX,int minZ,int maxX,int maxZ,BooleanSupplier cancelled) {
            check(cancelled);
            var work=WorldgenProfiler.activeWork();long liveStart=System.nanoTime();
            var loaded=new LinkedHashMap<Long,CompletableFuture<Chunk>>();boolean schedule=false;
            synchronized(this){
                if(closed)throw new CancellationException();
                long now=System.nanoTime();
                for(int z=minZ>>4;z<=maxZ>>4;z++)for(int x=minX>>4;x<=maxX>>4;x++){
                    long key=ChunkPos.pack(x,z);var item=live.get(key);
                    if(item==null||item.future().isDone()&&now-item.created()>250_000_000L){
                        item=new Live(new CompletableFuture<>(),now);live.put(key,item);pendingLive.put(key,item.future());
                    }
                    loaded.put(key,item.future());
                }
                if(!pendingLive.isEmpty()&&!liveScheduled){liveScheduled=true;schedule=true;}
            }
            if(schedule)level.getServer().execute(this::capturePending);
            return CompletableFuture.allOf(loaded.values().toArray(CompletableFuture[]::new)).thenCompose(ignored->{
            if(work!=null)work.add(whole?Phase.SOURCE_LIVE_READ:Phase.TREE_LIVE_READ,System.nanoTime()-liveStart);
            check(cancelled);if(closed)throw new CancellationException();
            var chunks=new HashMap<Long,Chunk>();
            loaded.forEach((key,future)->{var chunk=future.getNow(null);if(chunk!=null)chunks.put(key,chunk);});
            var reads=new HashMap<Long,CompletableFuture<Optional<Chunk>>>();
            for(int z=minZ>>4;z<=maxZ>>4;z++) for(int x=minX>>4;x<=maxX>>4;x++) {
                check(cancelled);
                long key=ChunkPos.pack(x,z);
                if(chunks.containsKey(key)) {
                    synchronized(this) { cache.remove(key); }
                } else reads.put(key,read(new ChunkPos(x,z)));
            }
            long diskStart=System.nanoTime();
            return CompletableFuture.allOf(reads.values().toArray(CompletableFuture[]::new)).thenApply(ready->{
                if(work!=null&&!reads.isEmpty())work.add(whole?Phase.SOURCE_DISK_READ:Phase.TREE_DISK_READ,System.nanoTime()-diskStart);
                for(var entry:reads.entrySet()) {
                    check(cancelled);
                    entry.getValue().join().ifPresent(chunk -> chunks.put(entry.getKey(),chunk));
                }
                return new ExistingTreeBlocks(chunks);
            });
            });
        }

        private void capturePending() {
            Map<Long,CompletableFuture<Chunk>> batch;
            synchronized(this){batch=new LinkedHashMap<>(pendingLive);pendingLive.clear();liveScheduled=false;}
            for(var entry:batch.entrySet())try {
                if(closed)throw new CancellationException();
                var pos=ChunkPos.unpack(entry.getKey());var chunk=level.getChunkSource().getChunkNow(pos.x(),pos.z());
                if(chunk==null){entry.getValue().complete(null);continue;}
                long revision=chunk instanceof dev.faraway.k7q4m9.render.VanillaCoverage.ChunkBorderRevision r?(whole?r.faraway$stateRevision():r.faraway$treeRevision()):Long.MIN_VALUE;
                Snapshot old;synchronized(this){old=snapshots.get(entry.getKey());}
                if(old!=null&&old.source().get()==chunk&&revision!=Long.MIN_VALUE&&old.revision()==revision){entry.getValue().complete(old.chunk());continue;}
                var sections=new LevelChunkSection[chunk.getSections().length];
                for(int i=0;i<sections.length;i++) {
                    var section=chunk.getSection(i);
                    if(whole||hasTrees(section)) sections[i]=section.copy();
                }
                var snapshot=new Chunk(chunk.getMinY(),sections,SNAPSHOTS.incrementAndGet());
                synchronized(this){snapshots.put(entry.getKey(),new Snapshot(new java.lang.ref.WeakReference<>(chunk),revision,snapshot));trimLive();}
                entry.getValue().complete(snapshot);
            }catch(Throwable failure){entry.getValue().completeExceptionally(failure);}
        }
        private void trimLive(){
            while(snapshots.size()>CACHE_LIMIT)snapshots.remove(snapshots.keySet().iterator().next());
            var it=live.entrySet().iterator();while(live.size()>CACHE_LIMIT&&it.hasNext())if(it.next().getValue().future().isDone())it.remove();
        }
        private synchronized void invalidate(long chunk){if(closed)return;cache.remove(chunk);live.remove(chunk);snapshots.remove(chunk);dirty.add(chunk);revision.incrementAndGet();}
        public void chunkAvailabilityChanged(long chunk){invalidate(chunk);}
        public long revision(){return revision.get();}
        public boolean hasChanges(){return !dirty.isEmpty();}
        public java.util.Set<Long> drainChanges(){var result=new java.util.HashSet<Long>();for(var key:dirty)if(dirty.remove(key))result.add(key);return result;}

        private synchronized CompletableFuture<Optional<Chunk>> read(ChunkPos pos) {
            long key=pos.pack(),now=System.nanoTime();
            var old=cache.get(key);
            if(old!=null) {
                if(!old.future().isDone()) return old.future();
                long ttl=old.future().getNow(Optional.empty()).isPresent()?HIT_TTL_NS:MISS_TTL_NS;
                if(now-old.created()<ttl) return old.future();
            }
            var future=level.getChunkSource().chunkMap.read(pos)
                .thenApplyAsync(tag -> tag.flatMap(saved -> decode(pos,saved)),Util.backgroundExecutor().forName("FarAway saved trees"))
                .exceptionally(failure -> {
                    if(readFailureLogged.compareAndSet(false,true))
                        dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("FarAway could not read stored tree blocks at {}",pos,failure);
                    return Optional.empty();
                });
            cache.put(key,new Read(future,now));
            var it=cache.entrySet().iterator();
            while(cache.size()>CACHE_LIMIT && it.hasNext()) if(it.next().getValue().future().isDone()) it.remove();
            return future;
        }

        private Optional<Chunk> decode(ChunkPos pos,CompoundTag tag) {
            if(NbtUtils.getDataVersion(tag)!=SharedConstants.getCurrentVersion().dataVersion().version()
                || tag.read("Status",ChunkStatus.CODEC).orElse(ChunkStatus.EMPTY)!=ChunkStatus.FULL) return Optional.empty();
            var data=SerializableChunkData.parse(level,containers,tag);
            if(data==null || !data.chunkPos().equals(pos)) return Optional.empty();
            var sections=new LevelChunkSection[level.getSectionsCount()];
            int minSection=Math.floorDiv(level.getMinY(),16);
            for(var section:data.sectionData()) {
                int index=section.y()-minSection;
                var blocks=section.chunkSection();
                if(index>=0 && index<sections.length && (whole||hasTrees(blocks))) sections[index]=blocks;
            }
            return Optional.of(new Chunk(level.getMinY(),sections,SNAPSHOTS.incrementAndGet()));
        }

        public synchronized void clear() {closed=true;cache.clear();live.clear();snapshots.clear();for(var future:pendingLive.values())future.completeExceptionally(new CancellationException());pendingLive.clear();dirty.clear();}
    }

    private static boolean hasTrees(LevelChunkSection section) {
        return section!=null && !section.hasOnlyAir() && section.maybeHas(ExistingTreeBlocks::isTree);
    }

    public boolean contains(BlockPos pos) { return chunks.containsKey(ChunkPos.pack(pos.getX()>>4,pos.getZ()>>4)); }
    public boolean hasChunk(int x,int z){return chunks.containsKey(ChunkPos.pack(x>>4,z>>4));}
    public BlockState state(int x,int y,int z){var chunk=chunks.get(ChunkPos.pack(x>>4,z>>4));if(chunk==null)return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();int section=Math.floorDiv(y-chunk.minY(),16);if(section<0||section>=chunk.sections().length||chunk.sections()[section]==null)return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();return chunk.sections()[section].getBlockState(x&15,y&15,z&15);}
    public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> biome(int x,int y,int z){var c=chunks.get(ChunkPos.pack(x>>4,z>>4));if(c==null)return null;int i=Math.floorDiv(y-c.minY(),16);return i>=0&&i<c.sections().length&&c.sections()[i]!=null?c.sections()[i].getNoiseBiome((x>>2)&3,(y>>2)&3,(z>>2)&3):null;}
    public int topY(int x,int z){var c=chunks.get(ChunkPos.pack(x>>4,z>>4));if(c==null)throw new IllegalArgumentException("Missing source chunk");for(int i=c.sections().length-1;i>=0;i--){var section=c.sections()[i];if(section==null||section.hasOnlyAir())continue;for(int y=15;y>=0;y--)if(!section.getBlockState(x&15,y,z&15).isAir())return c.minY()+i*16+y;}return c.minY()-1;}
    public long fingerprint(){long value=0;for(var e:chunks.entrySet())value+=VegetationField.hash(e.getValue().version(),(int)(long)e.getKey(),(int)(e.getKey()>>>32));return value;}
    public long heapBytes(){long n=128+64L*chunks.size();for(var c:chunks.values()){n+=32+8L*c.sections().length;for(var section:c.sections())if(section!=null)n+=65536;}return n;}

    public boolean covers(int minX,int minZ,int maxX,int maxZ) {
        for(int z=minZ>>4;z<=maxZ>>4;z++) for(int x=minX>>4;x<=maxX>>4;x++)
            if(!chunks.containsKey(ChunkPos.pack(x,z))) return false;
        return true;
    }

    public void addTo(Map<BlockPos,BlockState> output,int minX,int minZ,int maxX,int maxZ,BooleanSupplier cancelled) {
        for(var item:chunks.entrySet()) {
            var pos=ChunkPos.unpack(item.getKey());
            var chunk=item.getValue();
            for(int i=0;i<chunk.sections().length;i++) {
                check(cancelled);
                var section=chunk.sections()[i];
                if(section==null) continue;
                int baseY=chunk.minY()+i*16;
                for(int z=Math.max(minZ,pos.getMinBlockZ());z<=Math.min(maxZ,pos.getMaxBlockZ());z++)
                    for(int x=Math.max(minX,pos.getMinBlockX());x<=Math.min(maxX,pos.getMaxBlockX());x++)
                        for(int y=0;y<16;y++) {
                            var state=section.getBlockState(x&15,y,z&15);
                            if(isTree(state)) output.put(new BlockPos(x,baseY+y,z),state);
                        }
            }
        }
    }

    private static boolean isTree(BlockState state) { return state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES); }
    private static void check(BooleanSupplier cancelled) { if(cancelled.getAsBoolean()) throw new CancellationException(); }
}
