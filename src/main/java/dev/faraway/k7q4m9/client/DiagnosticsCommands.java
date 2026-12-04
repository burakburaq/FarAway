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
import dev.faraway.k7q4m9.diagnostics.Diagnostics;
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
    private final long[] hudFrameTimes=new long[512];
    private int hudFrameCount,hudFrameNext;
    private long previousHudFrame,previousHudEpoch;
    private int smokePhase;
    private static final int THROUGHPUT_SECONDS=Math.max(1,Integer.getInteger("faraway.throughputSeconds",180));
    private int[] uniqueUploadsByLod;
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
        if(!LodSettings.active())return;
        long now=System.nanoTime();
        if(previousHudEpoch!=Diagnostics.epoch()){previousHudEpoch=Diagnostics.epoch();previousHudFrame=0;hudFrameCount=hudFrameNext=0;}
        if(!Diagnostics.enabled()||Minecraft.getInstance().level==null){previousHudFrame=0;return;}
        if(previousHudFrame!=0&&now-previousHudFrame<2_000_000_000L){
            long elapsed=now-previousHudFrame;Diagnostics.record(Diagnostics.Metric.FRAME_TIME,elapsed);
            hudFrameTimes[hudFrameNext]=elapsed;hudFrameNext=(hudFrameNext+1)%hudFrameTimes.length;hudFrameCount=Math.min(hudFrameCount+1,hudFrameTimes.length);
        }
        previousHudFrame=now;
        captureHud(now);
    }

    private record HudLine(String text,int color) {HudLine(String text){this(text,0xffffffff);}}
    private record HudSnapshot(long epoch,java.util.List<HudLine> left,java.util.List<String> right,java.util.List<String> cache) {
        static final HudSnapshot EMPTY=new HudSnapshot(0,java.util.List.of(),java.util.List.of(),java.util.List.of());
    }
    private volatile HudSnapshot readyHud=HudSnapshot.EMPTY;
    private long nextHudCapture;
    private record PositionedLine(String text,int x,int y,int color) {}
    private HudSnapshot laidOutHud;
    private int laidOutWidth,laidOutHeight;
    private Object laidOutFont;
    private java.util.List<PositionedLine> hudLayout=java.util.List.of();
    private void drawHud(net.minecraft.client.gui.GuiGraphicsExtractor graphics,Minecraft client,HudSnapshot hud){
        int width=graphics.guiWidth(),height=graphics.guiHeight();
        if(laidOutHud!=hud||laidOutWidth!=width||laidOutHeight!=height||laidOutFont!=client.font){
            var layout=new java.util.ArrayList<PositionedLine>();int maxRows=Math.max(1,(height-10)/10),leftWidth=0,rightWidth=0;
            for(var line:hud.left())leftWidth=Math.max(leftWidth,client.font.width(line.text()));
            for(var line:hud.right())rightWidth=Math.max(rightWidth,client.font.width(line));
            for(int i=0;i<hud.left().size();i++){var line=hud.left().get(i);layout.add(new PositionedLine(line.text(),5+(i/maxRows)*(leftWidth+10),5+(i%maxRows)*10,line.color()));}
            for(int i=0;i<hud.right().size();i++){var line=hud.right().get(i);layout.add(new PositionedLine(line,width-5-(i/maxRows)*(rightWidth+10)-client.font.width(line),5+(i%maxRows)*10,0xffffffff));}
            int cacheY=hud.right().isEmpty()?5:5+(hud.right().size()%maxRows)*10+10,cacheRight=width-5;
            if(hud.right().size()>=maxRows||cacheY+hud.cache().size()*10>height){cacheY=5;cacheRight-=Math.max(1,(hud.right().size()+maxRows-1)/maxRows)*(rightWidth+10);}
            for(int i=0;i<hud.cache().size();i++){var line=hud.cache().get(i);layout.add(new PositionedLine(line,cacheRight-client.font.width(line),cacheY+i*10,0xffffffff));}
            hudLayout=java.util.List.copyOf(layout);laidOutHud=hud;laidOutWidth=width;laidOutHeight=height;laidOutFont=client.font;
        }
        for(var line:hudLayout)graphics.text(client.font,line.text(),line.x(),line.y(),line.color(),true);
    }
    private void captureHud(long now){
        if(now<nextHudCapture&&readyHud.epoch()==Diagnostics.epoch())return;
        nextHudCapture=now+Diagnostics.period();long token=Diagnostics.epoch();
        var client=Minecraft.getInstance();var settings=LodSettings.get();var preview=session.renderer();
        var metrics=preview.hudMetrics();var resource=preview.metrics();var counters=preview.hiZCounters();var stages=preview.triangleStages();
        var commandStats=preview.commandStats();
        var cacheConfig=LodSettings.diskCache();var cache=cacheConfig.detailsHud()?session.diskCacheHudStats():null;
        var planSnapshot=preview.schedulerSnapshot();var scheduler=planSnapshot.diagnostics();var pool=preview.tileGenPoolSnapshot();
        var timings=preview.lodTimingSnapshot();var types=preview.representationTimingSnapshot();
        long calls=preview.drawCallsPerSecond(),workers=preview.activeWorkerLimit(),workerLimit=LodSettings.workerLimit();
        long used=Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory(),maximum=Runtime.getRuntime().maxMemory();
        int fps=client.getFps();long[] frameTimes=java.util.Arrays.copyOf(hudFrameTimes,hudFrameCount);boolean hiZ=LodSettings.hiZActive();
        long prePlanes=preview.prePlaneTiles(),preVoxels=preview.preVoxelTiles();
        Diagnostics.offerHud(()->{
            var left=new java.util.ArrayList<HudLine>();var right=new java.util.ArrayList<String>();
            var locale=java.util.Locale.ROOT;
            if(settings.performanceHud()){
                java.util.Arrays.sort(frameTimes);int count=Math.max(1,(frameTimes.length+99)/100);double worst=0;
                for(int i=Math.max(0,frameTimes.length-count);i<frameTimes.length;i++)worst+=frameTimes[i];
                String low=worst>0?Long.toString(Math.round(1e9*count/worst)):"--";
                left.add(new HudLine("FPS:"+fps+", 1%:"+low));left.add(new HudLine(String.format(locale,"Mem: %.1f/%.1fG",used/1073741824.0,maximum/1073741824.0)));
                left.add(new HudLine("VRAM: "+resource.gpuBytes()/1048576+(settings.limitVram()?"/"+Math.round(settings.vramGiB()*1024)+"M":"M")));left.add(new HudLine(""));left.add(new HudLine("Workers: "+workers+"/"+workerLimit));left.add(new HudLine(""));
            }
            var triangleMode=settings.triangleHudMode();
            if((settings.enabled()||settings.renderTiles())&&triangleMode!=LodSettings.TriangleHudMode.OFF){
                if(!left.isEmpty())left.add(new HudLine(""));
                long active=hiZ&&counters!=null?counters.activeTriangles():stages.active(),frustum=hiZ&&counters!=null?counters.frustumTriangles():stages.frustum(),faces=hiZ&&counters!=null?counters.preTriangles():stages.backface();
                String rendered=hiZ?(counters==null?"--":groupDigits(counters.postTriangles())):groupDigits(settings.drawCalls()?faces:0);
                left.add(new HudLine("Triangle Counts:"));left.add(new HudLine(groupDigits(metrics.ramTriangles())+" on CPU"));left.add(new HudLine(groupDigits(metrics.residentTriangles())+" on GPU"));
                if(triangleMode==LodSettings.TriangleHudMode.DETAILED){
                    for(String line:java.util.List.of(groupDigits(active)+" active","",groupDigits(frustum)+" post frustum culling",groupDigits(faces)+" post backface culling",rendered+" rendered","",stageCulled(active,frustum,"frustum"),stageCulled(frustum,faces,"backface"),hiZ?(counters==null?"-- Hi-Z culled":stageCulled(counters.preTriangles(),counters.postTriangles(),"Hi-Z")):"0 Hi-Z culled (0.0%)","","Horizontal Samples:",groupDigits(metrics.residentSamples())+" in memory",groupDigits(metrics.residentSamples())+" on GPU",hiZ?(counters==null?"-- final":groupDigits(counters.postSamples())+" final"):groupDigits(settings.drawCalls()?metrics.renderedSamples():0)+" final",hiZ?(counters==null?"--% culled":culledLabel(counters.sampleCulled())):"0.0% culled"))left.add(new HudLine(line));
                }else left.add(new HudLine(rendered+" rendered"));
            }
            if(settings.tileDetailHud()){
                left.add(new HudLine(""));left.add(new HudLine("LoD (avg ms/sector)"));
                for(var timing:types)left.add(new HudLine(timing.type()+" "+timing.tileCount()+"t: "+Math.round(timing.averageMsPerSector())+"ms"));
                for(int level=0;level<19;level++){
                    String label="s0t0D"+level+": --";int color=0xffffffff;
                    for(var timing:timings)if(Integer.numberOfTrailingZeros(timing.detail())==level&&timing.tileCount()>0){long ms=Math.round(timing.averageMsPerSector());label="s"+java.math.BigDecimal.valueOf(timing.sectorCount()).setScale(3,java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()+"t"+timing.tileCount()+"D"+level+": "+ms+"ms";color=ms<500?0xff008000:ms<1000?0xff55ff55:ms<2500?0xffffff55:ms<5000?0xffffaa00:0xffff5555;}
                    left.add(new HudLine(label,color));
                }
            }
            if(settings.advancedHud()){
                right.add("Draw Calls/f: "+groupDigits(stages.calls()));right.add("Draw Calls/s: "+groupDigits(calls));
                right.add("Draw Commands/f: "+(commandStats.available()?groupDigits(commandStats.submitted()):"--"));
                right.add("Command Slots/f: "+groupDigits(commandStats.candidates()));
                right.add("Non-empty Commands/f: "+(commandStats.available()?groupDigits(commandStats.live()):"--"));
                long removed=settings.renderTiles()&&settings.drawCalls()?Math.max(0,commandStats.candidates()-commandStats.submitted()):0;
                right.add("Compacted Away/f: "+(commandStats.available()?groupDigits(removed):"--"));
                right.add("Empty Slots: "+(commandStats.available()?String.format(locale,"%.1f%%",commandStats.emptyPercent()):"--"));right.add("");
                right.addAll(Diagnostics.snapshot().lines());right.addAll(schedulerHudLines(scheduler,now));
                long p0Ready=0,p1Ready=0;for(var key:planSnapshot.viewWanted())if(planSnapshot.retained().contains(key))p0Ready++;for(var key:planSnapshot.backgroundWanted())if(planSnapshot.retained().contains(key))p1Ready++;
                right.add("P0 View: "+p0Ready+"/"+planSnapshot.viewWanted().size()+" ready");right.add("P1 Surroundings: "+p1Ready+"/"+planSnapshot.backgroundWanted().size()+" ready");
                if(settings.generation().poolEnabled()){right.add("");right.add("Waiting Tiles: "+pool.waiting()+"/"+pool.limit());right.add(String.format(locale,"Waiting Tile Memory: %.1f/%d MB",pool.bytes()/1048576.0,pool.byteLimit()/1048576));}
            }
            if(settings.hiZDetailsHud()){
                boolean drawing=settings.renderTiles()&&settings.drawCalls();String pp=!drawing?"0":hiZ?(counters==null?"--":groupDigits(counters.prePlanes())):groupDigits(prePlanes),pv=!drawing?"0":hiZ?(counters==null?"--":groupDigits(counters.preVoxels())):groupDigits(preVoxels);
                java.util.Collections.addAll(right,"","Pre Hi-Z","Plane Tiles: "+pp,"Heightmap/Voxel Tiles: "+pv,"","Post Hi-Z","Plane Tiles: "+(hiZ?(counters==null?"--":groupDigits(counters.postPlanes())):pp),"Heightmap/Voxel Tiles: "+(hiZ?(counters==null?"--":groupDigits(counters.postVoxels())):pv));
            }
            var cacheLines=cacheConfig.detailsHud()?diskCacheHudLines(cacheConfig,cache):java.util.List.<String>of();
            if(Diagnostics.enabled()&&token==Diagnostics.epoch())readyHud=new HudSnapshot(token,java.util.List.copyOf(left),java.util.List.copyOf(right),cacheLines);
        });
    }


    private static java.util.List<String> diskCacheHudLines(dev.faraway.k7q4m9.lod.cache.DiskCacheSettings config,dev.faraway.k7q4m9.lod.cache.LodDiskCache.HudStats hud) {
        if(!config.enabled())return java.util.List.of("Persistent Cache: Off");
        if(hud==null)return java.util.List.of("Persistent Cache: Unavailable");
        var disk=hud.disk();
        var read=hud.read();
        long requests=hud.hits()+hud.misses();
        var locale=java.util.Locale.ROOT;
        long database=disk.databaseFileBytes(),total=Math.max(database,disk.totalDiskBytes());
        String quota=config.limitBytes()==Long.MAX_VALUE?"Unlimited":String.format(locale,"%.2f GB",config.limitBytes()/1073741824.0);
        String usedPercent=config.limitBytes()==Long.MAX_VALUE?"":String.format(locale," (%.2f%%)",100.0*database/config.limitBytes());
        var lines=new java.util.ArrayList<String>();
        lines.add("Persistent Cache");
        lines.add("Total Disk Usage: "+cacheSize(total));
        lines.add("Database: "+cacheSize(database)+"/"+quota+usedPercent);
        if(hud.migrationActive())lines.add(String.format(locale,"Migration: %.0f tiles/s â‹… %.2f MB/s",
            hud.migrations().tilesPerSecond(),hud.migrations().bytesPerSecond()/1048576.0));
        lines.add(cacheQueue("Write queue",hud.pendingWrites(),hud.writeQueueBytes(),hud.writeBudgetBytes()));
        lines.add(cacheQueue("Read queue",hud.pendingReads(),read.queueBytes(),read.budgetBytes()));
        lines.add(String.format(locale,"Hit Rate: %.2f%% (%,d/%,d)",requests==0?0:100.0*hud.hits()/requests,hud.hits(),requests));
        lines.add("");
        lines.add("Database Write (30s avg)");
        lines.add(cacheRate("Write",hud.writes()));
        lines.add(String.format(locale,"Encode: %.2fms â‹… Commit: %.2fms",hud.encodeMs(),hud.commitBatchMs()));
        lines.add("");
        lines.add("Database Read (30s avg)");
        lines.add(cacheRate("Read",hud.reads()));
        lines.add(String.format(locale,"Queue Wait: %.2fms",read.queueMs()));
        lines.add(String.format(locale,"Search: %.2fms â‹… Decode: %.2fms",read.queryBatchMs(),read.decodeMs()));
        return java.util.List.copyOf(lines);
    }

    private static java.util.List<String> schedulerHudLines(dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Diagnostics d,long now) {
        var locale=java.util.Locale.ROOT;
        return java.util.List.of("",String.format(locale,"Scheduler: %.1f Hz | %.2f ms",now-d.publishedAt()>1_000_000_000L?0:d.hz(),d.totalMs()),
            String.format(locale,"Plan / Demand: %.2f / %.2f ms",d.planMs(),d.demandMs()),
            String.format(locale,"Transition / Dispatch: %.2f / %.2f ms",d.transitionMs(),d.dispatchMs()),"Trigger: "+d.reason());
    }

    private static String cacheSize(long bytes) {
        return String.format(java.util.Locale.ROOT,"%.1f MB",bytes/1048576.0);
    }

    private static String cacheRate(String name,dev.faraway.k7q4m9.lod.cache.LodDiskCache.Rate rate) {
        return String.format(java.util.Locale.ROOT,"%s: %.1f tiles/s â‹… %.2f KB/s",name,rate.tilesPerSecond(),rate.bytesPerSecond()/1024.0);
    }

    private static String cacheQueue(String name,int count,long used,long budget) {
        return String.format(java.util.Locale.ROOT,"%s: %d tiles â‹… %.1f/%.0f MB",name,count,used/1048576.0,budget/1048576.0);
    }

    public void register() {
        KeyBindings.register();
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
            net.minecraft.resources.Identifier.parse("faraway:performance"),(graphics,delta) -> {
                if(!LodSettings.active())return;
                var client=Minecraft.getInstance();
                if(client.level!=null && Freecam.active() && !client.gui.hud.isHidden()) {
                    String multiplier=String.format(java.util.Locale.ROOT,"Speed Multiplier: %.2f",Freecam.speedExponent());
                    graphics.centeredText(client.font,Component.literal(multiplier),graphics.guiWidth()/2,graphics.guiHeight()-65,0xffffffff);
                    String speed=String.format(java.util.Locale.ROOT,"%.1f blocks/s",Freecam.speed());
                    graphics.centeredText(client.font,Component.literal(speed),graphics.guiWidth()/2,graphics.guiHeight()-55,0xffffffff);
                }
                if(client.level==null) return;
                if(!Diagnostics.enabled())return;
                var hud=readyHud;if(hud.epoch()!=Diagnostics.epoch())return;
                drawHud(graphics,client,hud);
            });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            KeyBindings.Action shortcut;
            while((shortcut=KeyBindings.poll())!=null) {
                if(client.level==null || client.gui.screen()!=null)continue;
                switch(shortcut) {
                    case FREECAM -> {if(LodSettings.active())Freecam.toggleFreecam();}
                    case DEBUGCAM -> {if(LodSettings.active())Freecam.toggle();}
                    case SETTINGS -> openLodSettings=true;
                }
            }
            if(openLodSettings) { openLodSettings=false; client.gui.setScreen(new LodSettingsScreen()); }
        });
        if (Boolean.getBoolean("faraway.streamingSmoke")) ClientTickEvents.END_CLIENT_TICK.register(this::smokeTick);
        LevelRenderEvents.END_MAIN.register(context -> {
            if(!LodSettings.active())return;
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
                .then(literal("clear").requires(c -> LodSettings.active()).executes(c -> {
                    var source=c.getSource();
                    session.clearTilesAndMetrics().thenRun(() -> Minecraft.getInstance().execute(() -> {
                        source.sendFeedback(Component.literal("FarAway tiles cleared."));
                    }));
                    return 1;
                }))
                .then(literal("cache").then(literal("clear").requires(c -> LodSettings.active()).executes(c -> {
                    var client=Minecraft.getInstance();
                    var source=c.getSource();
                    session.clearDiskCache(client).whenComplete((ignored,failure) -> client.execute(() -> {
                        if(failure==null)source.sendFeedback(Component.literal("FarAway disk cache cleared."));
                        else source.sendError(Component.literal("FarAway disk cache could not be cleared: "+failure.getMessage()));
                    }));
                    return 1;
                })))
                .then(literal("test").requires(c -> LodSettings.active())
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
    private static String stageCulled(long before,long after,String stage) {
        long removed=Math.max(0,before-after);double percent=before==0?0:100.0*removed/before;
        return groupDigits(removed)+" "+stage+String.format(java.util.Locale.ROOT," culled (%.1f%%)",percent);
    }
    private static String culledLabel(double percent) { return String.format(java.util.Locale.ROOT,percent>0&&percent<0.1?"%.4f%% culled":"%.1f%% culled",percent); }
    private static String groupDigits(long value) {
        return String.format(java.util.Locale.ROOT,"%,d",value).replace(',', ' ');
    }

    void onLevelChanged(Minecraft client) {
        nextHudCapture=0;readyHud=HudSnapshot.EMPTY;laidOutHud=null;hudLayout=java.util.List.of();
        if(recorder.active()) save(client,recorder.stop(),"interrupted-level-change");
    }

    void disabled() {
        nextHudCapture=0;previousHudFrame=0;hudFrameCount=hudFrameNext=0;
        readyHud=HudSnapshot.EMPTY;laidOutHud=null;hudLayout=java.util.List.of();
        if(recorder.active())recorder.stop();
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
        if(Boolean.getBoolean("faraway.throughput")) {
            if(!client.level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD)){
                FarAwayClient.LOGGER.error("Throughput benchmark requires an Overworld save");
                smokePhase=5;
                client.stop();
                return;
            }
            if(smokePhase==1 && seconds>=5) {
                preview.startThroughputCapture();
                session.startCoverage(client,LodSettings.MAX_RENDER_DISTANCE);
                startCapture(client,now);
                smokePhaseStart=now;
                smokePhase=2;
            } else if(smokePhase==2 && seconds>=THROUGHPUT_SECONDS) {
                uniqueUploadsByLod=preview.finishThroughputCapture();
                FarAwayClient.LOGGER.info("Throughput benchmark: elapsedMs={} uniqueUploads={} byLod={} dimension={} position={}",
                    (now-smokePhaseStart)/1_000_000,java.util.Arrays.stream(uniqueUploadsByLod).sum(),java.util.Arrays.toString(uniqueUploadsByLod),
                    client.level.dimension().identifier(),client.player.position());
                FarAwayClient.LOGGER.info("Throughput generation stats: {}",preview.status());
                save(client,recorder.stop(),"throughput-"+THROUGHPUT_SECONDS+"s");
                smokePhase=5;
                net.minecraft.client.Screenshot.grab(client.gameDirectory,client.gameRenderer.mainRenderTarget(),message->client.execute(client::stop));
            }
            return;
        }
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
        if(Boolean.getBoolean("faraway.throughput")) {
            var server=client.getSingleplayerServer();
            if(server!=null)values.put("seed",Long.toString(server.overworld().getSeed()));
            values.put("exactSeedSurface",Boolean.toString(Boolean.getBoolean("faraway.exactSeedSurface")));
            values.put("minLod",Integer.toString(LodSettings.get().minLodVisible()));
            values.put("maxLod",Integer.toString(LodSettings.get().maxLodVisible()));
            values.put("lodRadiusChunks",Integer.toString(LodSettings.MAX_RENDER_DISTANCE));
            if(uniqueUploadsByLod!=null)values.put("uniqueUploadsByLod",java.util.Arrays.toString(uniqueUploadsByLod));
        }
        values.put("tileCells","32");
        values.put("tileBudget","4096");
        values.put("sampler","vanilla-26.3-early-surface-1");
        values.put("batchProbe",Boolean.toString(Boolean.getBoolean("faraway.batchProbe")));
        values.put("gpuBudgetBytes",Long.toString(LodSettings.get().vramBudgetBytes()));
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
