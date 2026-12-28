package me.bluefunny.atelier.test.mixin;

import com.moulberry.axiom.world_modification.Dispatcher;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = Dispatcher.class, remap = false)
public interface TestDispatch {
    @Accessor("availableDispatchSends")
    static int atelier$credits() {
        throw new AssertionError();
    }
}
