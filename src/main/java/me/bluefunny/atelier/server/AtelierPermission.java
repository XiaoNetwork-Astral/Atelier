package me.bluefunny.atelier.server;

import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.entity.Entity;

/** An explicit node overrides the vanilla fallback, never the underlying Axiom checks. */
public enum AtelierPermission {
    USE("use"),
    READ("read"),
    BUILD("build"),
    SELECTION_TELEPORT("selection.teleport"),
    SCRATCH_USE("scratch.use"),
    SCRATCH_VISIT("scratch.visit"),
    STRUCTURE_EXPORT("structure.export"),
    STRUCTURE_IMPORT("structure.import"),
    STRUCTURE_CONTENTS("structure.contents", 2),
    SELECTION_MANAGE("selection.manage", 4),
    SELECTION_CONFIGURE("selection.configure", 4),
    SCRATCH_MANAGE("scratch.manage", 4),
    SCRATCH_CONFIGURE("scratch.configure", 4),
    NBT_CONFIGURE("nbt.configure", 4),
    NBT_EDIT("nbt.edit", 2);

    final String node;
    final int level;
    private static boolean warned;

    AtelierPermission(String name) {
        this(name, 0);
    }

    AtelierPermission(String name, int level) {
        node = "atelier." + name;
        this.level = level;
    }

    public boolean allowed(ServerPlayer player) {
        if (player == null || player.hasDisconnected()) {
            return false;
        }
        try {
            String result = Binding.CHECK.get(player, node);
            return decide(result, level == 0 || player.permissions().hasPermission(
                    new Permission.HasCommandLevel(
                            PermissionLevel.byId(level)))
                    || player.level().getServer().isSingleplayerOwner(
                            new NameAndId(player.getGameProfile())));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            if (!warned) {
                warned = true;
                LoggerFactory.getLogger("Atelier").warn("Could not verify {}", node, ex);
            }

            return false;
        }
    }

    static boolean decide(String result, boolean vanilla) {
        return "TRUE".equals(result) || ("DEFAULT".equals(result) || "UNDEFINED".equals(result)) && vanilla;
    }

    // Resolve optional API methods once. Always read the player's current context and grants.
    private interface Binding {
        Binding CHECK = connect();

        String get(ServerPlayer player, String node) throws ReflectiveOperationException;

        private static Binding connect() {
            var loader = FabricLoader.getInstance();
            try {
                if (loader.isModLoaded("luckperms")) {
                    String api = "net.luckperms.api.";
                    var provider = Class.forName(api + "LuckPermsProvider").getMethod("get");
                    var manager = Class.forName(api + "LuckPerms").getMethod("getUserManager");
                    var find = Class.forName(api + "model.user.UserManager").getMethod("getUser", UUID.class);
                    var cache = Class.forName(api + "model.PermissionHolder").getMethod("getCachedData");
                    var data = Class.forName(api + "cacheddata.CachedDataManager").getMethod("getPermissionData");
                    var check = Class.forName(api + "cacheddata.CachedPermissionData")
                            .getMethod("checkPermission", String.class);
                    return (player, node) -> {
                        var user = find.invoke(manager.invoke(provider.invoke(null)), player.getUUID());
                        if (user == null) {
                            return "FALSE";
                        }

                        return ((Enum<?>) check.invoke(data.invoke(cache.invoke(user)), node)).name();
                    };
                }
                if (loader.isModLoaded("fabric-permissions-api-v0")) {
                    var check = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions")
                            .getMethod("getPermissionValue", Entity.class, String.class);
                    return (player, node) -> ((Enum<?>) check.invoke(null, player, node)).name();
                }

                return (player, node) -> "UNDEFINED";
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                LoggerFactory.getLogger("Atelier").warn("Permission provider unavailable", ex);
                return (player, node) -> "FALSE";
            }
        }
    }
}
