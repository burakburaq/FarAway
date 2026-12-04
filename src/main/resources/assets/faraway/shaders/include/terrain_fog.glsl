// DynamicTransforms.TextureMat packs fog ranges alongside terrain draw parameters.
float farawayFogAmount(float distance,float start,float end) {
    if(distance<=start)return 0.0;
    if(distance>=end)return 1.0;
    return (distance-start)/(end-start);
}

vec3 farawayApplyFog(vec3 color,vec2 cameraDelta,float deltaY) {
    float horizontalDistance=length(cameraDelta);
    float environment=TextureMat[2].x>TextureMat[0].w
        ?farawayFogAmount(length(vec3(cameraDelta,deltaY)),TextureMat[0].w,TextureMat[2].x):0.0;
    environment*=ColorModulator.a;
    float cutoff=TextureMat[3].w>TextureMat[2].z
        ?farawayFogAmount(max(horizontalDistance,abs(deltaY)),TextureMat[2].z,TextureMat[3].w):0.0;
    return mix(color,TextureMat[1].rgb,max(environment,cutoff)*TextureMat[1].a);
}
