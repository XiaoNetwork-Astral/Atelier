package me.bluefunny.atelier.mixin;

import java.util.Map;
import java.util.UUID;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.ServerStatsCounter;

@Mixin(PlayerList.class)
public interface ScratchPlayerData {
    @Accessor("stats")
    Map<UUID, ServerStatsCounter> atelier$stats();

    @Accessor("advancements")
    Map<UUID, PlayerAdvancements> atelier$advancements();
}
