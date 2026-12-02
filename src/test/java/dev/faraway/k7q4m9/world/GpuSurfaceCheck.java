package dev.faraway.k7q4m9.world;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.*;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.*;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.lwjgl.sdl.SDLInit;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL43C.*;

/** Real Minecraft samplers against compute output; hidden context, no screenshots. */
public final class GpuSurfaceCheck {
    public static void main(String[] args)throws Exception {
        if(!SDLInit.SDL_Init(SDLInit.SDL_INIT_VIDEO))throw new IllegalStateException("SDL video initialization failed");
        SDLVideo.SDL_GL_SetAttribute(17,4);SDLVideo.SDL_GL_SetAttribute(18,3);SDLVideo.SDL_GL_SetAttribute(21,1);
        long window=SDLVideo.SDL_CreateWindow("FarAway density validation",32,32,SDLVideo.SDL_WINDOW_OPENGL|SDLVideo.SDL_WINDOW_HIDDEN);
        long context=SDLVideo.SDL_GL_CreateContext(window);
        try {
            GL.createCapabilities();System.out.println("GPU density validation: "+glGetString(GL_VERSION)+" / "+glGetString(GL_RENDERER));
            DensitySampler input=new NoiseFunction.Sampler(new PerlinNoise(RandomSource.create(12345)),.03125,.0625);
            DensitySampler scaled=new UnaryFunction.SqueezeSampler(new BinaryFunction.ConstAddSampler(input,.3f));
            var constructor=Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction$Sampler").getDeclaredConstructors()[0];constructor.setAccessible(true);
            DensitySampler interpolated=(DensitySampler)constructor.newInstance(scaled,4,8,.25f,.125f);
            int count=0;
            for(DensitySampler sampler:new DensitySampler[]{input,scaled,interpolated}) {
                var bound=new DensitySampler.Bound(sampler,SamplerContext.EMPTY_UNCACHED);var program=new WorldgenProgram(bound);
                for(int[] pos:new int[][]{{0,-64,0},{-17,-31,27},{-30000000,256,29999977},{29999979,3990,-30000000}})
                    for(int step:new int[]{1,2,4}) {
                        var volume=new DensityVolume(5,32,5,pos[0],pos[1],pos[2],step,1,step);
                        var pending=GpuWorldgen.submit(program,volume);long warm=System.nanoTime()+60_000_000_000L;while(pending==null&&System.nanoTime()<warm){GpuWorldgen.pump();glFlush();Thread.sleep(1);if(GpuWorldgen.rejected(program))throw new AssertionError("GPU program rejected");pending=GpuWorldgen.submit(program,volume);}if(pending==null)throw new AssertionError("GPU warmup timed out");
                        long end=System.nanoTime()+30_000_000_000L;
                        while(!pending.isDone()&&System.nanoTime()<end){GpuWorldgen.pump();glFlush();Thread.sleep(1);}
                        var result=pending.get(1,java.util.concurrent.TimeUnit.SECONDS);if(result==null)throw new AssertionError("GPU fallback instead of execution");
                        try(var expected=bound.sampleVolume(volume)) {
                            for(int i=0;i<expected.size();i++)if(Float.floatToIntBits(expected.get(i))!=Float.floatToIntBits(result.values()[i]))throw new AssertionError(sampler.getClass()+" volume="+volume+" index="+i+" CPU="+expected.get(i)+" GPU="+result.values()[i]);
                            count+=expected.size();
                        }
                    }
            }
            GpuWorldgen.close();System.out.println("Exact CPU/GPU comparisons passed: "+count+" density samples");
        }finally{GpuWorldgen.close();SDLVideo.SDL_GL_DestroyContext(context);SDLVideo.SDL_DestroyWindow(window);SDLInit.SDL_Quit();}
    }
}
