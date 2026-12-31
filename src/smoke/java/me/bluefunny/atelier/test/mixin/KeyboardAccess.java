package me.bluefunny.atelier.test.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.client.KeyboardHandler;

@Mixin(KeyboardHandler.class)
public interface KeyboardAccess {
    @Invoker("keyPress")
    void atelier$keyPress(long window, int key, int scan, int action, int modifiers);
}
