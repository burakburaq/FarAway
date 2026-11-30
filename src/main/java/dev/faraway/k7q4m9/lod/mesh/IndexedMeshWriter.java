package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Writes four precise vertices per rectangle and six references, without triangle expansion. */
public final class IndexedMeshWriter implements TileMesh.Writer {
    private final ByteArrayOutputStream vertices=new ByteArrayOutputStream();
    private final ByteBuffer vertex=ByteBuffer.allocate(16).order(ByteOrder.nativeOrder());
    private int[] indices=new int[384];
    private int count,vertexCount;

    @Override public void quad(int face,float x,float y,float z,float dx,float dy,float dz,int a,int b,int c,int d) {
        var corners=VoxelMeshBuilder.FACE[face];
        int start=vertexCount;
        for(int corner=0;corner<4;corner++) {
            var p=corners[corner];vertex.clear();
            vertex.putFloat(x+p[0]*dx).putFloat(y+p[1]*dy).putFloat(z+p[2]*dz).putInt(switch(corner){case 0 -> a;case 1 -> b;case 2 -> c;default -> d;});
            vertices.writeBytes(vertex.array());vertexCount++;
        }
        ensure(6);
        for(int corner:VoxelMeshBuilder.TRIANGLES)indices[count++]=start+corner;
    }
    private void ensure(int extra) {
        if(indices.length-count<extra)indices=Arrays.copyOf(indices,Math.max(count+extra,indices.length*2));
    }
    @Override public TileMesh finish(TileKey key,byte[] fallback,byte[] water,int minY,int maxY) {
        if(fallback.length%48!=0)throw new IllegalArgumentException("Incomplete fallback triangle");
        int extra=fallback.length/16;
        ensure(extra);
        for(int i=0;i<extra;i++)indices[count++]=vertexCount+i;
        vertexCount+=extra;vertices.writeBytes(fallback);
        int stride=vertexCount<=65536?2:4;
        var refs=ByteBuffer.allocate(Math.multiplyExact(count,stride)).order(ByteOrder.nativeOrder());
        for(int i=0;i<count;i++)if(stride==2)refs.putShort((short)indices[i]);else refs.putInt(indices[i]);
        return new TileMesh(key,vertices.toByteArray(),refs.array(),water,minY,maxY,16,stride);
    }
}
