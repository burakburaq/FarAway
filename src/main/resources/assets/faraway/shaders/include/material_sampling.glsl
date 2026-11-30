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
layout(std140) uniform FarAwayMaterials {
    vec4 MaterialRects[254];
    uvec4 MaterialVariants[254]; // Offset, count, total weight, face mask.
    uvec4 TextureVariants[256]; // Six packed UV transforms and cumulative weight.
};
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
        return (TextureVariants[variants.x + pick].x >> (face * 3u)) & 7u;
    }
    for (uint i = 0u; i < variants.y; ++i) {
        uvec4 variant = TextureVariants[variants.x + i];
        if (pick < variant.y) return (variant.x >> (face * 3u)) & 7u;
    }
    return 0u;
}

vec4 farawayMaterialSample(sampler2D image,int material,vec2 uv,vec2 gradX,vec2 gradY,ivec3 block,uint face,bool randomized) {
    vec2 cellUv=fract(uv);
    uvec4 variants=MaterialVariants[material];
    if(randomized && variants.z>0u && (variants.w & (1u<<face))!=0u) {
        uint transform=blockTransform(variants,block,face);
        cellUv=fract(transformUv(cellUv-0.5,transform)+0.5);
        gradX=transformUv(gradX,transform);gradY=transformUv(gradY,transform);
    }
    return farawayAtlasSample(image,MaterialRects[material],cellUv,gradX,gradY);
}
#endif
