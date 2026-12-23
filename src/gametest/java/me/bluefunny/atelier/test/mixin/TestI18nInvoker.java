package me.bluefunny.atelier.test.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.client.resources.language.I18n;
import net.minecraft.locale.Language;

@Mixin(I18n.class)
public interface TestI18nInvoker {
    @Invoker("setLanguage")
    static void atelier$setLanguage(Language language) {
        throw new AssertionError("Missing I18n invoker");
    }
}
