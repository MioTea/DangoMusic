package me.sorihiko.dango.neoforge.mixin;

import me.sorihiko.dango.modern.ModernMediaKeys;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 26.3 起键盘是 SDL 键位；窗口聚焦时的媒体键在这里先于原版处理。 */
@Mixin(KeyboardHandler.class)
public abstract class KeyboardHandlerMixin {
    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void dangomusic$mediaKey(long window, int action, KeyEvent event, CallbackInfo ci) {
        if (action == 1 && event != null && ModernMediaKeys.onSdlKey(event.key())) ci.cancel();
    }
}
