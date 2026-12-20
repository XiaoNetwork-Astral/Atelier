package me.bluefunny.atelier.server;

import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** Optional permissions providers. Never promote an explicit denial or a provider failure to an OP grant. */
final class ScratchPermission {
    static final String NODE = "atelier.scratch.manage";
    private static boolean warned;
    private ScratchPermission() {
    }
    static boolean allowed(ServerPlayer player) {
        return allowed(player, NODE, 4);
    }
    static boolean allowed(ServerPlayer player, String permission, int level) {
        try {
            return decide(node(player, permission), player.getPermissionLevel() >= level ||
                    player.level().getServer().isSingleplayerOwner(player.getGameProfile()));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            if (!warned) {
                warned = true;
                LoggerFactory.getLogger("Atelier").warn("Could not verify {}", permission, ex);
            }
            return false;
        }
    }
    static boolean decide(String result, boolean vanilla) {
        return result.equals("TRUE") || (result.equals("DEFAULT") || result.equals("UNDEFINED")) && vanilla;
    }
    private static String node(ServerPlayer player, String permission) throws ReflectiveOperationException {
        var loader = FabricLoader.getInstance();
        if (loader.isModLoaded("luckperms")) {
            String api = "net.luckperms.api.";
            var lp = Class.forName(api + "LuckPermsProvider").getMethod("get").invoke(null);
            var manager = Class.forName(api + "LuckPerms").getMethod("getUserManager").invoke(lp);
            var user = Class.forName(api + "model.user.UserManager").getMethod("getUser", UUID.class).invoke(manager,
                    player.getUUID());
            if (user == null)
                return "FALSE";
            var cache = Class.forName(api + "model.PermissionHolder").getMethod("getCachedData").invoke(user);
            var data = Class.forName(api + "cacheddata.CachedDataManager").getMethod("getPermissionData").invoke(cache);
            var value = Class.forName(api + "cacheddata.CachedPermissionData")
                    .getMethod("checkPermission", String.class).invoke(data, permission);
            return ((Enum<?>) value).name();
        }
        if (loader.isModLoaded("fabric-permissions-api-v0")) {
            var value = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions")
                    .getMethod("getPermissionValue", Entity.class, String.class).invoke(null, player, permission);
            return ((Enum<?>) value).name();
        }
        return "UNDEFINED";
    }
}
