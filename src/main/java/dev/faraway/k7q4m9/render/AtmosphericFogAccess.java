package dev.faraway.k7q4m9.render;

import dev.faraway.k7q4m9.client.LodSettings;
import net.minecraft.client.renderer.fog.FogData;

/** Stores the selected vanilla fog environment on the camera's fog snapshot. */
public interface AtmosphericFogAccess {
    boolean faraway$isAtmospheric();
    void faraway$setAtmospheric(boolean atmospheric);

    static float cap(FogData fog,LodSettings.Values settings) {
        return settings.masterEnabled() && settings.atmosphericFog()==LodSettings.FogMode.FARAWAY
            && fog instanceof AtmosphericFogAccess access && access.faraway$isAtmospheric()
            ?settings.atmosphericFogLimit()/100f:1f;
    }
}
