package me.bluefunny.atelier.test.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.client.MouseHandler;

@Mixin(MouseHandler.class)
public interface TestScrollInvoker {
    @Invoker("onScroll")
    void atelier$scroll(long window, double horizontal, double vertical);
}
