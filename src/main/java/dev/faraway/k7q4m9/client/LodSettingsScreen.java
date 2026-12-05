package dev.faraway.k7q4m9.client;

import dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Capacity;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Codec;
import dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Profile;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.math.BigDecimal;
import java.math.BigInteger;
/** Editable settings; changes are applied together after validation. */
public final class LodSettingsScreen extends Screen {
    private final SettingSlider[] sliders=new SettingSlider[20];
    private String error="";
    private static final double[] DISTANCE_OPTIONS={32,48,64,96,128,256,512,1024,2048,8192,32768,1048576,5303300};
    private EditBox customDistanceField,planRateField,sampleSpacingField;
    private final EditBox[] schedulerFields=new EditBox[5];
    private final EditBox[] toleranceFields=new EditBox[4];
    private static final String[] TOLERANCE_LABELS={"P0 Refine Tolerance","P0 Coarsen Tolerance","P1 Refine Tolerance","P1 Coarsen Tolerance"};
    private static final String[] TOLERANCE_KEYS={"p0_refine_tolerance","p0_coarsen_tolerance","p1_refine_tolerance","p1_coarsen_tolerance"};
    private static final String[] SCHEDULER_LABELS={"Plan Position Threshold (blocks)","Plan Rotation Threshold (deg)","Plan FOV Threshold (%)","Upload Time (ms)","Upload Size (MiB)"};
    private static final String[] SCHEDULER_KEYS={"plan_position","plan_rotation","plan_fov","upload_time","upload_size"};
    private BigDecimal sampleSpacing;
    private BigInteger distanceOverride,netherCap;
    private boolean asyncPlanning;
    private Button asyncButton,adaptiveButton;
    private boolean adaptiveLods;
    private EditBox planeThresholdField,diagnosticsRateField,netherRenderCapField;
    private boolean opaqueLeaves,transparentLodWater,hiZOcclusion,hiZPaint,gpuBackfaceCulling,frustumCullingEdges,frustumCulling;
    private Button hiZButton,hiZPaintButton,backfaceButton,frustumEdgesButton,frustumCullingButton;
    private Button opaqueLeavesButton,lodWaterButton,anisotropicButton,randomizedTexturesButton;
    private boolean randomizedTextures;
    private int anisotropicFiltering;
    private LodSettings.MipmapMode mipmapMode;
    private Button mipmapButton,lockedOptionsButton,hideLockedOptionsButton;
    private boolean lockedOptions,hideLockedOptions,worldgenProfiling;
    private Button worldgenProfilingButton;
    private LodSettings.ScratchTerrain scratchTerrain;
    private boolean tileGenPool;
    private Button scratchTerrainButton,tileGenPoolButton;
    private boolean selectedSurface;
    private Button selectedSurfaceButton;
    private SettingSlider genPoolLimit,genPoolMemory,vanillaRenderDistance,vanillaSimulationDistance;
    private boolean disableCloud,clipDistance,enabled,wireframe,colorByLod;
    private LodSettings.FogMode renderDistanceFog,atmosphericFog;
    private SettingSlider atmosphericFogLimit,distanceFogStart;
    private EditBox atmosphericFogDistance;
    private boolean masterEnabled,planTiles;
    private Button masterButton,planTilesButton;
    private Button atmosphericFogButton,cloudButton,clipButton,enabledButton,wireframeButton,renderDistanceFogButton,colorByLodButton;
    private boolean renderTiles,drawCalls;
    private Button renderTilesButton,drawCallsButton;
    private boolean performanceHud,tileDetailHud,advancedHud,hiZDetailsHud;
    private LodSettings.TriangleHudMode triangleHudMode;
    private Button advancedHudButton;
    private Button performanceHudButton,performanceButton,detailLevelButton;
    private Button generationPriorityButton,p0CoverageButton;
    private SettingSlider p0MinLodGap;
    private boolean prioritizeP0Coverage;
    private LodSettings.GenerationPriority generationPriority;
    private Button triangleHudButton,tileDetailHudButton,hiZDetailsHudButton,diskCacheDetailsHudButton;
    private boolean diskCacheDetailsHud;
    private int performance;
    private boolean gpuSurfaceSampling,screenSpaceLod,generatePlanes,generateVoxels,generateStructures,generateTrees;
    private Button meshingAlgorithmButton,vertexFetchButton,diagnosticsButton,progressiveButton;
    private boolean diagnosticsEnabled,progressiveTransitions,commandCompaction;
    private Button commandCompactionButton;
    private LodSettings.VertexFetch vertexFetch;
    private boolean binaryGreedy;
    private Button generatePlanesButton,generateVoxelsButton,structuresButton,treesButton;
    private LodSettings.TreeGeneration treeGeneration;
    private LodSettings.GroundPlants groundPlants;
    private Button treeGenerationButton,groundPlantsButton;
    private SettingSlider treeMaxLod,plantMaxLod,plantDensity;
    private Button screenSpaceButton;
    private Button gpuSurfaceButton;
    private LodSettings.GenerationBackend generationBackend;
    private Button freecamButton,debugcamButton,applyButton;
    private final java.util.Map<AbstractWidget,Integer> basicRows=new java.util.LinkedHashMap<>(),advancedRows=new java.util.LinkedHashMap<>(),debugRows=new java.util.LinkedHashMap<>();
    private final int[] pageScrollRows=new int[Tab.values().length];
    private final java.util.Map<Tab,int[]> pageRowsByPosition=new java.util.EnumMap<>(Tab.class);
    private final java.util.Map<Tab,int[]> pagePositionsByRow=new java.util.EnumMap<>(Tab.class);
    private record Section(Tab tab,int row) {}
    private final java.util.Map<Section,Button> sectionButtons=new java.util.LinkedHashMap<>();
    private static final java.util.Set<Section> expandedSections=new java.util.HashSet<>();
    private static final java.util.Map<Tab,Integer> rememberedRows=new java.util.EnumMap<>(Tab.class);
    private final java.util.Map<AbstractWidget,Runnable> settingDefaults=new java.util.LinkedHashMap<>();
    private static final int DEBUG_ROW_COUNT=64,ROW_STEP=24;
    private static final int NOISE_ROW=21,LAST_NOISE_DETAIL_ROW=24;
    private static final int PANEL_WIDTH=340,CONTROLS_WIDTH=310;
    private static final int TITLE_Y=6,TABS_Y=20,ROWS_Y=TABS_Y+ROW_STEP;
    private static final int PANEL_COLOR=0x80000000;
    private boolean diskCacheEnabled;
    private Capacity diskCapacity;
    private Profile cacheProfile;
    private Button diskCacheButton,diskCapacityButton,cacheCodecButton;
    private CacheLevelSlider cacheLevel;
    private EditBox customDiskCapacity,compressionProfilesField;
    private static final String[] CACHE_WORKER_LABELS={"Cache Read Workers","Cache Write Workers","Cache Decode Workers",
        "Cache Read Queue Budget (MiB)","Cache Write Queue Budget (MiB)"};
    private final EditBox[] evictionFields=new EditBox[5],cacheWorkerFields=new EditBox[CACHE_WORKER_LABELS.length];
    private static final String[] EVICTION_LABELS={"Recency Half-Life (h)","Minimum Generation Cost (ms)",
        "Maximum LOD Advantage (%)","Minimum Tile Size (KiB)","Tile Size Exponent"};
    private static final int DEBUG_OFF=0xFF00FF,DEBUG_MIDDLE=0x7F7FFF,DEBUG_ON=0x00FFFF;
    private Button previewButton,plannedLodsButton;
    private boolean showPlannedLods;
    private int previewMode;
    private int scatterMode;
    private boolean noiseEnabled;
    private Button noiseEnabledButton;
    private Button scatterModeButton;
    private enum Tab { BASIC, ADVANCED, DEVTOOLS }

    private enum DetailLevel {
        VERY_LOW("Very Low",11.313,ChatFormatting.GOLD),
        LOW("Low",8,ChatFormatting.DARK_GREEN),
        MEDIUM("Medium",LodSettings.DEFAULT_SAMPLE_PIXELS,ChatFormatting.DARK_GREEN),
        HIGH("High",4,ChatFormatting.DARK_GREEN),
        VERY_HIGH("Very High",2.828,ChatFormatting.RED);

        private final String label;
        private final BigDecimal pixels;
        private final ChatFormatting color;

        DetailLevel(String label,double pixels,ChatFormatting color) {
            this.label=label;
            this.pixels=BigDecimal.valueOf(pixels).stripTrailingZeros();
            this.color=color;
        }
    }
    private static Tab rememberedTab=Tab.BASIC;
    private Tab selected=LodSettings.devToolsAvailable()?rememberedTab:rememberedTab==Tab.DEVTOOLS?Tab.BASIC:rememberedTab;

    private Button basicTab,advancedTab,debugTab;
    private Button limitRamButton,limitVramButton;
    private boolean limitRam,limitVram;
    private final Screen parent;
    public LodSettingsScreen() { this(null); }
    public LodSettingsScreen(Screen parent) { super(Component.literal("FarAway Settings")); this.parent=parent; }
    @Override public void onClose() { if(parent!=null) minecraft.gui.setScreen(parent); else super.onClose(); }
    @Override protected void init() {
        var values=LodSettings.get();
        detailLevelButton=null;
        masterEnabled=values.masterEnabled();planTiles=values.planTiles();
        double heapSliderMax=Math.max(4,Math.max(Math.floor(LodSettings.maxHeapGiB()),Math.ceil(values.heapGiB())));
        limitRam=values.limitRam();limitVram=values.limitVram();
        double[] initial={values.samplePixels(),values.workers(),values.renderDistance(),values.heapGiB(),values.vramGiB(),values.biomeBlendMaxLod(),values.minLodVisible(),values.maxLodVisible(),values.previewMode(),values.planeThreshold(),values.scatterStrength(),values.scatterScale(),values.scatterSeedOffset(),values.noiseBottom(),values.noiseTop(),values.lodLowerTolerance(),values.lodUpperTolerance(),values.adaptiveMaxLod(),values.generation().scheduler().backgroundRefine(),values.generation().scheduler().backgroundCoarsen()};
        double[] min={1,1,1,1,1,-1,0,0,0,1,0,1,-50,-100,-100,0,0,0,0,0}, max={4,Math.max(1,Runtime.getRuntime().availableProcessors()),6_000_000,heapSliderMax,Math.max(4,Math.ceil(values.vramGiB())),18,18,18,3,100,100,20,50,100,100,90,100,18,100,90};
        String[] names={"Sample Spacing (px)","Worker Limit","Render Distance","RAM Limit","VRAM Limit","Biome Blend Distance","Nearest LOD","Farthest LOD","Preview","Plane Threshold","Scatter Strength","Scatter Scale","Scatter Offset","Noise Bottom","Noise Top","P0 Coarsen Tolerance (%)","P0 Refine Tolerance (%)","Adaptive Max LOD","P1 Refine Tolerance (%)","P1 Coarsen Tolerance (%)"};
        int left=controlsLeft(),top=TABS_Y;
        customDistanceField=null; planeThresholdField=null;
        java.util.Arrays.fill(sliders,null);
        boolean devTools=LodSettings.devToolsAvailable();
        int tabWidth=devTools?100:150,tabGap=devTools?5:10;
        basicTab=addRenderableWidget(withTooltip(
            new FlatButton(left,top,tabWidth,Component.literal("Basic"),b -> selectTab(Tab.BASIC)),"tab.basic"));
        advancedTab=addRenderableWidget(withTooltip(
            new FlatButton(left+tabWidth+tabGap,top,tabWidth,Component.literal("Advanced"),b -> selectTab(Tab.ADVANCED)),"tab.advanced"));
        debugTab=devTools?addRenderableWidget(withTooltip(
            new FlatButton(left+210,top,100,Component.literal("DevTools"),b -> selectTab(Tab.DEVTOOLS)),"tab.devtools")):null;
        for(int i=0;i<sliders.length;i++) {
            if(i==0 || i==8 || i==9 || i==15 || i==16 || i==18 || i==19) continue;
            int sliderX=(i==16 || i==7 || i==1 || i==2 || i==13 || i==14)?left+160:left;
            int sliderY=top+(i==2?164:i==17?140:i>=15?116:i==13?92:i==14?68:i>=10?68+(i-10)*24:i==5?92:i==7?68:i==1 || i==3 || i==6?44:68);
            sliders[i]=new SettingSlider(sliderX,sliderY,150,names[i],min[i],max[i],initial[i],i);
            if(i==5) sliders[i].setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal("Maximum LOD level with biome blending. Off disables blending.")));
            addRenderableWidget(sliders[i]);
        }
        limitRamButton=addRenderableWidget(new FlatButton(left,top,150,limitRamLabel(),b -> {
            limitRam=!limitRam;b.setMessage(limitRamLabel());updateWidgetStates();
        }));
        limitVramButton=addRenderableWidget(new FlatButton(left+160,top,150,limitVramLabel(),b -> {
            limitVram=!limitVram;b.setMessage(limitVramLabel());updateWidgetStates();
        }));
        sampleSpacing=values.sampleSpacing();
        sampleSpacingField=new EditBox(font,left+264,top+44,46,20,Component.literal("Sample Spacing (px)"));
        sampleSpacingField.setMaxLength(Integer.MAX_VALUE);
        sampleSpacingField.setValue(sampleSpacing.toString());
        String[] lastSpacingText={sampleSpacingField.getValue()};
        sampleSpacingField.setResponder(text -> {
            if(!text.matches("[0-9]*([.,][0-9]*)?([eE][+-]?[0-9]*)?")) {
                sampleSpacingField.setValue(lastSpacingText[0]);
                return;
            }
            lastSpacingText[0]=text;
            try {
                sampleSpacing=new BigDecimal(text.replace(',','.'));
            } catch(NumberFormatException incomplete) {
                sampleSpacing=null;
            }
            if(detailLevelButton!=null)updateDetailLevelButton();
        });
        addRenderableWidget(sampleSpacingField);

        masterButton=addRenderableWidget(new FlatButton(left,top,CONTROLS_WIDTH,masterLabel(),b -> {masterEnabled=!masterEnabled;b.setMessage(masterLabel());updateWidgetStates();}));
        planTilesButton=addRenderableWidget(new FlatButton(left,top,CONTROLS_WIDTH,planTilesLabel(),b -> {planTiles=!planTiles;b.setMessage(planTilesLabel());}));

        adaptiveLods=values.adaptiveLods();
        adaptiveButton=addRenderableWidget(new FlatButton(left,top+140,150,adaptiveLabel(),b -> {adaptiveLods=!adaptiveLods;b.setMessage(adaptiveLabel());updateWidgetStates();}));

        asyncPlanning=values.asyncLodPlanning();
        asyncButton=addRenderableWidget(new FlatButton(left,top+68,150,asyncLabel(),b -> {asyncPlanning=!asyncPlanning;b.setMessage(asyncLabel());}));
        planRateField=new EditBox(font,left+250,top+68,60,20,Component.literal("LOD Plan Rate (Hz)"));planRateField.setMaxLength(8);planRateField.setValue(Double.toString(values.lodPlanHz()));addRenderableWidget(planRateField);
        var scheduler=values.generation().scheduler();
        int[] tolerances={values.lodUpperTolerance(),values.lodLowerTolerance(),scheduler.backgroundRefine(),scheduler.backgroundCoarsen()};
        for(int i=0;i<toleranceFields.length;i++) {
            var field=new EditBox(font,left,top,36,20,Component.literal(TOLERANCE_LABELS[i]+" (%)"));
            field.setMaxLength(3);field.setValue(Integer.toString(tolerances[i]));digitsOnly(field);
            toleranceFields[i]=addRenderableWidget(field);
        }
        String[] schedulerValues={Double.toString(scheduler.position()),Double.toString(scheduler.rotation()),Double.toString(scheduler.fovPercent()),Double.toString(scheduler.uploadMs()),Integer.toString(scheduler.uploadMiB())};
        for(int i=0;i<schedulerFields.length;i++) {
            var field=new EditBox(font,left,top,50,20,Component.literal(SCHEDULER_LABELS[i]));
            field.setMaxLength(12);field.setValue(schedulerValues[i]);
            schedulerFields[i]=addRenderableWidget(field);
        }

        previewMode=values.previewMode();
        previewButton=addRenderableWidget(new FlatButton(left,top+92,100,previewLabel(),b -> { previewMode=previewMode==0?2:previewMode==2?3:0; b.setMessage(previewLabel()); }));

        showPlannedLods=values.showPlannedLods();
        plannedLodsButton=addRenderableWidget(new FlatButton(left,top+116,150,plannedLodsLabel(),b -> {showPlannedLods=!showPlannedLods;b.setMessage(plannedLodsLabel());}));

        planeThresholdField=new EditBox(font,left+260,top+44,50,20,Component.literal("Plane Threshold"));
        planeThresholdField.setMaxLength(3);
        planeThresholdField.setValue(Integer.toString(values.planeThreshold()));
        digitsOnly(planeThresholdField);
        addRenderableWidget(planeThresholdField);
        noiseEnabled=values.noiseEnabled();
        noiseEnabledButton=addRenderableWidget(new FlatButton(left,top+44,153,noiseEnabledLabel(),b -> setNoiseEnabled(!noiseEnabled)));
        scatterMode=values.scatterMode();
        scatterModeButton=addRenderableWidget(new FlatButton(left+157,top+44,153,scatterModeLabel(),b -> { scatterMode=1-scatterMode; b.setMessage(scatterModeLabel()); }));
        customDistanceField=new EditBox(font,left+114,top+44,46,20,Component.literal("Override Render Distance"));
        distanceOverride=values.renderDistanceOverride();
        customDistanceField.setMaxLength(Integer.MAX_VALUE);
        customDistanceField.setValue(distanceOverride.signum()==0?"":distanceOverride.toString());
        digitsOnly(customDistanceField,() -> distanceOverride=readDistanceField(customDistanceField));
        addRenderableWidget(customDistanceField);
        netherRenderCapField=new EditBox(font,left+250,top+44,60,20,Component.literal("Nether Render Distance Cap"));
        netherCap=values.generation().netherRenderCap();
        netherRenderCapField.setMaxLength(Integer.MAX_VALUE);
        netherRenderCapField.setValue(netherCap.toString());
        digitsOnly(netherRenderCapField,() -> netherCap=readDistanceField(netherRenderCapField));
        addRenderableWidget(netherRenderCapField);
        renderDistanceFog=values.renderDistanceFog(); atmosphericFog=values.atmosphericFog();
        disableCloud=values.disableVanillaCloud(); clipDistance=values.clipDistance(); enabled=values.enabled(); wireframe=values.wireframe(); colorByLod=values.colorByLod();
        enabledButton=addRenderableWidget(new FlatButton(left,top+44,150,enabledLabel(), b -> { enabled=!enabled; b.setMessage(enabledLabel()); }));
        clipButton=addRenderableWidget(new FlatButton(left+160,top+116,150,clipLabel(), b -> { clipDistance=!clipDistance; b.setMessage(clipLabel()); }));
        performance=values.performance(); performanceHud=values.performanceHud();
        performanceHudButton=addRenderableWidget(new FlatButton(left,top+92,150,performanceHudLabel(), b -> { performanceHud=!performanceHud; b.setMessage(performanceHudLabel()); }));
        performanceButton=addRenderableWidget(new FlatButton(left+160,top+44,150,performanceLabel(),b -> { performance=(performance+1)%4; updateEffortButton(); }));
        generationPriority=values.generation().priority();
        generationPriorityButton=addRenderableWidget(new FlatButton(left,top,CONTROLS_WIDTH,generationPriorityLabel(),b -> {
            generationPriority=generationPriority.next();
            updateGenerationPriorityButton();
            updateWidgetStates();
        }));
        updateGenerationPriorityButton();
        prioritizeP0Coverage=values.generation().prioritizeP0Coverage();
        p0CoverageButton=addRenderableWidget(new FlatButton(left,top,150,p0CoverageLabel(),b -> {
            prioritizeP0Coverage=!prioritizeP0Coverage;
            b.setMessage(p0CoverageLabel());
            updateWidgetStates();
        }));
        p0MinLodGap=addRenderableWidget(new SettingSlider(left+160,top,150,"P0 Min LOD Gap",1,18,values.generation().p0MinLodGap(),26));
        detailLevelButton=addRenderableWidget(new FlatButton(left,top+68,310,detailLevelLabel(detailLevel()),b -> {
            var current=detailLevel();
            var levels=DetailLevel.values();
            setSampleSpacing(levels[current==null?0:(current.ordinal()+1)%levels.length].pixels);
        }));
        updateDetailLevelButton();updateEffortButton();

        renderTiles=values.renderTiles();drawCalls=values.drawCalls();
        renderTilesButton=addRenderableWidget(new FlatButton(left,top+140,150,renderTilesLabel(),b -> {renderTiles=!renderTiles;b.setMessage(renderTilesLabel());}));
        drawCallsButton=addRenderableWidget(new FlatButton(left,top+164,150,drawCallsLabel(),b -> {drawCalls=!drawCalls;b.setMessage(drawCallsLabel());}));
        advancedHud=values.advancedHud();
        advancedHudButton=addRenderableWidget(new FlatButton(left,top+188,150,advancedHudLabel(),b -> {advancedHud=!advancedHud;b.setMessage(advancedHudLabel());}));
        triangleHudMode=values.triangleHudMode();
        tileDetailHud=values.tileDetailHud();
        hiZDetailsHud=values.hiZDetailsHud();
        triangleHudButton=addRenderableWidget(new FlatButton(left,top,150,triangleHudLabel(),b -> {
            var modes=LodSettings.TriangleHudMode.values();
            triangleHudMode=modes[(triangleHudMode.ordinal()+1)%modes.length];
            b.setMessage(triangleHudLabel());
        }));
        tileDetailHudButton=addRenderableWidget(new FlatButton(left,top,150,tileDetailHudLabel(),b -> {
            tileDetailHud=!tileDetailHud;b.setMessage(tileDetailHudLabel());
        }));
        hiZDetailsHudButton=addRenderableWidget(new FlatButton(left,top,150,hiZDetailsHudLabel(),b -> {
            hiZDetailsHud=!hiZDetailsHud;b.setMessage(hiZDetailsHudLabel());
        }));
        diskCacheDetailsHud=LodSettings.diskCache().detailsHud();
        diskCacheDetailsHudButton=addRenderableWidget(new FlatButton(left,top,150,diskCacheDetailsHudLabel(),b -> {
            diskCacheDetailsHud=!diskCacheDetailsHud;b.setMessage(diskCacheDetailsHudLabel());
        }));

        atmosphericFogButton=addRenderableWidget(new FlatButton(left+160,top,150,atmosphericFogLabel(),b -> {
            atmosphericFog=atmosphericFog.next(); b.setMessage(atmosphericFogLabel());updateWidgetStates();
        }));
        atmosphericFogLimit=addRenderableWidget(new SettingSlider(left+160,top,150,"Atmospheric Limit",0,100,values.atmosphericFogLimit(),24));
        atmosphericFogDistance=new EditBox(font,left+160,top,150,20,Component.literal("Atmospheric Fog Distance in chunks"));
        atmosphericFogDistance.setMaxLength(7);
        atmosphericFogDistance.setValue(Integer.toString(values.atmosphericFogDistance()));
        atmosphericFogDistance.setHint(Component.literal(Integer.toString(LodSettings.DEFAULT_ATMOSPHERIC_FOG_DISTANCE)));
        digitsOnly(atmosphericFogDistance);
        addRenderableWidget(atmosphericFogDistance);
        cloudButton=addRenderableWidget(new FlatButton(left,top+140,150,cloudLabel(),b -> { disableCloud=!disableCloud; b.setMessage(cloudLabel()); }));
        renderDistanceFogButton=addRenderableWidget(new FlatButton(left,top,150,renderDistanceFogLabel(),b -> {
            renderDistanceFog=renderDistanceFog.next(); b.setMessage(renderDistanceFogLabel());updateWidgetStates();
        }));
        distanceFogStart=addRenderableWidget(new SettingSlider(left,top,150,"Distance Fog Start",0,99,values.distanceFogStart(),25));

        colorByLodButton=addRenderableWidget(new FlatButton(left+105,top+92,100,colorByLodLabel(), b -> { colorByLod=!colorByLod; b.setMessage(colorByLodLabel()); }));
        wireframeButton=addRenderableWidget(new FlatButton(left+210,top+92,100,wireframeLabel(), b -> { wireframe=!wireframe; b.setMessage(wireframeLabel()); }));
        gpuSurfaceSampling=false;generationBackend=values.generation().backend();
        gpuSurfaceButton=addRenderableWidget(new FlatButton(left+160,top+44,150,gpuSurfaceLabel(),b -> { var modes=LodSettings.GenerationBackend.values();generationBackend=modes[(generationBackend.ordinal()+1)%modes.length];b.setMessage(gpuSurfaceLabel()); }));
        freecamButton=addRenderableWidget(new FlatButton(left+160,top+92,150,freecamLabel(),b -> { Freecam.toggleFreecam(); updateCameraLabels(); }));

        debugcamButton=addRenderableWidget(new FlatButton(left,top+140,150,debugcamLabel(),b -> { Freecam.toggle(); updateCameraLabels(); }));


        var vegetation=values.generation().vegetation();
        treeGeneration=vegetation.trees();groundPlants=vegetation.plants();
        treeGenerationButton=addRenderableWidget(new FlatButton(left,top,CONTROLS_WIDTH,treeGenerationLabel(),b -> {
            var modes=LodSettings.TreeGeneration.values();
            treeGeneration=modes[(treeGeneration.ordinal()+1)%modes.length];
            b.setMessage(treeGenerationLabel());
        }));
        groundPlantsButton=addRenderableWidget(new FlatButton(left,top,CONTROLS_WIDTH,groundPlantsLabel(),b -> {
            var modes=LodSettings.GroundPlants.values();
            groundPlants=modes[(groundPlants.ordinal()+1)%modes.length];
            b.setMessage(groundPlantsLabel());updateWidgetStates();
        }));
        treeMaxLod=addRenderableWidget(new SettingSlider(left,top,CONTROLS_WIDTH,"Tree Geometry Max LOD",0,3,vegetation.treeMaxLod(),27));
        plantMaxLod=addRenderableWidget(new SettingSlider(left,top,150,"Ground Plant Max LOD",0,3,vegetation.plantMaxLod(),27));
        plantDensity=addRenderableWidget(new SettingSlider(left,top,150,"Ground Plant Density",1,4,vegetation.plantDensity()/25,28));
        opaqueLeaves=values.opaqueLeaves();
        transparentLodWater=values.transparentLodWater();
        lodWaterButton=addRenderableWidget(new FlatButton(left+160,top,150,lodWaterLabel(),b -> {
            transparentLodWater=!transparentLodWater;
            b.setMessage(lodWaterLabel());
        }));
        opaqueLeavesButton=addRenderableWidget(new FlatButton(left+160,top+68,150,opaqueLeavesLabel(),b -> {opaqueLeaves=!opaqueLeaves;b.setMessage(opaqueLeavesLabel());}));

        mipmapMode=values.mipmapMode();
        mipmapButton=addRenderableWidget(new FlatButton(left,top,150,mipmapLabel(),button -> {
            mipmapMode=mipmapMode.next();
            button.setMessage(mipmapLabel());
        }));
        lockedOptions=values.lockedOptions();
        hideLockedOptions=values.hideLockedOptions();
        lockedOptionsButton=addRenderableWidget(new FlatButton(left,top,150,lockedOptionsLabel(),button -> {
            lockedOptions=!lockedOptions;
            button.setMessage(lockedOptionsLabel());
        }));
        hideLockedOptionsButton=addRenderableWidget(new FlatButton(left+160,top,150,hideLockedOptionsLabel(),button -> {
            hideLockedOptions=!hideLockedOptions;
            button.setMessage(hideLockedOptionsLabel());
        }));
        worldgenProfiling=values.worldgenProfiling();
        worldgenProfilingButton=addRenderableWidget(new FlatButton(left+160,top,150,worldgenProfilingLabel(),button -> {
            worldgenProfiling=!worldgenProfiling;
            button.setMessage(worldgenProfilingLabel());
        }));

        var generation=values.generation();
        scratchTerrain=generation.scratchTerrain();
        tileGenPool=generation.poolEnabled();
        selectedSurface=generation.selectedSurface();
        selectedSurfaceButton=addRenderableWidget(new FlatButton(left,top,310,selectedSurfaceLabel(),button -> {
            selectedSurface=!selectedSurface;
            button.setMessage(selectedSurfaceLabel());
        }));
        scratchTerrainButton=addRenderableWidget(new FlatButton(left,top,310,scratchTerrainLabel(),button -> {
            var modes=LodSettings.ScratchTerrain.values();
            scratchTerrain=modes[(scratchTerrain.ordinal()+1)%modes.length];
            button.setMessage(scratchTerrainLabel());
        }));
        tileGenPoolButton=addRenderableWidget(new FlatButton(left,top,310,tileGenPoolLabel(),button -> setTileGenPool(!tileGenPool)));
        vanillaRenderDistance=addRenderableWidget(new SettingSlider(left,top,150,"Vanilla Render Distance",
            2,LodSettings.maxVanillaDistance(),generation.vanillaRenderDistance(),20));
        vanillaSimulationDistance=addRenderableWidget(new SettingSlider(left+160,top,150,"Vanilla Simulation Distance",
            5,LodSettings.maxVanillaDistance(),generation.vanillaSimulationDistance(),21));
        genPoolLimit=addRenderableWidget(new SettingSlider(left,top,150,"Gen. Pool Limit",1,8,generation.poolMultiplier(),22));
        genPoolMemory=addRenderableWidget(new SettingSlider(left+160,top,150,"Gen. Pool Memory",0,512,generation.poolMiB(),23));

        anisotropicFiltering=values.anisotropicFiltering();
        anisotropicButton=addRenderableWidget(new FlatButton(left,top,310,anisotropicLabel(),b -> {anisotropicFiltering=anisotropicFiltering==16?1:anisotropicFiltering*2;b.setMessage(anisotropicLabel());}));
        randomizedTextures=values.randomizedTextures();
        randomizedTexturesButton=addRenderableWidget(new FlatButton(left+160,top,150,randomizedTexturesLabel(),b -> {randomizedTextures=!randomizedTextures;b.setMessage(randomizedTexturesLabel());}));

        frustumCullingEdges=values.frustumCullingEdges();
        frustumEdgesButton=addRenderableWidget(new FlatButton(left+160,top+116,150,frustumEdgesLabel(),b -> {frustumCullingEdges=!frustumCullingEdges;b.setMessage(frustumEdgesLabel());}));

        hiZOcclusion=values.hiZOcclusion();
        hiZButton=addRenderableWidget(new FlatButton(left,top+44,150,hiZLabel(),b -> {hiZOcclusion=!hiZOcclusion;b.setMessage(hiZLabel());}));

        diagnosticsRateField=new EditBox(font,left+110,top+68,40,20,Component.literal("Diagnostics Update Rate (Hz)"));
        diagnosticsRateField.setMaxLength(10);diagnosticsRateField.setValue(Double.toString(values.generation().diagnostics().hz()));
        diagnosticsRateField.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal("0.1-60 Hz. Controls statistics, HUD snapshots and asynchronous Hi-Z diagnostics readback. Timings are still recorded at their normal frequency; visibility is tested every frame.")));
        addRenderableWidget(diagnosticsRateField);
        diagnosticsEnabled=values.generation().diagnostics().enabled();
        diagnosticsButton=addRenderableWidget(new FlatButton(left,top,150,diagnosticsLabel(),b->{diagnosticsEnabled=!diagnosticsEnabled;b.setMessage(diagnosticsLabel());}));
        diagnosticsButton.setTooltip(Tooltip.create(Component.literal("Collect diagnostics and prepare HUD snapshots. Off stops diagnostics-only timers and readbacks, while rendering and culling continue.")));
        commandCompaction=values.generation().commandCompaction();
        commandCompactionButton=addRenderableWidget(new FlatButton(left,top,310,commandCompactionLabel(),b->{commandCompaction=!commandCompaction;b.setMessage(commandCompactionLabel());}));
        progressiveTransitions=values.generation().progressiveTransitions();
        progressiveButton=addRenderableWidget(new FlatButton(left,top,310,progressiveLabel(),b->{progressiveTransitions=!progressiveTransitions;b.setMessage(progressiveLabel());}));
        progressiveButton.setTooltip(Tooltip.create(Component.literal("Show each finer tile as soon as its GPU mesh is ready. The previous mesh fills the remaining regions without resampling terrain. Off switches overlapping replacements together. Changing this does not regenerate tiles.")));
        hiZPaint=values.hiZPaint();
        hiZPaintButton=addRenderableWidget(new FlatButton(left,top+116,150,hiZPaintLabel(),b -> {hiZPaint=!hiZPaint;b.setMessage(hiZPaintLabel());}));

        gpuBackfaceCulling=values.gpuBackfaceCulling();
        backfaceButton=addRenderableWidget(new FlatButton(left+160,top+92,150,backfaceLabel(),b -> {gpuBackfaceCulling=!gpuBackfaceCulling;b.setMessage(backfaceLabel());}));

        frustumCulling=values.frustumCulling();
        frustumCullingButton=addRenderableWidget(new FlatButton(left,top,150,frustumCullingLabel(),b -> {
            frustumCulling=!frustumCulling;b.setMessage(frustumCullingLabel());
        }));

        screenSpaceLod=values.screenSpaceLod();
        screenSpaceButton=addRenderableWidget(new FlatButton(left,top+68,150,screenSpaceLabel(),b -> {screenSpaceLod=!screenSpaceLod;b.setMessage(screenSpaceLabel());}));

        binaryGreedy=values.generation().binaryGreedyMeshing();
        vertexFetch=values.generation().vertexFetch();
        vertexFetchButton=addRenderableWidget(new FlatButton(left,top,150,vertexFetchLabel(),b -> {
            vertexFetch=vertexFetch==LodSettings.VertexFetch.INSTANCED?LodSettings.VertexFetch.PROGRAMMABLE:LodSettings.VertexFetch.INSTANCED; b.setMessage(vertexFetchLabel());
        }));
        vertexFetchButton.setTooltip(Tooltip.create(Component.literal("Read the same 8-byte quad records through instanced attributes or programmable buffer fetches. Changing this does not regenerate tiles. Requires OpenGL compute and shader draw parameters.")));
        meshingAlgorithmButton=addRenderableWidget(new FlatButton(left,top,150,meshingAlgorithmLabel(),button -> {
            binaryGreedy=!binaryGreedy;
            button.setMessage(meshingAlgorithmLabel());
            updateWidgetStates();
        }));
        meshingAlgorithmButton.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(
            "Choose classic Greedy or Binary Greedy face merging. Mesh Format independently controls geometry storage. Existing tiles remain visible until replacements are ready.")));

        generatePlanes=values.generatePlaneTiles();generateVoxels=values.generateVoxelTiles();
        generateStructures=values.generateStructures();generateTrees=values.generateTrees();
        generateHeightmaps=values.generateHeightmapTiles();
        generateHeightmapsButton=addRenderableWidget(new FlatButton(left,top,150,generateHeightmapsLabel(),b -> {generateHeightmaps=!generateHeightmaps;b.setMessage(generateHeightmapsLabel());updateWidgetStates();}));

        generatePlanesButton=addRenderableWidget(new FlatButton(left,top,150,generatePlanesLabel(),b -> {generatePlanes=!generatePlanes;b.setMessage(generatePlanesLabel());updateWidgetStates();}));
        generateVoxelsButton=addRenderableWidget(new FlatButton(left,top,150,generateVoxelsLabel(),b -> {generateVoxels=!generateVoxels;b.setMessage(generateVoxelsLabel());updateWidgetStates();}));
        structuresButton=addRenderableWidget(new FlatButton(left,top,150,structuresLabel(),b -> {generateStructures=!generateStructures;b.setMessage(structuresLabel());}));
        treesButton=addRenderableWidget(new FlatButton(left,top,150,treesLabel(),b -> {generateTrees=!generateTrees;b.setMessage(treesLabel());}));


        addRenderableWidget(withTooltip(
            new FlatButton(left,footerY(),100,Component.literal("Reset Settings"),button -> resetSettings()),"action.reset_settings"));
        applyButton=addRenderableWidget(withTooltip(
            new FlatButton(left+105,footerY(),100,Component.literal("Apply"),button -> save()),"action.apply"));
        addRenderableWidget(withTooltip(
            new FlatButton(left+210,footerY(),100,Component.literal("Cancel"),button -> onClose()),"action.cancel"));

        initializeDiskCacheControls(left,top);
        configureBasicLayout(left);
        configureAdvancedLayout(left);
        configureDebugLayout(left);
        configureSections(left);
        bindDefaults();
        selectTab(selected);
        updateWidgetStates();
    }
    private void selectTab(Tab tab) {
        if(tab==Tab.DEVTOOLS&&!LodSettings.devToolsAvailable())tab=Tab.BASIC;
        selected=tab; rememberedTab=tab; setFocused(null);
        basicTab.active=tab!=Tab.BASIC;advancedTab.active=tab!=Tab.ADVANCED;
        if(debugTab!=null)debugTab.active=tab!=Tab.DEVTOOLS;
        layoutPage();
    }
    private void configureBasicLayout(int left) {
        basicRows.clear();
        pageControl(basicRows,masterButton,left,0,CONTROLS_WIDTH,"enable_faraway");
        pageControl(basicRows,enabledButton,left,1,150,"generate_tiles");
        pageControl(basicRows,renderTilesButton,left+160,1,150,"render_tiles");
        pageControl(basicRows,detailLevelButton,left,2,150);
        pageControl(basicRows,performanceButton,left+160,2,150);
        pageControl(basicRows,sliders[2],left,3,CONTROLS_WIDTH,"render_distance");
    }
    private void configureAdvancedLayout(int left) {
        advancedRows.clear();
        pageControl(advancedRows,limitRamButton,left,1,150,"limit_ram");
        pageControl(advancedRows,limitVramButton,left+160,1,150,"limit_vram");
        pageControl(advancedRows,sliders[3],left,2,150,"ram");
        pageControl(advancedRows,sliders[4],left+160,2,150,"vram");
        pageControl(advancedRows,sliders[5],left,5,CONTROLS_WIDTH,"biome_blend_distance");
        pageControl(advancedRows,adaptiveButton,left,6,150,"adaptive_lod");
        pageControl(advancedRows,sliders[17],left+160,6,150,"adaptive_max_lod");
        pageControl(advancedRows,generationPriorityButton,left,7,CONTROLS_WIDTH);
        pageControl(advancedRows,p0CoverageButton,left,8,150,"p0_coverage");
        pageControl(advancedRows,p0MinLodGap,left+160,8,150,"p0_min_lod_gap");
        pageControl(advancedRows,planTilesButton,left,9,CONTROLS_WIDTH,"plan_tiles");
        pageControl(advancedRows,renderDistanceFogButton,left,12,150,"render_distance_fog");
        pageControl(advancedRows,atmosphericFogButton,left+160,12,150,"atmospheric_fog");
        pageControl(advancedRows,distanceFogStart,left,13,150,"distance_fog_start");
        pageControl(advancedRows,atmosphericFogLimit,left+160,13,150,"atmospheric_fog_limit");
        pageControl(advancedRows,atmosphericFogDistance,left+160,14,150,"atmospheric_fog_distance");
        pageControl(advancedRows,anisotropicButton,left,15,150,"anisotropic_filtering");
        pageControl(advancedRows,randomizedTexturesButton,left+160,15,150,"randomized_textures");
        pageControl(advancedRows,opaqueLeavesButton,left,16,150,"opaque_leaves");
        pageControl(advancedRows,lodWaterButton,left+160,16,150,"lod_water");
        pageControl(advancedRows,diskCacheButton,left,19,150,"persistent_cache");
        pageControl(advancedRows,diskCapacityButton,left+160,19,150);
        pageControl(advancedRows,cacheCodecButton,left,20,150,"cache_compression");
        pageControl(advancedRows,cacheLevel,left+160,20,150,"compression_level");
        pageControl(advancedRows,customDiskCapacity,left+160,21,150);
        pageControl(advancedRows,treeGenerationButton,left,24,CONTROLS_WIDTH,"tree_generation");
        pageControl(advancedRows,treeMaxLod,left,25,CONTROLS_WIDTH,"tree_geometry_max_lod");
        pageControl(advancedRows,groundPlantsButton,left,26,CONTROLS_WIDTH,"ground_plants");
        pageControl(advancedRows,plantMaxLod,left,27,150,"ground_plant_max_lod");
        pageControl(advancedRows,plantDensity,left+160,27,150,"ground_plant_density");
    }

    private void initializeDiskCacheControls(int left,int top) {
        var current=LodSettings.diskCache();
        diskCacheEnabled=current.enabled();
        diskCapacity=current.capacity();
        cacheProfile=current.profile();
        diskCacheButton=addRenderableWidget(new FlatButton(left,top,150,coloredToggleLabel("Persistent Cache",diskCacheEnabled),b -> {
            diskCacheEnabled=!diskCacheEnabled;b.setMessage(coloredToggleLabel("Persistent Cache",diskCacheEnabled));
        }));
        diskCapacityButton=addRenderableWidget(new FlatButton(left,top,150,diskCapacityLabel(),b -> {
            var choices=Capacity.values();
            setDiskCapacity(choices[(diskCapacity.ordinal()+1)%choices.length]);
        }));
        cacheCodecButton=addRenderableWidget(new FlatButton(left,top,150,cacheCodecLabel(),b -> {
            var choices=Codec.values();
            cacheProfile=Profile.defaults(choices[(cacheProfile.codec().ordinal()+1)%choices.length]);
            b.setMessage(cacheCodecLabel());cacheLevel.sync();
        }));
        cacheLevel=addRenderableWidget(new CacheLevelSlider(left,top));
        customDiskCapacity=new EditBox(font,left,top,150,20,Component.literal("Custom Capacity (MiB)"));
        customDiskCapacity.setMaxLength(12);customDiskCapacity.setValue(Long.toString(current.customMiB()));
        digitsOnly(customDiskCapacity,this::updateDiskCapacityTooltip);

        addRenderableWidget(customDiskCapacity);
        updateDiskCapacityTooltip();

        for(int i=0;i<evictionFields.length;i++) {
            var field=new EditBox(font,left,top,150,20,Component.literal(EVICTION_LABELS[i]));
            field.setMaxLength(12);
            evictionFields[i]=addRenderableWidget(field);

        }
        populateEviction(current.eviction());
        for(int i=0;i<cacheWorkerFields.length;i++) {
            var field=new EditBox(font,left,top,60,20,Component.literal(CACHE_WORKER_LABELS[i]));
            field.setMaxLength(i>=3?3:1);
            cacheWorkerFields[i]=addRenderableWidget(field);

        }
        populateCacheWorkers(current.workers());
        for(var field:cacheWorkerFields)digitsOnly(field);
        compressionProfilesField=new EditBox(font,left,top,310,20,Component.literal("Compression Test Profiles"));
        compressionProfilesField.setMaxLength(1024);
        compressionProfilesField.setValue(current.compressionTestProfiles());
        compressionProfilesField.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(
            "Comma-separated profiles: none, lz4-fast, lz4-hc-1 to lz4-hc-17, zstd-1 to zstd-22, zstd-fast-1 to zstd-fast-20.")));
        addRenderableWidget(compressionProfilesField);

    }

    private void populateCacheWorkers(DiskCacheSettings.Workers workers) {
        int[] values=cacheWorkerValues(workers);
        for(int i=0;i<values.length;i++)cacheWorkerFields[i].setValue(Integer.toString(values[i]));
    }

    private static int[] cacheWorkerValues(DiskCacheSettings.Workers workers) {
        return new int[]{workers.read(),workers.write(),workers.decode(),workers.readQueueMiB(),workers.writeQueueMiB()};
    }

    private void setDiskCapacity(Capacity capacity) {
        diskCapacity=capacity;
        diskCapacityButton.setMessage(diskCapacityLabel());
        updateDiskCapacityTooltip();
        layoutPage();
    }

    private void updateDiskCapacityTooltip() {
        Component limit=switch(diskCapacity) {
            case UNLIMITED -> Component.translatable("tooltip.faraway.settings.disk_capacity.unlimited");
            case CUSTOM -> customDiskCapacity.getValue().isEmpty()
                ?Component.translatable("tooltip.faraway.settings.disk_capacity.custom")
                :Component.literal(customDiskCapacity.getValue()+" MiB");
            default -> Component.literal(diskCapacity.mib()<1024?diskCapacity.mib()+" MB":diskCapacity.mib()/1024+" GB");
        };
        diskCapacityButton.setTooltip(Tooltip.create(Component.translatable("tooltip.faraway.settings.disk_capacity",limit)));
    }

    private Component diskCapacityLabel() { return Component.literal("Disk Capacity: "+diskCapacity.label); }
    private Component cacheCodecLabel() {
        return Component.literal("Cache Compression: "+(cacheProfile.codec()==Codec.NONE?"None":cacheProfile.codec().name()));
    }
    private void populateEviction(DiskCacheSettings.Eviction policy) {
        double[] values={policy.halfLifeHours(),policy.minGenerationMs(),policy.lodAdvantagePercent(),policy.minTileKiB(),policy.sizeExponent()};
        for(int i=0;i<values.length;i++)evictionFields[i].setValue(Double.toString(values[i]));
    }
    private DiskCacheSettings draftDiskCache() {
        long custom=LodSettings.diskCache().customMiB();
        if(diskCapacity==Capacity.CUSTOM || !customDiskCapacity.getValue().isEmpty())
            custom=Long.parseLong(customDiskCapacity.getValue());
        if(custom<=0 && diskCapacity!=Capacity.CUSTOM)custom=LodSettings.diskCache().customMiB();
        var e=evictionFields;
        return new DiskCacheSettings(diskCacheEnabled,cacheProfile,diskCapacity,custom,new DiskCacheSettings.Eviction(
            Double.parseDouble(e[0].getValue()),Double.parseDouble(e[1].getValue()),Double.parseDouble(e[2].getValue()),
            Double.parseDouble(e[3].getValue()),Double.parseDouble(e[4].getValue())),
            new DiskCacheSettings.Workers(Integer.parseInt(cacheWorkerFields[0].getValue()),Integer.parseInt(cacheWorkerFields[1].getValue()),
                Integer.parseInt(cacheWorkerFields[2].getValue()),Integer.parseInt(cacheWorkerFields[3].getValue()),
                Integer.parseInt(cacheWorkerFields[4].getValue())),diskCacheDetailsHud,
            compressionProfilesField.getValue().strip());
    }

    private final class CacheLevelSlider extends FlatSlider {
        CacheLevelSlider(int x,int y) { super(x,y,150);sync(); }
        private int steps() { return switch(cacheProfile.codec()) {case NONE -> 1;case LZ4 -> 17;case ZSTD -> 41;}; }
        void sync() {
            int level=cacheProfile.level();
            value=(cacheProfile.codec()==Codec.ZSTD?level+20-(level>0?1:0):level)/(double)steps();
            updateMessage();
        }
        @Override protected void updateMessage() { setMessage(Component.literal("Compression Level: "+cacheProfile.levelLabel())); }
        @Override protected void applyValue() {
            int index=(int)Math.round(value*steps());
            cacheProfile=switch(cacheProfile.codec()) {
                case NONE -> cacheProfile;
                case LZ4 -> new Profile(Codec.LZ4,index);
                case ZSTD -> new Profile(Codec.ZSTD,index<20?index-20:index-19);
            };
            updateMessage();
        }
    }
    private boolean generateHeightmaps;
    private Button generateHeightmapsButton;
    private void configureDebugLayout(int left) {
        debugRows.clear();
        debugControl(structuresButton,left,1,150,"generate_structures");
        debugControl(treesButton,left+160,1,150,"generate_trees");
        debugControl(generateVoxelsButton,left,2,150,"generate_voxel_tiles");
        debugControl(generatePlanesButton,left+160,2,150,"generate_plane_tiles");
        debugControl(generateHeightmapsButton,left,3,150,"generate_heightmap_tiles");
        debugControl(clipButton,left+160,3,150,"clip_chunks");
        debugControl(sliders[6],left,4,150,"nearest_lod");
        debugControl(sliders[7],left+160,4,150,"farthest_lod");
        debugControl(customDistanceField,left+126,5,46,"override_render_distance");debugControl(sampleSpacingField,left+264,5,46);
        debugControl(screenSpaceButton,left,6,150,"lod_planner");
        debugControl(drawCallsButton,left+160,6,150,"draw_calls");
        debugControl(netherRenderCapField,left+250,7,60,"nether_render_distance_cap");

        debugControl(previewButton,left,9,150,"lod_outlines");
        debugControl(frustumEdgesButton,left+160,9,150,"frustum_culling_edges");
        debugControl(wireframeButton,left,10,150,"wireframe");
        debugControl(plannedLodsButton,left+160,10,150,"show_planned_lods");
        debugControl(hiZPaintButton,left,11,150,"paint_hiz_culled");
        debugControl(colorByLodButton,left+160,11,150,"paint_lod_levels");
        debugControl(freecamButton,left,12,150,"freecam");
        debugControl(debugcamButton,left+160,12,150,"debugcam");
        debugControl(performanceHudButton,left,13,150,"performance_hud");
        debugControl(triangleHudButton,left+160,13,150,"triangle_hud");
        debugControl(tileDetailHudButton,left,14,150,"lod_sector_hud");
        debugControl(advancedHudButton,left+160,14,150,"render_details_hud");
        debugControl(hiZDetailsHudButton,left,15,150,"hiz_details_hud");
        debugControl(diskCacheDetailsHudButton,left+160,15,150,"disk_cache_details_hud");

        debugControl(sliders[1],left,18,150,"worker_limit");
        debugControl(cloudButton,left+160,18,150,"disable_vanilla_cloud");
        debugControl(mipmapButton,left+160,19,150,"force_mipmap");
        debugControl(lockedOptionsButton,left,20,150,"locked_options");
        debugControl(hideLockedOptionsButton,left+160,20,150,"hide_locked_options");
        debugControl(noiseEnabledButton,left,NOISE_ROW,150,"noise");
        debugControl(scatterModeButton,left+160,NOISE_ROW,150,"noise_type");
        debugControl(sliders[10],left,22,150,"scatter_strength");
        debugControl(sliders[14],left+160,22,150,"noise_top");
        debugControl(sliders[11],left,23,150,"scatter_scale");
        debugControl(sliders[13],left+160,23,150,"noise_bottom");
        debugControl(sliders[12],left,LAST_NOISE_DETAIL_ROW,150,"scatter_offset");

        debugControl(vanillaRenderDistance,left,25,150);
        debugControl(vanillaSimulationDistance,left+160,25,150);

        debugControl(frustumCullingButton,left,27,150,"frustum_culling");
        debugControl(backfaceButton,left+160,27,150,"gpu_backface_culling");
        debugControl(scratchTerrainButton,left,28,310,"scratch_terrain");
        debugControl(planRateField,left+260,29,50,"plan_rate");
        debugControl(commandCompactionButton,left,29,150,"command_compaction");
        for(int i=0;i<toleranceFields.length;i++)debugControl(toleranceFields[i],left+(i%2)*160+114,30+i/2,36,TOLERANCE_KEYS[i]);

        for(int i=0;i<3;i++)debugControl(schedulerFields[i],left+250,32+i,60,SCHEDULER_KEYS[i]);
        debugControl(schedulerFields[3],left+100,35,50,SCHEDULER_KEYS[3]);
        debugControl(schedulerFields[4],left+260,35,50,SCHEDULER_KEYS[4]);

        debugControl(gpuSurfaceButton,left,38,150,"gpu_sampling");
        debugControl(vertexFetchButton,left+160,39,150);
        debugControl(meshingAlgorithmButton,left+160,38,150);
        debugControl(hiZButton,left,41,150,"hiz_culling");
        debugControl(diagnosticsButton,left,40,150);
        debugControl(diagnosticsRateField,left+260,40,50);
        debugControl(asyncButton,left,42,150,"async_lod_planning");
        debugControl(planeThresholdField,left+100,43,50);
        debugControl(worldgenProfilingButton,left+160,43,150,"worldgen_profiling");
        debugControl(selectedSurfaceButton,left,44,310,"selected_surface_columns");
        debugControl(tileGenPoolButton,left,45,310,"tile_gen_pool");
        debugControl(genPoolLimit,left,46,150,"gen_pool_limit");
        debugControl(genPoolMemory,left+160,46,150,"gen_pool_memory");

        debugControl(progressiveButton,left,47,310);
        for(int i=0;i<evictionFields.length;i++)debugControl(evictionFields[i],left+220,51+i,90);
        for(int i=0;i<cacheWorkerFields.length;i++)debugControl(cacheWorkerFields[i],left+250,56+i,60);
        debugControl(compressionProfilesField,left,62,310);
    }
    private void debugControl(AbstractWidget widget,int x,int row,int width) { pageControl(debugRows,widget,x,row,width); }
    private void debugControl(AbstractWidget widget,int x,int row,int width,String tooltipKey) {
        pageControl(debugRows,widget,x,row,width,tooltipKey);
    }
    private void pageControl(java.util.Map<AbstractWidget,Integer> rows,AbstractWidget widget,int x,int row,int width) {
        widget.setX(x);widget.setWidth(width);rows.put(widget,row);
    }
    private void pageControl(java.util.Map<AbstractWidget,Integer> rows,AbstractWidget widget,int x,int row,int width,String tooltipKey) {
        pageControl(rows,withTooltip(widget,tooltipKey),x,row,width);
    }
    private static <T extends AbstractWidget> T withTooltip(T widget,String key) {
        widget.setTooltip(Tooltip.create(Component.translatable("tooltip.faraway.settings."+key)));
        return widget;
    }
    private java.util.Map<AbstractWidget,Integer> pageRows(Tab tab) {
        return switch(tab){case BASIC -> basicRows;case ADVANCED -> advancedRows;case DEVTOOLS -> debugRows;};
    }
    private int logicalPageRows(Tab tab) {return switch(tab){case BASIC -> 4;case ADVANCED -> 29;case DEVTOOLS -> DEBUG_ROW_COUNT;};}
    private int pageRowCount(Tab tab) {return pageRowsByPosition.get(tab).length;}
    private int panelLeft() { return (width-PANEL_WIDTH)/2; }
    private int controlsLeft() { return panelLeft()+(PANEL_WIDTH-CONTROLS_WIDTH)/2; }
    private int footerY() { return height-ROW_STEP; }
    private int visiblePageRows() { return Math.max(0,(footerY()-ROWS_Y)/ROW_STEP); }

    private void configureSections(int left) {
        sectionButtons.clear();
        addSection(Tab.ADVANCED,left,0,"Resource Limit","section.resources");
        addSection(Tab.ADVANCED,left,4,"LOD","section.lod");
        addSection(Tab.ADVANCED,left,11,"Rendering","section.rendering");
        addSection(Tab.ADVANCED,left,18,"Disk Cache","section.disk_cache");
        addSection(Tab.ADVANCED,left,23,"Vegetation","section.vegetation");
        if(!LodSettings.devToolsAvailable())return;
        addSection(Tab.DEVTOOLS,left,0,"Tile Rendering","section.tile_rendering");
        addSection(Tab.DEVTOOLS,left,8,"Utility","section.utility");
        addSection(Tab.DEVTOOLS,left,17,"Other","section.other");
        addSection(Tab.DEVTOOLS,left,26,"Optimization","section.optimization");
        addSection(Tab.DEVTOOLS,left,37,"Experimental","section.experimental");
        addSection(Tab.DEVTOOLS,left,50,"Cache Tools","section.cache_tools");
    }
    private void addSection(Tab tab,int left,int row,String title,String tooltipKey) {
        var section=new Section(tab,row);
        var button=addRenderableWidget(new FlatButton(left,ROWS_Y,CONTROLS_WIDTH,sectionLabel(section,title),b -> {
            if(!expandedSections.add(section))expandedSections.remove(section);
            b.setMessage(sectionLabel(section,title));
            layoutPage();
        },false));
        sectionButtons.put(section,button);
        pageControl(pageRows(tab),button,left,row,CONTROLS_WIDTH,tooltipKey);
    }
    private static Component sectionLabel(Section section,String title) {
        return Component.literal(expandedSections.contains(section)?"▼ ":"▶ ")
            .append(Component.literal(title).withStyle(ChatFormatting.UNDERLINE));
    }

    private boolean rowVisible(int row) {
        int position=pagePositionsByRow.get(selected)[row],scroll=pageScrollRows[selected.ordinal()];
        return position>=scroll && position<scroll+visiblePageRows();
    }
    private int rowY(int row) {
        return ROWS_Y+(pagePositionsByRow.get(selected)[row]-pageScrollRows[selected.ordinal()])*ROW_STEP;
    }

    private void layoutPage() {
        for(var tab:Tab.values()) {
            int count=logicalPageRows(tab);
            int[] positions=new int[count],rows=new int[count];
            int visibleCount=0,anchor=rememberedRows.getOrDefault(tab,0),anchorPosition=0;
            boolean collapsed=false;
            boolean hideNoise=tab==Tab.DEVTOOLS && !noiseEnabled;
            for(int row=0;row<count;row++) {
                var section=new Section(tab,row);
                boolean heading=sectionButtons.containsKey(section);
                if(heading)collapsed=!expandedSections.contains(section);
                boolean hiddenDebugRow=tab==Tab.DEVTOOLS && (!tileGenPool && row==46);
                boolean hiddenCustomCapacity=tab==Tab.ADVANCED && row==21 && diskCapacity!=Capacity.CUSTOM;
                if(!heading && (collapsed || hiddenCustomCapacity || hiddenDebugRow || hideNoise && row>NOISE_ROW && row<=LAST_NOISE_DETAIL_ROW)) {
                    positions[row]=-1;
                    continue;
                }
                positions[row]=visibleCount;
                rows[visibleCount]=row;
                if(row<=anchor)anchorPosition=visibleCount;
                visibleCount++;
            }
            pagePositionsByRow.put(tab,positions);
            pageRowsByPosition.put(tab,java.util.Arrays.copyOf(rows,visibleCount));
            int visible=visiblePageRows();
            int scroll=pageScrollRows[tab.ordinal()]=Math.min(anchorPosition,Math.max(0,visibleCount-visible));
            for(var entry:pageRows(tab).entrySet()) {
                var widget=entry.getKey();int position=positions[entry.getValue()];
                widget.visible=(tab!=Tab.DEVTOOLS||LodSettings.devToolsAvailable()) && selected==tab && position>=scroll && position<scroll+visible && (!hideNoise || widget!=scatterModeButton);
                if(widget.visible)widget.setY(ROWS_Y+(position-scroll)*ROW_STEP);
                else if(getFocused()==widget)setFocused(null);
            }
        }
    }
    @Override public boolean mouseScrolled(double mouseX,double mouseY,double horizontal,double vertical) {
        int left=panelLeft(),visible=visiblePageRows();
        int max=Math.max(0,pageRowCount(selected)-visible);
        if(vertical!=0 && visible>0 && max>0 && mouseX>=left && mouseX<left+PANEL_WIDTH && mouseY>=ROWS_Y && mouseY<footerY()) {
            int next=Math.clamp(pageScrollRows[selected.ordinal()]+(vertical>0?-1:1),0,max);
            rememberedRows.put(selected,pageRowsByPosition.get(selected)[next]);
            layoutPage();
            return true;
        }
        return super.mouseScrolled(mouseX,mouseY,horizontal,vertical);
    }
    private void pageText(GuiGraphicsExtractor graphics,String text,int column,int row) {
        if(rowVisible(row))graphics.text(font,text,controlsLeft()+column*160,rowY(row)+6,0xffffffff,true);
    }
    private void renderAdvancedLabels(GuiGraphicsExtractor graphics) {
        pageText(graphics,"Atmospheric Fog Distance",0,14);
        pageText(graphics,"Custom Capacity (MiB)",0,21);
    }
    private void renderDevToolsLabels(GuiGraphicsExtractor graphics) {
        for(int i=0;i<CACHE_WORKER_LABELS.length;i++)pageText(graphics,CACHE_WORKER_LABELS[i],0,56+i);
        for(int i=0;i<EVICTION_LABELS.length;i++)pageText(graphics,EVICTION_LABELS[i],0,51+i);
        pageText(graphics,"Override Render Distance",0,5);
        if(rowVisible(5))graphics.text(font,"Sample Spacing (px)",controlsLeft()+168,rowY(5)+6,0xffffffff,true);
        pageText(graphics,"Nether Render Distance Cap",0,7);
        pageText(graphics,"Diagnostics Hz",1,40);
        pageText(graphics,"LOD Plan Rate (Hz)",1,29);
        for(int i=0;i<TOLERANCE_LABELS.length;i++)pageText(graphics,TOLERANCE_LABELS[i],i%2,30+i/2);
        for(int i=0;i<3;i++)pageText(graphics,SCHEDULER_LABELS[i],0,32+i);
        pageText(graphics,"Upload Time (ms)",0,35);
        pageText(graphics,"Upload Size (MiB)",1,35);
        pageText(graphics,"Plane Threshold",0,43);
        pageText(graphics,"Compression Test Profiles",0,61);
    }
    private void renderPageScrollbar(GuiGraphicsExtractor graphics) {
        int visible=visiblePageRows(),total=pageRowCount(selected);
        if(visible>0 && visible<total) {
            int x=controlsLeft()+CONTROLS_WIDTH+4,y=ROWS_Y,track=visible*ROW_STEP-4;
            int thumb=Math.max(12,track*visible/total);
            int offset=(track-thumb)*pageScrollRows[selected.ordinal()]/(total-visible);
            graphics.fill(x,y,x+3,y+track,0xff444444);
            graphics.fill(x,y+offset,x+3,y+offset+thumb,0xffaaaaaa);
        }
    }
    private void bindDefaults() {
        settingDefaults.clear();
        var d=LodSettings.defaults();
        var cache=DiskCacheSettings.DEFAULT;
        double[] defaults={d.samplePixels(),d.workers(),d.renderDistance(),d.heapGiB(),d.vramGiB(),d.biomeBlendMaxLod(),
            d.minLodVisible(),d.maxLodVisible(),d.previewMode(),d.planeThreshold(),d.scatterStrength(),d.scatterScale(),
            d.scatterSeedOffset(),d.noiseBottom(),d.noiseTop(),d.lodLowerTolerance(),d.lodUpperTolerance(),d.adaptiveMaxLod(),d.generation().scheduler().backgroundRefine(),d.generation().scheduler().backgroundCoarsen()};
        for(int i=0;i<sliders.length;i++) {
            var slider=sliders[i];
            double value=defaults[i];
            if(slider!=null)bindDefault(() -> {
                if(slider!=sliders[2] || customDistanceField.getValue().isEmpty())slider.setNumber(value);
            },slider);
        }
        bindDefault(() -> setSampleSpacing(d.sampleSpacing()),sampleSpacingField,detailLevelButton);
        bindDefault(() -> customDistanceField.setValue(""),customDistanceField);
        var scheduler=d.generation().scheduler();
        int[] tolerances={d.lodUpperTolerance(),d.lodLowerTolerance(),scheduler.backgroundRefine(),scheduler.backgroundCoarsen()};
        for(int i=0;i<toleranceFields.length;i++){var field=toleranceFields[i];String value=Integer.toString(tolerances[i]);bindDefault(()->field.setValue(value),field);}
        String[] schedulerDefaults={Double.toString(scheduler.position()),Double.toString(scheduler.rotation()),Double.toString(scheduler.fovPercent()),Double.toString(scheduler.uploadMs()),Integer.toString(scheduler.uploadMiB())};
        for(int i=0;i<schedulerFields.length;i++){var field=schedulerFields[i];var value=schedulerDefaults[i];bindDefault(()->field.setValue(value),field);}
        bindDefault(() -> planRateField.setValue(Double.toString(d.lodPlanHz())),planRateField);
        bindDefault(commandCompactionButton,this::commandCompactionLabel,()->commandCompaction=d.generation().commandCompaction());
        bindDefault(progressiveButton,this::progressiveLabel,()->progressiveTransitions=d.generation().progressiveTransitions());
        bindDefault(diagnosticsButton,this::diagnosticsLabel,()->diagnosticsEnabled=d.generation().diagnostics().enabled());
        bindDefault(() -> diagnosticsRateField.setValue(Double.toString(d.generation().diagnostics().hz())),diagnosticsRateField);
        bindDefault(() -> planeThresholdField.setValue(Integer.toString(d.planeThreshold())),planeThresholdField);
        bindDefault(() -> netherRenderCapField.setValue(d.generation().netherRenderCap().toString()),netherRenderCapField);
        bindDefault(() -> vanillaRenderDistance.setNumber(d.generation().vanillaRenderDistance()),vanillaRenderDistance);
        bindDefault(() -> vanillaSimulationDistance.setNumber(d.generation().vanillaSimulationDistance()),vanillaSimulationDistance);
        bindDefault(() -> genPoolLimit.setNumber(d.generation().poolMultiplier()),genPoolLimit);
        bindDefault(() -> genPoolMemory.setNumber(d.generation().poolMiB()),genPoolMemory);
        bindDefault(() -> { performance=d.performance();updateEffortButton(); },performanceButton);
        bindDefault(() -> {generationPriority=d.generation().priority();updateGenerationPriorityButton();},generationPriorityButton);
        bindDefault(p0CoverageButton,this::p0CoverageLabel,() -> prioritizeP0Coverage=d.generation().prioritizeP0Coverage());
        bindDefault(() -> p0MinLodGap.setNumber(d.generation().p0MinLodGap()),p0MinLodGap);
        bindDefault(limitRamButton,this::limitRamLabel,() -> limitRam=d.limitRam());
        bindDefault(limitVramButton,this::limitVramLabel,() -> limitVram=d.limitVram());
        bindDefault(() -> { diskCacheEnabled=cache.enabled();diskCacheButton.setMessage(coloredToggleLabel("Persistent Cache",diskCacheEnabled)); },diskCacheButton);
        bindDefault(() -> setDiskCapacity(cache.capacity()),diskCapacityButton);
        bindDefault(() -> { cacheProfile=cache.profile();cacheCodecButton.setMessage(cacheCodecLabel());cacheLevel.sync(); },cacheCodecButton);
        bindDefault(() -> { cacheProfile=Profile.defaults(cacheProfile.codec());cacheLevel.sync(); },cacheLevel);
        bindDefault(() -> customDiskCapacity.setValue(Long.toString(cache.customMiB())),customDiskCapacity);
        double[] eviction={cache.eviction().halfLifeHours(),cache.eviction().minGenerationMs(),cache.eviction().lodAdvantagePercent(),
            cache.eviction().minTileKiB(),cache.eviction().sizeExponent()};
        for(int i=0;i<evictionFields.length;i++) {
            var field=evictionFields[i];String value=Double.toString(eviction[i]);
            bindDefault(() -> field.setValue(value),field);
        }
        int[] workers=cacheWorkerValues(cache.workers());
        for(int i=0;i<cacheWorkerFields.length;i++) {
            var field=cacheWorkerFields[i];String value=Integer.toString(workers[i]);
            bindDefault(() -> field.setValue(value),field);
        }
        bindDefault(() -> compressionProfilesField.setValue(DiskCacheSettings.DEFAULT_COMPRESSION_TEST_PROFILES),compressionProfilesField);
        bindDefault(adaptiveButton,this::adaptiveLabel,() -> adaptiveLods=d.adaptiveLods());
        bindDefault(asyncButton,this::asyncLabel,() -> asyncPlanning=d.asyncLodPlanning());
        bindDefault(generatePlanesButton,this::generatePlanesLabel,() -> generatePlanes=d.generatePlaneTiles());
        bindDefault(generateVoxelsButton,this::generateVoxelsLabel,() -> generateVoxels=d.generateVoxelTiles());
        bindDefault(generateHeightmapsButton,this::generateHeightmapsLabel,() -> generateHeightmaps=d.generateHeightmapTiles());
        bindDefault(structuresButton,this::structuresLabel,() -> generateStructures=d.generateStructures());
        bindDefault(treesButton,this::treesLabel,() -> generateTrees=d.generateTrees());
        var vegetation=d.generation().vegetation();
        bindDefault(treeGenerationButton,this::treeGenerationLabel,() -> treeGeneration=vegetation.trees());
        bindDefault(groundPlantsButton,this::groundPlantsLabel,() -> {groundPlants=vegetation.plants();updateWidgetStates();});
        bindDefault(() -> treeMaxLod.setNumber(vegetation.treeMaxLod()),treeMaxLod);
        bindDefault(() -> plantMaxLod.setNumber(vegetation.plantMaxLod()),plantMaxLod);
        bindDefault(() -> plantDensity.setNumber(vegetation.plantDensity()/25),plantDensity);
        bindDefault(vertexFetchButton,this::vertexFetchLabel,() -> vertexFetch=d.generation().vertexFetch());
        bindDefault(meshingAlgorithmButton,this::meshingAlgorithmLabel,() -> binaryGreedy=d.generation().binaryGreedyMeshing());
        bindDefault(screenSpaceButton,this::screenSpaceLabel,() -> screenSpaceLod=d.screenSpaceLod());
        bindDefault(plannedLodsButton,this::plannedLodsLabel,() -> showPlannedLods=d.showPlannedLods());
        bindDefault(previewButton,this::previewLabel,() -> previewMode=d.previewMode());
        bindDefault(() -> setNoiseEnabled(d.noiseEnabled()),noiseEnabledButton);
        bindDefault(scatterModeButton,this::scatterModeLabel,() -> scatterMode=d.scatterMode());
        bindDefault(advancedHudButton,this::advancedHudLabel,() -> advancedHud=d.advancedHud());
        bindDefault(performanceHudButton,this::performanceHudLabel,() -> performanceHud=d.performanceHud());
        bindDefault(triangleHudButton,this::triangleHudLabel,() -> triangleHudMode=d.triangleHudMode());
        bindDefault(tileDetailHudButton,this::tileDetailHudLabel,() -> tileDetailHud=d.tileDetailHud());
        bindDefault(hiZDetailsHudButton,this::hiZDetailsHudLabel,() -> hiZDetailsHud=d.hiZDetailsHud());
        bindDefault(diskCacheDetailsHudButton,this::diskCacheDetailsHudLabel,() -> diskCacheDetailsHud=cache.detailsHud());
        bindDefault(colorByLodButton,this::colorByLodLabel,() -> colorByLod=d.colorByLod());
        bindDefault(renderDistanceFogButton,this::renderDistanceFogLabel,() -> renderDistanceFog=d.renderDistanceFog());
        bindDefault(wireframeButton,this::wireframeLabel,() -> wireframe=d.wireframe());
        bindDefault(frustumEdgesButton,this::frustumEdgesLabel,() -> frustumCullingEdges=d.frustumCullingEdges());
        bindDefault(backfaceButton,this::backfaceLabel,() -> gpuBackfaceCulling=d.gpuBackfaceCulling());
        bindDefault(frustumCullingButton,this::frustumCullingLabel,() -> frustumCulling=d.frustumCulling());
        bindDefault(hiZPaintButton,this::hiZPaintLabel,() -> hiZPaint=d.hiZPaint());
        bindDefault(hiZButton,this::hiZLabel,() -> hiZOcclusion=d.hiZOcclusion());
        bindDefault(randomizedTexturesButton,this::randomizedTexturesLabel,() -> randomizedTextures=d.randomizedTextures());
        bindDefault(lockedOptionsButton,this::lockedOptionsLabel,() -> lockedOptions=d.lockedOptions());
        bindDefault(hideLockedOptionsButton,this::hideLockedOptionsLabel,() -> hideLockedOptions=d.hideLockedOptions());
        bindDefault(worldgenProfilingButton,this::worldgenProfilingLabel,() -> worldgenProfiling=d.worldgenProfiling());
        bindDefault(scratchTerrainButton,this::scratchTerrainLabel,() -> scratchTerrain=d.generation().scratchTerrain());
        bindDefault(selectedSurfaceButton,this::selectedSurfaceLabel,() -> selectedSurface=d.generation().selectedSurface());
        bindDefault(() -> setTileGenPool(d.generation().poolEnabled()),tileGenPoolButton);
        bindDefault(mipmapButton,this::mipmapLabel,() -> mipmapMode=d.mipmapMode());
        bindDefault(anisotropicButton,this::anisotropicLabel,() -> anisotropicFiltering=d.anisotropicFiltering());
        bindDefault(opaqueLeavesButton,this::opaqueLeavesLabel,() -> opaqueLeaves=d.opaqueLeaves());
        bindDefault(lodWaterButton,this::lodWaterLabel,() -> transparentLodWater=d.transparentLodWater());
        bindDefault(atmosphericFogButton,this::atmosphericFogLabel,() -> atmosphericFog=d.atmosphericFog());
        bindDefault(() -> atmosphericFogLimit.setNumber(d.atmosphericFogLimit()),atmosphericFogLimit);
        bindDefault(() -> atmosphericFogDistance.setValue(Integer.toString(d.atmosphericFogDistance())),atmosphericFogDistance);
        bindDefault(() -> distanceFogStart.setNumber(d.distanceFogStart()),distanceFogStart);
        bindDefault(cloudButton,this::cloudLabel,() -> disableCloud=d.disableVanillaCloud());
        bindDefault(gpuSurfaceButton,this::gpuSurfaceLabel,() -> generationBackend=d.generation().backend());
        bindDefault(renderTilesButton,this::renderTilesLabel,() -> renderTiles=d.renderTiles());
        bindDefault(drawCallsButton,this::drawCallsLabel,() -> drawCalls=d.drawCalls());
        bindDefault(masterButton,this::masterLabel,() -> masterEnabled=d.masterEnabled());
        bindDefault(planTilesButton,this::planTilesLabel,() -> planTiles=d.planTiles());
        bindDefault(enabledButton,this::enabledLabel,() -> enabled=d.enabled());
        bindDefault(clipButton,this::clipLabel,() -> clipDistance=d.clipDistance());
    }

    private void bindDefault(Runnable reset,AbstractWidget... widgets) {
        for(var widget:widgets)settingDefaults.put(widget,reset);
    }
    private void bindDefault(Button button,java.util.function.Supplier<Component> label,Runnable reset) {
        bindDefault(() -> { reset.run();button.setMessage(label.get()); },button);
    }
    private void resetSettings() {
        // Unlock the Advanced slider before applying its default.
        customDistanceField.setValue("");
        new java.util.LinkedHashSet<>(settingDefaults.values()).forEach(Runnable::run);
        error="";
        layoutPage();
        updateWidgetStates();
    }
    @Override public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event,boolean doubleClick) {
        if(event.button()==com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT && event.hasShiftDown()) {
            for(var binding:settingDefaults.entrySet()) {
                var widget=binding.getKey();
                if(!widget.visible || widget==sliders[2] && !customDistanceField.getValue().isEmpty() || event.x()<widget.getX() || event.x()>=widget.getX()+widget.getWidth()
                    || event.y()<widget.getY() || event.y()>=widget.getY()+widget.getHeight())continue;
                binding.getValue().run();
                error="";
                updateWidgetStates();
                return true;
            }
        }
        return super.mouseClicked(event,doubleClick);
    }
    private DetailLevel detailLevel() {
        if(sampleSpacing==null)return null;
        for(var level:DetailLevel.values())if(level.pixels.compareTo(sampleSpacing)==0)return level;
        return null;
    }
    private Component detailLevelLabel(DetailLevel level) {
        if(level==null)return coloredValueLabel("Detail Level","Custom",ChatFormatting.GRAY);
        return coloredValueLabel("Detail Level",level.label,level.color);
    }
    private void updateDetailLevelButton() {
        var level=detailLevel();
        detailLevelButton.setMessage(detailLevelLabel(level));
        withTooltip(detailLevelButton,level==null?"detail_level.custom":"detail_level."+level.name().toLowerCase(java.util.Locale.ROOT));
    }
    private void updateEffortButton() {
        performanceButton.setMessage(performanceLabel());
        withTooltip(performanceButton,"generation_effort."+performance);
    }
    private Component performanceLabel() {
        var colors=new net.minecraft.ChatFormatting[]{net.minecraft.ChatFormatting.DARK_GREEN,net.minecraft.ChatFormatting.DARK_GREEN,net.minecraft.ChatFormatting.GOLD,net.minecraft.ChatFormatting.RED};
        return Component.literal("Generation Effort: ").append(Component.literal(new String[]{"Low","Medium","High","Max"}[performance]).withStyle(colors[performance]));
    }
    private Component adaptiveLabel() {return coloredToggleLabel("Adaptive LOD",adaptiveLods);}
    private Component advancedHudLabel() { return coloredToggleLabel("Render Time Info",advancedHud); }
    private Component performanceHudLabel() { return coloredToggleLabel("Performance Info",performanceHud); }
    private Component triangleHudLabel() {
        return switch(triangleHudMode) {
            case OFF -> coloredValueLabel("Triangle Info","Off",ChatFormatting.RED);
            case BASIC -> coloredValueLabel("Triangle Info","Basic",ChatFormatting.YELLOW);
            case DETAILED -> coloredValueLabel("Triangle Info","Detailed",ChatFormatting.GREEN);
        };
    }
    private Component tileDetailHudLabel() { return coloredToggleLabel("LOD Sector Info",tileDetailHud); }
    private Component hiZDetailsHudLabel() { return coloredToggleLabel("Hi-Z Info",hiZDetailsHud); }
    private Component diskCacheDetailsHudLabel() { return coloredToggleLabel("Disk Info",diskCacheDetailsHud); }
    private Component wireframeLabel() { return debugToggleLabel("Wireframe",wireframe); }
    private Component asyncLabel() { return coloredToggleLabel("Async Scheduler",asyncPlanning); }
    private Component generateHeightmapsLabel() {return coloredToggleLabel("Generate Heightmap Tiles",generateHeightmaps);}
    private Component generatePlanesLabel() {return coloredToggleLabel("Generate Plane Tiles",generatePlanes);}
    private Component generateVoxelsLabel() {return coloredToggleLabel("Generate Voxel Tiles",generateVoxels);}
    private Component structuresLabel() {return coloredToggleLabel("Generate Structures",generateStructures);}
    private Component treeGenerationLabel(){return Component.literal("Tree Generation: "+treeGeneration.label());}
    private Component groundPlantsLabel(){return Component.literal("Generate Ground Plants: "+groundPlants.label());}
    private Component treesLabel() {return coloredToggleLabel("Generate Trees",generateTrees);}
    private void setSampleSpacing(BigDecimal pixels) {
        sampleSpacingField.setValue(pixels.toString());
    }
    private static BigInteger readDistanceField(EditBox field) {
        String text=field.getValue();
        return text.isEmpty()?BigInteger.ZERO:new BigInteger(text);
    }
    private Component commandCompactionLabel(){return coloredToggleLabel("Command Compaction",commandCompaction);}
    private Component progressiveLabel(){return coloredToggleLabel("Progressive LOD Transitions",progressiveTransitions);}
    private Component diagnosticsLabel(){return coloredToggleLabel("Diagnostics",diagnosticsEnabled);}
    private Component meshingAlgorithmLabel() { return coloredValueLabel("Meshing Algorithm",binaryGreedy?"Binary Greedy":"Greedy",binaryGreedy?ChatFormatting.AQUA:ChatFormatting.YELLOW); }
    private Component vertexFetchLabel() { return coloredValueLabel("Vertex Fetch",vertexFetch==LodSettings.VertexFetch.INSTANCED?"Instanced":"Programmable",ChatFormatting.AQUA); }
    private Component screenSpaceLabel() { return coloredValueLabel("P0 LOD Planner",screenSpaceLod?"Screen Space":"Distance",screenSpaceLod?ChatFormatting.AQUA:ChatFormatting.YELLOW); }
    private Component gpuSurfaceLabel() { return Component.literal("Generation Backend: "+generationBackend.label()); }
    private Component freecamLabel() { return debugToggleLabel("FreeCam",Freecam.freecamActive()); }
    private Component debugcamLabel() { return debugToggleLabel("DebugCam",Freecam.debugCamActive()); }
    private void updateCameraLabels() { freecamButton.setMessage(freecamLabel()); debugcamButton.setMessage(debugcamLabel()); }
    private void setNoiseEnabled(boolean enabled) {
        noiseEnabled=enabled;
        noiseEnabledButton.setMessage(noiseEnabledLabel());
        layoutPage();
        updateWidgetStates();
    }
    private void setTileGenPool(boolean enabled) {
        tileGenPool=enabled;
        tileGenPoolButton.setMessage(tileGenPoolLabel());
        layoutPage();
        updateWidgetStates();
    }

    private void updateWidgetStates() {
        plantMaxLod.active=plantDensity.active=groundPlants!=LodSettings.GroundPlants.OFF;
        for(var tab:Tab.values())for(var widget:pageRows(tab).keySet())widget.active=true;
        for(var widget:sectionButtons.values())widget.active=masterEnabled;
        commandCompactionButton.active=dev.faraway.k7q4m9.render.CommandCompactor.supported();
        vertexFetchButton.active=dev.faraway.k7q4m9.render.PackedArena.supported();planeThresholdField.active=generatePlanes && (generateHeightmaps || generateVoxels);
        if(!planeThresholdField.active && getFocused()==planeThresholdField)setFocused(null);
        sliders[2].active=customDistanceField.getValue().isEmpty();
        sliders[3].active=limitRam;
        sliders[4].active=limitVram;
        atmosphericFogLimit.active=atmosphericFog==LodSettings.FogMode.FARAWAY;
        atmosphericFogDistance.active=masterEnabled && atmosphericFogLimit.active;
        atmosphericFogDistance.setEditable(atmosphericFogDistance.active);
        if(!atmosphericFogDistance.active && getFocused()==atmosphericFogDistance)setFocused(null);
        distanceFogStart.active=renderDistanceFog==LodSettings.FogMode.FARAWAY;
        p0CoverageButton.active=generationPriority==LodSettings.GenerationPriority.VIEW_FIRST;
        p0MinLodGap.active=p0CoverageButton.active && prioritizeP0Coverage;
        sliders[17].active=adaptiveLods;
        genPoolLimit.active=tileGenPool;
        genPoolMemory.active=tileGenPool;
        if(!tileGenPool && (getFocused()==genPoolLimit || getFocused()==genPoolMemory))setFocused(null);
        if(cacheLevel!=null) {
            cacheLevel.active=diskCacheEnabled && cacheProfile.codec()!=Codec.NONE;
            diskCapacityButton.active=diskCacheEnabled;
            cacheCodecButton.active=diskCacheEnabled;
            customDiskCapacity.setEditable(diskCacheEnabled && diskCapacity==Capacity.CUSTOM);
        }
        if(!masterEnabled) {
            for(var tab:Tab.values())for(var widget:pageRows(tab).keySet())if(widget!=masterButton)widget.active=false;
            if(getFocused() instanceof AbstractWidget widget && !widget.active)setFocused(null);
        }
        if(applyButton!=null) {
            try { applyButton.active=!draftValues().equals(LodSettings.get()) || !draftDiskCache().equals(LodSettings.diskCache()); }
            catch(IllegalArgumentException e) { applyButton.active=false; }
        }
    }
    private static Component coloredToggleLabel(String name,boolean on) {
        return coloredValueLabel(name,on?"On":"Off",on?ChatFormatting.GREEN:ChatFormatting.RED);
    }
    private static Component debugToggleLabel(String name,boolean on) {
        return coloredValueLabel(name,on?"On":"Off",on?DEBUG_ON:DEBUG_OFF);
    }
    private static Component coloredValueLabel(String name,String value,int color) {
        return Component.literal(name+": ").append(Component.literal(value).withColor(color));
    }
    private static Component coloredValueLabel(String name,String value,ChatFormatting color) {
        return Component.literal(name+": ").append(Component.literal(value).withStyle(color));
    }
    private Component frustumEdgesLabel() {return debugToggleLabel("Frustum Culling Edges",frustumCullingEdges);}
    private Component backfaceLabel() {return coloredToggleLabel("GPU Backface Culling",gpuBackfaceCulling);}
    private Component frustumCullingLabel() {return coloredToggleLabel("Frustum Culling",frustumCulling);}
    private Component hiZPaintLabel() {return debugToggleLabel("Paint Hi-Z Culled",hiZPaint);}
    private Component hiZLabel() {return coloredToggleLabel("Hi-Z Culling",hiZOcclusion);}
    private Component randomizedTexturesLabel() {return coloredToggleLabel("Randomized Textures",randomizedTextures);}
    private Component lockedOptionsLabel() { return coloredToggleLabel("Locked Options",lockedOptions); }
    private Component hideLockedOptionsLabel() { return coloredToggleLabel("Hide Locked Options",hideLockedOptions); }
    private Component worldgenProfilingLabel() { return coloredToggleLabel("Worldgen Profiling",worldgenProfiling); }
    private Component scratchTerrainLabel() {
        return coloredValueLabel("On-Demand Scratch Terrain",scratchTerrain.label(),
            scratchTerrain==LodSettings.ScratchTerrain.OFF?ChatFormatting.RED:ChatFormatting.GREEN);
    }
    private Component tileGenPoolLabel() { return coloredToggleLabel("Tile Gen. Pool",tileGenPool); }
    private Component selectedSurfaceLabel() { return coloredToggleLabel("Selected Surface Columns",selectedSurface); }
    private Component mipmapLabel() {
        var color=switch(mipmapMode) {
            case OFF -> ChatFormatting.RED;
            case LOD_ONLY -> ChatFormatting.YELLOW;
            case GLOBAL -> ChatFormatting.GREEN;
        };
        return coloredValueLabel("Force Mipmap",mipmapMode.label(),color);
    }
    private Component anisotropicLabel() {
        return anisotropicFiltering==1?coloredValueLabel("Anisotropic Filtering","Off",ChatFormatting.RED)
            :Component.literal("Anisotropic Filtering: "+anisotropicFiltering+"x");
    }
    private Component lodWaterLabel(){return Component.literal("LOD Water: "+(transparentLodWater?"Transparent":"Opaque"));}
    private Component opaqueLeavesLabel() {return coloredToggleLabel("Opaque Leaves",opaqueLeaves);}
    private Component atmosphericFogLabel() { return fogLabel("Atmospheric Fog",atmosphericFog); }
    private Component cloudLabel() { return coloredToggleLabel("Disable Vanilla Cloud",disableCloud); }
    private Component renderDistanceFogLabel() { return fogLabel("Distance Fog",renderDistanceFog); }
    private static Component fogLabel(String name,LodSettings.FogMode mode) {
        return coloredValueLabel(name,mode.label,switch(mode) {
            case VANILLA -> ChatFormatting.YELLOW;
            case FARAWAY -> ChatFormatting.GREEN;
            case OFF -> ChatFormatting.RED;
        });
    }
    private Component colorByLodLabel() { return debugToggleLabel("Paint Lod Levels",colorByLod); }
    private Component renderTilesLabel() { return coloredToggleLabel("Render LODs",renderTiles); }
    private Component drawCallsLabel() { return coloredToggleLabel("Draw Calls",drawCalls); }
    private Component masterLabel() {return coloredToggleLabel("Enable FarAway",masterEnabled);}
    private Component planTilesLabel() {return coloredToggleLabel("Plan LODs",planTiles);}
    private Component enabledLabel() { return coloredToggleLabel("Generate LODs",enabled); }
    private Component limitRamLabel() { return coloredToggleLabel("Limit RAM",limitRam); }
    private Component limitVramLabel() { return coloredToggleLabel("Limit VRAM",limitVram); }
    private Component p0CoverageLabel() {return coloredToggleLabel("Prioritize P0 Coverage",prioritizeP0Coverage);}

    private void updateGenerationPriorityButton() {
        generationPriorityButton.setMessage(generationPriorityLabel());
        withTooltip(generationPriorityButton,"generation_priority."+generationPriority.name().toLowerCase(java.util.Locale.ROOT));
    }
    private Component generationPriorityLabel() { return Component.literal("Generation Priority: "+generationPriority.label()); }
    private Component clipLabel() { return coloredToggleLabel("Clip Chunks",clipDistance); }
    private int toleranceValue(int index) {
        int value=Integer.parseInt(toleranceFields[index].getValue());
        if(value<0 || value>(index%2==0?100:90))throw new IllegalArgumentException("Invalid LOD tolerance");
        return value;
    }
    private LodSettings.Values draftValues() {
        if(sampleSpacing==null || sampleSpacing.signum()<=0)throw new IllegalArgumentException("Sample spacing must be positive");
        if(distanceOverride.signum()==0 && !customDistanceField.getValue().isEmpty())
            throw new IllegalArgumentException("Render distance override must be positive or blank");
        int distance=(int)sliders[2].number();
        String fogDistanceText=atmosphericFogDistance.getValue();
        int fogDistance=fogDistanceText.isEmpty()?LodSettings.DEFAULT_ATMOSPHERIC_FOG_DISTANCE:Integer.parseInt(fogDistanceText);
        int planeThreshold=Integer.parseInt(planeThresholdField.getValue());
        double pollRate=Double.parseDouble(diagnosticsRateField.getValue());
        int strength=(int)sliders[10].number(),scale=(int)sliders[11].number(),offset=(int)sliders[12].number();
        return new LodSettings.Values(sampleSpacing,(int)sliders[1].number(),renderDistanceFog,clipDistance,distance,sliders[3].number(),sliders[4].number(),enabled,true,wireframe,(int)sliders[5].number(),atmosphericFog,previewMode,colorByLod,(int)sliders[6].number(),(int)sliders[7].number(),performanceHud,triangleHudMode,tileDetailHud,gpuSurfaceSampling,performance,planeThreshold,strength,scale,offset,(int)sliders[13].number(),(int)sliders[14].number(),scatterMode,noiseEnabled,opaqueLeaves,hiZOcclusion,hiZPaint,gpuBackfaceCulling,pollRate,frustumCullingEdges,screenSpaceLod,toleranceValue(1),toleranceValue(0),asyncPlanning,Double.parseDouble(planRateField.getValue()),(int)sliders[17].number(),advancedHud,renderTiles,drawCalls,true,adaptiveLods,showPlannedLods,generatePlanes,generateVoxels,generateStructures,generateTrees,anisotropicFiltering,randomizedTextures,mipmapMode,lockedOptions,hideLockedOptions,worldgenProfiling,new LodSettings.GenerationOptions(scratchTerrain,tileGenPool,(int)genPoolLimit.number(),(int)genPoolMemory.number(),selectedSurface,generationPriority,netherCap,(int)vanillaRenderDistance.number(),(int)vanillaSimulationDistance.number(),binaryGreedy,vertexFetch,new LodSettings.SchedulerOptions(Double.parseDouble(schedulerFields[0].getValue()),Double.parseDouble(schedulerFields[1].getValue()),Double.parseDouble(schedulerFields[2].getValue()),Double.parseDouble(schedulerFields[3].getValue()),Integer.parseInt(schedulerFields[4].getValue()),toleranceValue(2),toleranceValue(3)),new LodSettings.DiagnosticsOptions(diagnosticsEnabled,pollRate),progressiveTransitions,commandCompaction,generationBackend,prioritizeP0Coverage,(int)p0MinLodGap.number(),
            new LodSettings.VegetationOptions(treeGeneration,groundPlants,(int)treeMaxLod.number(),
                (int)plantMaxLod.number(),(int)plantDensity.number()*25)),hiZDetailsHud,frustumCulling,generateHeightmaps,masterEnabled,planTiles,disableCloud,distanceOverride,limitRam,limitVram,(int)atmosphericFogLimit.number(),(int)distanceFogStart.number(),fogDistance,transparentLodWater);
    }
    private void save() {
        try {
            var previous=LodSettings.get();
            var next=draftValues();
            var cache=draftDiskCache();
            try { dev.faraway.k7q4m9.lod.cache.CompressionBenchmark.parseProfiles(cache.compressionTestProfiles()); }
            catch(IllegalArgumentException invalid) { error=invalid.getMessage();return; }
            LodSettings.save(next,cache);
            FarAwayClient.settingsApplied(previous);
            ClientOptionLocks.settingsApplied(previous);
            ClientOptionLocks.Mipmap.settingsApplied(previous);
            dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.setEnabled(next.masterEnabled()&&next.worldgenProfiling()&&next.generation().diagnostics().enabled());
            error="";
        }
        catch(IllegalArgumentException e) { error="Invalid value: check the allowed range."; }
        catch(java.io.IOException e) { error="Could not save settings: "+e.getMessage(); }
        updateWidgetStates();
    }
    private Component previewLabel() {
        return switch(previewMode) {
            case 0 -> coloredValueLabel("LOD Outlines","Off",DEBUG_OFF);
            case 2 -> Component.literal("Edges").withColor(DEBUG_MIDDLE);
            default -> Component.literal("Edges + Transitions").withColor(DEBUG_ON);
        };
    }
    private Component plannedLodsLabel() { return debugToggleLabel("Show Planned Lods",showPlannedLods); }
    private Component noiseEnabledLabel() { return coloredToggleLabel("Noise",noiseEnabled); }
    private Component scatterModeLabel() { return Component.literal("Noise Type: "+(scatterMode==0?"Noise":"Dither")); }
    @Override public void extractBackground(GuiGraphicsExtractor graphics,int mouseX,int mouseY,float a) {
        if(minecraft.level==null)extractPanorama(graphics,a);
        int left=panelLeft();
        graphics.fill(left,0,left+PANEL_WIDTH,height,PANEL_COLOR);
        minecraft.gui.hud.extractDeferredSubtitles();
    }
    @Override public void extractRenderState(GuiGraphicsExtractor graphics,int mouseX,int mouseY,float a) {
        updateWidgetStates(); updateCameraLabels();
        super.extractRenderState(graphics,mouseX,mouseY,a);
        if(error.isEmpty()) graphics.centeredText(font,title,width/2,TITLE_Y,0xffffffff);
        else graphics.centeredText(font,error,width/2,TITLE_Y,0xffff7777);
        switch(selected) {
            case BASIC -> { }
            case ADVANCED -> renderAdvancedLabels(graphics);
            case DEVTOOLS -> renderDevToolsLabels(graphics);
        }
        renderPageScrollbar(graphics);
    }
    @Override public boolean isPauseScreen() { return false; }
    private static String format(double value) { return String.format(java.util.Locale.ROOT,"%.2f",value); }
    private static void digitsOnly(EditBox box) {
        digitsOnly(box,() -> {});
    }
    private static void digitsOnly(EditBox box,Runnable changed) {
        String[] last={box.getValue()};
        box.setResponder(text -> { if(!text.matches("[0-9]*")) box.setValue(last[0]); else {last[0]=text;changed.run();} });
    }
    private static void drawControlBackground(GuiGraphicsExtractor graphics,AbstractWidget widget) {
        int color=widget.isActive()?(widget.isHoveredOrFocused()?0xa0000000:0x80000000):0x40000000;
        graphics.fill(widget.getX(),widget.getY(),widget.getX()+widget.getWidth(),widget.getY()+widget.getHeight(),color);
    }

    private static final class FlatButton extends Button {
        private final boolean background;

        FlatButton(int x,int y,int width,Component message,Button.OnPress onPress) {
            this(x,y,width,message,onPress,true);
        }

        FlatButton(int x,int y,int width,Component message,Button.OnPress onPress,boolean background) {
            super(x,y,width,20,message,onPress,DEFAULT_NARRATION);
            this.background=background;
        }

        @Override protected void extractContents(GuiGraphicsExtractor graphics,int mouseX,int mouseY,float partialTick) {
            if(background)drawControlBackground(graphics,this);
            var label=!background && isHoveredOrFocused()?getMessage().copy().withStyle(ChatFormatting.BOLD):getMessage();
            extractScrollingStringOverContents(graphics.textRendererForWidget(this,GuiGraphicsExtractor.HoveredTextEffects.NONE),
                label,TEXT_MARGIN);
        }
    }

    private abstract static class FlatSlider extends AbstractSliderButton {
        FlatSlider(int x,int y,int width) {
            super(x,y,width,20,Component.empty(),0);
        }

        @Override public void extractWidgetRenderState(GuiGraphicsExtractor graphics,int mouseX,int mouseY,float partialTick) {
            drawControlBackground(graphics,this);
            int handleWidth=HANDLE_WIDTH/2;
            int handleX=getX()+(int)(value*(getWidth()-HANDLE_WIDTH))+(HANDLE_WIDTH-handleWidth)/2;
            graphics.fill(handleX,getY(),handleX+handleWidth,getY()+getHeight(),0xffc4c4c4);
            extractScrollingStringOverContents(graphics.textRendererForWidget(this,GuiGraphicsExtractor.HoveredTextEffects.NONE),
                getMessage(),TEXT_MARGIN);
            handleCursor(graphics);
        }
    }

    private static double[] distanceOptions(double savedDistance) {
        if(java.util.Arrays.binarySearch(DISTANCE_OPTIONS,savedDistance)>=0)return DISTANCE_OPTIONS;
        double[] options=java.util.Arrays.copyOf(DISTANCE_OPTIONS,DISTANCE_OPTIONS.length+1);
        options[options.length-1]=savedDistance;
        java.util.Arrays.sort(options);
        return options;
    }

    private final class SettingSlider extends FlatSlider {
        private final String name; private final double min,max; private final int index; private final double[] options;
        SettingSlider(int x,int y,int width,String name,double min,double max,double initial,int index) {
            super(x,y,width);
            this.name=name; this.min=min; this.max=max; this.index=index;
            options=switch(index) {
                case 2 -> distanceOptions(initial);
                case 22 -> LodSettings.GEN_POOL_MULTIPLIERS;
                case 23 -> LodSettings.GEN_POOL_MIB;
                default -> null;
            };
            setNumber(initial); updateMessage();
        }
        void setNumber(double number) {
            if(options!=null) {
                int selected=0;
                for(int i=1;i<options.length;i++) {
                    if(Math.abs(options[i]-number)<Math.abs(options[selected]-number)) selected=i;
                }
                setValue(options.length==1?0:(double)selected/(options.length-1));
            } else setValue(max==min?0:(number-min)/(max-min));
        }
        @Override protected void setValue(double proposed) {
            int steps=options!=null?options.length-1:(index==13 || index==14)?(int)(max-min)/5:(int)(max-min);
            double snapped=steps<=0?0:Math.rint(Math.max(0,Math.min(1,proposed))*steps)/steps;
            super.setValue(snapped);
        }
        @Override public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
            if(canChangeValue && (event.isLeft() || event.isRight())) {
                int steps=options!=null?options.length-1:(index==13 || index==14)?(int)(max-min)/5:(int)(max-min);
                if(steps>0) setValue(value+(event.isLeft()?-1.0:1.0)/steps);
                return true;
            }
            return super.keyPressed(event);
        }
        private double number() { return options!=null?options[(int)Math.round(value*(options.length-1))]:max==min?min:Math.rint(min+value*(max-min)); }
        @Override protected void updateMessage() {
            double n=number();
            String display=index==5 && n<0?"Off":index<=2 || index>=5?Integer.toString((int)n):n<1?Math.round(n*1024)+" MiB":Integer.toString((int)n)+" GiB";
            if(index==13 || index==14) display=format(n/100);
            if(index==22) display=(int)n+"×";
            if(index==23) display=n==0?"Auto":(int)n+" MiB";
            if(index==24 || index==25) display=(int)n+"%";
            if(index==28) display=(int)n*25+"%";
            setMessage(index==5 && n<0?coloredValueLabel(name,display,ChatFormatting.RED):Component.literal(name+": "+display));
        }
        @Override protected void applyValue() {}
    }
}
