package me.bluefunny.atelier.server;

import java.util.UUID;

import com.mojang.authlib.GameProfile;
import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.LoggerFactory;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** An explicit node overrides the vanilla fallback, never the underlying Axiom checks. */
public enum AtelierPermission {
    USE("use"),
    READ("read"),
    BUILD("build"),
    ENTITY_EDIT("entity.edit", 2),
    ANNOTATION_SHARE("annotation.share", 2),
    SELECTION_TELEPORT("selection.teleport"),
    SCRATCH_USE("scratch.use"),
    SCRATCH_VISIT("scratch.visit"),
    STRUCTURE_EXPORT("structure.export"),
    STRUCTURE_IMPORT("structure.import"),
    STRUCTURE_CONTENTS("structure.contents", 2),
    STRUCTURE_SHARE("structure.share", 2),
    SELECTION_MANAGE("selection.manage", 4),
    SELECTION_CONFIGURE("selection.configure", 4),
    SCRATCH_MANAGE("scratch.manage", 4),
    SCRATCH_CONFIGURE("scratch.configure", 4),
    NBT_CONFIGURE("nbt.configure", 4),
    NBT_EDIT("nbt.edit", 2);

    public enum Decision {
        ALLOWED,
        DENIED,
        UNAVAILABLE;

        public Decision and(Decision other) {
            if (this == DENIED || other == DENIED) {
                return DENIED;
            }
            return this == UNAVAILABLE || other == UNAVAILABLE ? UNAVAILABLE : ALLOWED;
        }

        static Decision of(boolean allowed) {
            return allowed ? ALLOWED : DENIED;
        }
    }

    enum ProviderState {
        TRUE,
        FALSE,
        DEFAULT,
        UNDEFINED,
        ABSENT,
        UNAVAILABLE;

        private static ProviderState reported(Object value) {
            return valueOf(((Enum<?>) value).name());
        }
    }

    final String node;
    private final int level;
    private static boolean warned;
    private static final Object UNAVAILABLE_CONTEXT = new Object();

    AtelierPermission(String name) {
        this(name, 0);
    }

    AtelierPermission(String name, int level) {
        node = "atelier." + name;
        this.level = level;
    }

    public boolean allowed(ServerPlayer player) {
        return decision(player) == Decision.ALLOWED;
    }

    public Decision decision(ServerPlayer player) {
        return WorkOrigin.atelierDecision(player, this);
    }

    Decision decisionAt(ServerPlayer player, Object context) {
        return decisionAt(player, context, Binding.CHECK);
    }

    Decision decisionAt(ServerPlayer player, Object context, Binding binding) {
        if (context == UNAVAILABLE_CONTEXT) {
            return Decision.UNAVAILABLE;
        }
        try {
            return resolve(binding.get(player, node, context), player.serverLevel().getServer(),
                    player.getGameProfile());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            return unavailable(node, error);
        }
    }

    Decision resolve(ProviderState state, MinecraftServer server, GameProfile profile) {
        return switch (state) {
            case TRUE -> Decision.ALLOWED;
            // Only Fabric DEFAULT and an absent API leave the decision to the server.
            case FALSE, UNDEFINED -> Decision.DENIED;
            case DEFAULT, ABSENT -> Decision.of(
                    level == 0 || server.isSingleplayerOwner(profile)
                            || server.getProfilePermissions(profile) >= level);
            case UNAVAILABLE -> Decision.UNAVAILABLE;
        };
    }

    static Object capture(ServerPlayer player) {
        try {
            return Binding.CHECK.context(player);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            unavailable("original work context", error);
            return UNAVAILABLE_CONTEXT;
        }
    }

    static Decision unavailable(String node, Throwable error) {
        if (!warned) {
            warned = true;
            LoggerFactory.getLogger("Atelier").warn("[Atelier] Could not verify {}", node, error);
        }
        return Decision.UNAVAILABLE;
    }

    static boolean gameMaster(ServerPlayer player) {
        return player.hasPermissions(2);
    }

    static Decision originalAxiomDecision(ServerPlayer player, AxiomPermission permission, Object context) {
        if (context == UNAVAILABLE_CONTEXT) {
            return Decision.UNAVAILABLE;
        }
        try {
            if (context == null) {
                return Decision.of(AxiomServer.hasPermission(player, permission));
            }
            if (gameMaster(player)) {
                return Decision.ALLOWED;
            }
            // Axiom caches permissions for the camera dimension. Apply native inheritance at home.
            var all = Binding.CHECK.get(player, AxiomPermission.ALL.getPermissionNode(), context);
            if (all == ProviderState.TRUE) {
                return Decision.ALLOWED;
            }
            if (all == ProviderState.UNAVAILABLE) {
                return Decision.UNAVAILABLE;
            }
            for (var key = permission; key != null; key = key.parent) {
                var result = Binding.CHECK.get(player, key.getPermissionNode(), context);
                if (result == ProviderState.TRUE || result == ProviderState.FALSE) {
                    return Decision.of(result == ProviderState.TRUE);
                }
                if (result == ProviderState.UNAVAILABLE) {
                    return Decision.UNAVAILABLE;
                }
            }
            return Decision.DENIED;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            return unavailable(permission.getPermissionNode(), error);
        }
    }

    private record Place(ServerLevel level, Vec3 position) {
    }

    // Resolve optional API methods once. Keep the original context, never cached permission results.
    interface Binding {
        Binding CHECK = connect(FabricLoader.getInstance().isModLoaded("luckperms"),
                FabricLoader.getInstance().isModLoaded("fabric-permissions-api-v0"));

        ProviderState get(ServerPlayer player, String node, Object context) throws ReflectiveOperationException;

        default Object context(ServerPlayer player) throws ReflectiveOperationException {
            return null;
        }

        static Binding connect(boolean managed, boolean fabricApi) {
            try {
                if (managed) {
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
                            return holder == null ? UNAVAILABLE_CONTEXT : options.invoke(holder);
                        }

                        @Override
                        public ProviderState get(ServerPlayer player, String node, Object context)
                                throws ReflectiveOperationException {
                            if (context == UNAVAILABLE_CONTEXT) {
                                return ProviderState.UNAVAILABLE;
                            }
                            var holder = user(player);
                            if (holder == null) {
                                return ProviderState.UNAVAILABLE;
                            }
                            var query = context == null ? options.invoke(holder) : context;
                            var permissions = data.invoke(cache.invoke(holder), query);
                            return ProviderState.reported(check.invoke(permissions, node));
                        }
                    };
                }
                if (fabricApi) {
                    var permissions = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions");
                    var check = permissions.getMethod("getPermissionValue", SharedSuggestionProvider.class,
                            String.class);
                    return new Binding() {
                        @Override
                        public Object context(ServerPlayer player) {
                            return new Place(player.serverLevel(), player.position());
                        }

                        @Override
                        public ProviderState get(ServerPlayer player, String node, Object context)
                                throws ReflectiveOperationException {
                            var source = player.createCommandSourceStack();
                            if (context instanceof Place home) {
                                source = source.withLevel(home.level()).withPosition(home.position());
                            }
                            return ProviderState.reported(check.invoke(null, source, node));
                        }
                    };
                }

                return (player, node, context) -> ProviderState.ABSENT;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                unavailable("permission provider", error);
                return (player, node, context) -> ProviderState.UNAVAILABLE;
            }
        }
    }
}
