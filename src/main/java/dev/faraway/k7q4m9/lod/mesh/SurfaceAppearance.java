package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;
import java.util.function.IntBinaryOperator;

/** Renderer-independent surface inputs. Tint rules are shared by mesh and plane preparation. */
public final class SurfaceAppearance {
    private SurfaceAppearance() {}
    public record Grid(int side,int spacing,int[] cornerTints,int[] groundY,int[] canopyY,boolean blend) {
        public Grid(int side,int spacing,int[] cornerTints,int[] groundY,int[] canopyY){this(side,spacing,cornerTints,groundY,canopyY,true);}
        public static final Grid EMPTY=new Grid(0,1,new int[0],new int[0],new int[0]);
        public Grid {
            if(side<0||spacing<1||cornerTints.length!=0&&cornerTints.length!=(side+1)*(side+1)
                ||groundY.length!=0&&groundY.length!=side*side||canopyY.length!=0&&canopyY.length!=side*side)
                throw new IllegalArgumentException("Invalid surface appearance grid");
        }
        public long bytes(){return 4L*(cornerTints.length+groundY.length+canopyY.length);}
        public Grid withCanopyY(int[] heights){return new Grid(side,spacing,cornerTints,groundY,heights,blend);}
    }
    public static int cornerTint(Columns tile,int x,int z){return cornerTint(tile.cells(),x,z,tile::material,tile::surfaceColor);}
    private static int cornerTint(int side,int x,int z,IntBinaryOperator material,IntBinaryOperator color){
        int r=0,g=0,b=0,n=0;
        for(int dz=-1;dz<=0;dz++)for(int dx=-1;dx<=0;dx++){
            if(material.applyAsInt(x+dx,z+dz)!=0)continue;
            int rgb=color.applyAsInt(x+dx,z+dz);r+=rgb>>>16&255;g+=rgb>>>8&255;b+=rgb&255;n++;
        }
        return n==0?color.applyAsInt(Math.min(side,x),Math.min(side,z))&0xffffff:(r/n<<16)|(g/n<<8)|b/n;
    }
    public static Grid fromColumns(Columns tile){
        boolean grass=false;for(int z=0;z<tile.cells()&&!grass;z++)for(int x=0;x<tile.cells();x++)if(tile.material(x,z)==0&&!tile.wet(x,z)){grass=true;break;}
        if(!grass)return Grid.EMPTY;
        int stride=tile.cells()+1;int[] corners=new int[stride*stride];
        for(int z=0;z<stride;z++)for(int x=0;x<stride;x++)corners[z*stride+x]=tile.blendColors()?cornerTint(tile,x,z):tile.surfaceColor(x,z)&0xffffff;
        return new Grid(tile.cells(),tile.key().spacing(),corners,new int[0],new int[0],tile.blendColors());
    }
    public static Grid fromSamples(TileKey key,SurfaceSample[] samples,boolean blend){
        int side=key.blocks()/key.spacing(),stride=side+2;
        if(samples.length!=stride*stride)throw new IllegalArgumentException("Invalid surface samples");
        int[] heights=new int[side*side];boolean grass=false;
        for(int z=0;z<side;z++)for(int x=0;x<side;x++){var s=samples[(z+1)*stride+x+1];heights[z*side+x]=s.water()?s.waterTopY():s.terrainTopY();grass|=s.terrain()&&!s.water()&&s.material()==0;}
        int[] corners=new int[grass?(side+1)*(side+1):0];
        if(corners.length!=0){IntBinaryOperator mat=(x,z)->samples[(z+1)*stride+x+1].material(),rgb=(x,z)->samples[(z+1)*stride+x+1].color();
            for(int z=0;z<=side;z++)for(int x=0;x<=side;x++)corners[z*(side+1)+x]=blend?cornerTint(side,x,z,mat,rgb):rgb.applyAsInt(x,z)&0xffffff;
        }
        return new Grid(side,key.spacing(),corners,heights,new int[0],blend);
    }
}
