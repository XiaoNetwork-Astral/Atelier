package me.bluefunny.atelier.test.mixin;

import com.moulberry.axiom.i18n.LocalizationLoader;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keep offline game tests from downloading Axiom translations and reloading all resources mid-test. */
@Mixin(value = LocalizationLoader.class, remap = false)
abstract class TestLocalizationMixin {
    @Inject(method = "languageChanged", at = @At("HEAD"), cancellable = true)
    private static void skipRemoteTranslations(String language, CallbackInfo callback) {
        if (Boolean.getBoolean("atelier.test.offline")) {
            callback.cancel();
        }
    }
}
