package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.faraway.k7q4m9.lod.ByteBudget;
import java.util.*;

/** Owns the unified quad arena, surface maps and bounded asynchronous buffer migration. */
public final class GeometryArena {
    final ByteBudget budget;
    final PackedArena packed;
    private SurfaceDataBuffer surfaces;
    static final class Growing extends RuntimeException {Growing(){super(null,null,false,false);}}
    static final class BudgetUnavailable extends RuntimeException {BudgetUnavailable(){super(null,null,false,false);}}
    final Set<AdaptiveBuffer> growing=new LinkedHashSet<>();
    private final ArrayDeque<Runnable> retired=new ArrayDeque<>();
    long copyRoom,copyDeadline;
    GeometryArena(ByteBudget budget){this.budget=budget;packed=new PackedArena(this,budget);}
    SurfaceDataBuffer surfaces(){if(surfaces==null)surfaces=new SurfaceDataBuffer(this);return surfaces;}
    void releaseSurfaces(){if(packed.pages.isEmpty()&&surfaces!=null){surfaces.close();surfaces=null;}}
    void beginFrame(){
        flushRetiredCommands();var upload=dev.faraway.k7q4m9.client.LodSettings.get().generation().scheduler();
        copyRoom=upload.uploadMiB()*1024L*1024;copyDeadline=System.nanoTime()+(long)(upload.uploadMs()*1e6);
        for(var buffer:List.copyOf(growing))buffer.advance();packed.beginFrame();
    }
    void logPages(){packed.logPages();}
    void deferRetirement(Runnable release){retired.addLast(release);}
    void flushRetiredCommands(){while(!retired.isEmpty())RenderSystem.queueFencedTask(retired.removeFirst());}
}
