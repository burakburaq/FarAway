package dev.faraway.k7q4m9.client;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings;

/** Client-wide LOD selection settings, persisted between launches. */
public final class LodSettings {
    public static final int MAX_RENDER_DISTANCE=6_000_000;
    static final double DEFAULT_SAMPLE_PIXELS=5.656;
    private static final BigInteger MAX_RUNTIME_DISTANCE=BigInteger.valueOf(MAX_RENDER_DISTANCE);
    public enum LodPlanner {
        DISTANCE("Distance"), SCREEN_SPACE("Screen Space");
        private final String label;
        LodPlanner(String label) { this.label=label; }
        public String label() { return label; }
    }
    public enum TriangleHudMode { OFF, BASIC, DETAILED }
    public enum ScratchTerrain {
        OFF("Off"), LAVA_LAKES("Lava Lakes"), TREES("Trees"), BOTH("Both");

        private final String label;
        ScratchTerrain(String label) { this.label=label; }
        public String label() { return label; }
        public boolean lavaLakes() { return this==LAVA_LAKES || this==BOTH; }
        public boolean trees() { return this==TREES || this==BOTH; }
    }

    static final double[] GEN_POOL_MULTIPLIERS={1,2,3,4,8};
    static final double[] GEN_POOL_MIB={0,64,128,256,512};
    public enum GenerationPriority {
        VIEW_FIRST("View First"), DISTANCE_FIRST("Distance First"), COMBINED("Combined");

        private final String label;
        GenerationPriority(String label) { this.label=label; }
        public String label() { return label; }
        public GenerationPriority next() { return values()[(ordinal()+1)%values().length]; }
    }

    public static final int DEFAULT_NETHER_RENDER_CAP=36;
    static final int DEFAULT_VANILLA_DISTANCE=8;
    public static final double DEFAULT_HIZ_DATA_POLL_RATE=5.0;
    private static final int DEFAULT_DISTANCE_FOG_START=75;
    private static final int DEFAULT_ATMOSPHERIC_FOG_LIMIT=50;
    static final int DEFAULT_ATMOSPHERIC_FOG_DISTANCE=128;

    static int maxVanillaDistance() { return Runtime.getRuntime().maxMemory()>=1_000_000_000L?32:16; }

    public enum VertexFetch { INSTANCED, PROGRAMMABLE }

    public record SchedulerOptions(double position,double rotation,double fovPercent,double uploadMs,int uploadMiB,int backgroundRefine,int backgroundCoarsen) {
        public SchedulerOptions(double position,double rotation,double fovPercent,double uploadMs,int uploadMiB){this(position,rotation,fovPercent,uploadMs,uploadMiB,14,14);}
        public static final SchedulerOptions DEFAULT=new SchedulerOptions(16,1.5,10,1,4);
        public SchedulerOptions {
            if(backgroundRefine<0||backgroundRefine>100||backgroundCoarsen<0||backgroundCoarsen>90)throw new IllegalArgumentException("Invalid P1 hysteresis");
            if(!Double.isFinite(position)||position<0||position>60000000 || !Double.isFinite(rotation)||rotation<0||rotation>180
                || !Double.isFinite(fovPercent)||fovPercent<0||fovPercent>100 || !Double.isFinite(uploadMs)||uploadMs<=0||uploadMs>100
                || uploadMiB<1||uploadMiB>1024)throw new IllegalArgumentException("Invalid scheduler thresholds or upload budgets");
        }
    }
    public record DiagnosticsOptions(boolean enabled,double hz) {
        public static final DiagnosticsOptions DEFAULT=new DiagnosticsOptions(true,5);
        public DiagnosticsOptions {if(!Double.isFinite(hz)||hz<.1||hz>60)throw new IllegalArgumentException("Diagnostics rate must be 0.1-60 Hz");}
    }
    public enum GenerationBackend {
        AUTO("Auto"), CPU("CPU"), GPU("GPU");
        private final String label;GenerationBackend(String label){this.label=label;}public String label(){return label;}
    }
    public enum TreeGeneration {
        AUTO("Auto"), VANILLA_FEATURES("Vanilla Features"), BIOME_FEATURES("Biome Features");
        private final String label;
        TreeGeneration(String label){this.label=label;}
        public String label(){return label;}
    }
    public enum GroundPlants {
        OFF("Off"), MODDED_BIOMES("Modded Biomes"), ALL_BIOMES("All Biomes");
        private final String label;
        GroundPlants(String label){this.label=label;}
        public String label(){return label;}
    }
    public record VegetationOptions(TreeGeneration trees,GroundPlants plants,int treeMaxLod,int plantMaxLod,int plantDensity) {
        static final VegetationOptions DEFAULT=new VegetationOptions(TreeGeneration.AUTO,GroundPlants.MODDED_BIOMES,3,1,100);
        public VegetationOptions {
            java.util.Objects.requireNonNull(trees);
            java.util.Objects.requireNonNull(plants);
            if(treeMaxLod<0 || treeMaxLod>3 || plantMaxLod<0 || plantMaxLod>3
                || plantDensity<25 || plantDensity>100 || plantDensity%25!=0)
                throw new IllegalArgumentException("Invalid vegetation settings");
        }
    }
    public record GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,
                                    boolean selectedSurface,GenerationPriority priority,BigInteger netherRenderCap,
                                    int vanillaRenderDistance,int vanillaSimulationDistance,boolean binaryGreedyMeshing,VertexFetch vertexFetch,SchedulerOptions scheduler,DiagnosticsOptions diagnostics,boolean progressiveTransitions,boolean commandCompaction,GenerationBackend backend,boolean prioritizeP0Coverage,int p0MinLodGap,VegetationOptions vegetation) {
        private static final int DEFAULT_P0_MIN_LOD_GAP=3;
        public GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,
                                 boolean selectedSurface,GenerationPriority priority,int netherRenderCap,int vanillaRenderDistance,
                                 int vanillaSimulationDistance,boolean binaryGreedyMeshing,VertexFetch vertexFetch,SchedulerOptions scheduler,
                                 DiagnosticsOptions diagnostics,boolean progressiveTransitions,boolean commandCompaction,
                                 GenerationBackend backend,boolean prioritizeP0Coverage,int p0MinLodGap) {
            this(scratchTerrain,poolEnabled,poolMultiplier,poolMiB,selectedSurface,priority,BigInteger.valueOf(netherRenderCap),vanillaRenderDistance,
                vanillaSimulationDistance,binaryGreedyMeshing,vertexFetch,scheduler,diagnostics,progressiveTransitions,commandCompaction,
                backend,prioritizeP0Coverage,p0MinLodGap,VegetationOptions.DEFAULT);
        }

        public boolean p0CoverageActive() { return prioritizeP0Coverage && priority==GenerationPriority.VIEW_FIRST; }
        public GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,
                                    boolean selectedSurface,GenerationPriority priority,int netherRenderCap,
                                    int vanillaRenderDistance,int vanillaSimulationDistance,boolean binaryGreedyMeshing,VertexFetch vertexFetch,SchedulerOptions scheduler,DiagnosticsOptions diagnostics,boolean progressiveTransitions,boolean commandCompaction){this(scratchTerrain,poolEnabled,poolMultiplier,poolMiB,selectedSurface,priority,netherRenderCap,vanillaRenderDistance,vanillaSimulationDistance,binaryGreedyMeshing,vertexFetch,scheduler,diagnostics,progressiveTransitions,commandCompaction,GenerationBackend.AUTO,true,DEFAULT_P0_MIN_LOD_GAP);}

        public GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,
                                    boolean selectedSurface,GenerationPriority priority,int netherRenderCap,
                                    int vanillaRenderDistance,int vanillaSimulationDistance,boolean binaryGreedyMeshing,VertexFetch vertexFetch,SchedulerOptions scheduler,DiagnosticsOptions diagnostics,boolean progressiveTransitions){this(scratchTerrain,poolEnabled,poolMultiplier,poolMiB,selectedSurface,priority,netherRenderCap,vanillaRenderDistance,vanillaSimulationDistance,binaryGreedyMeshing,vertexFetch,scheduler,diagnostics,progressiveTransitions,true);}
        public GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,boolean selectedSurface,GenerationPriority priority,int netherRenderCap,int vanillaRenderDistance,int vanillaSimulationDistance,boolean binaryGreedyMeshing,VertexFetch vertexFetch,SchedulerOptions scheduler,DiagnosticsOptions diagnostics){this(scratchTerrain,poolEnabled,poolMultiplier,poolMiB,selectedSurface,priority,netherRenderCap,vanillaRenderDistance,vanillaSimulationDistance,binaryGreedyMeshing,vertexFetch,scheduler,diagnostics,true);}
        public GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,boolean selectedSurface,GenerationPriority priority,int netherRenderCap,int vanillaRenderDistance,int vanillaSimulationDistance,boolean binaryGreedyMeshing,VertexFetch vertexFetch,SchedulerOptions scheduler){this(scratchTerrain,poolEnabled,poolMultiplier,poolMiB,selectedSurface,priority,netherRenderCap,vanillaRenderDistance,vanillaSimulationDistance,binaryGreedyMeshing,vertexFetch,scheduler,DiagnosticsOptions.DEFAULT);}
        public GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,boolean selectedSurface,GenerationPriority priority,int netherRenderCap,int vanillaRenderDistance,int vanillaSimulationDistance,boolean binaryGreedyMeshing,VertexFetch vertexFetch) {
            this(scratchTerrain,poolEnabled,poolMultiplier,poolMiB,selectedSurface,priority,netherRenderCap,vanillaRenderDistance,vanillaSimulationDistance,binaryGreedyMeshing,vertexFetch,SchedulerOptions.DEFAULT);
        }
        public GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,boolean selectedSurface,GenerationPriority priority,int netherRenderCap,int vanillaRenderDistance,int vanillaSimulationDistance,boolean binaryGreedyMeshing) {
            this(scratchTerrain,poolEnabled,poolMultiplier,poolMiB,selectedSurface,priority,netherRenderCap,vanillaRenderDistance,vanillaSimulationDistance,binaryGreedyMeshing,VertexFetch.INSTANCED);
        }
        public GenerationOptions(ScratchTerrain scratchTerrain,boolean poolEnabled,int poolMultiplier,int poolMiB,
                                 boolean selectedSurface,GenerationPriority priority) {
            this(scratchTerrain,poolEnabled,poolMultiplier,poolMiB,selectedSurface,priority,DEFAULT_NETHER_RENDER_CAP,DEFAULT_VANILLA_DISTANCE,DEFAULT_VANILLA_DISTANCE,true);
        }
        static final GenerationOptions DEFAULT=new GenerationOptions(ScratchTerrain.BOTH,true,8,0,
            Boolean.getBoolean("faraway.selectedSurface"),GenerationPriority.VIEW_FIRST);
        private static final long MIB=1024L*1024;

        public GenerationOptions {
            java.util.Objects.requireNonNull(scratchTerrain);
            java.util.Objects.requireNonNull(vegetation);
            java.util.Objects.requireNonNull(backend);
            java.util.Objects.requireNonNull(vertexFetch);
            java.util.Objects.requireNonNull(scheduler);
            java.util.Objects.requireNonNull(priority);
            if(p0MinLodGap<1 || p0MinLodGap>18)throw new IllegalArgumentException("Invalid P0 LOD gap");
            if(netherRenderCap.signum()<=0)
                throw new IllegalArgumentException("Invalid Nether render distance cap");
            if(vanillaRenderDistance<2 || vanillaRenderDistance>maxVanillaDistance()
                || vanillaSimulationDistance<5 || vanillaSimulationDistance>maxVanillaDistance())
                throw new IllegalArgumentException("Invalid vanilla distances");
            if(java.util.Arrays.stream(GEN_POOL_MULTIPLIERS).noneMatch(value -> value==poolMultiplier)
                || java.util.Arrays.stream(GEN_POOL_MIB).noneMatch(value -> value==poolMiB))
                throw new IllegalArgumentException("Invalid tile generation pool limits");
        }

        public long effectivePoolBytes(long heapBytes) {
            long selected=poolMiB==0?Math.clamp(heapBytes/16,64*MIB,512*MIB):poolMiB*MIB;
            return Math.min(selected,heapBytes);
        }
    }

    public enum MipmapMode {
        OFF("OFF"), LOD_ONLY("LOD Only"), GLOBAL("Global");

        private final String label;
        MipmapMode(String label) { this.label=label; }
        public String label() { return label; }
        public MipmapMode next() { return switch(this) { case OFF -> LOD_ONLY; case LOD_ONLY -> GLOBAL; case GLOBAL -> OFF; }; }
    }

    public enum FogMode {
        VANILLA("Vanilla"), FARAWAY("FarAway"), OFF("Off");
        public final String label;
        FogMode(String label){this.label=label;}
        public FogMode next(){return switch(this){case VANILLA -> FARAWAY;case FARAWAY -> OFF;case OFF -> VANILLA;};}
    }

    public record Values(BigDecimal sampleSpacing,int workers,FogMode renderDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,FogMode atmosphericFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,TriangleHudMode triangleHudMode,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh,boolean adaptiveLods,boolean showPlannedLods,boolean generatePlaneTiles,boolean generateVoxelTiles,boolean generateStructures,boolean generateTrees,int anisotropicFiltering,boolean randomizedTextures,MipmapMode mipmapMode,boolean lockedOptions,boolean hideLockedOptions,boolean worldgenProfiling,GenerationOptions generation,boolean hiZDetailsHud,boolean frustumCulling,boolean generateHeightmapTiles,boolean masterEnabled,boolean planTiles,boolean disableVanillaCloud,BigInteger renderDistanceOverride,boolean limitRam,boolean limitVram,int atmosphericFogLimit,int distanceFogStart,int atmosphericFogDistance,boolean transparentLodWater) {
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,TriangleHudMode triangleHudMode,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh,boolean adaptiveLods,boolean showPlannedLods,boolean generatePlaneTiles,boolean generateVoxelTiles,boolean generateStructures,boolean generateTrees,int anisotropicFiltering,boolean randomizedTextures,MipmapMode mipmapMode,boolean lockedOptions,boolean hideLockedOptions,boolean worldgenProfiling,GenerationOptions generation,boolean hiZDetailsHud,boolean frustumCulling,boolean generateHeightmapTiles){
            this(BigDecimal.valueOf(samplePixels),workers,disableDistanceFog?(lodDistanceFog?FogMode.FARAWAY:FogMode.OFF):FogMode.VANILLA,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,FogMode.FARAWAY,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHudMode,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,packedQuadMesh,adaptiveLods,showPlannedLods,generatePlaneTiles,generateVoxelTiles,generateStructures,generateTrees,anisotropicFiltering,randomizedTextures,mipmapMode,lockedOptions,hideLockedOptions,worldgenProfiling,generation,hiZDetailsHud,frustumCulling,generateHeightmapTiles,true,true,true,BigInteger.ZERO,heapGiB!=0,true,DEFAULT_ATMOSPHERIC_FOG_LIMIT,DEFAULT_DISTANCE_FOG_START,DEFAULT_ATMOSPHERIC_FOG_DISTANCE,true);
        }
        public dev.faraway.k7q4m9.lod.mesh.TileMesh.Format meshFormat() {
            return dev.faraway.k7q4m9.lod.mesh.TileMesh.Format.PACKED_QUADS;
        }

        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,TriangleHudMode triangleHudMode,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh,boolean adaptiveLods,boolean showPlannedLods,boolean generatePlaneTiles,boolean generateVoxelTiles,boolean generateStructures,boolean generateTrees,int anisotropicFiltering,boolean randomizedTextures,MipmapMode mipmapMode,boolean lockedOptions,boolean hideLockedOptions,boolean worldgenProfiling,GenerationOptions generation,boolean hiZDetailsHud,boolean frustumCulling) {
            this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHudMode,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,packedQuadMesh,adaptiveLods,showPlannedLods,generatePlaneTiles,generateVoxelTiles,generateStructures,generateTrees,anisotropicFiltering,randomizedTextures,mipmapMode,lockedOptions,hideLockedOptions,worldgenProfiling,generation,hiZDetailsHud,frustumCulling,generateVoxelTiles);
        }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh,boolean adaptiveLods,boolean showPlannedLods,boolean generatePlaneTiles,boolean generateVoxelTiles,boolean generateStructures,boolean generateTrees) {this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud?TriangleHudMode.DETAILED:TriangleHudMode.OFF,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,packedQuadMesh,adaptiveLods,showPlannedLods,generatePlaneTiles,generateVoxelTiles,generateStructures,generateTrees,4,true,MipmapMode.GLOBAL,true,true,false,GenerationOptions.DEFAULT,false,true);}
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh,boolean adaptiveLods,boolean showPlannedLods,boolean generatePlaneTiles,boolean generateVoxelTiles) {this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,packedQuadMesh,adaptiveLods,showPlannedLods,generatePlaneTiles,generateVoxelTiles,true,true);}
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh,boolean planeOnly,boolean adaptiveLods,boolean showPlannedLods) {this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,packedQuadMesh,adaptiveLods,showPlannedLods,true,!planeOnly);}
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh,boolean planeOnly,boolean adaptiveLods) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,packedQuadMesh,planeOnly,adaptiveLods,previewMode==1); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh,boolean planeOnly) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,packedQuadMesh,planeOnly,vramGiB<0); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls,boolean packedQuadMesh) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,packedQuadMesh,false); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud,boolean renderTiles,boolean drawCalls) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,renderTiles,drawCalls,true); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod,boolean advancedHud) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,advancedHud,true,true); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod,int lodLowerTolerance,int lodUpperTolerance,boolean asyncLodPlanning,double lodPlanHz,int adaptiveMaxLod) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,lodLowerTolerance,lodUpperTolerance,asyncLodPlanning,lodPlanHz,adaptiveMaxLod,false); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges,boolean screenSpaceLod) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,screenSpaceLod,DEFAULT_LOD_LOWER_TOLERANCE,DEFAULT_LOD_UPPER_TOLERANCE,true,DEFAULT_LOD_PLAN_HZ,6); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate,boolean frustumCullingEdges) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,frustumCullingEdges,DEFAULT_LOD_PLANNER==LodPlanner.SCREEN_SPACE); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,false); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,true); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,false); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,false); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,true); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,DEFAULT_HIZ_DATA_POLL_RATE); }
        public Values(double samplePixels,int workers,boolean disableDistanceFog,boolean clipDistance,int renderDistance,double heapGiB,double vramGiB,boolean enabled,boolean steppedHeightmap,boolean wireframe,int biomeBlendMaxLod,boolean lodDistanceFog,int previewMode,boolean colorByLod,int minLodVisible,int maxLodVisible,boolean performanceHud,boolean triangleHud,boolean tileDetailHud,boolean gpuSurfaceSampling,int performance,int planeThreshold,int scatterStrength,int scatterScale,int scatterSeedOffset,int noiseBottom,int noiseTop,int scatterMode,boolean noiseEnabled,boolean opaqueLeaves,boolean hiZOcclusion,boolean hiZPaint,boolean gpuBackfaceCulling,double hiZDataPollRate) { this(samplePixels,workers,disableDistanceFog,clipDistance,renderDistance,heapGiB,vramGiB,enabled,steppedHeightmap,wireframe,biomeBlendMaxLod,lodDistanceFog,previewMode,colorByLod,minLodVisible,maxLodVisible,performanceHud,triangleHud,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,scatterStrength,scatterScale,scatterSeedOffset,noiseBottom,noiseTop,scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,hiZDataPollRate,false); }
        public Values {
            steppedHeightmap=true;packedQuadMesh=true;
            if(atmosphericFogLimit<0 || atmosphericFogLimit>100)throw new IllegalArgumentException("Invalid atmospheric fog limit");
            if(distanceFogStart<0 || distanceFogStart>99)throw new IllegalArgumentException("Invalid distance fog start");
            if(atmosphericFogDistance<1 || atmosphericFogDistance>MAX_RENDER_DISTANCE)
                throw new IllegalArgumentException("Invalid atmospheric fog distance");
            if(anisotropicFiltering!=1 && anisotropicFiltering!=2 && anisotropicFiltering!=4 && anisotropicFiltering!=8 && anisotropicFiltering!=16)throw new IllegalArgumentException("Invalid anisotropic filtering");
            if(previewMode==1){showPlannedLods=true;previewMode=0;}
            if(heapGiB==0)heapGiB=4;
            // Migrate old VRAM mode sentinels. Effort migration is handled while loading properties.
            if(vramGiB==0)vramGiB=2;else if(vramGiB== -1)vramGiB=4;
            if(lodLowerTolerance<0 || lodLowerTolerance>90 || lodUpperTolerance<0 || lodUpperTolerance>100 || !Double.isFinite(lodPlanHz) || lodPlanHz<0.1 || lodPlanHz>60 || adaptiveMaxLod<0 || adaptiveMaxLod>18) throw new IllegalArgumentException("Invalid planning settings");
            if(!Double.isFinite(hiZDataPollRate) || hiZDataPollRate<=0)throw new IllegalArgumentException("Hi-Z Data Poll Rate must be positive");
            if(!Double.isFinite(heapGiB) || heapGiB<1 || heapGiB>Math.max(4,maxHeapGiB()) || !Double.isFinite(vramGiB) || vramGiB<1 || vramGiB>32) throw new IllegalArgumentException("Invalid memory limits");
            if(renderDistance<1 || renderDistance>MAX_RENDER_DISTANCE) throw new IllegalArgumentException("Invalid render distance");
            if(renderDistanceOverride.signum()<0)throw new IllegalArgumentException("Invalid render distance override");
            if(workers<1 || workers>Runtime.getRuntime().availableProcessors()) throw new IllegalArgumentException("Invalid worker count");
            if(sampleSpacing.signum()<=0 || biomeBlendMaxLod< -1 || biomeBlendMaxLod>18)
                throw new IllegalArgumentException("Invalid LOD settings");
            if(minLodVisible<0 || minLodVisible>18 || maxLodVisible<0 || maxLodVisible>18) throw new IllegalArgumentException("Invalid visible LOD range");
            if(performance<0 || performance>3) throw new IllegalArgumentException("Invalid generation effort");
            if(previewMode<0 || previewMode>3) throw new IllegalArgumentException("Invalid preview mode");
            if(planeThreshold<1 || planeThreshold>100) throw new IllegalArgumentException("Invalid plane threshold");
            if(scatterStrength<0 || scatterStrength>100 || scatterScale<1 || scatterScale>20 || scatterSeedOffset< -50 || scatterSeedOffset>50 || noiseBottom< -100 || noiseTop>100 || noiseBottom>noiseTop) throw new IllegalArgumentException("Invalid scatter settings");
            if(scatterMode<0 || scatterMode>1) throw new IllegalArgumentException("Invalid scatter mode");
        }
        public double heapBudgetGiB() { return limitRam?Math.min(heapGiB,maxHeapGiB()):maxHeapGiB(); }
        public long vramBudgetBytes() { return limitVram?toBytes(vramGiB):Long.MAX_VALUE; }
        public int effectiveRenderDistance() { return LodSettings.renderDistance(this,false,renderDistance); }
        public double samplePixels() {
            // Keep the planner input finite and positive while preserving the exact setting.
            return Math.clamp(sampleSpacing.doubleValue(),Double.MIN_VALUE,Double.MAX_VALUE);
        }
        public LodPlanner lodPlanner() { return screenSpaceLod?LodPlanner.SCREEN_SPACE:LodPlanner.DISTANCE; }
        public boolean generationEnabled() {return masterEnabled && enabled && (generatePlaneTiles || generateHeightmapTiles || generateVoxelTiles);}
        public boolean genPreview() { return masterEnabled && (previewMode!=0 || showPlannedLods); }
    }
    private static final LodPlanner DEFAULT_LOD_PLANNER=LodPlanner.SCREEN_SPACE;
    private static final int DEFAULT_LOD_LOWER_TOLERANCE=7, DEFAULT_LOD_UPPER_TOLERANCE=7;
    private static final double DEFAULT_LOD_PLAN_HZ=5;
    private static final Values DEFAULTS=new Values(DEFAULT_SAMPLE_PIXELS,Math.max(1,Runtime.getRuntime().availableProcessors()),true,true,48,4,4,true,true,false,3,true,0,false,0,18,false,false,false,false,2,5,15,4,0,-50,50,1);
    private static final Path FILE=ClientPlatform.get().configDirectory().resolve("faraway-lod.properties");
    private static volatile DiskCacheSettings diskCache=DiskCacheSettings.DEFAULT;
    private static volatile Values current=load();
    public static DiskCacheSettings diskCache() { return diskCache; }
    private LodSettings() {}
    public static double maxHeapGiB() { return Math.floor(Runtime.getRuntime().maxMemory()*0.8 / (1024.0*1024*1024)*100)/100; }
    public static long toBytes(double gib) { return (long)(gib*1024*1024*1024); }
    public static double effectiveHeapGiB() { return current.heapBudgetGiB(); }
    public static int workerLimit() { return current.workers(); }
    public static int activeWorkers() { return workersForEffort(workerLimit(),current.performance()); }
    public static int workersForEffort(int limit,int effort) {
        if(limit<1 || effort<0 || effort>3)throw new IllegalArgumentException("Invalid worker effort");
        int percent=switch(effort){case 0 -> 30;case 1 -> 60;case 2 -> 90;default -> 100;};
        return Math.max(1,Math.min(limit,(int)Math.round(limit*(percent/100.0))));
    }
    public static boolean active() { return current.masterEnabled(); }
    public static boolean hiZActive() { return active() && current.renderTiles() && current.drawCalls() && current.hiZOcclusion(); }
    public static Values defaults() { return DEFAULTS; }

    public static boolean devToolsAvailable() { return ClientPlatform.get().development(); }

    /** Public preferences survive development-to-production switches; hidden controls use defaults. */
    private static Values productionValues(Values v) {
        var d=DEFAULTS;var g=d.generation();
        var generation=new GenerationOptions(g.scratchTerrain(),g.poolEnabled(),g.poolMultiplier(),g.poolMiB(),g.selectedSurface(),v.generation().priority(),g.netherRenderCap(),g.vanillaRenderDistance(),g.vanillaSimulationDistance(),g.binaryGreedyMeshing(),g.vertexFetch(),g.scheduler(),g.diagnostics(),g.progressiveTransitions(),g.commandCompaction(),g.backend(),v.generation().prioritizeP0Coverage(),v.generation().p0MinLodGap(),v.generation().vegetation());
        return new Values(
            v.sampleSpacing(),d.workers(),v.renderDistanceFog(),d.clipDistance(),v.renderDistance(),
            v.heapGiB(),v.vramGiB(),v.enabled(),d.steppedHeightmap(),d.wireframe(),
            v.biomeBlendMaxLod(),v.atmosphericFog(),d.previewMode(),d.colorByLod(),d.minLodVisible(),
            d.maxLodVisible(),d.performanceHud(),d.triangleHudMode(),d.tileDetailHud(),d.gpuSurfaceSampling(),
            v.performance(),d.planeThreshold(),d.scatterStrength(),d.scatterScale(),d.scatterSeedOffset(),
            d.noiseBottom(),d.noiseTop(),d.scatterMode(),d.noiseEnabled(),v.opaqueLeaves(),
            d.hiZOcclusion(),d.hiZPaint(),d.gpuBackfaceCulling(),d.hiZDataPollRate(),d.frustumCullingEdges(),
            d.screenSpaceLod(),d.lodLowerTolerance(),d.lodUpperTolerance(),d.asyncLodPlanning(),d.lodPlanHz(),
            v.adaptiveMaxLod(),d.advancedHud(),v.renderTiles(),d.drawCalls(),d.packedQuadMesh(),
            v.adaptiveLods(),d.showPlannedLods(),d.generatePlaneTiles(),d.generateVoxelTiles(),d.generateStructures(),
            d.generateTrees(),v.anisotropicFiltering(),v.randomizedTextures(),d.mipmapMode(),d.lockedOptions(),
            d.hideLockedOptions(),d.worldgenProfiling(),generation,d.hiZDetailsHud(),d.frustumCulling(),
            d.generateHeightmapTiles(),v.masterEnabled(),v.planTiles(),d.disableVanillaCloud(),d.renderDistanceOverride(),v.limitRam(),v.limitVram(),v.atmosphericFogLimit(),v.distanceFogStart(),v.atmosphericFogDistance(),v.transparentLodWater());
    }
    private static DiskCacheSettings productionCache(DiskCacheSettings cache) {
        var d=DiskCacheSettings.DEFAULT;
        return new DiskCacheSettings(cache.enabled(),cache.profile(),cache.capacity(),cache.customMiB(),
            d.eviction(),d.workers(),d.detailsHud(),d.compressionTestProfiles());
    }
    private static Properties productionProperties(Properties saved) {
        var publicSettings=new Properties();
        // Include legacy aliases only for controls still exposed in Basic or Advanced.
        String[] keys={"samplePixels","renderDistance","heapGiB","vramGiB","limitRam","limitVram","enabled","masterEnabled","planTiles",
            "renderTiles","generationEffort","performanceMode","performance","generationPriority","prioritizeP0Coverage","p0MinLodGap",
            "biomeBlendMaxLod","adaptiveLods","adaptiveMaxLod","renderDistanceFog","distanceFogStart","atmosphericFog","atmosphericFogLimit","atmosphericFogDistance","opaqueLeaves","transparentLodWater",
            "anisotropicFiltering","randomizedTextures","rotatedTextures","diskCache.enabled","diskCache.codec",
            "diskCache.level","diskCache.capacity","diskCache.customMiB",
            "treeGeneration","groundPlants","treeGeometryMaxLod","groundPlantMaxLod","groundPlantDensity"};
        for(var key:keys)if(saved.containsKey(key))publicSettings.setProperty(key,saved.getProperty(key));
        return publicSettings;
    }

    public static void setRenderDistance(int distance) {
        var v=current; current=new Values(v.sampleSpacing(),v.workers(),v.renderDistanceFog(),v.clipDistance(),distance,v.heapGiB(),v.vramGiB(),v.enabled(),v.steppedHeightmap(),v.wireframe(),v.biomeBlendMaxLod(),v.atmosphericFog(),v.previewMode(),v.colorByLod(),v.minLodVisible(),v.maxLodVisible(),v.performanceHud(),v.triangleHudMode(),v.tileDetailHud(),v.gpuSurfaceSampling(),v.performance(),v.planeThreshold(),v.scatterStrength(),v.scatterScale(),v.scatterSeedOffset(),v.noiseBottom(),v.noiseTop(),v.scatterMode(),v.noiseEnabled(),v.opaqueLeaves(),v.hiZOcclusion(),v.hiZPaint(),v.gpuBackfaceCulling(),v.hiZDataPollRate(),v.frustumCullingEdges(),v.screenSpaceLod(),v.lodLowerTolerance(),v.lodUpperTolerance(),v.asyncLodPlanning(),v.lodPlanHz(),v.adaptiveMaxLod(),v.advancedHud(),v.renderTiles(),v.drawCalls(),v.packedQuadMesh(),v.adaptiveLods(),v.showPlannedLods(),v.generatePlaneTiles(),v.generateVoxelTiles(),v.generateStructures(),v.generateTrees(),v.anisotropicFiltering(),v.randomizedTextures(),v.mipmapMode(),v.lockedOptions(),v.hideLockedOptions(),v.worldgenProfiling(),v.generation(),v.hiZDetailsHud(),v.frustumCulling(),v.generateHeightmapTiles(),v.masterEnabled(),v.planTiles(),v.disableVanillaCloud(),v.renderDistanceOverride(),v.limitRam(),v.limitVram(),v.atmosphericFogLimit(),v.distanceFogStart(),v.atmosphericFogDistance(),v.transparentLodWater());
    }
    public static Values get() { return current; }

    public static int renderDistance(Values values,net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension) {
        return renderDistance(values,net.minecraft.world.level.Level.NETHER.equals(dimension),values.renderDistance());
    }
    public static int renderDistance(Values values,boolean nether,int baseDistance) {
        // The stored override can exceed the world's extent, while the renderer uses bounded block coordinates.
        var override=values.renderDistanceOverride();
        int distance=override.signum()==0?baseDistance:override.min(MAX_RUNTIME_DISTANCE).intValueExact();
        return nether?Math.min(distance,values.generation().netherRenderCap().min(MAX_RUNTIME_DISTANCE).intValueExact()):distance;
    }
    public static boolean blendEnabled(int spacing) { return blendEnabled(spacing,current.biomeBlendMaxLod()); }
    public static boolean blendEnabled(int spacing,int maxLod) {
        if(spacing<1 || Integer.bitCount(spacing)!=1 || maxLod< -1 || maxLod>18) throw new IllegalArgumentException();
        return Integer.numberOfTrailingZeros(spacing)<=maxLod;
    }
    public static void save(Values values) throws java.io.IOException { save(values,diskCache); }
    public static void save(Values values,DiskCacheSettings cache) throws java.io.IOException {
        if(!devToolsAvailable()){values=productionValues(values);cache=productionCache(cache);}
        var p=new Properties();
        cache.save(p);
        p.setProperty("tileSchema","2");
        p.setProperty("generateHeightmapTiles",Boolean.toString(values.generateHeightmapTiles()));
        p.setProperty("lodPlanner",values.lodPlanner().name());
        p.setProperty("worldgenProfiling",Boolean.toString(values.worldgenProfiling()));
        p.setProperty("samplePixels",values.sampleSpacing().toString());
        p.setProperty("adaptiveLods",Boolean.toString(values.adaptiveLods()));
        p.setProperty("showPlannedLods",Boolean.toString(values.showPlannedLods()));
        p.setProperty("generatePlaneTiles",Boolean.toString(values.generatePlaneTiles()));
        p.setProperty("generateVoxelTiles",Boolean.toString(values.generateVoxelTiles()));
        p.setProperty("generateStructures",Boolean.toString(values.generateStructures()));
        p.setProperty("generateTrees",Boolean.toString(values.generateTrees()));
        p.setProperty("adaptiveMaxLod",Integer.toString(values.adaptiveMaxLod()));
        p.setProperty("advancedHud",Boolean.toString(values.advancedHud()));
        p.setProperty("anisotropicFiltering",Integer.toString(values.anisotropicFiltering()));
        p.setProperty("asyncLodPlanning",Boolean.toString(values.asyncLodPlanning()));
        p.setProperty("drawCalls",Boolean.toString(values.drawCalls()));
        p.setProperty("p0CoarsenTolerance",Integer.toString(values.lodLowerTolerance()));
        p.setProperty("lodPlanHz",Double.toString(values.lodPlanHz()));
        p.setProperty("p0RefineTolerance",Integer.toString(values.lodUpperTolerance()));
        p.setProperty("randomizedTextures",Boolean.toString(values.randomizedTextures()));
        p.setProperty("renderTiles",Boolean.toString(values.renderTiles()));
        p.setProperty("mipmapMode",values.mipmapMode().name());
        var generation=values.generation();
        p.setProperty("scratchTerrain",generation.scratchTerrain().name());
        p.setProperty("tileGenPool",Boolean.toString(generation.poolEnabled()));
        p.setProperty("genPoolLimit",Integer.toString(generation.poolMultiplier()));
        p.setProperty("genPoolMemoryMiB",Integer.toString(generation.poolMiB()));
        p.setProperty("selectedSurface",Boolean.toString(generation.selectedSurface()));
        p.setProperty("generationPriority",generation.priority().name());
        p.setProperty("prioritizeP0Coverage",Boolean.toString(generation.prioritizeP0Coverage()));
        p.setProperty("p0MinLodGap",Integer.toString(generation.p0MinLodGap()));
        var vegetation=generation.vegetation();
        p.setProperty("treeGeneration",vegetation.trees().name());
        p.setProperty("groundPlants",vegetation.plants().name());
        p.setProperty("treeGeometryMaxLod",Integer.toString(vegetation.treeMaxLod()));
        p.setProperty("groundPlantMaxLod",Integer.toString(vegetation.plantMaxLod()));
        p.setProperty("groundPlantDensity",Integer.toString(vegetation.plantDensity()));
        p.setProperty("binaryGreedyMeshing",Boolean.toString(generation.binaryGreedyMeshing()));
        p.setProperty("vertexFetch",generation.vertexFetch().name());
        p.setProperty("progressiveTransitions",Boolean.toString(generation.progressiveTransitions()));
        p.setProperty("commandCompaction",Boolean.toString(generation.commandCompaction()));
        p.setProperty("diagnostics.enabled",Boolean.toString(generation.diagnostics().enabled()));
        p.setProperty("diagnostics.hz",Double.toString(generation.diagnostics().hz()));
        p.setProperty("p1RefineTolerance",Integer.toString(generation.scheduler().backgroundRefine()));
        p.setProperty("p1CoarsenTolerance",Integer.toString(generation.scheduler().backgroundCoarsen()));
        p.setProperty("scheduler.position",Double.toString(generation.scheduler().position()));
        p.setProperty("scheduler.rotation",Double.toString(generation.scheduler().rotation()));
        p.setProperty("scheduler.fovPercent",Double.toString(generation.scheduler().fovPercent()));
        p.setProperty("scheduler.uploadMs",Double.toString(generation.scheduler().uploadMs()));
        p.setProperty("scheduler.uploadMiB",Integer.toString(generation.scheduler().uploadMiB()));
        p.setProperty("netherRenderCap",generation.netherRenderCap().toString());
        p.setProperty("vanillaRenderDistance",Integer.toString(generation.vanillaRenderDistance()));
        p.setProperty("vanillaSimulationDistance",Integer.toString(generation.vanillaSimulationDistance()));
        p.setProperty("lockedOptions",Boolean.toString(values.lockedOptions()));
        p.setProperty("hideLockedOptions",Boolean.toString(values.hideLockedOptions()));
        p.setProperty("workers",Integer.toString(values.workers()));
        p.setProperty("generationEffort",Integer.toString(values.performance()));
        p.setProperty("planeThreshold",Integer.toString(values.planeThreshold()));
        p.setProperty("scatterStrength",Integer.toString(values.scatterStrength()));
        p.setProperty("scatterScale",Integer.toString(values.scatterScale()));
        p.setProperty("scatterSeedOffset",Integer.toString(values.scatterSeedOffset()));
        p.setProperty("noiseBottom",Integer.toString(values.noiseBottom()));
        p.setProperty("noiseTop",Integer.toString(values.noiseTop()));
        p.setProperty("scatterMode",Integer.toString(values.scatterMode()));
        p.setProperty("opaqueLeaves",Boolean.toString(values.opaqueLeaves()));
        p.setProperty("hiZOcclusion",Boolean.toString(values.hiZOcclusion()));
        p.setProperty("hiZPaint",Boolean.toString(values.hiZPaint()));
        p.setProperty("gpuBackfaceCulling",Boolean.toString(values.gpuBackfaceCulling()));
        p.setProperty("hiZDataPollRate",Double.toString(values.hiZDataPollRate()));
        p.setProperty("frustumCullingEdges",Boolean.toString(values.frustumCullingEdges()));
        p.setProperty("noiseEnabled",Boolean.toString(values.noiseEnabled()));
        p.setProperty("renderDistanceFog",values.renderDistanceFog().name());
        p.setProperty("clipDistance",Boolean.toString(values.clipDistance()));
        p.setProperty("renderDistance",Integer.toString(values.renderDistance()));
        if(values.renderDistanceOverride().signum()>0)p.setProperty("renderDistanceOverride",values.renderDistanceOverride().toString());
        p.setProperty("heapGiB",Double.toString(values.heapGiB()));
        p.setProperty("vramGiB",Double.toString(values.vramGiB()));
        p.setProperty("limitRam",Boolean.toString(values.limitRam()));
        p.setProperty("limitVram",Boolean.toString(values.limitVram()));
        p.setProperty("wireframe",Boolean.toString(values.wireframe()));
        p.setProperty("enabled",Boolean.toString(values.enabled()));
        p.setProperty("masterEnabled",Boolean.toString(values.masterEnabled()));
        p.setProperty("planTiles",Boolean.toString(values.planTiles()));
        p.setProperty("disableVanillaCloud",Boolean.toString(values.disableVanillaCloud()));
        p.setProperty("biomeBlendMaxLod",Integer.toString(values.biomeBlendMaxLod()));
        p.setProperty("atmosphericFog",values.atmosphericFog().name());
        p.setProperty("atmosphericFogLimit",Integer.toString(values.atmosphericFogLimit()));
        p.setProperty("atmosphericFogDistance",Integer.toString(values.atmosphericFogDistance()));
        p.setProperty("transparentLodWater",Boolean.toString(values.transparentLodWater()));
        p.setProperty("distanceFogStart",Integer.toString(values.distanceFogStart()));
        p.setProperty("previewMode",Integer.toString(values.previewMode()));
        p.setProperty("colorByLod",Boolean.toString(values.colorByLod()));
        p.setProperty("minLodVisible",Integer.toString(values.minLodVisible()));
        p.setProperty("maxLodVisible",Integer.toString(values.maxLodVisible()));
        p.setProperty("performanceHud",Boolean.toString(values.performanceHud()));
        p.setProperty("triangleHudMode",values.triangleHudMode().name());
        p.setProperty("hiZDetailsHud",Boolean.toString(values.hiZDetailsHud()));
        p.setProperty("frustumCulling",Boolean.toString(values.frustumCulling()));
        p.setProperty("tileDetailHud",Boolean.toString(values.tileDetailHud()));
        p.setProperty("generationBackend",values.generation().backend().name());
        Files.createDirectories(FILE.getParent());
        try(var out=Files.newOutputStream(FILE)) { p.store(out,"FarAway LOD settings"); }
        current=values;
        diskCache=cache;
    }
    private static int loadWorkerLimit(Properties p) { int saved=Integer.parseInt(p.getProperty("workers",Integer.toString(DEFAULTS.workers()))); return saved==0?Runtime.getRuntime().availableProcessors():Math.max(1,Math.min(Runtime.getRuntime().availableProcessors(),saved)); }
    private static double readRamLimit(Properties properties) {
        double configured=Double.parseDouble(properties.getProperty("heapGiB",Double.toString(DEFAULTS.heapGiB())));
        return configured==0?DEFAULTS.heapGiB():Math.clamp(configured,1,Math.max(4,maxHeapGiB()));
    }

    private static int readAtmosphericFogLimit(Properties properties) {
        try { return Math.clamp(Integer.parseInt(properties.getProperty("atmosphericFogLimit",Integer.toString(DEFAULT_ATMOSPHERIC_FOG_LIMIT))),0,100); }
        catch(NumberFormatException invalid) { return DEFAULT_ATMOSPHERIC_FOG_LIMIT; }
    }

    private static int readAtmosphericFogDistance(Properties properties) {
        int fallback=DEFAULT_ATMOSPHERIC_FOG_DISTANCE;
        try { return Math.clamp(Integer.parseInt(properties.getProperty("atmosphericFogDistance",Integer.toString(fallback))),1,MAX_RENDER_DISTANCE); }
        catch(NumberFormatException invalid) { return fallback; }
    }

    private static int readDistanceFogStart(Properties properties) {
        try { return Math.clamp(Integer.parseInt(properties.getProperty("distanceFogStart",Integer.toString(DEFAULT_DISTANCE_FOG_START))),0,99); }
        catch(NumberFormatException invalid) { return DEFAULT_DISTANCE_FOG_START; }
    }

    private static FogMode readFogMode(Properties properties,String key,FogMode fallback) {
        try { return FogMode.valueOf(properties.getProperty(key,fallback.name())); }
        catch(IllegalArgumentException invalid) { return fallback; }
    }

    private static BigInteger readPositiveInteger(Properties properties,String key,BigInteger fallback) {
        try {
            var value=new BigInteger(properties.getProperty(key,fallback.toString()));
            return value.signum()>0?value:fallback;
        } catch(NumberFormatException invalid) { return fallback; }
    }

    private static BigDecimal readSampleSpacing(Properties properties) {
        var fallback=DEFAULTS.sampleSpacing();
        try {
            var value=new BigDecimal(properties.getProperty("samplePixels",fallback.toString()));
            return value.signum()>0?value:fallback;
        } catch(NumberFormatException invalid) { return fallback; }
    }

    private static int loadPerformance(Properties p) {
        if(p.containsKey("generationEffort"))return Integer.parseInt(p.getProperty("generationEffort"));
        if(p.containsKey("performanceMode"))return Integer.parseInt(p.getProperty("performanceMode"))==1?3:1;
        return p.containsKey("performance")?(Integer.parseInt(p.getProperty("performance"))>=2?3:1):DEFAULTS.performance();
    }
    private static int loadPreviewMode(Properties p) {
        if(p.containsKey("previewMode")) return Integer.parseInt(p.getProperty("previewMode"));
        if(p.containsKey("genPreview")) return Boolean.parseBoolean(p.getProperty("genPreview"))?1:0;
        return DEFAULTS.previewMode();
    }
    private static MipmapMode loadMipmapMode(Properties properties) {
        try { return MipmapMode.valueOf(properties.getProperty("mipmapMode",DEFAULTS.mipmapMode().name())); }
        catch(IllegalArgumentException invalid) { return DEFAULTS.mipmapMode(); }
    }

    private static dev.faraway.k7q4m9.lod.mesh.TileMesh.Format loadMeshFormat(Properties properties) {
        return dev.faraway.k7q4m9.lod.mesh.TileMesh.Format.PACKED_QUADS;
    }

    private static VertexFetch loadVertexFetch(Properties properties) {
        try{return VertexFetch.valueOf(properties.getProperty("vertexFetch",VertexFetch.INSTANCED.name()));}
        catch(IllegalArgumentException ignored){return VertexFetch.INSTANCED;}
    }

    private static GenerationOptions loadGeneration(Properties properties) {
        try {
            return new GenerationOptions(ScratchTerrain.valueOf(properties.getProperty("scratchTerrain",GenerationOptions.DEFAULT.scratchTerrain().name())),
                Boolean.parseBoolean(properties.getProperty("tileGenPool","true")),
                Integer.parseInt(properties.getProperty("genPoolLimit","8")),
                Integer.parseInt(properties.getProperty("genPoolMemoryMiB","0")),
                Boolean.parseBoolean(properties.getProperty("selectedSurface",Boolean.toString(GenerationOptions.DEFAULT.selectedSurface()))),
                loadGenerationPriority(properties),
                readPositiveInteger(properties,"netherRenderCap",BigInteger.valueOf(DEFAULT_NETHER_RENDER_CAP)),
                Math.clamp(Integer.parseInt(properties.getProperty("vanillaRenderDistance",Integer.toString(DEFAULT_VANILLA_DISTANCE))),2,maxVanillaDistance()),
                Math.clamp(Integer.parseInt(properties.getProperty("vanillaSimulationDistance",Integer.toString(DEFAULT_VANILLA_DISTANCE))),5,maxVanillaDistance()),
                Boolean.parseBoolean(properties.getProperty("binaryGreedyMeshing",Boolean.toString(GenerationOptions.DEFAULT.binaryGreedyMeshing()))),
                loadVertexFetch(properties),
                new SchedulerOptions(Double.parseDouble(properties.getProperty("scheduler.position","16")),
                    Double.parseDouble(properties.getProperty("scheduler.rotation","1.5")),
                    Double.parseDouble(properties.getProperty("scheduler.fovPercent","10")),
                    Double.parseDouble(properties.getProperty("scheduler.uploadMs","1")),
                    Integer.parseInt(properties.getProperty("scheduler.uploadMiB","4")),Integer.parseInt(properties.getProperty("p1RefineTolerance","14")),Integer.parseInt(properties.getProperty("p1CoarsenTolerance","14"))),new DiagnosticsOptions(Boolean.parseBoolean(properties.getProperty("diagnostics.enabled","true")),Double.parseDouble(properties.getProperty("diagnostics.hz","5"))),Boolean.parseBoolean(properties.getProperty("progressiveTransitions","true")),Boolean.parseBoolean(properties.getProperty("commandCompaction",Boolean.toString(GenerationOptions.DEFAULT.commandCompaction()))),GenerationBackend.valueOf(properties.getProperty("generationBackend","AUTO")),
                Boolean.parseBoolean(properties.getProperty("prioritizeP0Coverage","true")),loadP0MinLodGap(properties),loadVegetation(properties));
        } catch(IllegalArgumentException invalid) { return GenerationOptions.DEFAULT; }
    }

    private static VegetationOptions loadVegetation(Properties p) {
        var d=VegetationOptions.DEFAULT;
        try {
            return new VegetationOptions(TreeGeneration.valueOf(p.getProperty("treeGeneration",d.trees().name())),
                GroundPlants.valueOf(p.getProperty("groundPlants",d.plants().name())),
                Integer.parseInt(p.getProperty("treeGeometryMaxLod",Integer.toString(d.treeMaxLod()))),
                Integer.parseInt(p.getProperty("groundPlantMaxLod",Integer.toString(d.plantMaxLod()))),
                Integer.parseInt(p.getProperty("groundPlantDensity",Integer.toString(d.plantDensity()))));
        } catch(IllegalArgumentException invalid) { return d; }
    }

    private static int loadP0MinLodGap(Properties properties) {
        int fallback=GenerationOptions.DEFAULT_P0_MIN_LOD_GAP;
        try { return Math.clamp(Integer.parseInt(properties.getProperty("p0MinLodGap",Integer.toString(fallback))),1,18); }
        catch(NumberFormatException invalid) { return fallback; }
    }

    private static GenerationPriority loadGenerationPriority(Properties properties) {
        var fallback=GenerationOptions.DEFAULT.priority();
        String saved=properties.getProperty("generationPriority",fallback.name());
        if(saved.equals("REVERSE"))return GenerationPriority.DISTANCE_FIRST;
        if(saved.equals("NEAREST_FIRST"))return GenerationPriority.COMBINED;
        try { return GenerationPriority.valueOf(saved); }
        catch(IllegalArgumentException invalid) { return fallback; }
    }

    private static TriangleHudMode loadTriangleHudMode(Properties properties) {
        var legacy=Boolean.parseBoolean(properties.getProperty("triangleHud","false"))
            ?TriangleHudMode.DETAILED:TriangleHudMode.OFF;
        try { return TriangleHudMode.valueOf(properties.getProperty("triangleHudMode",legacy.name())); }
        catch(IllegalArgumentException invalid) { return legacy; }
    }

    private static LodPlanner loadLodPlanner(Properties properties) {
        String method=properties.getProperty("lodPlanner");
        if("DISTANCE".equals(method))return LodPlanner.DISTANCE;
        if("SCREEN_SPACE".equals(method))return LodPlanner.SCREEN_SPACE;
        return Boolean.parseBoolean(properties.getProperty("screenSpaceLod",Boolean.toString(DEFAULTS.screenSpaceLod())))?LodPlanner.SCREEN_SPACE:LodPlanner.DISTANCE;
    }
    private static Values load() {
        if(!Files.isRegularFile(FILE)) return DEFAULTS;
        try(var in=Files.newInputStream(FILE)) {
            var p=new Properties(); p.load(in);
            boolean development=devToolsAvailable();
            if(!development)p=productionProperties(p);
            diskCache=DiskCacheSettings.load(p);
            if(!development)diskCache=productionCache(diskCache);
            var values=new Values(readSampleSpacing(p),
                loadWorkerLimit(p),
                readFogMode(p,"renderDistanceFog",DEFAULTS.renderDistanceFog()),Boolean.parseBoolean(p.getProperty("clipDistance","true")),Integer.parseInt(p.getProperty("renderDistance",Integer.toString(DEFAULTS.renderDistance()))),readRamLimit(p),Double.parseDouble(p.getProperty("vramGiB",Double.toString(DEFAULTS.vramGiB()))),Boolean.parseBoolean(p.getProperty("enabled","true")),Boolean.parseBoolean(p.getProperty("steppedHeightmap",p.getProperty("voxelTerrain",Boolean.toString(DEFAULTS.steppedHeightmap())))),Boolean.parseBoolean(p.getProperty("wireframe","false")),Integer.parseInt(p.getProperty("biomeBlendMaxLod",Integer.toString(DEFAULTS.biomeBlendMaxLod()))),readFogMode(p,"atmosphericFog",DEFAULTS.atmosphericFog()),loadPreviewMode(p),Boolean.parseBoolean(p.getProperty("colorByLod","false")),Integer.parseInt(p.getProperty("minLodVisible","0")),Integer.parseInt(p.getProperty("maxLodVisible","18")),Boolean.parseBoolean(p.getProperty("performanceHud",Boolean.toString(DEFAULTS.performanceHud()))),loadTriangleHudMode(p),Boolean.parseBoolean(p.getProperty("tileDetailHud",Boolean.toString(DEFAULTS.tileDetailHud()))),Boolean.parseBoolean(p.getProperty("gpuSurfaceSampling","false")),loadPerformance(p),Integer.parseInt(p.getProperty("planeThreshold",Integer.toString(DEFAULTS.planeThreshold()))),Math.max(0,Integer.parseInt(p.getProperty("scatterStrength","15"))),Math.max(1,Math.min(20,Integer.parseInt(p.getProperty("scatterScale","4")))),Math.max(-50,Math.min(50,Integer.parseInt(p.getProperty("scatterSeedOffset","0")))),Integer.parseInt(p.getProperty("noiseBottom","-50")),Integer.parseInt(p.getProperty("noiseTop","50")),Integer.parseInt(p.getProperty("scatterMode",Integer.toString(DEFAULTS.scatterMode()))),Boolean.parseBoolean(p.getProperty("noiseEnabled",Boolean.toString(DEFAULTS.noiseEnabled()))),Boolean.parseBoolean(p.getProperty("opaqueLeaves","true")),Boolean.parseBoolean(p.getProperty("hiZOcclusion","false")),Boolean.parseBoolean(p.getProperty("hiZPaint","false")),Boolean.parseBoolean(p.getProperty("gpuBackfaceCulling","true")),Double.parseDouble(p.getProperty("hiZDataPollRate",Double.toString(DEFAULT_HIZ_DATA_POLL_RATE))),Boolean.parseBoolean(p.getProperty("frustumCullingEdges","false")),loadLodPlanner(p)==LodPlanner.SCREEN_SPACE,Integer.parseInt(p.getProperty("p0CoarsenTolerance",Integer.toString(DEFAULTS.lodLowerTolerance()))),Integer.parseInt(p.getProperty("p0RefineTolerance",Integer.toString(DEFAULTS.lodUpperTolerance()))),Boolean.parseBoolean(p.getProperty("asyncLodPlanning","true")),Double.parseDouble(p.getProperty("lodPlanHz",Double.toString(DEFAULTS.lodPlanHz()))),Integer.parseInt(p.getProperty("adaptiveMaxLod","6")),Boolean.parseBoolean(p.getProperty("advancedHud","false")),Boolean.parseBoolean(p.getProperty("renderTiles",p.getProperty("enabled","true"))),Boolean.parseBoolean(p.getProperty("drawCalls","true")),loadMeshFormat(p)==dev.faraway.k7q4m9.lod.mesh.TileMesh.Format.PACKED_QUADS,Boolean.parseBoolean(p.getProperty("adaptiveLods",Boolean.toString(Double.parseDouble(p.getProperty("vramGiB","0"))<0))),Boolean.parseBoolean(p.getProperty("showPlannedLods",Boolean.toString(loadPreviewMode(p)==1))),Boolean.parseBoolean(p.getProperty("generatePlaneTiles","true")),Boolean.parseBoolean(p.getProperty("tileSchema","1").equals("2")?p.getProperty("generateVoxelTiles","true"):"false"),Boolean.parseBoolean(p.getProperty("generateStructures","true")),Boolean.parseBoolean(p.getProperty("generateTrees","true")),Integer.parseInt(p.getProperty("anisotropicFiltering","4")),Boolean.parseBoolean(p.getProperty("randomizedTextures",p.getProperty("rotatedTextures","true"))),loadMipmapMode(p),Boolean.parseBoolean(p.getProperty("lockedOptions","true")),Boolean.parseBoolean(p.getProperty("hideLockedOptions",Boolean.toString(DEFAULTS.hideLockedOptions()))),Boolean.parseBoolean(p.getProperty("worldgenProfiling","false")),loadGeneration(p),Boolean.parseBoolean(p.getProperty("hiZDetailsHud",p.getProperty("advancedHud","false"))),Boolean.parseBoolean(p.getProperty("frustumCulling","true")),Boolean.parseBoolean(p.getProperty("generateHeightmapTiles",p.getProperty("generateVoxelTiles",Boolean.toString(!Boolean.parseBoolean(p.getProperty("planeOnly","false")))))),Boolean.parseBoolean(p.getProperty("masterEnabled","true")),Boolean.parseBoolean(p.getProperty("planTiles","true")),Boolean.parseBoolean(p.getProperty("disableVanillaCloud",Boolean.toString(DEFAULTS.disableVanillaCloud()))),readPositiveInteger(p,"renderDistanceOverride",BigInteger.ZERO),
                Boolean.parseBoolean(p.getProperty("limitRam",Double.parseDouble(p.getProperty("heapGiB","4"))==0?"false":"true")),
                Boolean.parseBoolean(p.getProperty("limitVram","true")),
                readAtmosphericFogLimit(p),readDistanceFogStart(p),readAtmosphericFogDistance(p),
                Boolean.parseBoolean(p.getProperty("transparentLodWater",Boolean.toString(DEFAULTS.transparentLodWater()))));
            return development?values:productionValues(values);
        } catch(Exception e) { FarAwayClient.LOGGER.warn("Invalid FarAway LOD settings; defaults used",e); return DEFAULTS; }
    }
}
