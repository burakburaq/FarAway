package dev.faraway.k7q4m9.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import dev.faraway.k7q4m9.client.ClientOptionLocks.Mipmap;
import dev.faraway.k7q4m9.client.FarAwayClient;
import dev.faraway.k7q4m9.render.MipmappedBlockAtlas.MipmapSpriteContents;
import dev.faraway.k7q4m9.render.MipmappedBlockAtlas;
import java.util.List;
import java.util.concurrent.Executor;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.model.sprite.AtlasManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AtlasManager.class)
abstract class MipmapAtlasManagerMixin {
    @ModifyVariable(method="updateMaxMipLevel",at=@At("HEAD"),argsOnly=true)
    private int faraway$lockAtlasMipmapLevel(int requested) {
        return Mipmap.effective(requested);
    }
}

@Mixin(SpriteLoader.class)
abstract class MipmapSpriteLoaderMixin {
    @Shadow @Final private Identifier location;

    @Inject(method="stitch",at=@At("HEAD"))
    private void faraway$prepareForcedMipmaps(List<SpriteContents> sprites,int mipLevel,Executor executor,
                                              CallbackInfoReturnable<SpriteLoader.Preparations> callback) {
        boolean global=TextureAtlas.LOCATION_BLOCKS.equals(location) && Mipmap.global();
        if(mipLevel!=Mipmap.LEVEL || !global && !MipmappedBlockAtlas.LOCATION.equals(location)) return;
        int resized=0;
        for(var sprite:sprites)
            if(((MipmapSpriteContents)sprite).faraway$alignFramesForMipmaps(mipLevel)) resized++;
        if(global) Mipmap.recordGlobalSpriteResize(resized>0);
        if(resized>0) FarAwayClient.LOGGER.info("FarAway aligned {} sprites for mip level {} in {}",resized,mipLevel,location);
    }
}

@Mixin(SpriteContents.class)
abstract class MipmapSpriteContentsMixin implements MipmapSpriteContents {
    @Shadow @Final @Mutable private int width;
    @Shadow @Final @Mutable private int height;
    @Shadow @Final @Mutable private NativeImage originalImage;
    @Shadow private NativeImage[] byMipLevel;

    @Override
    public boolean faraway$alignFramesForMipmaps(int level) {
        int alignment=1<<level;
        int alignedWidth=(width+alignment-1)&-alignment;
        int alignedHeight=(height+alignment-1)&-alignment;
        if(width==alignedWidth && height==alignedHeight) return false;

        int columns=originalImage.getWidth()/width;
        int rows=originalImage.getHeight()/height;
        var aligned=new NativeImage(originalImage.format(),Math.multiplyExact(columns,alignedWidth),
            Math.multiplyExact(rows,alignedHeight),false);
        try {
            // Resize each frame in place in the sheet grid. Vanilla animation
            // keeps the frame indices, order, interpolation and timings.
            for(int row=0;row<rows;row++) for(int column=0;column<columns;column++) {
                for(int y=0;y<alignedHeight;y++) for(int x=0;x<alignedWidth;x++) {
                    int sourceX=column*width+x*width/alignedWidth;
                    int sourceY=row*height+y*height/alignedHeight;
                    aligned.setPixel(column*alignedWidth+x,row*alignedHeight+y,originalImage.getPixel(sourceX,sourceY));
                }
            }
        } catch(RuntimeException | Error failure) {
            aligned.close();
            throw failure;
        }
        for(var mip:byMipLevel) if(mip!=null) mip.close();
        originalImage=aligned;
        byMipLevel=new NativeImage[]{aligned};
        width=alignedWidth;
        height=alignedHeight;
        return true;
    }
}

@Mixin(TextureManager.class)
abstract class MipmapTextureManagerMixin {
    @Inject(method="tick",at=@At("TAIL"))
    private void faraway$tickLodAtlas(CallbackInfo callback) {
        FarAwayClient.tickBlockTextures();
    }
}
