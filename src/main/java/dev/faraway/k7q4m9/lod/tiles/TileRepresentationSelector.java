package dev.faraway.k7q4m9.lod.tiles;


/** Representation policy shared by initial generation and replacement decisions. */
public final class TileRepresentationSelector {
    public enum Type { NONE, PLANE, HEIGHTMAP, VOXEL }

    public static Type select(TileKey key,int referenceY,int maxY,int threshold,
                              boolean planes,boolean heightmaps,boolean voxels,
                              boolean loadedVolume,boolean exposedVolume) {
        return select(key,maxY-referenceY,threshold,planes,heightmaps,voxels,loadedVolume,exposedVolume);
    }

    public static Type select(TileKey key,int deviation,int threshold,
                              boolean planes,boolean heightmaps,boolean voxels,
                              boolean loadedVolume,boolean exposedVolume) {
        if(!planes && !heightmaps && !voxels)return Type.NONE;
        if(planes && !heightmaps && !voxels)return Type.PLANE;
        if(voxels && !planes && !heightmaps)return Type.VOXEL;
        if(heightmaps && !planes && !voxels)return Type.HEIGHTMAP;
        if(planes && PlaneTile.usePlaneForDeviation(key,deviation,threshold))return Type.PLANE;
        if(voxels && loadedVolume && (exposedVolume || !heightmaps))return Type.VOXEL;
        if(heightmaps)return Type.HEIGHTMAP;
        return voxels?Type.VOXEL:Type.PLANE;
    }

    private TileRepresentationSelector() {}
}
