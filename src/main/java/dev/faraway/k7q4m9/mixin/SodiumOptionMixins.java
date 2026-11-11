package dev.faraway.k7q4m9.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.faraway.k7q4m9.client.ClientOptionLocks.SodiumOptionIdentity;
import dev.faraway.k7q4m9.client.ClientOptionLocks;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets="net.caffeinemc.mods.sodium.client.config.structure.Option",remap=false)
abstract class SodiumOptionMixin implements SodiumOptionIdentity {
    @Shadow @Final private Identifier id;

    @Override public Identifier faraway$optionId() { return id; }

    @Inject(method="isEnabled",at=@At("HEAD"),cancellable=true)
    private void faraway$lockWidget(CallbackInfoReturnable<Boolean> callback) {
        if(ClientOptionLocks.sodiumValue(id)!=null) callback.setReturnValue(false);
    }

    @Inject(method="getName",at=@At("RETURN"),cancellable=true)
    private void faraway$labelLock(CallbackInfoReturnable<Component> callback) {
        if(ClientOptionLocks.sodiumValue(id)!=null)
            callback.setReturnValue(callback.getReturnValue().copy().append(" (FA)"));
    }
}

@Pseudo
@Mixin(targets="net.caffeinemc.mods.sodium.client.config.structure.StatefulOption",remap=false)
abstract class SodiumStatefulOptionMixin {
    @Unique private Object faraway$lockedValue() {
        return ClientOptionLocks.sodiumValue(((SodiumOptionIdentity)(Object)this).faraway$optionId());
    }

    @Inject(method={"getValidatedValue","getAppliedValue"},at=@At("HEAD"),cancellable=true)
    private void faraway$effectiveValue(CallbackInfoReturnable<Object> callback) {
        Object value=faraway$lockedValue();
        if(value!=null) callback.setReturnValue(value);
    }

    @Inject(method="modifyValue",at=@At("HEAD"),cancellable=true)
    private void faraway$preventLockedWrite(Object value,CallbackInfo callback) {
        if(faraway$lockedValue()!=null) callback.cancel();
    }

    @Inject(method="shouldHideControl",at=@At("HEAD"),cancellable=true)
    private void faraway$setLockedControlVisibility(CallbackInfoReturnable<Boolean> callback) {
        if(faraway$lockedValue()!=null) callback.setReturnValue(ClientOptionLocks.hiding());
    }

    @Inject(method="applyChanges",at=@At("HEAD"),cancellable=true)
    private void faraway$preventLockedApply(CallbackInfoReturnable<Boolean> callback) {
        if(faraway$lockedValue()!=null) callback.setReturnValue(false);
    }
}

@Pseudo
@Mixin(targets="net.caffeinemc.mods.sodium.client.gui.widgets.OptionListWidget",remap=false)
abstract class SodiumOptionListMixin {
    @WrapOperation(method="renderAllPages",at=@At(value="INVOKE",
        target="Lnet/caffeinemc/mods/sodium/client/config/structure/OptionGroup;options()Ljava/util/List;"))
    private List<?> faraway$filterOptionGroup(@Coerce Object group,Operation<List<?>> original) {
        var options=original.call(group);
        if(!ClientOptionLocks.hiding()) return options;
        return options.stream().filter(option ->
            ClientOptionLocks.sodiumValue(((SodiumOptionIdentity)option).faraway$optionId())==null).toList();
    }

    @ModifyExpressionValue(method="renderFilteredOptions",at=@At(value="FIELD",
        target="Lnet/caffeinemc/mods/sodium/client/gui/widgets/OptionListWidget;filteredOptions:Ljava/util/List;"))
    private List<?> faraway$filterSearchResults(List<?> matches) {
        if(matches.isEmpty() || !ClientOptionLocks.hiding()) return matches;
        var visible=new ArrayList<>(matches.size());
        try {
            // The pinned Sodium version exposes this on its internal search entry type.
            var getOption=matches.getFirst().getClass().getMethod("getOption");
            for(var match:matches) {
                var option=(SodiumOptionIdentity)getOption.invoke(match);
                if(ClientOptionLocks.sodiumValue(option.faraway$optionId())==null) visible.add(match);
            }
        } catch(ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not filter locked Sodium options",failure);
        }
        return visible;
    }
}
