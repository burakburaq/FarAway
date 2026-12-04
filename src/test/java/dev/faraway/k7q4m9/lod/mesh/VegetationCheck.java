package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.world.VegetationField;
import java.nio.*;
import java.util.*;
import dev.faraway.k7q4m9.lod.mesh.DecorationMeshBuilder.ApproxTreeMeshBuilder;

/** Pure vegetation checks and microbench: no game, worldgen, server or registry bootstrap. */
public final class VegetationCheck {
    private static final VegetationField.Profile FOREST=new VegetationField.Profile(.9,13,6,0x456b32,false);
    private static final VegetationField.Profile EMPTY=new VegetationField.Profile(0,0,0,0,false);
    private static final VegetationField.Source SOURCE=(x,z) -> new VegetationField.Surface(64,false,FOREST);
    public static void main(String[] args) {
        checkArgbFoliageMaterials();
        checkGroundPlants();
        for(int lod=1;lod<=5;lod++) {
            int spacing=1<<lod; var key=new TileKey(-1,0,spacing); var builder=new ApproxTreeMeshBuilder();
            var first=builder.build(key,123,SOURCE,0,0,100000,() -> false);
            var again=builder.build(key,123,SOURCE,0,0,100000,() -> false);
            check(Arrays.equals(bytes(first),bytes(again)),"Repeated seed/coordinates must produce identical mesh bytes");
            var other=builder.build(key,124,SOURCE,0,0,100000,() -> false);
            check(!Arrays.equals(bytes(first),bytes(other)),"Different seeds must change the forest");
            var neighbor=builder.build(new TileKey(0,0,spacing),123,SOURCE,0,0,100000,() -> false);
            var sharedA=boundary(first,true); var sharedB=boundary(neighbor,false);
            sharedA.retainAll(sharedB);
            check(sharedA.isEmpty(),"Neighbor tiles must not create opposing internal faces at their shared boundary");
            builder.build(new TileKey(2,0,spacing),123,SOURCE,0,0,100000,() -> false);
            check(Arrays.equals(bytes(first),bytes(builder.build(key,123,SOURCE,0,0,100000,() -> false))),"Generation order must not affect borders or tree placement");
            bounds(first);
            if(lod>=4) {
                check(builder.stats().candidates()==0,"Canopy LODs must not generate individual tree candidates");
                check(builder.stats().surfaceSamples()<=34*34,"Canopy sampling must remain constant per tile");
            }
            var empty=builder.build(key,123,(x,z) -> new VegetationField.Surface(64,false,EMPTY),0,0,100000,() -> false);
            check(empty.bytes()==0,"Treeless biomes must not generate vegetation");
            var wet=builder.build(key,123,(x,z) -> new VegetationField.Surface(64,true,FOREST),0,0,100000,() -> false);
            check(wet.bytes()==0,"Water surfaces must not spawn trees");
            // Tree crowns may extend over a biome boundary, but cannot create distant forest.
            var transition=builder.build(new TileKey(0,0,spacing),123,(x,z) -> new VegetationField.Surface(64,false,x<0?FOREST:EMPTY),0,0,100000,() -> false);
            var tv=transition.vertices().order(ByteOrder.nativeOrder());
            while(tv.hasRemaining()) { check(tv.getFloat()<=24,"Crowns at biome transitions must remain locally bounded"); tv.position(tv.position()+12); }
            long total=0;
            for(int i=0;i<12;i++) {
                builder.build(key,123,SOURCE,0,0,100000,() -> false);
                if(i>=2) total+=builder.stats().generationNs()+builder.stats().meshNs();
            }
            System.out.printf(java.util.Locale.ROOT,"LOD %d synthetic vegetation mean=%.3fms samples=%d candidates=%d voxels=%d triangles=%d%n",lod,total/10_000_000.0,
                builder.stats().surfaceSamples(),builder.stats().candidates(),builder.stats().voxels(),builder.stats().triangles());
        }
        // Seed 3 places the anchor for cell (-1, 1) at (0, 10), on the LOD 1 / LOD 2 join.
        long crossingSeed=3;
        var crossingProfile=new VegetationField.Profile(10,13,6,0x456b32,false);
        VegetationField.Source crossing=(x,z) -> new VegetationField.Surface(64,false,x==0 && z==10?crossingProfile:EMPTY);
        var left=new ApproxTreeMeshBuilder().build(new TileKey(-1,0,2),crossingSeed,crossing,0,0,100000,() -> false);
        var right=new ApproxTreeMeshBuilder().build(new TileKey(0,0,4),crossingSeed,crossing,0,0,100000,() -> false);
        check(left.bytes()>0 && right.bytes()>0,"A crossing crown must exist on both sides of a mixed-LOD boundary");
        check(Math.abs(left.maxY()-right.maxY())<=4,"Mixed-LOD crown height must remain within one coarse vertical cell");
        bounds(left); bounds(right);
        boolean stopped=false;
        try { new ApproxTreeMeshBuilder().build(new TileKey(0,0,2),123,SOURCE,0,0,100000,() -> true); }
        catch(java.util.concurrent.CancellationException expected) { stopped=true; }
        check(stopped,"Cancelled generation must stop before publishing vegetation");
        System.out.println("Vegetation determinism, borders, biome transitions and LOD checks passed");
    }
    private static void checkGroundPlants(){
        int kept25=0,kept50=0,kept75=0;
        for(int i=0;i<1024;i++){
            int rank=VegetationField.plantRank(7,9,11,16*i,64,-i);
            check(rank>=0 && rank<100,"Every plant cluster must be visible at full density");
            if(rank<25)kept25++;
            if(rank<50)kept50++;
            if(rank<75)kept75++;
        }
        check(kept25>0 && kept25<kept50 && kept50<kept75 && kept75<1024,"Plant density must select nested sets of clusters");
        var key=new TileKey(0,0,2,1);
        var approximate=new ApproxTreeMeshBuilder();
        approximate.build(key,7,SOURCE,0,0,10000,()->false,false,TileMesh.Format.PACKED_QUADS,true);
        check(approximate.stats().candidates()==0,"A custom tree geometry cutoff must select canopy even at LOD 1");
        var writer=new QuadEncoder(key);
        writer.groundPlant(1,70,2,4,0x629a54);
        var plants=writer.finish(key,new byte[0],new byte[0],70,71);
        check(plants.quadCount()==4 && plants.packed().size()==1
            && plants.packed().getFirst().frame().kind()==QuadEncoder.GROUND_PLANT,"A plant must have a two-sided cross in the packed mesh");
        var runs=plants.packed().getFirst().runs();
        check(runs.size()==1 && runs.getFirst().visible(-1,-1,-1) && runs.getFirst().visible(1,1,1),
            "Plant groups must not inherit a terrain face's directional culling plane");
        int side=key.blocks()/key.spacing();
        var plane=TileMesh.plane(new dev.faraway.k7q4m9.lod.tiles.PlaneTile(key,63,side,new byte[side*side*4]));
        var decorated=plane.append(plants);
        check(decorated.plane().planeY()==63 && decorated.triangleCount()==10,"Ground plants must preserve the plane and its triangle count");
        decorated.prepareUpload(()->false);
        try{check(decorated.upload().compact.count()==5,"Plane upload must retain all four plant quads");}
        finally{decorated.releaseUpload();}
    }

    private static byte[] bytes(TileMesh m) { var b=m.vertices();var a=new byte[b.remaining()];b.get(a);return a; }
    private static void checkArgbFoliageMaterials() {
        for(int lod:new int[]{4,2})for(int log:new int[]{6,15})for(var format:TileMesh.Format.values()) {
            var profile=new VegetationField.Profile(.9,13,6,0x456b32,false,log);
            var key=new TileKey(0,0,1<<lod);var builder=new ApproxTreeMeshBuilder();
            var reference=builder.build(key,123,(x,z)->new VegetationField.Surface(64,false,profile,0x456b32),0,0,100000,()->false,false,format);
            check(reference.triangleCount()>0,"Foliage material regression must contain forest geometry");
            for(int alpha:new int[]{0x01000000,0xff000000}) {
                var argb=builder.build(key,123,(x,z)->new VegetationField.Surface(64,false,profile,alpha|0x456b32),0,0,100000,()->false,false,format);
                if(format==TileMesh.Format.INDEXED)check(Arrays.equals(bytes(reference),bytes(argb)),"ARGB foliage alpha must not alter canopy material, tint or geometry at LOD "+lod);
                else {
                    check(reference.packed().size()==argb.packed().size(),"ARGB foliage must retain its coordinate frames");
                    for(int i=0;i<reference.packed().size();i++){
                        var a=reference.packed().get(i);var b=argb.packed().get(i);
                        check(Arrays.equals(a.records(),b.records())&&a.appearances().equals(b.appearances()),"Packed foliage must retain its leaf material and RGB tint at LOD "+lod);
                    }
                }
            }
        }
    }
    private static void bounds(TileMesh mesh) {
        var b=mesh.vertices().order(ByteOrder.nativeOrder());
        for(int i=0;i<b.remaining();i+=16) check(b.getFloat(i)>=0 && b.getFloat(i)<=mesh.key().blocks() && b.getFloat(i+8)>=0 && b.getFloat(i+8)<=mesh.key().blocks(),"A tile must own only its part of a crossing crown");
    }
    private static Set<String> boundary(TileMesh mesh,boolean east) {
        var result=new HashSet<String>();var b=dev.faraway.k7q4m9.lod.tiles.VoxelGeometryCheck.triangleVertices(mesh);float edge=east?mesh.key().blocks():0;
        for(int i=0;i<b.remaining();i+=48) if(b.getFloat(i)==edge && b.getFloat(i+16)==edge && b.getFloat(i+32)==edge) {
            var points=new ArrayList<String>();
            for(int j=0;j<3;j++) points.add(b.getFloat(i+j*16+4)+":"+(mesh.key().originZ()+b.getFloat(i+j*16+8)));
            Collections.sort(points);result.add(points.toString());
        }
        return result;
    }
    private static void check(boolean condition,String message) { if(!condition) throw new AssertionError(message); }
}
