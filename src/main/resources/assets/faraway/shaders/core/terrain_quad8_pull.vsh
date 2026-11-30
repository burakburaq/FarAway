#version 460
#include <faraway:quad_decode.glsl>
uniform usamplerBuffer QuadRecords;
void main(){decode(texelFetch(QuadRecords,gl_InstanceIndex).xy);}
