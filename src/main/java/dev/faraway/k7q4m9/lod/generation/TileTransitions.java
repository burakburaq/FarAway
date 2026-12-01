package dev.faraway.k7q4m9.lod.generation;

import dev.faraway.k7q4m9.lod.tiles.TileKey;
import java.util.*;

/** GPU-ready source ownership over a dyadic tile grid. No terrain/mesh regeneration. */
public final class TileTransitions {
    private TileTransitions(){}
    /** Half-open rectangle in the original source tile's local block coordinates. */
    public record Clip(int minX,int minZ,int maxX,int maxZ){
        public Clip {if(minX<0||minZ<0||maxX<=minX||maxZ<=minZ)throw new IllegalArgumentException("Empty tile clip");}
        public static Clip full(TileKey key){return new Clip(0,0,key.blocks(),key.blocks());}
    }
    public record Drawable(TileKey key,List<Clip> clips,long samples){
        public Drawable(TileKey key,List<Clip> clips){this(key,clips,countSamples(key,clips));}
        public Drawable {clips=List.copyOf(clips);if(clips.isEmpty())throw new IllegalArgumentException("Empty drawable");for(var c:clips)if(c.maxX()>key.blocks()||c.maxZ()>key.blocks())throw new IllegalArgumentException("Clip outside source tile");}
        public static Drawable full(TileKey key){return new Drawable(key,List.of(Clip.full(key)));}
        private static long countSamples(TileKey key,List<Clip> clips){
            int side=key.blocks()/key.spacing();if(clips.size()==1&&clips.getFirst().equals(Clip.full(key)))return (long)side*side;var used=new BitSet(side*side);int step=key.spacing();
            for(var c:clips)for(int z=c.minZ()/step;z<(c.maxZ()+step-1)/step;z++)used.set(z*side+c.minX()/step,z*side+(c.maxX()+step-1)/step);
            return used.cardinality();
        }
    }
    private static final class Node {
        final int x,z,size;Node[] children;boolean needed,exact;TileKey ready,background,fallback,bridge,selected;boolean split;
        Node(int x,int z,int size){this.x=x;this.z=z;this.size=size;}
        Node child(int i){if(children==null)children=new Node[4];if(children[i]==null)children[i]=new Node(x*2+(i&1),z*2+(i>>1),size/2);return children[i];}
    }
    private static Node insert(Map<Long,Node> roots,TileKey key,boolean needed){
        int level=Integer.numberOfTrailingZeros(key.sizeSpacing()),shift=18-level,rx=key.x()>>shift,rz=key.z()>>shift;
        long root=((long)rx<<32)|(rz&0xffffffffL);var n=roots.computeIfAbsent(root,k->new Node(rx,rz,1<<18));
        n.needed|=needed;
        for(int l=18;l>level;l--){int bit=l-1-level,i=((key.x()>>bit)&1)|(((key.z()>>bit)&1)<<1);n=n.child(i);n.needed|=needed;}
        return n;
    }
    public static List<Drawable> resolve(Set<TileKey> previous,Set<TileKey> target,Set<TileKey> resident,Set<TileKey> deferred){
        var roots=new LinkedHashMap<Long,Node>();
        for(var key:target){var n=insert(roots,key,true);n.exact=true;if(resident.contains(key))n.ready=key;}
        for(var key:deferred)insert(roots,key,true).exact=true;
        for(var key:previous)if(resident.contains(key)){var n=insert(roots,key,false);if(n.fallback==null||key.spacing()<n.fallback.spacing())n.fallback=key;}
        var result=new LinkedHashMap<TileKey,List<Clip>>();
        for(var node:roots.values()){select(node,null,false);emit(node,result);}
        var drawables=new ArrayList<Drawable>();
        for(var entry:result.entrySet())drawables.add(new Drawable(entry.getKey(),merge(entry.getValue())));
        return List.copyOf(drawables);
    }
    public static List<Drawable> resolveDual(Set<TileKey> previous,Set<TileKey> view,Set<TileKey> background,Set<TileKey> resident,Set<TileKey> deferred){
        return resolveDual(previous,view,background,resident,deferred,Set.of());
    }
    public static List<Drawable> resolveDual(Set<TileKey> previous,Set<TileKey> view,Set<TileKey> background,Set<TileKey> resident,Set<TileKey> deferred,Set<TileKey> bridges){
        var roots=new LinkedHashMap<Long,Node>();
        for(var key:background){var n=insert(roots,key,true);n.exact=true;if(resident.contains(key))n.background=key;}
        for(var key:view){var n=insert(roots,key,true);n.exact=true;if(resident.contains(key))n.ready=key;}
        for(var key:deferred)insert(roots,key,true).exact=true;
        for(var key:previous)if(resident.contains(key)){var n=insert(roots,key,false);if(n.fallback==null||key.spacing()<n.fallback.spacing())n.fallback=key;}
        for(var key:bridges)if(resident.contains(key)){var n=insert(roots,key,true);n.bridge=key;n.exact=true;}
        var result=new LinkedHashMap<TileKey,List<Clip>>();
        for(var n:roots.values()){selectDual(n,null,false);emit(n,result);}
        var output=new ArrayList<Drawable>();for(var e:result.entrySet())output.add(new Drawable(e.getKey(),merge(e.getValue())));return List.copyOf(output);
    }
    private static void selectDual(Node n,TileKey inherited,boolean whole){
        if(!whole&&!n.needed)return;
        if(n.ready!=null){n.selected=n.ready;return;}
        boolean needed=whole||n.exact;
        var fallback=finer(n.fallback,inherited);
        var source=n.bridge!=null?finer(n.bridge,fallback):n.background!=null?n.background:fallback;
        if(n.children==null){if(needed)n.selected=source;return;}
        for(int i=0;i<4;i++)if(n.children[i]!=null||needed)selectDual(n.child(i),source,needed);
        TileKey first=n.children[0]==null?null:n.children[0].selected;boolean uniform=true;
        for(var child:n.children)if(child!=null&&(child.split||!Objects.equals(first,child.selected))){uniform=false;break;}else if(child==null&&first!=null){uniform=false;break;}
        if(uniform)n.selected=first;else n.split=true;
    }
    private static TileKey finer(TileKey a,TileKey b){return a==null?b:b==null||a.spacing()<=b.spacing()?a:b;}
    private static void select(Node n,TileKey inherited,boolean whole){
        if(!whole&&!n.needed)return;
        if(n.ready!=null){n.selected=n.ready;return;}
        boolean needed=whole||n.exact;
        var source=n.fallback!=null?n.fallback:inherited;
        if(n.children==null){if(needed)n.selected=source;return;}
        for(int i=0;i<4;i++)if(n.children[i]!=null||needed){var child=n.child(i);select(child,source,needed);}
        TileKey first=n.children[0]==null?null:n.children[0].selected;boolean uniform=true;
        for(var child:n.children)if(child!=null&&(child.split||!Objects.equals(first,child.selected))){uniform=false;break;}else if(child==null&&first!=null){uniform=false;break;}
        if(uniform)n.selected=first;else n.split=true;
    }
    private static void emit(Node n,Map<TileKey,List<Clip>> result){
        if(n.split){for(var child:n.children)if(child!=null)emit(child,result);return;}
        if(n.selected==null)return;var key=n.selected;int blocks=32*n.size,x=n.x*blocks-key.originX(),z=n.z*blocks-key.originZ();
        result.computeIfAbsent(key,k->new ArrayList<>()).add(new Clip(x,z,x+blocks,z+blocks));
    }
    private static List<Clip> merge(List<Clip> source){
        if(source.size()>32)return source;var list=new ArrayList<>(source);boolean changed;
        do{changed=false;outer:for(int i=0;i<list.size();i++)for(int j=i+1;j<list.size();j++){var a=list.get(i);var b=list.get(j);Clip c=null;
            if(a.minZ==b.minZ&&a.maxZ==b.maxZ&&(a.maxX==b.minX||b.maxX==a.minX))c=new Clip(Math.min(a.minX,b.minX),a.minZ,Math.max(a.maxX,b.maxX),a.maxZ);
            else if(a.minX==b.minX&&a.maxX==b.maxX&&(a.maxZ==b.minZ||b.maxZ==a.minZ))c=new Clip(a.minX,Math.min(a.minZ,b.minZ),a.maxX,Math.max(a.maxZ,b.maxZ));
            if(c!=null){list.set(i,c);list.remove(j);changed=true;break outer;}
        }}while(changed);return list;
    }
}
