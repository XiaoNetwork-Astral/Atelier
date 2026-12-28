package me.bluefunny.atelier.test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.moulberry.axiom.hooks.MinecraftServerExt;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.server.level.ServerPlayer;

public final class TestAccess {
    private TestAccess() {
    }

    public interface Credits {
        int atelier$credits(UUID id);
    }

    static int credits(ServerPlayer player) {
        var axiom = ((MinecraftServerExt) player.level().getServer()).axiom$getAxiomServer();
        return ((Credits) axiom).atelier$credits(player.getUUID());
    }

    private record Denial(UUID player, AxiomPermission permission) {
    }

    private static final Map<UUID, Integer> ACTIVATIONS = new HashMap<>();

    public static void activated(ServerPlayer player) {
        ACTIVATIONS.merge(player.getUUID(), 1, Integer::sum);
    }

    static int activations(ServerPlayer player) {
        return ACTIVATIONS.getOrDefault(player.getUUID(), 0);
    }

    private static volatile Denial active;
    private static volatile UUID waiting;
    private static volatile UUID camera;

    public static void deny(ServerPlayer player, AxiomPermission permission) {
        active = new Denial(player.getUUID(), permission);
    }

    public static void delayHandshake(ServerPlayer player) {
        waiting = player.getUUID();
        active = null;
    }

    public static boolean waiting(ServerPlayer player) {
        return player.getUUID().equals(waiting);
    }

    public static void retainCameraGrants(ServerPlayer player) {
        camera = player.getUUID();
    }

    public static boolean cachedGrant(ServerPlayer player, AxiomPermission permission) {
        return (permission == AxiomPermission.USE || permission == AxiomPermission.BUILD_SECTION
                || permission == AxiomPermission.PLAYER_TELEPORT) && player.getUUID().equals(camera);
    }

    public static void restore() {
        active = null;
        waiting = null;
        camera = null;
    }

    public static boolean denied(ServerPlayer player, AxiomPermission permission) {
        var current = active;
        return current != null && current.permission() == permission && current.player().equals(player.getUUID());
    }
}
