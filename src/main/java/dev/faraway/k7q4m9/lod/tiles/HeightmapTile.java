package dev.faraway.k7q4m9.lod.tiles;


import java.util.ArrayList;
import dev.faraway.k7q4m9.world.SurfaceGridSampler;
import java.util.HashMap;
import java.util.function.BooleanSupplier;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;

/** Immutable publication boundary. Mutable scratch samples never escape generation. */
public final class HeightmapTile {
    private HeightmapTile() {}

    public static final class Columns {
        private final TileKey key;
        private final int bottom,stepY,layers,cells,stride;
        private final short[] waterSurface;
        private final short[] terrainSurface;
        private final int[] waterColors;
        private final boolean[] wet;
        private final int[] surfaceColors;
        private final short[] surfaceMaterials;
        private final int[][] faceMaterials;
        private boolean blendColors=true,transparentWater;
        Columns(TileKey key,int bottom,int stepY,int layers) {
            this.key=key; this.bottom=bottom; this.stepY=stepY; this.layers=layers;
            this.cells=key.blocks()/key.spacing(); this.stride=cells+2;
            waterSurface=new short[stride*stride]; terrainSurface=new short[stride*stride]; waterColors=new int[stride*stride]; wet=new boolean[stride*stride]; surfaceColors=new int[stride*stride]; surfaceMaterials=new short[stride*stride]; faceMaterials=new int[stride*stride][];
        }
        public static Columns generate(TileKey key,SurfaceGridSampler sampler,BooleanSupplier cancelled) {
            return generate(key,sampler,cancelled,sampler.biomeBlendEnabled(key.spacing()));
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
            return fromSamples(key,sampler,cancelled,blendColors,ocean,false);
        }

        public static Columns fromSamples(TileKey key,SurfaceGridSampler sampler,BooleanSupplier cancelled,
                                          boolean blendColors,SurfaceSample[] ocean,boolean transparentWater) {
            int cells=key.blocks()/key.spacing(),stride=cells+2;
            if(ocean.length!=stride*stride) throw new IllegalArgumentException("Invalid surface grid size");
            int step=Math.min(key.spacing(),16), bottom=sampler.minY();
            int layers=(sampler.maxY()-bottom+1+step-1)/step;
            boolean allOcean=true;
            int highestGround=bottom;
            for(int z=-1;z<=cells;z++) for(int x=-1;x<=cells;x++) {
                if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                var sample=ocean[(z+1)*stride+x+1];
                if(!sample.water() || sample.waterTopY()!=sampler.seaLevel() || sample.terrainTopY()>=sampler.seaLevel()) allOcean=false;
                if(transparentWater)highestGround=Math.max(highestGround,sample.terrainTopY());
            }
            int meshLayers=transparentWater?Math.min(layers,Math.ceilDiv(highestGround-bottom,step)):allOcean?0:layers;
            var tile=new Columns(key,bottom,step,meshLayers);
            tile.blendColors=blendColors;tile.transparentWater=transparentWater;
            var materials=new java.util.IdentityHashMap<net.minecraft.world.level.block.state.BlockState,int[]>();
            for(int i=0;i<ocean.length;i++) {
                var sample=ocean[i];
                tile.surface(i%stride-1,i/stride-1,sample.terrainTopY(),sample.waterTopY(),sample.waterColor(),sample.water());
                tile.surfaceColors[i]=sample.color();
                tile.surfaceMaterials[i]=(short)sample.material();
                if(sample.materialState()!=null)tile.faceMaterials[i]=materials.computeIfAbsent(sample.materialState(),state -> {
                    var faces=new int[6];
                    for(int face=0;face<faces.length;face++)faces[face]=dev.faraway.k7q4m9.lod.mesh.TextureMaterial.block(state,face);
                    return faces;
                });
            }
            return tile;
        }
        void surface(int x,int z,int terrainY,int waterY,int color,boolean hasWater) {
            int i=(z+1)*stride+x+1;
            terrainSurface[i]=(short)terrainY; waterSurface[i]=(short)waterY; waterColors[i]=color; wet[i]=hasWater;
        }
        public int kind(int x,int y,int z) {
            return y>=0 && y<layers && (transparentWater || !wet(x,z)) && bottom+y*stepY<terrainSurface(x,z)?1:0;
        }
        public int material(int x,int z) { return Short.toUnsignedInt(surfaceMaterials[(z+1)*stride+x+1]); }
        public int material(int x,int z,int face) {
            int i=(z+1)*stride+x+1;
            var faces=faceMaterials[i];
            return faces==null?Short.toUnsignedInt(surfaceMaterials[i]):faces[face];
        }
        public boolean blendColors() { return blendColors; }
        public int surfaceColor(int x,int z) { return surfaceColors[(z+1)*stride+x+1]; }
        public int waterSurface(int x,int z) { return waterSurface[(z+1)*stride+x+1]; }
        public int terrainSurface(int x,int z) { return terrainSurface[(z+1)*stride+x+1]; }
        public boolean wet(int x,int z) { return wet[(z+1)*stride+x+1]; }
        public int waterColor(int x,int z) { return waterColors[(z+1)*stride+x+1]; }
        public boolean oceanOnly() { return layers==0; }
        public boolean transparentWater() { return transparentWater; }
        public int cells() { return cells; }
        public TileKey key() { return key; }
        public int bottom() { return bottom; }
        public int layers() { return layers; }
        public int stepY() { return stepY; }
    }

}
