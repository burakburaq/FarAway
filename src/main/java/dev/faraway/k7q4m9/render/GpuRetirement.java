package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayDeque;

/** Render-thread retirement requests. Engine fences are created only outside render passes. */
public final class GpuRetirement {
    private static final ArrayDeque<Runnable> pending=new ArrayDeque<>();
    private GpuRetirement() {}
    public static void defer(Runnable release){pending.addLast(release);}
    public static void flush(){while(!pending.isEmpty())RenderSystem.queueFencedTask(pending.removeFirst());}
}
