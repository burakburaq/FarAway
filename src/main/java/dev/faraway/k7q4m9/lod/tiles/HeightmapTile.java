package dev.faraway.k7q4m9.lod.tiles;


import java.util.ArrayList;
import dev.faraway.k7q4m9.world.SurfaceGridSampler;
import java.util.HashMap;
import java.util.function.BooleanSupplier;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;

/** Immutable publication boundary. Mutable scratch samples never escape generation. */
public final class HeightmapTile {
    public static final int VERTICES = 33;
    public static final int HALO = 35;
    private final TileKey key;
    private final int verticesPerSide,haloSide;
    private final short[] heights, water, biomes, haloHeights,haloWater;
    private final boolean[] haloWet;
    private final short[] materials;
    private final byte[] flags;
    private final Material[] palette;
    private final int minY, maxY;
    HeightmapTile(TileKey key, SurfaceSample[] samples) {
        this.key = key;
        verticesPerSide=key.blocks()/key.spacing()+1; haloSide=verticesPerSide+2;
        int count = verticesPerSide * verticesPerSide;
        heights = new short[count]; water = new short[count]; biomes = new short[count];
        materials = new short[count]; flags = new byte[count]; haloHeights = new short[haloSide * haloSide];
        haloWater=new short[haloSide*haloSide]; haloWet=new boolean[haloSide*haloSide];
        var indices = new HashMap<Material, Integer>();
        var colors = new ArrayList<Material>();
        for (int i = 0; i < samples.length; i++) { haloHeights[i] = samples[i].terrainTopY(); haloWater[i]=samples[i].waterTopY(); haloWet[i]=samples[i].water(); }
        int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
        for (int z = 0; z < verticesPerSide; z++) for (int x = 0; x < verticesPerSide; x++) {
            int i = z * verticesPerSide + x;
            var sample = samples[(z + 1) * haloSide + x + 1];
            heights[i] = sample.terrainTopY(); water[i] = sample.waterTopY(); biomes[i] = (short)sample.biomeId();
            flags[i] = (byte)((sample.terrain() ? 1 : 0) | (sample.water() ? 2 : 0));
            Material color = new Material(sample.color(), sample.waterColor());
            Integer id = indices.get(color);
            if (id == null) {
                id = colors.size();
                if (id > 65535) throw new IllegalStateException("Material palette exceeds 65536 entries");
                colors.add(color); indices.put(color, id);
            }
            materials[i] = id.shortValue();
            if (sample.terrain()) { low = Math.min(low, heights[i]); high = Math.max(high, heights[i]); }
            if (sample.water()) high = Math.max(high, water[i]);
        }
        palette = colors.toArray(Material[]::new);
        minY = low == Integer.MAX_VALUE ? 0 : low;
        maxY = high == Integer.MIN_VALUE ? 0 : high;
    }
    public static HeightmapTile generate(TileKey key, dev.faraway.k7q4m9.world.SurfaceGridSampler sampler, BooleanSupplier cancelled) {
        int halo=key.blocks()/key.spacing()+3;
        var samples = sampler.sampleRegion(Math.subtractExact(key.originX(), key.spacing()), Math.subtractExact(key.originZ(), key.spacing()), halo, halo, key.spacing(), cancelled);
        return new HeightmapTile(key, samples);
    }

    /** Extend cell-centred samples only at the extra vertex halo row and column. */
    public static HeightmapTile fromCellSamples(TileKey key,SurfaceGridSampler sampler,SurfaceSample[] samples,BooleanSupplier cancelled) {
        int stride=key.blocks()/key.spacing()+2;
        if(samples.length!=stride*stride)throw new IllegalArgumentException("Invalid cell sample grid");
        return fromCellSamples(key,samples,sampleExtraHalo(key,sampler,cancelled));
    }

    public static SurfaceSample[] sampleExtraHalo(TileKey key,SurfaceGridSampler sampler,BooleanSupplier cancelled) {
        int stride=key.blocks()/key.spacing()+2,halo=stride+1;
        int originX=key.originX()-key.spacing(),originZ=key.originZ()-key.spacing();
        var extra=new SurfaceSample[2*stride+1];
        var east=sampler.sampleRegion(originX+stride*key.spacing(),originZ,1,stride,key.spacing(),cancelled);
        System.arraycopy(east,0,extra,0,stride);
        var south=sampler.sampleRegion(originX,originZ+stride*key.spacing(),halo,1,key.spacing(),cancelled);
        System.arraycopy(south,0,extra,stride,halo);
        return extra;
    }

    public static HeightmapTile fromCellSamples(TileKey key,SurfaceSample[] cells,SurfaceSample[] extra) {
        int stride=key.blocks()/key.spacing()+2,halo=stride+1;
        if(cells.length!=stride*stride || extra.length!=2*stride+1)throw new IllegalArgumentException("Invalid heightmap grid");
        var expanded=new SurfaceSample[halo*halo];
        for(int z=0;z<stride;z++) {
            System.arraycopy(cells,z*stride,expanded,z*halo,stride);
            expanded[z*halo+stride]=extra[z];
        }
        System.arraycopy(extra,stride,expanded,stride*halo,halo);
        return new HeightmapTile(key,expanded);
    }

    public int cells() { return verticesPerSide-1; }
    public int verticesPerSide() { return verticesPerSide; }
    public TileKey key() { return key; }
    public int height(int x, int z) { return heights[z * verticesPerSide + x]; }
    public int waterHeight(int x, int z) { return water[z * verticesPerSide + x]; }
    public int biome(int x, int z) { return Short.toUnsignedInt(biomes[z * verticesPerSide + x]); }
    public boolean terrain(int x, int z) { return (flags[z * verticesPerSide + x] & 1) != 0; }
    public boolean wet(int x, int z) { return (flags[z * verticesPerSide + x] & 2) != 0; }
    public Material material(int x, int z) { return palette[Short.toUnsignedInt(materials[z * verticesPerSide + x])]; }
    public int haloHeight(int x, int z) { return haloHeights[(z + 1) * haloSide + x + 1]; }
    public boolean haloWet(int x,int z) { return haloWet[(z+1)*haloSide+x+1]; }
    public int haloWaterHeight(int x,int z) { return haloWater[(z+1)*haloSide+x+1]; }
    public int minY() { return minY; }
    public int maxY() { return maxY; }
    public long payloadBytes() { return heights.length * 9L + haloHeights.length * 5L + palette.length * 8L; }
    public record Material(int terrainColor, int waterColor) {}

    /** Cell-centred heights and materials used by the stepped mesher. */
    public static final class Columns {
        private final TileKey key;
        private final int bottom,stepY,layers,cells,stride;
        private final short[] waterSurface;
        private final short[] terrainSurface;
        private final int[] waterColors;
        private final boolean[] wet;
        private final int[] surfaceColors;
        private final byte[] surfaceMaterials;
        private boolean blendColors=true;
        Columns(TileKey key,int bottom,int stepY,int layers) {
            this.key=key; this.bottom=bottom; this.stepY=stepY; this.layers=layers;
            this.cells=key.blocks()/key.spacing(); this.stride=cells+2;
            waterSurface=new short[stride*stride]; terrainSurface=new short[stride*stride]; waterColors=new int[stride*stride]; wet=new boolean[stride*stride]; surfaceColors=new int[stride*stride]; surfaceMaterials=new byte[stride*stride];
        }
        public static Columns generate(TileKey key,SurfaceGridSampler sampler,BooleanSupplier cancelled) {
            return generate(key,sampler,cancelled,dev.faraway.k7q4m9.client.LodSettings.blendEnabled(key.spacing()));
        }
        static Columns generate(TileKey key,SurfaceGridSampler sampler,BooleanSupplier cancelled,boolean blendColors) {
            return fromSamples(key,sampler,cancelled,blendColors,sampleSurface(key,sampler,cancelled));
        }
        public static dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[] sampleSurface(TileKey key,SurfaceGridSampler sampler,BooleanSupplier cancelled) {
            int cells=key.blocks()/key.spacing(),stride=cells+2;
            var ocean=sampler.sampleRegion(Math.subtractExact(key.originX(),key.spacing()),Math.subtractExact(key.originZ(),key.spacing()),stride,stride,key.spacing(),cancelled);
            if(ocean.length!=stride*stride) throw new IllegalStateException("Surface sampler returned an invalid grid size");
            return ocean;
        }
        public static Columns fromSamples(TileKey key,SurfaceGridSampler sampler,BooleanSupplier cancelled,boolean blendColors,dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[] ocean) {
            int cells=key.blocks()/key.spacing(),stride=cells+2;
            if(ocean.length!=stride*stride) throw new IllegalArgumentException("Invalid surface grid size");
            int step=Math.min(key.spacing(),16), bottom=sampler.minY();
            int layers=(sampler.maxY()-bottom+1+step-1)/step;
            boolean allOcean=true;
            for(int z=-1;z<=cells;z++) for(int x=-1;x<=cells;x++) {
                if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                var sample=ocean[(z+1)*stride+x+1];
                if(!sample.water() || sample.waterTopY()!=sampler.seaLevel() || sample.terrainTopY()>=sampler.seaLevel()) allOcean=false;
            }
            var tile=new Columns(key,bottom,step,allOcean?0:layers);
            tile.blendColors=blendColors;
            for(int i=0;i<ocean.length;i++) {
                var sample=ocean[i];
                tile.surface(i%stride-1,i/stride-1,sample.terrainTopY(),sample.waterTopY(),sample.waterColor(),sample.water());
                tile.surfaceColors[i]=sample.color();
                tile.surfaceMaterials[i]=(byte)sample.material();
            }
            return tile;
        }
        void surface(int x,int z,int terrainY,int waterY,int color,boolean hasWater) {
            int i=(z+1)*stride+x+1;
            terrainSurface[i]=(short)terrainY; waterSurface[i]=(short)waterY; waterColors[i]=color; wet[i]=hasWater;
        }
        public int kind(int x,int y,int z) {
            return y>=0 && y<layers && !wet(x,z) && bottom+y*stepY<terrainSurface(x,z)?1:0;
        }
        public int material(int x,int z) { return Byte.toUnsignedInt(surfaceMaterials[(z+1)*stride+x+1]); }
        public boolean blendColors() { return blendColors; }
        public int surfaceColor(int x,int z) { return surfaceColors[(z+1)*stride+x+1]; }
        public int waterSurface(int x,int z) { return waterSurface[(z+1)*stride+x+1]; }
        public int terrainSurface(int x,int z) { return terrainSurface[(z+1)*stride+x+1]; }
        public boolean wet(int x,int z) { return wet[(z+1)*stride+x+1]; }
        public int waterColor(int x,int z) { return waterColors[(z+1)*stride+x+1]; }
        public boolean oceanOnly() { return layers==0; }
        public int cells() { return cells; }
        public TileKey key() { return key; }
        public int bottom() { return bottom; }
        public int layers() { return layers; }
        public int stepY() { return stepY; }
    }

}
