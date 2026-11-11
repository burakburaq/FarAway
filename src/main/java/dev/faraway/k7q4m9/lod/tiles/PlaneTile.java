package dev.faraway.k7q4m9.lod.tiles;


import dev.faraway.k7q4m9.world.SurfaceGridSampler;
import dev.faraway.k7q4m9.world.SurfaceGridSampler.SurfaceSample;
import dev.faraway.k7q4m9.world.VegetationField;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler;
import dev.faraway.k7q4m9.diagnostics.WorldgenProfiler.Phase;
import java.util.function.BooleanSupplier;

/** Two-triangle terrain with a world-space surface/canopy color texture. */
public record PlaneTile(TileKey key,int planeY,int side,byte[] rgba) {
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
    /** Maximum over the tile interior, excluding the neighbour halo. */
    public static int maxSurfaceY(TileKey key,int seaLevel,SurfaceSample[] samples) {
        int side=key.blocks()/key.spacing(),stride=side+2,max=seaLevel;
        if(samples.length!=stride*stride) throw new IllegalArgumentException("Invalid surface grid size");
        for(int z=0;z<side;z++) for(int x=0;x<side;x++) {
            var sample=samples[(z+1)*stride+x+1];
            max=Math.max(max,sample.terrainTopY());
            if(sample.water()) max=Math.max(max,sample.waterTopY());
        }
        return max;
    }
    public static boolean usePlaneForMaximum(TileKey key,int seaLevel,int maxSurfaceY,int threshold) {
        return (long)key.spacing()*1000L>(long)threshold*((long)(maxSurfaceY-seaLevel)*1000L+111L);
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
