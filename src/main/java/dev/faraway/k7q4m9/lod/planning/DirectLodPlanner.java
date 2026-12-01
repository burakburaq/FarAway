package dev.faraway.k7q4m9.lod.planning;

import dev.faraway.k7q4m9.lod.planning.methods.ScreenSpaceLod;
import dev.faraway.k7q4m9.lod.planning.methods.DistanceLod;
import dev.faraway.k7q4m9.lod.planning.methods.LodMethod;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.List;

/** Plans leaf tiles directly from projected sample spacing, without generating ancestors. */
public final class DirectLodPlanner {
    private ScreenSpaceLod projection;
    private java.util.function.Predicate<TileKey> coverage=key->true;
    public void setCoverage(java.util.function.Predicate<TileKey> value){coverage=value;}
    public void setProjection(ScreenSpaceLod value) { projection=value; }
    private final java.util.Map<TileKey,Integer> history=new java.util.HashMap<>();
    private int lowerTolerance,upperTolerance;
    public void setHistory(Set<TileKey> previous,int lower,int upper) {
        lowerTolerance=lower;upperTolerance=upper;history.clear();
        for(var tile:previous)history.put(new TileKey(tile.x(),tile.z(),tile.sizeSpacing()),Integer.numberOfTrailingZeros(tile.spacing()));
        for(int size=1;size<262144;size*=2){
            var parents=new java.util.HashSet<TileKey>();
            for(var key:history.keySet())if(key.sizeSpacing()==size)parents.add(new TileKey(Math.floorDiv(key.x(),2),Math.floorDiv(key.z(),2),size*2));
            for(var parent:parents){int min=18;boolean complete=true;
                for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++){
                    var lod=history.get(new TileKey(parent.x()*2+dx,parent.z()*2+dz,size));if(lod==null)complete=false;else min=Math.min(min,lod);
                }
                if(complete)history.putIfAbsent(parent,min);
            }
        }
    }
    public static int hysteresisLevel(double allowed,int previous,int lower,int upper) {
        int raw=level(allowed);
        return raw<previous?Math.min(previous,level(allowed*(1+upper/100.0))):raw>previous?Math.max(previous,level(allowed*(1-lower/100.0))):previous;
    }
    private static int level(double allowed) { return allowed<1?0:Math.min(18,Math.max(0,Math.getExponent(allowed))); }
    private final long seed;
    private final LodScatter.Config scatter;
    public DirectLodPlanner() { this(0); }
    public DirectLodPlanner(long seed) { this.seed=seed; this.scatter=null; }
    public DirectLodPlanner(LodScatter.Config scatter) { this.seed=0; this.scatter=scatter; }
    public record Plan(Set<TileKey> leaves,Set<TileKey> deferred,List<TileKey> nearestFirst,boolean budgetLimited,java.util.Map<TileKey,TileKey> refinements) {
        public Plan(Set<TileKey> leaves,Set<TileKey> deferred,List<TileKey> nearestFirst,boolean budgetLimited){this(leaves,deferred,nearestFirst,budgetLimited,java.util.Map.of());}
        public Plan {leaves=Set.copyOf(leaves);deferred=Set.copyOf(deferred);nearestFirst=List.copyOf(nearestFirst);refinements=java.util.Map.copyOf(refinements);}
        public Plan acceptRefinement(TileKey source,TileKey finer){
            if(!leaves.contains(source)||!finer.equals(refinements.get(source)))return this;
            var next=new java.util.HashSet<>(leaves);next.remove(source);next.add(finer);
            var ordered=new java.util.ArrayList<>(nearestFirst);int index=ordered.indexOf(source);if(index>=0)ordered.set(index,finer);
            var pending=new java.util.HashMap<>(refinements);pending.remove(source);
            return new Plan(next,deferred,ordered,budgetLimited,pending);
        }
    }
    private record Candidate(TileKey key,double distance) {}

    public Plan plan(Set<TileKey> roots,double x,double y,double z,double minY,double maxY,
                     int screenHeight,double fov,double samplePixels,int tileBudget) {
        return plan(roots,x,y,z,minY,maxY,screenHeight,fov,samplePixels,tileBudget,Double.POSITIVE_INFINITY);
    }
    public Plan plan(Set<TileKey> roots,double x,double y,double z,double minY,double maxY,
                     int screenHeight,double fov,double samplePixels,int tileBudget,double radiusBlocks) {
        if(screenHeight<1 || fov<=0 || fov>=180 || !Double.isFinite(samplePixels) || samplePixels<=0 || roots.size()>tileBudget)
            throw new IllegalArgumentException("Invalid direct LOD plan parameters");
        if(Double.isNaN(radiusBlocks) || radiusBlocks<=0) throw new IllegalArgumentException("Invalid render radius");
        double scale=screenHeight/(2*Math.tan(Math.toRadians(fov)/2));
        var distance=new DistanceLod(x,y,z,minY,maxY,scale);
        LodMethod method=projection==null?distance:projection.withFallback(distance);
        var leaves=new LinkedHashSet<TileKey>();
        for(var root:roots) if(intersects(root,x,z,radiusBlocks)&&coverage.test(root)) leaves.add(root);
        var candidates=new PriorityQueue<Candidate>(Comparator.comparingDouble(Candidate::distance)
            .thenComparingInt(c -> -c.key().spacing()).thenComparingInt(c -> c.key().x()).thenComparingInt(c -> c.key().z()));
        for(var root:leaves) offer(candidates,root,distance,method,samplePixels);
        while(!candidates.isEmpty() && leaves.size()+3<=tileBudget) {
            if(Thread.currentThread().isInterrupted())throw new java.util.concurrent.CancellationException();
            var parent=candidates.remove().key();
            if(!leaves.remove(parent)) continue;
            for(int dz=0;dz<2;dz++) for(int dx=0;dx<2;dx++) {
                var child=parent.child(dx,dz);
                if(!intersects(child,x,z,radiusBlocks)||!coverage.test(child)) continue;
                leaves.add(child);
                offer(candidates,child,distance,method,samplePixels);
            }
        }
        // Unresolved candidates have not reached their requested quality. Leave them
        // pending rather than generating an intermediate-resolution mesh.
        boolean budgetLimited=!candidates.isEmpty();
        var deferred=new LinkedHashSet<TileKey>();
        for(var candidate:candidates) { deferred.add(candidate.key()); leaves.remove(candidate.key()); }
        var actual=new LinkedHashSet<TileKey>();
        for(var region:leaves) {
            int sizeLevel=Integer.numberOfTrailingZeros(region.sizeSpacing());
            int lod=Math.min(18,Math.min(sizeLevel+1,allowedLod(region,method,samplePixels)));
            actual.add(new TileKey(region.x(),region.z(),1<<lod,region.sizeSpacing()));
        }
        leaves=new LinkedHashSet<>(coalesceFarLods(actual));
        var ordered=new java.util.ArrayList<>(leaves);
        ordered.sort(Comparator.comparingDouble((TileKey key) -> distance.distance(key))
            .thenComparingInt(TileKey::spacing).thenComparingInt(TileKey::x).thenComparingInt(TileKey::z));
        var refinements=new java.util.HashMap<TileKey,TileKey>();
        if(!budgetLimited&&!history.isEmpty()&&upperTolerance>0)for(var tile:leaves){
            int held=Integer.numberOfTrailingZeros(tile.spacing()),raw=select(tile,method.allowed(tile,samplePixels));
            // Only an actual hysteresis hold qualifies; budget-deferred and normally coarse tiles do not.
            if(raw<held&&allowedLod(tile,method,samplePixels)>=held&&held>0)
                refinements.put(tile,new TileKey(tile.x(),tile.z(),tile.spacing()/2,tile.sizeSpacing()));
        }
        return new Plan(leaves,deferred,ordered,budgetLimited,refinements);
    }
    public static Set<TileKey> coalesceFarLods(Set<TileKey> input) {
        var near=new java.util.HashSet<TileKey>();var far=new java.util.HashSet<TileKey>();
        for(var key:input)(key.spacing()<16?near:far).add(key);
        near.addAll(coalesceSameLod(far,64));return Set.copyOf(near);
    }
    /** Merge complete sibling quads without changing their sample spacing or covered area. */
    public static Set<TileKey> coalesceSameLod(Set<TileKey> input,int maxSamplesPerSide) {
        var result=new java.util.HashSet<>(input);
        boolean changed;
        do {
            changed=false;
            var ordered=new java.util.ArrayList<>(result);
            ordered.sort(Comparator.comparingInt(TileKey::sizeSpacing).thenComparingInt(TileKey::spacing).thenComparingInt(TileKey::x).thenComparingInt(TileKey::z));
            for(var tile:ordered) {
                if(Thread.currentThread().isInterrupted())throw new java.util.concurrent.CancellationException();
                if(tile.sizeSpacing()>=262144 || (long)tile.blocks()*2/tile.spacing()>maxSamplesPerSide)continue;
                int px=Math.floorDiv(tile.x(),2),pz=Math.floorDiv(tile.z(),2);
                var siblings=new TileKey[4];boolean complete=true;
                for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++) {
                    var sibling=new TileKey(px*2+dx,pz*2+dz,tile.spacing(),tile.sizeSpacing());siblings[dz*2+dx]=sibling;
                    if(!result.contains(sibling))complete=false;
                }
                if(!complete)continue;
                for(var sibling:siblings)result.remove(sibling);
                result.add(new TileKey(px,pz,tile.spacing(),tile.sizeSpacing()*2));changed=true;
            }
        } while(changed);
        return Set.copyOf(result);
    }
    private void offer(PriorityQueue<Candidate> queue,TileKey key,DistanceLod distance,LodMethod method,double pixels) {
        if(key.sizeSpacing()<=1) return;
        if(allowedLod(key,method,pixels)<Integer.numberOfTrailingZeros(key.sizeSpacing())) queue.add(new Candidate(key,distance.distance(key)));
    }
    private int allowedLod(TileKey key,LodMethod method,double pixels) {
        double allowed=method.allowed(key,pixels);
        int selected=select(key,allowed);
        if(history.isEmpty())return selected;
        Integer previous=null;
        for(var region=new TileKey(key.x(),key.z(),key.sizeSpacing());;region=new TileKey(Math.floorDiv(region.x(),2),Math.floorDiv(region.z(),2),region.sizeSpacing()*2)) {
            previous=history.get(region);if(previous!=null || region.sizeSpacing()==262144)break;
        }
        if(previous==null)return selected;
        return selected<previous?Math.min(previous,select(key,allowed*(1+upperTolerance/100.0))):selected>previous?Math.max(previous,select(key,allowed*(1-lowerTolerance/100.0))):selected;
    }
    private int select(TileKey key,double allowed) { return scatter!=null?LodScatter.selectLod(scatter,key,allowed):level(allowed*LodScatter.multiplier(seed,key)); }


    private static double axis(double p,double min,double max) { return Math.max(0,Math.max(min-p,p-max)); }
    public static boolean intersects(TileKey key,double x,double z,double radius) {
        double dx=axis(x,key.originX(),(double)key.originX()+key.blocks());
        double dz=axis(z,key.originZ(),(double)key.originZ()+key.blocks());
        return dx*dx+dz*dz<=radius*radius;
    }
}
