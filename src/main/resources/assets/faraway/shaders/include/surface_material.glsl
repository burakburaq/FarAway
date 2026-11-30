#include <faraway:material_sampling.glsl>
#include <faraway:face_shading.glsl>
bool farawayLeafMaterial(int material){return material==7||(material>=20&&material<=27);}
vec4 farawayMaterialColor(int material,vec3 tint,vec3 position,ivec2 originChunks,uint face,vec3 dx,vec3 dy,bool forceOpaque){
    if(material==80)return vec4(1.0,0.0,1.0,1.0);
    if(material<0||material>=254)return vec4(tint,1.0);
    uint axis=face/2u;
    vec2 uv=axis==1u?position.xz:axis==0u?position.zy:position.xy;
    vec2 gradX=axis==1u?dx.xz:axis==0u?dx.zy:dx.xy;
    vec2 gradY=axis==1u?dy.xz:axis==0u?dy.zy:dy.xy;
    ivec3 block=ivec3(floor(position));
    block[int(axis)]=(face&1u)!=0u?int(ceil(position[int(axis)]-0.0001))-1:int(floor(position[int(axis)]+0.0001));
    block.xz+=originChunks*16;
    vec4 texel=farawayMaterialSample(Sampler0,material,uv,gradX,gradY,block,face,TextureMat[0].x>0.5);
    float alpha=forceOpaque||(TextureMat[2].w>0.5&&farawayLeafMaterial(material))?1.0:texel.a;
    return vec4(texel.rgb*tint,alpha);
}
vec4 farawayFinishSurface(vec3 base,vec2 cameraDelta,int material){
    ivec2 light=TextureMat[0].z>0.5?ivec2(4,0):ivec2(0,15);
    if(TextureMat[0].z>0.5&&(material==81||material==82))light=ivec2(15,0);
    vec3 lit=base*texelFetch(Sampler2,light,0).rgb*ColorModulator.rgb;
    float radius=TextureMat[2].x,fog=radius>0.0?smoothstep(radius*0.8,radius,length(cameraDelta)):0.0;
    return vec4(mix(lit,TextureMat[1].rgb,fog),1.0);
}
