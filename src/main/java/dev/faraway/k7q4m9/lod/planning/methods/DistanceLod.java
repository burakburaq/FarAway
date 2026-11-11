package dev.faraway.k7q4m9.lod.planning.methods;

import dev.faraway.k7q4m9.lod.tiles.TileKey;

/** Immutable camera snapshot for radial, projection-scaled LOD selection. */
public record DistanceLod(double x, double y, double z, double minY, double maxY,
                          double screenScale) implements LodMethod {
    public double allowed(TileKey tile, double samplePixels) {
        return Math.max(1, distance(tile)) * samplePixels / screenScale;
    }

    public double distance(TileKey tile) {
        double dx = axis(x, tile.originX(), (double) tile.originX() + tile.blocks());
        double dy = axis(y, minY, maxY);
        double dz = axis(z, tile.originZ(), (double) tile.originZ() + tile.blocks());
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static double axis(double value, double min, double max) {
        return Math.max(0, Math.max(min - value, value - max));
    }
}
