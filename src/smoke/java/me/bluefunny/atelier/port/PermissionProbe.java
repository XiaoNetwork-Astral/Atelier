package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.util.UUID;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.level.GameType;

import me.bluefunny.atelier.server.AtelierPermission;

final class PermissionProbe {
    private PermissionProbe() {
    }

    static boolean integrated(MinecraftServer server, UUID localPlayer) {
        requireFallback(server);
        var players = server.getPlayerList();
        var owner = players.getPlayer(localPlayer);
        require(players.getPlayers().size() == 1 && owner != null && !owner.hasDisconnected(),
                "Expected only the connected local player");
        require(server.isSingleplayerOwner(new NameAndId(owner.getGameProfile())),
                "The connected local player is not the integrated server owner");
        var original = owner.gameMode.getGameModeForPlayer();
        require(original == GameType.CREATIVE, "Expected the disposable creative world");
        var abilities = owner.getAbilities().pack();
        boolean flying = owner.getAbilities().flying;
        try {
            checkOwnerMode(owner, GameType.SURVIVAL);
            checkOwnerMode(owner, GameType.SPECTATOR);
        } finally {
            if (owner.gameMode.getGameModeForPlayer() != original) {
                require(owner.setGameMode(original), "Could not restore the owner's game mode");
            }
            owner.getAbilities().apply(abilities);
            owner.onUpdateAbilities();
        }
        return flying;
    }

    private static void checkOwnerMode(ServerPlayer owner, GameType mode) {
        require(owner.setGameMode(mode) && owner.gameMode.getGameModeForPlayer() == mode,
                "Could not enter " + mode);
        for (var right : AtelierPermission.values()) {
            require(right.allowed(owner), "Integrated owner denied Atelier " + right + " in " + mode);
        }
    }

    static void dedicated(MinecraftServer server, ServerPlayer builder, ServerPlayer observer) {
        requireFallback(server);
        require(!builder.hasDisconnected() && !observer.hasDisconnected()
                && !builder.getUUID().equals(observer.getUUID()), "Expected two independently connected players");
        require(!server.isSingleplayerOwner(new NameAndId(builder.getGameProfile()))
                && !server.isSingleplayerOwner(new NameAndId(observer.getGameProfile())),
                "A dedicated peer was treated as the integrated owner");
        require(builder.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(4)))
                && !observer.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(1))),
                "Expected full operator authority for the builder and no operator authority for the observer");
        require(AtelierPermission.USE.allowed(observer) && AtelierPermission.READ.allowed(observer),
                "Expected the observer to retain ordinary Atelier access");
        for (var right : new AtelierPermission[]{AtelierPermission.SELECTION_MANAGE,
                AtelierPermission.SELECTION_CONFIGURE, AtelierPermission.SCRATCH_MANAGE,
                AtelierPermission.SCRATCH_CONFIGURE, AtelierPermission.NBT_CONFIGURE}) {
            require(right.allowed(builder), "Dedicated operator denied Atelier " + right);
            require(!right.allowed(observer), "Dedicated guest granted Atelier " + right);
        }
    }

    private static void requireFallback(MinecraftServer server) {
        require(server.isSameThread(), "Expected live permission checks on the server thread");
        require(!FabricLoader.getInstance().isModLoaded("luckperms"), "Expected no external permission manager");
    }
}
