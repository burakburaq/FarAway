#include <faraway:material_sampling.glsl>
#include <faraway:face_shading.glsl>
#include <faraway:terrain_fog.glsl>
bool farawayLeafMaterial(int material,uvec4 info){
    return material==7||(material>=20&&material<=27)||(info.w&(1u<<30u))!=0u;
}
vec3 farawayOverlayTint(uvec2 packedTint,uint layer,uint face){
    vec3 tint=vec3(1.0);
#ifdef FARAWAY_LAYER_TINTS
    if((packedTint.y&256u)!=0u){
        uint color=texelFetch(QuadColors,int(packedTint.x+((packedTint.y&512u)!=0u?4u:1u)+layer-1u)).x;
        tint=vec3(float(color&255u),float((color>>8u)&255u),float((color>>16u)&255u))/255.0;
    }
    tint=farawayShadeTint(tint,face,(packedTint.y>>3u)&3u);
#endif
    return tint;
}
vec4 farawayLayeredSurface(uvec4 info,vec3 tint,vec2 uv,vec2 gradX,vec2 gradY,uint face,bool opaqueBase,uvec2 packedTint){
    vec4 composited=vec4(0.0);
    for(uint i=0u;i<info.y && i<8u;++i){
        uvec4 layer=farawayVariant(info.x+i);
        vec4 texel=farawayAtlasSample(Sampler0,farawayMaterialRect(int(layer.x)),
            transformUv(uv,layer.y),transformUv(gradX,layer.y),transformUv(gradY,layer.y));
        float alpha=i==0u&&opaqueBase?1.0:texel.a;
        vec3 color=texel.rgb*(i==0u?tint:farawayOverlayTint(packedTint,i,face));
        composited=vec4(mix(composited.rgb,color,alpha),alpha+composited.a*(1.0-alpha));
    }
    return vec4(composited.rgb/max(composited.a,0.00001),composited.a);
}
vec4 farawayMaterialColor(int material,vec3 tint,vec3 position,ivec2 originChunks,uint face,vec3 dx,vec3 dy,bool forceOpaque,uvec2 packedTint){
    if(material==80)return vec4(1.0,0.0,1.0,1.0);
    if(material<0||material>=farawayMaterialCount())return vec4(tint,1.0);
    uint axis=face/2u;
    vec2 uv=axis==1u?position.xz:axis==0u?position.zy:position.xy;
    vec2 gradX=axis==1u?dx.xz:axis==0u?dx.zy:dx.xy;
    vec2 gradY=axis==1u?dy.xz:axis==0u?dy.zy:dy.xy;
    uvec4 info=farawayMaterialVariants(material);
    bool opaque=forceOpaque||(TextureMat[2].w>0.5&&farawayLeafMaterial(material,info));
    if((info.w&0x80000000u)!=0u)return farawayLayeredSurface(info,tint,uv,gradX,gradY,face,opaque,packedTint);
    ivec3 block=ivec3(floor(position));
    block[int(axis)]=(face&1u)!=0u?int(ceil(position[int(axis)]-0.0001))-1:int(floor(position[int(axis)]+0.0001));
    block.xz+=originChunks*16;
    vec4 texel=farawayMaterialSample(Sampler0,material,uv,gradX,gradY,block,face,TextureMat[0].x>0.5,info);
    return vec4(texel.rgb*tint,opaque?1.0:texel.a);
}
vec4 farawayMaterialColor(int material,vec3 tint,vec3 position,ivec2 originChunks,uint face,vec3 dx,vec3 dy,bool forceOpaque){
    return farawayMaterialColor(material,tint,position,originChunks,face,dx,dy,forceOpaque,uvec2(0u));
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
