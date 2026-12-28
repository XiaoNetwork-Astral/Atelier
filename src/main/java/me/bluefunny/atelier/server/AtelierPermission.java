package me.bluefunny.atelier.server;

import java.util.UUID;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.LoggerFactory;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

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
        if (player == null || player.hasDisconnected() || !WorkOrigin.permits(player, this)) {
            return false;
        }
        try {
            String result = check(player, node, WorkOrigin.permissionContext(player));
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

    private static final Object UNAVAILABLE = new Object();

    static Object capture(ServerPlayer player) {
        try {
            return Binding.CHECK.context(player);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            return UNAVAILABLE;
        }
    }

    private static String check(ServerPlayer player, String node, Object context) throws ReflectiveOperationException {
        return context == UNAVAILABLE ? "FALSE" : Binding.CHECK.get(player, node, context);
    }

    static boolean gameMaster(ServerPlayer player) {
        return player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    static boolean allowsOriginal(ServerPlayer player, AxiomPermission permission, Object context) {
        if (context == UNAVAILABLE) {
            return false;
        }
        if (context == null) {
            return AxiomServer.hasPermission(player, permission);
        }
        if (gameMaster(player)) {
            return true;
        }
        try {
            // Axiom caches permissions for the current dimension. Apply its inheritance rules at the work site.
            if ("TRUE".equals(check(player, AxiomPermission.ALL.getPermissionNode(), context))) {
                return true;
            }
            for (var key = permission; key != null; key = key.parent) {
                String result = check(player, key.getPermissionNode(), context);
                if ("FALSE".equals(result) || "TRUE".equals(result)) {
                    return "TRUE".equals(result);
                }
            }
            return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            return false;
        }
    }

    private record Place(ServerLevel level, Vec3 position) {
    }

    // Resolve optional API methods once. Keep the original context, never cached permission results.
    private interface Binding {
        Binding CHECK = connect();

        String get(ServerPlayer player, String node, Object context) throws ReflectiveOperationException;

        default Object context(ServerPlayer player) throws ReflectiveOperationException {
            return null;
        }

        private static Binding connect() {
            var loader = FabricLoader.getInstance();
            try {
                if (loader.isModLoaded("luckperms")) {
                    String api = "net.luckperms.api.";
                    var provider = Class.forName(api + "LuckPermsProvider").getMethod("get");
                    var manager = Class.forName(api + "LuckPerms").getMethod("getUserManager");
                    var find = Class.forName(api + "model.user.UserManager").getMethod("getUser", UUID.class);
                    var cache = Class.forName(api + "model.PermissionHolder").getMethod("getCachedData");
                    var options = Class.forName(api + "model.PermissionHolder").getMethod("getQueryOptions");
                    var data = Class.forName(api + "cacheddata.CachedDataManager")
                            .getMethod("getPermissionData", Class.forName(api + "query.QueryOptions"));
                    var check = Class.forName(api + "cacheddata.CachedPermissionData")
                            .getMethod("checkPermission", String.class);
                    return new Binding() {
                        private Object user(ServerPlayer player) throws ReflectiveOperationException {
                            return find.invoke(manager.invoke(provider.invoke(null)), player.getUUID());
                        }

                        @Override
                        public Object context(ServerPlayer player) throws ReflectiveOperationException {
                            var holder = user(player);
                            return holder == null ? UNAVAILABLE : options.invoke(holder);
                        }

                        @Override
                        public String get(ServerPlayer player, String node, Object context)
                                throws ReflectiveOperationException {
                            var holder = user(player);
                            if (holder == null) {
                                return "FALSE";
                            }
                            var query = context == null ? options.invoke(holder) : context;
                            var permissions = data.invoke(cache.invoke(holder), query);
                            return ((Enum<?>) check.invoke(permissions, node)).name();
                        }
                    };
                }
                if (loader.isModLoaded("fabric-permissions-api-v0")) {
                    var permissions = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions");
                    var check = permissions.getMethod("getPermissionValue", Entity.class, String.class);
                    var at = permissions.getMethod("getPermissionValue", CommandSourceStack.class, String.class);
                    return new Binding() {
                        @Override
                        public Object context(ServerPlayer player) {
                            return new Place(WorkOrigin.level(player), player.position());
                        }

                        @Override
                        public String get(ServerPlayer player, String node, Object context)
                                throws ReflectiveOperationException {
                            if (context instanceof Place home) {
                                var source = player.createCommandSourceStack().withLevel(home.level())
                                        .withPosition(home.position());
                                return ((Enum<?>) at.invoke(null, source, node)).name();
                            }
                            return ((Enum<?>) check.invoke(null, player, node)).name();
                        }
                    };
                }

                return (player, node, context) -> "UNDEFINED";
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                LoggerFactory.getLogger("Atelier").warn("Permission provider unavailable", ex);
                return (player, node, context) -> "FALSE";
            }
        }
    }
}
