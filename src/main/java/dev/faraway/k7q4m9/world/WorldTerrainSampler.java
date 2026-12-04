package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;
import dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Kind;
import dev.faraway.k7q4m9.client.LodSettings.ScratchTerrain;

import dev.faraway.k7q4m9.client.FarAwayClient;
import dev.faraway.k7q4m9.client.LodSettings;
import dev.faraway.k7q4m9.lod.mesh.TextureMaterial;
import dev.faraway.k7q4m9.mixin.NoiseGeneratorAccess;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseRouterData;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;
import dev.faraway.k7q4m9.world.NoiseColumns.SelectedSurfaceColumns;
import dev.faraway.k7q4m9.world.StructureIndex.StructureSampler;

/** Worker-owned surface sampling using the active world's generator. */
public final class WorldTerrainSampler implements SurfaceGridSampler {
    private static final int FULL_SURFACE_SPACING=4;
    // The native surface lake has a footprint smaller than one chunk.
    private static final int LAKE_MAX_SPACING=8;
    private static final int FIRST_SPARSE_SPACING=8;
    private final WorldDefinition world;
    private final Shared shared;
    private final BiomeManager biomes;
    private final BiomeResolver biomeResolver;
    private final Registry<Biome> biomeRegistry;
    private final WorldGenerationContext generationContext;
    private final NoiseColumns noiseColumns;
    private final DensitySamplerSet materialSamplers;
    private final DensitySampler.Bound terrainEnvelope;
    private VulkanSurfaceHeights.Heights gpuGrid;
    private final Surface flat;
    private final SurfaceSample empty;
    private static final int BIOME_BLEND_RADIUS=2;
    private final Map<Integer,VegetationField.Profile> profiles=new HashMap<>();
    private final Map<Long,Holder<Biome>> zoomBiomes=new LinkedHashMap<>(1024,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long,Holder<Biome>> entry) { return size()>32768; }
    };
    private final Map<Long,Holder<Biome>> quartBiomes=new LinkedHashMap<>(512,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long,Holder<Biome>> entry) { return size()>8192; }
    };
    private final Map<Long,Tints> tints=new LinkedHashMap<>(1024,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long,Tints> entry) { return size()>8192; }
    };
    private final Map<Long,List<StructureStart>> adaptations=new HashMap<>();
    private final Map<Long,Map<Long,Surface>> lakeColumns=new HashMap<>();
    private final NoiseColumns.Scan blockScan=new NoiseColumns.Scan();
    private final boolean[] batchNeeded=new boolean[16];
    private final it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<SurfaceSample> columnContext=new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<>();
    private long sourceRevision=-1,lastSourceChunk=Long.MIN_VALUE;
    private ExistingTreeBlocks lastSource;
    private boolean adaptTerrain;
    private boolean selectedSurface;
    private ScratchTerrain scratchTerrain=ScratchTerrain.OFF;
    private ChunkKey lastChunkKey;
    private Surface[] lastChunk;
    private ProfileKey lastProfileKey;
    private SurfaceProfile lastProfile;
    private long lastSelectedChunk;
    private boolean selectedChunkRead;
    private int lastSelectedSpacing;
    private Surface[] lastSelected;
    private ProtoChunk gradients;
    private int gradientOriginX,gradientOriginZ;

    record Surface(SurfaceSample sample,BlockState state) {}
    record ChunkKey(long chunk,boolean adapted,boolean onDemand,int spacing) {
        ChunkKey(long chunk,boolean adapted,boolean onDemand){this(chunk,adapted,onDemand,1);}
        ChunkKey(long chunk,boolean adapted) { this(chunk,adapted,false); }
        @Override public String toString() { return "chunk "+ChunkPos.unpack(chunk)+(adapted?" adapted":"")+(onDemand?" on-demand":""); }
    }
    private record SelectedChunk(NoiseColumns.Column[] columns,Surface[] surfaces) {}
    private record Tints(int grass,int water,int foliage) {}
    private record ProfileKey(long chunk,boolean adapted,boolean lakes) {}
    private record TintKey(long chunk,int y) {}
    /** Seed-based placement surface. Live chunk edits are sampled separately and never enter this cache. */
    private static final class SurfaceProfile {
        final Surface[] surfaces;
        final java.util.concurrent.atomic.AtomicReferenceArray<SurfaceSample> blended=new java.util.concurrent.atomic.AtomicReferenceArray<>(256);
        SurfaceProfile(Surface[] surfaces){this.surfaces=surfaces;}
    }
    private static final class TintGrid {
        final java.util.concurrent.atomic.AtomicReferenceArray<Tints> raw=new java.util.concurrent.atomic.AtomicReferenceArray<>(400);
        final java.util.concurrent.atomic.AtomicReferenceArray<Tints> blended=new java.util.concurrent.atomic.AtomicReferenceArray<>(256);
    }

    public static final class Shared {
        private final SurfaceSampleCache sparse=new SurfaceSampleCache();
        private final SurfaceSampleCache envelopeSamples=new SurfaceSampleCache();
        private final int blendMaxLod;
        private boolean nativeColumns=true;
        private final WorldDefinition.StableBiomes stableBiomes;
        private final WorldgenExecution execution;
        private final VulkanSurfaceHeights vulkan;
        private final ChunkCache<ChunkKey,Surface[]> dense=new ChunkCache<>(Kind.DENSE_SURFACE,256);
        private final ChunkCache<ProfileKey,SurfaceProfile> profiles=new ChunkCache<>(Kind.SURFACE_PROFILE,
            () -> Math.clamp(LodSettings.toBytes(LodSettings.effectiveHeapGiB())/(32*65536L),64,4096));
        private final ChunkCache<TintKey,TintGrid> tints=new ChunkCache<>(Kind.BIOME_TINT,
            () -> Math.clamp(LodSettings.toBytes(LodSettings.effectiveHeapGiB())/(64*16384L),64,2048));
        private final ChunkCache<ChunkKey,SelectedChunk> selected=new ChunkCache<>(Kind.SELECTED_SURFACE,256);
        private final ChunkCache<ChunkKey,ProtoChunk> netherChunks;
        private final EndTerrainSampler endTerrain;
        private final Supplier<Boolean> selectedSurfaceSupported;
        private final boolean moddedBiomes;
        private final ChunkCache<ChunkKey,Set<Holder<Biome>>> vegetationBiomes=new ChunkCache<>(Kind.VEGETATION_BIOMES,2048);
        private final StructureIndex structureIndex;
        private final PalettedContainerFactory containers;
        private final SurfaceLavaLakes lakes;
        private final Supplier<List<FeatureSorter.StepFeatureData>> features;
        private final SourceChunks sources;

        public Shared(WorldDefinition world,BooleanSupplier closed) {
            this(world,closed,LodSettings.get().biomeBlendMaxLod(),true);
        }

        public Shared(WorldDefinition world,BooleanSupplier closed,int blendMaxLod,boolean gpuSampling) {

            stableBiomes=new WorldDefinition.StableBiomes(world);
            this.blendMaxLod=blendMaxLod;
            this.execution=new WorldgenExecution(closed,gpuSampling);
            sources=world.terrainShape()==WorldDefinition.TerrainShape.NETHER?null:new SourceChunks(world);
            endTerrain=world.terrainShape()==WorldDefinition.TerrainShape.END?new EndTerrainSampler(world,closed):null;
            netherChunks=world.terrainShape()==WorldDefinition.TerrainShape.NETHER?new ChunkCache<>(Kind.DENSE_SURFACE,64):null;
            selectedSurfaceSupported=com.google.common.base.Suppliers.memoize(() -> stableBiomes.supported&&world.stockOverworld());
            vulkan=gpuSampling && Boolean.getBoolean("faraway.vulkanSurface") && !Boolean.getBoolean("faraway.exactSeedSurface")
                && selectedSurfaceSupported.get()?new VulkanSurfaceHeights(()->world.randomState()
                    .samplersWithContext(SamplerContext.builder().enableCaches().build()).get(world.registries()
                    .lookupOrThrow(Registries.DENSITY_FUNCTION).getOrThrow(NoiseRouterData.OVERWORLD_FUNCTIONS.slopedCheese()).value()),
                    world.heights().getMinY(),world.heights().getMaxY()):null;
            moddedBiomes=world.generator().getBiomeSource().possibleBiomes().stream().anyMatch(VegetationField::moddedBiome);
            structureIndex=world.detachedDecorations()?new StructureIndex(world,closed):null;
            containers=world.detachedDecorations()?PalettedContainerFactory.create(world.registries()):null;
            features=com.google.common.base.Suppliers.memoize(() -> FeatureSorter.buildFeaturesPerStep(
                List.copyOf(world.generator().getBiomeSource().possibleBiomes()),
                biome -> world.generator().getBiomeGenerationSettings(biome).features(),true));
            lakes=world.mode()==WorldDefinition.Mode.NOISE_BASED?new SurfaceLavaLakes(world,closed,features):null;
        }

        public StructureIndex structureIndex() { return structureIndex; }
        public SourceChunks sources(){return sources;}
        public boolean registeredTrees(LodSettings.TreeGeneration mode) {
            return mode==LodSettings.TreeGeneration.BIOME_FEATURES || mode==LodSettings.TreeGeneration.AUTO && moddedBiomes;
        }
        public boolean groundPlants(LodSettings.GroundPlants mode) {
            return mode==LodSettings.GroundPlants.ALL_BIOMES || mode==LodSettings.GroundPlants.MODDED_BIOMES && moddedBiomes;
        }
        public void close(){execution.close();if(vulkan!=null)vulkan.close();if(sources!=null)sources.close();if(endTerrain!=null)endTerrain.close();profiles.clear();tints.clear();dense.clear();selected.clear();}
        public void expire(long now) { sparse.expire(now);envelopeSamples.expire(now); }
        public String status() { return execution.status()+" "+sparse.status()+" "+profiles.status("surfaceProfiles")+" "+tints.status("tintGrids")
            +(sources==null?"":" "+sources.blocks.status()+(sources.trees==sources.blocks?"":" "+sources.trees.status()))
            +(vulkan==null?"":vulkan.status()); }
    }

    /** Deduplicates in-flight builds and bounds retained snapshots. */
    static final class ChunkCache<K,V> {
        private static final class Entry<V> {
            final dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Future<V> result=new dev.faraway.k7q4m9.diagnostics.WorldgenCacheProfile.Future<>();
            java.util.concurrent.CompletableFuture<?> dependency;
            java.util.concurrent.CompletableFuture<Void> changed=new java.util.concurrent.CompletableFuture<>();
            boolean busy;
        }
        private final LinkedHashMap<K,Entry<V>> entries=new LinkedHashMap<>(64,.75f,true);
        private final Kind kind;
        private final java.util.function.IntSupplier limit;
        private final java.util.concurrent.atomic.LongAdder builds=new java.util.concurrent.atomic.LongAdder(),hits=new java.util.concurrent.atomic.LongAdder(),evictions=new java.util.concurrent.atomic.LongAdder();
        ChunkCache(Kind kind,int limit){this(kind,()->limit);}
        ChunkCache(Kind kind,java.util.function.IntSupplier limit){this.kind=kind;this.limit=limit;}
        synchronized void clear(){for(var entry:entries.values()){entry.result.cancel(false);entry.changed.complete(null);}entries.clear();}
        synchronized String status(String name){return name+"{entries="+entries.size()+", builds="+builds.sum()+", hits="+hits.sum()+", evicted="+evictions.sum()+"}";}
        synchronized V ready(K key){var entry=entries.get(key);return entry==null||!entry.result.isDone()||entry.result.isCompletedExceptionally()?null:entry.result.getNow(null);}
        V get(K key,Callable<V> build) {
            Entry<V> entry;
            synchronized(this){entry=entries.get(key);if(entry==null){entry=new Entry<>();entries.put(key,entry);builds.increment();}else hits.increment();}
            for(;;) {
                boolean owner=false;java.util.concurrent.CompletableFuture<?> signal;
                synchronized(this){
                    if(entry.result.isDone())return entry.result.read(kind,key);
                    if(!entry.busy && (entry.dependency==null||entry.dependency.isDone())){entry.busy=true;entry.dependency=null;owner=true;}
                    signal=entry.dependency!=null?entry.dependency:entry.changed;
                }
                if(owner) {
                    try(var profile=entry.result.build(kind)) {
                        // Use this caller's sampler, never a closure retained from another worker.
                        V value=build.call();entry.result.complete(value);
                        synchronized(this){var it=entries.entrySet().iterator();while(entries.size()>limit.getAsInt()&&it.hasNext()){var e=it.next();if(e.getValue()!=entry&&e.getValue().result.isDone()){it.remove();evictions.increment();}}}
                        return value;
                    }catch(CachePause.Pending pending){synchronized(this){entry.dependency=pending.result();}throw pending;}
                    catch(Throwable failure){entry.result.completeExceptionally(failure);synchronized(this){entries.remove(key,entry);}if(failure instanceof RuntimeException r)throw r;if(failure instanceof Error e)throw e;throw new IllegalStateException(failure);}
                    finally{synchronized(this){entry.busy=false;entry.changed.complete(null);entry.changed=new java.util.concurrent.CompletableFuture<>();}}
                }
                CachePause.waitFor(signal);
                try{signal.get();}catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new CancellationException();}catch(ExecutionException failure){throw new IllegalStateException(failure.getCause());}
            }
        }
    }

    public WorldTerrainSampler(WorldDefinition world,Shared shared) {
        this.world=world;
        this.shared=shared;
        selectedSurface=LodSettings.get().generation().selectedSurface() && shared.selectedSurfaceSupported.get();
        biomeResolver=world.mode()==WorldDefinition.Mode.LOADED_CHUNKS?null:shared.stableBiomes.resolver(world);
        biomes=biomeResolver==null?null:new BiomeManager(this::noiseBiome,BiomeManager.obfuscateSeed(world.seed()));
        biomeRegistry=world.registries().lookupOrThrow(Registries.BIOME);
        boolean noise=world.mode()==WorldDefinition.Mode.NOISE_BASED;
        generationContext=noise?new WorldGenerationContext(world.generator(),world.heights()):null;
        noiseColumns=noise?new NoiseColumns(world,shared.execution):null;
        materialSamplers=noise?world.randomState().samplersWithContext(SamplerContext.builder().enableCaches().build()):null;
        terrainEnvelope=!Boolean.getBoolean("faraway.exactSeedSurface") && shared.selectedSurfaceSupported.get()?materialSamplers.get(world.registries()
            .lookupOrThrow(Registries.DENSITY_FUNCTION).getOrThrow(NoiseRouterData.OVERWORLD_FUNCTIONS.slopedCheese()).value()):null;
        empty=new SurfaceSample((short)minY(),(short)0,0,0,0,false,false,0,0);
        if(world.mode()==WorldDefinition.Mode.SUPERFLAT) {
            var column=world.generator().getBaseColumn(0,0,world.heights(),world.randomState());
            flat=describe(0,0,scanBlocks(maxY(),column::getBlock),false,null);
        } else flat=null;
    }

    public void prepare(boolean structures) {
        prepare(structures,LodSettings.get().generation());
    }

    public void prepare(boolean structures,ScratchTerrain scratchTerrain) {
        prepare(structures,scratchTerrain,LodSettings.get().generation().selectedSurface());
    }

    public void prepare(boolean structures,LodSettings.GenerationOptions options) {
        treeGeneration=options.vegetation().trees();
        prepare(structures,options.scratchTerrain(),options.selectedSurface());
    }

    private void prepare(boolean structures,ScratchTerrain scratchTerrain,boolean selectedSurface) {
        gpuGrid=null;
        if(adaptTerrain!=(structures&&noiseColumns!=null)||this.scratchTerrain!=scratchTerrain||this.selectedSurface!=(selectedSurface&&shared.selectedSurfaceSupported.get())){
            columnContext.clear();lastChunkKey=null;lastProfileKey=null;lastProfile=null;selectedChunkRead=false;
            adaptations.clear();lakeColumns.clear();
        }
        adaptTerrain=structures && noiseColumns!=null;
        this.scratchTerrain=scratchTerrain;
        this.selectedSurface=selectedSurface && shared.selectedSurfaceSupported.get();
        if(adaptations.size()>2048)adaptations.clear();
        if(lakeColumns.size()>512)lakeColumns.clear();
    }

    boolean terrainAdapted() { return adaptTerrain; }
    public ScratchTerrain scratchTerrainMode() { return scratchTerrain; }

    public static boolean resumableSurface(WorldDefinition world,int spacing) {
        return world.mode()==WorldDefinition.Mode.NOISE_BASED && spacing<=16;
    }
    List<FeatureSorter.StepFeatureData> featureSteps() { return shared.features.get(); }

    Set<Holder<Biome>> vegetationBiomes(ChunkPos pos) {
        return shared.vegetationBiomes.get(new ChunkKey(pos.pack(),false),() -> {
            if(terrainEnvelope!=null){
                // Tree placement only needs candidate biomes around the exposed ground.
                // Each quadrant samples its four biome columns at the local surface elevation.
                var present=new java.util.HashSet<Holder<Biome>>();
                for(int z=0;z<16;z+=8)for(int x=0;x<16;x+=8){
                    int bx=pos.getMinBlockX()+x,bz=pos.getMinBlockZ()+z;
                    int y=envelopeHeight(bx+4,bz+4,null)>>2;
                    for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++)
                        present.add(noiseBiome((bx>>2)+dx,y,(bz>>2)+dz));
                }
                return Set.copyOf(present);
            }
            var chunk=new ProtoChunk(pos,UpgradeData.EMPTY,world.heights(),shared.containers,null);
            WorldgenProfiler.await(() -> world.generator().createBiomes(world.randomState(),Blender.empty(),null,chunk).join());
            var present=new java.util.HashSet<Holder<Biome>>();
            for(var section:chunk.getSections()) section.getBiomes().getAll(present::add);
            present.retainAll(world.generator().getBiomeSource().possibleBiomes());
            return Set.copyOf(present);
        });
    }

    @Override public long seed() { return world.seed(); }
    @Override public int seaLevel() { return world.generator().getSeaLevel(); }
    @Override public int minY() { return world.heights().getMinY(); }
    @Override public int maxY() { return world.heights().getMaxY(); }

    private final Map<Integer,VegetationField.Profile> registeredProfiles=new HashMap<>();
    private LodSettings.TreeGeneration treeGeneration=LodSettings.TreeGeneration.AUTO;

    public boolean registeredTrees(LodSettings.TreeGeneration mode) {
        return shared.registeredTrees(mode);
    }

    @Override public VegetationField.Profile vegetationProfile(int biomeId) {
        if(!world.detachedDecorations()) return VegetationField.EMPTY_PROFILE;
        if(registeredTrees(treeGeneration))
            return registeredProfiles.computeIfAbsent(biomeId,id -> VegetationField.profile(world,id,true));
        return profiles.computeIfAbsent(biomeId,id -> VegetationField.profile(world,id));
    }

    @Override public SurfaceSample[] sampleRegion(int ox,int oz,int width,int depth,int spacing,BooleanSupplier cancelled) {
        if(width<1 || depth<1 || spacing<1) throw new IllegalArgumentException("Invalid surface grid");
        if(world.mode()==WorldDefinition.Mode.LOADED_CHUNKS) return loadedRegion(ox,oz,width,depth,spacing,cancelled);
        var result=new SurfaceSample[Math.multiplyExact(width,depth)];
        if(flat!=null&&shared.sources==null) {
            check(cancelled);
            Arrays.fill(result,flat.sample());
            return result;
        }

        prepareHeightGrid(ox,oz,width,depth,spacing);
        if(spacing==1&&noiseColumns!=null&&flat==null){fillUnitRegion(result,ox,oz,width,0,0,width,depth,cancelled);return result;}
        boolean batched=terrainEnvelope==null && spacing>FULL_SURFACE_SPACING && spacing<=16;
        int side=batched?4:1;
        for(int z=0;z<depth;z+=side) for(int x=0;x<width;x+=side) {
            check(cancelled);
            if(batched) fillBatch(result,ox,oz,width,x,z,Math.min(side,width-x),Math.min(side,depth-z),spacing,cancelled);
            else result[z*width+x]=sample(ox+x*spacing,oz+z*spacing,spacing);
        }
        return result;
    }

    private void fillBatch(SurfaceSample[] output,int ox,int oz,int stride,int x0,int z0,int width,int depth,int spacing,BooleanSupplier cancelled) {
        var needed=batchNeeded;Arrays.fill(needed,false);
        WorldgenProfiler.count(WorldgenProfiler.Counter.BATCH_GROUPS,1);
        boolean missing=false;
        for(int z=0;z<depth;z++) for(int x=0;x<width;x++) {
            if(output[(z0+z)*stride+x0+x]!=null)continue;
            int wx=ox+(x0+x)*spacing,wz=oz+(z0+z)*spacing;
            var base=knownSurface(wx,wz,spacing);
            if(base==null) {
                needed[z*width+x]=true;
                missing=true;
            } else output[(z0+z)*stride+x0+x]=blend(wx,wz,spacing,base);
        }
        if(!missing) return;
        WorldgenProfiler.count(WorldgenProfiler.Counter.BATCH_SAMPLES,width*depth);
        var columns=WorldgenProfiler.measure(Phase.NOISE,() -> noiseColumns.batch(ox+x0*spacing,oz+z0*spacing,width,depth,spacing,needed,cancelled));
        for(int z=0;z<depth;z++) for(int x=0;x<width;x++) {
            var column=columns[z*width+x];
            if(column==null) continue;
            int wx=ox+(x0+x)*spacing,wz=oz+(z0+z)*spacing;
            output[(z0+z)*stride+x0+x]=blend(wx,wz,spacing,cacheSparse(wx,wz,column));
        }
    }
    /** Visit complete chunk intersections together, preserving per-sample resume progress. */
    private void fillUnitRegion(SurfaceSample[] output,int ox,int oz,int stride,int x0,int z0,int width,int depth,BooleanSupplier cancelled) {
        int endX=x0+width,endZ=z0+depth;
        for(int z=z0;z<endZ;){int nextZ=Math.min(endZ,z+16-Math.floorMod(oz+z,16));
            for(int x=x0;x<endX;){int nextX=Math.min(endX,x+16-Math.floorMod(ox+x,16));
                check(cancelled);
                for(int dz=z;dz<nextZ;dz++)for(int dx=x;dx<nextX;dx++){
                    int i=dz*stride+dx;if(output[i]==null)output[i]=sample(ox+dx,oz+dz,1);
                }
                x=nextX;
            }z=nextZ;
        }
    }
    /** A resumable 4x4 group writes only completed samples into caller-owned storage. */
    public void sampleBatchInto(SurfaceSample[] output,int ox,int oz,int stride,int x,int z,int width,int depth,int spacing,BooleanSupplier cancelled){
        if(spacing==1&&flat==null&&noiseColumns!=null){fillUnitRegion(output,ox,oz,stride,x,z,width,depth,cancelled);return;}
        if(terrainEnvelope==null&&flat==null&&noiseColumns!=null&&spacing>FULL_SURFACE_SPACING&&spacing<=16){fillBatch(output,ox,oz,stride,x,z,width,depth,spacing,cancelled);return;}
        for(int dz=0;dz<depth;dz++)for(int dx=0;dx<width;dx++){
            check(cancelled);int i=(z+dz)*stride+x+dx;if(output[i]==null)output[i]=sample(ox+(x+dx)*spacing,oz+(z+dz)*spacing,spacing);
        }
    }

    @Override public SurfaceSample sample(int x,int z,int spacing) {
        WorldgenProfiler.count(WorldgenProfiler.Counter.SURFACE_SAMPLES,1);
        refreshSource();long key=SurfaceSampleCache.key(x,z);
        if(spacing==1){var known=columnContext.getAndMoveToLast(key);if(known!=null)return known;}
        SurfaceSample result=sampleUncached(x,z,spacing);
        if(spacing==1){columnContext.putAndMoveToLast(key,result);if(columnContext.size()>8192)columnContext.removeFirst();}
        return result;
    }
    private SurfaceSample sampleUncached(int x,int z,int spacing){
        var actual=sourceSurface(x,z);if(actual!=null)return blend(x,z,spacing,actual);
        if(flat!=null) return flat.sample();
        if(noiseColumns==null) return loadedRegion(x,z,1,1,spacing,()->false)[0];
        if(spacing==1){
            var profile=surfaceProfile(ChunkPos.pack(x>>4,z>>4));int index=(z&15)*16+(x&15);
            var ready=profile.blended.get(index);if(ready!=null)return ready;
            var value=blend(x,z,1,profile.surfaces[index].sample());
            profile.blended.compareAndSet(index,null,value);return profile.blended.get(index);
        }
        if(terrainEnvelope!=null) return blend(x,z,spacing,envelopeSurface(x,z,spacing));
        var base=knownSurface(x,z,spacing);
        if(base==null) base=cacheSparse(x,z,scanNoise(x,z));
        return blend(x,z,spacing,base);
    }

    private SurfaceSample envelopeSurface(int x,int z,int spacing) {
        long chunk=ChunkPos.pack(x>>4,z>>4);
        if(spacing<=LAKE_MAX_SPACING) {
            var lake=lakeSurface(x,z,chunk);
            if(lake!=null)return lake.sample();
        }
        var starts=adaptations(chunk,adaptTerrain);
        if(!starts.isEmpty())return dense(x,z,chunk,starts).sample();

        long key=SurfaceSampleCache.key(x,z);
        var cached=shared.envelopeSamples.get(key);
        if(cached!=null)return cached;
        int top=envelopeHeight(x,z,null);
        var sample=envelopeMaterial(x,z,top).sample();
        shared.envelopeSamples.put(key,sample);
        return sample;
    }

    public void prepareHeightGrid(int ox,int oz,int width,int depth,int spacing){
        gpuGrid=null;
        if(shared.vulkan==null || terrainEnvelope==null || LodSettings.get().generation().backend()==LodSettings.GenerationBackend.CPU)return;
        VulkanSurfaceHeights.Grid grid;
        if(spacing==1){
            int x=ox&~15,z=oz&~15;
            int endX=((ox+width-1)&~15)+16,endZ=((oz+depth-1)&~15)+16;
            grid=new VulkanSurfaceHeights.Grid(x,z,(endX-x)/4+1,(endZ-z)/4+1,4);
        }else grid=new VulkanSurfaceHeights.Grid(ox,oz,width,depth,spacing);
        gpuGrid=shared.vulkan.get(grid);
    }

    private int envelopeHeight(int x,int z,Beardifier beard) {
        if(beard==null && gpuGrid!=null){
            int index=gpuGrid.grid().index(x,z);
            if(index>=0){shared.vulkan.recordHeightRead();return gpuGrid.values()[index];}
        }
        try(var ignored=WorldgenProfiler.scope(Phase.NOISE)) {
            // Locate the solid/air crossing of vanilla's seed-bound mountain and continental noise.
            // Ignoring caves and aquifers allows a logarithmic height search per output column.
            int low=minY(),high=maxY()+1;
            while(high-low>1) {
                int mid=low+(high-low)/2;
                float density=terrainEnvelope.sampleValue(x,mid,z);
                if(beard!=null){
                    float scaled=Math.clamp(density*.64f,-1f,1f);
                    density=scaled*.5f-scaled*scaled*scaled/24f+beard.sampleValue(SamplerContext.EMPTY_UNCACHED,x,mid,z);
                }
                if(density>0)low=mid;
                else high=mid;
            }
            return high;
        }
    }

    private Surface envelopeMaterial(int x,int z,int top) {
        boolean wet=top<seaLevel();
        var block=world.noiseGenerator().generatorSettings().value().defaultBlock();
        return describe(x,z,new NoiseColumns.Column(top,wet?seaLevel():0,wet,block),true,null);
    }

    private SurfaceSample knownSurface(int x,int z,int spacing) {
        var actual=sourceSurface(x,z);if(actual!=null)return actual;
        long key=ChunkPos.pack(x>>4,z>>4);
        var starts=adaptations(key,adaptTerrain);
        if(spacing<=LAKE_MAX_SPACING) {
            var lake=lakeSurface(x,z,key);
            if(lake!=null) return lake.sample();
        }
        if(spacing>1 && spacing<=4 && selectedSurface && starts.isEmpty() && ((x|z)&(spacing-1))==0) {
            var selected=selected(x,z,key,spacing);
            if(selected!=null) return selected.sample();
        }
        if(spacing<=FULL_SURFACE_SPACING || !starts.isEmpty()) return dense(x,z,key,starts).sample();
        return shared.sparse.get(SurfaceSampleCache.key(x,z));
    }
    private void refreshSource(){
        var sources=shared.sources;if(sources==null)return;long revision=sources.revision();
        if(revision!=sourceRevision){columnContext.clear();lastSourceChunk=Long.MIN_VALUE;lastSource=null;sourceRevision=revision;}
    }
    private SurfaceSample sourceSurface(int x,int z){
        if(shared.sources==null)return null;refreshSource();long chunk=ChunkPos.pack(x>>4,z>>4);
        if(chunk!=lastSourceChunk){lastSource=shared.sources.column(x,z);lastSourceChunk=chunk;}
        if(lastSource==null)return null;
        if(world.surfaceOnlyOverworld()){
            var ground=lastSource.ground(x,z);
            var column=ground.column();
            var state=column.surface()==null?Blocks.AIR.defaultBlockState():column.surface();
            WorldgenProfiler.count(WorldgenProfiler.Counter.SOURCE_SURFACE_SAMPLES,1);
            return colorSurface(x,z,column,null,column.topY(),state,ground.biome()).sample();
        }
        var source=lastSource;int top=source.topY(x,z);
        var column=scanBlocks(top,y->{var state=source.state(x,y,z);return state.is(net.minecraft.tags.BlockTags.LOGS)||state.is(net.minecraft.tags.BlockTags.LEAVES)||dev.faraway.k7q4m9.lod.mesh.DecorationMeshBuilder.skipUnsupportedDecoration(state)?Blocks.AIR.defaultBlockState():state;});
        WorldgenProfiler.count(WorldgenProfiler.Counter.SOURCE_SURFACE_SAMPLES,1);
        var state=column.surface()==null?Blocks.AIR.defaultBlockState():column.surface();
        var biome=source.biome(x,Math.max(minY(),Math.min(maxY(),column.topY()-1)),z);
        if(biome==null)biome=biomeRegistry.wrapAsHolder(biomeRegistry.byId(0));
        return colorSurface(x,z,column,null,column.topY(),state,biome).sample();
    }
    public java.util.concurrent.CompletableFuture<ExistingTreeBlocks> volumeSource(TileKey key,BooleanSupplier cancelled){
        if(shared.sources==null||!shared.sources.possible(key))return java.util.concurrent.CompletableFuture.completedFuture(null);
        int spacing=key.spacing(),minX=key.originX()-spacing,minZ=key.originZ()-spacing,maxX=key.originX()+key.blocks(),maxZ=key.originZ()+key.blocks();
        return shared.sources.blocks.captureAsync(minX,minZ,maxX,maxZ,cancelled).thenApply(result->result.covers(minX,minZ,maxX,maxZ)?result:null);
    }

    private SurfaceSample cacheSparse(int x,int z,NoiseColumns.Column column) {
        var sample=describe(x,z,column,true,null).sample();
        shared.sparse.put(SurfaceSampleCache.key(x,z),sample);
        return sample;
    }

    @Override public SurfaceSample placementSurface(int x,int z) { return placementColumn(x,z).sample(); }

    Surface placementColumn(int x,int z) {
        if(flat!=null) return flat;
        return surfaceProfile(ChunkPos.pack(x>>4,z>>4)).surfaces[(z&15)*16+(x&15)];
    }

    Surface[] placementColumns(ChunkPos pos,BooleanSupplier cancelled) {
        check(cancelled);
        if(flat!=null){var result=new Surface[256];Arrays.fill(result,flat);return result;}
        return surfaceProfile(pos.pack()).surfaces;
    }
    private SurfaceProfile surfaceProfile(long chunk) {
        var key=new ProfileKey(chunk,adaptTerrain,scratchTerrain.lavaLakes());
        WorldgenProfiler.count(WorldgenProfiler.Counter.SURFACE_PROFILE_READS,1);
        if(key.equals(lastProfileKey))return lastProfile;
        var profile=shared.profiles.get(key,()->{
            var lakes=lakeColumns.computeIfAbsent(chunk,unused -> shared.lakes.columnsInChunk(ChunkPos.unpack(chunk),adaptTerrain,scratchTerrain.lavaLakes(),this::buildRawChunk,this::readChunkSurface));
            var base=denseChunk(chunk,adaptations(chunk,adaptTerrain));
            if(!lakes.isEmpty()){
                base=base.clone();
                for(var e:lakes.entrySet()){long position=e.getKey();int x=(int)(position>>32),z=(int)position;base[(z&15)*16+(x&15)]=e.getValue();}
            }
            WorldgenProfiler.count(WorldgenProfiler.Counter.SURFACE_PROFILE_BUILDS,1);
            return new SurfaceProfile(base);
        });
        lastProfileKey=key;lastProfile=profile;return profile;
    }

    Holder<Biome> noiseBiome(int x,int y,int z) {
        return quartBiomes.computeIfAbsent(BlockPos.asLong(x,y,z),ignored -> biomeResolver.getNoiseBiome(x,y,z));
    }

    @Override public SurfaceSample vegetationSurface(int x,int z,int spacing) {
        if(terrainEnvelope!=null && spacing>1)return sample(x,z,spacing);
        if(flat!=null) return flat.sample();
        int terrainSpacing=Math.max(spacing,FIRST_SPARSE_SPACING);
        var base=knownSurface(x,z,terrainSpacing);
        if(base==null) base=cacheSparse(x,z,scanNoise(x,z));
        return blend(x,z,spacing,base);
    }

    public boolean approximateSeedTrees(TileKey key) {
        if(terrainEnvelope==null || key.spacing()==1)return false;
        // Include the crown halo used by ApproxTreeMeshBuilder.
        return !shared.sources.containsChunks(key.originX()-24,key.originZ()-24,
            key.originX()+key.blocks()+24,key.originZ()+key.blocks()+24);
    }

    private NoiseColumns.Column scanNoise(int x,int z) {
        try(var profile=WorldgenProfiler.scope(Phase.NOISE)) { return noiseColumns.scan(x,z); }
    }

    private Surface lakeSurface(int x,int z,long chunk) {
        var columns=lakeColumns.computeIfAbsent(chunk,key -> shared.lakes.columnsInChunk(
            ChunkPos.unpack(key),adaptTerrain,scratchTerrain.lavaLakes(),this::buildRawChunk,this::readChunkSurface));
        return columns.isEmpty()?null:columns.get(SurfaceSampleCache.key(x,z));
    }

    private List<StructureStart> adaptations(long chunk,boolean enabled) {
        if(!enabled) return List.of();
        return adaptations.computeIfAbsent(chunk,key -> WorldgenProfiler.measure(Phase.STRUCTURE_STARTS,() -> {
            var pos=ChunkPos.unpack(key);
            return shared.structureIndex.get(new TileKey(pos.x()>>1,pos.z()>>1,1)).starts().stream()
                .map(StructureSampler.Found::start)
                .filter(start -> start.getStructure().terrainAdaptation()!=TerrainAdjustment.NONE &&
                    start.getBoundingBox().intersects(pos.getMinBlockX(),pos.getMinBlockZ(),pos.getMaxBlockX(),pos.getMaxBlockZ()))
                .toList();
        }));
    }

    private Surface dense(int x,int z,long chunk,List<StructureStart> starts) {
        return denseChunk(chunk,starts)[(z&15)*16+(x&15)];
    }
    private Surface[] denseChunk(long chunk,List<StructureStart> starts) {
        var key=new ChunkKey(chunk,!starts.isEmpty());
        if(!key.equals(lastChunkKey)) {
            lastChunk=shared.dense.get(key,() -> {
                var pos=ChunkPos.unpack(chunk);var surfaces=new Surface[256];
                if(terrainEnvelope!=null){
                    var beard=beardifier(pos,starts);
                    // Shared world-aligned corners give adjacent chunks identical boundary heights.
                    int[] heights=new int[25];
                    int ox=pos.getMinBlockX(),oz=pos.getMinBlockZ();
                    for(int z=0;z<=4;z++)for(int x=0;x<=4;x++)heights[z*5+x]=envelopeHeight(ox+x*4,oz+z*4,beard);
                    for(int z=0;z<16;z+=4)for(int x=0;x<16;x+=4){
                        int i=(z>>2)*5+(x>>2);
                        int nw=heights[i],ne=heights[i+1],sw=heights[i+5],se=heights[i+6];
                        int low=Math.min(Math.min(nw,ne),Math.min(sw,se)),high=Math.max(Math.max(nw,ne),Math.max(sw,se));
                        // Share material rules on gentle, wholly wet or wholly dry cells.
                        // Cliffs and shoreline crossings retain per-column material sampling.
                        Surface[] materials=null;
                        if(high-low<=3 && (high<seaLevel() || low>=seaLevel()))materials=new Surface[high-low+1];
                        for(int dz=0;dz<4;dz++)for(int dx=0;dx<4;dx++){
                            int north=nw*(4-dx)+ne*dx,south=sw*(4-dx)+se*dx;
                            int top=(north*(4-dz)+south*dz+8)>>4;
                            var surface=materials==null?null:materials[top-low];
                            if(surface==null){
                                surface=envelopeMaterial(ox+x+dx,oz+z+dz,top);
                                if(materials!=null)materials[top-low]=surface;
                            }
                            surfaces[(z+dz)*16+x+dx]=surface;
                        }
                    }
                    return surfaces;
                }
                // Exact vanilla surface rules over native density bands; structures and unsupported biomes use the full path.
                if(shared.nativeColumns&&shared.stableBiomes.supported&&starts.isEmpty()&&shared.selectedSurfaceSupported.get()){
                    var columns=SelectedSurfaceColumns.sample(world,biomes,generationContext,pos,1,null,shared.execution);
                    if(columns!=null){
                        for(int dz=0;dz<16;dz++)for(int dx=0;dx<16;dx++)
                            surfaces[dz*16+dx]=describe(pos.getMinBlockX()+dx,pos.getMinBlockZ()+dz,columns[dz*16+dx],false,null);
                        WorldgenProfiler.count(WorldgenProfiler.Counter.NATIVE_SURFACE_CHUNKS,1);return surfaces;
                    }
                }
                WorldgenProfiler.count(WorldgenProfiler.Counter.FULL_SURFACE_CHUNKS,1);
                var raw=buildRawChunk(pos,starts);
                for(int dz=0;dz<16;dz++)for(int dx=0;dx<16;dx++)
                    surfaces[dz*16+dx]=readChunkSurface(raw,pos.getMinBlockX()+dx,pos.getMinBlockZ()+dz,Heightmap.Types.WORLD_SURFACE_WG);
                return surfaces;
            });lastChunkKey=key;
        }
        return lastChunk;
    }

    private Surface selected(int x,int z,long chunk,int spacing) {
        if(!selectedChunkRead || chunk!=lastSelectedChunk || lastSelectedSpacing!=spacing) {
            // A full surface serves every spacing; do not recalculate it through the selected path.
            lastSelected=shared.dense.ready(new ChunkKey(chunk,false));
            if(lastSelected==null) {
                var cached=spacing==4?shared.selected.ready(new ChunkKey(chunk,false,false,2)):null;
                if(cached==null)cached=shared.selected.get(new ChunkKey(chunk,false,false,spacing),() -> {
                    var complete=shared.dense.ready(new ChunkKey(chunk,false));
                    if(complete!=null)return new SelectedChunk(null,complete);
                    var coarser=spacing==2?shared.selected.ready(new ChunkKey(chunk,false,false,4)):null;
                    var known=coarser==null?null:coarser.columns();
                    var pos=ChunkPos.unpack(chunk);
                    var columns=SelectedSurfaceColumns.sample(world,biomes,generationContext,pos,spacing,known,shared.execution);
                    if(columns==null)return null;
                    var surfaces=coarser==null?new Surface[256]:coarser.surfaces().clone();
                    for(int dz=0;dz<16;dz+=spacing)for(int dx=0;dx<16;dx+=spacing) {
                        int i=dz*16+dx;
                        if(surfaces[i]==null)surfaces[i]=describe(pos.getMinBlockX()+dx,pos.getMinBlockZ()+dz,columns[i],false,null);
                    }
                    return new SelectedChunk(columns,surfaces);
                });
                lastSelected=cached==null?null:cached.surfaces();
            }
            lastSelectedChunk=chunk;selectedChunkRead=true;lastSelectedSpacing=spacing;
        }
        return lastSelected==null?null:lastSelected[(z&15)*16+(x&15)];
    }
    public dev.faraway.k7q4m9.lod.tiles.DimensionTile sampleDimension(TileKey key,BooleanSupplier cancelled) {
        return world.terrainShape()==WorldDefinition.TerrainShape.END
            ? shared.endTerrain.sample(key,cancelled)
            : noiseColumns.netherTile(key,this::buildNetherChunk,biomes,generationContext,cancelled);
    }

    public EndTerrainSampler.Result sampleEnd(TileKey key,BooleanSupplier cancelled){return shared.endTerrain.sample(key,shared.sources,cancelled);}

    private ProtoChunk buildNetherChunk(ChunkPos pos) {
        return shared.netherChunks.get(new ChunkKey(pos.pack(),false),
            () -> buildDimensionChunk(new ProtoChunk(pos,UpgradeData.EMPTY,world.heights(),shared.containers,null)));
    }

    ProtoChunk buildDimensionChunk(ProtoChunk chunk) {
        if(shared.endTerrain!=null){shared.endTerrain.buildChunk(chunk,()->false);return chunk;}
        return buildRawChunk(chunk,List.of(),world.terrainShape()==WorldDefinition.TerrainShape.NETHER);
    }

    private ProtoChunk buildRawChunk(ChunkPos pos,boolean adapted) {
        var starts=adaptations(pos.pack(),adapted);
        if(terrainEnvelope!=null){
            var target=new ProtoChunk(pos,UpgradeData.EMPTY,world.heights(),shared.containers,null);
            return DetachedTerrainCache.SurfaceTerrainBuilder.build(target,this,denseChunk(pos.pack(),starts),()->false);
        }
        return buildRawChunk(pos,starts);
    }

    private ProtoChunk buildRawChunk(ChunkPos pos,List<StructureStart> starts) {
        return buildRawChunk(new ProtoChunk(pos,UpgradeData.EMPTY,world.heights(),shared.containers,null),starts,false);
    }

    private ProtoChunk buildRawChunk(ProtoChunk chunk,List<StructureStart> starts,boolean carve) {
        WorldgenProfiler.count(WorldgenProfiler.Counter.RAW_CHUNKS,1);
        var pos=chunk.getPos();
        var generator=world.noiseGenerator();
        var settings=generator.generatorSettings().value();
        var noise=settings.noiseSettings().clampToHeightAccessor(world.heights());
        if(noise.height()>0) {
            var access=(NoiseGeneratorAccess)(Object)generator;
            var volume=new DensityVolume(16,noise.height(),16,pos.getMinBlockX(),noise.minY(),pos.getMinBlockZ());
            WorldgenProfiler.count(WorldgenProfiler.Counter.DENSITY_REQUESTED_POINTS,256L*noise.height());
            Beardifier beardifier=beardifier(pos,starts);
            NoiseChunk density;
            try(var profile=WorldgenProfiler.scope(Phase.NOISE)) {
                density=new NoiseChunk(world.randomState(),beardifier,settings,access.faraway$globalFluidPicker().get(),Blender.empty(),volume);
            }
            try(density) {
                access.faraway$fillNoise(density,chunk);
                try(var profile=WorldgenProfiler.scope(Phase.SURFACE)) {
                    world.randomState().surfaceSystem().buildSurface(world.randomState(),biomes,generationContext,chunk,density,
                        settings.materialRule().value(),generator.getBiomeSource().possibleBiomes());
                }
                if(carve)try(var profile=WorldgenProfiler.scope(Phase.CARVERS)) {
                    access.faraway$carve(chunk,Blender.empty(),density,world.randomState(),biomes,null,settings.materialRule().value());
                }
            }
        }
        chunk.setPersistedStatus(ChunkStatus.TERRAIN);
        return chunk;
    }

    private Beardifier beardifier(ChunkPos pos,List<StructureStart> starts){
        if(starts.isEmpty())return null;
        var manager=new StructureManager(world.sourceLevel(),new WorldOptions(world.seed(),true,false),null) {
            @Override public List<StructureStart> startsForStructure(int x,int z,Predicate<Structure> predicate) {
                return starts.stream().filter(start -> predicate.test(start.getStructure())).toList();
            }
        };
        return Beardifier.forStructuresInChunk(manager,pos);
    }

    private Surface readChunkSurface(ProtoChunk chunk,int x,int z) {
        // WORLD_SURFACE is updated by writes during the feature stage.
        return readChunkSurface(chunk,x,z,Heightmap.Types.WORLD_SURFACE);
    }

    private Surface readChunkSurface(ProtoChunk chunk,int x,int z,Heightmap.Types heightmap) {
        var cursor=new BlockPos.MutableBlockPos();
        int y=chunk.getHeight(heightmap,x&15,z&15);
        return describe(x,z,scanBlocks(y,height -> chunk.getBlockState(cursor.set(x,height,z))),false,null);
    }

    private NoiseColumns.Column scanBlocks(int startY,IntFunction<BlockState> block) {
        blockScan.reset(startY);
        for(int y=startY;y>=minY();y--) if(blockScan.test(block.apply(y))) break;
        return blockScan.column(minY());
    }

    private Surface describe(int x,int z,NoiseColumns.Column column,boolean applyRule,LevelChunk loaded) {
        int top=column.topY();
        BlockState surface=column.surface()==null?Blocks.AIR.defaultBlockState():column.surface();
        if(applyRule && surface==world.noiseGenerator().generatorSettings().value().defaultBlock()) {
            try(var profile=WorldgenProfiler.scope(Phase.SURFACE)) {
                var rule=topMaterial(x,top-1,z,column.wet());
                if(!rule.isAir()) surface=rule;
            }
        }
        try(var profile=WorldgenProfiler.scope(Phase.BIOME_COLOR)) {
            return colorSurface(x,z,column,loaded,top,surface);
        }
    }

    private Surface colorSurface(int x,int z,NoiseColumns.Column column,LevelChunk loaded,int top,BlockState surface) {
        return colorSurface(x,z,column,loaded,top,surface,null);
    }
    private Surface colorSurface(int x,int z,NoiseColumns.Column column,LevelChunk loaded,int top,BlockState surface,Holder<Biome> actual) {
        var pos=new BlockPos(x,top-1,z);
        var biome=(actual!=null?actual:loaded==null?biomeAt(x,top-1,z):loaded.getNoiseBiome(x>>2,(top-1)>>2,z>>2)).value();
        int biomeId=biomeRegistry.getId(biome);
        int color=surface.getMapColor(EmptyBlockGetter.INSTANCE,pos).col;
        boolean grass=surface.is(Blocks.GRASS_BLOCK);
        if(grass) color=biome.getGrassColor(x,z);
        if(color==0 && !surface.isAir()) color=0x808080;
        boolean lava=NoiseColumns.isLava(surface);
        var materialState=surface.isAir() || grass || lava?null:surface;
        int material=materialState!=null?TextureMaterial.block(materialState):lava?TextureMaterial.lavaSurface():0;
        return new Surface(new SurfaceSample(checkedY(top),checkedY(column.waterY()),biomeId,color,
            biome.getWaterColor(),!surface.isAir(),column.wet() && column.waterY()>top,material,biome.getFoliageColor(),materialState),surface);
    }

    private Holder<Biome> biomeAt(int x,int y,int z) {
        return zoomBiomes.computeIfAbsent(BlockPos.asLong(x,y,z),ignored -> biomes.getBiome(x,y,z));
    }

    public boolean biomeBlendEnabled(int spacing) { return LodSettings.blendEnabled(spacing,shared.blendMaxLod); }

    private SurfaceSample blend(int x,int z,int spacing,SurfaceSample sample) {
        if(!biomeBlendEnabled(spacing)) return sample;
        try(var profile=WorldgenProfiler.scope(Phase.BIOME_COLOR)) {
            int y=sample.terrainTopY()-1;
            var tint=surfaceTints(x,y,z);
            return new SurfaceSample(sample.terrainTopY(),sample.waterTopY(),sample.biomeId(),
                sample.terrain() && sample.material()==0?tint.grass():sample.color(),tint.water(),sample.terrain(),sample.water(),sample.material(),tint.foliage(),sample.materialState());
        }
    }

    DecorationTint decorationTint(Map<BlockPos,BlockState> blocks) {return new DecorationTint(blocks);}
    public dev.faraway.k7q4m9.lod.mesh.DecorationMeshBuilder.BlockTint blockTint(Map<BlockPos,BlockState> blocks) {
        return decorationTint(blocks)::resolve;
    }

    final class DecorationTint implements net.minecraft.client.renderer.block.BlockAndTintGetter {
        private final Map<BlockPos,BlockState> blocks;
        private final Map<net.minecraft.world.level.ColorResolver,it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap> colors=new java.util.IdentityHashMap<>();
        DecorationTint(Map<BlockPos,BlockState> blocks){this.blocks=blocks;}

        int resolve(BlockState state,BlockPos pos,int tintIndex) {
            if(tintIndex<0)return 0xffffff;
            var client=net.minecraft.client.Minecraft.getInstance();
            if(client==null)return 0xffffff;
            var source=client.getBlockColors().getTintSource(state,tintIndex);
            if(source==null)return 0xffffff;
            if(biomes!=null)return source.colorInWorld(state,this,pos)&0xffffff;
            var level=client.level;
            return (level!=null && level.hasChunk(pos.getX()>>4,pos.getZ()>>4)
                ?source.colorInWorld(state,level,pos):source.color(state))&0xffffff;
        }

        @Override public int getBlockTint(BlockPos pos,net.minecraft.world.level.ColorResolver resolver) {
            var cache=colors.computeIfAbsent(resolver,ignored->new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap());
            return cache.computeIfAbsent(pos.asLong(),(long ignored)->sampleTint(pos,resolver));
        }

        private int sampleTint(BlockPos pos,net.minecraft.world.level.ColorResolver resolver) {
            int x=pos.getX(),y=pos.getY(),z=pos.getZ(),r=0,g=0,b=0;
            int radius=biomeBlendEnabled(1)?BIOME_BLEND_RADIUS:0;
            for(int dz=-radius;dz<=radius;dz++)for(int dx=-radius;dx<=radius;dx++){
                int color=resolver.getColor(biomeAt(x+dx,y,z+dz).value(),x+dx,z+dz);
                r+=(color>>16)&255;g+=(color>>8)&255;b+=color&255;
            }
            int count=(radius*2+1)*(radius*2+1);
            return 0xff000000 | (r/count)<<16 | (g/count)<<8 | b/count;
        }

        @Override public int getMinY(){return minY();}
        @Override public int getHeight(){return world.heights().getHeight();}
        @Override public BlockState getBlockState(BlockPos pos){return blocks.getOrDefault(pos,Blocks.AIR.defaultBlockState());}
        @Override public net.minecraft.world.level.material.FluidState getFluidState(BlockPos pos){return getBlockState(pos).getFluidState();}
        @Override public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos){return null;}
        @Override public net.minecraft.world.level.CardinalLighting cardinalLighting(){return net.minecraft.world.level.CardinalLighting.DEFAULT;}
        @Override public net.minecraft.world.level.lighting.LevelLightEngine getLightEngine(){return net.minecraft.world.level.lighting.LevelLightEngine.EMPTY;}
    }

    int treeFoliage(int x,int leafY,int z){
        if(terrainEnvelope==null)return sample(x,z,1).foliageColor();
        return biomeBlendEnabled(1)?surfaceTints(x,leafY,z).foliage():biomeAt(x,leafY,z).value().getFoliageColor();
    }

    private Tints surfaceTints(int x,int y,int z){
        if(terrainEnvelope==null)return tints.computeIfAbsent(BlockPos.asLong(x,y,z),ignored->blendedTints(x,y,z));
        int bx=(x&~3)+2,by=(y&~3)+2,bz=(z&~3)+2;
        return tints.computeIfAbsent(BlockPos.asLong(bx,by,bz),ignored->sampleSurfaceTints(bx,by,bz));
    }

    private Tints sampleSurfaceTints(int x,int y,int z){
        int grass=0,water=0,foliage=0;
        // Space the eight-bit channels ten bits apart so four samples can be summed exactly.
        for(int dz=-2;dz<=2;dz+=4)for(int dx=-2;dx<=2;dx+=4){
            var biome=biomeAt(x+dx,y,z+dz).value();
            grass+=spreadColor(biome.getGrassColor(x+dx,z+dz));
            water+=spreadColor(biome.getWaterColor());
            foliage+=spreadColor(biome.getFoliageColor());
        }
        return new Tints(averageFour(grass),averageFour(water),averageFour(foliage));
    }

    private static int spreadColor(int rgb){return ((rgb&0xff0000)<<4)|((rgb&0xff00)<<2)|(rgb&255);}
    private static int averageFour(int sum){return ((sum>>>6)&0xff0000)|((sum>>>4)&0xff00)|((sum>>>2)&255);}

    private Tints blendedTints(int x,int y,int z) {
        var key=new TintKey(ChunkPos.pack(x>>4,z>>4),y);
        var grid=shared.tints.get(key,TintGrid::new);int output=(z&15)*16+(x&15);
        var cached=grid.blended.get(output);if(cached!=null)return cached;
        int r=0,g=0,b=0,wr=0,wg=0,wb=0,fr=0,fg=0,fb=0;
        for(int dz=-BIOME_BLEND_RADIUS;dz<=BIOME_BLEND_RADIUS;dz++)for(int dx=-BIOME_BLEND_RADIUS;dx<=BIOME_BLEND_RADIUS;dx++) {
            int index=((z&15)+dz+2)*20+(x&15)+dx+2;
            var raw=grid.raw.get(index);
            if(raw==null){
                var biome=biomeAt(x+dx,y,z+dz).value();
                raw=new Tints(biome.getGrassColor(x+dx,z+dz),biome.getWaterColor(),biome.getFoliageColor());
                grid.raw.compareAndSet(index,null,raw);raw=grid.raw.get(index);
            }
            int grass=raw.grass(),water=raw.water(),foliage=raw.foliage();
            r+=grass>>16&255;g+=grass>>8&255;b+=grass&255;wr+=water>>16&255;wg+=water>>8&255;wb+=water&255;
            fr+=foliage>>16&255;fg+=foliage>>8&255;fb+=foliage&255;
        }
        int side=2*BIOME_BLEND_RADIUS+1,count=side*side;
        var value=new Tints((r/count<<16)|(g/count<<8)|b/count,(wr/count<<16)|(wg/count<<8)|wb/count,(fr/count<<16)|(fg/count<<8)|fb/count);
        grid.blended.compareAndSet(output,null,value);return grid.blended.get(output);
    }

    private BlockState topMaterial(int x,int y,int z,boolean waterAbove) {
        if(gradients==null) {
            gradients=new ProtoChunk(ChunkPos.ZERO,UpgradeData.EMPTY,world.heights(),shared.containers,null) {
                @Override public int getHeight(Heightmap.Types type,int localX,int localZ) {
                    // Sparse material rules need a local slope estimate, not four
                    // more full aquifer/terrain scans per output sample.
                    var preliminary=world.randomState().surfaceSystem().preliminarySurfaceFunction();
                    return (int)Math.floor(materialSamplers.sampleValue(preliminary,gradientOriginX+localX,0,gradientOriginZ+localZ));
                }
            };
        }
        gradientOriginX=x&~15;
        gradientOriginZ=z&~15;
        var settings=world.noiseGenerator().generatorSettings().value();
        return world.randomState().surfaceSystem().topMaterial(settings.materialRule().value(),world.randomState(),
            generationContext,biomes::getBiome,gradients,materialSamplers,new BlockPos(x,y,z),waterAbove).orElse(settings.defaultBlock());
    }



    private SurfaceSample[] loadedRegion(int ox,int oz,int width,int depth,int spacing,BooleanSupplier cancelled) {
        var level=world.sourceLevel();
        try {
            var work=WorldgenProfiler.activeWork();
            return WorldgenProfiler.await(() -> level.getServer().submit(() -> {
                try(var profile=WorldgenProfiler.scope(work,Phase.LOADED_SURFACE)) {
                    var result=new SurfaceSample[width*depth];
                    var cursor=new BlockPos.MutableBlockPos();
                    var scan=new NoiseColumns.Scan();
                    for(int z=0;z<depth;z++) for(int x=0;x<width;x++) {
                        check(cancelled);
                        int wx=ox+x*spacing,wz=oz+z*spacing;
                        var chunk=level.getChunkSource().getChunkNow(wx>>4,wz>>4);
                        if(chunk==null) {
                            result[z*width+x]=empty;
                            continue;
                        }
                        int y=chunk.getHeight(Heightmap.Types.WORLD_SURFACE,wx&15,wz&15);
                        scan.reset(y);
                        for(;y>=minY();y--) if(scan.test(chunk.getBlockState(cursor.set(wx,y,wz)))) break;
                        result[z*width+x]=describe(wx,wz,scan.column(minY()),false,chunk).sample();
                    }
                    return result;
                }
            }).join());
        } catch(CompletionException failed) {
            if(failed.getCause() instanceof CancellationException stopped) throw stopped;
            throw failed;
        }
    }

    private static short checkedY(int y) {
        if(y<Short.MIN_VALUE || y>Short.MAX_VALUE) throw new IllegalArgumentException("Height outside storage range");
        return (short)y;
    }

    private static void check(BooleanSupplier cancelled) { if(cancelled.getAsBoolean()) throw new CancellationException(); }

    /** Session-owned, bounded RAM cache of immutable surface samples. Noise state stays worker-local. */
    static final class SurfaceSampleCache {
        private static final int SEGMENTS=32, CAPACITY_PER_SEGMENT=4096;
        private final Segment[] segments=new Segment[SEGMENTS];
        private final java.util.concurrent.atomic.LongAdder hits=new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder misses=new java.util.concurrent.atomic.LongAdder();
        public SurfaceSampleCache() { for(int i=0;i<SEGMENTS;i++) segments[i]=new Segment(); }
        public static long key(int x,int z) { return ((long)x<<32) | (z & 0xffffffffL); }
        static int x(long key) { return (int)(key>>32); }
        static int z(long key) { return (int)key; }
        private Segment segment(long key) {
            long hash=key; hash^=hash>>>33; hash*=0xff51afd7ed558ccdL; hash^=hash>>>33;
            return segments[(int)hash & (SEGMENTS-1)];
        }
        public SurfaceSample get(long key) {
            var segment=segment(key);
            SurfaceSample sample;
            synchronized(segment) { var item=segment.values.get(key); sample=item==null?null:item.sample(); if(item!=null) item.used=System.nanoTime(); }
            if(sample==null) misses.increment(); else hits.increment();
            return sample;
        }
        public void put(long key,SurfaceSample sample) {
            var segment=segment(key);
            synchronized(segment) {
                segment.values.put(key,new Item(sample,System.nanoTime()));
                if(segment.values.size()>CAPACITY_PER_SEGMENT) {
                    var iterator=segment.values.keySet().iterator(); iterator.next(); iterator.remove();
                }
            }
        }
        public String status() { return "sampleCacheHits="+hits.sum()+" sampleCacheMisses="+misses.sum(); }
        public void expire(long now) {
            for(var segment:segments) synchronized(segment) {
                var it=segment.values.values().iterator();
                while(it.hasNext()) { if(now-it.next().used()<1_000_000_000L) break; it.remove(); }
            }
        }
        private static final class Item {
            final SurfaceSample sample; long used;
            Item(SurfaceSample sample,long used) { this.sample=sample;this.used=used; }
            SurfaceSample sample(){return sample;}
            long used(){return used;}
        }
        private static final class Segment {
            final LinkedHashMap<Long,Item> values=new LinkedHashMap<>(256,.75f,true);
        }
    }
}
