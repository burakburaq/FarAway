// Gradients belong to the continuous face UV, before wrapping or material lookup.
vec4 farawayAtlasSample(sampler2D image, vec4 rect, vec2 uv, vec2 gradX, vec2 gradY) {
    vec2 size=rect.zw-rect.xy;
    return textureGrad(image,rect.xy+fract(uv)*size,gradX*size,gradY*size);
}
// LOD water is opaque; the source texture's translucent alpha must not dilute its color.
vec3 farawayWaterColor(vec4 texel,vec3 biomeTint) {
    return texel.rgb*biomeTint;
}
#ifndef FARAWAY_ATLAS_ONLY
uniform usamplerBuffer FarAwayMaterials;
int farawayMaterialCount(){return int(texelFetch(FarAwayMaterials,0).x);}
vec4 farawayMaterialRect(int id){return uintBitsToFloat(texelFetch(FarAwayMaterials,1+id*2));}
uvec4 farawayMaterialVariants(int id){return texelFetch(FarAwayMaterials,2+id*2);}
uvec4 farawayVariant(uint index){return texelFetch(FarAwayMaterials,int(index));}
vec2 transformUv(vec2 value, uint transform) {
    if ((transform & 4u) != 0u) value = value.yx;
    if ((transform & 1u) != 0u) value.x = -value.x;
    if ((transform & 2u) != 0u) value.y = -value.y;
    return value;
}
uint blockTransform(uvec4 variants, ivec3 block, uint face) {
    uint hash = uint(block.x) * 0x9e3779b9u ^ uint(block.z) * 0x85ebca6bu ^ uint(block.y) * 0xc2b2ae35u;
    hash ^= hash >> 16u;
    hash *= 0x7feb352du;
    hash ^= hash >> 15u;
    uint pick = hash % variants.z;
    if (variants.y == variants.z) {
        return (farawayVariant(variants.x + pick).x >> (face * 3u)) & 7u;
    }
    for (uint i = 0u; i < variants.y; ++i) {
        uvec4 variant = farawayVariant(variants.x + i);
        if (pick < variant.y) return (variant.x >> (face * 3u)) & 7u;
    }
    return 0u;
}

vec4 farawayMaterialSample(sampler2D image,int material,vec2 uv,vec2 gradX,vec2 gradY,ivec3 block,uint face,bool randomized,uvec4 variants) {
    // Vanilla side V grows downwards. East and north also reverse the horizontal axis.
    uint transform=face==1u||face==4u?3u:face==0u||face==5u?2u:0u;
    if(randomized) {
        // Baked variant transforms are absolute in world-aligned face UVs.
        if(variants.z>0u && (variants.w & (1u<<face))!=0u)transform=blockTransform(variants,block,face);
    }
    return farawayAtlasSample(image,farawayMaterialRect(material),
        transformUv(uv,transform),transformUv(gradX,transform),transformUv(gradY,transform));
}
vec4 farawayMaterialSample(sampler2D image,int material,vec2 uv,vec2 gradX,vec2 gradY,ivec3 block,uint face,bool randomized) {
    return farawayMaterialSample(image,material,uv,gradX,gradY,block,face,randomized,
        randomized?farawayMaterialVariants(material):uvec4(0u));
}
#endif
