#extension GL_ARB_separate_shader_objects : require
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <faraway:face_shading.glsl>
layout(std140) uniform PackedCamera {ivec4 RasterOrigin;vec4 CameraFraction;};
uniform usamplerBuffer QuadGroups;
uniform usamplerBuffer QuadTiles;
uniform usamplerBuffer QuadColors;
uniform usamplerBuffer QuadAppearances;
layout(location=0) out vec4 vertexColor;
layout(location=1) out vec2 tilePosition;
layout(location=2) out vec3 surfacePosition;
layout(location=3) flat out ivec2 quadOriginChunks;
layout(location=4) flat out vec4 quadInfo;
layout(location=5) flat out uvec4 quadSurface;
layout(location=6) flat out uint quadFace;
layout(location=7) flat out uvec2 quadTint;
layout(location=8) out vec2 quadTintUv;
layout(location=9) flat out int quadMaterial;
layout(location=10) out float fogDeltaY;
const ivec3 corners[24]=ivec3[24](
 ivec3(0,0,1),ivec3(0,1,1),ivec3(0,0,0),ivec3(0,1,0),
 ivec3(1,0,0),ivec3(1,1,0),ivec3(1,0,1),ivec3(1,1,1),
 ivec3(0,0,0),ivec3(1,0,0),ivec3(0,0,1),ivec3(1,0,1),
 ivec3(0,1,1),ivec3(1,1,1),ivec3(0,1,0),ivec3(1,1,0),
 ivec3(0,0,0),ivec3(0,1,0),ivec3(1,0,0),ivec3(1,1,0),
 ivec3(1,0,1),ivec3(1,1,1),ivec3(0,0,1),ivec3(0,1,1));
void decode(uvec2 q){
 // Compacted draws carry tile identity in baseVertex. Attributes are instanced;
 // the low two vertex-ID bits still select the same four corners.
 uint groupTile=gl_VertexIndex>=4?uint(gl_VertexIndex/4-1):texelFetch(QuadGroups,gl_DrawID*2).z;
 uvec4 tile=texelFetch(QuadTiles,int(groupTile)*6),appearance=texelFetch(QuadTiles,int(groupTile)*6+1);
 int face=int((q.y>>13u)&7u),corner=gl_VertexIndex&3;
 uvec4 coordinate=texelFetch(QuadTiles,int(groupTile)*6+2),surface=texelFetch(QuadTiles,int(groupTile)*6+3),source=texelFetch(QuadTiles,int(groupTile)*6+4);
 float spacing=uintBitsToFloat(tile.w),vertical=uintBitsToFloat(coordinate.x);vec3 fraction=uintBitsToFloat(coordinate.yzw);
 float w=float(((q.x>>26u)|((q.y&1u)<<6u))+1u),h=float(((q.y>>1u)&4095u)+1u);
 vec3 origin=vec3(float(q.x&127u)*spacing,float((q.x>>14u)&4095u)*vertical,float((q.x>>7u)&127u)*spacing);
 vec3 extent=face<2?vec3(spacing,h*vertical,w*spacing):face<4?vec3(w*spacing,vertical,h*spacing):vec3(w*spacing,h*vertical,spacing);
 vec3 local=origin+vec3(corners[face*4+corner])*extent;
 vec2 sourceOffset=vec2(ivec2(tile.xy)-ivec2(source.xy))+fraction.xz;
 ivec4 rectangle=ivec4(texelFetch(QuadTiles,int(groupTile)*6+5));
 bool clipping=rectangle.z>rectangle.x&&rectangle.w>rectangle.y,valid=true;
 vec3 p0=origin+vec3(corners[face*4])*extent;
 bool groundPlant=surface.w==4u;
 if(groundPlant){
  if(face<2)local.x=origin.x+extent.z-(local.z-origin.z);
  else local.z=origin.z+(local.x-origin.x);
  if(clipping){
   vec2 owner=origin.xz+sourceOffset;
   valid=all(greaterThanEqual(owner,vec2(rectangle.xy)))&&all(lessThan(owner,vec2(rectangle.zw)));
  }
 } else if(clipping){
  vec2 clipLow=vec2(rectangle.xy)-sourceOffset,clipHigh=vec2(rectangle.zw)-sourceOffset;
  vec3 p3=origin+vec3(corners[face*4+3])*extent;
  vec2 low=max(min(p0.xz,p3.xz),clipLow),high=min(max(p0.xz,p3.xz),clipHigh);
  if(face<2)valid=((face&1)==0?p0.x>=clipLow.x&&p0.x<clipHigh.x:p0.x>clipLow.x&&p0.x<=clipHigh.x)&&high.y>low.y;
  else if(face>=4)valid=((face&1)==0?p0.z>=clipLow.y&&p0.z<clipHigh.y:p0.z>clipLow.y&&p0.z<=clipHigh.y)&&high.x>low.x;
  else valid=high.x>low.x&&high.y>low.y;
  local.xz=clamp(local.xz,low,max(low,high));
 }
 uvec2 description=texelFetch(QuadAppearances,int(appearance.x+(q.y>>16u))).xy;
 uint color=texelFetch(QuadColors,int(appearance.y+(description.x&0x1fffffffu)+((description.x&0x80000000u)!=0u?uint(corner):0u))).x;vertexColor=vec4(float(color&255u),float((color>>8u)&255u),float((color>>16u)&255u),float(color>>24u))/255.0;
 quadMaterial=int(description.y&65535u)-1;
 uint shadeMode=(description.x>>29u)&3u;vertexColor.rgb=farawayShadeTint(vertexColor.rgb,uint(face),shadeMode);quadFace=uint(face);
 uint tintFlags=uint(face)|(shadeMode<<3u);
 if((description.y&65536u)!=0u)tintFlags|=256u;
 if((description.x&0x80000000u)!=0u)tintFlags|=512u;
 quadTint=uvec2(appearance.y+(description.x&0x1fffffffu),tintFlags);quadTintUv=vec2(0.0);
 if(clipping&&(description.x&0x80000000u)!=0u){
  vec3 u=vec3(corners[face*4+2]-corners[face*4])*extent,v=vec3(corners[face*4+1]-corners[face*4])*extent;
  quadTintUv=clamp(vec2(dot(local-p0,u)/max(dot(u,u),0.000001),dot(local-p0,v)/max(dot(v,v),0.000001)),0.0,1.0);
  quadTint.y|=0x80000000u;
 }
 vec3 relativeOrigin=vec3(ivec3(int(tile.x),int(tile.z),int(tile.y))-RasterOrigin.xyz)-CameraFraction.xyz;
 vec3 relative=relativeOrigin+fraction+local;
 fogDeltaY=relative.y;
 gl_Position=valid?ProjMat*ModelViewMat*vec4(relative,1.0):vec4(0.0,0.0,0.0,1.0);
 tilePosition=local.xz+sourceOffset;surfacePosition=vec3(tilePosition.x,local.y+float(int(tile.z))+fraction.y,tilePosition.y);
 quadOriginChunks=ivec2(source.xy)/16;
 vec2 sourceRelative=vec2(ivec2(source.xy)-RasterOrigin.xz)-CameraFraction.xz;
 quadInfo=vec4(sourceRelative,float(appearance.z),float(source.z));quadSurface=surface;
}
