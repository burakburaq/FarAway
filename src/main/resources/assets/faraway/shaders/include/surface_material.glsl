#include <faraway:material_sampling.glsl>
#include <faraway:face_shading.glsl>
#include <faraway:terrain_fog.glsl>
bool farawayLeafMaterial(int material){return material==7||(material>=20&&material<=27);}
vec4 farawayMaterialColor(int material,vec3 tint,vec3 position,ivec2 originChunks,uint face,vec3 dx,vec3 dy,bool forceOpaque){
    if(material==80)return vec4(1.0,0.0,1.0,1.0);
    if(material<0||material>=farawayMaterialCount())return vec4(tint,1.0);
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
int farawayWaterSkyLight(float depth){
    return 15-int(ceil(clamp(depth-0.0001,0.0,15.0)));
}
vec3 farawayLightSurface(vec3 base,int material,int sky){
    ivec2 light=TextureMat[0].z>0.5?ivec2(4,0):ivec2(0,sky);
    if(TextureMat[0].z>0.5&&(material==81||material==82))light=ivec2(15,0);
    return base*texelFetch(Sampler2,light,0).rgb*ColorModulator.rgb;
}
vec4 farawayFinishSurface(vec3 base,vec2 cameraDelta,float deltaY,int material,int sky){
    return vec4(farawayApplyFog(farawayLightSurface(base,material,sky),cameraDelta,deltaY),1.0);
}
vec4 farawayFinishSurface(vec3 base,vec2 cameraDelta,float deltaY,int material){
    return farawayFinishSurface(base,cameraDelta,deltaY,material,15);
}
vec3 farawayCompositePlaneWater(vec4 water,uint bed){
    vec3 color=vec3(float((bed>>16u)&255u),float((bed>>8u)&255u),float(bed&255u))/255.0;
    return mix(farawayLightSurface(color,-1,farawayWaterSkyLight(float(bed>>24u))),
        farawayLightSurface(water.rgb,-1,15),water.a);
}
