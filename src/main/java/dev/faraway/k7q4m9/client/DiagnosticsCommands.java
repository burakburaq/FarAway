package dev.faraway.k7q4m9.client;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import dev.faraway.k7q4m9.diagnostics.FrameRecorder;
import dev.faraway.k7q4m9.diagnostics.FrameRecorder.GameFpsRecorder;
import dev.faraway.k7q4m9.diagnostics.FrameRecorder.CoverageRecorder;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.client.FarAwayClient.KeyBindings;

public final class DiagnosticsCommands {
    private final CoverageRecorder coverageRecorder=new CoverageRecorder();
    private java.util.Map<String,String> captureStartProfile=java.util.Map.of();
    private final FrameRecorder recorder = new FrameRecorder(300_000);
    private final GameFpsRecorder fpsRecorder = new GameFpsRecorder(36_000);
    private final ClientSession session;
    private long nextLodHudUpdate;
    private final long[] hudFrameTimes=new long[512];
    private long previousHudFrame,nextHudFpsUpdate;
    private long nextFrameProfileLog;
    private int hudFrameCount,hudFrameNext;
    private String hudLowFps="--";
    private String[] lodHudLines=new String[0];
    private int[] lodHudColors=new int[19];
    private String[] lodHudTimes=new String[19];
    private int[] lodHudTimeColors=new int[19];
    private int smokePhase;
    private boolean openLodSettings;
    private long smokePhaseStart;
    private String activeCaptureId="";
    private static final int REFERENCE_WIDTH=1920,REFERENCE_HEIGHT=1080;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "FarAway diagnostics");
        thread.setDaemon(true);
        return thread;
    });

    DiagnosticsCommands(ClientSession session) {
        this.session=session;
    }

    public void prepareFrame() {
        long now=System.nanoTime();
        if(Minecraft.getInstance().level==null || previousHudFrame==0 || now-previousHudFrame>2_000_000_000L) {
            hudFrameCount=0; hudFrameNext=0; hudLowFps="--";
        } else {
            hudFrameTimes[hudFrameNext]=now-previousHudFrame; hudFrameNext=(hudFrameNext+1)%hudFrameTimes.length;
            hudFrameCount=Math.min(hudFrameCount+1,hudFrameTimes.length);
            if(now>=nextHudFpsUpdate) {
                long[] sorted=java.util.Arrays.copyOf(hudFrameTimes,hudFrameCount); java.util.Arrays.sort(sorted);
                int count=Math.max(1,(hudFrameCount+99)/100); double sum=0;
                for(int i=sorted.length-count;i<sorted.length;i++) sum+=sorted[i];
                hudLowFps=sum>0?Long.toString(Math.round(1_000_000_000.0*count/sum)):"--";
                nextHudFpsUpdate=now+1_000_000_000L;
                if(now>=nextFrameProfileLog && LodSettings.get().enabled()) {
                    FarAwayClient.LOGGER.info("FarAway frame profile fps={} low1Percent={} samples={} windowFrames={}",Minecraft.getInstance().getFps(),hudLowFps,count,hudFrameCount);
                    nextFrameProfileLog=now+10_000_000_000L;
                }
            }
        }
        previousHudFrame=now;
    }

    private long nextCacheHudUpdate;
    private java.util.List<String> cacheHudLines=java.util.List.of();

    private java.util.List<String> diskCacheHudLines(long now) {
        if(nextCacheHudUpdate!=0 && now-nextCacheHudUpdate<0)return cacheHudLines;
        nextCacheHudUpdate=now+1_000_000_000L;
        var config=LodSettings.diskCache();
        if(!config.enabled())return cacheHudLines=java.util.List.of("Persistent Cache: Off");
        var hud=session.diskCacheHudStats();
        if(hud==null)return cacheHudLines=java.util.List.of("Persistent Cache: Unavailable");
        var disk=hud.disk();
        var read=hud.read();
        long requests=hud.hits()+hud.misses();
        String hitRate=requests==0?"--":String.format(java.util.Locale.ROOT,"%.1f%%",100.0*hud.hits()/requests);
        String quota=config.limitBytes()==Long.MAX_VALUE?"Unlimited":cacheSize(config.limitBytes());
        return cacheHudLines=java.util.List.of(
            "Persistent Cache (5s I/O)",
            "Disk: "+cacheSize(disk.databaseFileBytes()+disk.walBytes()+disk.shmBytes())+
                " | DB quota: "+cacheSize(disk.physicalBytes())+" / "+quota,
            "WAL: "+cacheSize(disk.walBytes())+" | SHM: "+cacheSize(disk.shmBytes())+" | Reusable: "+cacheSize(disk.reusableBytes()),
            cacheRate("Read",hud.reads()),cacheRate("Write",hud.writes()),cacheRate("Migration",hud.migrations()),
            "Hit: "+groupDigits(hud.hits())+" | Miss: "+groupDigits(hud.misses())+" | "+hitRate,
            cacheQueue("Read queue",hud.pendingReads(),read.queueBytes(),read.budgetBytes()),
            cacheQueue("Write queue",hud.pendingWrites(),hud.writeQueueBytes(),hud.writeBudgetBytes()),
            String.format(java.util.Locale.ROOT,"Wait %.2f | SQL %.2f | Decode %.2f ms",read.queueMs(),read.queryBatchMs(),read.decodeMs()),
            String.format(java.util.Locale.ROOT,"Encode %.2f | Commit %.2f ms",hud.encodeMs(),hud.commitBatchMs()));
    }

    private static int drawRightHud(net.minecraft.client.gui.GuiGraphicsExtractor graphics,Minecraft client,
                                    java.util.List<String> lines,int right,int y) {
        for(var line:lines) {
            graphics.text(client.font,line,right-client.font.width(line),y,0xffffffff,true);
            y+=10;
        }
        return y;
    }

    private static String cacheSize(long bytes) {
        long mib=dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.MIB;
        if(bytes<1024)return bytes+" B";
        if(bytes<mib)return String.format(java.util.Locale.ROOT,"%.1f KiB",bytes/1024.0);
        if(bytes<1024*mib)return String.format(java.util.Locale.ROOT,"%.1f MiB",bytes/(double)mib);
        return String.format(java.util.Locale.ROOT,"%.2f GiB",bytes/(1024.0*mib));
    }

    private static String cacheRate(String name,dev.faraway.k7q4m9.lod.cache.LodDiskCache.Rate rate) {
        return String.format(java.util.Locale.ROOT,"%s: %.1f tile/s | %.2f MiB/s",name,rate.tilesPerSecond(),rate.bytesPerSecond()/1048576.0);
    }

    private static String cacheQueue(String name,int count,long used,long budget) {
        return String.format(java.util.Locale.ROOT,"%s: %d | %.1f / %.0f MiB",name,count,used/1048576.0,budget/1048576.0);
    }

    public void register() {
        KeyBindings.register();
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
            net.minecraft.resources.Identifier.parse("faraway:performance"),(graphics,delta) -> {
                var client=Minecraft.getInstance();
                if(client.level!=null && Freecam.active() && !client.gui.hud.isHidden()) {
                    String multiplier=String.format(java.util.Locale.ROOT,"Speed Multiplier: %.2f",Freecam.speedExponent());
                    graphics.centeredText(client.font,Component.literal(multiplier),graphics.guiWidth()/2,graphics.guiHeight()-65,0xffffffff);
                    String speed=String.format(java.util.Locale.ROOT,"%.1f blocks/s",Freecam.speed());
                    graphics.centeredText(client.font,Component.literal(speed),graphics.guiWidth()/2,graphics.guiHeight()-55,0xffffffff);
                }
                if(client.level==null) return;
                var settings=LodSettings.get();
                var preview=session.renderer();
                 boolean showCacheHud=LodSettings.diskCache().detailsHud();
                 if(!showCacheHud)nextCacheHudUpdate=0;
                 if(settings.advancedHud() || settings.hiZDetailsHud() || showCacheHud) {
                     var lines=new java.util.ArrayList<String>();
                     if(settings.advancedHud()) {
                         double cpuAvg=dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.cpuAverageNs(),gpuAvg=dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.gpuAverageNs(),submissionAvg=dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.submissionAverageNs();
                         java.util.Collections.addAll(lines,"Draw Calls/f: "+groupDigits(preview.triangleStages().calls()),
                             "Draw Calls/s: "+groupDigits(preview.drawCallsPerSecond()),"","Avg: 1s",
                             timingLabel("CPU Render Time",cpuAvg),timingLabel("GPU Render Time",gpuAvg),timingLabel("Draw Submission Time",submissionAvg));
                     }
                     if(settings.hiZDetailsHud()) {
                         boolean drawing=settings.renderTiles()&&settings.drawCalls(),hiZ=LodSettings.hiZActive();
                         var tileCounts=preview.hiZCounters();
                         String prePlanes=!drawing?"0":hiZ?(tileCounts==null?"--":groupDigits(tileCounts.prePlanes())):groupDigits(preview.prePlaneTiles());
                         String preVoxels=!drawing?"0":hiZ?(tileCounts==null?"--":groupDigits(tileCounts.preVoxels())):groupDigits(preview.preVoxelTiles());
                         String postPlanes=hiZ?(tileCounts==null?"--":groupDigits(tileCounts.postPlanes())):prePlanes;
                         String postVoxels=hiZ?(tileCounts==null?"--":groupDigits(tileCounts.postVoxels())):preVoxels;
                         if(!lines.isEmpty()) lines.add("");
                         java.util.Collections.addAll(lines,"Pre Hi-Z","Plane Tiles: "+prePlanes,"Heightmap/Voxel Tiles: "+preVoxels,
                             "","Post Hi-Z","Plane Tiles: "+postPlanes,"Heightmap/Voxel Tiles: "+postVoxels);
                     }
                     if(settings.advancedHud() && settings.generation().poolEnabled()) {
                         var pool=preview.tileGenPoolSnapshot();
                         java.util.Collections.addAll(lines,"","Waiting Tiles: "+pool.waiting()+"/"+pool.limit(),
                             String.format(java.util.Locale.ROOT,"Waiting Tile Memory: %.1f/%d MiB",pool.bytes()/1048576.0,pool.byteLimit()/1048576));
                     }
                     var cacheLines=showCacheHud?diskCacheHudLines(System.nanoTime()):java.util.List.<String>of();
                     int right=graphics.guiWidth()-5;
                     int timingY=drawRightHud(graphics,client,lines,right,5);
                     if(showCacheHud) {
                         int cacheRight=right,cacheY=lines.isEmpty()?5:timingY+10;
                         if(!lines.isEmpty() && cacheY+cacheLines.size()*10>graphics.guiHeight()) {
                             int mainWidth=lines.stream().mapToInt(client.font::width).max().orElse(0);
                             int cacheWidth=cacheLines.stream().mapToInt(client.font::width).max().orElse(0);
                             if(mainWidth+cacheWidth+20<=graphics.guiWidth()) {
                                 cacheRight=right-mainWidth-10;
                                 cacheY=5;
                             }
                         }
                         drawRightHud(graphics,client,cacheLines,cacheRight,cacheY);
                     }
                 }
                int y=5;
                 if(settings.performanceHud()) {
                    var runtime=Runtime.getRuntime();
                    double used=(runtime.totalMemory()-runtime.freeMemory())/(1024.0*1024*1024);
                    double maximum=runtime.maxMemory()/(1024.0*1024*1024);
                    long gpuUsed=preview.metrics().gpuBytes()/(1024*1024);
                    long gpuBudget=Math.round(LodSettings.effectiveVramGiB()*1024);
                    String[] lines={"FPS:"+client.getFps()+", 1%:"+hudLowFps,String.format(java.util.Locale.ROOT,"Mem: %.1f/%.1fG",used,maximum),
                        "VRAM: "+gpuUsed+"/"+gpuBudget+"M"};
                    for(String line:lines) { graphics.text(client.font,line,5,y,0xffffffff,true); y+=10; }
                     y+=10;
                     graphics.text(client.font,"Workers: "+preview.activeWorkerLimit()+"/"+LodSettings.workerLimit(),5,y,0xffffffff,true); y+=10;
                }
                 var triangleMode=settings.triangleHudMode();
                 if((settings.enabled() || settings.renderTiles()) && triangleMode!=LodSettings.TriangleHudMode.OFF) {
                    if(y>5) y+=10;
                     var metrics=preview.hudMetrics();
                    var counters=preview.hiZCounters();boolean hiZ=LodSettings.hiZActive();
                    var stages=preview.triangleStages();
                    long activeTriangles=hiZ&&counters!=null?counters.activeTriangles():stages.active();
                    long frustumTriangles=hiZ&&counters!=null?counters.frustumTriangles():stages.frustum();
                    long faceTriangles=hiZ&&counters!=null?counters.preTriangles():stages.backface();
                     String rendered=hiZ?(counters==null?"--":groupDigits(counters.postTriangles())):groupDigits(settings.drawCalls()?faceTriangles:0);
                     var lines=new java.util.ArrayList<>(java.util.List.of("Triangle Counts:",groupDigits(metrics.ramTriangles())+" on CPU",
                         groupDigits(metrics.residentTriangles())+" on GPU"));
                     if(triangleMode==LodSettings.TriangleHudMode.DETAILED) {
                         java.util.Collections.addAll(lines,groupDigits(activeTriangles)+" active","",
                             groupDigits(frustumTriangles)+" post frustum culling",groupDigits(faceTriangles)+" post backface culling",
                             rendered+" rendered","",stageCulled(activeTriangles,frustumTriangles,"frustum"),
                             stageCulled(frustumTriangles,faceTriangles,"backface"),
                             hiZ?(counters==null?"-- Hi-Z culled":stageCulled(counters.preTriangles(),counters.postTriangles(),"Hi-Z")):"0 Hi-Z culled (0.0%)",
                             "","Horizontal Samples:",groupDigits(metrics.residentSamples())+" in memory",groupDigits(metrics.residentSamples())+" on GPU",
                             hiZ?(counters==null?"-- final":groupDigits(counters.postSamples())+" final"):groupDigits(settings.drawCalls()?metrics.renderedSamples():0)+" final",
                             hiZ?(counters==null?"--% culled":culledLabel(counters.sampleCulled())):"0.0% culled");
                     } else lines.add(rendered+" rendered");
                    for(String line:lines) { graphics.text(client.font,line,5,y,0xffffffff,true); y+=10; }
                }
                 if(settings.tileDetailHud()) {
                    if(y>5) y+=10;
                    if(System.nanoTime()>=nextLodHudUpdate) {
                        nextLodHudUpdate=System.nanoTime()+1_000_000_000L;
                        var rows=preview.lodTimingSnapshot(); var formatted=new String[19];
                        for(int level=0;level<formatted.length;level++) {
                             formatted[level]="s0t0D"+level;
                            lodHudTimes[level]="--";
                            lodHudTimeColors[level]=0xffffffff;
                        }
                        for(var row:rows) {
                            int level=Integer.numberOfTrailingZeros(row.detail());
                             String sectors=java.math.BigDecimal.valueOf(row.sectorCount()).setScale(3,java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
                             formatted[level]="s"+sectors+"t"+row.tileCount()+"D"+level;
                            if(row.tileCount()>0) {
                                 long ms=Math.round(row.averageMsPerSector());
                                lodHudTimes[level]=ms+"ms";
                                lodHudTimeColors[level]=ms<500?0xff008000:ms<1000?0xff55ff55:
                                    ms<2500?0xffffff55:ms<5000?0xffffaa00:0xffff5555;
                            }
                        }
                        lodHudLines=formatted;
                        var progress=preview.lodProgress();
                        for(int level=0;level<progress.length;level++) {
                            int planned=progress[level][0],ready=progress[level][1];
                            lodHudColors[level]=planned==0?0xffff5555:ready>=planned?0xff008000:
                                (long)ready*10 >= (long)planned*7?0xff55ff55:0xffffff55;
                        }
                    }
                     graphics.text(client.font,"LoD (avg ms/sector)",5,y,0xffffffff,true); y+=10;
                    for(var timing:preview.representationTimingSnapshot()) {
                        String type=switch(timing.type()) {
                            case PLANE -> "Plane";
                            case VOXEL -> "Voxel";
                            default -> "Heightmap";
                        };
                        graphics.text(client.font,type+" "+timing.tileCount()+"t: "+Math.round(timing.averageMsPerSector())+"ms",5,y,0xffffffff,true);
                        y+=10;
                    }
                    int rowsPerColumn=Math.max(1,(graphics.guiHeight()-y)/10);
                     int labelWidth=0,timeWidth=0,separatorWidth=client.font.width(": ");
                    for(String label:lodHudLines) labelWidth=Math.max(labelWidth,client.font.width(label));
                     for(int i=0;i<lodHudLines.length;i++) timeWidth=Math.max(timeWidth,client.font.width(lodHudTimes[i]));
                     int columnWidth=labelWidth+separatorWidth+timeWidth+10;
                    for(int i=0;i<lodHudLines.length;i++) {
                         int x=5+(i/rowsPerColumn)*columnWidth, rowY=y+(i%rowsPerColumn)*10;
                         graphics.text(client.font,lodHudLines[i],x,rowY,lodHudColors[i],true);
                        x+=labelWidth;
                        graphics.text(client.font,":",x,rowY,0xffffffff,true);
                         graphics.text(client.font,lodHudTimes[i],x+separatorWidth,rowY,lodHudTimeColors[i],true);
                    }
                }
            });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            KeyBindings.Action shortcut;
            while((shortcut=KeyBindings.poll())!=null) {
                if(client.level==null || client.gui.screen()!=null)continue;
                switch(shortcut) {
                    case FREECAM -> Freecam.toggleFreecam();
                    case DEBUGCAM -> Freecam.toggle();
                    case SETTINGS -> openLodSettings=true;
                }
            }
            if(openLodSettings) { openLodSettings=false; client.gui.setScreen(new LodSettingsScreen()); }
        });
        if (Boolean.getBoolean("faraway.streamingSmoke")) ClientTickEvents.END_CLIENT_TICK.register(this::smokeTick);
        LevelRenderEvents.END_MAIN.register(context -> {
            long now = System.nanoTime();
            recorder.frame(now);
            var client=Minecraft.getInstance();
            fpsRecorder.observe(now, client.getFps());
            if(recorder.active() && client.player!=null) {
                var pos=client.player.position();
                coverageRecorder.observe(now,pos.x,pos.y,pos.z,session.renderer().metrics());
            }
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> {
            var faraway=dispatcher.register(literal("faraway")
                .then(literal("settings").executes(c -> { openLodSettings=true; return 1; }))
                .then(literal("clear").executes(c -> {
                    session.clearTiles();
                    c.getSource().sendFeedback(Component.literal("FarAway tiles cleared."));
                    return 1;
                }))
                .then(literal("cache").then(literal("clear").executes(c -> {
                    var client=Minecraft.getInstance();
                    var source=c.getSource();
                    session.clearDiskCache(client).whenComplete((ignored,failure) -> client.execute(() -> {
                        if(failure==null)source.sendFeedback(Component.literal("FarAway disk cache cleared."));
                        else source.sendError(Component.literal("FarAway disk cache could not be cleared: "+failure.getMessage()));
                    }));
                    return 1;
                })))
                .then(literal("test")
                    .then(literal("compression")
                        .executes(c -> startCompression(c.getSource(),false))
                        .then(literal("write-only").executes(c -> startCompression(c.getSource(),true))))
                    .then(literal("cancel").executes(c -> {
                        if(!CompressionTest.cancel()) {
                            c.getSource().sendError(Component.literal("No FarAway test is running."));
                            return 0;
                        }
                        c.getSource().sendFeedback(Component.literal("FarAway test cancellation requested."));
                        return 1;
                    })))
                .then(literal("status").executes(c -> {
                    c.getSource().sendFeedback(Component.literal("FarAway 26.3: " + session.renderer().status() + session.diskCacheStatus()));
                    return 1;
                })));
            dispatcher.register(literal("fa").redirect(faraway));
        });
    }
    private int startCompression(FabricClientCommandSource source,boolean writeOnly) {
        return CompressionTest.start(Minecraft.getInstance(),session,writeOnly,
            source::sendFeedback,text -> source.sendError(Component.literal(text)));
    }
    private static String timingLabel(String name,double ns) {
        return name+": "+(!Double.isFinite(ns)||ns<0?"--":String.format(java.util.Locale.ROOT,"%.3f",ns/1e6));
    }
    private static String stageCulled(long before,long after,String stage) {
        long removed=Math.max(0,before-after);double percent=before==0?0:100.0*removed/before;
        return groupDigits(removed)+" "+stage+String.format(java.util.Locale.ROOT," culled (%.1f%%)",percent);
    }
    private static String culledLabel(double percent) { return String.format(java.util.Locale.ROOT,percent>0&&percent<0.1?"%.4f%% culled":"%.1f%% culled",percent); }
    private static String groupDigits(long value) {
        return String.format(java.util.Locale.ROOT,"%,d",value).replace(',', ' ');
    }

    void onLevelChanged(Minecraft client) {
        nextCacheHudUpdate=0;
        if(recorder.active()) save(client,recorder.stop(),"interrupted-level-change");
    }

    void finishOnStop(Minecraft client) {
        if(recorder.active()) save(client,recorder.stop(),"interrupted-client-stop");
    }

    void close() {
        worker.shutdown();
        try {
            if(!worker.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS)) FarAwayClient.LOGGER.warn("Diagnostic export did not finish before shutdown deadline");
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Opt-in smoke run: no chat input or screenshots during measured intervals. */
    private void smokeTick(Minecraft client) {
        if(client.level==null || client.player==null || smokePhase==5) return;
        long now=System.nanoTime();
        var preview=session.renderer();
        if(smokePhase==0) {
            if(Boolean.getBoolean("faraway.referenceProfile")) client.getWindow().setWindowed(REFERENCE_WIDTH,REFERENCE_HEIGHT);
            if(Boolean.getBoolean("faraway.uncapped")) {
                client.options.enableVsync().set(false);
                client.options.framerateLimit().set(net.minecraft.client.Options.UNLIMITED_FRAMERATE_CUTOFF);
            }
            smokePhaseStart=now; smokePhase=1;
        }
        long seconds=(now-smokePhaseStart)/1_000_000_000L;
        if(smokePhase==1 && seconds>=5) {
            startCapture(client,now); smokePhaseStart=now; smokePhase=2;
            FarAwayClient.LOGGER.info("Smoke baseline capture started");
        } else if(smokePhase==2 && seconds>=20) {
            save(client,recorder.stop(),"smoke-baseline");
            session.startCoverage(client,TileKey.WORLD?6_000_000:256);
            startCapture(client,now);
            smokePhaseStart=now; smokePhase=3;
        } else if(smokePhase==3 && preview.metrics().fullCoverage()) {
            if(recorder.active()) save(client,recorder.stop(),"smoke-streaming-cold");
            startCapture(client,now); smokePhaseStart=now; smokePhase=4;
            FarAwayClient.LOGGER.info("Smoke resident capture started: {}",preview.status());
        } else if(smokePhase==3 && seconds>=120) {
            if(recorder.active()) save(client,recorder.stop(),"smoke-streaming-timeout");
            smokePhase=5;
            FarAwayClient.LOGGER.error("Smoke streaming timeout: {}",preview.status());
        } else if(smokePhase==4 && seconds>=20) {
            save(client,recorder.stop(),"smoke-streaming-resident"); smokePhase=5;
            FarAwayClient.LOGGER.info("Smoke complete: {}",preview.status());
        }
    }

    private void startCapture(Minecraft client,long now) {
        activeCaptureId=System.currentTimeMillis()+"-"+java.util.UUID.randomUUID().toString().substring(0,8);
        captureStartProfile=profile(client);
        recorder.start(now); fpsRecorder.start(now); coverageRecorder.start(now);
    }
    private java.util.Map<String,String> profile(Minecraft client) {
        var values=new java.util.LinkedHashMap<String,String>();
        var options=client.options;
        values.put("minecraft","26.3");
        values.put("referenceWindow",REFERENCE_WIDTH+"x"+REFERENCE_HEIGHT);
        var build=dev.faraway.k7q4m9.diagnostics.FrameRecorder.BuildIdentity.CURRENT;
        values.put("farawayVersion",build.version());
        values.put("sourceSha256",build.sourceSha256());
        values.put("spacingBlocks",TileKey.WORLD?"dynamic:1..262144":"16");
        values.put("lodSamplePixels",Double.toString(LodSettings.get().samplePixels()));
        values.put("tileCells","32");
        values.put("tileBudget","4096");
        values.put("sampler","vanilla-26.3-early-surface-1");
        values.put("batchProbe",Boolean.toString(Boolean.getBoolean("faraway.batchProbe")));
        values.put("gpuBudgetBytes",Long.toString(dev.faraway.k7q4m9.client.LodSettings.toBytes(dev.faraway.k7q4m9.client.LodSettings.effectiveVramGiB())));
        values.put("farawayHeapBudgetBytes",Long.toString(dev.faraway.k7q4m9.client.LodSettings.toBytes(dev.faraway.k7q4m9.client.LodSettings.effectiveHeapGiB())));
        values.put("resultBudgetBytes",Long.toString(Math.max(512L*1024,Math.min(32L*1024*1024,dev.faraway.k7q4m9.client.LodSettings.toBytes(dev.faraway.k7q4m9.client.LodSettings.effectiveHeapGiB())/8))));
        values.put("uploadBudgetNs","1000000");
        values.put("uploadBudgetBytes","4194304");
        values.put("workerLimit",Integer.toString(LodSettings.get().workers()));
        values.put("effectiveFpsLimit",Integer.toString(client.getFramerateLimitTracker().getFramerateLimit()));
        values.put("fpsThrottleReason",client.getFramerateLimitTracker().getThrottleReason().toString());
        values.put("inactivityFpsLimit",options.inactivityFpsLimit().get().toString());
        values.put("java",System.getProperty("java.runtime.version"));
        values.put("window",client.getWindow().getWidth()+"x"+client.getWindow().getHeight());
        values.put("renderDistance",options.renderDistance().get().toString());
        values.put("effectiveRenderDistance",Integer.toString(options.getEffectiveRenderDistance()));
        values.put("simulationDistance",options.simulationDistance().get().toString());
        values.put("fpsLimit",options.framerateLimit().get().toString());
        values.put("vsync",options.enableVsync().get().toString());
        values.put("fov",options.fov().get().toString());
        values.put("graphics",options.graphicsPreset().get().toString());
        values.put("clouds",options.cloudStatus().get().toString());
        values.put("biomeBlend",options.biomeBlendRadius().get().toString());
        values.put("mipmaps",options.mipmapLevels().get().toString());
        values.put("maxHeap",Long.toString(Runtime.getRuntime().maxMemory()));
        if(client.level!=null) {
            values.put("dimension",client.level.dimension().identifier().toString());
            values.put("weatherStrength",client.level.getRainLevel(1)+","+client.level.getThunderLevel(1));
            var clocks=new java.util.TreeMap<String,String>();
            client.level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_CLOCK).listElements().forEach(holder -> {
                var clock=client.level.clockManager().getInstance(holder);
                clocks.put(holder.unwrapKey().orElseThrow().identifier().toString(),clock.totalTicks()+";rate="+clock.rate()+";paused="+clock.isPaused());
            });
            values.put("clockStates",clocks.toString());
        }
        if(client.player!=null) {
            values.put("position",client.player.position().toString());
            values.put("rotation",client.player.getYRot()+","+client.player.getXRot());
        }
        var mods=net.fabricmc.loader.api.FabricLoader.getInstance().getAllMods().stream()
            .map(mod -> mod.getMetadata().getId()+"="+mod.getMetadata().getVersion().getFriendlyString()).sorted().toList();
        values.put("mods",mods.toString());
        return java.util.Map.copyOf(values);
    }

    private void save(Minecraft client, FrameRecorder.Capture capture, String label) {
        var fpsCapture = fpsRecorder.stop();
        var preview=session.renderer();
        var metrics=preview.metrics();
        var estimate=preview.workingSet();
        var coverage=coverageRecorder.stop();
        var startProfile=captureStartProfile;
        var captureId=activeCaptureId;
        var endProfile=profile(client);
        String window=client.getWindow().getWidth()+"x"+client.getWindow().getHeight();
        worker.execute(() -> {
            try {
                Path file = outputDirectory(client).resolve(label + "-" + captureId + ".csv");
                capture.writeCsv(file);
                fpsCapture.writeCsv(Path.of(file + ".fps.csv"));
                coverage.writeCsv(Path.of(file+".coverage.csv"));
                java.nio.file.Files.writeString(Path.of(file+".profile.json"),new com.google.gson.GsonBuilder().setPrettyPrinting().create()
                    .toJson(java.util.Map.of("start",startProfile,"end",endProfile,"coverageDropped",coverage.dropped(),"captureId",captureId)));
                var summary = capture.summary();
                var fpsSummary = fpsCapture.summary();
                java.nio.file.Files.writeString(Path.of(file + ".txt"), "timestamp=" + Instant.now() + "\nlabel=" + label
                    + "\n" + fpsSummary + "\npreparation_ns=" + GameFpsRecorder.PREPARATION_NS
                    + "\nwindow="+window+"\nrenderer="+metrics+"\nworkingSetEstimate="+estimate
                    + "\nFrame timing (diagnostics only): " + summary + "\nScenario/coverage checks are still required for M1 acceptance.\n");
                FarAwayClient.LOGGER.info("Capture saved: {} FPS={} timing={}", file, fpsSummary, summary);
            } catch (Exception e) { FarAwayClient.LOGGER.error("Capture export failed", e); }
        });
    }

    private static Path outputDirectory(Minecraft client) { return client.gameDirectory.toPath().resolve("faraway-benchmarks"); }
    private static LiteralArgumentBuilder<FabricClientCommandSource> literal(String name) { return LiteralArgumentBuilder.literal(name); }
}
