package dev.faraway.k7q4m9.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.faraway.k7q4m9.lod.ByteBudget;
import dev.faraway.k7q4m9.diagnostics.RenderProfile.PageStats;
import java.util.TreeMap;

/** One active buffer plus a temporary growth destination. Uploads pause while its contents migrate. */
public final class AdaptiveBuffer implements AutoCloseable {
    enum Ready { YES, COPYING, LIMIT }
    private final GeometryArena owner;
    private final String label;
    private final int usage,stride,step,max;
    private final PageStats stats;
    GpuBuffer buffer;
    int capacity;
    private ByteBudget.Reservation memory,pendingMemory;
    private GpuBuffer pending;
    private int pendingCapacity;
    private long copyBytes,copied;
    private boolean closed;

    AdaptiveBuffer(GeometryArena owner,String label,int usage,int stride,int step,int max,PageStats stats) {
        this.owner=owner;this.label=label;this.usage=usage;this.stride=stride;this.step=step;this.max=max;this.stats=stats;
    }
    static int maxRecords(int stride) {
        long limit=RenderSystem.getDevice().getDeviceInfo().limits().maxMemoryAllocationSize();
        return (int)(Math.min(Integer.MAX_VALUE,limit>0?limit:Integer.MAX_VALUE)/stride);
    }
    static int round(int required,int step,int max) {
        long n=((long)Math.max(1,required)+step-1)/step*step;
        return n>max?0:(int)n;
    }
    void initialize(int required,boolean small) {
        int n=round(required,small?64:step,max);
        if(n==0)throw new GeometryArena.BudgetUnavailable();
        var lease=owner.budget.tryReserve((long)n*stride);
        if(lease==null)throw new GeometryArena.BudgetUnavailable();
        try{buffer=create(n);capacity=n;memory=lease;}
        catch(RuntimeException|Error failure){lease.close();throw failure;}
    }
    private GpuBuffer create(int n){return RenderSystem.getDevice().createBuffer(()->"FarAway "+label,usage|GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_COPY_SRC,(long)n*stride);}
    Ready ensure(int required,int used,boolean preserve) {
        if(closed)throw new IllegalStateException("Closed adaptive buffer");
        if(pending!=null)return Ready.COPYING;
        if(required<=capacity)return Ready.YES;
        int minimum=round(required,step,max);if(minimum==0)return Ready.LIMIT;
        // Every preserved growth copies the live prefix. Grow large arrays geometrically
        // while leaving most free VRAM available for sibling arrays and their migrations.
        long free=Math.max(0,owner.budget.limit()-owner.budget.used());
        long extraRecords=Math.min(64L<<20,free/16)/stride;
        long target=Math.min(max,Math.min(capacity+capacity/2L,minimum+extraRecords));
        int n=Math.max(minimum,(int)(target/step*step));
        var lease=owner.budget.tryReserve((long)n*stride);
        if(lease==null && n!=minimum){n=minimum;lease=owner.budget.tryReserve((long)n*stride);}
        if(lease==null)return Ready.LIMIT;
        GpuBuffer next;
        try{next=create(n);}catch(RuntimeException|Error failure){lease.close();throw failure;}
        pending=next;pendingMemory=lease;pendingCapacity=n;copyBytes=preserve?(long)used*stride:0;copied=0;
        if(copyBytes==0){activate();return Ready.YES;}
        owner.growing.add(this);return Ready.COPYING;
    }
    void advance() {
        if(pending==null||closed)return;
        long size=Math.min(copyBytes-copied,owner.copyRoom);
        if(size<=0||System.nanoTime()>=owner.copyDeadline)return;
        var encoder=RenderSystem.getDevice().createCommandEncoder();
        encoder.copyToBuffer(buffer.slice(copied,size),pending.slice(copied,size));encoder.submit();
        copied+=size;owner.copyRoom-=size;
        if(copied==copyBytes)activate();
    }
    private void activate() {
        var old=buffer;var oldMemory=memory;int oldCapacity=capacity;
        buffer=pending;memory=pendingMemory;capacity=pendingCapacity;pending=null;pendingMemory=null;
        owner.growing.remove(this);
        owner.deferRetirement(()->{old.close();oldMemory.close();});
        stats.grew(label,oldCapacity,capacity,copyBytes);
    }
    long bytes(){return (memory==null?0:memory.bytes())+(pendingMemory==null?0:pendingMemory.bytes());}
    @Override public void close() {
        if(closed)return;closed=true;owner.growing.remove(this);
        var active=buffer;var activeMemory=memory;var next=pending;var nextMemory=pendingMemory;
        Runnable release=()->{if(active!=null)active.close();if(activeMemory!=null)activeMemory.close();if(next!=null)next.close();if(nextMemory!=null)nextMemory.close();};
        if(pending!=null&&copied>0)owner.deferRetirement(release);else release.run();
        buffer=null;memory=null;pending=null;pendingMemory=null;
    }

    /** Independent, coalescing ranges. Free tail space is returned to the high-water mark. */
    public static final class Ranges {
        private final TreeMap<Integer,Integer> free=new TreeMap<>();
        private int end;
        public int end(){return end;}
        public int required(int count){if(count==0)return end;for(var e:free.entrySet())if(e.getValue()>=count)return end;return Math.addExact(end,count);}
        public int allocate(int count) {
            if(count<0)throw new IllegalArgumentException("Negative range");if(count==0)return 0;
            for(var e:free.entrySet())if(e.getValue()>=count){int at=e.getKey(),room=e.getValue();free.remove(at);if(room>count)free.put(at+count,room-count);return at;}
            int at=end;end=Math.addExact(end,count);return at;
        }
        public void release(int at,int count) {
            if(count==0)return;if(at<0||count<0||(long)at+count>end)throw new IllegalArgumentException("Invalid range");
            var low=free.floorEntry(at);if(low!=null&&low.getKey()+low.getValue()>at)throw new IllegalStateException("Range freed twice");
            var high=free.ceilingEntry(at);if(high!=null&&at+count>high.getKey())throw new IllegalStateException("Overlapping free ranges");
            if(low!=null&&low.getKey()+low.getValue()==at){at=low.getKey();count+=low.getValue();free.remove(low.getKey());}
            high=free.ceilingEntry(at);if(high!=null&&at+count==high.getKey()){count+=high.getValue();free.remove(high.getKey());}
            if(at+count==end)end=at;else free.put(at,count);
        }
        public int largestHole(){return free.values().stream().mapToInt(Integer::intValue).max().orElse(0);}
    }
}
