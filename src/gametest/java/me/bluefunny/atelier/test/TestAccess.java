package me.bluefunny.atelier.test;

import java.util.UUID;

import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.server.level.ServerPlayer;

public final class TestAccess {
    private TestAccess() {
    }

    private record Denial(UUID player, AxiomPermission permission) {
    }

    private static volatile Denial active;

    public static void deny(ServerPlayer player, AxiomPermission permission) {
        active = new Denial(player.getUUID(), permission);
    }

    public static void restore() {
        active = null;
    }

    public static boolean denied(ServerPlayer player, AxiomPermission permission) {
        var current = active;
        return current != null && current.permission() == permission && current.player().equals(player.getUUID());
    }
}
