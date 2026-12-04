#version 330
#extension GL_ARB_separate_shader_objects : require
#include <minecraft:dynamictransforms.glsl>
layout(std140) uniform FarAwayCoverage {
    ivec4 CoverageOrigin;
    uvec4 CoverageBits[128];
    uvec4 SeamBits[128];
    uvec4 SectionBits[512];
};
layout(location=0) in vec4 vertexColor;
layout(location=1) in vec2 tilePosition;
layout(location=2) in vec3 surfacePosition;
layout(location=3) flat in int bedColor;
layout(location=4) in float fogDeltaY;
layout(location=0) out vec4 fragColor;
uniform sampler2D Sampler0;
uniform sampler2D Sampler2;
#include <faraway:surface_material.glsl>

void main(){
    vec3 dx=dFdx(surfacePosition),dy=dFdy(surfacePosition);
    vec2 cameraDelta=tilePosition-TextureMat[3].xy;
    float radius=TextureMat[3].z;
    if(radius>0.0 && dot(cameraDelta,cameraDelta)>radius*radius)discard;
    ivec2 origin=ivec2(ModelOffset.xz);
    ivec2 chunk=origin+ivec2(floor(tilePosition/16.0));
    if(any(lessThan(chunk,ivec2(-1875000)))||any(greaterThanEqual(chunk,ivec2(1875000))))discard;
    ivec2 coverage=chunk-CoverageOrigin.xy;
    if(all(greaterThanEqual(coverage,ivec2(0)))&&all(lessThan(coverage,ivec2(128)))){
        int cell=coverage.y*128+coverage.x,word=cell>>5;
        if((CoverageBits[word>>2][word&3]&(1u<<uint(cell&31)))!=0u)discard;
    }
    int material=int(TextureMat[0].y)-1;
    vec4 water=farawayMaterialColor(material,vertexColor.rgb,surfacePosition,origin,3u,dx,dy,false);
    if(bedColor!=0){
        fragColor=vec4(farawayApplyFog(farawayCompositePlaneWater(water,uint(bedColor)),cameraDelta,fogDeltaY),1.0);
    } else {
        if(water.a<=0.0)discard;
        fragColor=farawayFinishSurface(water.rgb,cameraDelta,fogDeltaY,material);
        fragColor.a=water.a;
    }
}
