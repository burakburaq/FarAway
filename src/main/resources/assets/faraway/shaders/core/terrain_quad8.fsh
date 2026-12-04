#version 330
#extension GL_ARB_separate_shader_objects : require
#include <minecraft:dynamictransforms.glsl>
layout(std140) uniform FarAwayCoverage {
    ivec4 CoverageOrigin;
    uvec4 CoverageBits[128];
    uvec4 SeamBits[128];
    uvec4 SectionBits[512];
};
layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec2 tilePosition;
layout(location = 2) in vec3 surfacePosition;
uniform sampler2D Sampler0;
uniform sampler2D Sampler2;
uniform usamplerBuffer QuadColors;
#define FARAWAY_LAYER_TINTS
#include <faraway:surface_material.glsl>
layout(location=3) flat in ivec2 quadOriginChunks;
layout(location=4) flat in vec4 quadInfo;
layout(location=6) flat in uint quadFace;
layout(location=7) flat in uvec2 quadTint;
layout(location=8) in vec2 quadTintUv;
layout(location=9) flat in int quadMaterial;
layout(location=10) in float fogDeltaY;
layout(location = 0) out vec4 fragColor;
#ifdef FARAWAY_QUAD_SURFACES
#include <faraway:quad_surface.glsl>
#endif
bool coverageContains(ivec2 chunk, bool seam) {
    ivec2 cell = chunk - CoverageOrigin.xy;
    if (any(lessThan(cell, ivec2(0))) || any(greaterThanEqual(cell, ivec2(128)))) return false;
    int index = cell.y * 128 + cell.x;
    int word = index >> 5;
    uint bits = seam ? SeamBits[word >> 2][word & 3] : CoverageBits[word >> 2][word & 3];
    return (bits & (1u << uint(index & 31))) != 0u;
}
bool sectionCovered(ivec2 chunk, int sectionY) {
    ivec2 cell=chunk-CoverageOrigin.xy-ivec2(32);
    if (any(lessThan(cell,ivec2(0))) || any(greaterThanEqual(cell,ivec2(64))) || sectionY<0 || sectionY>=16) return false;
    int index=(cell.y*64+cell.x)*16+sectionY;
    int word=index>>5;
    return (SectionBits[word>>2][word&3] & (1u<<uint(index&31)))!=0u;
}
vec4 farawayVertexTint(){
    if((quadTint.y&0x80000000u)==0u)return vertexColor;
    vec4 c[4];uint face=quadTint.y&7u,mode=(quadTint.y>>3u)&3u;
    for(int i=0;i<4;i++){uint rgba=texelFetch(QuadColors,int(quadTint.x)+i).x;c[i]=vec4(float(rgba&255u),float((rgba>>8u)&255u),float((rgba>>16u)&255u),float(rgba>>24u))/255.0;c[i].rgb=farawayShadeTint(c[i].rgb,face,mode);}
    vec2 uv=clamp(quadTintUv,0.0,1.0);
    return uv.x+uv.y<=1.0?c[0]*(1.0-uv.x-uv.y)+c[2]*uv.x+c[1]*uv.y:c[2]*(1.0-uv.y)+c[1]*(1.0-uv.x)+c[3]*(uv.x+uv.y-1.0);
}
void main() {
    // Integer chunk coordinates keep the hard world limit stable far from the origin.
    ivec2 worldChunk = quadOriginChunks + ivec2(floor(tilePosition / 16.0));
    if (any(lessThan(worldChunk, ivec2(-1875000))) || any(greaterThanEqual(worldChunk, ivec2(1875000)))) discard;
    vec4 surfaceTint=farawayVertexTint();
    vec3 dx = dFdx(surfacePosition), dy = dFdy(surfacePosition);
    vec2 cameraDelta = tilePosition + quadInfo.xy;
    float radius = TextureMat[3].z;
    if (radius > 0.0 && dot(cameraDelta, cameraDelta) > radius * radius) discard;
    // ModelOffset carries the exact tile origin in chunks, not a floating world position.
    vec3 outward = cross(dx, dy);
    vec3 normal = abs(outward);
    vec2 chunkPosition = tilePosition / 16.0;
    ivec2 localChunk = ivec2(floor(chunkPosition));
    ivec2 adjacent = ivec2(0);
    bool xWall = normal.x >= normal.z;
    float wall = xWall ? normal.x : normal.z;
    if (wall > 0.0 && max(normal.y, xWall ? normal.z : normal.x) <= wall * 0.0001) {
        int axis = xWall ? 0 : 1;
        float edge = round(chunkPosition[axis]);
        if (abs(chunkPosition[axis] - edge) < 0.0001) {
            bool positive = ((xWall ? outward.x : outward.z) > 0.0) == gl_FrontFacing;
            localChunk[axis] = int(edge) - (positive ? 1 : 0);
            adjacent[axis] = positive ? 1 : -1;
        }
    }
    int material = quadMaterial;
    if (TextureMat[0].y < 0.5) {
        ivec2 owner = quadOriginChunks + localChunk;
        if (CoverageOrigin.w != 0) {
            float sampleY=surfacePosition.y;
            if (normal.y>max(normal.x,normal.z)) {
                bool top=(outward.y>0.0)==gl_FrontFacing;
                sampleY+=top?-0.001:0.001;
            }
            if (sectionCovered(owner,int(floor(sampleY/16.0)))) discard;
        } else {
            if (coverageContains(owner, false)) discard;
            // Only seed terrain walls are replaced. Decoration faces keep their own geometry.
            if (material >= 0 && material <= 4 && any(notEqual(adjacent, ivec2(0))) &&
                coverageContains(owner, true) && coverageContains(owner + adjacent, false)) discard;
        }
    }
#ifdef FARAWAY_QUAD_SURFACES
    if(TextureMat[2].y!=0.0 && !farawayQuadMask(tilePosition))discard;
#endif
    if(TextureMat[2].y< -0.5) { fragColor=vec4(1.0,0.0,0.0,1.0); return; }
    if(TextureMat[2].y>1.5) { fragColor=vec4(surfaceTint.rgb,1.0); return; }
    if(TextureMat[2].y>0.5) { int c=int(quadInfo.z); fragColor=vec4(float((c>>16)&255),float((c>>8)&255),float(c&255),255.0)/255.0; return; }
    if(quadSurface.w!=0u && quadSurface.w!=4u){
        uint bed=farawayPlaneWaterBed(tilePosition);
        if((quadSurface.w==3u||bed!=0u)&&farawayWaterSeamReplaces(worldChunk,tilePosition))discard;
        vec4 sampled=farawayQuadSurface(material,surfaceTint.rgb,tilePosition,dx,dy);
        if(bed!=0u){
            fragColor=vec4(farawayApplyFog(farawayCompositePlaneWater(sampled,bed),cameraDelta,fogDeltaY),1.0);
            return;
        }
        if(quadSurface.w==3u?sampled.a<=0.0:sampled.a<0.1)discard;
        int lightingMaterial=quadSurface.w==2u?farawayPlaneLightingMaterial(tilePosition):material;
        fragColor=farawayFinishSurface(sampled.rgb,cameraDelta,fogDeltaY,lightingMaterial);
        if(quadSurface.w==3u)fragColor.a=sampled.a;
        return;
    }
    vec3 tint=surfaceTint.rgb;
    if(material==0&&quadFace==3u)tint=farawayGrassTint(tint,tilePosition);
    vec4 sampled=farawayMaterialColor(material,tint,surfacePosition,quadOriginChunks,quadFace,dx,dy,false,quadTint);
    if(sampled.a<0.1)discard;
    fragColor=farawayFinishSurface(sampled.rgb,cameraDelta,fogDeltaY,material,farawaySubmergedSkyLight(surfacePosition,quadFace));
}
