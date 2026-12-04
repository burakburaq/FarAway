package dev.faraway.k7q4m9.lod.tiles;


import dev.faraway.k7q4m9.world.SurfaceGridSampler;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;
import dev.faraway.k7q4m9.world.VegetationField;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;
import java.util.function.BooleanSupplier;
import dev.faraway.k7q4m9.lod.mesh.SurfaceAppearance;

/** Two-triangle terrain with a world-space surface/canopy color texture. */
public record PlaneTile(TileKey key,int planeY,int side,byte[] rgba,Materials materials) {
    public PlaneTile(TileKey key,int planeY,int side,byte[] rgba) {this(key,planeY,side,rgba,null);}
    /** Runtime-only palette; disk entries retain canonical samples, never atlas material IDs. */
    public record Materials(byte[] ids,int[] palette,int bits,int[] canopyTints,SurfaceAppearance.Grid appearance,int[] waterBed) {
        public Materials(byte[] ids,int[] palette,int bits,int[] canopyTints,SurfaceAppearance.Grid appearance){
            this(ids,palette,bits,canopyTints,appearance,new int[0]);
        }
        public Materials(byte[] ids,int[] palette,int bits){this(ids,palette,bits,new int[0],SurfaceAppearance.Grid.EMPTY);}
        public Materials(byte[] ids,int[] palette,int bits,int[] canopyTints){this(ids,palette,bits,canopyTints,SurfaceAppearance.Grid.EMPTY);}
        public Materials {
            if(bits!=0 && bits!=8 && bits!=16 || palette.length<1 || palette.length>65536)
                throw new IllegalArgumentException("Invalid plane material palette");
        }
        public long bytes(){return ids.length+4L*(palette.length+canopyTints.length+waterBed.length)+appearance.bytes();}
    }
    public long bytes(){return rgba.length+(materials==null?0:materials.bytes());}
    /** One word per wet plane sample: depth in the high byte and ground color in RGB. */
    public PlaneTile withWaterBed(SurfaceSample[] samples,boolean enabled,BooleanSupplier cancelled) {
        if(!enabled && materials.waterBed().length==0)return this;
        int[] bed=new int[0];
        if(enabled) {
            int stride=side+2;
            for(int z=0;z<side;z++)for(int x=0;x<side;x++) {
                if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
                var sample=samples[(z+1)*stride+x+1];
                if(!sample.water())continue;
                if(bed.length==0)bed=new int[side*side];
                int depth=Math.clamp(sample.waterTopY()-sample.terrainTopY(),1,255);
                bed[z*side+x]=(depth<<24)|(sample.color()&0xffffff);
            }
        }
        var appearance=materials;
        return new PlaneTile(key,planeY,side,rgba,new Materials(appearance.ids(),appearance.palette(),appearance.bits(),
            appearance.canopyTints(),appearance.appearance(),bed));
    }

    /** Reconstruct from cached samples on a worker, without resampling terrain. */
    public PlaneTile withMaterials(SurfaceSample[] samples,BooleanSupplier cancelled) {
        return withMaterials(samples,null,false,cancelled);
    }
    public PlaneTile withMaterials(SurfaceSample[] samples,SurfaceGridSampler sampler,boolean trees,BooleanSupplier cancelled) {
        if(materials!=null)return this;
        int stride=side+2;
        if(samples.length!=stride*stride)throw new IllegalArgumentException("Invalid surface grid size");
        var entries=new java.util.LinkedHashMap<Integer,Integer>();
        int[] indices=new int[side*side];
        byte[] surfaceTints=rgba.clone();
        int[] canopyTints=null,canopyY=null;
        var appearance=SurfaceAppearance.fromSamples(key,samples,sampler!=null&&sampler.biomeBlendEnabled(key.spacing()));
        for(int z=0;z<side;z++)for(int x=0;x<side;x++) {
            if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
            int cell=z*side+x,p=cell*4;
            var sample=samples[(z+1)*stride+x+1];
            int rgb=(rgba[p]&255)<<16|(rgba[p+1]&255)<<8|rgba[p+2]&255;
            // With source metadata available, texture the canopy and its ground separately.
            int descriptor=0;
            if(sample.water())descriptor=dev.faraway.k7q4m9.lod.mesh.TextureMaterial.planeWater();
            else if(sample.terrain()){
                double coverage=0;VegetationField.Profile profile=null;
                if(sampler!=null && trees){
                    profile=sampler.vegetationProfile(sample.biomeId());
                    coverage=texturedCanopyCoverage(sampler.seed(),key.originX()+x*key.spacing(),key.originZ()+z*key.spacing(),key.spacing(),profile);
                }
                if(coverage>0){
                    if(canopyTints==null){canopyTints=new int[side*side*2];canopyY=new int[side*side];}
                    int ground=dev.faraway.k7q4m9.lod.mesh.TextureMaterial.planeSurface(sample.materialState(),sample.material());
                    int leaf=dev.faraway.k7q4m9.lod.mesh.TextureMaterial.leafForLog(profile.logMaterial());
                    int stepY=Math.min(key.spacing(),4),top=sample.terrainTopY()+VegetationField.height(sampler.seed(),key.originX()+x*key.spacing(),key.originZ()+z*key.spacing(),profile);
                    canopyY[cell]=-Math.floorDiv(-top,stepY)*stepY;
                    descriptor=ground|(leaf<<dev.faraway.k7q4m9.lod.mesh.TextureMaterial.PLANE_LEAF_SHIFT)|dev.faraway.k7q4m9.lod.mesh.TextureMaterial.PLANE_CANOPY;
                    canopyTints[cell*2]=sample.color()&0xffffff;
                    canopyTints[cell*2+1]=(VegetationField.foliageTint(profile,sample.foliageColor())&0xffffff)|((int)Math.round(coverage*255)<<24);
                }else if(sampler!=null || rgb==(sample.color()&0xffffff))
                    descriptor=dev.faraway.k7q4m9.lod.mesh.TextureMaterial.planeSurface(sample.materialState(),sample.material());
            }
            if((descriptor&0xff00)!=0 || (descriptor&0x1000000)!=0){
                // Cached RGBA may contain legacy canopy shading/map colors. Never use
                // that already-composited color as the tint of a block texture.
                int tint=sample.water()?sample.waterColor():sample.color();
                surfaceTints[p]=(byte)(tint>>>16);surfaceTints[p+1]=(byte)(tint>>>8);surfaceTints[p+2]=(byte)tint;
            }
            indices[cell]=entries.computeIfAbsent(descriptor,ignored -> entries.size());
        }
        int bits=entries.size()==1?0:entries.size()<=256?8:16;
        byte[] ids=new byte[indices.length*bits/8];
        if(bits!=0)for(int i=0;i<indices.length;i++) {
            ids[i*(bits/8)]=(byte)indices[i];
            if(bits==16)ids[i*2+1]=(byte)(indices[i]>>>8);
        }
        int[] palette=new int[entries.size()];entries.forEach((descriptor,index)->palette[index]=descriptor);
        return new PlaneTile(key,planeY,side,surfaceTints,new Materials(ids,palette,bits,canopyTints==null?new int[0]:canopyTints,canopyY==null?appearance:appearance.withCanopyY(canopyY)));
    }
    private static double texturedCanopyCoverage(long seed,int x,int z,int spacing,VegetationField.Profile profile){
        if(profile.density()<=0||profile.radius()<=0)return 0;
        if(spacing>8){
            double density=0;for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++)density+=VegetationField.density(seed,x+(dx+.5)*spacing/2,z+(dz+.5)*spacing/2,profile)*.25;
            // Match the block-canopy path: one full column once the forest field reaches its threshold.
            return density>=.22?1:0;
        }
        int n=spacing<=2?1:2;double coverage=0;
        for(int dz=0;dz<n;dz++)for(int dx=0;dx<n;dx++)if(covered(seed,x+(dx+.5)*spacing/n,z+(dz+.5)*spacing/n,profile))coverage+=1.0/(n*n);
        return coverage;
    }
    public static PlaneTile generate(TileKey key,SurfaceGridSampler sampler,BooleanSupplier cancelled) {return generate(key,sampler,true,cancelled);}
    public static PlaneTile generate(TileKey key,SurfaceGridSampler sampler,boolean trees,BooleanSupplier cancelled) {
        int side=key.blocks()/key.spacing();
        var samples=sampler.sampleRegion(key.originX(),key.originZ(),side,side,key.spacing(),cancelled);
        byte[] rgba=new byte[Math.multiplyExact(Math.multiplyExact(side,side),4)];
        for(int i=0;i<samples.length;i++) {
            if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            var sample=samples[i]; int color=color(sampler,key,i%side,i/side,sample,trees);
            rgba[i*4]=(byte)(color>>>16); rgba[i*4+1]=(byte)(color>>>8); rgba[i*4+2]=(byte)color; rgba[i*4+3]=(byte)(sample.terrain() || sample.water()?255:0);
        }
        return new PlaneTile(key,sampler.seaLevel(),side,rgba);
    }
    public static boolean usePlane(TileKey key,int seaLevel,SurfaceSample[] samples) {
        return usePlane(key,seaLevel,samples,5);
    }
    public static boolean usePlane(TileKey key,int seaLevel,SurfaceSample[] samples,int threshold) {
        return usePlaneForMaximum(key,seaLevel,maxSurfaceY(key,seaLevel,samples),threshold);
    }
    public static int maxSurfaceY(TileKey key,int seaLevel,SurfaceSample[] samples) {
        return surfaceHeights(key,seaLevel,samples).maximumY();
    }

    public record SurfaceHeights(int seaLevel,int maximumY,int maximumDeviation) {
        public int deviation(boolean transparentWater) {
            return transparentWater?maximumDeviation:maximumY-seaLevel;
        }
    }

    /** Measures the tile interior, excluding its neighbour halo. */
    public static SurfaceHeights surfaceHeights(TileKey key,int seaLevel,SurfaceSample[] samples) {
        int side=key.blocks()/key.spacing(),stride=side+2,maximumY=seaLevel,maximumDeviation=0;
        if(samples.length!=stride*stride) throw new IllegalArgumentException("Invalid surface grid size");
        for(int z=0;z<side;z++) for(int x=0;x<side;x++) {
            var sample=samples[(z+1)*stride+x+1];
            int terrainY=sample.terrainTopY();
            maximumY=Math.max(maximumY,terrainY);
            if(sample.terrain()) maximumDeviation=Math.max(maximumDeviation,Math.abs(terrainY-seaLevel));
            if(sample.water()) {
                maximumY=Math.max(maximumY,sample.waterTopY());
                maximumDeviation=Math.max(maximumDeviation,sample.waterTopY()-seaLevel);
            }
        }
        return new SurfaceHeights(seaLevel,maximumY,maximumDeviation);
    }

    public static boolean usePlaneForMaximum(TileKey key,int seaLevel,int maxSurfaceY,int threshold) {
        return usePlaneForDeviation(key,maxSurfaceY-seaLevel,threshold);
    }

    static boolean usePlaneForDeviation(TileKey key,int deviation,int threshold) {
        return (long)key.spacing()*1000L>(long)threshold*((long)deviation*1000L+111L);
    }
    private static int color(SurfaceGridSampler sampler,TileKey key,int x,int z,SurfaceSample sample,boolean trees) {
        if(sample.water())return sample.waterColor();
        if(!trees)return sample.color();
        try(var profile=WorldgenProfiler.scope(Phase.TREES)) {
            return canopyColor(sampler.seed(),key.originX()+x*key.spacing(),key.originZ()+z*key.spacing(),key.spacing(),sample,sampler.vegetationProfile(sample.biomeId()));
        }
    }
    public static PlaneTile fromSamples(TileKey key,SurfaceGridSampler sampler,SurfaceSample[] samples,BooleanSupplier cancelled) {
        return fromSamples(key,sampler,samples,true,cancelled);
    }
    public static PlaneTile fromSamples(TileKey key,SurfaceGridSampler sampler,SurfaceSample[] samples,boolean trees,BooleanSupplier cancelled) {
        return fromSamples(key,sampler.seaLevel(),samples,sampler,trees,cancelled);
    }
    public static PlaneTile fromSamples(TileKey key,int seaLevel,SurfaceSample[] samples,BooleanSupplier cancelled) {
        return fromSamples(key,seaLevel,samples,null,false,cancelled);
    }
    private static PlaneTile fromSamples(TileKey key,int seaLevel,SurfaceSample[] samples,SurfaceGridSampler sampler,boolean trees,BooleanSupplier cancelled) {
        int side=key.blocks()/key.spacing(),stride=side+2;
        if(samples.length!=stride*stride) throw new IllegalArgumentException("Invalid surface grid size");
        byte[] rgba=new byte[Math.multiplyExact(Math.multiplyExact(side,side),4)];
        for(int z=0;z<side;z++) for(int x=0;x<side;x++) {
            if(cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            var sample=samples[(z+1)*stride+x+1]; int color=sampler==null?(sample.water()?sample.waterColor():sample.color()):color(sampler,key,x,z,sample,trees),i=(z*side+x)*4;
            rgba[i]=(byte)(color>>>16); rgba[i+1]=(byte)(color>>>8); rgba[i+2]=(byte)color; rgba[i+3]=(byte)(sample.terrain() || sample.water()?255:0);
        }
        return new PlaneTile(key,seaLevel,side,rgba);
    }

    /** Top-down canopy color using the same world-space anchors and density as voxel trees. */
    static int canopyColor(long seed,int x,int z,int spacing,SurfaceSample sample,VegetationField.Profile profile) {
        if(sample.water())return sample.waterColor();
        int ground=sample.color();
        if(!sample.terrain() || profile.density()<=0 || profile.radius()<=0)return ground;
        double coverage=0;
        if(spacing<=8) {
            // Bound work by the texel footprint, never by tile area or world height.
            int n=spacing<=2?1:2;
            for(int dz=0;dz<n;dz++)for(int dx=0;dx<n;dx++)
                coverage+=covered(seed,x+(dx+.5)*spacing/n,z+(dz+.5)*spacing/n,profile)?1.0/(n*n):0;
        } else {
            // Large LODs use expected crown cover: no individual tree candidates.
            double radius=profile.radius()+.5,area=Math.PI*radius*radius/64;
            for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++) {
                double density=VegetationField.density(seed,x+(dx+.5)*spacing/2,z+(dz+.5)*spacing/2,profile);
                coverage+=(1-Math.exp(-density*area))*.25;
            }
        }
        if(coverage<=0)return ground;
        int leaves=VegetationField.foliageTint(profile,sample.foliageColor());
        if(profile.logMaterial()==18 || profile.logMaterial()==19)leaves=profile.color();
        double shade=.68+.20*VegetationField.noise(seed^127,x+spacing*.5,z+spacing*.5,32);
        int r=(int)Math.round((ground>>>16&255)*(1-coverage)+(leaves>>>16&255)*shade*coverage);
        int g=(int)Math.round((ground>>>8&255)*(1-coverage)+(leaves>>>8&255)*shade*coverage);
        int b=(int)Math.round((ground&255)*(1-coverage)+(leaves&255)*shade*coverage);
        return r<<16|g<<8|b;
    }
    private static boolean covered(long seed,double x,double z,VegetationField.Profile p) {
        int radius=Math.min(12,p.radius()+1);
        int minX=(int)Math.floor((x-radius-8)/8),maxX=(int)Math.floor((x+radius)/8);
        int minZ=(int)Math.floor((z-radius-8)/8),maxZ=(int)Math.floor((z+radius)/8);
        for(int az=minZ;az<=maxZ;az++)for(int ax=minX;ax<=maxX;ax++) {
            long h=VegetationField.hash(seed,ax,az);
            int tx=ax*8+1+(int)((h>>>8)&7),tz=az*8+1+(int)((h>>>16)&7);
            int r=Math.min(12,p.radius()+((int)(h>>>24)&1));
            double dx=x-tx,dz=z-tz;
            if(dx*dx+dz*dz<=r*r && VegetationField.unit(h)<VegetationField.density(seed,tx,tz,p))return true;
        }
        return false;
    }
}
