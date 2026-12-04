package dev.faraway.k7q4m9.lod.tiles;

import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Immutable SoA vertical runs, including air. Visibility floods connected air intervals, not dense cells. */
public final class VoxelTile {
    public record VerticalRange(int minY,int maxY,int step) {
        public VerticalRange {if(maxY<=minY||step<1)throw new IllegalArgumentException("Invalid voxel vertical range");}
        public int layers(){return Math.ceilDiv(maxY-minY,step);}
    }
    @FunctionalInterface public interface BlockSampler {BlockState state(int x,int y,int z);}
    private static final class Workspace {final IntArrayList ends=new IntArrayList(),states=new IntArrayList();int[] queue=new int[0];}
    private static final ThreadLocal<Workspace> WORK=ThreadLocal.withInitial(Workspace::new);
    private final HeightmapTile.Columns surface;
    private final VerticalRange range;
    private final int stride,airId;
    private final boolean synthetic;
    private final int[] offsets,ends,states;
    private final boolean[] exterior;
    private boolean exposedVolume;
    private VoxelTile(HeightmapTile.Columns surface,VerticalRange range,boolean synthetic,int[] offsets,int[] ends,int[] states){
        this.surface=surface;this.range=range;this.synthetic=synthetic;this.offsets=offsets;this.ends=ends;this.states=states;
        stride=surface.cells()+2;airId=Block.getId(Blocks.AIR.defaultBlockState());exterior=new boolean[states.length];
    }
    public static VoxelTile generate(HeightmapTile.Columns surface,VerticalRange range,BlockSampler snapshot,BooleanSupplier cancelled){
        int stride=surface.cells()+2,layers=range.layers(),air=Block.getId(Blocks.AIR.defaultBlockState()),stone=Block.getId(Blocks.STONE.defaultBlockState());
        var offsets=new int[stride*stride+1];var work=WORK.get();work.ends.clear();work.states.clear();
        for(int z=-1;z<=surface.cells();z++)for(int x=-1;x<=surface.cells();x++){
            check(cancelled);int column=(z+1)*stride+x+1;offsets[column]=work.ends.size();
            int topY=surface.terrainSurface(x,z);
            if(surface.wet(x,z)) {
                if(!surface.transparentWater())topY=range.minY();
                else {
                    int maximumStep=Math.floorDiv(surface.waterSurface(x,z)-1-range.minY(),range.step());
                    topY=Math.min(topY,range.minY()+maximumStep*range.step());
                }
            }
            int top=Math.clamp(Math.ceilDiv(topY-range.minY(),range.step()),0,layers);
            if(snapshot==null){if(top>0){work.ends.add(top);work.states.add(stone);}if(top<layers){work.ends.add(layers);work.states.add(air);}}
            else {
                int bx=surface.key().originX()+x*surface.key().spacing(),bz=surface.key().originZ()+z*surface.key().spacing(),previous=air;
                for(int y=0;y<top;y++){
                    if((y&255)==0)check(cancelled);
                    var state=snapshot.state(bx,range.minY()+y*range.step(),bz);
                    int id=state.isAir()||!state.getFluidState().isEmpty()||state.getRenderShape()!=net.minecraft.world.level.block.RenderShape.MODEL?air:Block.getId(state);
                    if(y>0&&id!=previous){work.ends.add(y);work.states.add(previous);}previous=id;
                }
                if(top>0&&(top==layers||previous!=air)){work.ends.add(top);work.states.add(previous);}
                if(top<layers){work.ends.add(layers);work.states.add(air);} // The final air run also covers a trailing air sample below the surface.
            }
            offsets[column+1]=work.ends.size();
        }
        var tile=new VoxelTile(surface,range,snapshot==null,offsets,work.ends.toIntArray(),work.states.toIntArray());
        WorldgenProfiler.count(WorldgenProfiler.Counter.VOXEL_SEGMENTS,tile.states.length);
        tile.findExterior(cancelled,work);
        work.ends.clear();work.states.clear();
        if(work.ends.elements().length>262144)work.ends.trim(65536);if(work.states.elements().length>262144)work.states.trim(65536);if(work.queue.length>262144)work.queue=new int[0];
        return tile;
    }
    private void findExterior(BooleanSupplier cancelled,Workspace work){
        if(synthetic){for(int i=0;i<states.length;i++)exterior[i]=states[i]==airId;return;}
        if(work.queue.length<states.length)work.queue=new int[states.length];var queue=work.queue;int head=0,tail=0;
        for(int z=0;z<stride;z++)for(int x=0;x<stride;x++)for(int r=offsets[z*stride+x];r<offsets[z*stride+x+1];r++){
            if(states[r]==airId&&(x==0||z==0||x==stride-1||z==stride-1||ends[r]==range.layers())){exterior[r]=true;queue[tail++]=r;}
        }
        while(head<tail){
            if((head&1023)==0)check(cancelled);int run=queue[head++];int column=columnOf(run),x=column%stride,z=column/stride;
            int low=run==offsets[column]?0:ends[run-1],high=ends[run];
            if(x>0)tail=visit(column-1,low,high,queue,tail);if(x+1<stride)tail=visit(column+1,low,high,queue,tail);
            if(z>0)tail=visit(column-stride,low,high,queue,tail);if(z+1<stride)tail=visit(column+stride,low,high,queue,tail);
            if(x>0&&z>0&&x<stride-1&&z<stride-1&&!surface.wet(x-1,z-1)&&range.minY()+low*range.step()<surface.terrainSurface(x-1,z-1))exposedVolume=true;
        }
    }
    private int columnOf(int run){int low=0,high=offsets.length-1;while(low+1<high){int middle=(low+high)>>>1;if(offsets[middle]<=run)low=middle;else high=middle;}return low;}
    private int visit(int column,int low,int high,int[] queue,int tail){
        int first=findRun(column,low),previous=first==offsets[column]?0:ends[first-1];
        for(int r=first;r<offsets[column+1];r++){int end=ends[r];if(previous>=high)break;if(states[r]==airId&&!exterior[r]){exterior[r]=true;queue[tail++]=r;}previous=end;}return tail;
    }
    public int firstRun(int x,int z){return offsets[(z+1)*stride+x+1];}
    public int afterRun(int x,int z){return offsets[(z+1)*stride+x+2];}
    public int runEnd(int run){return ends[run];}
    public int runState(int run){return states[run];}
    public boolean airRun(int run){return states[run]==airId;}
    public boolean exteriorRun(int run){return exterior[run];}
    private int findRun(int column,int y){int low=offsets[column],high=offsets[column+1];while(low<high){int middle=(low+high)>>>1;if(ends[middle]<=y)low=middle+1;else high=middle;}return low;}
    public int runAt(int x,int y,int z){return findRun((z+1)*stride+x+1,y);}
    private boolean inside(int x,int y,int z){return y>=0&&y<range.layers()&&x>=-1&&z>=-1&&x<stride-1&&z<stride-1;}
    public BlockState state(int x,int y,int z){return inside(x,y,z)?Block.stateById(states[runAt(x,y,z)]):Blocks.AIR.defaultBlockState();}
    public boolean solid(int x,int y,int z){return inside(x,y,z)&&states[runAt(x,y,z)]!=airId;}
    public boolean visibleAir(int x,int y,int z){return !inside(x,y,z)||exterior[runAt(x,y,z)];}
    public boolean exposedVolume(){return exposedVolume;}
    public boolean synthetic(){return synthetic;}
    public HeightmapTile.Columns surface(){return surface;}
    public VerticalRange range(){return range;}
    public TileKey key(){return surface.key();}
    public long bytes(){return 4L*(offsets.length+ends.length+states.length)+exterior.length;}
    private static void check(BooleanSupplier cancelled){if(cancelled.getAsBoolean())throw new CancellationException();}
}
