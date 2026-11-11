package dev.faraway.k7q4m9.lod.tiles;

import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Bounded 3D terrain occupancy with full block-state IDs and a sampled surface halo. */
public final class VoxelTile {
    /** Half-open voxel interval; heights are absolute dimension coordinates. */
    public record VerticalRange(int minY, int maxY, int step) {
        public VerticalRange {
            if(maxY<=minY || step<1)throw new IllegalArgumentException("Invalid voxel vertical range");
        }
        public int layers() { return Math.ceilDiv(maxY-minY,step); }
    }

    private final HeightmapTile.Columns surface;
    private final VerticalRange range;
    private final int[] states;
    private final int stride;
    private final int airId;
    private final boolean[] exterior;
    private final boolean synthetic;
    private boolean exposedVolume;

    private VoxelTile(HeightmapTile.Columns surface,VerticalRange range,boolean synthetic) {
        this.surface=surface;
        this.range=range;
        this.synthetic=synthetic;
        stride=surface.cells()+2;
        states=new int[Math.multiplyExact(Math.multiplyExact(stride,stride),range.layers())];
        exterior=new boolean[states.length];
        airId=Block.getId(Blocks.AIR.defaultBlockState());
        if(airId!=0)java.util.Arrays.fill(states,airId);
    }

    @FunctionalInterface public interface BlockSampler {
        BlockState state(int x,int y,int z);
    }

    public static VoxelTile generate(HeightmapTile.Columns surface,VerticalRange range,
                                     BlockSampler snapshot,BooleanSupplier cancelled) {
        var tile=new VoxelTile(surface,range,snapshot==null);
        int cells=surface.cells(),spacing=surface.key().spacing();
        int fallback=Block.getId(Blocks.STONE.defaultBlockState());
        for(int z=-1;z<=cells;z++)for(int x=-1;x<=cells;x++) {
            if(cancelled.getAsBoolean())throw new CancellationException();
            int bx=surface.key().originX()+x*spacing,bz=surface.key().originZ()+z*spacing;
            for(int y=0;y<range.layers();y++) {
                int by=range.minY()+y*range.step();
                if(by>=surface.terrainSurface(x,z) || surface.wet(x,z))continue;
                int id=fallback;
                if(snapshot!=null) {
                    var state=snapshot.state(bx,by,bz);
                    if(state.isAir() || !state.getFluidState().isEmpty() || state.getRenderShape()!=net.minecraft.world.level.block.RenderShape.MODEL) {
                        continue;
                    }
                    id=Block.getId(state);
                }
                tile.states[tile.index(x,y,z)]=id;
            }
        }
        tile.findExterior(cancelled);
        return tile;
    }

    private void findExterior(BooleanSupplier cancelled) {
        int[] queue=new int[states.length];
        int head=0,tail=0,plane=stride*stride,layers=range.layers();
        for(int y=0;y<layers;y++)for(int z=0;z<stride;z++)for(int x=0;x<stride;x++) {
            int i=(y*stride+z)*stride+x;
            if((x==0 || z==0 || x==stride-1 || z==stride-1 || y==layers-1)
                && states[i]==airId) {
                exterior[i]=true;queue[tail++]=i;
            }
        }
        while(head<tail) {
            if((head&4095)==0 && cancelled.getAsBoolean())throw new CancellationException();
            int i=queue[head++],x=i%stride,z=i/stride%stride,y=i/plane;
            if(x>0)tail=visit(i-1,queue,tail);
            if(x+1<stride)tail=visit(i+1,queue,tail);
            if(z>0)tail=visit(i-stride,queue,tail);
            if(z+1<stride)tail=visit(i+stride,queue,tail);
            if(y>0)tail=visit(i-plane,queue,tail);
            if(y+1<layers)tail=visit(i+plane,queue,tail);
            if(x>0 && z>0 && x<stride-1 && z<stride-1
                && !surface.wet(x-1,z-1) && range.minY()+y*range.step()<surface.terrainSurface(x-1,z-1))exposedVolume=true;
        }
    }

    private int visit(int index,int[] queue,int tail) {
        if(!exterior[index] && states[index]==airId) {
            exterior[index]=true;queue[tail++]=index;
        }
        return tail;
    }

    private int index(int x,int y,int z) { return (y*stride+z+1)*stride+x+1; }
    public BlockState state(int x,int y,int z) {
        if(y<0 || y>=range.layers() || x< -1 || z< -1 || x>=stride-1 || z>=stride-1)return Blocks.AIR.defaultBlockState();
        return Block.stateById(states[index(x,y,z)]);
    }
    public boolean solid(int x,int y,int z) { return y>=0 && y<range.layers() && x>=-1 && z>=-1 && x<stride-1 && z<stride-1 && states[index(x,y,z)]!=airId; }
    public boolean visibleAir(int x,int y,int z) {
        if(y<0 || y>=range.layers() || x< -1 || z< -1 || x>=stride-1 || z>=stride-1)return true;
        return exterior[index(x,y,z)];
    }
    public boolean exposedVolume() { return exposedVolume; }
    public boolean synthetic() { return synthetic; }
    public HeightmapTile.Columns surface() { return surface; }
    public VerticalRange range() { return range; }
    public TileKey key() { return surface.key(); }
    public long bytes() { return states.length*5L; }
}
