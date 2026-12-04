package dev.faraway.k7q4m9.render;

import net.minecraft.resources.Identifier;

/** Adds the FarAway cap to the stock terrain fog functions without replacing whole shaders. */
public final class FogShaderSource {
    public static final int CAP_OFFSET=40;
    public static final int BUFFER_SIZE=48;

    private static final String ENVIRONMENT="linear_fog_value(sphericalVertexDistance, environmentalStart, environmantalEnd)";
    private static final String CAP="FarAwayAtmosphericFogCap";
    private static final String SODIUM_FOG_BLOCK="""
        layout(std140) uniform Fog {
            vec4 FarAwayFogColor;
            float FarAwayEnvironmentStart;
            float FarAwayEnvironmentEnd;
            float FarAwayDistanceStart;
            float FarAwayDistanceEnd;
            float FarAwaySkyEnd;
            float FarAwayCloudEnd;
            float FarAwayAtmosphericFogCap;
        };
        """;

    private FogShaderSource() {}

    public static String patch(Identifier id,String source) {
        if(!id.getPath().equals("fog.glsl") || !source.contains(ENVIRONMENT))return source;
        return switch(id.getNamespace()) {
            case "minecraft" -> source.contains("float FogCloudsEnd;")
                ?source.replace("float FogCloudsEnd;","float FogCloudsEnd;\n    float "+CAP+";").replace(ENVIRONMENT,
                    ENVIRONMENT+" * (renderDistanceStart == renderDistanceEnd ? 1.0 : "+CAP+")")
                :source;
            case "sodium" -> SODIUM_FOG_BLOCK+source.replace(ENVIRONMENT,ENVIRONMENT+" * "+CAP);
            default -> source;
        };
    }
}
