package dev.faraway.k7q4m9.world;

import dev.faraway.k7q4m9.lod.mesh.TextureMaterial;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.levelgen.feature.TreeFeature;

/** Deterministic world-space vegetation sampling and biome profiles. */
public final class VegetationField {
    public record Profile(double density,int height,int radius,int color,boolean conifer,int logMaterial) {
        public Profile(double density,int height,int radius,int color,boolean conifer) { this(density,height,radius,color,conifer,6); }
    }
    public record Surface(int ground,boolean wet,Profile profile,int foliageColor) {
        public Surface(int ground,boolean wet,Profile profile) { this(ground,wet,profile,profile.color()); }
    }
    @FunctionalInterface public interface Source { Surface sample(int x,int z); }
    public static long hash(long seed,int x,int z) {
        long v=seed ^ x*0x9e3779b97f4a7c15L ^ z*0xc2b2ae3d27d4eb4fL;
        v=(v^(v>>>30))*0xbf58476d1ce4e5b9L; v=(v^(v>>>27))*0x94d049bb133111ebL; return v^(v>>>31);
    }
    public static int plantRank(long seed,int step,int index,int x,int y,int z) {
        long salt=seed ^ ((long)step<<32) ^ index ^ (y*0x632be59bd9b4e019L);
        return (int)(unit(hash(salt,x,z))*100);
    }

    public static double unit(long value) { return (value>>>11)*0x1.0p-53; }
    public static double noise(long seed,double x,double z,int period) {
        int ix=(int)Math.floor(x/period),iz=(int)Math.floor(z/period);
        double tx=x/period-ix,tz=z/period-iz; tx=tx*tx*(3-2*tx); tz=tz*tz*(3-2*tz);
        double a=unit(hash(seed,ix,iz)),b=unit(hash(seed,ix+1,iz));
        double c=unit(hash(seed,ix,iz+1)),d=unit(hash(seed,ix+1,iz+1));
        return (a+(b-a)*tx)*(1-tz)+(c+(d-c)*tx)*tz;
    }
    public static double density(long seed,double x,double z,Profile p) {
        return Math.min(1,p.density()*(.25+1.25*noise(seed,x,z,128)));
    }
    public static int height(long seed,int x,int z,Profile p) {
        return Math.max(4,p.height()+(int)Math.round(6*(noise(seed^91,x,z,64)-.5)));
    }
    public static int color(long seed,int x,int z,Profile p) {
        double shade=.86+.26*noise(seed^127,x,z,32);
        return (Math.min(255,(int)((p.color()>>16&255)*shade))<<16)|(Math.min(255,(int)((p.color()>>8&255)*shade))<<8)|Math.min(255,(int)((p.color()&255)*shade));
    }

    /** Immutable biome profiles derived from feature metadata. */
    public static final Profile EMPTY_PROFILE=new Profile(0,0,0,0,false);
    public static boolean moddedBiome(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> biome) {
        return biome.unwrapKey().map(key -> !key.identifier().getNamespace().equals("minecraft")).orElse(false);
    }
    public static boolean isTree(net.minecraft.world.level.levelgen.placement.PlacedFeature placed,boolean registered) {
        return placed.getFeatures().anyMatch(holder -> {
            var feature=holder.value();
            if(feature instanceof TreeFeature)return true;
            if(!registered)return false;
            var type=net.minecraft.core.registries.BuiltInRegistries.FEATURE_TYPE.getKey(feature.codec());
            return type!=null && !type.getNamespace().equals("minecraft") && treeName(type.getPath())
                || holder.unwrapKey().map(key -> !key.identifier().getNamespace().equals("minecraft")
                    && treeName(key.identifier().getPath())).orElse(false);
        });
    }
    private static boolean treeName(String path) {
        return path.equals("tree") || path.startsWith("tree_") || path.endsWith("_tree") || path.contains("_tree_");
    }

    public static Profile profile(WorldDefinition world,int id) { return profile(world,id,false); }
    public static Profile profile(WorldDefinition world,int id,boolean registered) {
        var registry=world.registries().lookupOrThrow(Registries.BIOME); var biome=registry.byId(id);
        if(biome==null) return new Profile(0,0,0,0,false);
        boolean trees=world.generator().getBiomeGenerationSettings(registry.wrapAsHolder(biome)).features().stream().flatMap(set -> set.stream())
            .anyMatch(h -> isTree(h.value(),registered));
        if(!trees) return new Profile(0,0,0,0,false);
        String n=registry.getKey(biome).getPath();
        int log=TextureMaterial.logType(n);
        if(n.contains("jungle")) return new Profile(.95,20,7,0x376d29,false,log);
        if(n.contains("cherry")) return new Profile(.7,9,5,0xd98caa,false,log);
        if(n.contains("pale_garden")) return new Profile(.9,11,6,0x899782,false,log);
        if(n.contains("taiga") || n.contains("grove")) return new Profile(.8,15,4,0x365b42,true,log);
        if(n.contains("forest")) return new Profile(.85,n.contains("birch")?11:10,5,n.contains("birch")?0x6b893d:0x456b32,false,log);
        if(n.contains("swamp")) return new Profile(.65,n.contains("mangrove")?12:9,6,0x526f35,false,log);
        if(n.contains("savanna")) return new Profile(.3,8,6,0x77803d,false,log);
        return new Profile(.09,8,4,0x54823a,false);
    }
    public static int foliageTint(Profile p,int biomeTint) {
        return p.logMaterial()==12?0x619961:p.logMaterial()==13?0x80a755:p.logMaterial()==18 || p.logMaterial()==19?0xffffff:biomeTint;
    }
}
