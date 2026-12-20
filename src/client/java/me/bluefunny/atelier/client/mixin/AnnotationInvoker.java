package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.tools.annotation.AnnotationTool;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.core.Vec3i;
import net.minecraft.world.phys.Vec3;

@Mixin(value = AnnotationTool.class, remap = false)
public interface AnnotationInvoker {
    @Invoker("quantize")
    static Vec3i atelier$quantize(Vec3 point) {
        throw new AssertionError();
    }
}
