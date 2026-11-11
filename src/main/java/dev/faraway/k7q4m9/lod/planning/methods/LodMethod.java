package dev.faraway.k7q4m9.lod.planning.methods;

import dev.faraway.k7q4m9.lod.tiles.TileKey;

/** Returns the maximum horizontal sample spacing in world blocks. */
@FunctionalInterface
public interface LodMethod {
    double allowed(TileKey tile, double samplePixels);
}
