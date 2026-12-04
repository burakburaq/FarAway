#version 330
#extension GL_ARB_separate_shader_objects : require
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
layout(location=0) in vec3 Position;
layout(location=1) in vec4 Color;
layout(location=2) in uint Material;
layout(location=0) out vec4 vertexColor;
layout(location=1) out vec2 tilePosition;
layout(location=2) out vec3 surfacePosition;
layout(location=3) flat out int textureMaterial;
layout(location=4) out float fogDeltaY;
void main(){
    vec4 viewPosition=ModelViewMat*vec4(Position,1.0);
    gl_Position=ProjMat*viewPosition;
    fogDeltaY=dot(ModelViewMat[1].xyz,viewPosition.xyz);
    vertexColor=Color;
#ifdef FARAWAY_WATER_SEAM
    textureMaterial=int(Material);
#else
    textureMaterial=int(Material)-1;
#endif
    tilePosition=Position.xz;
    surfacePosition=Position;
}
