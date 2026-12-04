package dev.faraway.k7q4m9.world;

import java.lang.reflect.*;
import java.util.*;
import net.minecraft.world.level.levelgen.densityfunction.*;

/** Compiles a seeded Minecraft sampler; unrecognised nodes are deliberately rejected. */
final class WorldgenProgram {
    final String source;
    final String key;
    final int[] permutations;
    final int nodes;
    final int noiseCount;
    static final class Stage {
        final int parent,x,y;String root;
        Stage(int parent,int x,int y){this.parent=parent;this.x=x;this.y=y;}
    }
    final ArrayList<Stage> stages=new ArrayList<>();
    private int domain=-1;
    private final Map<Integer,IdentityHashMap<Object,String>> domains=new HashMap<>();
    private final IdentityHashMap<Object,Integer> noises=new IdentityHashMap<>();
    private record NoiseKey(Object noise,double xs,double ys,float amplitude,boolean volume) {}
    private final Map<NoiseKey,Integer> noiseFunctions=new HashMap<>();
    private final Map<Float,String> constants=new HashMap<>();
    private final ArrayList<Integer> table=new ArrayList<>();
    private final StringBuilder code=new StringBuilder();
    private final SamplerContext context;
    private int serial;
    private final boolean surfaceKernel;

    WorldgenProgram(DensitySampler.Bound bound) {
        this(bound,false);
    }
    WorldgenProgram(DensitySampler.Bound bound,boolean surfaceKernel) {
        this.surfaceKernel=surfaceKernel;
        if(net.minecraft.SharedConstants.DEBUG_ENABLE_FARLANDS)throw new UnsupportedOperationException("Farlands debug noise requires CPU");
        context=bound.context();
        String root=node(bound.sampler());
        nodes=serial;noiseCount=noises.size();
        if(nodes>2048 || code.length()>512_000)throw new UnsupportedOperationException("Density graph exceeds GPU compilation budget: nodes="+nodes+", bytes="+code.length());
        permutations=table.stream().mapToInt(Integer::intValue).toArray();
        try(var input=WorldgenProgram.class.getResourceAsStream("/assets/faraway/shaders/worldgen.comp")) {
            if(input==null)throw new IllegalStateException("Missing worldgen shader");
            var bodies=bodies();StringBuilder kernels=new StringBuilder();
            for(int stage=0;stage<stages.size();stage++)kernels.append(ssa("stage"+stage,stages.get(stage).root,bodies));
            kernels.append(ssa("root",root,bodies));
            StringBuilder main=new StringBuilder("\nvoid main(){uint i=gl_GlobalInvocationID.x;ivec3 size=Pass>=0?LatticeSize[Pass]:Size;uint count=uint(size.x*size.y*size.z);if(i>=count)return;int y=int(i)%size.y;int x=(int(i)/size.y)%size.x;int z=int(i)/(size.x*size.y);ivec3 p;\n");
            for(int stage=0;stage<stages.size();stage++)main.append("if(Pass==").append(stage).append("){p=LatticeOrigin[Pass]+ivec3(x,y,z)*Cell[Pass];Lattice[LatticeOffset[Pass]+int(i)]=").append("stage").append(stage).append("(p);return;}\n");
            main.append("Output[i]=").append("root").append("(Origin+ivec3(x,y,z)*Step);}");
            String library=new String(input.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            if(surfaceKernel){
                if(!stages.isEmpty())throw new UnsupportedOperationException("Interpolated surface envelope");
                library=library.replace("#version 430 core","#version 450\n#define SURFACE_VULKAN");
                source=library+kernels+"""
                    void main(){
                        uint i=gl_GlobalInvocationID.x;
                        if(i>=uint(columns.length()) || i>=uint(bounds.z))return;
                        ivec2 xz=columns[i];
                        int lo=bounds.x,hi=bounds.y;
                        while(hi-lo>1){
                            int mid=lo+(hi-lo)/2;
                            if(root(ivec3(xz.x,mid,xz.y))>0.0)lo=mid;else hi=mid;
                        }
                        heights[i]=hi;
                    }
                    """;
            }else source=library+kernels+main;

        }catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        try{var digest=java.security.MessageDigest.getInstance("SHA-256");digest.update(source.getBytes(java.nio.charset.StandardCharsets.UTF_8));var bytes=java.nio.ByteBuffer.allocate(permutations.length*4);bytes.asIntBuffer().put(permutations);digest.update(bytes.array());key=java.util.HexFormat.of().formatHex(digest.digest());}catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }

    /** Emit shared subexpressions once per coordinate domain, avoiding driver inlining explosions. */
    private Map<String,String> bodies(){
        var result=new HashMap<String,String>();String all=code.toString();
        var pattern=java.util.regex.Pattern.compile("precise float ([ns][0-9]+)\\(ivec3 p\\)\\{");var matcher=pattern.matcher(all);
        while(matcher.find()){int begin=matcher.end(),end=begin,depth=1;while(depth>0&&end<all.length()){char c=all.charAt(end++);if(c=='{')depth++;if(c=='}')depth--;}result.put(matcher.group(1),all.substring(begin,end-1));}
        return result;
    }
    private static String ssa(String name,String root,Map<String,String> bodies){
        var output=new StringBuilder();var values=new LinkedHashMap<String,String>();var coordinates=new HashMap<String,String>();
        String result=inline(root,"p",bodies,values,coordinates,output);
        return "precise float "+name+"(ivec3 p){"+output+"return "+result+";}\n";
    }
    private static String inline(String function,String point,Map<String,String> bodies,Map<String,String> values,Map<String,String> coordinates,StringBuilder output){
        String key=function+"@"+point,existing=values.get(key);if(existing!=null)return existing;
        String body=bodies.get(function);if(body==null)throw new UnsupportedOperationException("Uncompiled density subexpression "+function);
        String variable="value"+values.size();values.put(key,variable);
        var slice=java.util.regex.Pattern.compile("^p\\.([xyz])=(-?[0-9]+);").matcher(body);
        if(slice.find()){
            String coordinateKey=point+"."+slice.group(1)+"="+slice.group(2),copy=coordinates.get(coordinateKey);
            if(copy==null){copy="position"+coordinates.size();coordinates.put(coordinateKey,copy);output.append("ivec3 ").append(copy).append('=').append(point).append(';').append(copy).append('.').append(slice.group(1)).append('=').append(slice.group(2)).append(';');}
            point=copy;body=body.substring(slice.end());
        }
        var calls=java.util.regex.Pattern.compile("\\b([ns][0-9]+)\\(p\\)").matcher(body);var rewritten=new StringBuilder();
        while(calls.find()){String child=inline(calls.group(1),point,bodies,values,coordinates,output);calls.appendReplacement(rewritten,java.util.regex.Matcher.quoteReplacement(child));}calls.appendTail(rewritten);
        body=rewritten.toString().replaceAll("\\bp\\b",java.util.regex.Matcher.quoteReplacement(point));
        var returns=java.util.regex.Pattern.compile("\\breturn\\s+([^;]+);").matcher(body);rewritten=new StringBuilder();
        while(returns.find())returns.appendReplacement(rewritten,java.util.regex.Matcher.quoteReplacement("{"+variable+"="+returns.group(1)+";break;}"));returns.appendTail(rewritten);
        output.append("precise float ").append(variable).append(";do{").append(rewritten).append("}while(false);\n");
        return variable;
    }

    private String node(Object value) {
        if(!(value instanceof DensitySampler))throw unsupported(value);
        var functions=domains.computeIfAbsent(domain,unused->new IdentityHashMap<>());
        String existing=functions.get(value);if(existing!=null)return existing;
        String type=value.getClass().getName();
        String base="net.minecraft.world.level.levelgen.densityfunction.";
        if(!type.startsWith(base))throw unsupported(value);
        String name="n"+serial++;functions.put(value,name);
        if(serial>2048)throw unsupported(value);
        String body;
        if(type.equals(base+"CachingDensitySampler"))body="return "+call(get(value,"input"))+";";
        else if(type.equals(base+"ContextBoundSampler")) {
            @SuppressWarnings({"rawtypes","unchecked"}) DensitySampler resolved=context.getFieldOrDefault((net.minecraft.util.context.ContextKey)get(value,"key"),(DensitySampler)get(value,"fallbackSampler"));
            body="return "+call(resolved)+";";
        } else if(type.endsWith("ConstantFunction$Sampler"))body="return "+f(get(value,"value"))+";";
        else if(type.contains("BinaryFunction$"))body=binary(value,type.substring(type.lastIndexOf('$')+1));
        else if(type.contains("UnaryFunction$"))body=unary(value,type.substring(type.lastIndexOf('$')+1));
        else if(type.endsWith("ClampFunction$Sampler"))body="return clamp("+call(get(value,"input"))+","+f(get(value,"min"))+","+f(get(value,"max"))+");";
        else if(type.contains("GradientFunction$"))body=gradient(value,type);
        else if(type.contains("SliceFunction$")) {
            String axis=type.endsWith("XSampler")?"x":type.endsWith("YSampler")?"y":type.endsWith("ZSampler")?"z":null;
            if(axis==null)throw unsupported(value);
            body="p."+axis+"="+get(value,axis)+";return "+call(get(value,"input"))+";";
        } else if(type.contains("RangeChoiceFunction$")) {
            body="precise float a="+call(get(value,"input"))+";return a>="+f(get(value,"minInclusive"))+"&&a<"+f(get(value,"maxExclusive"))+"?"+call(get(value,"whenInRange"))+":"+call(get(value,"whenOutOfRange"))+";";
        } else if(type.contains("LerpFunction$")) {
            body="precise float a="+call(get(value,"alpha"))+";precise float b="+call(get(value,"first"))+";precise float c="+call(get(value,"second"))+";return a==0.0?b:a==1.0?c:jl(a,b,c);";
        } else if(type.endsWith("BlendDensityFunction$Sampler")) {
            var blender=context.getField(net.minecraft.world.level.levelgen.blending.Blender.CONTEXT_KEY);
            if(blender!=null&&!blender.isEmpty())throw unsupported(value);
            body="return "+call(get(value,"input"))+";";
        } else if(type.endsWith("InterpolatedFunction$Sampler"))body=interpolate(value);
        else if(type.endsWith("NoiseFunction$Sampler"))body=noise(value,false);
        else if(type.endsWith("NoiseFunction$ShiftedXzSampler") || type.endsWith("NoiseFunction$ShiftedXyzSampler"))body=noise(value,true);
        else if(type.endsWith("ShiftNoiseFunction$ShiftB$1")) {
            Object noise=get(value,"val$noise");
            body=noiseBody(noise,"NOISE_POINT(p.z,p.x,0)",.25,.25,4f,true);
        } else if(type.endsWith("SplineFunction$Sampler"))body="return "+splineSampler(get(value,"sampler"))+"(p);";
        else if(type.contains("IntervalSelectFunction$"))body=interval(value,type);
        else throw unsupported(value);
        code.append("precise float ").append(name).append("(ivec3 p){").append(body).append("}\n");
        return name;
    }

    private String call(Object value){return value instanceof Number?f(value):node(value)+"(p)";}
    private String binary(Object v,String t) {
        String a=call(get(v,"left")),b=call(get(v,"right"));
        String expression=switch(t.replace("Const","")) {
            case "AddSampler" -> "a+b";case "SubSampler" -> "a-b";case "MulSampler" -> "a*b";case "DivSampler" -> "jd(a,b)";
            case "MinSampler" -> "min(a,b)";case "MaxSampler" -> "max(a,b)";default -> throw unsupported(v);
        };
        return "precise float a="+a+";precise float b="+b+";return "+expression+";";
    }
    private String unary(Object v,String t) {
        String expression=switch(t){
            case "AbsSampler" -> "abs(a)";case "SquareSampler" -> "a*a";case "CubeSampler" -> "(a*a)*a";
            case "NegateSampler" -> "-a";case "ReciprocalSampler" -> "jd(1.0,a)";
            case "LeakyReLUSampler" -> "a>0.0?a:a*"+f(get(v,"negativeFactor"));
            case "SqueezeSampler" -> "a*0.5-jd((a*a)*a,24.0)";
            // Transcendental implementations vary by driver; keep them on the CPU.
            default -> throw unsupported(v);
        };
        return "precise float a="+call(get(v,"input"))+";"+(t.equals("SqueezeSampler")?"a=clamp(a,-1.0,1.0);":"")+"return "+expression+";";
    }
    private String gradient(Object v,String type) {
        String a=get(v,"axis").toString().toLowerCase(Locale.ROOT);
        if(type.endsWith("ClampedSampler"))return "return "+f(get(v,"fromValue"))+"+float(clamp(p."+a+","+get(v,"minCoordinate")+","+get(v,"maxCoordinate")+")-"+"("+get(v,"fromCoordinate")+"))*"+f(get(v,"coordinateFactor"))+";";
        if(type.endsWith("RepeatSampler"))return "return "+f(get(v,"fromValue"))+"+float(fmod(p."+a+"-"+"("+get(v,"fromCoordinate")+"),"+get(v,"coordinateRange")+"))*"+f(get(v,"coordinateFactor"))+";";
        throw unsupported(v);
    }
    private String interval(Object v,String type) {
        StringBuilder b=new StringBuilder("precise float a="+call(get(v,"input"))+";");
        if(type.endsWith("SingleThresholdSampler"))return b+"return a<"+f(get(v,"threshold"))+"?"+call(get(v,"ifBelow"))+":"+call(get(v,"ifAbove"))+";";
        float[] thresholds=(float[])get(v,"thresholds");Object[] samplers=(Object[])get(v,"samplers");
        for(int i=0;i<thresholds.length;i++)b.append("if(a<").append(f(thresholds[i])).append(")return ").append(call(samplers[i])).append(';');
        return b+"return "+call(samplers[samplers.length-1])+";";
    }
    private String interpolate(Object v) {
        int x=((Number)get(v,"cellSizeXz")).intValue(),y=((Number)get(v,"cellSizeY")).intValue();
        if(stages.size()>=16)throw new UnsupportedOperationException("Density interpolation stage budget exceeded");
        int id=stages.size(),parent=domain;var stage=new Stage(parent,x,y);stages.add(stage);
        domain=id;stage.root=node(get(v,"input"));domain=parent;
        String c="Cell["+id+"]",origin="LatticeOrigin["+id+"]";
        String invX=f(get(v,"cellSizeXzInv")),invY=f(get(v,"cellSizeYInv"));
        StringBuilder b=new StringBuilder("ivec3 r=ivec3(fmod(p.x,"+c+".x),fmod(p.y,"+c+".y),fmod(p.z,"+c+".z));ivec3 q=p-r;ivec3 k=(q-"+origin+")/"+c+";");
        b.append("if(DirectGrid[").append(id).append("]!=0)return lattice(").append(id).append(",k);");
        for(int z=0;z<2;z++)for(int yy=0;yy<2;yy++)for(int xx=0;xx<2;xx++)b.append("precise float v").append(xx).append(yy).append(z).append("=lattice(").append(id).append(",k+ivec3(").append(xx).append(',').append(yy).append(',').append(z).append("));");
        b.append("precise float az=float(r.z)*").append(invX).append(";precise float ax=float(r.x)*").append(invX).append(';');
        b.append("precise float lo=jl(ax,jl(az,v000,v001),jl(az,v100,v101));precise float hi=jl(ax,jl(az,v010,v011),jl(az,v110,v111));precise float dy=(hi-lo)*").append(invY).append(";int start=max(0,ParentOrigin[").append(id).append("].y-q.y);precise float a=lo+dy*float(start);for(int i=start;i<r.y;i++)a+=dy;return a;");
        return b.toString();
    }

    private String noise(Object v,boolean shifted) {
        Object noise=get(v,"noise");double xs=((Number)get(v,"xzScale")).doubleValue(),ys=((Number)get(v,"yScale")).doubleValue();
        if(!shifted)return noiseBody(noise,"NOISE_POINT(p)",xs,ys,1f,true);
        String shifts="NOISE_POINT("+call(get(v,"shiftX"))+","+(has(v,"shiftY")?call(get(v,"shiftY")):"0.0")+","+call(get(v,"shiftZ"))+")";
        return noiseBody(noise,"(NOISE_POINT(p)*NOISE_POINT("+d(xs)+","+d(ys)+","+d(xs)+")+"+shifts+")",1,1,1f,false);
    }
    private String noiseBody(Object noise,String point,double xs,double ys,float amplitude,boolean volume) {
        var key=new NoiseKey(noise,xs,ys,amplitude,volume);Integer header=noiseFunctions.get(key);
        if(header==null){var layers=new ArrayList<int[]>();addNoise(layers,noise,xs,ys,amplitude,volume,false);header=table.size();table.add(layers.size());for(int[] layer:layers)for(int item:layer)table.add(item);noiseFunctions.put(key,header);}
        return "return stackNoise("+header+","+point+");";
    }
    private long noiseBits(double value){return surfaceKernel?Float.floatToRawIntBits((float)value):Double.doubleToRawLongBits(value);}
    private int[] layer(int base,double x,double y,float amplitude,boolean volume){long xb=noiseBits(x),yb=noiseBits(y);return new int[]{base,(int)xb,(int)(xb>>>32),(int)yb,(int)(yb>>>32),Float.floatToRawIntBits(amplitude),volume?1:0};}
    private void addNoise(List<int[]> result,Object noise,double xs,double ys,float amp,boolean volume,boolean nested) {
        String type=noise.getClass().getName();
        if(type.startsWith("net.minecraft.world.level.levelgen.synth.NoiseStack")) {
            if(nested)throw unsupported(noise);
            for(Object layer:(Object[])get(noise,"layers")) {
                double freq=((Number)get(layer,"frequency")).doubleValue();float a=((Number)get(layer,"amplitude")).floatValue();
                addNoise(result,get(layer,"noise"),xs*freq,ys*freq,amp*a,volume,true);
            }
        } else if(type.equals("net.minecraft.world.level.levelgen.synth.PerlinNoise")||type.equals("net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise")) {
            Integer id=noises.get(noise);
            if(id==null){
                id=table.size();noises.put(noise,id);for(byte p:(byte[])get(noise,"perms"))table.add(p&255);
                for(String axis:new String[]{"offsetX","offsetY","offsetZ"})putDouble(((Number)get(noise,axis)).doubleValue());
                boolean smeared=type.endsWith("SmearedPerlinNoise");putDouble(smeared?((Number)get(noise,"fudgeYScale")).doubleValue():0);table.add(smeared?1:0);
            }
            result.add(layer(id,xs,ys,amp,volume));
        } else throw unsupported(noise);
    }
    private void putDouble(double value){long bits=noiseBits(value);table.add((int)bits);table.add((int)(bits>>>32));}
    private String splineSampler(Object sampler) {
        for(Class<?> c=sampler.getClass();c!=null;c=c.getSuperclass())for(Field field:c.getDeclaredFields()) {
            if(Modifier.isStatic(field.getModifiers()))continue;
            try {field.setAccessible(true);Object value=field.get(sampler);if(value instanceof net.minecraft.util.CubicSpline<?>)return spline(value);}catch(ReflectiveOperationException e){throw new UnsupportedOperationException(e);}
        }
        // A compiled constant spline has no multipoint capture.
        try {Object range=get(sampler,"range");Object min=get(range,"min"),max=get(range,"max");if(min.equals(max))return constantSpline(((Number)min).floatValue());}catch(UnsupportedOperationException ignored){}
        throw unsupported(sampler);
    }
    private String constantSpline(float value){String name=constants.get(value);if(name==null){name="s"+serial++;constants.put(value,name);code.append("precise float ").append(name).append("(ivec3 p){return ").append(f(value)).append(";}\n");}return name;}
    private String spline(Object spline) {
        if(spline instanceof net.minecraft.util.CubicSpline.Constant<?> c)return constantSpline(c.value());
        if(!(spline instanceof net.minecraft.util.CubicSpline.Multipoint<?>))throw unsupported(spline);
        Object coord=get(spline,"coordinate");String input=node(get(coord,"sampler"));
        float[] locations=(float[])get(spline,"locations"),derivatives=(float[])get(spline,"derivatives");
        List<?> values=(List<?>)get(spline,"values");String[] children=new String[values.size()];
        for(int i=0;i<children.length;i++)children[i]=spline(values.get(i));
        String name="s"+serial++;StringBuilder b=new StringBuilder("precise float a="+input+"(p);");
        b.append("if(a<").append(f(locations[0])).append(")return ").append(extend(children[0],locations[0],derivatives[0])).append(';');
        for(int i=0;i<locations.length-1;i++) {
            b.append("if(a<").append(f(locations[i+1])).append("){precise float dx=").append(f(locations[i+1]-locations[i])).append(";precise float t=jd(a-").append(f(locations[i])).append(",dx);precise float y1=").append(children[i]).append("(p);precise float y2=").append(children[i+1]).append("(p);precise float b=").append(f(derivatives[i])).append("*dx-(y2-y1);precise float c=-").append(f(derivatives[i+1])).append("*dx+(y2-y1);return jl(t,y1,y2)+t*(1.0-t)*jl(t,b,c);}");
        }
        int last=children.length-1;b.append("return ").append(extend(children[last],locations[last],derivatives[last])).append(';');
        code.append("precise float ").append(name).append("(ivec3 p){").append(b).append("}\n");return name;
    }
    private static String extend(String child,float loc,float derivative){return child+"(p)"+(derivative==0?"":"+"+f(derivative)+"*(a-"+f(loc)+")");}
    static Object get(Object v,String name) {
        for(Class<?> c=v.getClass();c!=null;c=c.getSuperclass())try{Field field=c.getDeclaredField(name);field.setAccessible(true);return field.get(v);}catch(NoSuchFieldException ignored){}catch(ReflectiveOperationException e){throw new UnsupportedOperationException(e);}
        throw new UnsupportedOperationException("Missing sampler field "+v.getClass().getName()+"."+name);
    }
    private static boolean has(Object v,String name){try{get(v,name);return true;}catch(UnsupportedOperationException e){return false;}}
    private static UnsupportedOperationException unsupported(Object v){return new UnsupportedOperationException("Unsupported worldgen node: "+v.getClass().getName());}
    private static String f(Object v){return "uintBitsToFloat("+Integer.toUnsignedString(Float.floatToRawIntBits(((Number)v).floatValue()))+"u)";}
    private String d(double v){if(surfaceKernel)return f(v);long bits=Double.doubleToRawLongBits(v);return "packDouble2x32(uvec2("+Long.toUnsignedString(bits&0xffffffffL)+"u,"+Long.toUnsignedString(bits>>>32)+"u))";}
}
