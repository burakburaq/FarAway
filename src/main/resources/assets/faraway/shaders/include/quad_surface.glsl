uniform usamplerBuffer SurfaceMaps;
layout(location=5) flat in uvec4 quadSurface;
vec3 farawayRgb(uint value){return vec3(float((value>>16u)&255u),float((value>>8u)&255u),float(value&255u))/255.0;}
ivec2 farawaySurfaceCell(int at,vec2 position){
    int side=int(texelFetch(SurfaceMaps,at+4).x);
    float spacing=float(texelFetch(SurfaceMaps,at+5).x);
    return ivec2(clamp(floor(position/spacing),vec2(0),vec2(side-1)));
}
uint farawaySurfaceValue(int at,vec2 position,int field){
    ivec2 cell=farawaySurfaceCell(at,position);int side=int(texelFetch(SurfaceMaps,at+4).x);
    return texelFetch(SurfaceMaps,at+int(texelFetch(SurfaceMaps,at+field).x)+cell.y*side+cell.x).x;
}
bool farawayQuadMask(vec2 position){
    return quadSurface.w!=2u||quadSurface.x==0u||(farawaySurfaceValue(int(quadSurface.x),position,0)>>24u)>=128u;
}
uint farawayPlaneDescriptor(vec2 position){
    if(quadSurface.x==0u)return 0u;
    int at=int(quadSurface.x);
    if(texelFetch(SurfaceMaps,at+7).x==0u)return 0u;
    ivec2 cell=farawaySurfaceCell(at,position);int side=int(texelFetch(SurfaceMaps,at+4).x);
    uint bits=texelFetch(SurfaceMaps,at+3).x,id=0u;
    if(bits!=0u){uint bit=uint(cell.y*side+cell.x)*bits;uint word=texelFetch(SurfaceMaps,at+int(texelFetch(SurfaceMaps,at+1).x+(bit>>5u))).x;id=(word>>(bit&31u))&(bits==8u?255u:65535u);}
    return texelFetch(SurfaceMaps,at+int(texelFetch(SurfaceMaps,at+2).x+id)).x;
}
int farawayPlaneLightingMaterial(vec2 position){
    uint descriptor=farawayPlaneDescriptor(position);
    return ((descriptor>>16u)&3u)!=0u?int(descriptor&65535u):-1;
}
vec3 farawayGrassTint(vec3 fallback,vec2 position){
    if(quadSurface.x==0u)return fallback;
    int at=int(quadSurface.x),offset=int(texelFetch(SurfaceMaps,at+8).x);
    if(offset==0)return fallback;
    int side=int(texelFetch(SurfaceMaps,at+4).x),stride=side+1;
    vec2 uv=clamp(position/float(texelFetch(SurfaceMaps,at+5).x),vec2(0),vec2(side));
    ivec2 cell=min(ivec2(floor(uv)),ivec2(side-1));vec2 f=uv-vec2(cell);
    int index=at+offset+cell.y*stride+cell.x;
    vec3 c00=farawayRgb(texelFetch(SurfaceMaps,index).x);
    if(texelFetch(SurfaceMaps,at+11).x==0u)return c00;
    vec3 c10=farawayRgb(texelFetch(SurfaceMaps,index+1).x),c01=farawayRgb(texelFetch(SurfaceMaps,index+stride).x),c11=farawayRgb(texelFetch(SurfaceMaps,index+stride+1).x);
    // Match the top-face triangle diagonal, independently of greedy quad extents.
    return f.y>=f.x?c00*(1.0-f.y)+c01*(f.y-f.x)+c11*f.x:c00*(1.0-f.x)+c10*(f.x-f.y)+c11*f.y;
}
bool farawayWaterSeamReplaces(ivec2 worldChunk,vec2 position){
    int at=int(TextureMat[3].x)|(int(TextureMat[3].y)<<16);
    if(at==0)return false;
    ivec2 block=ivec2(floor(position))&ivec2(15);
    if(all(greaterThan(block,ivec2(0)))&&all(lessThan(block,ivec2(15))))return false;
    ivec2 chunk=worldChunk-ivec2(int(texelFetch(SurfaceMaps,at).x),int(texelFetch(SurfaceMaps,at+1).x));
    ivec2 size=ivec2(int(texelFetch(SurfaceMaps,at+2).x),int(texelFetch(SurfaceMaps,at+3).x));
    if(any(lessThan(chunk,ivec2(0)))||any(greaterThanEqual(chunk,size)))return false;
    int index=at+4+2*(chunk.y*size.x+chunk.x);
    uint xMask=texelFetch(SurfaceMaps,index).x,zMask=texelFetch(SurfaceMaps,index+1).x;
    return (block.x==0&&(xMask&(1u<<uint(block.y)))!=0u)
        || (block.x==15&&(xMask&(1u<<uint(block.y+16)))!=0u)
        || (block.y==0&&(zMask&(1u<<uint(block.x)))!=0u)
        || (block.y==15&&(zMask&(1u<<uint(block.x+16)))!=0u);
}
float farawaySurfaceY(vec2 position,int field,float fallback){
    int at=int(quadSurface.x);
    return texelFetch(SurfaceMaps,at+field).x==0u?fallback:float(int(farawaySurfaceValue(at,position,field)));
}
int farawaySubmergedSkyLight(vec3 position,uint face){
    int at=int(quadSurface.x);
    if(at==0 || texelFetch(SurfaceMaps,at+13).x==0u)return 15;
    if(face<2u)position.x+=face==0u?-0.001:0.001;
    if(face>=4u)position.z+=face==4u?-0.001:0.001;
    int height=int(farawaySurfaceValue(at,position.xz,13));
    return farawayWaterSkyLight(float(height)-position.y);
}
uint farawayPlaneWaterBed(vec2 position){
    int at=int(quadSurface.x);
    return quadSurface.w==2u&&at!=0&&texelFetch(SurfaceMaps,at+12).x!=0u?farawaySurfaceValue(at,position,12):0u;
}

vec4 farawayQuadSurface(int material,vec3 fallback,vec2 position,vec3 gradX,vec3 gradY){
    if(quadSurface.x==0u)return vec4(fallback,1.0);
    int at=int(quadSurface.x);uint value=farawaySurfaceValue(at,position,0);
    vec3 groundPosition=vec3(position.x,farawaySurfaceY(position,9,surfacePosition.y),position.y);
    if(quadSurface.w==1u||quadSurface.w==3u){
        return farawayMaterialColor(material,farawayRgb(value),groundPosition,quadOriginChunks,3u,gradX,gradY,quadSurface.w==1u);
    }
    vec4 surface=vec4(float(value&255u),float((value>>8u)&255u),float((value>>16u)&255u),float(value>>24u))/255.0;
    if(surface.a<0.5)return vec4(0.0);
    if(texelFetch(SurfaceMaps,at+7).x==0u)return surface;
    uint descriptor=farawayPlaneDescriptor(position),mode=(descriptor>>16u)&3u;
    int textureId=int(descriptor&65535u);uint tintOffset=texelFetch(SurfaceMaps,at+6).x;
    bool canopy=(descriptor&0x4000000u)!=0u&&tintOffset!=0u;uint leaves=0u;
    vec3 ground=surface.rgb;
    if(canopy){
        ivec2 cell=farawaySurfaceCell(at,position);int side=int(texelFetch(SurfaceMaps,at+4).x),sampleAt=at+int(tintOffset)+2*(cell.y*side+cell.x);
        ground=farawayRgb(texelFetch(SurfaceMaps,sampleAt).x);leaves=texelFetch(SurfaceMaps,sampleAt+1).x;
    }
    vec3 tint=mode==1u?vec3(1.0):mode==2u?farawayGrassTint(ground,position):ground;
    bool transparentWater=mode==3u&&texelFetch(SurfaceMaps,at+12).x!=0u;
    vec4 sampled=farawayMaterialColor(mode==0u?-1:textureId,tint,groundPosition,quadOriginChunks,3u,gradX,gradY,mode==3u&&!transparentWater);
    if(transparentWater)return sampled;
    vec3 base=mix(ground,sampled.rgb,step(0.1,sampled.a));
    if(canopy){
        vec3 leafPosition=vec3(position.x,farawaySurfaceY(position,10,groundPosition.y),position.y);
        vec4 leaf=farawayMaterialColor(int((descriptor>>18u)&255u),farawayRgb(leaves),leafPosition,quadOriginChunks,3u,gradX,gradY,false);
        base=mix(base,leaf.rgb,float(leaves>>24u)/255.0*step(0.1,leaf.a));
    }
    return vec4(base,1.0);
}
