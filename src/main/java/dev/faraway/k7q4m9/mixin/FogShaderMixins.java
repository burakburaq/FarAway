package dev.faraway.k7q4m9.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ShaderSource.CachedIncludeSource;
import com.mojang.renderpearl.api.pipeline.UniformType;
import dev.faraway.k7q4m9.render.FogShaderSource;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ShaderManager.class)
abstract class FogShaderIncludesMixin {
    @WrapOperation(method={"loadInclude","lambda$listAllIncludes$0"},at=@At(value="INVOKE",
        target="Lcom/mojang/renderpearl/api/pipeline/ShaderSource$CachedIncludeSource;create(Lnet/minecraft/resources/Identifier;Ljava/lang/String;)Lcom/mojang/renderpearl/api/pipeline/ShaderSource$CachedIncludeSource;"))
    private static CachedIncludeSource faraway$patchFogInclude(Identifier id,String source,Operation<CachedIncludeSource> original) {
        return original.call(id,FogShaderSource.patch(id,source));
    }
}

@Pseudo
@Mixin(targets="net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer",remap=false)
abstract class SodiumFogPipelineMixin {
    @WrapOperation(method="<clinit>",at=@At(value="INVOKE",
        target="Lcom/mojang/renderpearl/api/pipeline/BindGroupLayout$Builder;build()Lcom/mojang/renderpearl/api/pipeline/BindGroupLayout;",ordinal=0))
    private static BindGroupLayout faraway$addFogBuffer(BindGroupLayout.Builder builder,Operation<BindGroupLayout> original) {
        return original.call(builder.withUniform("Fog",UniformType.UNIFORM_BUFFER));
    }
}

@Pseudo
@Mixin(targets="net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer",remap=false)
abstract class SodiumFogDrawMixin {
    @WrapOperation(method="render",at=@At(value="INVOKE",
        target="Lcom/mojang/renderpearl/api/commands/RenderPass;setUniform(Ljava/lang/String;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;)V"))
    private void faraway$bindFogBuffer(RenderPass pass,String name,GpuBufferSlice buffer,Operation<Void> original) {
        original.call(pass,name,buffer);
        if(name.equals("u_Globals"))pass.setUniform("Fog",RenderSystem.getShaderFog());
    }
}
