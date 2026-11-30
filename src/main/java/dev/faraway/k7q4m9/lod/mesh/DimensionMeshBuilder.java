package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.DimensionTile;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import net.minecraft.world.level.block.Blocks;

/** Emits only exposed faces from End intervals or Nether occupancy masks. */
public final class DimensionMeshBuilder {
    public TileMesh build(TileKey key,DimensionTile data,BooleanSupplier cancelled) { return build(key,data,cancelled,false); }
    public TileMesh build(TileKey key,DimensionTile data,BooleanSupplier cancelled,boolean binary) {return build(key,data,cancelled,binary,TileMesh.Format.INDEXED);}
    public TileMesh build(TileKey key,DimensionTile data,BooleanSupplier cancelled,boolean binary,TileMesh.Format format) {
        var output=new Faces(key,binary,format);
        if(binary && data instanceof DimensionTile.End)output.collected=new BinaryGreedyMesher.Faces();
        int side=key.blocks()/key.spacing(),stride=side+2;
        switch(data) {
            case DimensionTile.End end -> endFaces(end,side,stride,output,cancelled);
            case DimensionTile.Nether nether -> netherFaces(nether,side,stride,output,cancelled);
        }
        if(output.collected!=null)output.collected.emit(cancelled,(f,plane,u,v,w,h,material,rgb) -> {
            int x=f<2?plane:u,y=f<2 || f>=4?v:plane,z=f<2?u:f>=4?plane:v;
            output.writer.quad(f,x*(float)key.spacing(),y,z*(float)key.spacing(),
                (f<2?1:w)*(float)key.spacing(),f<2 || f>=4?h:1,(f<2?w:f>=4?1:h)*(float)key.spacing(),output.writer.dimensionColor(material,f,false));
        });
        return output.writer.finish(key,new byte[0],new byte[0],
            output.minY==Integer.MAX_VALUE?data.minY():output.minY,
            output.maxY==Integer.MIN_VALUE?data.minY():output.maxY);
    }

    private static void endFaces(DimensionTile.End tile,int side,int stride,Faces output,BooleanSupplier cancelled) {
        if(tile.intervals().length==0)return;
        var caps=new TreeMap<Integer,boolean[]>();
        var stone=Blocks.END_STONE.defaultBlockState();
        int[] materials=new int[6];
        for(int face=0;face<6;face++)materials[face]=TextureMaterial.block(stone,face);
        for(int z=0;z<side;z++)for(int x=0;x<side;x++) {
            check(cancelled);
            int column=(z+1)*stride+x+1;
            for(int i=tile.offsets()[column];i<tile.offsets()[column+1];i++) {
                short interval=tile.intervals()[i];
                int bottom=DimensionTile.End.bottom(interval),top=DimensionTile.End.top(interval);
                caps.computeIfAbsent(bottom*2,unused -> new boolean[side*side])[z*side+x]=true;
                caps.computeIfAbsent(top*2+1,unused -> new boolean[side*side])[z*side+x]=true;
                endSide(tile,column-1,0,x,z,bottom,top,materials[0],output);
                endSide(tile,column+1,1,x,z,bottom,top,materials[1],output);
                endSide(tile,column-stride,4,x,z,bottom,top,materials[4],output);
                endSide(tile,column+stride,5,x,z,bottom,top,materials[5],output);
            }
        }
        int[] mask=new int[side*side];
        for(var cap:caps.entrySet()) {
            check(cancelled);
            int face=(cap.getKey()&1)==0?2:3,y=cap.getKey()/2;
            if(output.binary) {
                for(int z=0;z<side;z++)for(int x=0;x<side;x++)
                    if(cap.getValue()[z*side+x])output.quad(face,x,y,z,1,0,1,materials[face],false);
                continue;
            }
            for(int i=0;i<mask.length;i++)mask[i]=cap.getValue()[i]?1:0;
            int material=materials[face];
            GreedyMesher.merge(mask,side,side,cancelled,(x,z,w,h,id) -> output.quad(face,x,y,z,w,0,h,material,false));
        }
    }

    private static void endSide(DimensionTile.End tile,int neighbor,int face,int x,int z,int bottom,int top,int material,Faces output) {
        int cursor=bottom;
        for(int i=tile.offsets()[neighbor];i<tile.offsets()[neighbor+1] && cursor<top;i++) {
            short other=tile.intervals()[i];
            int from=DimensionTile.End.bottom(other),to=DimensionTile.End.top(other);
            if(to<=cursor)continue;
            int end=Math.min(from,top);
            if(end>cursor)output.quad(face,x,cursor,z,1,end-cursor,1,material,false);
            cursor=Math.max(cursor,to);
        }
        if(cursor<top)output.quad(face,x,cursor,z,1,top-cursor,1,material,false);
    }

    private static void netherFaces(DimensionTile.Nether tile,int side,int stride,Faces output,BooleanSupplier cancelled) {
        int layers=tile.layers(),words=tile.words(),step=tile.step();
        int[][] materials=new int[6][DimensionTile.Nether.paletteSize()];
        int materialCount=tile.material()==null?DimensionTile.Nether.BEDROCK+1:DimensionTile.Nether.paletteSize();
        for(int face=0;face<6;face++)for(int id=1;id<materialCount;id++)
            materials[face][id]=DimensionTile.Nether.isLava(id)?TextureMaterial.lavaFace(face,id==DimensionTile.Nether.LAVA)
                :TextureMaterial.block(DimensionTile.Nether.block(id),face);
        for(int face=0;face<6;face++) {
            boolean sideFace=face<2 || face>=4;
            int rows=sideFace?layers:side,planes=sideFace?side:layers;
            int[] mask=!output.binary?new int[side*rows]:null;
            for(int plane=0;plane<planes;plane++) {
                check(cancelled);
                if(output.binary) {
                    binaryNetherPlane(tile,side,stride,face,plane,materials[face],output,cancelled);
                    continue;
                }
                if(sideFace) {
                    int offset=switch(face) {case 0 -> -1;case 1 -> 1;case 4 -> -stride;default -> stride;};
                    for(int u=0;u<side;u++) {
                        int column=face<2?(u+1)*stride+plane+1:(plane+1)*stride+u+1;
                        for(int word=0;word<words;word++) {
                            long exposed=tile.occupied(column,word)&~tile.occupied(column+offset,word);
                            while(exposed!=0) {
                                int y=(word<<6)+Long.numberOfTrailingZeros(exposed);
                                mask[y*side+u]=tile.state(column,y);
                                exposed&=exposed-1;
                            }
                        }
                    }
                } else {
                    int neighbor=plane+(face==2?-1:1);
                    for(int z=0;z<side;z++)for(int x=0;x<side;x++) {
                        int column=(z+1)*stride+x+1;
                        if(neighbor>=0 && neighbor<layers && (tile.occupied(column,neighbor>>>6)&(1L<<(neighbor&63)))!=0)
                            continue;
                        mask[z*side+x]=tile.state(column,plane);
                    }
                }
                int direction=face,position=plane;
                GreedyMesher.merge(mask,side,rows,cancelled,(u,v,w,h,id) -> {
                    int x=direction<2?position:u,y=sideFace?v:position,z=direction<2?u:direction>=4?position:v;
                    int dx=direction<2?1:w,dy=sideFace?h:1,dz=direction<2?w:direction>=4?1:h;
                    output.quad(direction,x,y*step,z,dx,dy*step,dz,materials[direction][id],DimensionTile.Nether.isLava(id));
                });
            }
        }
    }

    private static void binaryNetherPlane(DimensionTile.Nether tile,int side,int stride,int face,int plane,int[] materials,
                                          Faces output,BooleanSupplier cancelled) {
        boolean vertical=face<2 || face>=4;
        var bits=BinaryGreedyMesher.plane(side,vertical?tile.layers():side);
        if(vertical) {
            int offset=switch(face) {case 0 -> -1;case 1 -> 1;case 4 -> -stride;default -> stride;};
            for(int u=0;u<side;u++) {
                int column=face<2?(u+1)*stride+plane+1:(plane+1)*stride+u+1;
                for(int word=0;word<tile.words();word++) {
                    long exposed=tile.occupied(column,word)&~tile.occupied(column+offset,word);
                    while(exposed!=0) {
                        int y=(word<<6)+Long.numberOfTrailingZeros(exposed);
                        bits.add(u,y);exposed&=exposed-1;
                    }
                }
            }
        } else {
            int neighbor=plane+(face==2?-1:1);
            for(int z=0;z<side;z++)for(int x=0;x<side;x++) {
                int column=(z+1)*stride+x+1;
                long occupied=tile.occupied(column,plane>>>6);
                boolean solid=(occupied&(1L<<(plane&63)))!=0;
                boolean adjacent=neighbor>=0 && neighbor<tile.layers()
                    && (tile.occupied(column,neighbor>>>6)&(1L<<(neighbor&63)))!=0;
                if(solid && !adjacent)bits.add(x,z);
            }
        }
        bits.merge((u,v) -> {
            int x=face<2?plane:u,y=vertical?v:plane,z=face<2?u:face>=4?plane:v;
            return tile.state((z+1)*stride+x+1,y);
        },cancelled,(u,v,w,h,value) -> {
            int x=face<2?plane:u,y=vertical?v:plane,z=face<2?u:face>=4?plane:v,id=(int)value;
            output.quad(face,x,y*tile.step(),z,face<2?1:w,(vertical?h:1)*tile.step(),face<2?w:face>=4?1:h,
                materials[id],DimensionTile.Nether.isLava(id));
        });
    }

    private static void check(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean())throw new CancellationException();
    }

    private static final class Faces {
        final int spacing;
        final boolean binary;
        final TileMesh.Writer writer;
        BinaryGreedyMesher.Faces collected;
        int minY=Integer.MAX_VALUE,maxY=Integer.MIN_VALUE;
        Faces(TileKey key,boolean binary,TileMesh.Format format) {this.spacing=key.spacing();this.binary=binary;writer=format.writer(key);}
        void quad(int face,int x,int y,int z,int dx,int dy,int dz,int material,boolean emissive) {
            int shade=emissive || face==3?255:face==2?140:face<2?184:219;
            minY=Math.min(minY,y);maxY=Math.max(maxY,y+dy);
            int rgb=(shade<<16)|(shade<<8)|shade;
            // End caps carry their actual surface Y; the face merger uses a cell origin.
            if(collected!=null)collected.add(x,face==3?y-1:y,z,dx,face==3?1:dy,dz,face,material+1,rgb);
            else writer.quad(face,x*(float)spacing,y,z*(float)spacing,dx*(float)spacing,dy,dz*(float)spacing,writer.dimensionColor(material+1,face,emissive));
        }
    }
}
