package dev.faraway.k7q4m9.world;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import dev.faraway.k7q4m9.client.FarAwayClient;

/** Batches independent tile grids against one world-owned, seed-specific surface program. */
final class VulkanSurfaceHeights implements AutoCloseable {
    record Grid(int x,int z,int width,int depth,int step){
        int size(){return width*depth;}
        int index(int bx,int bz){
            int dx=bx-x,dz=bz-z;
            if(dx<0 || dz<0 || dx>=(long)width*step || dz>=(long)depth*step || (dx%step)!=0 || (dz%step)!=0)return -1;
            return dz/step*width+dx/step;
        }
        // FP32 coordinates lose fractional noise precision far from the origin.
        boolean supported(){
            return width>0 && depth>0 && (long)width*depth<=VulkanHeightKernel.CAPACITY
                && x>=-131072 && z>=-131072 && (long)x+(width-1L)*step<=131072 && (long)z+(depth-1L)*step<=131072;
        }
    }
    record Heights(Grid grid,int[] values){}
    private record Job(Grid grid,CompletableFuture<Heights> result){}
    private final LinkedHashMap<Grid,CompletableFuture<Heights>> cache=new LinkedHashMap<>(64,.75f,true);
    private final ArrayDeque<Job> waiting=new ArrayDeque<>();
    private final ExecutorService owner=Executors.newSingleThreadExecutor(r->{
        var thread=new Thread(r,"FarAway Vulkan surface");thread.setDaemon(true);return thread;
    });
    private final Supplier<DensitySampler.Bound> envelope;
    private final int minY,maxY;
    private VulkanHeightKernel kernel;
    private boolean scheduled,closed;
    private volatile boolean unavailable;
    private volatile long columns,batches;
    private final java.util.concurrent.atomic.LongAdder heightReads=new java.util.concurrent.atomic.LongAdder();
    VulkanSurfaceHeights(Supplier<DensitySampler.Bound> envelope,int minY,int maxY){
        this.envelope=envelope;this.minY=minY;this.maxY=maxY;
    }
    Heights get(Grid grid){
        if(unavailable || !grid.supported())return null;
        CompletableFuture<Heights> result;
        synchronized(this){
            if(closed || unavailable)return null;
            result=cache.get(grid);
            if(result==null){
                if(cache.size()>=128){
                    var it=cache.values().iterator();
                    while(it.hasNext()){if(it.next().isDone()){it.remove();break;}}
                    if(cache.size()>=128)return null;
                }
                result=new CompletableFuture<>();
                cache.put(grid,result);
                waiting.addLast(new Job(grid,result));
                if(!scheduled){scheduled=true;owner.execute(this::drain);}
            }
        }
        CachePause.waitFor(result);
        return result.getNow(null);
    }
    private void drain(){
        var jobs=new ArrayList<Job>();
        try{
            if(kernel==null){
                var bound=envelope.get();
                kernel=VulkanHeightKernel.open(new WorldgenProgram(bound,true));
                validate(bound);
            }
            for(;;){
                jobs.clear();
                int size=0;
                synchronized(this){
                    if(closed || waiting.isEmpty()){scheduled=false;return;}
                    while(!waiting.isEmpty() && size+waiting.peekFirst().grid.size()<=VulkanHeightKernel.CAPACITY){
                        var job=waiting.removeFirst();size+=job.grid.size();jobs.add(job);
                    }
                }
                var coordinates=new int[size*2];
                int cursor=0;
                for(var job:jobs){
                    var grid=job.grid;
                    for(int z=0;z<grid.depth;z++)for(int x=0;x<grid.width;x++){
                        coordinates[cursor++]=grid.x+x*grid.step;
                        coordinates[cursor++]=grid.z+z*grid.step;
                    }
                }
                var values=kernel.dispatch(coordinates,size,minY,maxY);
                columns+=size;batches++;cursor=0;
                for(var job:jobs){
                    int end=cursor+job.grid.size();
                    job.result.complete(new Heights(job.grid,jobs.size()==1?values:Arrays.copyOfRange(values,cursor,end)));
                    cursor=end;
                }
            }
        }catch(Throwable failure){
            synchronized(this){unavailable=true;scheduled=false;waiting.clear();cache.values().forEach(f->f.complete(null));cache.clear();}
            release();
            FarAwayClient.LOGGER.warn("Vulkan surface CPU fallback",failure);
        }
    }
    private void validate(DensitySampler.Bound density){
        var random=new Random(289113L);int count=128;
        int[] coordinates=new int[2*count];
        for(int i=0;i<coordinates.length;i++)coordinates[i]=random.nextInt(-131072,131073);
        var heights=kernel.dispatch(coordinates,count,minY,maxY);
        int sum=0,max=0;
        for(int i=0;i<count;i++){
            int lo=minY,hi=maxY+1;
            while(hi-lo>1){
                int mid=lo+(hi-lo)/2;
                if(density.sampleValue(coordinates[i*2],mid,coordinates[i*2+1])>0f)lo=mid;else hi=mid;
            }
            int delta=Math.abs(hi-heights[i]);sum+=delta;max=Math.max(max,delta);
        }
        if(sum>count || max>12)throw new IllegalStateException("Surface height validation failed, sum="+sum+" max="+max);
        FarAwayClient.LOGGER.info("Vulkan FP32 surface ready: adapter={} referenceColumns={} meanAbsY={} maxAbsY={}",
            kernel.adapter(),count,sum/(double)count,max);
    }
    void recordHeightRead(){heightReads.increment();}
    String status(){return " vulkanSurface{columns="+columns+", batches="+batches+", heightReads="+heightReads.sum()+", unavailable="+unavailable+"}";}
    private void release(){if(kernel!=null){kernel.close();kernel=null;}}
    @Override public synchronized void close(){
        if(closed)return;
        closed=true;waiting.clear();cache.values().forEach(f->f.complete(null));cache.clear();
        owner.execute(this::release);owner.shutdown();
    }
}
