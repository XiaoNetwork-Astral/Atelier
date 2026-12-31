package me.bluefunny.atelier.port.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.KeyEvent;

@Mixin(KeyboardHandler.class)
public interface KeyboardAccess {
    @Invoker("keyPress")
    void atelier$keyPress(long window, int action, KeyEvent event);
}
