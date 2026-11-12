package dev.faraway.k7q4m9.lod.cache;

import java.util.Properties;

public record DiskCacheSettings(boolean enabled, Profile profile, Capacity capacity, long customMiB, Eviction eviction, Workers workers, boolean detailsHud, String compressionTestProfiles) {
    public static final String DEFAULT_COMPRESSION_TEST_PROFILES="none, lz4-hc-1, zstd-4";
    public static final long MIB=1024L*1024;
    public static final DiskCacheSettings DEFAULT=new DiskCacheSettings(true,Profile.defaults(Codec.ZSTD),
        Capacity.BALANCED,4096,new Eviction(72,10,20,4,.5),Workers.DEFAULT,false,DEFAULT_COMPRESSION_TEST_PROFILES);

    public record Workers(int read,int write,int decode,int readQueueMiB,int writeQueueMiB) {
        public static final Workers DEFAULT=new Workers(1,1,1,32,64);
        public Workers {
            if(read<1 || read>4 || write<1 || write>4 || decode<1 || decode>4)
                throw new IllegalArgumentException("Cache worker counts must be between 1 and 4");
            if(readQueueMiB<16 || readQueueMiB>256 || writeQueueMiB<16 || writeQueueMiB>256)
                throw new IllegalArgumentException("Cache queue budgets must be between 16 and 256 MiB");
        }
        public long readQueueBytes() { return readQueueMiB*MIB; }
        public long writeQueueBytes() { return writeQueueMiB*MIB; }

        static Workers load(Properties p) {
            try {
                return new Workers(Integer.parseInt(p.getProperty("diskCache.readWorkers","1")),
                    Integer.parseInt(p.getProperty("diskCache.writeWorkers","1")),
                    Integer.parseInt(p.getProperty("diskCache.decodeWorkers",Integer.toString(DEFAULT.decode()))),
                    Integer.parseInt(p.getProperty("diskCache.readQueueMiB",Integer.toString(DEFAULT.readQueueMiB()))),
                    Integer.parseInt(p.getProperty("diskCache.writeQueueMiB",Integer.toString(DEFAULT.writeQueueMiB()))));
            } catch(IllegalArgumentException invalid) { return DEFAULT; }
        }
        void save(Properties p) {
            p.setProperty("diskCache.readWorkers",Integer.toString(read));
            p.setProperty("diskCache.writeWorkers",Integer.toString(write));
            p.setProperty("diskCache.decodeWorkers",Integer.toString(decode));
            p.setProperty("diskCache.readQueueMiB",Integer.toString(readQueueMiB));
            p.setProperty("diskCache.writeQueueMiB",Integer.toString(writeQueueMiB));
        }
    }

    public enum Capacity {
        MINIMAL("Minimal",512), LIGHT("Light",2048), BALANCED("Balanced",4096),
        EXTENDED("Extended",8192), MASSIVE("Massive",32768), UNLIMITED("Unlimited",0), CUSTOM("Custom",0);
        public final String label;
        final long mib;
        Capacity(String label,long mib) { this.label=label; this.mib=mib; }
    }

    public enum Codec { NONE, LZ4, ZSTD }

    public record Profile(Codec codec,int level) {
        public Profile {
            if(switch(codec) { case NONE -> level!=0; case LZ4 -> level<0 || level>17;
                case ZSTD -> level==0 || level< -20 || level>22; }) throw new IllegalArgumentException("Invalid cache compression level");
        }
        public static Profile defaults(Codec codec) {
            return new Profile(codec,switch(codec) { case NONE -> 0; case LZ4 -> 1; case ZSTD -> 4; });
        }
        public String levelLabel() {
            if(codec==Codec.NONE) return "None";
            if(codec==Codec.LZ4) return level==0?"Fast":"HC "+level;
            return level<0?"Fast "+(-level):Integer.toString(level);
        }
        public String fileName() {
            return switch(codec) {
                case NONE -> "lod-none.sqlite";
                case LZ4 -> "lod-lz4."+(level==0?"fast":Integer.toString(level))+".sqlite";
                case ZSTD -> "lod-zstd."+(level<0?"fast"+(-level):Integer.toString(level))+".sqlite";
            };
        }
        public static Profile forFile(String name) {
            for(var codec:Codec.values()) {
                int min=codec==Codec.ZSTD?-20:0;
                int max=switch(codec) { case NONE -> 0; case LZ4 -> 17; case ZSTD -> 22; };
                for(int level=min;level<=max;level++) {
                    if(codec==Codec.ZSTD && level==0) continue;
                    var profile=new Profile(codec,level);
                    if(profile.fileName().equals(name)) return profile;
                }
            }
            return null;
        }
    }

    public record Eviction(double halfLifeHours,double minGenerationMs,double lodAdvantagePercent,
                           double minTileKiB,double sizeExponent) {
        public Eviction {
            check(halfLifeHours,1,720); check(minGenerationMs,.1,1000); check(lodAdvantagePercent,0,100);
            check(minTileKiB,1,256); check(sizeExponent,0,1);
        }
        private static void check(double value,double min,double max) {
            if(!Double.isFinite(value) || value<min || value>max) throw new IllegalArgumentException("Invalid eviction setting");
        }
        double score(long now,long lastAccess,double generationMs,int lod,int bytes) {
            double ageHours=Math.max(0,(double)now-lastAccess)/3600.0;
            return -Math.log(2)*ageHours/halfLifeHours
                +Math.log(Math.max(Double.isFinite(generationMs)?generationMs:0,minGenerationMs))
                +Math.log1p(lodAdvantagePercent/100*lod/18)
                -sizeExponent*Math.log(Math.max(bytes/1024.0,minTileKiB));
        }
    }

    public DiskCacheSettings(boolean enabled,Profile profile,Capacity capacity,long customMiB,Eviction eviction) {
        this(enabled,profile,capacity,customMiB,eviction,Workers.DEFAULT);
    }

    public DiskCacheSettings(boolean enabled,Profile profile,Capacity capacity,long customMiB,Eviction eviction,Workers workers) {
        this(enabled,profile,capacity,customMiB,eviction,workers,DEFAULT.detailsHud,DEFAULT_COMPRESSION_TEST_PROFILES);
    }

    public DiskCacheSettings {
        if(customMiB<=0 || customMiB>Long.MAX_VALUE/MIB) throw new IllegalArgumentException("Invalid disk cache capacity");
    }
    public long limitBytes() {
        return capacity==Capacity.UNLIMITED?Long.MAX_VALUE:(capacity==Capacity.CUSTOM?customMiB:capacity.mib)*MIB;
    }
    public static DiskCacheSettings load(Properties p) {
        var d=DEFAULT;
        try {
            var codec=Codec.valueOf(p.getProperty("diskCache.codec",d.profile.codec.name()));
            int level=Integer.parseInt(p.getProperty("diskCache.level",Integer.toString(Profile.defaults(codec).level())));
            return new DiskCacheSettings(Boolean.parseBoolean(p.getProperty("diskCache.enabled","true")),
                new Profile(codec,level),
                Capacity.valueOf(p.getProperty("diskCache.capacity","BALANCED")),Long.parseLong(p.getProperty("diskCache.customMiB","4096")),
                new Eviction(number(p,"halfLife",d.eviction.halfLifeHours),number(p,"minGeneration",d.eviction.minGenerationMs),
                    number(p,"lodAdvantage",d.eviction.lodAdvantagePercent),number(p,"minSize",d.eviction.minTileKiB),
                    number(p,"sizeExponent",d.eviction.sizeExponent)),Workers.load(p),
                Boolean.parseBoolean(p.getProperty("diskCache.detailsHud",Boolean.toString(d.detailsHud))),
                p.getProperty("diskCache.compressionTestProfiles",DEFAULT_COMPRESSION_TEST_PROFILES));
        } catch(IllegalArgumentException invalid) { return d; }
    }
    private static double number(Properties p,String key,double fallback) {
        return Double.parseDouble(p.getProperty("diskCache."+key,Double.toString(fallback)));
    }
    public void save(Properties p) {
        workers.save(p);
        p.setProperty("diskCache.compressionTestProfiles",compressionTestProfiles);
        p.setProperty("diskCache.detailsHud",Boolean.toString(detailsHud));
        p.setProperty("diskCache.enabled",Boolean.toString(enabled));
        p.setProperty("diskCache.codec",profile.codec.name());
        p.setProperty("diskCache.level",Integer.toString(profile.level));
        p.setProperty("diskCache.capacity",capacity.name());
        p.setProperty("diskCache.customMiB",Long.toString(customMiB));
        p.setProperty("diskCache.halfLife",Double.toString(eviction.halfLifeHours));
        p.setProperty("diskCache.minGeneration",Double.toString(eviction.minGenerationMs));
        p.setProperty("diskCache.lodAdvantage",Double.toString(eviction.lodAdvantagePercent));
        p.setProperty("diskCache.minSize",Double.toString(eviction.minTileKiB));
        p.setProperty("diskCache.sizeExponent",Double.toString(eviction.sizeExponent));
    }
}
