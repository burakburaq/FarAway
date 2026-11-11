package dev.faraway.k7q4m9.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.faraway.k7q4m9.client.ClientOptionLocks;
import java.util.Arrays;
import net.minecraft.ChatFormatting;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.OptionsList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Options.class)
abstract class ClientOptionsMixin {
    @Inject(method="<init>",at=@At("RETURN"))
    private void faraway$bindLockedOptions(CallbackInfo callback) {
        ClientOptionLocks.bind((Options)(Object)this);
    }

    @WrapOperation(method={"load","save"},at=@At(value="INVOKE",
        target="Lnet/minecraft/client/Options;processOptions(Lnet/minecraft/client/Options$FieldAccess;)V"))
    private void faraway$useStoredPreferences(Options options,@Coerce Object access,Operation<Void> original) {
        ClientOptionLocks.withStoredPreferences(() -> original.call(options,access));
    }
}

@Mixin(OptionInstance.class)
abstract class ClientOptionInstanceMixin {
    @Inject(method="get",at=@At("HEAD"),cancellable=true)
    private void faraway$effectiveValue(CallbackInfoReturnable<Object> callback) {
        Object value=ClientOptionLocks.vanillaValue(this);
        if(value!=null) callback.setReturnValue(value);
    }

    @Inject(method="set",at=@At("HEAD"),cancellable=true)
    private void faraway$preventLockedWrite(Object value,CallbackInfo callback) {
        if(ClientOptionLocks.vanillaValue(this)!=null) callback.cancel();
    }

    @Inject(method="createButton(Lnet/minecraft/client/Options;IIILnet/minecraft/client/OptionInstance$ValueUpdateListener;)Lnet/minecraft/client/gui/components/AbstractWidget;",at=@At("RETURN"))
    private void faraway$lockWidget(Options options,int x,int y,int width,OptionInstance.ValueUpdateListener<?> listener,
                                    CallbackInfoReturnable<AbstractWidget> callback) {
        if(ClientOptionLocks.vanillaValue(this)==null) return;
        var widget=callback.getReturnValue();
        widget.active=false;
        widget.setMessage(widget.getMessage().copy().append(" (FA)").withStyle(ChatFormatting.STRIKETHROUGH));
    }
}

@Mixin(OptionsList.class)
abstract class ClientOptionsListMixin {
    @ModifyVariable(method="addSmall([Lnet/minecraft/client/OptionInstance;)V",at=@At("HEAD"),argsOnly=true)
    private OptionInstance<?>[] faraway$filterLockedOptions(OptionInstance<?>[] options) {
        if(!ClientOptionLocks.hiding()) return options;
        return Arrays.stream(options).filter(option -> ClientOptionLocks.vanillaValue(option)==null)
            .toArray(OptionInstance<?>[]::new);
    }

    @Inject(method="addBig(Lnet/minecraft/client/OptionInstance;)V",at=@At("HEAD"),cancellable=true)
    private void faraway$hideLockedOption(OptionInstance<?> option,CallbackInfo callback) {
        if(ClientOptionLocks.hiding() && ClientOptionLocks.vanillaValue(option)!=null) callback.cancel();
    }
}
