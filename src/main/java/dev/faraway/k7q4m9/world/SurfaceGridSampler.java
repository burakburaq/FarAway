package dev.faraway.k7q4m9.world;

import java.util.function.BooleanSupplier;
import dev.faraway.k7q4m9.lod.mesh.TextureMaterial;

/** Supplies globally aligned surface samples, including the caller's tile halo. */
public interface SurfaceGridSampler {
    default boolean biomeBlendEnabled(int spacing){return dev.faraway.k7q4m9.client.LodSettings.blendEnabled(spacing);}
    default long seed() { return 0; }
    default VegetationField.Profile vegetationProfile(int biomeId) { return VegetationField.EMPTY_PROFILE; }
    default SurfaceSample sample(int x,int z,int spacing) {
        return sampleRegion(x,z,1,1,spacing,()->false)[0];
    }
    default SurfaceSample vegetationSurface(int x,int z,int spacing) { return sample(x,z,spacing); }
    default SurfaceSample placementSurface(int x,int z) { return sample(x,z,1); }
    int minY();
    int maxY();
    int seaLevel();
    SurfaceSample[] sampleRegion(int originX,int originZ,int width,int depth,int spacing,BooleanSupplier cancelled);

    /** One horizontal sample of the exposed terrain and water. */
    public record SurfaceSample(short terrainTopY,short waterTopY,int biomeId,int color,int waterColor,
                                boolean terrain,boolean water,int material,int foliageColor,
                                net.minecraft.world.level.block.state.BlockState materialState) {
        public SurfaceSample(short terrainTopY,short waterTopY,int biomeId,int color,int waterColor,
                             boolean terrain,boolean water,int material,int foliageColor) {
            this(terrainTopY,waterTopY,biomeId,color,waterColor,terrain,water,material,foliageColor,null);
        }
        public SurfaceSample(short terrainTopY,short waterTopY,int biomeId,int color,int waterColor,boolean terrain,boolean water) {
            this(terrainTopY,waterTopY,biomeId,color,waterColor,terrain,water,TextureMaterial.terrain(color),color);
        }
    }
}
