#version 330
#extension GL_ARB_separate_shader_objects : require
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

layout(std140) uniform FarAwayLodColors {
    uvec4 LodColors[5];
};
layout(location = 0) in uint PackedLow;
layout(location = 1) in uint PackedHigh;
layout(location = 0) out vec4 vertexColor;

int signedChunk(uint bits) {
    return int(bits ^ 0x400000u) - 0x400000;
}

void main() {
    uint x = PackedLow & 0x7fffffu;
    uint z = (PackedLow >> 23u) | ((PackedHigh & 0x3fffu) << 9u);
    int sot = int((PackedHigh >> 14u) & 31u);
    int lod = int((PackedHigh >> 19u) & 31u);

    const vec2 corners[8] = vec2[8](
        vec2(0, 0), vec2(1, 0), vec2(1, 0), vec2(1, 1),
        vec2(1, 1), vec2(0, 1), vec2(0, 1), vec2(0, 0));
    ivec2 chunkOffset = ivec2(signedChunk(x), signedChunk(z)) - ivec2(TextureMat[0].xy);
    float size = float(32 << sot);
    vec2 local = vec2(chunkOffset * 16) + size * mix(vec2(0.05), vec2(0.95), corners[gl_VertexIndex]);
    gl_Position = ProjMat * ModelViewMat * vec4(local.x, 0.0, local.y, 1.0);

    uint rgb = LodColors[lod >> 2][lod & 3];
    vertexColor = vec4(vec3((rgb >> 16u) & 255u, (rgb >> 8u) & 255u, rgb & 255u) / 255.0, 1.0) * ColorModulator;
}
