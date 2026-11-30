#version 460
#include <faraway:quad_decode.glsl>
layout(location=0) in uint QuadLow;
layout(location=1) in uint QuadHigh;
void main(){decode(uvec2(QuadLow,QuadHigh));}
