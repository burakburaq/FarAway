package dev.faraway.k7q4m9.lod.mesh;


import java.io.ByteArrayOutputStream;
import java.nio.*;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntBinaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.phys.AABB;
import dev.faraway.k7q4m9.lod.tiles.TileKey;
import dev.faraway.k7q4m9.world.*;
import java.util.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Block shapes preserve stairs, slabs and fence silhouettes instead of drawing structure boxes. */
public final class DecorationMeshBuilder {
    public static boolean skipUnsupportedDecoration(BlockState state) {
        var block=state.getBlock();
        return block instanceof net.minecraft.world.level.block.WebBlock
            || block instanceof net.minecraft.world.level.block.AbstractChestBlock<?>
            || block instanceof net.minecraft.world.level.block.CropBlock
            || block instanceof net.minecraft.world.level.block.StemBlock
            || block instanceof net.minecraft.world.level.block.AttachedStemBlock
            || block instanceof net.minecraft.world.level.block.FlowerBlock
            || block instanceof net.minecraft.world.level.block.FlowerBedBlock
            || block instanceof net.minecraft.world.level.block.CactusFlowerBlock
            || block instanceof net.minecraft.world.level.block.TallGrassBlock
            || block instanceof net.minecraft.world.level.block.DryVegetationBlock
            || block instanceof net.minecraft.world.level.block.BushBlock
            || block instanceof net.minecraft.world.level.block.DoublePlantBlock;
    }
    private static final int[][] D={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
    private static final int[][][] F={{{0,0,1},{0,1,1},{0,0,0},{0,1,0}},{{1,0,0},{1,1,0},{1,0,1},{1,1,1}},
        {{0,0,0},{1,0,0},{0,0,1},{1,0,1}},{{0,1,1},{1,1,1},{0,1,0},{1,1,0}},
        {{0,0,0},{0,1,0},{1,0,0},{1,1,0}},{{1,0,1},{1,1,1},{0,0,1},{0,1,1}}};
    private static final int[] TRI={0,1,2,2,1,3};
    public TileMesh buildDetailed(TileKey key,Map<BlockPos,BlockState> blocks,BooleanSupplier cancelled) {
        return buildDetailed(key,blocks,(x,z) -> 0x709050,cancelled);
    }
    public TileMesh buildDetailed(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliageColor,BooleanSupplier cancelled) {
        return buildDetailed(key,blocks,foliageColor,false,cancelled);
    }
    public TileMesh buildDetailed(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliageColor,boolean opaqueLeaves,BooleanSupplier cancelled) {
        return buildDetailed(key,blocks,foliageColor,opaqueLeaves,cancelled,false);
    }
    public TileMesh buildDetailed(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliageColor,boolean opaqueLeaves,BooleanSupplier cancelled,boolean binary) {return buildDetailed(key,blocks,foliageColor,opaqueLeaves,cancelled,binary,TileMesh.Format.INDEXED);}
    public TileMesh buildDetailed(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliageColor,boolean opaqueLeaves,BooleanSupplier cancelled,boolean binary,TileMesh.Format format) {
        return buildDetailed(key,blocks,foliageColor,opaqueLeaves,cancelled,binary,format,null);
    }
    public TileMesh buildDetailed(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliageColor,boolean opaqueLeaves,
                                  BooleanSupplier cancelled,boolean binary,TileMesh.Format format,BlockTint layerTint) {
        return buildDetailed(key,blocks,foliageColor,opaqueLeaves,cancelled,binary,format,key.spacing(),false,null,layerTint);
    }
    /** Tree geometry keeps block resolution independently of the terrain's LOD grid. */
    @FunctionalInterface
    public interface BlockTint {int color(BlockState state,BlockPos pos,int tintIndex);}

    public TileMesh buildGroundPlants(TileKey key,Map<BlockPos,BlockState> plants,BlockTint tint,BooleanSupplier cancelled) {
        var writer=new QuadEncoder(key);
        int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
        for(var entry:plants.entrySet()){
            if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
            var pos=entry.getKey();var state=entry.getValue();
            if(!owns(key,pos))continue;
            var appearance=TextureMaterial.plantAppearance(state);
            if(appearance.material()==TextureMaterial.UNKNOWN)continue;
            writer.groundPlant(pos.getX()-key.originX(),pos.getY(),pos.getZ()-key.originZ(),
                appearance.material(),tint.color(state,pos,appearance.tintIndex()));
            low=Math.min(low,pos.getY());high=Math.max(high,pos.getY()+1);
        }
        return writer.finish(key,new byte[0],new byte[0],low<=high?low:0,low<=high?high:0);
    }

    public TileMesh buildTrees(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliageColor,boolean opaqueLeaves,BooleanSupplier cancelled,boolean binary,TileMesh.Format format) {
        return buildTrees(key,blocks,foliageColor,opaqueLeaves,cancelled,binary,format,null);
    }

    public TileMesh buildTrees(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliageColor,boolean opaqueLeaves,
                               BooleanSupplier cancelled,boolean binary,TileMesh.Format format,BlockTint tint) {
        return buildDetailed(key,blocks,foliageColor,opaqueLeaves,cancelled,binary,format,1,true,tint,tint);
    }
    private TileMesh buildDetailed(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliageColor,boolean opaqueLeaves,BooleanSupplier cancelled,boolean binary,TileMesh.Format format,int detailSpacing,boolean ownedBounds,BlockTint tint,BlockTint layerTint) {
        var writer=format.writer(key,layerTint);
        var out=new ByteArrayOutputStream(); var v=ByteBuffer.allocate(16).order(ByteOrder.nativeOrder());
        var fullFaces=new FaceMesher(binary); var leafFaces=new FaceMesher(binary && opaqueLeaves);
        int leafStep=Math.min(detailSpacing,4);
        var leaves=new HashMap<BlockPos,BlockState>();
        for(var entry:blocks.entrySet()) if(TextureMaterial.isLeaf(entry.getValue())) {
            var p=entry.getKey();
            var cell=new BlockPos(Math.floorDiv(p.getX(),leafStep)*leafStep,Math.floorDiv(p.getY(),leafStep)*leafStep,Math.floorDiv(p.getZ(),leafStep)*leafStep);
            leaves.merge(cell,entry.getValue(),(a,b) -> a.getMapColor(EmptyBlockGetter.INSTANCE,cell).col<=b.getMapColor(EmptyBlockGetter.INSTANCE,cell).col?a:b);
        }
        int low=320,high=-64;
        for(var e:blocks.entrySet()) {
            if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            var p=e.getKey(); var state=e.getValue();
            if(ownedBounds&&!owns(key,p))continue;
            if(TextureMaterial.isLeaf(state) || skipUnsupportedDecoration(state)) continue;
            low=Math.min(low,p.getY()); high=Math.max(high,p.getY()+1);
            int color=state.getMapColor(EmptyBlockGetter.INSTANCE,p).col;
            if(color==0) color=0x709050;
            if(TextureMaterial.block(state)!=0 && TextureMaterial.block(state)!=7) color=0xffffff;
            var boxes=fullBlock(state,detailSpacing)?java.util.List.of(new AABB(0,0,0,1,1,1)):state.getShape(EmptyBlockGetter.INSTANCE,p).toAabbs();
            if(boxes.isEmpty()) continue;
            for(AABB box:boxes) for(int f=0;f<6;f++) {
                int[] d=D[f]; var neighbor=blocks.get(p.offset(d[0],d[1],d[2]));
                boolean onEdge=switch(f) {case 0 -> box.minX==0;case 1 -> box.maxX==1;case 2 -> box.minY==0;case 3 -> box.maxY==1;case 4 -> box.minZ==0;default -> box.maxZ==1;};
                if(onEdge && neighbor!=null) {
                    boolean occludes=TextureMaterial.isLeaf(neighbor)
                        ?opaqueLeaves && leafStep==1:neighbor.isSolidRender() || fullBlock(neighbor,detailSpacing);
                    if(occludes) continue;
                }
                if(box.minX==0 && box.minY==0 && box.minZ==0 && box.maxX==1 && box.maxY==1 && box.maxZ==1) {
                    int material=TextureMaterial.block(state,f);
                    int faceColor=tint==null || material==TextureMaterial.UNKNOWN?color:tint.color(state,p,TextureMaterial.tintIndex(state,f));
                    var layers=TextureMaterial.layerColors(material,color,layerTint,p);
                    fullFaces.add(p.getX(),p.getY(),p.getZ(),f,material+1,faceColor,layers);
                    continue;
                }
                // Some vanilla shapes contain decimal endpoints that cannot fit the packed dyadic grid.
                // Snap endpoints together (not lengths independently) to preserve shared boundaries.
                double ax=format==TileMesh.Format.PACKED_QUADS?packedCoordinate(box.minX):box.minX,ay=format==TileMesh.Format.PACKED_QUADS?packedCoordinate(box.minY):box.minY,az=format==TileMesh.Format.PACKED_QUADS?packedCoordinate(box.minZ):box.minZ;
                double bx=format==TileMesh.Format.PACKED_QUADS?packedCoordinate(box.maxX):box.maxX,by=format==TileMesh.Format.PACKED_QUADS?packedCoordinate(box.maxY):box.maxY,bz=format==TileMesh.Format.PACKED_QUADS?packedCoordinate(box.maxZ):box.maxZ;
                if(bx<=ax||by<=ay||bz<=az)continue;
                writer.quad(f,(float)(p.getX()-key.originX()+ax),(float)(p.getY()+ay),(float)(p.getZ()-key.originZ()+az),
                    (float)(bx-ax),(float)(by-ay),(float)(bz-az),writer.color(color,TextureMaterial.block(state,f)+1,f));
            }
        }
        for(var e:leaves.entrySet()) {
            if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            var p=e.getKey();var state=e.getValue();int material=TextureMaterial.block(state);
            if(ownedBounds&&!owns(key,p))continue;
            int color=material==20?0x619961:material==21?0x80a755:material==26 || material==27?0xffffff:foliageColor.applyAsInt(p.getX(),p.getZ());
            low=Math.min(low,p.getY()); high=Math.max(high,p.getY()+leafStep);
            for(int f=0;f<6;f++) {
                int[] d=D[f]; var adjacent=p.offset(d[0]*leafStep,d[1]*leafStep,d[2]*leafStep);
                if(leaves.containsKey(adjacent)) continue;
                var solid=leafStep==1?blocks.get(adjacent):null;
                if(solid!=null && solid.isSolidRender()) continue;
                int faceMaterial=tint==null?material:TextureMaterial.block(state,f);
                int faceColor=tint==null || faceMaterial<=TextureMaterial.UNKNOWN?color:tint.color(state,p,TextureMaterial.tintIndex(state,f));
                var layers=TextureMaterial.layerColors(faceMaterial,color,layerTint,p);
                leafFaces.add(Math.floorDiv(p.getX(),leafStep),Math.floorDiv(p.getY(),leafStep),Math.floorDiv(p.getZ(),leafStep),f,faceMaterial+1,faceColor,layers);
            }
        }
        fullFaces.emit(writer,1,1,key.originX(),key.originZ(),cancelled);
        leafFaces.emit(writer,leafStep,leafStep,key.originX(),key.originZ(),cancelled);
        return writer.finish(key,out.toByteArray(),new byte[0],low<=high?low:0,low<=high?high:0);
    }
    private static boolean fullBlock(BlockState state,int spacing) {
        return spacing>=2 && (state.getBlock() instanceof StairBlock || state.getBlock() instanceof SlabBlock);
    }
    static double packedCoordinate(double value){return Math.rint(value*256)/256;}
    private static boolean owns(TileKey key,BlockPos pos){return pos.getX()>=key.originX()&&pos.getX()<key.originX()+key.blocks()&&pos.getZ()>=key.originZ()&&pos.getZ()<key.originZ()+key.blocks();}

    /** Converts structure blocks into the tile LOD grid before building faces. */
    public TileMesh buildGrid(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliage,BooleanSupplier cancelled) {
        return buildGrid(key,blocks,foliage,cancelled,false);
    }
    public TileMesh buildGrid(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliage,BooleanSupplier cancelled,boolean binary) {return buildGrid(key,blocks,foliage,cancelled,binary,TileMesh.Format.INDEXED);}
    public TileMesh buildGrid(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliage,BooleanSupplier cancelled,boolean binary,TileMesh.Format format) {
        return buildGrid(key,blocks,foliage,cancelled,binary,format,null);
    }
    public TileMesh buildGrid(TileKey key,Map<BlockPos,BlockState> blocks,IntBinaryOperator foliage,BooleanSupplier cancelled,
                              boolean binary,TileMesh.Format format,BlockTint layerTint) {
        var writer=format.writer(key,layerTint);
        int step=key.spacing(),vertical=Math.min(step,4);
        var cells=new HashMap<BlockPos,Map<BlockState,Integer>>();
        for(var entry:blocks.entrySet()) {
            if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            var p=entry.getKey(); var state=entry.getValue();
            if(skipUnsupportedDecoration(state)) continue;
            var cell=new BlockPos(Math.floorDiv(p.getX()-key.originX(),step),Math.floorDiv(p.getY(),vertical),Math.floorDiv(p.getZ()-key.originZ(),step));
            if(cell.getX()<0 || cell.getX()>=key.blocks()/key.spacing() || cell.getZ()<0 || cell.getZ()>=key.blocks()/key.spacing()) continue;
            cells.computeIfAbsent(cell,unused -> new HashMap<>()).merge(state,1,Integer::sum);
        }
        var faces=new FaceMesher(binary); int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
        for(var entry:cells.entrySet()) {
            if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            var p=entry.getKey();
            var state=entry.getValue().entrySet().stream().sorted(java.util.Comparator
                .<Map.Entry<BlockState,Integer>>comparingInt(Map.Entry::getValue).reversed()
                .thenComparing(e -> e.getKey().toString())).findFirst().orElseThrow().getKey();
            int material=TextureMaterial.block(state);
            int color=state.is(net.minecraft.tags.BlockTags.LEAVES)?(material==20?0x619961:material==21?0x80a755:material==26 || material==27?0xffffff:foliage.applyAsInt(key.originX()+p.getX()*step,key.originZ()+p.getZ()*step)):
                material!=0 && material!=7?0xffffff:state.getMapColor(EmptyBlockGetter.INSTANCE,BlockPos.ZERO).col;
            if(color==0) color=0x709050;
            low=Math.min(low,p.getY()*vertical); high=Math.max(high,(p.getY()+1)*vertical);
            for(int f=0;f<6;f++) { var d=D[f]; if(!cells.containsKey(p.offset(d[0],d[1],d[2]))) faces.add(p.getX(),p.getY(),p.getZ(),f,TextureMaterial.block(state,f)+1,color); }
        }
        var out=new ByteArrayOutputStream(); faces.emit(writer,step,vertical,0,0,cancelled);
        return writer.finish(key,out.toByteArray(),new byte[0],low<=high?low:0,low<=high?high:0);
    }

    /** Approximate vegetation; the generation path uses its forest canopy field at LOD 4+. */
    public static final class ApproxTreeMeshBuilder {
        private static final int[][] D={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
        private static final int[][][] F={{{0,0,1},{0,1,1},{0,0,0},{0,1,0}},{{1,0,0},{1,1,0},{1,0,1},{1,1,1}},
            {{0,0,0},{1,0,0},{0,0,1},{1,0,1}},{{0,1,1},{1,1,1},{0,1,0},{1,1,0}},
            {{0,0,0},{0,1,0},{1,0,0},{1,1,0}},{{1,0,1},{1,1,1},{0,0,1},{0,1,1}}};
        private static final int[] TRI={0,1,2,2,1,3};
        public record Stats(int candidates,int surfaceSamples,int voxels,int triangles,long generationNs,long meshNs) {}
        private Stats stats;
        public Stats stats() { return stats; }
        public TileMesh build(TileKey key,WorldDefinition world,SurfaceGridSampler sampler,int cameraX,int cameraZ,int radius,BooleanSupplier cancelled) {
            return build(key,world,sampler,cameraX,cameraZ,radius,cancelled,false);
        }
        public TileMesh build(TileKey key,WorldDefinition world,SurfaceGridSampler sampler,int cameraX,int cameraZ,int radius,BooleanSupplier cancelled,boolean binary) {return build(key,world,sampler,cameraX,cameraZ,radius,cancelled,binary,TileMesh.Format.INDEXED);}
        public TileMesh build(TileKey key,WorldDefinition world,SurfaceGridSampler sampler,int cameraX,int cameraZ,int radius,BooleanSupplier cancelled,boolean binary,TileMesh.Format format) {
            return build(key,world,sampler,cameraX,cameraZ,radius,cancelled,binary,format,false);
        }
        public TileMesh build(TileKey key,WorldDefinition world,SurfaceGridSampler sampler,int cameraX,int cameraZ,int radius,
                              BooleanSupplier cancelled,boolean binary,TileMesh.Format format,boolean canopyOnly) {
            return build(key,world.seed(),(x,z) -> {
                var s=sampler.vegetationSurface(x,z,key.spacing());
                var p=sampler.vegetationProfile(s.biomeId());
                int foliage=VegetationField.foliageTint(p,s.foliageColor());
                return new VegetationField.Surface(s.terrainTopY(),s.water() || !s.terrain(),p,foliage);
            },cameraX,cameraZ,radius,cancelled,binary,format,canopyOnly);
        }
        public TileMesh build(TileKey key,long seed,VegetationField.Source source,int cameraX,int cameraZ,int radius,BooleanSupplier cancelled) {
            return build(key,seed,source,cameraX,cameraZ,radius,cancelled,false);
        }
        public TileMesh build(TileKey key,long seed,VegetationField.Source source,int cameraX,int cameraZ,int radius,BooleanSupplier cancelled,boolean binary) {return build(key,seed,source,cameraX,cameraZ,radius,cancelled,binary,TileMesh.Format.INDEXED);}
        public TileMesh build(TileKey key,long seed,VegetationField.Source source,int cameraX,int cameraZ,int radius,BooleanSupplier cancelled,boolean binary,TileMesh.Format format) {
            return build(key,seed,source,cameraX,cameraZ,radius,cancelled,binary,format,false);
        }
        TileMesh build(TileKey key,long seed,VegetationField.Source source,int cameraX,int cameraZ,int radius,
                       BooleanSupplier cancelled,boolean binary,TileMesh.Format format,boolean canopyOnly) {
            var writer=format.writer(key);
            long start=System.nanoTime(); int s=key.spacing(),sy=Math.min(s,4),samples=0,candidates=0,side=key.blocks()/key.spacing();
            var cells=new HashMap<Long,Integer>();
            if(s<=8 && !canopyOnly) {
                // Fixed 8-block anchor grid for every near LOD, with a 24-block crown halo.
                int minX=Math.floorDiv(key.originX()-24,8),maxX=Math.floorDiv(key.originX()+key.blocks()+24,8);
                int minZ=Math.floorDiv(key.originZ()-24,8),maxZ=Math.floorDiv(key.originZ()+key.blocks()+24,8);
                for(int az=minZ;az<=maxZ;az++) for(int ax=minX;ax<=maxX;ax++) {
                    check(cancelled); long h=VegetationField.hash(seed,ax,az);
                    int x=ax*8+1+(int)((h>>>8)&7),z=az*8+1+(int)((h>>>16)&7);
                    if(!inside(x,z,24,cameraX,cameraZ,radius)) continue;
                    var surface=source.sample(x,z); samples++;
                    var p=surface.profile(); if(surface.wet() || VegetationField.unit(h)>=VegetationField.density(seed,x,z,p)) continue;
                    candidates++; int height=VegetationField.height(seed,x,z,p),ground=surface.ground();
                    int r=Math.min(12,p.radius()+((int)(h>>>24)&1));
                    int crownBottom=ground+Math.max(2,height/3),top=ground+height;
                    // The upper byte belongs to material/trunk flags, never to the biome tint's alpha.
                    int color=((TextureMaterial.leafForLog(p.logMaterial())+1)<<24)|(surface.foliageColor()&0xffffff);
                    for(int vz=Math.floorDiv(z-r-key.originZ(),s);vz<=Math.floorDiv(z+r-key.originZ(),s);vz++)
                        for(int vx=Math.floorDiv(x-r-key.originX(),s);vx<=Math.floorDiv(x+r-key.originX(),s);vx++) {
                            if(vx< -1 || vx>side || vz< -1 || vz>side) continue;
                            double dx=Math.max(0,Math.abs(key.originX()+(vx+.5)*s-x)-s*.5);
                            double dz=Math.max(0,Math.abs(key.originZ()+(vz+.5)*s-z)-s*.5);
                            for(int vy=Math.floorDiv(crownBottom,sy);vy<=Math.floorDiv(top-1,sy);vy++) {
                                double t=Math.max(0,Math.min(1,((vy+.5)*sy-crownBottom)/(top-crownBottom)));
                                double shape=p.conifer()?1-t*.85:Math.sqrt(Math.max(.15,1-Math.pow(2*t-1,2)));
                                if(dx*dx+dz*dz<=r*r*shape*shape) put(cells,vx,vy,vz,color,side);
                            }
                        }
                    if(s<=4) for(int vy=Math.floorDiv(ground,sy);vy<Math.floorDiv(crownBottom,sy);vy++)
                        put(cells,Math.floorDiv(x-key.originX(),s),vy,Math.floorDiv(z-key.originZ(),s),0x80000000|((p.logMaterial()+1)<<24)|0xffffff,side);
                }
            } else {
                // No tree candidates: directly sample the same low-frequency forest field.
                for(int z=-1;z<=side;z++) for(int x=-1;x<=side;x++) {
                    check(cancelled); int wx=key.originX()+x*s,wz=key.originZ()+z*s;
                    if(!inside(wx,wz,s,cameraX,cameraZ,radius)) continue;
                    var surface=source.sample(wx,wz); samples++;
                    var p=surface.profile(); if(surface.wet() || p.density()==0) continue;
                    double coverage=0;
                    for(int dz=0;dz<2;dz++) for(int dx=0;dx<2;dx++)
                        coverage+=VegetationField.density(seed,wx+(dx+.5)*s/2,wz+(dz+.5)*s/2,p)*.25;
                    if(coverage<.22) continue;
                    int height=VegetationField.height(seed,wx,wz,p);
                    int bottom=surface.ground()+Math.max(2,height/3),top=surface.ground()+height;
                    int color=((TextureMaterial.leafForLog(p.logMaterial())+1)<<24)|(surface.foliageColor()&0xffffff);
                    for(int y=Math.floorDiv(bottom,sy);y<=Math.floorDiv(top-1,sy);y++) put(cells,x,y,z,color,side);
                }
            }
            long generated=System.nanoTime(); var out=new ByteArrayOutputStream(); var faces=new FaceMesher(binary);
            int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
            long[] keys=cells.keySet().stream().mapToLong(Long::longValue).sorted().toArray();
            for(long position:keys) {
                check(cancelled); int x=(int)(position&0xfffff)-1,z=(int)((position>>>20)&0xfffff)-1,y=(int)(position>>>40)-32768;
                if(x<0 || x>=side || z<0 || z>=side) continue;
                low=Math.min(low,y*sy);high=Math.max(high,(y+1)*sy); int color=cells.get(position);
                boolean trunk=(color&0x80000000)!=0;
                int material=(color>>>24)&127;
                color&=0xffffff;
                if(trunk) color=0xffffff;
                for(int f=0;f<6;f++) {
                    var d=D[f]; if(cells.containsKey(pack(x+d[0],y+d[1],z+d[2]))) continue;
                    faces.add(x,y,z,f,material,color);
                }
            }
            faces.emit(writer,s,sy,0,0,cancelled);
            var mesh=writer.finish(key,out.toByteArray(),new byte[0],low<=high?low:0,low<=high?high:0);
            stats=new Stats(candidates,samples,cells.size(),Math.toIntExact(mesh.triangleCount()),generated-start,System.nanoTime()-generated);
            return mesh;
        }
        private static void put(Map<Long,Integer> cells,int x,int y,int z,int color,int side) {
            if(x>=-1 && x<=side && z>=-1 && z<=side) cells.merge(pack(x,y,z),color,Math::min);
        }
        private static long pack(int x,int y,int z) { return ((long)(y+32768)<<40)|((long)(z+1)<<20)|(x+1); }
        private static void check(BooleanSupplier c) { if(c.getAsBoolean()) throw new java.util.concurrent.CancellationException(); }
        private static boolean inside(int x,int z,int pad,int cx,int cz,int radius) {
            double dx=Math.max(0,Math.abs((double)x-cx)-pad),dz=Math.max(0,Math.abs((double)z-cz)-pad);
            return dx*dx+dz*dz<=(double)radius*radius;
        }

    }

    /** Selects the merger and writes classic rectangles in tile-relative coordinates. */
    private static final class FaceMesher {
        private final GreedyMesher.Faces greedy;
        private final BinaryGreedyMesher.Faces binary;
        private java.util.Map<TextureMaterial.LayerColors,Integer> tintIds;
        private java.util.List<TextureMaterial.LayerColors> tints;
        FaceMesher(boolean useBinary) {
            greedy=useBinary?null:new GreedyMesher.Faces();
            binary=useBinary?new BinaryGreedyMesher.Faces():null;
        }
        void add(int x,int y,int z,int face,int material,int color,TextureMaterial.LayerColors layers) {
            if(layers==null){add(x,y,z,face,material,color);return;}
            if(tintIds==null){tintIds=new HashMap<>();tints=new java.util.ArrayList<>();}
            int id=tintIds.computeIfAbsent(layers,value->{tints.add(value);return tints.size()-1;});
            add(x,y,z,face,material,~id);
        }
        void add(int x,int y,int z,int face,int material,int color) {
            if(binary!=null)binary.add(x,y,z,face,material,color);
            else greedy.add(x,y,z,face,material,color);
        }
        void emit(TileMesh.Writer writer,int stepX,int stepY,int originX,int originZ,BooleanSupplier cancelled) {
            GreedyMesher.FaceRectangle emit=(f,plane,u,v,w,h,material,color) -> {
                int x=f<2?plane:u,y=f<2 || f>=4?v:plane,z=f<2?u:f>=4?plane:v;
                int dx=f<2?1:w,dy=f<2 || f>=4?h:1,dz=f<2?w:f>=4?1:h;
                int rgba;
                if(color<0 && tints!=null){
                    var layers=tints.get(~color);
                    rgba=writer instanceof QuadEncoder encoder?encoder.layeredColor(layers,material,f):writer.color(layers.base(),material,f);
                } else rgba=writer.color(color,material,f);
                writer.quad(f,x*(float)stepX-originX,y*(float)stepY,z*(float)stepX-originZ,
                    dx*(float)stepX,dy*(float)stepY,dz*(float)stepX,rgba);
            };
            if(binary!=null)binary.emit(cancelled,emit);else greedy.emit(cancelled,emit);
        }
    }
}
