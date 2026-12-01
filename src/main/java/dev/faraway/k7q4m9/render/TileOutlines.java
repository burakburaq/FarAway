package dev.faraway.k7q4m9.render;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.lod.generation.TileTransitions.Drawable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import dev.faraway.k7q4m9.lod.mesh.TileMesh.MeshPerimeter;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.world.level.ChunkPos;

/** Preview outlines and LOD boundaries derived from the accepted plan. */
public final class TileOutlines {
    public record Square(TileKey region,int lod) {}
    public record Edge(int x1,int z1,int x2,int z2,boolean outer) {}
    private record Line(boolean vertical,int coordinate) {}
    private record Event(int at,int side,int lod,boolean start) {}
    private TileOutlines() {}

    public static List<Square> squares(Set<TileKey> leaves) {
        return leaves.stream()
            .map(key -> new Square(key, Integer.numberOfTrailingZeros(key.spacing())))
            .toList();
    }

    /** Two GPU words containing signed 23-bit chunk coordinates, then 5-bit SOT and LOD levels. */
    public static long packPreviewTile(Square square) {
        var key=square.region();
        long x=(key.originX()>>4)&0x7fffffL,z=(key.originZ()>>4)&0x7fffffL;
        int sot=Integer.numberOfTrailingZeros(key.sizeSpacing());
        return x | (z<<23) | ((long)sot<<46) | ((long)square.lod()<<51);
    }

    /** Applied regions are non-overlapping. Only same-LOD clipped coverage hides a goal. */
    public static List<Square> pendingOnly(List<Square> squares, List<Drawable> displayed) {
        var coveredArea = new HashMap<TileKey, Long>();
        var sources = new HashMap<TileKey, Drawable>();
        for (var draw : displayed) {
            var tile=draw.key();sources.put(tile,draw);
            long area=0;
            for(var clip:draw.clips())area+=(long)(clip.maxX()-clip.minX())*(clip.maxZ()-clip.minZ());
            for(var region=tile;region!=null;region=parent(region))coveredArea.merge(region,area,Long::sum);
        }
        var pending = new ArrayList<Square>();
        for (var square : squares) {
            var tile=square.region();
            var target=new TileKey(tile.x(),tile.z(),1<<square.lod(),tile.sizeSpacing());
            long needed=(long)target.blocks()*target.blocks(),area=coveredArea.getOrDefault(target,0L);
            // Descendants are summed above; enclosing sources contribute only their actual intersection.
            for(var region=parent(target);area<needed&&region!=null;region=parent(region)) {
                var draw=sources.get(region);if(draw==null)continue;
                long x=(long)target.originX()-region.originX(),z=(long)target.originZ()-region.originZ();
                for(var clip:draw.clips()) {
                    long width=Math.max(0,Math.min(x+target.blocks(),clip.maxX())-Math.max(x,clip.minX()));
                    long depth=Math.max(0,Math.min(z+target.blocks(),clip.maxZ())-Math.max(z,clip.minZ()));
                    area+=width*depth;
                }
            }
            if(area<needed)pending.add(square);
        }
        return List.copyOf(pending);
    }

    private static TileKey parent(TileKey key) {
        if (key.sizeSpacing() == 262144) return null;
        return new TileKey(Math.floorDiv(key.x(), 2), Math.floorDiv(key.z(), 2),
            key.spacing(), key.sizeSpacing() * 2);
    }

    public static List<Edge> build(List<Square> squares,int minLod,int maxLod) {
        var lines=new HashMap<Line,ArrayList<Event>>();
        for(var square:squares) {
            if(square.lod()<minLod || square.lod()>maxLod) continue;
            var key=square.region(); int x=key.originX(),z=key.originZ(),right=Math.addExact(x,key.blocks()),bottom=Math.addExact(z,key.blocks());
            add(lines,new Line(true,x),z,bottom,1,square.lod()); add(lines,new Line(true,right),z,bottom,0,square.lod());
            add(lines,new Line(false,z),x,right,1,square.lod()); add(lines,new Line(false,bottom),x,right,0,square.lod());
        }
        var result=new ArrayList<Edge>();
        for(var entry:lines.entrySet()) {
            var events=entry.getValue(); events.sort(Comparator.comparingInt(Event::at));
            int[] lod={-1,-1}; int previous=events.get(0).at(),i=0;
            while(i<events.size()) {
                int at=events.get(i).at();
                boolean outer=(lod[0]<0)!=(lod[1]<0),transition=lod[0]>=0 && lod[1]>=0 && lod[0]!=lod[1];
                if(at>previous && (outer || transition)) {
                    var line=entry.getKey(); result.add(line.vertical()?new Edge(line.coordinate(),previous,line.coordinate(),at,outer):new Edge(previous,line.coordinate(),at,line.coordinate(),outer));
                }
                int end=i; while(end<events.size() && events.get(end).at()==at) end++;
                for(int j=i;j<end;j++) { var event=events.get(j); if(!event.start()) lod[event.side()]=-1; }
                for(int j=i;j<end;j++) { var event=events.get(j); if(event.start()) lod[event.side()]=event.lod(); }
                previous=at; i=end;
            }
        }
        return List.copyOf(result);
    }
    private static void add(Map<Line,ArrayList<Event>> lines,Line line,int from,int to,int side,int lod) {
        var events=lines.computeIfAbsent(line,k -> new ArrayList<>()); events.add(new Event(from,side,lod,true)); events.add(new Event(to,side,lod,false));
    }

    /** Yellow ground contours, with vertical joins wherever outline vertices share X/Z. */
    static final class FrustumOutlineMesh {
        private final int originX,originZ,minimumY;
        private final ByteArrayOutputStream out=new ByteArrayOutputStream();
        private final ByteBuffer vertex=ByteBuffer.allocate(16).order(ByteOrder.nativeOrder());
        private final Long2ObjectOpenHashMap<HeightRange> corners=new Long2ObjectOpenHashMap<>();

        FrustumOutlineMesh(int originX,int originZ,int minimumY) {
            this.originX=originX;this.originZ=originZ;this.minimumY=minimumY;
        }

        void add(TileKey key,MeshPerimeter perimeter,float flatY) {
            int x0=key.originX(),z0=key.originZ(),x1=x0+key.blocks(),z1=z0+key.blocks();
            int cells=perimeter==null?1:perimeter.cells(),step=key.blocks()/cells;
            for(int side=0;side<4;side++) {
                int x=switch(side) {case MeshPerimeter.EAST,MeshPerimeter.SOUTH -> x1;default -> x0;};
                int z=switch(side) {case MeshPerimeter.SOUTH,MeshPerimeter.WEST -> z1;default -> z0;};
                int dx=side==MeshPerimeter.NORTH?step:side==MeshPerimeter.SOUTH?-step:0;
                int dz=side==MeshPerimeter.EAST?step:side==MeshPerimeter.WEST?-step:0;
                for(int i=0;i<cells;i++) {
                    float a=perimeter==null?flatY:perimeter.startY(side,i);
                    float b=perimeter==null?flatY:perimeter.endY(side,i);
                    float startY=Math.max(a,minimumY),endY=Math.max(b,minimumY);
                    point(x,startY,z);
                    corner(x,startY,z);
                    if(Math.min(a,b)<minimumY && Math.max(a,b)>minimumY) {
                        double t=(minimumY-a)/(double)(b-a);
                        // Preserve the slope above the sea and keep the underwater part flat.
                        point(x+dx*t,minimumY,z+dz*t);
                        point(x+dx*t,minimumY,z+dz*t);
                    }
                    x+=dx;z+=dz;
                    point(x,endY,z);
                    corner(x,endY,z);
                }
            }
        }

        private void corner(int x,float y,int z) {
            long key=ChunkPos.pack(x,z);
            var range=corners.get(key);
            if(range==null) corners.put(key,new HeightRange(y));
            else {
                range.low=Math.min(range.low,y);
                range.high=Math.max(range.high,y);
            }
        }

        ByteBuffer finish() {
            for(var entry:corners.long2ObjectEntrySet()) {
                var range=entry.getValue();
                if(range.low==range.high) continue;
                int x=ChunkPos.getX(entry.getLongKey()),z=ChunkPos.getZ(entry.getLongKey());
                point(x,range.low,z);
                point(x,range.high,z);
            }
            return ByteBuffer.wrap(out.toByteArray());
        }

        private void point(double x,float y,double z) {
            vertex.clear();
            vertex.putFloat((float)(x-originX)).putFloat(y).putFloat((float)(z-originZ))
                .put((byte)255).put((byte)255).put((byte)0).put((byte)255);
            out.writeBytes(vertex.array());
        }

        private static final class HeightRange {
            float low,high;
            HeightRange(float y) { low=high=y; }
        }
    }
}
