package dev.faraway.k7q4m9.diagnostics;

import dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.DrawCallWindow;
import dev.faraway.k7q4m9.diagnostics.AdvancedRenderTiming.RollingTimingWindow;
import dev.faraway.k7q4m9.diagnostics.FrameRecorder.GameFpsRecorder;
import dev.faraway.k7q4m9.diagnostics.RenderProfile.TimingWindow;

import dev.faraway.k7q4m9.lod.generation.StagedLodRefinement;
import dev.faraway.k7q4m9.lod.generation.TileTransitions;
import dev.faraway.k7q4m9.lod.tiles.TileKey;

/** Focused acceptance checks; no game, GPU or timing-sensitive sleeps. */
public final class CoreCheck {
    public static void main(String[] args) throws Exception {
        checkMemorySettingsMigration();
        checkTimingWindows();
        checkPageDiagnostics();
        checkIndependentRanges();
        checkRenderGeometryAndVisibility();
        checkLodPlanning();
        checkIdleRefinements();
        checkSchedulerInputs();
        checkFreecam();
        checkWorldGeneration();
        checkTileTransitions();
        checkP0CoveragePriority();
        checkStagedRefinement();
        checkDualPlans();
        checkFrameRecording();
        checkMemoryBudgets();
        System.out.println("FarAway core checks passed");
    }

    private static void checkStagedRefinement() {
        var coarse=new TileKey(0,0,1<<18);
        var target=new TileKey(3,5,1<<10,1<<9); // 16 samples per side, 16,384 blocks.
        var bridge=new TileKey(0,0,1<<14,1<<13);
        require(StagedLodRefinement.chain(coarse.spacing(),target).equals(java.util.List.of(bridge)),"LOD18 -> LOD10 with 16 samples must first generate LOD14 over one complete coarse cell");
        var tiny=new TileKey(0,0,4,2);
        var chain=StagedLodRefinement.chain(coarse.spacing(),tiny);
        require(chain.stream().map(k->Integer.numberOfTrailingZeros(k.spacing())).toList().equals(java.util.List.of(14,10,6)),"Large jumps must build only the required nested chain");
        require(StagedLodRefinement.chain(256,new TileKey(0,0,32,1)).size()==3,"Single-sample targets must still make bounded progress using bridges of at least two samples");
        require(StagedLodRefinement.chain(1024,target).isEmpty(),"Targets at least as wide as the old sample need no bridge");
        var negative=new TileKey(-1,-1,1<<10,1<<9);
        require(StagedLodRefinement.chain(1<<18,negative).equals(java.util.List.of(new TileKey(-1,-1,1<<14,1<<13))),"Negative bridge positions must use floor division");
        var stages=new StagedLodRefinement();var previous=java.util.List.of(TileTransitions.Drawable.full(coarse));
        var cached=new java.util.HashSet<>(java.util.Set.of(coarse,target));
        var pending=stages.update(java.util.Set.of(target),previous,cached);
        require(pending.blocked().contains(target)&&pending.owners().keySet().equals(java.util.Set.of(bridge)),"Even cached final geometry must wait for its mandatory bridge");
        cached.add(bridge);
        var ready=stages.update(java.util.Set.of(target),previous,cached);
        require(ready.blocked().isEmpty()&&ready.bridges().contains(bridge)&&ready.owners().keySet().equals(java.util.Set.of(target)),"Only a GPU-resident bridge unlocks the next stage");
        var resolved=TileTransitions.resolveDual(java.util.Set.of(coarse),java.util.Set.of(target),java.util.Set.of(coarse),cached,java.util.Set.of(),ready.bridges());
        require(resolved.stream().anyMatch(d->d.key().equals(target))&&resolved.stream().anyMatch(d->d.key().equals(bridge)),"The bridge must remain around the final tile rather than clipping a fraction out of the original sample");
        long area=0,bridgeArea=0;
        for(var draw:resolved)for(var c:draw.clips()) {
            long a=(long)(c.maxX()-c.minX())*(c.maxZ()-c.minZ());area+=a;
            if(draw.key().equals(bridge))bridgeArea+=a;
            if(draw.key().equals(coarse))require(c.minX()>=bridge.blocks()||c.minZ()>=bridge.blocks(),"No original coarse geometry may remain inside the replaced cell");
        }
        require(area==(long)coarse.blocks()*coarse.blocks()&&bridgeArea==(long)bridge.blocks()*bridge.blocks()-(long)target.blocks()*target.blocks(),"Cell replacement must preserve exact area and leave the bridge's remaining cells visible");
        var sibling=new TileKey(4,5,1<<10,1<<9);
        var shared=new StagedLodRefinement().update(java.util.Set.of(target,sibling),previous,java.util.Set.of(coarse));
        require(shared.owners().size()==1&&shared.owners().get(bridge).equals(java.util.Set.of(target,sibling)),"Neighbouring goals must share one bridge and retain both priority owners");
        var serial=new StagedLodRefinement();var held=new java.util.HashSet<>(java.util.Set.of(coarse,tiny));
        for(int i=0;i<chain.size();i++) {
            var step=serial.update(java.util.Set.of(tiny),previous,held);
            require(step.blocked().contains(tiny)&&step.owners().keySet().equals(java.util.Set.of(chain.get(i))),"Downstream work must not run before the next mandatory bridge is GPU ready");
            held.add(chain.get(i));
        }
        require(serial.update(java.util.Set.of(tiny),previous,held).blocked().isEmpty(),"The final goal must unlock after the complete chain");
        require(serial.update(java.util.Set.of(),previous,held).owners().isEmpty(),"A replaced camera plan must release obsolete bridge dependencies");
        var away=java.util.List.of(new TileTransitions.Drawable(coarse,java.util.List.of(new TileTransitions.Clip(1<<18,0,2<<18,1<<18))));
        require(new StagedLodRefinement().update(java.util.Set.of(target),away,java.util.Set.of(coarse)).goals()==0,"Only actual coarse ownership clips may seed refinement, not a tile's hidden footprint");
        var smallSource=new TileKey(0,0,1<<13,1<<8);
        var smallGoal=new TileKey(0,0,1<<6,1<<5);
        var inside=java.util.List.of(new TileTransitions.Drawable(smallSource,java.util.List.of(new TileTransitions.Clip(0,0,2048,8192))),new TileTransitions.Drawable(coarse,java.util.List.of(new TileTransitions.Clip(2048,0,4096,8192))));
        var expanded=new StagedLodRefinement().update(java.util.Set.of(smallGoal),inside,java.util.Set.of(coarse,smallSource));
        require(expanded.owners().keySet().stream().allMatch(k->k.blocks()==1<<18),"A bridge touching a coarser neighbouring owner must expand to cover a complete cell there too");
    }

    private static void checkIdleRefinements() {
        var source=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2);
        var finer=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1,2);
        var roots=java.util.Set.of(source);
        var planner=new dev.faraway.k7q4m9.lod.planning.DirectLodPlanner(new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(0,4,0));
        float scale=(float)(2*(2/1.9)/1024);
        var matrix=new org.joml.Matrix4f().zero().m00(scale).m21(scale).m33(1);
        planner.setProjection(new dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod(matrix,0,0,0,0,1024,1024));
        planner.setHistory(roots,6,10);
        var held=planner.plan(roots,0,0,0,-64,320,1024,70,2,128);
        require(held.leaves().equals(roots)&&held.refinements().equals(java.util.Map.of(source,finer)),"A real hysteresis hold must keep P0 and offer one finer same-footprint P1 tile");
        var accepted=held.acceptRefinement(source,finer);
        require(accepted.leaves().equals(java.util.Set.of(finer))&&accepted.refinements().isEmpty()&&accepted.nearestFirst().equals(java.util.List.of(finer)),"A ready P1 refinement must replace its source in the accepted plan");
        require(held.acceptRefinement(source,source)==held,"Only an offered finer replacement may be committed");
        var limited=planner.plan(java.util.Set.of(source,new dev.faraway.k7q4m9.lod.tiles.TileKey(1,0,4)),0,0,0,-64,320,1024,70,2,2);
        require(limited.budgetLimited()&&limited.refinements().isEmpty(),"Unresolved normal planning must suppress speculative P1 demand");
        planner.setHistory(accepted.leaves(),6,10);
        var stable=planner.plan(roots,0,0,0,-64,320,1024,70,2,128);
        require(stable.refinements().isEmpty()&&stable.leaves().stream().allMatch(k->k.spacing()==1),"Accepted P1 detail must survive the next plan without oscillation");
        planner.setHistory(roots,6,0);
        require(planner.plan(roots,0,0,0,-64,320,1024,70,2,128).refinements().isEmpty(),"Disabled upper tolerance must not invent held-back work");
        planner.setHistory(java.util.Set.of(finer),6,10);
        var coarseMatrix=new org.joml.Matrix4f().zero().m00((float)(4/2.05/1024)).m21((float)(4/2.05/1024)).m33(1);
        planner.setProjection(new dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod(coarseMatrix,0,0,0,0,1024,1024));
        require(planner.plan(roots,0,0,0,-64,320,1024,70,2,128).refinements().isEmpty(),"Hysteresis blocking coarsening must never schedule a P1 coarsening");
        planner.setHistory(roots,6,10);
        planner.setProjection(null);
        require(planner.plan(roots,0,0,0,-64,320,1024,70,2,128).refinements().isEmpty(),"Distance planning without hysteresis must not create P1 work");
        var secondary=java.util.Map.of(finer,source);
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.workPriority(source,roots,secondary)==0
            &&dev.faraway.k7q4m9.lod.generation.TileScheduler.workPriority(finer,roots,secondary)==1,
            "Normal planned work must outrank held-back refinements");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.workPriority(finer,java.util.Set.of(finer),secondary)==0,
            "The same in-flight TileKey must promote to P0 when the normal plan requests it");
        var demand=new java.util.HashSet<>(java.util.Set.of(finer));demand.addAll(secondary.keySet());
        require(demand.size()==1,"P0 and P1 demand for one key must share one entry");
    }

    private static void checkIndependentRanges() {
        var a=new dev.faraway.k7q4m9.render.AdaptiveBuffer.Ranges();
        require(a.allocate(10)==0 && a.allocate(20)==10 && a.allocate(30)==30,"Ranges must allocate consecutive offsets");
        a.release(10,20);require(a.required(15)==60 && a.allocate(15)==10 && a.largestHole()==5,"A reused range must split its unused remainder without extending the buffer");
        a.release(10,15);a.release(30,30);require(a.end()==10,"Adjacent free ranges must coalesce and return the free tail");
        a.release(0,10);require(a.end()==0 && a.largestHole()==0,"Empty allocators must return to zero without stranded holes");
        boolean rejected=false;try{a.release(0,10);}catch(IllegalArgumentException invalid){rejected=true;}require(rejected,"Released tail ranges must not be released twice");
    }

    private static void checkPageDiagnostics() {
        var fresh=new RenderProfile.PageStats.Usage(1600,0,java.util.List.of(new RenderProfile.PageStats.Resource("vertices",100,0,0,0,0)));
        var full=new RenderProfile.PageStats.Usage(1600,1,java.util.List.of(new RenderProfile.PageStats.Resource("vertices",100,100,100,100,0)));
        var holes=new RenderProfile.PageStats.Usage(1600,2,java.util.List.of(new RenderProfile.PageStats.Resource("vertices",100,100,40,40,30)));
        var stats=new RenderProfile.PageStats("water");
        stats.opened(new long[]{50},java.util.List.of(full),fresh,false);
        String capacity=stats.report(java.util.List.of(full));
        require(capacity.contains("tailBlockedPages=[vertices=1]") && capacity.contains("fragmentedPages=0 distributedFree=false"),"A full page must report exhausted capacity rather than fragmentation");
        stats.opened(new long[]{50},java.util.List.of(holes),fresh,true);stats.budgetFailed();
        String fragmented=stats.report(java.util.List.of(holes,fresh));
        require(fragmented.contains("fragmentedPages=1 distributedFree=true") && fragmented.contains("budgetReducedInterval=1 budgetFailuresInterval=1") && fragmented.contains("holes=60.0%"),"Scattered free space and smaller budget-constrained allocations must remain distinguishable");
        require(stats.report(java.util.List.of()).contains("opensTotal=2 opensInterval=0 budgetReducedInterval=0 budgetFailuresInterval=0"),"Periodic reports must reset interval counts without losing lifetime opens");
    }

    private static void checkTimingWindows() {
        var rollingTiming=new RollingTimingWindow();
        rollingTiming.add(0,100);rollingTiming.add(500_000_000L,300);
        require(rollingTiming.average(999_999_999L)==200,"One-second timing mean must include each sample exactly once");
        require(rollingTiming.average(1_000_000_000L)==300,"Timing mean must drop samples one second old");
        require(Double.isNaN(rollingTiming.average(1_500_000_000L)),"Empty timing windows must report unavailable rather than a stale average");
        rollingTiming.clear();for(int i=0;i<600;i++)rollingTiming.add(i,7);
        require(rollingTiming.average(600)==7,"High-FPS timing windows must grow while preserving samples");
        var tenSecondTiming=new RollingTimingWindow(10_000_000_000L);tenSecondTiming.add(0,100);tenSecondTiming.add(5_000_000_000L,300);
        require(tenSecondTiming.average(9_999_999_999L)==200 && tenSecondTiming.average(10_000_000_000L)==300,"Ten-second mean must use its own sliding boundary");
        var tenSecondCalls=new DrawCallWindow(10_000_000_000L);tenSecondCalls.add(0,10);tenSecondCalls.add(5_000_000_000L,20);
        require(tenSecondCalls.sum(9_999_999_999L)==30 && tenSecondCalls.sum(10_000_000_000L)==20,"Ten-second call total must expire without scaling or bucket resets");
        var callWindow=new DrawCallWindow();
        callWindow.add(0,10);callWindow.add(500_000_000L,20);
        require(callWindow.sum(999_999_999L)==30,"Draw call/s must total every frame in the trailing second");
        require(callWindow.sum(1_000_000_000L)==20,"Calls exactly one second old must leave the window");
        callWindow.add(1_100_000_000L,5);
        require(callWindow.sum(1_500_000_000L)==5,"Window must slide continuously rather than resetting in one-second buckets");
        callWindow.clear();for(int i=0;i<600;i++)callWindow.add(i,1);
        require(callWindow.sum(600)==600,"Sliding counter must grow without losing high-FPS frame counts");
        require(callWindow.sum(1_000_001_000L)==0,"Expired frames must not remain in the total");

        require(RenderProfile.INSTANCE!=null,"Render profiler must initialize without a game or GPU context");
        RenderProfile.INSTANCE.reset();
        var diagnostics=new Diagnostics.Window();
        for(int i=1;i<=1100;i++)diagnostics.add(i);
        var tail=diagnostics.summary();
        require(tail.count()==1000&&tail.average()==600.5&&tail.p95()==1050&&tail.p99()==1090&&tail.p999()==1099,"Diagnostics must use the last 1000 observations for all statistics");
        diagnostics.add(-1);require(diagnostics.summary().count()==1000&&diagnostics.summary().average()==600.5,"Invalid results must not enter timing distributions");
        Diagnostics.configure(true,60);Diagnostics.record(Diagnostics.Metric.PREPARATION,123);
        var ready=new java.util.concurrent.CountDownLatch(1);Diagnostics.offerHud(ready::countDown);
        try{require(ready.await(2,java.util.concurrent.TimeUnit.SECONDS),"Diagnostics worker must publish without render-thread participation");}catch(InterruptedException e){throw new AssertionError(e);}
        require(Diagnostics.snapshot().get(Diagnostics.Metric.PREPARATION).count()==1,"Worker snapshot must contain recorded samples");
        Diagnostics.configure(true,30);var refreshed=new java.util.concurrent.CountDownLatch(1);Diagnostics.offerHud(refreshed::countDown);
        try{require(refreshed.await(2,java.util.concurrent.TimeUnit.SECONDS),"Changing diagnostics Hz must keep publishing");}catch(InterruptedException e){throw new AssertionError(e);}
        require(Diagnostics.snapshot().get(Diagnostics.Metric.PREPARATION).count()==1,"Changing update Hz must preserve timing history");
        Diagnostics.configure(false,5);Diagnostics.record(Diagnostics.Metric.PREPARATION,999);
        require(!Diagnostics.enabled()&&Diagnostics.snapshot().values().isEmpty(),"Disabled diagnostics must stop recording and invalidate old snapshots");
        Diagnostics.configure(true,5);
        var window=new TimingWindow(3);
        for(long value:new long[]{1,2,3,100}) window.add(value);
        var windowSummary=window.summary();
        require(windowSummary.count()==4 && windowSummary.retained()==3 && windowSummary.meanNs()==35 && windowSummary.maxNs()==100 && windowSummary.p50Ns()==3 && windowSummary.p95Ns()==100 && windowSummary.p99Ns()==100,"Timing averages and percentiles must use the same retained window");
        window.clear(); require(window.summary().count()==0 && window.summary().p99Ns()==0,"Cleared timing windows must not retain previous-session samples");

        var timings=new dev.faraway.k7q4m9.diagnostics.LodTimingStats();
        timings.record(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2,1),150_000_000L);
        timings.record(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2,2),400_000_000L);
        timings.record(2,256,200_000_000L);
        var timing=timings.snapshot()[1];
        require(timing.detail()==2 && timing.tileCount()==3 && timing.sectorCount()==6 && timing.averageMsPerSector()==150
            && Math.abs(timing.cumulativeSeconds()-.75)<.00001,"Each tile contributes one normalized sample to the average");
        timings.record(1,64,7_000_000L);
        require(timings.snapshot()[0].sectorCount()==.25 && timings.snapshot()[0].averageMsPerSector()==28
            && Math.abs(timings.snapshot()[1].cumulativeSeconds()-.757)<.00001,"Fractional sectors and raw cumulative time must be preserved");
        var nextFrame=new dev.faraway.k7q4m9.diagnostics.LodTimingStats(); nextFrame.record(2,256,3_000_000L);
        require(nextFrame.snapshot()[0].tileCount()==0 && nextFrame.snapshot()[1].tileCount()==1 && nextFrame.snapshot()[1].averageMsPerSector()==3
            && Math.abs(nextFrame.snapshot()[1].cumulativeSeconds()-.003)<.00001,"Only tiles supplied for the current frame may contribute");
    }

    private static void checkRenderGeometryAndVisibility() {
        var key=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1);
        for(int face=0;face<6;face++){
            var writer=new dev.faraway.k7q4m9.lod.mesh.QuadEncoder(key);
            int[] colors={0x07112233,0x07445566,0x07778899,0x07aabbcc};
            writer.quad(face,32,62.889f,16,4,2,8,colors[0],colors[1],colors[2],colors[3]);
            var mesh=writer.finish(key,new byte[0],new byte[0],62,65);
            require(mesh.quadCount()==1&&mesh.packed().getFirst().records().length==8,"Every face must be emitted directly as one eight-byte record");
            var batch=mesh.packed().getFirst();var palette=batch.appearances().getFirst();
            require(palette.a()==colors[0]&&palette.b()==colors[1]&&palette.c()==colors[2]&&palette.d()==colors[3],"All four corner colors must survive direct encoding");
            require(((java.nio.ByteBuffer.wrap(batch.records()).order(java.nio.ByteOrder.nativeOrder()).getLong()>>>45)&7)==face,"Face direction must survive encoding");
        }
        var faceVertices=java.nio.ByteBuffer.allocate(3*16).order(java.nio.ByteOrder.nativeOrder());
        for(float[] point:new float[][]{{-100,7,-100},{-100,7,-99},{-99,7,-100}})faceVertices.putFloat(point[0]).putFloat(point[1]).putFloat(point[2]).putInt(-1);
        faceVertices.flip();
        var faceRuns=dev.faraway.k7q4m9.lod.mesh.MeshUpload.FaceSelection.pack(faceVertices,new int[]{0,1,2,0,2,1});
        require(faceRuns.indices().length==6 && faceRuns.runs().size()==2,"Face grouping must preserve both triangle windings and shared vertices");
        require(faceRuns.runs().stream().filter(r->r.visible(-100,8,-100)).mapToInt(r->r.count()).sum()==3,"Camera above a face must select only its upward winding");
        require(faceRuns.runs().stream().filter(r->r.visible(-100,6,-100)).mapToInt(r->r.count()).sum()==3,"Camera below a face must select only its downward winding");
        var anchor=new net.minecraft.world.phys.Vec3(-100,8,-100);
        require(faceRuns.runs().stream().filter(r->r.visible(anchor.x,anchor.y,anchor.z)).findFirst().orElseThrow().y()>0,"Face selection must use the supplied camera anchor");

        var mutableModel=new org.joml.Matrix4f().translation(10,0,0);
        var mutableTexture=new org.joml.Matrix4f();
        var mutableOffset=new org.joml.Vector3f(1,0,0);
        var mutableColor=new org.joml.Vector4f(1,1,1,1);
        var firstUniform=dev.faraway.k7q4m9.render.PreviewRenderer.UniformTransforms.snapshot(mutableModel,mutableColor,mutableOffset,mutableTexture);
        mutableModel.translation(20,0,0); mutableOffset.set(2,0,0); mutableTexture.translation(3,0,0); mutableColor.set(0,0,0,1);
        var secondUniform=dev.faraway.k7q4m9.render.PreviewRenderer.UniformTransforms.snapshot(mutableModel,mutableColor,mutableOffset,mutableTexture);
        require(firstUniform.modelView().m30()==10 && firstUniform.modelOffset().x()==1 && firstUniform.textureMatrix().m30()==0 && firstUniform.colorModulator().x()==1 && !firstUniform.equals(secondUniform),"Uniform cache snapshots must preserve each region despite reuse of mutable inputs");

        require(dev.faraway.k7q4m9.render.PreviewRenderer.LodColors.forSpacing(1)==0x0000ff && dev.faraway.k7q4m9.render.PreviewRenderer.LodColors.forSpacing(262144)==0x0000ff,"LOD colors must cover D0 through D18");

        var view=new org.joml.Matrix4f();
        require(dev.faraway.k7q4m9.render.TileVisibility.entirelyBehind(new net.minecraft.world.phys.AABB(-1,-1,5,1,1,10),0,0,0,view),"Tiles entirely behind the camera must be culled");
        require(!dev.faraway.k7q4m9.render.TileVisibility.entirelyBehind(new net.minecraft.world.phys.AABB(-1,-1,-10,1,1,-5),0,0,0,view),"Tiles in front of the camera must remain visible");
        require(!dev.faraway.k7q4m9.render.TileVisibility.entirelyBehind(new net.minecraft.world.phys.AABB(-1,-1,-1,1,1,10),0,0,0,view),"Tiles crossing the camera plane must remain visible");
        view.rotationY((float)Math.PI);
        require(dev.faraway.k7q4m9.render.TileVisibility.entirelyBehind(new net.minecraft.world.phys.AABB(-1,-1,-10,1,1,-5),0,0,0,view),"Camera rotation must reverse the culling direction");
        var clip=new org.joml.Matrix4f().perspective((float)Math.toRadians(70),16f/9,.05f,1000f);
        require(dev.faraway.k7q4m9.render.TileVisibility.intersectsScreen(new net.minecraft.world.phys.AABB(-1,-1,-10,1,1,-5),0,0,0,clip),"A forward tile must contribute to visible HUD statistics");
        require(!dev.faraway.k7q4m9.render.TileVisibility.intersectsScreen(new net.minecraft.world.phys.AABB(100,-1,-10,110,1,-5),0,0,0,clip),"Tiles outside the screen must not contribute to HUD statistics");
        var edgeClip=new org.joml.Matrix4f().perspective((float)Math.toRadians(90),1,.05f,90_000_000f);
        var leftEdge=new net.minecraft.world.phys.AABB(-11,-1,-10,-9,1,-9);
        var rightEdge=new net.minecraft.world.phys.AABB(9,-1,-10,11,1,-9);
        require(dev.faraway.k7q4m9.render.TileVisibility.touchesHorizontalBoundary(leftEdge,0,0,0,edgeClip),"Left boundary tiles need outlines");
        require(dev.faraway.k7q4m9.render.TileVisibility.touchesHorizontalBoundary(rightEdge,0,0,0,edgeClip),"Right boundary tiles need outlines");
        require(!dev.faraway.k7q4m9.render.TileVisibility.touchesHorizontalBoundary(new net.minecraft.world.phys.AABB(-1,-1,-10,1,1,-9),0,0,0,edgeClip),"Interior tiles must not be outlined");
        require(!dev.faraway.k7q4m9.render.TileVisibility.touchesHorizontalBoundary(new net.minecraft.world.phys.AABB(-1,9,-10,1,11,-9),0,0,0,edgeClip),"Top boundary alone must not produce side outlines");
        require(!dev.faraway.k7q4m9.render.TileVisibility.touchesHorizontalBoundary(new net.minecraft.world.phys.AABB(100,-1,-10,110,1,-9),0,0,0,edgeClip),"Fully outside tiles must not be outlined");
        var edgeOrigin=new net.minecraft.world.phys.Vec3(29_999_000,1000,-29_999_000);
        require(dev.faraway.k7q4m9.render.TileVisibility.touchesHorizontalBoundary(leftEdge.move(edgeOrigin),edgeOrigin.x,edgeOrigin.y,edgeOrigin.z,edgeClip),"Boundary tests must preserve precision near world limits");
        var edgeA=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1,2);
        var edgeB=new dev.faraway.k7q4m9.lod.tiles.TileKey(2,0,1,1);
        var edgeC=new dev.faraway.k7q4m9.lod.tiles.TileKey(2,1,1,1);
        var footprint=new dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges(java.util.List.of(edgeA,edgeB,edgeC));
        require(!footprint.hasExposedEdge(edgeA,dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges.POS_X),"Interior A must not be outlined when smaller B/C neighbours cover its outward edge");
        require(footprint.hasExposedEdge(edgeB,dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges.POS_X)&&footprint.hasExposedEdge(edgeC,dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges.POS_X),"Only outer B/C tiles should be outlined");
        var partialFootprint=new dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges(java.util.List.of(edgeA,edgeB));
        require(partialFootprint.hasExposedEdge(edgeA,dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges.POS_X),"A partially uncovered tile is still on the actual boundary");
        var smallEdge=new dev.faraway.k7q4m9.lod.tiles.TileKey(1,0,1,1);
        var bigNeighbour=new dev.faraway.k7q4m9.lod.tiles.TileKey(1,0,1,2);
        require(!new dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges(java.util.List.of(smallEdge,bigNeighbour)).hasExposedEdge(smallEdge,dev.faraway.k7q4m9.render.TileVisibility.TileFootprintEdges.POS_X),"A larger neighbour must cover a smaller tile edge");
        var lookingUp=new org.joml.Matrix4f().perspective((float)Math.toRadians(70),16f/9,.05f,1000f).rotateX((float)-Math.PI/2);
        require(!dev.faraway.k7q4m9.render.TileVisibility.intersectsScreen(new net.minecraft.world.phys.AABB(-5,-100,-10,5,-90,-5),0,0,0,lookingUp),"Terrain below a camera looking upward must be outside the screen");
    }

    private static void checkSchedulerInputs() throws Exception {
        var limits=dev.faraway.k7q4m9.client.LodSettings.SchedulerOptions.DEFAULT;
        var base=schedulerCamera(0,0,70,1920);
        require(base.trigger(null,limits).equals("Initial"),"First valid camera must request a plan");
        require(base.trigger(base,limits)==null,"An unchanged camera must not request work");
        require(schedulerCamera(15,1,76,1920).trigger(base,limits)==null,"Sub-threshold movement, rotation and FOV must accumulate from the accepted camera");
        require(schedulerCamera(16,0,70,1920).trigger(base,limits).equals("Position"),"Accumulated movement must trigger at the threshold");
        require(schedulerCamera(0,2,70,1920).trigger(base,limits).equals("Rotation"),"Rotation must use camera directions, including yaw wrapping");
        require(schedulerCamera(0,-179,70,1920).trigger(schedulerCamera(0,179,70,1920),limits).equals("Rotation"),"Rotation across the yaw seam must use the short angle");
        require(schedulerCamera(0,0,77,1920).trigger(base,limits).equals("FOV"),"FOV threshold must be relative to the accepted field of view");
        require(schedulerCamera(0,0,70,1280).trigger(base,limits).equals("Viewport / projection"),"Resolution changes must force a plan even without camera movement");
        var zero=new dev.faraway.k7q4m9.client.LodSettings.SchedulerOptions(0,0,0,1,4);
        require(base.trigger(base,zero)==null && schedulerCamera(.01,0,70,1920).trigger(base,zero)!=null,"Zero thresholds must react to real changes without continuously replanning an unchanged camera");
        var imprecise=new dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Camera(0,100,0,.1f,.2f,-.9f,1920,1080,70,null);
        require(imprecise.trigger(imprecise,zero)==null,"Float rotation matrices must not trigger zero-threshold replanning when unchanged");
        var key=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1);
        var keys=new java.util.HashSet<dev.faraway.k7q4m9.lod.tiles.TileKey>();keys.add(key);var progress=new int[19][2];progress[0][0]=1;
        var snapshot=new dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot(1,keys,keys,keys,null,0,0,0,false,0,0,0,0,progress,dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Diagnostics.EMPTY,new java.util.ArrayList<>(keys),java.util.List.of(),java.util.List.of(),keys,keys);
        keys.clear();progress[0][0]=9;snapshot.progress()[0][0]=7;
        require(snapshot.drawn().contains(key) && snapshot.drawableKeys().contains(key) && snapshot.progress()[0][0]==1,"Published snapshots must not change through caller-owned sets or progress arrays");
        try(var coordinator=new dev.faraway.k7q4m9.lod.planning.TileCoordinator()) {
            var completion=new java.util.concurrent.CompletableFuture<dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.Plan>();
            coordinator.executeSerial(()->{
                try {completion.complete(coordinator.updateOwned(0,100,0,-64,320,2,32,70,4,dev.faraway.k7q4m9.client.LodSettings.defaults(),new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(0,4,0)));}
                catch(Throwable failure){completion.completeExceptionally(failure);}
            },0);
            require(!completion.get(5,java.util.concurrent.TimeUnit.SECONDS).leaves().isEmpty(),"Scheduler-owned planning must execute directly without waiting on its own executor");
        }
    }
    private static dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Camera schedulerCamera(double x,double yaw,double fov,int width) {
        double angle=Math.toRadians(yaw);
        return new dev.faraway.k7q4m9.lod.generation.SchedulerSnapshot.Camera(x,100,0,Math.sin(angle),0,-Math.cos(angle),width,1080,fov,null);
    }

    private static void checkLodPlanning() {
        var siblings=java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(-2,-2,2),new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,-2,2),new dev.faraway.k7q4m9.lod.tiles.TileKey(-2,-1,2),new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,-1,2));
        var merged=dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.coalesceSameLod(siblings,64);
        require(merged.equals(java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,-1,2,4))),"Sibling coalescing must preserve LOD and cover the same negative-coordinate region");
        require(dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.coalesceSameLod(siblings,32).equals(siblings),"Coalescing must respect the per-tile sample limit");
        var incomplete=new java.util.HashSet<>(siblings);incomplete.remove(new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,-1,2));
        require(dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.coalesceSameLod(incomplete,64).equals(incomplete),"Incomplete quads must not introduce uncovered terrain");
        var disabledScatter=new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(100,4,0,-50,50,1,false);
        require(dev.faraway.k7q4m9.lod.planning.LodScatter.selectLod(disabledScatter,new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1),8)==3 && dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(disabledScatter,new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1))==1,"Disabled noise must select base LOD without scatter");

        require(dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.hysteresisLevel(1.6,1,20,30)==1,"Upper tolerance must retain two-block spacing at 2.5px for a 2px target");
        require(dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.hysteresisLevel(1.5,1,20,30)==0,"Upper tolerance must refine when two-block spacing exceeds 2.6px");
        require(dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.hysteresisLevel(2.4,0,20,30)==0,"Lower tolerance must reject a coarser candidate above 1.6px");
        require(dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.hysteresisLevel(2.6,0,20,30)==1,"Lower tolerance must permit a coarser candidate below 1.6px");
        var planRoots=java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1));
        var planRequest=new dev.faraway.k7q4m9.lod.planning.TileCoordinator.Request(planRoots,0,100,0,-64,320,1080,70,2,128,4096,new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(0,4,0),null,20,30);
        try(var syncPlanning=new dev.faraway.k7q4m9.lod.planning.TileCoordinator();var backgroundPlanning=new dev.faraway.k7q4m9.lod.planning.TileCoordinator()) {
            var expectedPlan=syncPlanning.update(planRequest,false,5);
            require(backgroundPlanning.update(planRequest,true,5)==null,"Async first request must defer acceptance until completion is polled");
            dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.Plan asyncPlan=null;
            long deadline=System.nanoTime()+5_000_000_000L;
            while(asyncPlan==null && System.nanoTime()<deadline) { java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);asyncPlan=backgroundPlanning.update(planRequest,true,5); }
            require(expectedPlan.equals(asyncPlan),"Background and synchronous planning must publish the same immutable plan");
        }
        var lodSeven=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,128);
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.adaptiveVariants(java.util.Set.of(lodSeven),0,18,7).size()==2,"Configurable Adaptive Max LOD must allow LOD seven variants");
        var projectionMatrix=new org.joml.Matrix4f().perspective((float)Math.toRadians(70),1920f/1080,.05f,90_000_000);
        var screenLod=new dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod(projectionMatrix,0,16,0,0,1920,1080);
        var centerTile=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,-4,1);
        var edgeTile=new dev.faraway.k7q4m9.lod.tiles.TileKey(2,-4,1);
        require(screenLod.allowed(edgeTile,2,100)<screenLod.allowed(centerTile,2,100),"Screen-edge footprints must select finer samples than center footprints at equal depth");
        require(screenLod.allowed(centerTile,4,100)==2*screenLod.allowed(centerTile,2,100),"Sample Spacing must scale the projected allowance");
        require(screenLod.allowed(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,4,1),2,123)==123,"Behind-camera tiles must retain the radial fallback");
        require(screenLod.allowed(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,-1,1),2,123)==0,"Near-eye intersections must select full detail without invalid arithmetic");
        var adaptiveKey=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,8,1);
        var adaptive=dev.faraway.k7q4m9.lod.generation.TileScheduler.adaptiveVariants(java.util.Set.of(adaptiveKey),0,18);
        require(adaptive.equals(java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,4,1),new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,16,1))),"Adaptive variants must preserve footprint and prepare exactly adjacent LODs");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.adaptiveVariants(java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1)),0,18).size()==1,"LOD zero must only prefetch one coarser variant");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.adaptiveVariants(java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,128)),0,18).isEmpty(),"LOD seven must not recursively prepare variants");
        var outlineTarget=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1,2);
        var outlineSquares=java.util.List.of(new dev.faraway.k7q4m9.render.TileOutlines.Square(outlineTarget,0));
        var displayedChildren=new java.util.HashSet<dev.faraway.k7q4m9.lod.tiles.TileKey>();
        for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++)displayedChildren.add(new dev.faraway.k7q4m9.lod.tiles.TileKey(dx,dz,1,1));
        require(dev.faraway.k7q4m9.render.TileOutlines.pendingOnly(outlineSquares,displayedChildren.stream().map(TileTransitions.Drawable::full).toList()).isEmpty(),"All displayed same-LOD children must hide their target outline");
        displayedChildren.remove(new dev.faraway.k7q4m9.lod.tiles.TileKey(1,1,1,1));
        require(dev.faraway.k7q4m9.render.TileOutlines.pendingOnly(outlineSquares,displayedChildren.stream().map(TileTransitions.Drawable::full).toList()).size()==1,"Partial target coverage must retain the outline");
        require(dev.faraway.k7q4m9.render.TileOutlines.pendingOnly(outlineSquares,java.util.List.of(TileTransitions.Drawable.full(new TileKey(0,0,2,2)))).size()==1,"A displayed different LOD must retain the target outline");
        require(dev.faraway.k7q4m9.render.TileOutlines.pendingOnly(outlineSquares,java.util.List.of(TileTransitions.Drawable.full(new TileKey(0,0,1,4)))).isEmpty(),"A larger displayed same-LOD tile must hide the outline");
        var clippedParent=new TileTransitions.Drawable(new TileKey(0,0,1,4),java.util.List.of(new TileTransitions.Clip(0,0,32,64)));
        require(dev.faraway.k7q4m9.render.TileOutlines.pendingOnly(outlineSquares,java.util.List.of(clippedParent)).size()==1,"A clipped same-LOD parent must not hide an incompletely covered goal");
        var outside=new TileTransitions.Drawable(new TileKey(0,0,1,4),java.util.List.of(new TileTransitions.Clip(64,0,128,128)));
        require(dev.faraway.k7q4m9.render.TileOutlines.pendingOnly(outlineSquares,java.util.List.of(outside)).size()==1,"Clipped area outside the goal must not count as coverage");
        var joined=java.util.List.of(clippedParent,TileTransitions.Drawable.full(new TileKey(1,0,1)),TileTransitions.Drawable.full(new TileKey(1,1,1)));
        require(dev.faraway.k7q4m9.render.TileOutlines.pendingOnly(outlineSquares,joined).isEmpty(),"Disjoint applied parent clips and children must jointly cover the target");

        var direct=new dev.faraway.k7q4m9.lod.planning.DirectLodPlanner();
        var independentTile=new dev.faraway.k7q4m9.lod.tiles.TileKey(-2,3,4,2);
        double scatter=dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(1234,independentTile);
        require(scatter>=0.925 && scatter<=1.075 && scatter==dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(1234,independentTile),"LOD scatter must be bounded and deterministic");
        require(scatter!=dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(4321,independentTile),"LOD scatter must depend on the world seed");
        var neutral=new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(0,4,0);
        var negative=new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(100,4,0);
        require(dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(neutral,independentTile)==1,"Zero strength must disable scatter");
        double negativeFactor=dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(negative,independentTile);
        require(negativeFactor>=0.5 && negativeFactor<=1.5,"Centered noise must use both sides of one");
        require(negativeFactor!=dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(100,4,1),independentTile),"Seed offset must change the fixed-seed pattern");
        require(negativeFactor!=dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(100,8,0),independentTile),"Scatter scale must change the sampled pattern");
        require(dev.faraway.k7q4m9.lod.planning.LodScatter.multiplier(new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(100,4,0,-25,-25),independentTile)==0.75,"Equal custom noise bounds must produce a constant multiplier");
        var early=new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(20,4,0,-50,-50,1);
        var late=new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(20,4,0,50,50,1);
        require(dev.faraway.k7q4m9.lod.planning.LodScatter.selectLod(early,independentTile,3.3)==2,"Dither must allow a coarser level inside the boundary");
        require(dev.faraway.k7q4m9.lod.planning.LodScatter.selectLod(late,independentTile,4.7)==1,"Dither must retain a finer level outside the boundary");
        require(dev.faraway.k7q4m9.lod.planning.LodScatter.selectLod(new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(0,4,0,-50,50,1),independentTile,3.3)==1,"Zero-strength dither must keep the sharp boundary");
        require(independentTile.blocks()==64 && independentTile.originX()==-128 && independentTile.spacing()==4,"Tile extent and LOD sampling must have independent identities");
        require(!independentTile.equals(new dev.faraway.k7q4m9.lod.tiles.TileKey(-2,3,4,4)),"Different tile sizes must not collide in caches");
        var previewEdges=dev.faraway.k7q4m9.render.TileOutlines.build(java.util.List.of(
            new dev.faraway.k7q4m9.render.TileOutlines.Square(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2),1),
            new dev.faraway.k7q4m9.render.TileOutlines.Square(new dev.faraway.k7q4m9.lod.tiles.TileKey(2,0,1),1),
            new dev.faraway.k7q4m9.render.TileOutlines.Square(new dev.faraway.k7q4m9.lod.tiles.TileKey(2,1,1),2)),0,18);
        require(previewEdges.stream().anyMatch(e -> !e.outer() && e.x1()==64 && e.z1()==32 && e.z2()==64),"LOD transition must follow the different-LOD section of an unequal-size boundary");
        require(previewEdges.stream().noneMatch(e -> e.x1()==64 && e.x2()==64 && e.z1()==0 && e.z2()==32),"Equal-LOD neighbours must not draw an interior boundary");

        var previewRoot=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,64);
        var actualPreviewPlan=direct.plan(java.util.Set.of(previewRoot),350,80,700,-64,320,1080,70,8,10000,100000);
        var previewSquares=dev.faraway.k7q4m9.render.TileOutlines.squares(actualPreviewPlan.leaves());
        require(previewSquares.size()==actualPreviewPlan.leaves().size()
            && previewSquares.stream().allMatch(square -> actualPreviewPlan.leaves().contains(square.region())
                && (1<<square.lod())==square.region().spacing()),
            "Preview must preserve each production tile's footprint and LOD");
        var levelsBySize=new java.util.HashMap<Integer,java.util.Set<Integer>>();
        for(var square:previewSquares) levelsBySize.computeIfAbsent(square.region().blocks(),ignored -> new java.util.HashSet<>()).add(square.lod());
        require(levelsBySize.values().stream().anyMatch(levels -> levels.size()>1),"Preview must allow different LOD colors for the same SOT");
        require(previewSquares.stream().allMatch(square -> square.lod()>=Integer.numberOfTrailingZeros(square.region().sizeSpacing())-1 && square.lod()<=Integer.numberOfTrailingZeros(square.region().sizeSpacing())+1),"Preview SOT must stay between 16 and 64 samples per side");
        require(dev.faraway.k7q4m9.render.TileOutlines.pendingOnly(previewSquares,actualPreviewPlan.leaves().stream().map(TileTransitions.Drawable::full).toList()).isEmpty(),"Fully displayed tiles must hide planned LOD outlines");

        var root=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,64);
        var roots=java.util.Set.of(root);
        var near=direct.plan(roots,16,100,16,0,320,1080,70,8,256);
        require(!near.leaves().contains(root) && !near.leaves().isEmpty(),"Near terrain must be planned directly at finer target levels");
        var high=direct.plan(roots,16,1_000_000,16,0,320,1080,70,8,256);
        require(high.leaves().size()==1 && high.leaves().iterator().next().sizeSpacing()==root.sizeSpacing() && high.leaves().iterator().next().spacing()>root.spacing(),"Altitude must permit a coarser LOD without changing tile size");
        var smallRadius=direct.plan(roots,16,100,16,0,320,1080,70,8,10000,128);
        var largeRadius=direct.plan(roots,16,100,16,0,320,1080,70,8,10000,512);
        require(!smallRadius.leaves().isEmpty() && largeRadius.leaves().size()>smallRadius.leaves().size(),"Render distance must bound the generation plan");
        require(smallRadius.leaves().stream().allMatch(k -> dev.faraway.k7q4m9.lod.planning.DirectLodPlanner.intersects(k,16,16,128)),"No planned leaf may be entirely outside render distance");
        require(smallRadius.leaves().stream().allMatch(inner -> largeRadius.leaves().stream().anyMatch(outer ->
            outer.spacing()==inner.spacing() && outer.originX()<=inner.originX() && outer.originZ()<=inner.originZ()
                && outer.originX()+outer.blocks()>=inner.originX()+inner.blocks()
                && outer.originZ()+outer.blocks()>=inner.originZ()+inner.blocks())),
            "Increasing distance must preserve inner coverage and sample spacing after coalescing");
        require(direct.plan(java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(-2,-2,64)),16,100,16,0,320,1080,70,8,10000,128).leaves().isEmpty(),"Roots outside render distance must not generate tiles");
        var limited=direct.plan(roots,16,100,16,0,320,1080,70,8,1);
        require(limited.budgetLimited() && limited.leaves().isEmpty() && limited.deferred().contains(root),"Budget-limited intermediate tiles must be deferred, not generated");
    }

    private static void checkFreecam() {
        var distanceMotion=new dev.faraway.k7q4m9.client.Freecam.Motion();
        require(distanceMotion.speed()==16 && distanceMotion.exponent()==0 && distanceMotion.multiplier()==1,"Freecam must start at exponent zero with a 16-block/s horizontal floor");
        require(distanceMotion.verticalSpeed()==32,"Vertical speed must apply 2^(x+2) to the eight-block base");
        distanceMotion.updateDistance(300,400);
        require(distanceMotion.speed()==125,"Horizontal distance must use 2^(x-2)");
        distanceMotion.scroll(1);
        require(Math.abs(distanceMotion.exponent()-0.05)<1e-9 && Math.abs(distanceMotion.speed()-500*Math.pow(2,0.05-2))<1e-9,"A wheel notch must add 0.05 to the exponent");
        distanceMotion.scroll(100);
        require(distanceMotion.exponent()==2 && distanceMotion.multiplier()==4,"Exponent must cap at 2");
        distanceMotion.scroll(-100);
        require(distanceMotion.exponent()==-2 && distanceMotion.multiplier()==0.25,"Exponent must floor at -2");
        distanceMotion.updateDistance(0,0);
        require(distanceMotion.speed()==16,"Horizontal speed floor must remain 16 blocks/s");
        distanceMotion.updateHeightDifference(-400);
        require(distanceMotion.verticalSpeed()==20 && distanceMotion.speed()==16,"Vertical speed must use the square root of absolute height difference independently");
        distanceMotion.updateHeightDifference(0);
        require(distanceMotion.verticalSpeed()==8,"Vertical base floor of eight must precede the multiplier");
        var verticalNear=new dev.faraway.k7q4m9.client.Freecam.Motion();
        var verticalFar=new dev.faraway.k7q4m9.client.Freecam.Motion();
        verticalNear.updateHeightDifference(10);verticalFar.updateHeightDifference(10);verticalFar.updateDistance(1000,1000);
        require(verticalNear.advance(0,0,1,0,0.1)[1]==verticalFar.advance(0,0,1,0,0.1)[1],"Horizontal distance must not affect actual vertical motion");
        var origin=new net.minecraft.world.phys.Vec3(0,100,0);
        var corners=java.util.List.of(new net.minecraft.world.phys.Vec3(-100,-100,100),new net.minecraft.world.phys.Vec3(100,-100,100),new net.minecraft.world.phys.Vec3(200,100,200),new net.minecraft.world.phys.Vec3(-200,100,200));
        var geometry=dev.faraway.k7q4m9.client.Freecam.Frustum.geometry(new dev.faraway.k7q4m9.client.Freecam.Frustum.Shape(origin,corners,java.util.List.of(),100,0,-30_000_000,30_000_000));
        var grid=geometry.wire();
        require(geometry.frameVertices()==32 && grid.size()>32,"Overlay frame and depth-tested strips must use disjoint draw ranges");
        var gridFirst=grid.get(36); var gridNext=grid.get(38); var gridNextTop=grid.get(39);
        require(Math.abs(gridFirst.x+100)<1e-8 && Math.abs(gridFirst.z-100)<1e-8,"Strip must start at the lower far-plane corner");
        require(Math.abs(gridFirst.distanceTo(gridNext)-(gridNextTop.y-gridNext.y))<1e-6,"Strip interval must match the taller line");
        for(int i=32;i<grid.size();i++) require(Math.abs(origin.x+grid.get(i).x)<=30_000_000.000001 && Math.abs(origin.z+grid.get(i).z)<=30_000_000.000001 && origin.y+grid.get(i).y<=1_000_000.000001,"Strip must remain within world and height limits");
        var downward=java.util.List.of(new net.minecraft.world.phys.Vec3(-50,-100,100),new net.minecraft.world.phys.Vec3(50,-100,100),new net.minecraft.world.phys.Vec3(400,-50,200),new net.minecraft.world.phys.Vec3(-100,-50,200));
        var seaGrid=dev.faraway.k7q4m9.client.Freecam.Frustum.geometry(new dev.faraway.k7q4m9.client.Freecam.Frustum.Shape(origin,downward,java.util.List.of(),100,0,-500,500)).wire();
        require(seaGrid.subList(32,seaGrid.size()).stream().anyMatch(v->Math.abs(v.x+200)<1e-6 && Math.abs(v.z-400)<1e-6 && Math.abs(v.y+100)<1e-6),"First upper ray must determine its sea endpoint");
        require(seaGrid.subList(32,seaGrid.size()).stream().anyMatch(v->Math.abs(v.x-800)<1e-6 && Math.abs(v.z-400)<1e-6 && Math.abs(v.y+100)<1e-6),"Second sea endpoint must be used even beyond the world when the first is inside");
        boolean joined=false;
        for(int i=32;i+1<seaGrid.size();i+=2) {
            var a=seaGrid.get(i); var b=seaGrid.get(i+1);
            if(Math.abs(a.x+200)<1e-6 && Math.abs(b.x-800)<1e-6 && Math.abs(a.z-400)<1e-6 && Math.abs(b.z-400)<1e-6 && Math.abs(a.y+100)<1e-6 && Math.abs(b.y+100)<1e-6) joined=true;
        }
        require(joined,"Sea endpoints must be joined by a third strip");
        double leftLimit=Math.min(40,downward.get(3).subtract(downward.get(0)).length());
        double rightLimit=Math.min(40,downward.get(2).subtract(downward.get(1)).length());
        require(seaGrid.subList(32,seaGrid.size()).stream().anyMatch(v->Math.abs(v.x+200)<1e-6 && Math.abs(v.z-400)<1e-6 && Math.abs(v.y+100-leftLimit)<1e-6),"Left strip must use its far-plane side length as height limit");
        require(seaGrid.subList(32,seaGrid.size()).stream().anyMatch(v->Math.abs(v.x-800)<1e-6 && Math.abs(v.z-400)<1e-6 && Math.abs(v.y+100-rightLimit)<1e-6),"Right strip must use its far-plane side length as height limit");
        var frustum=dev.faraway.k7q4m9.client.Freecam.Frustum.create(new net.minecraft.world.phys.Vec3(0,100,0),new net.minecraft.world.phys.Vec3(0,0,1),new net.minecraft.world.phys.Vec3(1,0,0),new net.minecraft.world.phys.Vec3(0,1,0),90,4,0,-150,150);
        require(Math.abs(frustum.distance()-100)<0.001,"A sea-level edge crossing the map must be accepted even when both corners are outside");
        var outside=dev.faraway.k7q4m9.client.Freecam.Frustum.create(new net.minecraft.world.phys.Vec3(1000,100,1000),new net.minecraft.world.phys.Vec3(0,0,1),new net.minecraft.world.phys.Vec3(1,0,0),new net.minecraft.world.phys.Vec3(0,1,0),90,1,0,-150,150);
        require(outside.distance()==10_000_000,"An edge outside the world must use the fallback distance");
        var asymmetric=dev.faraway.k7q4m9.client.Freecam.Frustum.create(new net.minecraft.world.phys.Vec3(0,100,0),new net.minecraft.world.phys.Vec3(0,0,1),new net.minecraft.world.phys.Vec3(1,0.00001,0),new net.minecraft.world.phys.Vec3(0,1,0),90,1,0,-1000,1000);
        require(Math.abs(asymmetric.origin().y+asymmetric.corners().get(0).y)<1e-8 && Math.abs(asymmetric.origin().y+asymmetric.corners().get(1).y)<1e-8,"Both corner rays must intersect sea level independently");
        require(asymmetric.distance()<1000,"A small difference between ray slopes must not trigger the fallback");
    }

    private static void checkWorldGeneration() {
        require(dev.faraway.k7q4m9.world.DetachedTerrainCache.SurfaceTerrainBuilder.bottom(70,-64)==62 && dev.faraway.k7q4m9.world.DetachedTerrainCache.SurfaceTerrainBuilder.bottom(-60,-64)==-64,"Temporary terrain must remain within its shallow surface band and world minimum");

        require(dev.faraway.k7q4m9.client.LodSettings.blendEnabled(1,0) && !dev.faraway.k7q4m9.client.LodSettings.blendEnabled(2,0),"Blend limit zero must include only D0");
        require(!dev.faraway.k7q4m9.client.LodSettings.blendEnabled(1,-1),"Disabled blending must exclude D0 too");
        require(dev.faraway.k7q4m9.client.LodSettings.blendEnabled(32,5) && !dev.faraway.k7q4m9.client.LodSettings.blendEnabled(64,5),"Blend limit five must include D5 and exclude D6");

        require(dev.faraway.k7q4m9.lod.mesh.TextureMaterial.logType("spruce_log")==12 && dev.faraway.k7q4m9.lod.mesh.TextureMaterial.logType("snowy_taiga")==12,"Spruce blocks and taiga vegetation must use spruce logs");
        require(dev.faraway.k7q4m9.lod.mesh.TextureMaterial.logType("birch_log")==13 && dev.faraway.k7q4m9.lod.mesh.TextureMaterial.logType("savanna")==15 && dev.faraway.k7q4m9.lod.mesh.TextureMaterial.logType("cherry_grove")==18,"Tree species must select their own log textures");

        dev.faraway.k7q4m9.world.StructureMaskCheck.run();

        for(int spacing:new int[]{1,2,4,8,16,32})
            require(dev.faraway.k7q4m9.lod.generation.TileScheduler.supportsStructures(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,spacing))==(spacing<=8),
                "Structures must stop at the LOD 3 / LOD 4 boundary");
        dev.faraway.k7q4m9.lod.tiles.VoxelGeometryCheck.run();
    }

    private static void checkDualPlans(){
        var bg=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2,2);var view=bg.child(0,0);
        var regions=dev.faraway.k7q4m9.lod.generation.TileTransitions.resolveDual(java.util.Set.of(bg),java.util.Set.of(view),java.util.Set.of(bg),java.util.Set.of(bg,view),java.util.Set.of());
        long area=0,viewArea=0;for(var region:regions)for(var clip:region.clips()){long n=(long)(clip.maxX()-clip.minX())*(clip.maxZ()-clip.minZ());area+=n;if(region.key().equals(view))viewArea+=n;}
        require(area==4096&&viewArea==1024,"P0 must replace only its ready footprint without double drawing P1");
        var overlay=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1,2);
        var complete=dev.faraway.k7q4m9.lod.generation.TileTransitions.resolveDual(java.util.Set.of(bg),java.util.Set.of(overlay),java.util.Set.of(bg),java.util.Set.of(bg,overlay),java.util.Set.of());
        require(complete.size()==1&&complete.getFirst().key().equals(overlay),"P0 must own equal overlapping footprints");
        var pending=dev.faraway.k7q4m9.lod.generation.TileTransitions.resolveDual(java.util.Set.of(bg),java.util.Set.of(overlay),java.util.Set.of(bg),java.util.Set.of(bg),java.util.Set.of());
        require(pending.size()==1&&pending.getFirst().key().equals(bg),"Ready P1 must cover pending P0");
        var mode=dev.faraway.k7q4m9.client.LodSettings.GenerationPriority.VIEW_FIRST;
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.planPriority(view,java.util.Set.of(view),java.util.Set.of(bg),java.util.Map.of(),mode)==0,"View First must prioritize P0");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.planPriority(bg,java.util.Set.of(view),java.util.Set.of(bg),java.util.Map.of(),dev.faraway.k7q4m9.client.LodSettings.GenerationPriority.DISTANCE_FIRST)==0,"Distance First must prioritize P1");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.planPriority(bg,java.util.Set.of(view),java.util.Set.of(bg),java.util.Map.of(),dev.faraway.k7q4m9.client.LodSettings.GenerationPriority.COMBINED)==0,"Combined must give both plans the same tier");
        var defaults=dev.faraway.k7q4m9.client.LodSettings.defaults();require(defaults.lodLowerTolerance()==7&&defaults.lodUpperTolerance()==7&&defaults.generation().scheduler().backgroundRefine()==14&&defaults.generation().scheduler().backgroundCoarsen()==14,"Independent P0/P1 hysteresis defaults");
        var roots=java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,-1,16),new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,-1,16));
        var rotation=new org.joml.Matrix4f().rotationX((float)Math.toRadians(45));
        var wide=new dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod(new org.joml.Matrix4f().perspective((float)Math.toRadians(70),1920f/1080,.05f,90000000).mul(rotation),0,100,0,0,1920,1080);
        var zoom=new dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod(new org.joml.Matrix4f().perspective((float)Math.toRadians(2),1920f/1080,.05f,90000000).mul(rotation),0,100,0,0,1920,1080);
        var scatter=new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(0,4,0);
        try(var coordinator=new dev.faraway.k7q4m9.lod.planning.TileCoordinator()){
            var a=new dev.faraway.k7q4m9.lod.planning.TileCoordinator.Request(roots,0,100,0,0,128,1080,70,3,4096,4096,scatter,wide,7,7,70,14,14,true);
            coordinator.update(a,false,5);var background=coordinator.backgroundPlan();
            var b=new dev.faraway.k7q4m9.lod.planning.TileCoordinator.Request(roots,0,100,0,0,128,1080,2,3,4096,4096,scatter,zoom,7,7,70,14,14,true);
            coordinator.update(b,false,5);
            require(coordinator.backgroundPlan()==background,"Zoom-only changes must reuse P1 without recalculation");
            for(var key:coordinator.viewPlan().leaves())require(zoom.intersects(key,0,128),"P0 must not request tiles wholly outside its frustum");
            require(!coordinator.viewPlan().leaves().isEmpty(),"Zoomed P0 must keep visible targets");
        }
    }
    private static void checkTileTransitions() {
        var oldSameRegion=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2,1);
        var newSameRegion=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1,1);
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.resolveTransitions(java.util.Set.of(oldSameRegion),java.util.Set.of(newSameRegion),java.util.Set.of(oldSameRegion),java.util.Set.of()).equals(java.util.Set.of(oldSameRegion)),"Same-size old LOD must stay until its replacement is ready");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.resolveTransitions(java.util.Set.of(oldSameRegion),java.util.Set.of(newSameRegion),java.util.Set.of(oldSameRegion,newSameRegion),java.util.Set.of()).equals(java.util.Set.of(newSameRegion)),"Same-size replacement must switch atomically");
        var fallbackRoot=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,64);
        var levels=java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1),new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2),new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,4));
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.visibleLevels(levels,1,1).equals(java.util.Set.of(new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2))),"Generation target must exclude levels outside both visibility limits");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.visibleLevels(levels,2,1).isEmpty(),"An inverted visibility range must exclude every tile");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.visibleLevels(levels,0,18).equals(levels),"Restoring visibility must restore all eligible targets");
        var unrelatedFallback=new dev.faraway.k7q4m9.lod.tiles.TileKey(4,4,64);
        var children=java.util.Set.of(fallbackRoot.child(0,0),fallbackRoot.child(1,0),fallbackRoot.child(0,1),fallbackRoot.child(1,1));
        var partial=new java.util.HashSet<>(children); partial.remove(fallbackRoot.child(1,1)); partial.add(fallbackRoot); partial.add(unrelatedFallback);
        var previous=java.util.Set.of(fallbackRoot,unrelatedFallback);
        var targets=new java.util.HashSet<>(children); targets.add(unrelatedFallback);
        var progressive=dev.faraway.k7q4m9.lod.generation.TileTransitions.resolve(previous,targets,partial,java.util.Set.of());
        long area=0;for(var draw:progressive)for(var clip:draw.clips())area+=(long)(clip.maxX()-clip.minX())*(clip.maxZ()-clip.minZ());
        require(area==2L*fallbackRoot.blocks()*fallbackRoot.blocks(),"Progressive regions must retain exact coverage");
        for(var key:targets)if(partial.contains(key))require(progressive.stream().anyMatch(d->d.key().equals(key)),"Each GPU-ready child must become drawable immediately");
        for(var parent:progressive)for(var child:progressive)if(!parent.key().equals(child.key()))for(var a:parent.clips())for(var b:child.clips()){
            long ax=parent.key().originX()+a.minX(),az=parent.key().originZ()+a.minZ(),bx=child.key().originX()+b.minX(),bz=child.key().originZ()+b.minZ();
            require(ax+a.maxX()-a.minX()<=bx||bx+b.maxX()-b.minX()<=ax||az+a.maxZ()-a.minZ()<=bz||bz+b.maxZ()-b.minZ()<=az,"Progressive ownership must never overlap");
        }
        var oneReady=dev.faraway.k7q4m9.lod.generation.TileTransitions.resolve(java.util.Set.of(fallbackRoot),children,java.util.Set.of(fallbackRoot,fallbackRoot.child(0,0)),java.util.Set.of());
        var remainder=oneReady.stream().filter(d->d.key().equals(fallbackRoot)).findFirst().orElseThrow();
        require(oneReady.size()==2&&remainder.clips().size()==2&&remainder.samples()==768,"One ready child must leave an L-shaped, shared coarse source with unique sample accounting");
        var negative=new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,-1,4);
        var negativeTargets=java.util.Set.of(negative.child(0,0),negative.child(0,1),negative.child(1,0),negative.child(1,1));
        var negativeViews=dev.faraway.k7q4m9.lod.generation.TileTransitions.resolve(java.util.Set.of(negative),negativeTargets,java.util.Set.of(negative,negative.child(1,1)),java.util.Set.of());
        long negativeArea=0;for(var d:negativeViews)for(var c:d.clips())negativeArea+=(long)(c.maxX()-c.minX())*(c.maxZ()-c.minZ());
        require(negativeArea==(long)negative.blocks()*negative.blocks()&&negativeViews.size()==2,"Negative coordinates must preserve progressive coverage");
        var completeProgressive=dev.faraway.k7q4m9.lod.generation.TileTransitions.resolve(previous,targets,targets,java.util.Set.of());
        require(completeProgressive.stream().noneMatch(d->d.key().equals(fallbackRoot)),"Fully replaced coarse sources must leave the draw list");
        var held=dev.faraway.k7q4m9.lod.generation.TileScheduler.resolveTransitions(previous,targets,partial,java.util.Set.of());
        require(held.equals(previous),"A coarse tile must remain visible until all replacement children are resident");
        var complete=new java.util.HashSet<>(targets); complete.add(fallbackRoot);
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.resolveTransitions(previous,targets,complete,java.util.Set.of()).equals(targets),"All children must replace the coarse tile together once resident");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.resolveTransitions(children,java.util.Set.of(fallbackRoot),children,java.util.Set.of()).equals(children),"Fine tiles must remain visible while their coarse replacement is pending");
        require(dev.faraway.k7q4m9.lod.generation.TileScheduler.resolveTransitions(children,java.util.Set.of(fallbackRoot),complete,java.util.Set.of()).equals(java.util.Set.of(fallbackRoot)),"A ready coarse tile must replace its children together");
    }

    private static void checkP0CoveragePriority() {
        var target=new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,0,1);
        var coarse=dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable.full(
            new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,0,8,1));
        var medium=dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable.full(
            new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,0,4,1));
        dev.faraway.k7q4m9.lod.generation.TileTransitions.RegionView inView=(x,z,maxX,maxZ)->true;
        var empty=new dev.faraway.k7q4m9.lod.generation.TileTransitions.Coverage(java.util.List.of(),java.util.Set.of());
        var lod3=new dev.faraway.k7q4m9.lod.generation.TileTransitions.Coverage(java.util.List.of(coarse),java.util.Set.of());
        var lod2=new dev.faraway.k7q4m9.lod.generation.TileTransitions.Coverage(java.util.List.of(medium),java.util.Set.of());
        require(empty.priority(target,3,inView)<lod3.priority(target,3,inView)
            && lod3.priority(target,3,inView)==-3 && lod2.priority(target,3,inView)==0,
            "P0 holes must precede three-level refinements, followed by two-level refinements");
        require(lod3.priority(target,4,inView)==0,"Changing the P0 threshold must reclassify covered targets");
        var partial=new dev.faraway.k7q4m9.lod.generation.TileTransitions.Coverage(java.util.List.of(),
            java.util.Set.of(net.minecraft.world.level.ChunkPos.pack(-2,0),net.minecraft.world.level.ChunkPos.pack(-2,1)));
        require(partial.priority(target,3,inView)==empty.priority(target,3,inView)
            && partial.priority(target,3,(x,z,maxX,maxZ)->x< -16)==0,
            "Drawable vanilla columns fill their part of the tile, and out-of-view gaps must be ignored");
        var clipped=new dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable(coarse.key(),java.util.List.of(
            new dev.faraway.k7q4m9.lod.generation.TileTransitions.Clip(16,0,32,32)));
        var mixed=new dev.faraway.k7q4m9.lod.generation.TileTransitions.Coverage(java.util.List.of(clipped),
            java.util.Set.of(net.minecraft.world.level.ChunkPos.pack(-2,0),net.minecraft.world.level.ChunkPos.pack(-2,1)));
        require(mixed.priority(target,3,inView)==-3,
            "Adjacent vanilla coverage and a clipped LOD must leave a refinement without a hole");
    }

    private static void checkFrameRecording() {
        var recorder = new FrameRecorder(3);
        recorder.start(100);
        recorder.frame(10_000_100);
        recorder.frame(20_000_101);
        var failed = recorder.stop().summary();
        require(failed.frames() == 2 && failed.over10ms() == 1, "Frame spikes must remain visible in diagnostics");
        require(failed.maxNs() == 10_000_001L && failed.p50Ns() == 10_000_000L, "Raw intervals must be retained");
        recorder.frame(30_000_101);
        require(recorder.stop().summary().frames() == 2, "Stopped recording must ignore frames");
        recorder.start(0);
        recorder.frame(10_000_000);
        require(recorder.stop().summary().over10ms() == 0, "Exactly ten milliseconds does not increment the diagnostic counter");
        recorder.start(0);
        for (int i = 1; i <= 4; i++) recorder.frame(i);
        var overflow = recorder.stop().summary();
        require(overflow.dropped() == 1, "Lost frames must be reported");
        recorder.start(0);
        require(recorder.stop().summary().frames() == 0, "Restart resets frame count");
        var fps = new GameFpsRecorder(3);
        fps.start(0);
        fps.observe(1, 0);
        require(!fps.stop().summary().passes(), "An empty or unprepared FPS capture cannot pass");
        fps.start(0);
        fps.observe(1_000_000_000L, 500);
        require(fps.stop().summary().passes(), "The game's 500 FPS must pass regardless of frame-time diagnostics");
        fps.start(0);
        fps.observe(1_000_000_000L, 100);
        fps.observe(1_100_000_000L, 99);
        require(!fps.stop().summary().passes(), "A displayed value below 100 must fail");
        fps.start(0);
        for (int i = 0; i < 4; i++) fps.observe(1_000_000_000L + i * 100_000_000L, 500);
        require(!fps.stop().summary().passes(), "Dropped FPS observations cannot prove acceptance");
    }

    private static void checkMemoryBudgets() {
        var budget = new dev.faraway.k7q4m9.lod.ByteBudget(100);
        var lease = budget.tryReserve(80);
        require(lease != null && budget.tryReserve(21) == null, "Queued outputs cannot overcommit memory");
        lease.close(); lease.close();
        require(budget.used() == 0, "Cancellation and result cleanup cannot release one reservation twice");
        require(budget.peak()==80, "Releasing memory must preserve the observed high-water mark");
        var growing=budget.tryReserve(40);
        require(growing.tryGrow(90) && budget.used()==90 && !growing.tryGrow(101),"A combined terrain/structure payload may grow only within the byte budget");
        growing.shrinkTo(25);
        require(budget.used()==25 && growing.bytes()==25 && budget.peak()==90,"Prepared uploads release unused staging headroom");
        growing.close(); growing.close();
        require(budget.used()==0 && !growing.tryGrow(100),"Growing reservations must release their full size once and remain closed");
        var fineKey=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1,1);
        var coarseKey=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,2,1);
        var fineEstimate=dev.faraway.k7q4m9.lod.planning.CoveragePlanner.Estimate.of(java.util.Set.of(fineKey),java.util.Set.of(fineKey));
        var coarseEstimate=dev.faraway.k7q4m9.lod.planning.CoveragePlanner.Estimate.of(java.util.Set.of(coarseKey),java.util.Set.of(coarseKey));
        require(fineEstimate.horizontalSamples()==1024 && coarseEstimate.horizontalSamples()==256,
            "Estimates must derive sample counts from SOT and LOD independently");
        require(fineEstimate.sampleHeapBytes()==16+48L*34*34 && coarseEstimate.sampleHeapBytes()==16+48L*18*18,
            "Retained surface estimates must include each tile's halo");
        require(fineEstimate.indexedHeightmapBytes()==33L*33*16+32L*32*6*2,
            "Heightmap estimates must follow actual sampled dimensions");
        var widerKey=new dev.faraway.k7q4m9.lod.tiles.TileKey(0,0,1,2);
        var widerEstimate=dev.faraway.k7q4m9.lod.planning.CoveragePlanner.Estimate.of(java.util.Set.of(widerKey),java.util.Set.of());
        require(widerEstimate.horizontalSamples()==4096 && widerEstimate.indexedHeightmapBytes()>fineEstimate.indexedHeightmapBytes(),
            "Equal tile counts with different SOT must have different estimates");
        var adaptiveEstimate=dev.faraway.k7q4m9.lod.planning.CoveragePlanner.Estimate.of(java.util.Set.of(fineKey),java.util.Set.of(fineKey,coarseKey));
        require(adaptiveEstimate.requiredTiles()==1 && adaptiveEstimate.additionalTiles()==1 && adaptiveEstimate.horizontalSamples()==1280,
            "Required and adaptive keys must be counted once each");
        require(adaptiveEstimate.planeAtlasBytes()==256L*256*4,
            "Plane alternatives sharing a slot-size bucket must share atlas pages");
        var separateBuckets=dev.faraway.k7q4m9.lod.planning.CoveragePlanner.Estimate.of(java.util.Set.of(fineKey,widerKey),java.util.Set.of());
        require(separateBuckets.planeAtlasBytes()==2*256L*256*4,
            "Different plane texture slot sizes must account for separate atlas pages");
        var emptyEstimate=dev.faraway.k7q4m9.lod.planning.CoveragePlanner.Estimate.of(java.util.Set.of(),java.util.Set.of());
        require(emptyEstimate.requiredTiles()==0 && emptyEstimate.sampleHeapBytes()==0 && emptyEstimate.planeAtlasBytes()==0,
            "Empty plans must not reserve assumed terrain resources");
        var heldMemory=budget.tryReserve(80);
        budget.setLimit(50);
        require(budget.used()==80 && budget.tryReserve(1)==null,
            "Reducing a limit must preserve live reservations while preventing overcommit");
        budget.setLimit(100);
        require(heldMemory.tryGrow(100),"Increasing a budget must allow a held allocation to resume");
        heldMemory.close();
        require(budget.used()==0,"Resumed reservations must release all accounted bytes");
        var planner = new dev.faraway.k7q4m9.lod.planning.CoveragePlanner();
        var first = planner.update(-1,-1,64,128);
        require(first.contains(new dev.faraway.k7q4m9.lod.tiles.TileKey(-1,-1)), "Negative coordinate coverage must contain its camera tile");
        require(first == planner.update(-2,-2,64,128), "Movement within a camera chunk reuses bounded coverage");
        boolean refused=false;
        try { planner.update(0,0,1_000_000,128); } catch(IllegalArgumentException expected) { refused=true; }
        if(TileKey.WORLD)require(!refused&&planner.update(0,0,1_000_000,128).size()==TileKey.WorldGrid.tileCount(),
            "World-grid coverage must remain bounded by the fixed world roots regardless of render distance");
        else require(refused, "A huge flat-grid request must be refused before allocating its tile set");
    }

    private static void checkMemorySettingsMigration() throws Exception {
        var directory=java.nio.file.Files.createTempDirectory("faraway-settings-check-");
        var file=directory.resolve("faraway-lod.properties");
        var loader=net.fabricmc.loader.api.FabricLoader.getInstance();
        var config=loader.getClass().getDeclaredField("configDir");config.setAccessible(true);var previous=config.get(loader);config.set(loader,directory);
        var launcherField=net.fabricmc.loader.impl.launch.FabricLauncherBase.class.getDeclaredField("launcher");launcherField.setAccessible(true);
        var previousLauncher=launcherField.get(null);boolean[] development={true};
        launcherField.set(null,java.lang.reflect.Proxy.newProxyInstance(CoreCheck.class.getClassLoader(),
            new Class<?>[]{net.fabricmc.loader.impl.launch.FabricLauncher.class},(proxy,method,args)->{
                if(method.getName().equals("isDevelopment"))return development[0];
                throw new UnsupportedOperationException(method.getName());
            }));
        dev.faraway.k7q4m9.client.LodSettings.Values original=null;
        try {
            original=dev.faraway.k7q4m9.client.LodSettings.get();
            var defaults=dev.faraway.k7q4m9.client.LodSettings.defaults();
            require(defaults.heapGiB()==4 && defaults.vramGiB()==4 && defaults.limitRam() && defaults.limitVram(),
                "RAM and VRAM limits must default to 4 GiB");
            require(defaults.disableVanillaCloud() && defaults.renderDistance()==48,
                "Vanilla clouds must default to disabled and FarAway distance to 48 chunks");
            require(defaults.transparentLodWater(),"LOD water must default to transparent");
            require(defaults.renderDistanceFog()==dev.faraway.k7q4m9.client.LodSettings.FogMode.FARAWAY
                && defaults.atmosphericFog()==dev.faraway.k7q4m9.client.LodSettings.FogMode.FARAWAY && defaults.atmosphericFogLimit()==50 && defaults.distanceFogStart()==75 && defaults.atmosphericFogDistance()==128,
                "Both fog layers must default to FarAway with the expected start and limit");
            require(defaults.generation().p0CoverageActive() && defaults.generation().p0MinLodGap()==3,
                "P0 coverage must default to enabled with a three-level gap");
            require(defaults.generation().progressiveTransitions()&&defaults.generation().commandCompaction(),"Progressive transitions and compaction must default to On");
            var load=dev.faraway.k7q4m9.client.LodSettings.class.getDeclaredMethod("load");load.setAccessible(true);
            var planSettings=new java.util.Properties();
            planSettings.setProperty("heapGiB","1");
            planSettings.setProperty("vramGiB","1");
            planSettings.setProperty("asyncLodPlanning","false");
            planSettings.setProperty("lodPlanHz","60");
            planSettings.setProperty("scheduler.position","24");planSettings.setProperty("scheduler.rotation","2");
            planSettings.setProperty("scheduler.fovPercent","5");planSettings.setProperty("scheduler.uploadMs","2.5");planSettings.setProperty("scheduler.uploadMiB","8");
            var lowVram=readSettings(planSettings,file,load);
            require(lowVram.transparentLodWater(),"A config without an LOD water setting must use Transparent");
            require(lowVram.generation().scheduler().equals(new dev.faraway.k7q4m9.client.LodSettings.SchedulerOptions(24,2,5,2.5,8)) && lowVram.lodPlanHz()==60,"Scheduler thresholds, upload budgets and the expanded plan-rate range must load without resetting other options");
            dev.faraway.k7q4m9.client.LodSettings.save(lowVram);
            var savedScheduler=new java.util.Properties();try(var input=java.nio.file.Files.newInputStream(file)){savedScheduler.load(input);}
            require(savedScheduler.getProperty("scheduler.uploadMs").equals("2.5") && savedScheduler.getProperty("scheduler.position").equals("24.0"),"Scheduler options must persist across settings saves");
            planSettings.setProperty("vramGiB","4");
            var highVram=readSettings(planSettings,file,load);
            var scatterOff=new dev.faraway.k7q4m9.lod.planning.LodScatter.Config(0,4,0);
            try(var coordinator=new dev.faraway.k7q4m9.lod.planning.TileCoordinator()) {
                var lowPlan=coordinator.update(0,100,0,-64,320,64,1080,70,4,lowVram,scatterOff);
                var highPlan=coordinator.update(0,100,0,-64,320,64,1080,70,4,highVram,scatterOff);
                require(lowPlan!=null && !lowPlan.leaves().isEmpty() && lowPlan.equals(highPlan),
                    "VRAM limits must not change target LODs or reject planning before actual allocation");
            }
            var properties=new java.util.Properties();properties.setProperty("vramGiB","-1");properties.setProperty("performanceMode","2");properties.setProperty("previewMode","1");
            var adaptive=readSettings(properties,file,load);
            require(adaptive.previewMode()==0 && adaptive.showPlannedLods() && adaptive.genPreview(),"Legacy Per Tile must migrate to the independent planned-LOD toggle");
            require(adaptive.vramGiB()==4 && adaptive.adaptiveLods() && adaptive.performance()==1,"Legacy Adaptive and Smart settings must migrate to a numeric limit, separate toggle and Balanced");
            properties.setProperty("vramGiB","0");var minimal=readSettings(properties,file,load);
            require(minimal.vramGiB()==2 && !minimal.adaptiveLods(),"Legacy Minimal must become a fixed 2 GiB limit without enabling Adaptive");
            properties.setProperty("vramGiB","1");properties.setProperty("adaptiveLods","true");properties.setProperty("performanceMode","1");properties.setProperty("previewMode","3");properties.setProperty("showPlannedLods","true");
            var independent=readSettings(properties,file,load);
            require(independent.previewMode()==3 && independent.showPlannedLods(),"Boundary outlines and planned tiles must be independently enabled together");
            properties.setProperty("showPlannedLods","false");
            var edgesOnly=readSettings(properties,file,load);
            require(edgesOnly.previewMode()==3 && !edgesOnly.showPlannedLods() && edgesOnly.genPreview(),"Disabling planned tiles must keep boundary outlines active");
            properties.setProperty("previewMode","0");
            require(!readSettings(properties,file,load).genPreview(),"Disabling both controls must stop preview work");
            properties.setProperty("showPlannedLods","true");
            var plannedOnly=readSettings(properties,file,load);
            require(plannedOnly.previewMode()==0 && plannedOnly.showPlannedLods() && plannedOnly.genPreview(),"Planned tiles must work with boundary outlines off");
            require(independent.vramGiB()==1 && independent.adaptiveLods() && independent.performance()==3,"Adaptive must work independently at a 1 GiB limit while preserving Max performance");
            int[] expectedWorkers={6,12,18,20};
            for(int effort=0;effort<4;effort++) {
                require(dev.faraway.k7q4m9.client.LodSettings.workersForEffort(20,effort)==expectedWorkers[effort],"Generation effort percentages must use 30/60/90/100 percent of the limit");
                require(dev.faraway.k7q4m9.client.LodSettings.workersForEffort(1,effort)==1,"Effort must always retain at least one worker");
                properties.setProperty("generationEffort",Integer.toString(effort));
                require(readSettings(properties,file,load).performance()==effort,"All four new effort values must survive persistence without legacy remapping");
            }
            for(int legacyMode=0;legacyMode<4;legacyMode++) {
                properties.remove("meshFormat");
                properties.setProperty("packedQuadMesh",Boolean.toString((legacyMode&1)!=0));
                properties.setProperty("binaryGreedyMeshing",Boolean.toString((legacyMode&2)!=0));
                require(readSettings(properties,file,load).meshFormat()==dev.faraway.k7q4m9.lod.mesh.TileMesh.Format.PACKED_QUADS,"Legacy format preferences must use the fixed packed format");
                for(var format:dev.faraway.k7q4m9.lod.mesh.TileMesh.Format.values()) {
                    properties.setProperty("meshFormat",format.name());
                    var chosen=readSettings(properties,file,load);
                    require(chosen.meshFormat()==dev.faraway.k7q4m9.lod.mesh.TileMesh.Format.PACKED_QUADS,"Retired format properties must not change the GPU format");
                    dev.faraway.k7q4m9.client.LodSettings.save(chosen);
                    var savedFormat=new java.util.Properties();try(var input=java.nio.file.Files.newInputStream(file)){savedFormat.load(input);}
                    require(!savedFormat.containsKey("meshFormat") && !savedFormat.containsKey("packedQuadMesh"),"Retired format choices must not be saved");
                }
            }
            properties.remove("meshFormat");properties.remove("packedQuadMesh");properties.remove("binaryGreedyMeshing");
            properties.setProperty("samplePixels","32");
            require(readSettings(properties,file,load).samplePixels()==32,"Custom spacing above the presets must survive loading");
            require(defaults.samplePixels()==5.656,"Medium must be the default detail level");
            for(double spacing:new double[]{11.313,8,5.656,4,2.828,5.511,4.5,3.674,3,2.449}) {
                properties.setProperty("samplePixels",Double.toString(spacing));
                require(readSettings(properties,file,load).samplePixels()==spacing,"Preset and legacy sample spacing values must load exactly");
            }
            properties.setProperty("planeOnly","true");
            var oldPlane=readSettings(properties,file,load);
            require(oldPlane.generatePlaneTiles() && !oldPlane.generateVoxelTiles(),"Legacy Plane Only must migrate to independent generation toggles");
            properties.setProperty("generateVoxelTiles","true");
            properties.setProperty("screenSpaceLod","true");
            var legacy=readSettings(properties,file,load);
            require(legacy.generateHeightmapTiles() && !legacy.generateVoxelTiles()
                && legacy.lodPlanner()==dev.faraway.k7q4m9.client.LodSettings.LodPlanner.SCREEN_SPACE,
                "Legacy voxel terrain and screen-space controls must migrate to heightmap and Screen Space");
            properties.setProperty("tileSchema","2");
            properties.setProperty("lodPlanner","DISTANCE");
            for(int mask=0;mask<8;mask++) {
                boolean planes=(mask&1)!=0,heightmaps=(mask&2)!=0,voxels=(mask&4)!=0;
                properties.setProperty("generatePlaneTiles",Boolean.toString(planes));
                properties.setProperty("generateHeightmapTiles",Boolean.toString(heightmaps));
                properties.setProperty("generateVoxelTiles",Boolean.toString(voxels));
                properties.setProperty("generateStructures",Boolean.toString(planes));properties.setProperty("generateTrees",Boolean.toString(voxels));
                var flags=readSettings(properties,file,load);
                require(flags.generatePlaneTiles()==planes && flags.generateHeightmapTiles()==heightmaps
                    && flags.generateVoxelTiles()==voxels && flags.generationEnabled()==(mask!=0),
                    "All three terrain generation controls must work independently");
                dev.faraway.k7q4m9.client.LodSettings.save(flags);dev.faraway.k7q4m9.client.LodSettings.setRenderDistance(128);
                var restored=dev.faraway.k7q4m9.client.LodSettings.get();
                require(restored.generateStructures()==planes && restored.generateTrees()==voxels && restored.generatePlaneTiles()==planes
                    && restored.generateVoxelTiles()==voxels && restored.generateHeightmapTiles()==heightmaps,
                    "Distance updates must preserve all generation controls");
                var saved=new java.util.Properties();try(var input=java.nio.file.Files.newInputStream(file)){saved.load(input);}
                var reloaded=readSettings(saved,file,load);
                require(reloaded.equals(flags) && reloaded.lodPlanner()==dev.faraway.k7q4m9.client.LodSettings.LodPlanner.DISTANCE,
                    "Planner and generation settings must survive save and reload");
            }
            properties.setProperty("rotatedTextures","false");
            var unrotated=readSettings(properties,file,load);
            require(!unrotated.randomizedTextures(),"Randomized Textures must inherit the old Rotated Textures setting");
            dev.faraway.k7q4m9.client.LodSettings.save(unrotated);
            dev.faraway.k7q4m9.client.LodSettings.setRenderDistance(128);
            require(!dev.faraway.k7q4m9.client.LodSettings.get().randomizedTextures(),"Distance changes must preserve Randomized Textures");
            require(independent.anisotropicFiltering()==4,"Existing settings must default to 4x anisotropic filtering");
            for(int filtering:new int[]{1,2,4,8,16}) {
                properties.setProperty("anisotropicFiltering",Integer.toString(filtering));
                var filtered=readSettings(properties,file,load);
                require(filtered.anisotropicFiltering()==filtering,"Filtering options must load exactly, including Off as 1x");
                dev.faraway.k7q4m9.client.LodSettings.save(filtered);
                dev.faraway.k7q4m9.client.LodSettings.setRenderDistance(128);
                require(dev.faraway.k7q4m9.client.LodSettings.get().anisotropicFiltering()==filtering,"Changing distance must preserve the independent texture sampler setting");
                var saved=new java.util.Properties();try(var input=java.nio.file.Files.newInputStream(file)){saved.load(input);}
                require(readSettings(saved,file,load).anisotropicFiltering()==filtering,"Texture filtering must survive save/reload");
            }
            dev.faraway.k7q4m9.client.LodSettings.save(independent);
            dev.faraway.k7q4m9.client.LodSettings.setRenderDistance(128);
            var changed=dev.faraway.k7q4m9.client.LodSettings.get();
            require(changed.adaptiveLods() && changed.vramGiB()==1 && changed.showPlannedLods() && changed.previewMode()==3 && dev.faraway.k7q4m9.client.LodSettings.activeWorkers()==changed.workers(),"Distance changes must preserve Adaptive and VRAM; Max must use the worker limit");
            properties.setProperty("renderDistance","321");
            properties.setProperty("renderDistanceOverride","100");
            var override=readSettings(properties,file,load);
            require(override.renderDistance()==321 && override.effectiveRenderDistance()==100,"Override must keep the Advanced render distance separate");
            dev.faraway.k7q4m9.client.LodSettings.save(override);
            var savedOverride=new java.util.Properties();
            try(var input=java.nio.file.Files.newInputStream(file)){savedOverride.load(input);}
            require("321".equals(savedOverride.getProperty("renderDistance")) && "100".equals(savedOverride.getProperty("renderDistanceOverride")),"Both render distance values must survive save");
            savedOverride.remove("renderDistanceOverride");
            require(readSettings(savedOverride,file,load).effectiveRenderDistance()==321,"Clearing the override must restore the Basic render distance");
            String preciseSpacing="0.123456789012345678901234567890123456789";
            String largeDistance="123456789012345678901234567890";
            savedOverride.setProperty("samplePixels",preciseSpacing);
            savedOverride.setProperty("renderDistanceOverride",largeDistance);
            savedOverride.setProperty("netherRenderCap",largeDistance);
            var customNumbers=readSettings(savedOverride,file,load);
            dev.faraway.k7q4m9.client.LodSettings.save(customNumbers);
            var savedNumbers=new java.util.Properties();
            try(var input=java.nio.file.Files.newInputStream(file)){savedNumbers.load(input);}
            require(preciseSpacing.equals(savedNumbers.getProperty("samplePixels"))
                && largeDistance.equals(savedNumbers.getProperty("renderDistanceOverride"))
                && largeDistance.equals(savedNumbers.getProperty("netherRenderCap"))
                && readSettings(savedNumbers,file,load).equals(customNumbers),"Custom numbers must survive save and reload without losing precision");
            int maxDistance=dev.faraway.k7q4m9.client.LodSettings.MAX_RENDER_DISTANCE;
            require(customNumbers.renderDistance()==321 && customNumbers.effectiveRenderDistance()==maxDistance
                && dev.faraway.k7q4m9.client.LodSettings.renderDistance(customNumbers,true,customNumbers.renderDistance())==maxDistance,
                "Large distances must keep their exact settings and fit the renderer's world range");
            savedNumbers.setProperty("netherRenderCap","1");
            require(dev.faraway.k7q4m9.client.LodSettings.renderDistance(readSettings(savedNumbers,file,load),true,customNumbers.renderDistance())==1,
                "A positive Nether cap must still limit an oversized override");
            development[0]=false;
            require(!dev.faraway.k7q4m9.client.LodSettings.devToolsAvailable(),"Production must not expose DevTools");
            var production=new java.util.Properties();
            production.setProperty("samplePixels","2.449");production.setProperty("renderDistance","256");production.setProperty("renderDistanceOverride","100");
            production.setProperty("renderDistanceFog","OFF");production.setProperty("atmosphericFog","VANILLA");production.setProperty("atmosphericFogLimit","40");production.setProperty("distanceFogStart","97");
            production.setProperty("atmosphericFogDistance","192");
            production.setProperty("transparentLodWater","false");
            production.setProperty("generationEffort","0");production.setProperty("generationPriority","REVERSE");
            production.setProperty("prioritizeP0Coverage","false");production.setProperty("p0MinLodGap","5");
            production.setProperty("treeGeneration","BIOME_FEATURES");production.setProperty("groundPlants","ALL_BIOMES");
            production.setProperty("treeGeometryMaxLod","2");production.setProperty("groundPlantMaxLod","3");production.setProperty("groundPlantDensity","25");
            production.setProperty("heapGiB","1");production.setProperty("vramGiB","1");
            production.setProperty("limitRam","false");production.setProperty("limitVram","false");
            production.setProperty("diskCache.codec","LZ4");production.setProperty("diskCache.level","3");
            production.setProperty("diskCache.capacity","EXTENDED");production.setProperty("workers","invalid-hidden-value");
            production.setProperty("progressiveTransitions","false");production.setProperty("commandCompaction","false");
            production.setProperty("drawCalls","false");production.setProperty("p0RefineTolerance","bad");
            production.setProperty("diskCache.readWorkers","4");production.setProperty("diskCache.detailsHud","true");
            var release=readSettings(production,file,load);
            require(release.samplePixels()==2.449&&release.renderDistance()==256&&release.performance()==0&&release.heapGiB()==1&&release.vramGiB()==1,
                "Production must preserve Basic/Advanced settings despite invalid hidden preferences");
            var vegetation=release.generation().vegetation();
            require(vegetation.trees()==dev.faraway.k7q4m9.client.LodSettings.TreeGeneration.BIOME_FEATURES
                && vegetation.plants()==dev.faraway.k7q4m9.client.LodSettings.GroundPlants.ALL_BIOMES
                && vegetation.treeMaxLod()==2 && vegetation.plantMaxLod()==3 && vegetation.plantDensity()==25,
                "Production must preserve all public vegetation controls");
            require(!release.limitRam() && !release.limitVram()
                && release.heapBudgetGiB()==dev.faraway.k7q4m9.client.LodSettings.maxHeapGiB()
                && release.vramBudgetBytes()==Long.MAX_VALUE,"Disabled manual memory limits must survive production settings");
            require(release.generation().priority()==dev.faraway.k7q4m9.client.LodSettings.GenerationPriority.DISTANCE_FIRST,
                "Production must preserve the Advanced generation priority");
            require(!release.generation().prioritizeP0Coverage() && release.generation().p0MinLodGap()==5,
                "Production must preserve both public P0 coverage controls");
            require(release.renderDistanceFog()==dev.faraway.k7q4m9.client.LodSettings.FogMode.OFF
                && release.atmosphericFog()==dev.faraway.k7q4m9.client.LodSettings.FogMode.VANILLA && release.atmosphericFogLimit()==40 && release.distanceFogStart()==97 && release.atmosphericFogDistance()==192,
                "Production must preserve the public fog settings");
            require(!release.transparentLodWater(),"Production must preserve an explicit Opaque choice");
            var publicFields=java.util.Set.of("sampleSpacing","renderDistance","heapGiB","vramGiB","limitRam","limitVram","enabled","biomeBlendMaxLod","renderDistanceFog","distanceFogStart","atmosphericFog","atmosphericFogLimit","atmosphericFogDistance","transparentLodWater","performance","opaqueLeaves","adaptiveMaxLod","renderTiles","adaptiveLods","anisotropicFiltering","randomizedTextures","masterEnabled","planTiles","generation");
            for(var field:release.getClass().getRecordComponents())if(!publicFields.contains(field.getName()))
                require(field.getAccessor().invoke(release).equals(field.getAccessor().invoke(defaults)),"Hidden production default mismatch: "+field.getName());
            var cache=dev.faraway.k7q4m9.client.LodSettings.diskCache();
            require(cache.workers().equals(dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.DEFAULT.workers())&&!cache.detailsHud()
                && cache.profile().equals(new dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Profile(dev.faraway.k7q4m9.lod.cache.DiskCacheSettings.Codec.LZ4,3)),
                "Production cache tools must use defaults while the public compression profile survives");
            dev.faraway.k7q4m9.client.LodSettings.save(lowVram,cache);
            require(dev.faraway.k7q4m9.client.LodSettings.get().generation().scheduler().equals(defaults.generation().scheduler()),
                "Production save must normalize hidden options as well as load");
        } finally {
            development[0]=true;
            if(original!=null)dev.faraway.k7q4m9.client.LodSettings.save(original);
            launcherField.set(null,previousLauncher);
            config.set(loader,previous);java.nio.file.Files.deleteIfExists(file);java.nio.file.Files.deleteIfExists(directory);
        }
    }
    private static dev.faraway.k7q4m9.client.LodSettings.Values readSettings(java.util.Properties properties,java.nio.file.Path file,java.lang.reflect.Method load) throws Exception {
        try(var out=java.nio.file.Files.newOutputStream(file)){properties.store(out,"test");}
        return (dev.faraway.k7q4m9.client.LodSettings.Values)load.invoke(null);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
