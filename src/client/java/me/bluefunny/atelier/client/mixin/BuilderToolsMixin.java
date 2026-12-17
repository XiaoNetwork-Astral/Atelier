package me.bluefunny.atelier.client.mixin;

import java.util.ArrayList;
import java.util.List;

import com.moulberry.axiom.buildertools.BuilderTool;
import com.moulberry.axiom.buildertools.BuilderToolManager;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import me.bluefunny.atelier.client.ui.SelectionTool;

@Mixin(value = BuilderToolManager.class, remap = false)
abstract class BuilderToolsMixin {
    @Shadow
    @Final
    @Mutable
    private static List<BuilderTool> tools;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void atelier$append(CallbackInfo ci) {
        var extended = new ArrayList<>(tools);
        extended.add(new SelectionTool());
        tools = List.copyOf(extended);
    }
}
