package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.mixin.NoiseGeneratorAccess;
import dev.faraway.k7q4m9.lod.tiles.DimensionTile.Nether;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.mixin.MaterialRuleContextAccess;
import java.util.Arrays;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;

/** Evaluates raw surface columns against the active generator's noise and aquifers. */
final class NoiseColumns {
    record Column(int topY,int waterY,boolean wet,BlockState surface) {}
    private static final Predicate<BlockState> SOLID=Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
    private final WorldDefinition world;
    private final WorldgenExecution execution;
    private final NoiseGeneratorAccess generator;
    private final int minY,maxY;
    private final Scan scan=new Scan();
    private final Scan[] batchScans=new Scan[16];
    private final Column[] batchColumns=new Column[16];

    NoiseColumns(WorldDefinition world){this(world,null);}
    NoiseColumns(WorldDefinition world,WorldgenExecution execution) {
        this.execution=execution;
        this.world=world;
        generator=(NoiseGeneratorAccess)(Object)world.noiseGenerator();
        var settings=world.noiseGenerator().generatorSettings().value().noiseSettings().clampToHeightAccessor(world.heights());
        minY=settings.minY();
        maxY=minY+settings.height()-1;
    }

    private ScopedDensityBuffer sample(net.minecraft.world.level.levelgen.densityfunction.DensitySampler.Bound sampler,DensityVolume volume){return execution==null?sampler.sampleVolume(volume):execution.sample(sampler,volume);}

    Column scan(int x,int z) {
        scan.reset(maxY);
        if(maxY>=minY) generator.faraway$scanColumn(world.heights(),world.randomState(),x,z,null,scan);
        return scan.column(world.heights().getMinY());
    }

    // Rectangular batches keep interpolation and aquifer caches local to a few nearby columns.
    Column[] batch(int x0,int z0,int width,int depth,int spacing,boolean[] needed,BooleanSupplier cancelled) {
        var result=batchColumns;Arrays.fill(result,null);
        int count=width*depth;if(count>16)throw new IllegalArgumentException("Terrain batch exceeds workspace");
        if(maxY<minY) {
            for(int i=0;i<count;i++) if(needed[i]) result[i]=new Column(world.heights().getMinY(),0,false,null);
            return result;
        }
        var settings=world.noiseGenerator().generatorSettings().value();
        var area=new DensityVolume(width,maxY-minY+1,depth,x0,minY,z0,spacing,1,spacing);
        var scans=batchScans;
        for(int i=0;i<count;i++) if(needed[i]) {
            if(scans[i]==null)scans[i]=new Scan();
            scans[i].reset(maxY);
        }
        try(var chunk=new NoiseChunk(world.randomState(),null,settings,generator.faraway$globalFluidPicker().get(),Blender.empty(),area)) {
            var density=chunk.cachingSamplers().get(settings.noiseRouter().finalDensity());
            // Share aquifers across nearby samples without inflating the
            // density grid to include the unsampled gaps.
            for(int z=0;z<depth;z++) for(int x=0;x<width;x++) {
                int index=z*width+x;if(!needed[index])continue;var column=scans[index];
                check(cancelled);
                int wx=area.blockX(x),wz=area.blockZ(z);
                var volume=new DensityVolume(1,area.sizeY(),1,wx,minY,wz);
                try(var values=sample(density,volume)) {
                    WorldgenProfiler.count(WorldgenProfiler.Counter.DENSITY_REQUESTED_POINTS,area.sizeY());
                    WorldgenProfiler.count(WorldgenProfiler.Counter.DENSITY_BANDS,1);
                    for(int y=maxY;y>=minY;y--) {
                        var block=chunk.aquifer().computeSubstance(wx,y,wz,values.get(y-minY));
                        if(column.test(block==null?settings.defaultBlock():block)) break;
                    }
                }
            }
        }
        for(int i=0;i<count;i++) if(needed[i]) result[i]=scans[i].column(world.heights().getMinY());
        return result;
    }

    Nether netherTile(dev.faraway.k7q4m9.lod.tiles.TileKey key,
                      java.util.function.Function<ChunkPos,net.minecraft.world.level.chunk.ProtoChunk> buildChunk,
                      BiomeManager biomes,WorldGenerationContext generation,BooleanSupplier cancelled) {
        int spacing=key.spacing(),stride=key.blocks()/spacing+2,columns=stride*stride;
        int startX=key.originX()-spacing,startZ=key.originZ()-spacing;
        int step=Math.min(spacing,4),layers=(maxY+1-minY)/step,words=Math.ceilDiv(layers,64);
        var solid=new long[columns*words];var lava=new long[solid.length];
        boolean detail=spacing<=2;
        var colors=new byte[Math.ceilDiv(columns*layers,2)];
        var result=new Nether(step,solid,lava,colors);
        if(detail) {
            var raw=new java.util.HashMap<Long,net.minecraft.world.level.chunk.ProtoChunk>();
            var pos=new net.minecraft.core.BlockPos.MutableBlockPos();
            for(int z=0;z<stride;z++)for(int x=0;x<stride;x++) {
                check(cancelled);
                int wx=startX+x*spacing,wz=startZ+z*spacing;
                var source=new ChunkPos(wx>>4,wz>>4);
                var chunk=raw.computeIfAbsent(source.pack(),unused -> buildChunk.apply(source));
                for(int y=0;y<layers;y++) {
                    int blockY=y==layers-1?maxY:minY+y*step;
                    var state=chunk.getBlockState(pos.set(wx,blockY,wz));
                    setNether(result,z*stride+x,y,Nether.id(state));
                }
            }
        } else {
            var settings=world.noiseGenerator().generatorSettings().value();
            var area=new DensityVolume(stride,layers,stride,startX,minY,startZ,spacing,step,spacing);
            try(var chunk=new NoiseChunk(world.randomState(),null,settings,generator.faraway$globalFluidPicker().get(),Blender.empty(),area)) {
                var density=chunk.cachingSamplers().get(settings.noiseRouter().finalDensity());
                try(var values=sample(density,area)) {
                    for(int z=0;z<stride;z++)for(int x=0;x<stride;x++) {
                        check(cancelled);
                        int wx=area.blockX(x),wz=area.blockZ(z);
                        for(int y=0;y<layers;y++) {
                            var state=chunk.aquifer().computeSubstance(wx,area.blockY(y),wz,values.get(area.indexUnchecked(x,y,z)));
                            int id=y==layers-1?Nether.BEDROCK:state==null?Nether.ROCK:Nether.id(state);
                            setNether(result,z*stride+x,y,id);
                        }
                    }
                }
                try(var profile=WorldgenProfiler.scope(Phase.SURFACE)) {
                    var context=MaterialRuleContextAccess.faraway$create(world.randomState().surfaceSystem(),world.randomState(),
                        area,chunk.cachingSamplers(),biomes::getBiome,generation,world.generator().getBiomeSource().possibleBiomes());
                    var rule=settings.materialRule().value().compile(context);
                    applyNetherSurfaces(result,area,rule,(MaterialRuleContextAccess)(Object)context,cancelled);
                }
            }
        }
        return result;
    }

    private static void applyNetherSurfaces(Nether tile,DensityVolume area,RuleEvaluator rule,MaterialRuleContextAccess context,
                                           BooleanSupplier cancelled) {
        int layers=tile.layers(),step=tile.step();
        for(int z=0;z<area.sizeZ();z++)for(int x=0;x<area.sizeX();x++) {
            check(cancelled);
            int wx=area.blockX(x),wz=area.blockZ(z),column=z*area.sizeX()+x;
            // The sparse path applies the rules at each rock run's floor and ceiling.
            // Depths are expressed in blocks even when samples are four blocks apart.
            context.faraway$updateXZ(wx,wz,0,0);
            for(int first=0;first<layers;) {
                int id=tile.state(column,first);
                if(id==Nether.AIR || Nether.isLava(id)) { first++;continue; }
                int end=first+1;
                while(end<layers) {
                    int next=tile.state(column,end);
                    if(next==Nether.AIR || Nether.isLava(next))break;
                    end++;
                }
                int depth=(end-first)*step,liquid=end;
                while(liquid<layers && Nether.isLava(tile.state(column,liquid)))liquid++;
                int liquidY=liquid==end?Integer.MIN_VALUE:area.minBlockY()+liquid*step;
                if(first<end-1)
                    applyNetherMaterial(tile,column,first,wx,area.blockY(first),wz,depth,1,liquidY,rule,context);
                int floorY=area.blockY(end-1);
                applyNetherMaterial(tile,column,end-1,wx,floorY,wz,1,depth,liquidY,rule,context);
                first=end;
            }
        }
    }

    private static void applyNetherMaterial(Nether tile,int column,int layer,int x,int y,int z,int above,int below,int waterY,
                                            RuleEvaluator rule,MaterialRuleContextAccess context) {
        if(tile.state(column,layer)==Nether.BEDROCK)return;
        context.faraway$updateY(above,below,waterY,y);
        var state=rule.tryApply(x,y,z);
        if(state!=null)setNether(tile,column,layer,Nether.id(state));
    }

    private static void setNether(Nether tile,int column,int y,int id) {
        if(id==0)return;
        int index=column*tile.words()+(y>>>6);
        long bit=1L<<(y&63);
        if(Nether.isLava(id)) {
            tile.solid()[index]&=~bit;
            tile.lava()[index]|=bit;
        } else tile.solid()[index]|=bit;
        if(tile.material()!=null && id>Nether.LAVA) {
            int cell=column*tile.layers()+y,shift=(cell&1)*4;
            tile.material()[cell>>>1]=(byte)((tile.material()[cell>>>1]&~(15<<shift))|(id<<shift));
        }
    }

    static boolean isLava(BlockState state) { return state.is(Blocks.LAVA) || state.getFluidState().is(FluidTags.LAVA); }

    static final class Scan implements Predicate<BlockState> {
        private int y,topY,waterY;
        private boolean wet;
        private BlockState surface;

        void reset(int startY) { y=startY; waterY=0; wet=false; surface=null; }
        void skipTo(int nextY) { y=nextY; }

        @Override public boolean test(BlockState state) {
            int currentY=y--;
            var fluid=state.getFluidState();
            if(!wet && (state.is(Blocks.WATER) || fluid.is(FluidTags.WATER))) { wet=true; waterY=currentY+1; }
            if(!SOLID.test(state) && !isLava(state)) return false;
            topY=currentY+1;
            surface=state;
            return true;
        }

        Column column(int emptyY) { return new Column(surface==null?emptyY:topY,waterY,wet,surface); }
    }

    private static void check(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) throw new CancellationException();
    }

    /** Stock Overworld surface columns evaluated in shared, strided density batches. */
    static final class SelectedSurfaceColumns {
        private static final int NO_WATER=Integer.MIN_VALUE;

        private SelectedSurfaceColumns() {}

        /** Known raw surface columns are unblended and immutable; only missing columns are evaluated. */
        static NoiseColumns.Column[] sample(WorldDefinition world,BiomeManager biomes,WorldGenerationContext generation,
                                            ChunkPos pos,int spacing,NoiseColumns.Column[] known){return sample(world,biomes,generation,pos,spacing,known,null);}
        static NoiseColumns.Column[] sample(WorldDefinition world,BiomeManager biomes,WorldGenerationContext generation,
                                            ChunkPos pos,int spacing,NoiseColumns.Column[] known,WorldgenExecution execution) {
            if(spacing!=1&&spacing!=2&&spacing!=4)throw new IllegalArgumentException("Unsupported surface spacing");
            if(SharedConstants.DEBUG_AQUIFERS) return null;
            boolean missing=false;
            for(int z=0;z<16;z+=spacing)for(int x=0;x<16;x+=spacing)
                if(known==null || known[z*16+x]==null)missing=true;
            if(!missing)return known;
            var generator=world.noiseGenerator();
            var settings=generator.generatorSettings().value();
            var noise=settings.noiseSettings().clampToHeightAccessor(world.heights());
            if(noise.height()<=0) return null;
            var volume=new DensityVolume(16,noise.height(),16,pos.getMinBlockX(),noise.minY(),pos.getMinBlockZ());
            var access=(NoiseGeneratorAccess)(Object)generator;
            var noiseChunk=WorldgenProfiler.measure(Phase.NOISE,
                () -> new NoiseChunk(world.randomState(),null,settings,access.faraway$globalFluidPicker().get(),Blender.empty(),volume));
            try(noiseChunk) {
                var density=noiseChunk.cachingSamplers().get(settings.noiseRouter().finalDensity());
                try(var terrain=new Terrain(noiseChunk,volume,band -> execution==null?density.sampleVolume(band):execution.sample(density,band),settings.defaultBlock(),biomes,spacing,known)) {
                    var raw=new RawColumn[256];
                    try(var profile=WorldgenProfiler.scope(Phase.NOISE)) {
                        for(int z=0;z<16;z+=spacing)for(int x=0;x<16;x+=spacing) {
                            int index=z*16+x;
                            if(known!=null && known[index]!=null)continue;
                            var column=terrain.read(x,z);
                            if(column==null)return null;
                            raw[index]=column;
                        }
                    }
                    try(var profile=WorldgenProfiler.scope(Phase.SURFACE)) {
                        var materialVolume=materialVolume(volume,raw);
                        var context=MaterialRuleContextAccess.faraway$create(world.randomState().surfaceSystem(),
                            world.randomState(),materialVolume,noiseChunk.cachingSamplers(),biomes::getBiome,generation,
                            generator.getBiomeSource().possibleBiomes());
                        var updater=(MaterialRuleContextAccess)(Object)context;
                        var rule=settings.materialRule().value().compile(context);
                        var columns=known==null?new NoiseColumns.Column[256]:known.clone();
                        for(int i=0;i<raw.length;i++)if(raw[i]!=null) {
                            var column=apply(raw[i],volume.blockX(i%16),volume.blockZ(i/16),rule,updater);
                            if(column==null)return null;
                            columns[i]=column;
                        }
                        return columns;
                    }
                }
            }
        }

        private record RawColumn(NoiseColumns.Column column,int gradientX,int gradientZ,int depthBelow,int ruleWaterY) {}

        private static DensityVolume materialVolume(DensityVolume terrain,RawColumn[] columns) {
            int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
            for(var column:columns)if(column!=null && column.depthBelow()>0) {
                int y=column.column().topY()-1;
                low=Math.min(low,y);high=Math.max(high,y);
            }
            if(low>high)low=high=terrain.minBlockY();
            return new DensityVolume(16,high-low+1,16,terrain.minBlockX(),low,terrain.minBlockZ());
        }

        private static NoiseColumns.Column apply(RawColumn raw,int x,int z,RuleEvaluator rule,MaterialRuleContextAccess context) {
            var column=raw.column();
            if(raw.depthBelow()==0)return column;
            context.faraway$updateXZ(x,z,raw.gradientX(),raw.gradientZ());
            context.faraway$updateY(1,raw.depthBelow(),raw.ruleWaterY(),column.topY()-1);
            var material=rule.tryApply(x,column.topY()-1,z);
            if(material==null)return column;
            if(!Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(material) || !material.getFluidState().isEmpty())return null;
            return new NoiseColumns.Column(column.topY(),column.waterY(),column.wet(),material);
        }

        private static final class Terrain implements AutoCloseable {
            private static final int BAND=64;
            private final NoiseChunk noise;
            private final DensityVolume volume;
            private final java.util.function.Function<DensityVolume,ScopedDensityBuffer> density;
            private final BlockState defaultBlock;
            private final BiomeManager biomes;
            private final int[] tops=new int[256];
            private final NoiseColumns.Scan scan=new NoiseColumns.Scan();
            private final int minY,maxY,spacing;
            private final Group[] groups;
            private final Group[] groupByColumn=new Group[256];

            private static final class Group {
                final int x,z,width,depth;
                final ScopedDensityBuffer[] bands;
                Group(int x,int z,int width,int depth,int bandCount) {
                    this.x=x;this.z=z;this.width=width;this.depth=depth;
                    bands=new ScopedDensityBuffer[bandCount];
                }
            }

            Terrain(NoiseChunk noise,DensityVolume volume,java.util.function.Function<DensityVolume,ScopedDensityBuffer> density,
                    BlockState defaultBlock,BiomeManager biomes,int spacing,NoiseColumns.Column[] known) {
                this.noise=noise;this.volume=volume;this.density=density;this.defaultBlock=defaultBlock;this.biomes=biomes;
                this.spacing=spacing;minY=volume.minBlockY();maxY=minY+volume.sizeY()-1;
                Arrays.fill(tops,Integer.MIN_VALUE);
                var needed=new boolean[256];
                for(int z=0;z<16;z+=spacing)for(int x=0;x<16;x+=spacing)if(known==null || known[z*16+x]==null) {
                    needed[z*16+x]=true;
                    needed[z*16+Math.max(0,x-1)]=true;needed[z*16+Math.min(15,x+1)]=true;
                    needed[Math.max(0,z-1)*16+x]=true;needed[Math.min(15,z+1)*16+x]=true;
                }
                var batches=new java.util.ArrayList<Group>(5);
                // Equal X/Z residues form regular strided grids: at most five batches for LOD2.
                for(int rz=0;rz<spacing;rz++)for(int rx=0;rx<spacing;rx++) {
                    int left=16,right=-1,north=16,south=-1;
                    for(int z=rz;z<16;z+=spacing)for(int x=rx;x<16;x+=spacing)if(needed[z*16+x]) {
                        left=Math.min(left,x);right=Math.max(right,x);north=Math.min(north,z);south=Math.max(south,z);
                    }
                    if(right<left)continue;
                    var group=new Group(left,north,(right-left)/spacing+1,(south-north)/spacing+1,Math.ceilDiv(volume.sizeY(),BAND));
                    batches.add(group);
                    for(int z=north;z<=south;z+=spacing)for(int x=left;x<=right;x+=spacing)groupByColumn[z*16+x]=group;
                }
                groups=batches.toArray(Group[]::new);
            }

            RawColumn read(int x,int z) {
                int left=Math.max(0,x-1),right=Math.min(15,x+1),north=Math.max(0,z-1),south=Math.min(15,z+1);
                int top=top(x,z);
                if(special(x,z,top) || special(left,z,top(left,z)) || special(right,z,top(right,z)) ||
                    special(x,north,top(x,north)) || special(x,south,top(x,south)))return null;
                int gradientX=top(right,z)-top(left,z),gradientZ=top(x,south)-top(x,north);
                scan.reset(top);
                int ruleWaterY=NO_WATER,depthBelow=0;
                for(int y=top;y>=minY;y--) {
                    var state=block(x,y,z);
                    if(scan.test(state)) {
                        if(stone(state)) {
                            int below=y-1;while(below>=minY && stone(block(x,below,z)))below--;
                            depthBelow=y-below;
                        }
                        break;
                    }
                    if(state.isAir())ruleWaterY=NO_WATER;
                    else if(!state.getFluidState().isEmpty() && ruleWaterY==NO_WATER)ruleWaterY=y+1;
                    else if(stone(state))return null;
                }
                return new RawColumn(scan.column(minY),gradientX,gradientZ,depthBelow,ruleWaterY);
            }

            private int top(int x,int z) {
                int index=z*16+x;
                if(tops[index]!=Integer.MIN_VALUE)return tops[index];
                int y=maxY;while(y>=minY && block(x,y,z).isAir())y--;
                return tops[index]=y;
            }

            private boolean special(int x,int z,int top) {
                int wx=volume.blockX(x),wz=volume.blockZ(z);
                return specialBiome(biomes.getBiome(wx,top+1,wz)) || specialBiome(biomes.getBiome(wx,top,wz));
            }

            private static boolean specialBiome(Holder<Biome> biome) {
                return biome.is(Biomes.ERODED_BADLANDS) || biome.is(Biomes.FROZEN_OCEAN) || biome.is(Biomes.DEEP_FROZEN_OCEAN)
                    || biome.is(Biomes.SWAMP) || biome.is(Biomes.MANGROVE_SWAMP);
            }

            private BlockState block(int x,int y,int z) {
                var group=groupByColumn[z*16+x];
                int band=(y-minY)/BAND,base=minY+band*BAND,height=Math.min(BAND,maxY-base+1);
                var values=group.bands[band];
                if(values==null) {
                    var area=new DensityVolume(group.width,height,group.depth,volume.blockX(group.x),base,volume.blockZ(group.z),spacing,1,spacing);
                    values=density.apply(area);group.bands[band]=values;
                    WorldgenProfiler.count(WorldgenProfiler.Counter.DENSITY_REQUESTED_POINTS,area.size());
                    WorldgenProfiler.count(WorldgenProfiler.Counter.DENSITY_BANDS,1);
                }
                int column=(x-group.x)/spacing+(z-group.z)/spacing*group.width;
                var state=noise.aquifer().computeSubstance(volume.blockX(x),y,volume.blockZ(z),values.get(column*height+y-base));
                return state==null?defaultBlock:state;
            }

            public void close(){for(var group:groups)for(var band:group.bands)if(band!=null)band.close();}
        }

        private static boolean stone(BlockState state){return !state.isAir() && state.getFluidState().isEmpty();}
    }
}
