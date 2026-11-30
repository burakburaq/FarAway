package dev.faraway.k7q4m9.lod.cache;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import dev.faraway.k7q4m9.lod.mesh.TextureMaterial;
import dev.faraway.k7q4m9.lod.tiles.PlaneTile;
import dev.faraway.k7q4m9.lod.tiles.DimensionTile;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;
import java.io.*;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Renderer-independent terrain. No mesh buffers or session-local material IDs are stored. */
public record TileCacheData(int seaLevel,int maximumY,SurfaceSample[] cells,
                            PlaneTile plane,Map<BlockPos,BlockState> structures,DimensionTile dimension,Map<BlockPos,BlockState> treeRegion) {
    public TileCacheData(int seaLevel,int maximumY,SurfaceSample[] cells,PlaneTile plane,Map<BlockPos,BlockState> structures,DimensionTile dimension) {
        this(seaLevel,maximumY,cells,plane,structures,dimension,null);
    }
    public TileCacheData(int seaLevel,int maximumY,SurfaceSample[] cells,
                         PlaneTile plane,Map<BlockPos,BlockState> structures) {
        this(seaLevel,maximumY,cells,plane,structures,null);
    }
    public static TileCacheData dimension(DimensionTile terrain,Map<BlockPos,BlockState> decorations) {
        return new TileCacheData(terrain.minY(),terrain.maxY(),new SurfaceSample[0],null,decorations,terrain);
    }
    static final int VERSION=3;
    private static final int DIMENSION_VERSION=2;
    private static final int TREE_VERSION=4;
    public static TileCacheData trees(Map<BlockPos,BlockState> blocks) {
        return new TileCacheData(0,0,new SurfaceSample[0],null,null,null,Map.copyOf(blocks));
    }
    static final int MAX_BYTES=16*1024*1024;
    private static final int MAX_STRUCTURES=262_144;

    public long heapBytes() {
        return 128L+56L*(cells.length)
            +(plane==null?0:plane.bytes())+(structures==null?0:96L*structures.size())+(dimension==null?0:dimension.bytes())+(treeRegion==null?0:96L*treeRegion.size());
    }

    /** Conservative decoded size from the v1 row header, without materializing its BLOB. */
    static long estimatedHeapBytes(TileKey key,int rawBytes) {
        long side=key.blocks()/key.spacing(),stride=side+2,cells=stride*stride;
        long possibleStructures=Math.min(MAX_STRUCTURES,Math.max(0,rawBytes-24*cells)/10);
        return 128+56*(cells+2*stride+1)+4*side*side+96*possibleStructures;
    }

    byte[] encode() throws IOException {
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)) {
            if(treeRegion!=null) {
                out.writeInt(TREE_VERSION);
                writeStructures(out,treeRegion,new HashMap<>());
            } else if(dimension!=null) {
                out.writeInt(DIMENSION_VERSION);
                dimension.write(out);
                writeStructures(out,structures,new HashMap<>());
            } else {
                out.writeInt(VERSION);
                out.writeInt(seaLevel);
                out.writeInt(maximumY);
                var palette=new HashMap<BlockState,Integer>();
                writeSamples(out,cells,palette);
                out.writeBoolean(plane!=null);
                if(plane!=null) {
                    out.writeInt(plane.planeY());
                    out.write(plane.rgba());
                }
                writeStructures(out,structures,palette);
            }
        }
        if(bytes.size()>MAX_BYTES)throw new IOException("Tile payload too large");
        return bytes.toByteArray();
    }

    static TileCacheData decode(TileKey key,byte[] bytes) throws IOException {
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            int version=in.readInt(),side=key.blocks()/key.spacing(),stride=side+2;
            if(version==TREE_VERSION) {
                var blocks=readStructures(in,new java.util.ArrayList<>());
                if(blocks==null || in.read()!=-1)throw new IOException("Invalid tree region payload");
                return trees(blocks);
            }
            if(version==DIMENSION_VERSION) {
                if((long)stride*stride>MAX_BYTES/4)throw new IOException("Invalid dimension tile grid");
                var terrain=DimensionTile.read(in,stride*stride);
                var blocks=readStructures(in,new java.util.ArrayList<>());
                if(in.read()!=-1)throw new IOException("Unexpected dimension tile data");
                return dimension(terrain,blocks);
            }
            if(version!=VERSION && version!=1)throw new IOException("Unknown tile payload format");
            int sea=in.readInt(),maxY=in.readInt();
            if((long)stride*stride>MAX_BYTES/20 || (long)stride*stride*20>bytes.length)
                throw new IOException("Invalid tile sample grid");
            var palette=new java.util.ArrayList<BlockState>();
            var cells=readSamples(in,stride*stride,palette);
            if(version==1 && in.readBoolean())readSamples(in,2*stride+1,palette); // Preserve the old palette indices, discard retired smooth samples.
            PlaneTile plane=null;
            if(in.readBoolean()) {
                int planeY=in.readInt();
                int length=side*side*4;
                byte[] rgba=in.readNBytes(length);
                if(rgba.length!=length)throw new EOFException("Truncated plane texture");
                plane=new PlaneTile(key,planeY,side,rgba);
            }
            var structures=readStructures(in,palette);
            if(in.read()!=-1)throw new IOException("Unexpected tile payload data");
            return new TileCacheData(sea,maxY,cells,plane,structures);
        }
    }

    private static void writeStructures(DataOutputStream out,Map<BlockPos,BlockState> structures,Map<BlockState,Integer> palette) throws IOException {
        out.writeInt(structures==null?-1:structures.size());
        if(structures!=null)for(var block:structures.entrySet()) {
            out.writeLong(block.getKey().asLong());
            writeState(out,block.getValue(),palette);
        }
    }

    private static Map<BlockPos,BlockState> readStructures(DataInputStream in,java.util.List<BlockState> palette) throws IOException {
        int count=in.readInt();
        if(count< -1 || count>MAX_STRUCTURES || (long)count*10>in.available()) throw new IOException("Invalid structure payload size");
        Map<BlockPos,BlockState> structures=count<0?null:HashMap.newHashMap(count);
        for(int i=0;i<count;i++) {
            var pos=BlockPos.of(in.readLong());
            var state=readState(in,palette);
            if(state==null || structures.put(pos,state)!=null) throw new IOException("Invalid structure block");
        }
        return structures;
    }

    public static SurfaceSample[] resolveMaterials(SurfaceSample[] samples) {
        var resolved=new SurfaceSample[samples.length];
        var palette=new HashMap<BlockState,Integer>();
        for(int i=0;i<samples.length;i++) {
            var s=samples[i];
            var state=s.materialState();
            resolved[i]=state==null?s:new SurfaceSample(s.terrainTopY(),s.waterTopY(),s.biomeId(),s.color(),
                s.waterColor(),s.terrain(),s.water(),palette.computeIfAbsent(state,TextureMaterial::block),s.foliageColor(),state);
        }
        return resolved;
    }

    private static void writeSamples(DataOutputStream out,SurfaceSample[] samples,Map<BlockState,Integer> palette) throws IOException {
        for(var s:samples) {
            out.writeShort(s.terrainTopY()); out.writeShort(s.waterTopY());
            out.writeInt(s.biomeId()); out.writeInt(s.color()); out.writeInt(s.waterColor()); out.writeInt(s.foliageColor());
            out.writeByte((s.terrain()?1:0)|(s.water()?2:0));
            if(s.materialState()==null && (s.material()<0 || s.material()>TextureMaterial.lavaSurface()))
                throw new IOException("Surface material has no stable state");
            out.writeByte(s.materialState()==null?s.material():0);
            writeState(out,s.materialState(),palette);
        }
    }

    private static SurfaceSample[] readSamples(DataInputStream in,int count,java.util.List<BlockState> palette) throws IOException {
        if((long)count*24>in.available())throw new IOException("Truncated surface samples");
        var samples=new SurfaceSample[count];
        for(int i=0;i<count;i++) {
            short y=in.readShort(),water=in.readShort();
            int biome=in.readInt(),color=in.readInt(),waterColor=in.readInt(),foliage=in.readInt();
            int flags=in.readUnsignedByte(),material=in.readUnsignedByte();
            var state=readState(in,palette);
            if(flags>3 || material>TextureMaterial.lavaSurface())throw new IOException("Invalid sample material or flags");
            samples[i]=new SurfaceSample(y,water,biome,color,waterColor,(flags&1)!=0,(flags&2)!=0,material,foliage,state);
        }
        return samples;
    }

    private static void writeState(DataOutputStream out,BlockState state,Map<BlockState,Integer> palette) throws IOException {
        if(state==null) { out.writeShort(0); return; }
        var index=palette.get(state);
        if(index!=null) { out.writeShort(index); return; }
        int next=palette.size()+1;
        if(next>65535)throw new IOException("Too many block states");
        palette.put(state,next);
        out.writeShort(next);
        out.writeUTF(BlockState.CODEC.encodeStart(JsonOps.INSTANCE,state).getOrThrow().toString());
    }

    private static BlockState readState(DataInputStream in,java.util.List<BlockState> palette) throws IOException {
        int index=in.readUnsignedShort();
        if(index==0)return null;
        if(index<=palette.size())return palette.get(index-1);
        if(index!=palette.size()+1)throw new IOException("Invalid block-state palette index");
        var state=BlockState.CODEC.parse(JsonOps.INSTANCE,JsonParser.parseString(in.readUTF())).getOrThrow();
        palette.add(state);
        return state;
    }
}
