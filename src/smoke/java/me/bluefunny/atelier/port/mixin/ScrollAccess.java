package me.bluefunny.atelier.port.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.client.MouseHandler;

@Mixin(MouseHandler.class)
public interface ScrollAccess {
    @Invoker("onScroll")
    void atelier$onScroll(long window, double x, double y);
}
