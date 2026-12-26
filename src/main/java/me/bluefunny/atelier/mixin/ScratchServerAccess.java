package me.bluefunny.atelier.mixin;

import java.util.Map;
import java.util.concurrent.Executor;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

@Mixin(MinecraftServer.class)
public interface ScratchServerAccess {
    @Accessor("levels")
    Map<ResourceKey<Level>, ServerLevel> atelier$levels();

    @Accessor("executor")
    Executor atelier$executor();
}
