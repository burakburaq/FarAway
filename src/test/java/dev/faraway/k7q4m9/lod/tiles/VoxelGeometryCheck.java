package dev.faraway.k7q4m9.lod.tiles;

import dev.faraway.k7q4m9.lod.tiles.HeightmapTile.Columns;

import dev.faraway.k7q4m9.lod.generation.TileScheduler;
import dev.faraway.k7q4m9.lod.mesh.HeightmapMeshBuilder;
import dev.faraway.k7q4m9.lod.mesh.TileMesh.MeshPerimeter;
import dev.faraway.k7q4m9.world.VegetationField;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;

import java.nio.*;
import dev.faraway.k7q4m9.lod.mesh.*;
import dev.faraway.k7q4m9.lod.tiles.TileRepresentationSelector.Type;

/** Regression cases for shallow water, adjacent LOD edges, and the ocean-only fast path. */
public final class VoxelGeometryCheck {
    /** Called by the mesh check after the block registry is initialized. */
    private static void checkCompactQuads() {
        var key=new TileKey(0,0,1,4);int a=TileMesh.rgba(0x123456,255,1),b=TileMesh.rgba(0x234567,255,1),c=TileMesh.rgba(0x345678,255,1),d=TileMesh.rgba(0x456789,255,1);
        var writer=new QuadEncoder(key);for(int face=0;face<6;face++)writer.quad(face,0,-64,0,128,4096,128,a,b,c,d);
        var mesh=writer.finish(key,new byte[0],new byte[0],-64,4032).prepareUpload(()->false);
        try{var compact=mesh.upload().compact;check(compact.count()>=6&&compact.data().remaining()==compact.count()*8,"All split faces must use eight-byte records");check(compact.minY()==-64&&compact.maxY()==4032,"Frame splits must preserve exact height bounds");check(mesh.upload().terrain==null,"Large geometry must not fall back to vertices");}finally{mesh.releaseUpload();}
        writer=new QuadEncoder(key);for(int face=0;face<6;face++)writer.quad(face,0,0,0,1,1,1,writer.color(0x9abcde,1,face));mesh=writer.finish(key,new byte[0],new byte[0],0,1).prepareUpload(()->false);
        try{check(mesh.upload().compact.colors().remaining()==4&&mesh.upload().compact.appearances().remaining()==8,"Directional shading must share one appearance");}finally{mesh.releaseUpload();}
        writer=new QuadEncoder(key);writer.quad(1,127,0,127,1,1,1,a);mesh=writer.finish(key,new byte[0],new byte[0],0,1).prepareUpload(()->false);
        try{long word=mesh.upload().compact.data().getLong(0);check((word&127)==127&&((word>>>7)&127)==127,"Seven-bit X/Z must retain cell 127");}finally{mesh.releaseUpload();}
        writer=new QuadEncoder(key);writer.quad(3,0,62.889f,0,1,1,1,a);mesh=writer.finish(key,new byte[0],new byte[0],62,64).prepareUpload(()->false);
        try{check(mesh.upload().compact.count()==1&&mesh.upload().terrain==null,"Fractional geometry must stay packed");check(mesh.upload().compact.minY()==63.889f,"Fractional heights must not be quantized");}finally{mesh.releaseUpload();}
        writer=new QuadEncoder(key);writer.quad(1,0,-10000,0,1,20000,256,a);var large=writer.finish(key,new byte[0],new byte[0],-10000,10000);
        double area=0;for(var batch:large.packed()){var words=ByteBuffer.wrap(batch.records()).order(ByteOrder.nativeOrder());while(words.hasRemaining()){long word=words.getLong();area+=(((word>>>26)&127)+1)*(((word>>>33)&4095)+1)*batch.frame().step()*batch.frame().verticalStep();}}
        check(area==20000d*256,"Coordinate-range splits must preserve the complete surface");
        writer=new QuadEncoder(key);writer.quad(3,2097152,0,0,0x1p-10f,1,0x1p-10f,a);var tiny=writer.finish(key,new byte[0],new byte[0],0,1);
        check(tiny.packed().getFirst().frame().x()==2097152 && tiny.quadCount()==1,"Small local units must not overflow large coordinate indices");
        int previous=MeshUpload.maxPaletteEntries;MeshUpload.maxPaletteEntries=2;
        try{writer=new QuadEncoder(key);for(int i=0;i<5;i++)writer.quad(3,i,0,0,1,1,1,a+i);mesh=writer.finish(key,new byte[0],new byte[0],0,1).prepareUpload(()->false);try{check(mesh.upload().frames.size()==3&&mesh.upload().compact.count()==5,"Palette overflow must split frames without losing quads");}finally{mesh.releaseUpload();}}finally{MeshUpload.maxPaletteEntries=previous;}
    }

    public static void runVolume() {
        checkCompactQuads();
        var key=new TileKey(0,0,1);
        var sampler=new dev.faraway.k7q4m9.world.SurfaceGridSampler() {
            public int minY() { return -2; }
            public int maxY() { return 5; }
            public int seaLevel() { return 0; }
            public dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[] sampleRegion(int x,int z,int w,int d,int spacing,java.util.function.BooleanSupplier c) {
                var samples=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[w*d];
                java.util.Arrays.fill(samples,new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)4,(short)0,0,0x777777,0,true,false));
                return samples;
            }
        };
        var surface=Columns.generate(key,sampler,() -> false,true);
        var range=new VoxelTile.VerticalRange(-2,5,1);
        checkSegmentReference(surface,range);
        var stone=net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        var air=net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        var solid=VoxelTile.generate(surface,range,(x,y,z) -> stone,() -> false);
        var tunnel=VoxelTile.generate(surface,range,(x,y,z) ->
            y==1 && (x<4 && z==1 || x==6 && z==6)?air:stone,() -> false);
        check(!solid.exposedVolume() && tunnel.exposedVolume(),"An open tunnel must select true volume while continuous ground stays heightmap");
        check(tunnel.visibleAir(0,3,1) && !tunnel.visibleAir(6,3,6),"Air connected through the halo is visible; a sealed cave is skipped");
        var builder=new VoxelMeshBuilder();
        checkBinaryMasks();
        checkBinaryDimensions(key);
        var oldTunnel=builder.build(tunnel,() -> false);
        var binaryTunnel=builder.build(tunnel,() -> false,true,TileMesh.Format.PACKED_QUADS);
        sameSurface(oldTunnel,binaryTunnel,"Binary voxel meshing must preserve tunnel walls and sealed caves");
        check(binaryTunnel.vertexCount()==0 && binaryTunnel.quadCount()>0,"Voxel faces must be written directly as quads");
        sameSurface(new HeightmapMeshBuilder().buildStepped(surface,() -> false),
            new HeightmapMeshBuilder().buildStepped(surface,() -> false,true,TileMesh.Format.PACKED_QUADS),"Binary heightmap surfaces must match");
        var blocks=new java.util.HashMap<net.minecraft.core.BlockPos,net.minecraft.world.level.block.state.BlockState>();
        blocks.put(new net.minecraft.core.BlockPos(0,2,0),stone);
        blocks.put(new net.minecraft.core.BlockPos(1,2,0),stone);
        blocks.put(new net.minecraft.core.BlockPos(4,2,0),net.minecraft.world.level.block.Blocks.OAK_SLAB.defaultBlockState());
        blocks.put(new net.minecraft.core.BlockPos(7,2,0),net.minecraft.world.level.block.Blocks.OAK_LEAVES.defaultBlockState());
        var decoration=new DecorationMeshBuilder();
        var oldDecoration=decoration.buildDetailed(key,blocks,(x,z) -> 0x66aa44,true,() -> false);
        var binaryDecoration=decoration.buildDetailed(key,blocks,(x,z) -> 0x66aa44,true,() -> false,true,TileMesh.Format.PACKED_QUADS);
        sameSurface(oldDecoration,binaryDecoration,"Binary decoration must preserve opaque leaves and partial shapes");
        check(binaryDecoration.vertexCount()==0 && binaryDecoration.quadCount()>0,"Partial shapes must use the same eight-byte quad format");
        var joined=binaryTunnel.append(binaryDecoration);
        check(joined.quadCount()==binaryTunnel.quadCount()+binaryDecoration.quadCount()
            && joined.vertexCount()==binaryDecoration.vertexCount(),"Mesh composition must preserve direct quads and fallback vertices");
        sameSurface(oldTunnel.append(oldDecoration),joined,"Atomic mesh composition must preserve the complete surface");
        for(boolean algorithm:new boolean[]{false,true})for(var format:TileMesh.Format.values()) {
            var mesh=builder.build(tunnel,() -> false,algorithm,format);
            var stepped=new HeightmapMeshBuilder().buildStepped(surface,() -> false,algorithm,format);
            var details=decoration.buildDetailed(key,blocks,(x,z) -> 0x66aa44,true,() -> false,algorithm,format);
            sameSurface(oldTunnel,mesh,"Voxel surfaces must be independent of algorithm/format");
            sameSurface(new HeightmapMeshBuilder().buildStepped(surface,() -> false),stepped,"Clipped heightmaps must retain their surface");
            sameSurface(oldDecoration,details,"Partial shapes and leaf surfaces must retain their materials");
            sameSurface(oldTunnel.append(oldDecoration),mesh.append(details).optimize(false,() -> false),"Mixed payloads must survive composition and indexing");
            check(format==TileMesh.Format.INDEXED?mesh.quadCount()==0 && mesh.indexCount()>0:mesh.vertexCount()==0 && mesh.quadCount()>0,"Voxel format must not be forced by the algorithm");
        }
        var keyGrid=new TileKey(0,0,2);
        sameSurface(decoration.buildGrid(keyGrid,blocks,(x,z) -> 0x66aa44,() -> false),
            decoration.buildGrid(keyGrid,blocks,(x,z) -> 0x66aa44,() -> false,true,TileMesh.Format.PACKED_QUADS),"Grid decorations must match binary quads");
        check(builder.build(tunnel,() -> false).triangleCount()>builder.build(solid,() -> false).triangleCount(),"Tunnel floor, ceiling and walls must produce geometry");
        var type=dev.faraway.k7q4m9.lod.tiles.TileRepresentationSelector.select(key,0,4,5,true,true,true,true,true);
        check(type==dev.faraway.k7q4m9.lod.tiles.TileRepresentationSelector.Type.VOXEL,"An exposed near volume must win after the plane check");
    }

    private static void checkBinaryDimensions(TileKey key) {
        int side=key.blocks()/key.spacing(),stride=side+2,columns=stride*stride;
        int[] offsets=new int[columns+1];
        java.util.Arrays.fill(offsets,stride+2,offsets.length,1);
        var end=new DimensionTile.End(offsets,new short[]{(short)(64<<8|40)});
        long[] solid=new long[columns*2],lava=new long[columns*2];
        solid[(stride+1)*2]=Long.MIN_VALUE;
        solid[(stride+1)*2+1]=3;
        lava[(stride+2)*2+1]=3;
        var nether=new DimensionTile.Nether(1,solid,lava,null);
        var builder=new DimensionMeshBuilder();
        for(DimensionTile dimension:new DimensionTile[]{end,nether}) {
            var original=builder.build(key,dimension,() -> false);
            for(boolean algorithm:new boolean[]{false,true})for(var format:TileMesh.Format.values()) {
                var mesh=builder.build(key,dimension,() -> false,algorithm,format);
                sameSurface(original,mesh,"Dimension algorithm/format pairs must preserve surfaces");
                check(format==TileMesh.Format.PACKED_QUADS?mesh.vertexCount()==0 && mesh.quadCount()>0:mesh.quadCount()==0 && mesh.indexCount()>0,"Selected format must be honored independently of algorithm");
                check(mesh.minY()==original.minY() && mesh.maxY()==original.maxY(),"Dimension bounds must be independent of format");
            }
        }
    }

    private static void checkSegmentReference(Columns surface,VoxelTile.VerticalRange range){
        int stride=surface.cells()+2,layers=range.layers(),plane=stride*stride;
        var stone=net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();var air=net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();var granite=net.minecraft.world.level.block.Blocks.GRANITE.defaultBlockState();
        for(int seed=1;seed<=3;seed++){
            var states=new net.minecraft.world.level.block.state.BlockState[plane*layers];boolean[] outside=new boolean[states.length];int[] queue=new int[states.length];int head=0,tail=0;
            for(int y=0;y<layers;y++)for(int z=0;z<stride;z++)for(int x=0;x<stride;x++){
                long hash=VegetationField.hash(seed,x*131+y,z);int at=(y*stride+z)*stride+x;
                states[at]=range.minY()+y*range.step()>=surface.terrainSurface(x-1,z-1)||(hash&7)<3?air:(hash&8)==0?stone:granite;
                if(states[at]==air&&(x==0||z==0||x==stride-1||z==stride-1||y==layers-1)){outside[at]=true;queue[tail++]=at;}
            }
            while(head<tail){int at=queue[head++],x=at%stride,z=at/stride%stride,y=at/plane;for(int d:new int[]{x>0?-1:0,x+1<stride?1:0,z>0?-stride:0,z+1<stride?stride:0,y>0?-plane:0,y+1<layers?plane:0}){int next=at+d;if(d!=0&&states[next]==air&&!outside[next]){outside[next]=true;queue[tail++]=next;}}}
            var tile=VoxelTile.generate(surface,range,(x,y,z)->states[((y-range.minY())/range.step()*stride+z+1)*stride+x+1],()->false);
            var writer=TileMesh.Format.INDEXED.writer(surface.key());
            int[][] directions={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
            for(int y=0;y<layers;y++)for(int z=0;z<stride;z++)for(int x=0;x<stride;x++){
                int at=(y*stride+z)*stride+x;check(tile.solid(x-1,y,z-1)==(states[at]!=air)&&tile.visibleAir(x-1,y,z-1)==outside[at],"Segment connectivity must match dense flood fill, including sealed air runs");
                if(x==0||z==0||x==stride-1||z==stride-1||states[at]==air)continue;
                for(int f=0;f<6;f++){var d=directions[f];int ny=y+d[1];boolean visible=ny<0||ny>=layers||outside[(ny*stride+z+d[2])*stride+x+d[0]];
                    if(visible&&(f!=2||y>0)){int material=TextureMaterial.block(states[at],f);writer.quad(f,(x-1)*(float)surface.key().spacing(),range.minY()+y*(float)range.step(),(z-1)*(float)surface.key().spacing(),surface.key().spacing(),range.step(),surface.key().spacing(),writer.color(material==0?surface.surfaceColor(x-1,z-1):0xffffff,material+1,f));}
                }
            }
            var reference=writer.finish(surface.key(),new byte[0],new byte[0],range.minY(),range.maxY());
            for(boolean binary:new boolean[]{false,true})sameSurface(reference,new VoxelMeshBuilder().build(tile,()->false,binary,TileMesh.Format.PACKED_QUADS),"Segment-derived faces must equal independent dense-reference geometry");
        }
        var synthetic=VoxelTile.generate(surface,range,null,()->false);check(synthetic.bytes()<5L*stride*stride*layers,"Synthetic columns must avoid dense occupancy and exterior arrays");
    }

    private static void checkBinaryMasks() {
        var plane=BinaryGreedyMesher.plane(130,6);
        for(int y=0;y<6;y++)plane.addRun(0,y,130);
        int[] visited=new int[130*6];
        plane.merge((x,y) -> x<65?1:2,() -> false,(x,y,w,h,material) -> {
            for(int row=y;row<y+h;row++)for(int column=x;column<x+w;column++) {
                check((column<65?1:2)==material,"A merge must stop at a material boundary");
                visited[row*130+column]++;
            }
        });
        for(int count:visited)check(count==1,"Word-boundary merging must cover every face exactly once");
        var volume=BinaryGreedyMesher.volume(1,130,(x,y,z) -> x==0 && z==0 && y>=63 && y<=65,
            (x,y,z) -> x!=0 || z!=0 || y<63 || y>65,() -> false);
        check(volume.exposed(0,0,3,0)==0 && volume.exposed(0,0,3,1)==2,
            "Top-face shifts must carry across the 64-bit boundary");
        check(volume.exposed(0,0,2,0)==Long.MIN_VALUE && volume.exposed(0,0,2,1)==0,
            "Bottom-face shifts must carry across the 64-bit boundary");
        check(volume.exposed(0,0,0,0)==Long.MIN_VALUE && volume.exposed(0,0,0,1)==3,
            "Side-face masks must retain faces on both sides of a word boundary");
    }

    /** Test-side triangle expansion supports both precise and grid-packed indexed payloads. */
    public static ByteBuffer triangleVertices(TileMesh mesh) {
        var vertices=mesh.vertices().order(ByteOrder.nativeOrder());var indices=mesh.indices().order(ByteOrder.nativeOrder());
        int count=mesh.indexCount()==0?mesh.vertexCount():mesh.indexCount();
        var out=ByteBuffer.allocate(count*16).order(ByteOrder.nativeOrder());
        for(int i=0;i<count;i++) {
            int index=mesh.indexCount()==0?i:mesh.indexStride()==2?Short.toUnsignedInt(indices.getShort()):indices.getInt();
            if(mesh.vertexStride()==16)for(int c=0;c<4;c++)out.putInt(vertices.getInt(index*16+c*4));
            else {
                int position=vertices.getInt(index*8);
                out.putFloat((position&63)*(float)mesh.key().spacing()).putFloat((short)((position>>>12)&65535)/16f)
                    .putFloat(((position>>>6)&63)*(float)mesh.key().spacing()).putInt(vertices.getInt(index*8+4));
            }
        }
        return out.flip();
    }

    /** Compares oriented, material-specific surface area, independent of rectangle partitioning. */
    public static void sameSurface(TileMesh original,TileMesh binary,String message) {
        var expected=surfaceAreas(original);
        var actual=surfaceAreas(binary);
        check(expected.equals(actual),message+" expected="+expected+" actual="+actual);
    }

    private static java.util.Map<String,Double> surfaceAreas(TileMesh mesh) {
        var result=new java.util.TreeMap<String,Double>();
        var vertices=triangleVertices(mesh);
        for(int at=0;at<vertices.remaining();at+=48) {
            float[] a={vertices.getFloat(at),vertices.getFloat(at+4),vertices.getFloat(at+8)};
            float[] b={vertices.getFloat(at+16),vertices.getFloat(at+20),vertices.getFloat(at+24)};
            float[] c={vertices.getFloat(at+32),vertices.getFloat(at+36),vertices.getFloat(at+40)};
            double[] normal={(b[1]-a[1])*(c[2]-a[2])-(b[2]-a[2])*(c[1]-a[1]),
                (b[2]-a[2])*(c[0]-a[0])-(b[0]-a[0])*(c[2]-a[2]),
                (b[0]-a[0])*(c[1]-a[1])-(b[1]-a[1])*(c[0]-a[0])};
            int axis=Math.abs(normal[0])>0?0:Math.abs(normal[1])>0?1:2;
            if(normal[axis]==0)continue;
            String key=axis+"/"+Math.signum(normal[axis])+"/"+a[axis]+"/"+vertices.getInt(at+12);
            result.merge(key,Math.abs(normal[axis])/2,Double::sum);
        }
        for(var batch:mesh.packed()) {
            var f=batch.frame();if(f.kind()!=QuadEncoder.BLOCK)continue;
            var records=ByteBuffer.wrap(batch.records()).order(ByteOrder.nativeOrder());
            while(records.hasRemaining()){
                long word=records.getLong();int face=(int)(word>>>45)&7,n=face/2,sign=(face&1)==0?-1:1;
                double width=((word>>>26)&127)+1,height=((word>>>33)&4095)+1;
                float[] position={f.x()+(word&127)*f.step(),f.y()+((word>>>14)&4095)*f.verticalStep(),f.z()+((word>>>7)&127)*f.step()};
                float plane=position[n]+(sign>0?(n==1?f.verticalStep():f.step()):0);
                var a=batch.appearances().get((int)(word>>>48));int color=a.a();
                if(a.shade()!=0){int value=ByteOrder.nativeOrder()==ByteOrder.LITTLE_ENDIAN?color:Integer.reverseBytes(color);int rgb=((value&255)<<16)|(value&0xff00)|((value>>>16)&255);float light=a.shade()==1?TileMesh.shade(face):(face==3?255:face==2?140:face<2?184:219)/255f;color=TileMesh.rgba(rgb,a.material(),light);}
                result.merge(n+"/"+(double)sign+"/"+plane+"/"+color,width*height*f.step()*(n==1?f.step():f.verticalStep()),Double::sum);
            }
        }
        return result;
    }

    public static void run() {
        var planeKey=new TileKey(0,0,16384,8192);
        var planeSampler=new dev.faraway.k7q4m9.world.SurfaceGridSampler() {
            public int minY() { return -64; } public int maxY() { return 320; } public int seaLevel() { return 63; }
            public dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[] sampleRegion(int x,int z,int width,int depth,int spacing,java.util.function.BooleanSupplier cancelled) {
                check(width==16 && depth==16 && spacing==16384,"Plane sampling must respect independent SOT and LOD");
                var result=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[width*depth];
                java.util.Arrays.fill(result,new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)60,(short)63,0,0x112233,0x345678,true,true)); return result;
            }
        };
        var plane=PlaneTile.generate(planeKey,planeSampler,() -> false);
        check(plane.rgba().length==1024 && (plane.rgba()[0]&255)==0x34 && (plane.rgba()[1]&255)==0x56 && (plane.rgba()[2]&255)==0x78,"Plane must retain only the selected surface color grid");
        var planeMesh=TileMesh.plane(plane);
        check(planeMesh.triangleCount()==2 && planeMesh.bytes()==1024 && !planeMesh.vertices().hasRemaining() && planeMesh.optimize(true,() -> false)==planeMesh,"Plane payload must use shared geometry and retain its color payload through optimization");
        var forestProfile=new VegetationField.Profile(.85,10,5,0x456b32,false);
        var forestSurface=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)80,(short)0,0,0x987654,0x345678,true,false,0,0x66aa44);
        var forestSampler=new dev.faraway.k7q4m9.world.SurfaceGridSampler() {
            public long seed(){return 12345;}
            public int minY(){return -64;}public int maxY(){return 320;}public int seaLevel(){return 63;}
            public VegetationField.Profile vegetationProfile(int id){return forestProfile;}
            public dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[] sampleRegion(int x,int z,int w,int d,int spacing,java.util.function.BooleanSupplier c){var a=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[w*d];java.util.Arrays.fill(a,forestSurface);return a;}
        };
        var forestKey=new TileKey(-1,0,2,2);
        var forestPlane=PlaneTile.generate(forestKey,forestSampler,()->false);
        var repeat=PlaneTile.fromSamples(forestKey,forestSampler,Columns.sampleSurface(forestKey,forestSampler,()->false),()->false);
        check(java.util.Arrays.equals(forestPlane.rgba(),repeat.rgba()),"Fresh and cached plane generation must use identical deterministic forest colors");
        var shallow=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)60,(short)63,0,0x112233,0x345678,true,true);
        var wetSamples=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[34*34];
        java.util.Arrays.fill(wetSamples,shallow);
        var wetKey=new TileKey(0,0,1);
        var wetColumns=Columns.fromSamples(wetKey,forestSampler,()->false,false,wetSamples,true);
        var packed=TileMesh.Format.PACKED_QUADS;
        var wetMesh=new HeightmapMeshBuilder().buildStepped(wetColumns,()->false,true,packed);
        var wetVoxel=new dev.faraway.k7q4m9.lod.mesh.VoxelMeshBuilder().build(
            VoxelTile.generate(wetColumns,new VoxelTile.VerticalRange(-64,80,1),null,()->false),()->false,true,packed);
        for(var mesh:java.util.List.of(wetMesh,wetVoxel)) {
            check(mesh.packed().stream().anyMatch(b->b.frame().kind()==dev.faraway.k7q4m9.lod.mesh.QuadEncoder.BLOCK)
                && mesh.packed().stream().anyMatch(b->b.frame().kind()==dev.faraway.k7q4m9.lod.mesh.QuadEncoder.TRANSPARENT_WATER)
                && mesh.waterColors().rgb()[0]==0x03345678,"Transparent water must retain seabed geometry and actual water depth");
        }
        var wetPlane=PlaneTile.fromSamples(wetKey,forestSampler,wetSamples,()->false)
            .withMaterials(wetSamples,()->false).withWaterBed(wetSamples,true,()->false);
        check(wetPlane.materials().waterBed()[0]==0x03112233
            && wetPlane.withWaterBed(wetSamples,false,()->false).materials().waterBed().length==0,
            "Plane water depth and bed tint must be derived from the same samples and removable");

        var noTrees=PlaneTile.generate(forestKey,forestSampler,false,()->false);
        var cachedNoTrees=PlaneTile.fromSamples(forestKey,forestSampler,Columns.sampleSurface(forestKey,forestSampler,()->false),false,()->false);
        check(java.util.Arrays.equals(noTrees.rgba(),cachedNoTrees.rgba()),"Trees off must also apply when reusing surface samples");
        for(int i=0;i<noTrees.rgba().length;i+=4)check((noTrees.rgba()[i]&255)==0x98 && (noTrees.rgba()[i+1]&255)==0x76 && (noTrees.rgba()[i+2]&255)==0x54,"Trees off must retain ground colors without forest canopy");
        var cache=new dev.faraway.k7q4m9.world.DetachedDecorationSampler.DecorationCache();
        for(boolean structures:new boolean[]{false,true})for(boolean trees:new boolean[]{false,true}) {
            var result=cache.get(forestKey,structures,trees,4096,()->new dev.faraway.k7q4m9.world.DetachedDecorationSampler.Result(java.util.Map.of(),0,0));
            check(result.source()==dev.faraway.k7q4m9.world.DetachedDecorationSampler.DecorationCache.Source.GENERATED,"Each Structures/Trees combination needs a separate cached result");
            check(cache.get(forestKey,structures,trees,4096,()->{throw new AssertionError("Cache miss");}).source()==dev.faraway.k7q4m9.world.DetachedDecorationSampler.DecorationCache.Source.HIT,"Unchanged decoration settings must reuse their cached result");
        }
        var smaller=PlaneTile.generate(new TileKey(-2,0,2,1),forestSampler,()->false);
        int canopy=0;var colors=new java.util.HashSet<Integer>();
        for(int z=0;z<smaller.side();z++)for(int x=0;x<smaller.side();x++) {
            int a=(z*forestPlane.side()+x)*4,b=(z*smaller.side()+x)*4;
            for(int c=0;c<4;c++)check(forestPlane.rgba()[a+c]==smaller.rgba()[b+c],"Canopy must use absolute coordinates, independent of tile size and borders");
            int color=(smaller.rgba()[b]&255)<<16|(smaller.rgba()[b+1]&255)<<8|smaller.rgba()[b+2]&255;
            if(color!=forestSurface.color())canopy++;colors.add(color);
        }
        check(canopy>0 && canopy<smaller.side()*smaller.side() && colors.size()>2,"Forest texture must contain natural crown patches, ground gaps and color variation");
        for(int spacing:new int[]{1,2,4,8,16,32}) {
            var waterSurface=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)60,(short)63,0,0x987654,0x345678,true,true,0,0x66aa44);
            check(PlaneTile.canopyColor(12345,-7,11,spacing,waterSurface,forestProfile)==0x345678,"Water must not be painted with canopy");
            check(PlaneTile.canopyColor(12345,-7,11,spacing,forestSurface,dev.faraway.k7q4m9.world.VegetationField.EMPTY_PROFILE)==forestSurface.color(),"Treeless biomes must retain their surface colors at every canopy scale");
        }
        var nearest=new TileKey(0,0,1);
        check(TileRepresentationSelector.select(nearest,63,200,5,true,false,false,false,false)==Type.PLANE,"Plane Only must include LOD 0");
        check(TileRepresentationSelector.select(nearest,63,200,5,true,true,true,false,false)==Type.HEIGHTMAP,"Tall terrain must use heightmap without volume evidence");
        check(TileRepresentationSelector.select(planeKey,63,64,5,false,false,true,false,false)==Type.VOXEL,"Voxel Only must select a volume even if it needs synthetic data");
        var gridKey=new TileKey(-1,2,8);
        var gridSampler=new dev.faraway.k7q4m9.world.SurfaceGridSampler() {
            public int minY() { return -64; }
            public int maxY() { return 320; }
            public int seaLevel() { return 63; }
            public dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[] sampleRegion(int x,int z,int width,int depth,int spacing,java.util.function.BooleanSupplier cancelled) {
                check(x==gridKey.originX()-8 && z==gridKey.originZ()-8 && width==34 && depth==34 && spacing==8,"Surface grid must include the globally aligned one-cell halo");
                var result=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[width*depth];
                for(int i=0;i<result.length;i++) result[i]=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)(64+i%width),(short)0,0,0x777777,0,true,false);
                return result;
            }
        };
        var sampled=Columns.generate(gridKey,gridSampler,() -> false,true);
        check(sampled.terrainSurface(-1,-1)==64 && sampled.terrainSurface(32,32)==97,"Surface provider must preserve grid order and halo samples");
        var perimeter=new HeightmapMeshBuilder().buildStepped(sampled,()->false).optimize(true,()->false).perimeter();
        check(perimeter.startY(MeshPerimeter.WEST,0)==64 && perimeter.endY(MeshPerimeter.WEST,31)==64,
            "Frustum outline must use the bottom of the exposed wall instead of the top of the voxel");
        check(perimeter.startY(MeshPerimeter.NORTH,0)==65 && perimeter.startY(MeshPerimeter.NORTH,31)==96,
            "Frustum outline must retain individual terrain steps when there is no lower wall edge");
        var decisionKey=new TileKey(0,0,64);
        int decisionSide=decisionKey.blocks()/decisionKey.spacing(),decisionStride=decisionSide+2;
        var decisionSamples=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample[decisionStride*decisionStride];
        var level=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)64,(short)0,0,0x112233,0,true,false);
        java.util.Arrays.fill(decisionSamples,level);
        int savedMaximum=PlaneTile.maxSurfaceY(decisionKey,63,decisionSamples);
        check(savedMaximum==64 && PlaneTile.usePlaneForMaximum(decisionKey,63,savedMaximum,50)==PlaneTile.usePlane(decisionKey,63,decisionSamples,50),"Stored maximum must reproduce the original decision");
        check(TileRepresentationSelector.select(decisionKey,63,savedMaximum,50,true,true,false,false,false)==Type.PLANE,"Lowering the threshold can replace a heightmap with a plane");
        check(TileRepresentationSelector.select(decisionKey,63,savedMaximum,100,true,true,false,false,false)==Type.HEIGHTMAP,"Raising the threshold can replace a plane with a heightmap");
        check(!PlaneTile.usePlane(decisionKey,63,decisionSamples,60),"Sea level offset must affect the plane threshold");
        check(!PlaneTile.usePlane(decisionKey,63,decisionSamples,100) && PlaneTile.usePlane(decisionKey,63,decisionSamples,50),"Plane selection must use the configured threshold");
        check(PlaneTile.usePlane(decisionKey,63,decisionSamples,57) && !PlaneTile.usePlane(decisionKey,63,decisionSamples,58),"Offset must place the threshold between 57 and 58");
        decisionSamples[decisionStride+1]=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)65,(short)0,0,0x112233,0,true,false);
        check(!PlaneTile.usePlane(decisionKey,63,decisionSamples,60),"A larger sampled elevation must select voxels");
        decisionSamples[decisionStride+1]=level;
        var reusedPlane=PlaneTile.fromSamples(decisionKey,63,decisionSamples,() -> false);
        checkPlaneSeaLevelDeviation();
        check(reusedPlane.side()==decisionSide && (reusedPlane.rgba()[0]&255)==0x11,"Plane colors must use the sampled grid without its halo");
        var materialPlane=reusedPlane.withMaterials(decisionSamples,()->false);
        check(materialPlane.materials().bits()==0 && materialPlane.materials().ids().length==0,"Homogeneous planes must omit the ID map");
        check(materialPlane.bytes()==reusedPlane.bytes()+4+materialPlane.materials().appearance().bytes(),"A homogeneous material palette costs one word plus shared surface inputs");
        check(materialPlane.materials().appearance().groundY()[0]==64,"Texture randomization must retain true ground height, not plane height");
        for(boolean blend:new boolean[]{false,true}){
            for(int z=-1;z<=decisionSide;z++)for(int x=-1;x<=decisionSide;x++)decisionSamples[(z+1)*decisionStride+x+1]=
                new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)64,(short)0,0,0x204020+((x+1)*3<<16)+((z+1)*3<<8),0,true,false,(x+z)%5==0?1:0,0);
            var columns=Columns.fromSamples(decisionKey,planeSampler,()->false,blend,decisionSamples);
            var heightmapAppearance=SurfaceAppearance.fromColumns(columns);
            var planeAppearance=SurfaceAppearance.fromSamples(decisionKey,decisionSamples,blend);
            check(java.util.Arrays.equals(heightmapAppearance.cornerTints(),planeAppearance.cornerTints())&&heightmapAppearance.blend()==planeAppearance.blend(),"Plane and heightmap must share tint rules, including halo and disabled blending");
        }
        java.util.Arrays.fill(decisionSamples,level);
        decisionSamples[decisionStride+2]=new dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample((short)64,(short)0,0,0x112233,0,true,false,1,0);
        var mixed=PlaneTile.fromSamples(decisionKey,63,decisionSamples,()->false).withMaterials(decisionSamples,()->false);
        check(mixed.materials().bits()==8 && mixed.materials().palette().length==2 && mixed.materials().ids()[1]==1,"Mixed plane IDs must use the tile interior, with 8-bit point IDs");
        var forestMaterials=repeat.withMaterials(Columns.sampleSurface(forestKey,forestSampler,()->false),()->false).materials();
        check(java.util.Arrays.stream(forestMaterials.palette()).anyMatch(value->value==0),"Canopy blends must retain the baked forest fallback");
        var forestSamples=Columns.sampleSurface(forestKey,forestSampler,()->false);
        var texturedForest=repeat.withMaterials(forestSamples,forestSampler,true,()->false).materials();
        check(texturedForest.canopyTints().length==forestKey.blocks()/forestKey.spacing()*forestKey.blocks()/forestKey.spacing()*2,"Textured canopy must retain independent ground and foliage tint grids");
        check(java.util.Arrays.stream(texturedForest.palette()).anyMatch(value->(value&TextureMaterial.PLANE_CANOPY)!=0 && ((value>>>TextureMaterial.PLANE_LEAF_SHIFT)&255)==7),"Plane canopy must resolve the same leaf material as heightmap trees");
        for(int i=0;i<texturedForest.canopyTints().length;i+=2)if((texturedForest.canopyTints()[i+1]>>>24)!=0)
            check(texturedForest.canopyTints()[i]==0x987654 && (texturedForest.canopyTints()[i+1]&0xffffff)==0x66aa44,"Baked canopy shading must not contaminate either biome tint");
        check(repeat.withMaterials(forestSamples,forestSampler,false,()->false).materials().canopyTints().length==0,"Disabling trees must omit canopy texture metadata");
        var fine=sea(new TileKey(1,0,16),16,24);
        var coarse=sea(new TileKey(1,0,32),16,24);
        var ocean=sea(new TileKey(0,0,64),16,0);
        var builder=new HeightmapMeshBuilder();
        var a=builder.buildStepped(fine,() -> false); var b=builder.buildStepped(coarse,() -> false);
        check(!a.vertices().hasRemaining(),"Opaque surface water must remove all submerged seabed geometry");
        check(topArea(a)==Math.pow(fine.key().blocks(),2) && topArea(b)==Math.pow(coarse.key().blocks(),2),"Shallow water must cover the whole tile at both LOD levels");
        check(fine.key().originX()+fine.key().blocks()==coarse.key().originX(),"Fixtures must share an edge");
        check(edgeHeight(a,true)==edgeHeight(b,false),"Adjacent LOD water edges must meet at the same world height");
        var waterOnly=builder.buildStepped(ocean,() -> false);
        check(!waterOnly.vertices().hasRemaining(),"Ocean-only tiles must not generate an underwater voxel mesh");
        check(waterOnly.waterVertexCount()==6,"Uniform sea should contain only one surface quad, with no side faces");
        var transition=sea(new TileKey(0,0,32),16,0);
        for(int z=-1;z<=32;z++) for(int x=-1;x<=32;x++) transition.surface(x,z,61,63,x<16?0x204080:0x6080c0,true);
        var blendedWater=builder.buildStepped(transition,() -> false);
        check(blendedWater.waterVertexCount()==6,"Biome color changes must not split a flat water quad");
        var waterColors=blendedWater.waterColors();
        check(waterColors!=null && waterColors.side()==32 && waterColors.rgb()[8]==0x204080 && waterColors.rgb()[24]==0x6080c0,
            "Merged water must retain the complete sample color grid, independent of quad corners");
        transition.surface(12,12,61,63,0xff00ff,true);
        var interior=builder.buildStepped(transition,()->false);
        check(interior.waterVertexCount()==6 && interior.waterColors().rgb()[12*32+12]==0xff00ff,
            "Interior biome colors must survive a single merged water quad");
        check(interior.optimize(true,()->false).waterColors()==interior.waterColors(),"Mesh optimization must preserve water colors");
        check(waterOnly.maxY()==63,"Water-only bounds must include the sea surface");
        for(int z=-1;z<=32;z++) for(int x=-1;x<=32;x++) fine.surface(x,z,x>=16?55:61,0,0,false);
        var cliff=triangleVertices(builder.buildStepped(fine,() -> false));
        boolean side=false;
        for(int i=0;i<cliff.remaining();i+=48) if(cliff.getFloat(i)==256 && cliff.getFloat(i+16)==256 && cliff.getFloat(i+32)==256
            && Math.max(cliff.getFloat(i+4),Math.max(cliff.getFloat(i+20),cliff.getFloat(i+36)))>55) side=true;
        check(side,"Unequal surface heights within one vertical cell must retain their exposed side face");
        boolean cancelled=false;
        try { builder.buildStepped(fine,() -> true); } catch(java.util.concurrent.CancellationException expected) { cancelled=true; }
        check(cancelled,"Cancelled meshes must not publish partial geometry");
        var independentKey=new TileKey(0,0,32,16);
        var independentWater=sea(independentKey,16,0);
        check(independentWater.cells()==16 && topArea(builder.buildStepped(independentWater,() -> false))==Math.pow(independentKey.blocks(),2),"Water must cover a tile with 16 samples per side");
    }
    private static Columns sea(TileKey key,int step,int layers) {
        var t=new Columns(key,-64,step,layers);
        for(int z=-1;z<=t.cells();z++) for(int x=-1;x<=t.cells();x++) {
            t.surface(x,z,61,63,0x345678,true);
        }
        return t;
    }
    private static double topArea(TileMesh mesh) {
        var b=mesh.waterVertices().order(ByteOrder.nativeOrder()); double area=0;
        for(int i=0;i<b.remaining();i+=48) {
            float ay=b.getFloat(i+4),by=b.getFloat(i+20),cy=b.getFloat(i+36);
            if(ay!=63 || by!=63 || cy!=63) continue;
            double ax=b.getFloat(i),az=b.getFloat(i+8),bx=b.getFloat(i+16),bz=b.getFloat(i+24),cx=b.getFloat(i+32),cz=b.getFloat(i+40);
            double up=(bz-az)*(cx-ax)-(bx-ax)*(cz-az);
            check(up>0,"Water triangles must face upward for hardware back-face culling");
            area+=up/2;
        }
        return area;
    }
    private static float edgeHeight(TileMesh mesh,boolean east) {
        var b=mesh.waterVertices().order(ByteOrder.nativeOrder()); float high=-Float.MAX_VALUE;
        for(int i=0;i<b.remaining();i+=16) if(b.getFloat(i)==(east?mesh.key().blocks():0)) high=Math.max(high,b.getFloat(i+4));
        return high;
    }
    private static void checkPlaneSeaLevelDeviation() {
        var key=new TileKey(0,0,16);
        int sea=63,threshold=5,side=key.blocks()/key.spacing(),stride=side+2;
        var samples=new SurfaceSample[stride*stride];
        var flat=new SurfaceSample((short)sea,(short)0,0,0x112233,0,true,false);
        java.util.Arrays.fill(samples,flat);
        samples[0]=new SurfaceSample((short)250,(short)0,0,0x112233,0,true,false);
        samples[stride+1]=new SurfaceSample(Short.MIN_VALUE,(short)0,0,0,0,false,false);
        var heights=PlaneTile.surfaceHeights(key,sea,samples);
        check(heights.deviation(true)==0,"Plane selection must ignore the halo and absent ground");
        check(PlaneTile.fromSamples(key,sea,samples,()->false).planeY()==sea,"Plane geometry must remain at sea level");

        samples[stride+1]=new SurfaceSample((short)100,(short)0,0,0x112233,0,true,false);
        heights=PlaneTile.surfaceHeights(key,sea,samples);
        check(heights.deviation(true)==37 && heights.deviation(false)==37,"A raised plateau must count in both modes");

        samples[stride+1]=new SurfaceSample((short)43,(short)0,0,0x112233,0,true,false);
        heights=PlaneTile.surfaceHeights(key,sea,samples);
        check(heights.deviation(true)==20 && heights.deviation(false)==0,"A dry depression must count in Transparent mode");

        samples[stride+1]=new SurfaceSample((short)61,(short)63,0,0x112233,0x345678,true,true);
        heights=PlaneTile.surfaceHeights(key,sea,samples);
        check(heights.deviation(true)==2 && TileRepresentationSelector.select(key,heights.deviation(true),threshold,true,true,false,false,false)==Type.PLANE,
            "Shallow water must satisfy the same Plane Threshold");
        samples[stride+1]=new SurfaceSample((short)43,(short)63,0,0x112233,0x345678,true,true);
        heights=PlaneTile.surfaceHeights(key,sea,samples);
        check(heights.deviation(true)==20 && TileRepresentationSelector.select(key,heights.deviation(true),threshold,true,true,false,false,false)==Type.HEIGHTMAP,
            "Deep water must keep its heightmap in Transparent mode");
        check(TileRepresentationSelector.select(key,heights.deviation(false),threshold,true,true,false,false,false)==Type.PLANE
            && TileRepresentationSelector.select(key,heights.deviation(true),threshold,true,false,false,false,false)==Type.PLANE,
            "Deep water must allow Opaque and forced planes");
    }

    private static void check(boolean value,String message) { if(!value) throw new AssertionError(message); }
}
