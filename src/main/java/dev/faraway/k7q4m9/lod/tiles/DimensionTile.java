package dev.faraway.k7q4m9.lod.tiles;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Seed-derived terrain without renderer objects or runtime material IDs. Includes a one-column halo. */
public sealed interface DimensionTile permits DimensionTile.End,DimensionTile.Nether {
    int minY();
    int maxY();
    long bytes();
    void write(DataOutputStream out) throws IOException;

    record End(int[] offsets,short[] intervals) implements DimensionTile {
        @Override public int minY() { return 0; }
        @Override public int maxY() { return 128; }
        @Override public long bytes() { return 48L+offsets.length*4L+intervals.length*2L; }
        @Override public void write(DataOutputStream out) throws IOException {
            if(intervals.length==0){out.writeByte(3);return;}
            out.writeByte(1);
            out.writeInt(intervals.length);
            for(int i=1;i<offsets.length;i++)out.writeByte(offsets[i]-offsets[i-1]);
            for(short interval:intervals)out.writeShort(interval);
        }
        public static int bottom(short interval) { return interval&255; }
        public static int top(short interval) { return (interval&65535)>>>8; }
    }

    record Nether(int step,long[] solid,long[] lava,byte[] material) implements DimensionTile {
        private static final Block[] PALETTE={Blocks.AIR,Blocks.NETHERRACK,Blocks.LAVA,Blocks.BEDROCK,Blocks.BASALT,
            Blocks.BLACKSTONE,Blocks.CRIMSON_NYLIUM,Blocks.GRAVEL,Blocks.NETHER_WART_BLOCK,Blocks.SOUL_SAND,
            Blocks.SOUL_SOIL,Blocks.WARPED_NYLIUM,Blocks.WARPED_WART_BLOCK,Blocks.MAGMA_BLOCK,Blocks.LAVA};
        public static final int AIR=0,ROCK=1,LAVA=2,BEDROCK=3,FLOWING_LAVA=14;

        @Override public int minY() { return 0; }
        @Override public int maxY() { return 128; }
        public int layers() { return maxY()/step; }
        public int words() { return Math.ceilDiv(layers(),64); }
        @Override public long bytes() { return 64L+(solid.length+lava.length)*8L+(material==null?0:material.length); }
        public long occupied(int column,int word) { return solid[column*words()+word]|lava[column*words()+word]; }
        public int state(int column,int y) {
            if(y<0 || y>=layers())return AIR;
            int index=column*words()+(y>>>6);
            long bit=1L<<(y&63);
            if(((lava[index]|solid[index])&bit)==0)return AIR;
            boolean fluid=(lava[index]&bit)!=0;
            int cell=column*layers()+y;
            int id=material==null?0:(material[cell>>>1]>>>((cell&1)*4))&15;
            if(fluid)return id==FLOWING_LAVA?FLOWING_LAVA:LAVA;
            return id==0?(y==layers()-1?BEDROCK:ROCK):id;
        }
        public static boolean isLava(int id) { return id==LAVA || id==FLOWING_LAVA; }
        public static int paletteSize() { return PALETTE.length; }
        public static BlockState block(int id) { return PALETTE[id].defaultBlockState(); }
        public static int id(BlockState state) {
            if(state.isAir())return AIR;
            if(state.is(Blocks.LAVA))return state.getFluidState().isSource()?LAVA:FLOWING_LAVA;
            for(int i=1;i<PALETTE.length;i++)if(state.is(PALETTE[i]))return i;
            return ROCK;
        }
        @Override public void write(DataOutputStream out) throws IOException {
            out.writeByte(2);
            out.writeByte(step);
            out.writeBoolean(material!=null);
            for(long word:solid)out.writeLong(word);
            for(long word:lava)out.writeLong(word);
            if(material!=null)out.write(material);
        }
    }

    static DimensionTile read(DataInputStream in,int columns) throws IOException {
        int type=in.readUnsignedByte();
        if(type==3)return new End(new int[Math.addExact(columns,1)],new short[0]);
        if(type==1) {
            int count=in.readInt();
            if(count<0 || count>64L*columns || columns+2L*count>in.available())throw new IOException("Invalid End intervals");
            var offsets=new int[columns+1];
            for(int i=1;i<=columns;i++)offsets[i]=offsets[i-1]+in.readUnsignedByte();
            if(offsets[columns]!=count)throw new IOException("Invalid End columns");
            var intervals=new short[count];
            for(int column=0;column<columns;column++) {
                int last=0;
                for(int i=offsets[column];i<offsets[column+1];i++) {
                    short value=in.readShort();
                    if(End.bottom(value)<last || End.top(value)<=End.bottom(value) || End.top(value)>128)
                        throw new IOException("Invalid End interval bounds");
                    intervals[i]=value;
                    last=End.top(value);
                }
            }
            return new End(offsets,intervals);
        }
        if(type!=2)throw new IOException("Unknown dimension tile type");
        int step=in.readUnsignedByte();
        if(step!=1 && step!=2 && step!=4)throw new IOException("Invalid Nether sample step");
        boolean colored=in.readBoolean();
        int layers=128/step,words=columns*Math.ceilDiv(layers,64),colors=colored?Math.ceilDiv(columns*layers,2):0;
        if(16L*words+colors>in.available())throw new IOException("Truncated Nether terrain");
        var solid=new long[words];var lava=new long[words];
        for(int i=0;i<words;i++)solid[i]=in.readLong();
        for(int i=0;i<words;i++)lava[i]=in.readLong();
        var materials=colored?in.readNBytes(colors):null;
        if(materials!=null)for(byte value:materials)
            if((value&15)>=Nether.PALETTE.length || ((value&255)>>>4)>=Nether.PALETTE.length)throw new IOException("Invalid Nether material");
        return new Nether(step,solid,lava,materials);
    }
}
