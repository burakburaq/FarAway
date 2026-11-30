#ifndef FARAWAY_FACE_SHADING
#define FARAWAY_FACE_SHADING
vec3 farawayShadeTint(vec3 tint,uint face,uint mode){
    if(mode==0u)return tint;
    float light=mode==1u?(face==3u?1.0:face==2u?0.5:face<2u?0.72:0.86):(face==3u?255.0:face==2u?140.0:face<2u?184.0:219.0)/255.0;
    return floor(tint*255.0*light+0.5)/255.0;
}
#endif
