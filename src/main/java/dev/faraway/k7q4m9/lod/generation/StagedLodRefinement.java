package dev.faraway.k7q4m9.lod.generation;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.util.*;

/** Scheduler-owned prerequisite chains. Each bridge covers one complete coarse sample cell. */
public final class StagedLodRefinement {
    public record Result(Map<TileKey,Set<TileKey>> owners,Set<TileKey> blocked,
                         Set<TileKey> bridges,Set<TileKey> required,int goals) {
        public static final Result EMPTY=new Result(Map.of(),Set.of(),Set.of(),Set.of(),0);
    }
    private static final class Chain {
        final List<TileKey> bridges;
        int ready;
        Chain(List<TileKey> bridges){this.bridges=bridges;}
    }
    private final Map<TileKey,Chain> chains=new HashMap<>();
    public void clear(){chains.clear();}

    public Result update(Set<TileKey> targets,List<TileTransitions.Drawable> previous,Set<TileKey> resident) {
        chains.keySet().retainAll(targets);
        var sources=new Sources(previous);
        for(var target:targets)if(!chains.containsKey(target)) {
            int step=sources.coarseStep(target);
            if(step>target.blocks()) {
                // A bridge may also touch a coarser neighbour. Expand to its cell first.
                for(;;){var footprint=cell(target,step,step);int expanded=sources.coarseStep(footprint);if(expanded<=step)break;step=expanded;}
                var bridges=chain(step,target);
                if(!bridges.isEmpty())chains.put(target,new Chain(bridges));
            }
        }
        // A bridge can also be a final target in the other plan. Its own prerequisites win.
        boolean changed;
        do {
            changed=false;
            for(var chain:chains.values())while(chain.ready<chain.bridges.size()) {
                var key=chain.bridges.get(chain.ready);var dependency=chains.get(key);
                if(!resident.contains(key)||dependency!=null&&dependency.ready<dependency.bridges.size())break;
                chain.ready++;changed=true;
            }
        }while(changed);
        var blocked=new HashSet<TileKey>();var bridges=new HashSet<TileKey>();var required=new HashSet<TileKey>();
        for(var e:chains.entrySet()) {
            var chain=e.getValue();if(chain.ready<chain.bridges.size())blocked.add(e.getKey());
            for(int i=0;i<chain.ready;i++)if(resident.contains(chain.bridges.get(i))) {
                var key=chain.bridges.get(i);bridges.add(key);
                // Keep prerequisites while the final mesh is still being prepared/uploaded.
                if(!resident.contains(e.getKey()))required.add(key);
            }
        }
        var owners=new HashMap<TileKey,Set<TileKey>>();
        for(var target:targets) {
            var next=frontier(target,new HashSet<>());
            owners.computeIfAbsent(next,k->new HashSet<>()).add(target);
            if(!next.equals(target))required.add(next);
        }
        var immutable=new HashMap<TileKey,Set<TileKey>>();owners.forEach((key,value)->immutable.put(key,Set.copyOf(value)));
        return new Result(Map.copyOf(immutable),Set.copyOf(blocked),Set.copyOf(bridges),Set.copyOf(required),chains.size());
    }
    private TileKey frontier(TileKey target,Set<TileKey> visiting) {
        if(!visiting.add(target))throw new IllegalStateException("Cyclic LOD prerequisite");
        var chain=chains.get(target);
        if(chain==null||chain.ready==chain.bridges.size())return target;
        var bridge=chain.bridges.get(chain.ready);
        return frontier(bridge,visiting);
    }
    /** Uses the target's real sample count, not a fixed interpretation of the SoT label. */
    public static List<TileKey> chain(int sourceStep,TileKey target) {
        if(sourceStep<1||sourceStep>262144||Integer.bitCount(sourceStep)!=1)throw new IllegalArgumentException("Invalid source spacing");
        int samples=Math.clamp(target.blocks()/target.spacing(),2,64);
        var result=new ArrayList<TileKey>();
        while(sourceStep>target.blocks()) {
            int next=Math.max(1,sourceStep/samples);
            if(next>=sourceStep)throw new IllegalStateException("LOD refinement made no progress");
            result.add(cell(target,sourceStep,next));sourceStep=next;
        }
        return List.copyOf(result);
    }
    private static TileKey cell(TileKey target,int blocks,int step) {
        if(blocks<TileKey.CELLS||blocks%TileKey.CELLS!=0)throw new IllegalArgumentException("Unrepresentable bridge footprint");
        return new TileKey(Math.floorDiv(target.originX(),blocks),Math.floorDiv(target.originZ(),blocks),step,blocks/TileKey.CELLS);
    }
    /** Coarser-than-footprint owners must lie on the footprint's dyadic ancestor path. */
    private static final class Sources {
        private final Map<TileKey,List<TileTransitions.Drawable>> regions=new HashMap<>();
        Sources(List<TileTransitions.Drawable> drawables) {
            for(var d:drawables){var k=d.key();regions.computeIfAbsent(new TileKey(k.x(),k.z(),k.sizeSpacing()),unused->new ArrayList<>()).add(d);}
        }
        int coarseStep(TileKey target) {
            int step=0;
            for(int size=target.sizeSpacing();;size*=2) {
                int blocks=TileKey.CELLS*size;
                var region=new TileKey(Math.floorDiv(target.originX(),blocks),Math.floorDiv(target.originZ(),blocks),size);
                var owners=regions.get(region);
                if(owners!=null)for(var owner:owners)if(owner.key().spacing()>target.blocks()&&owner.key().spacing()>step&&overlaps(owner,target))step=owner.key().spacing();
                if(size==262144)break;
            }
            return step;
        }
        private static boolean overlaps(TileTransitions.Drawable owner,TileKey target) {
            long x=target.originX(),z=target.originZ(),endX=x+target.blocks(),endZ=z+target.blocks();
            for(var clip:owner.clips()) {
                long a=(long)owner.key().originX()+clip.minX(),b=(long)owner.key().originZ()+clip.minZ();
                if(a<endX&&a+clip.maxX()-clip.minX()>x&&b<endZ&&b+clip.maxZ()-clip.minZ()>z)return true;
            }
            return false;
        }
    }
}
