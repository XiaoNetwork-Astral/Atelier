package me.bluefunny.atelier.server;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;

import me.bluefunny.atelier.protocol.Values;

/** A player-only request, separate from the model tool catalog. */
final class SelectionVisit {
    private static final int LOAD_WAIT = 60;
    private static final int MAX_LOADING = 4;
    private static final int MAX_COLUMNS = 24;
    private static final TicketType<UUID> LOAD_TICKET = TicketType.create("atelier_selection_visit", UUID::compareTo,
            LOAD_WAIT + 101);
    private final Map<UUID, Pending> pending = new HashMap<>();

    static final class PermissionPending extends IllegalStateException {
        PermissionPending() {
            super("Selection visit permission could not be verified.");
        }
    }

    private static void requirePermission(ServerPlayer player) {
        var permission = AtelierPermission.SELECTION_TELEPORT.decision(player)
                .and(WorkOrigin.axiomDecision(player, AxiomPermission.PLAYER_TELEPORT));
        switch (permission) {
            case DENIED -> throw new IllegalStateException("permission");
            case UNAVAILABLE -> throw new PermissionPending();
            case ALLOWED -> {
            }
        }
    }

    private static void requireState(ServerPlayer player) {
        if (!player.isAlive()) {
            throw new IllegalStateException("dead");
        }
        if (player.isPassenger()) {
            throw new IllegalStateException("riding");
        }
        if (player.isSleeping()) {
            throw new IllegalStateException("sleeping");
        }
        if (player.isChangingDimension()) {
            throw new IllegalStateException("visit_pending");
        }
    }

    CompletableFuture<JsonObject> request(ServerPlayer player, Supplier<CompletableFuture<JsonObject>> attempt) {
        var visit = new Pending(player, attempt);
        if (pending.putIfAbsent(player.getUUID(), visit) != null) {
            throw new IllegalStateException("visit_pending");
        }
        return visit.start();
    }

    void tick(MinecraftServer server) {
        if (!pending.isEmpty()) {
            for (var visit : List.copyOf(pending.values())) {
                visit.tick(server);
            }
        }
    }

    void disconnect(ServerPlayer player) {
        var visit = pending.get(player.getUUID());
        if (visit != null && visit.player == player) {
            visit.finishLoading();
        }
    }

    void stop() {
        for (var visit : List.copyOf(pending.values())) {
            visit.finishLoading();
        }
    }

    private record Column(ServerLevel level, ChunkPos pos) {
        boolean loaded() {
            return level.getChunkSource().getChunkNow(pos.x, pos.z) != null;
        }
    }

    private static final class Cold extends IllegalStateException {
        private final Set<Column> columns;

        Cold(Set<Column> columns) {
            super("unsafe");
            this.columns = columns;
        }
    }

    private final class Pending {
        private final ServerPlayer player;
        private final ServerLevel source;
        private final Supplier<CompletableFuture<JsonObject>> attempt;
        private final CompletableFuture<JsonObject> result = new CompletableFuture<>();
        private Set<Column> columns;
        private long deadline;
        private boolean retrying;

        Pending(ServerPlayer player, Supplier<CompletableFuture<JsonObject>> attempt) {
            this.player = player;
            this.source = player.serverLevel();
            this.attempt = attempt;
        }

        CompletableFuture<JsonObject> start() {
            var completion = result.whenComplete((reply, failure) -> {
                pending.remove(player.getUUID(), this);
                if (columns != null) {
                    for (var column : columns) {
                        column.level.getChunkSource().removeRegionTicket(LOAD_TICKET, column.pos, 0, player.getUUID());
                    }
                }
            });
            run();
            return completion;
        }

        private void run() {
            CompletableFuture<JsonObject> next;
            try {
                next = attempt.get();
            } catch (RuntimeException failure) {
                next = CompletableFuture.failedFuture(failure);
            }
            next.whenComplete((reply, failure) -> {
                if (failure == null) {
                    result.complete(reply);
                    return;
                }
                while (failure instanceof CompletionException && failure.getCause() != null) {
                    failure = failure.getCause();
                }
                if (failure instanceof Cold cold && !retrying) {
                    try {
                        load(cold);
                    } catch (RuntimeException refused) {
                        result.completeExceptionally(refused);
                    }
                } else {
                    result.completeExceptionally(failure);
                }
            });
        }

        private void load(Cold cold) {
            if (pending.values().stream().filter(visit -> visit.columns != null).count() >= MAX_LOADING) {
                throw new IllegalStateException("visit_pending");
            }
            columns = cold.columns;
            deadline = (long) source.getServer().getTickCount() + LOAD_WAIT;
            for (var column : columns) {
                column.level.getChunkSource().addRegionTicket(LOAD_TICKET, column.pos, 0, player.getUUID());
            }
        }

        void tick(MinecraftServer server) {
            if (columns == null || retrying) {
                return;
            }
            try {
                if (player.hasDisconnected() || server.getPlayerList().getPlayer(player.getUUID()) != player
                        || player.serverLevel() != source
                        || columns.stream().anyMatch(c -> server.getLevel(c.level.dimension()) != c.level)) {
                    throw new IllegalStateException("dimension");
                }
                requirePermission(player);
                requireState(player);
                if (server.getTickCount() >= deadline || columns.stream().allMatch(Column::loaded)) {
                    // Managed visits must ask the owner to validate the same selection again before moving.
                    retrying = true;
                    run();
                }
            } catch (RuntimeException refused) {
                result.completeExceptionally(refused);
            }
        }

        void finishLoading() {
            if (columns != null && !retrying) {
                result.completeExceptionally(new IllegalStateException("visit_pending"));
            }
        }
    }

    static JsonObject teleport(ServerPlayer player, JsonObject args) {
        requirePermission(player);
        requireState(player);

        var source = player.serverLevel();
        var server = source.getServer();
        var key = ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(Values.required(args, "dimension")));
        var level = server.getLevel(key);
        if (ScratchSpace.isScratch(key) || level == null || !player.canChangeDimensions(source, level)) {
            throw new IllegalStateException("dimension");
        }
        var box = Values.box(args);
        if (!level.isInWorldBounds(box.min()) || !level.isInWorldBounds(box.max())) {
            throw new IllegalStateException("bounds");
        }

        var home = WorkOrigin.level(player);
        var saved = source == home ? null : WorkOrigin.saved(player);
        var abilities = player.getAbilities();
        boolean hovering = saved == null
                ? player.isSpectator() || abilities.mayfly && abilities.flying
                : saved.hovering();
        boolean noClip = saved == null && (player.isSpectator() || player.noPhysics);
        var center = box.aabb().getCenter();
        int x = Mth.floor(center.x);
        int z = Mth.floor(center.z);
        int y = hovering ? Mth.floor(center.y) : box.min().getY();
        var sides = List.of(new BlockPos(x, y, box.min().getZ() - 3),
                new BlockPos(x, y, box.max().getZ() + 3),
                new BlockPos(box.min().getX() - 3, y, z),
                new BlockPos(box.max().getX() + 3, y, z),
                new BlockPos(x, box.max().getY() + 1, z));
        var search = new Search(player, level, hovering, noClip);
        Column coldHome = null;
        if (source != home) {
            var homeColumn = new Column(home, new ChunkPos(BlockPos.containing(WorkOrigin.eye(player))));
            if (!homeColumn.loaded()) {
                coldHome = homeColumn;
            }
        }
        var landing = search.find(sides);
        if (landing == null) {
            if (coldHome == null && search.cold.isEmpty()) {
                throw new IllegalStateException("unsafe");
            }
            var columns = new LinkedHashSet<Column>();
            if (coldHome != null) {
                columns.add(coldHome);
            }
            for (var chunks = search.cold.iterator(); chunks.hasNext();) {
                columns.add(new Column(level, new ChunkPos(chunks.nextLong())));
            }
            throw new Cold(columns);
        }
        if (coldHome != null) {
            throw new Cold(Set.of(coldHome));
        }

        if (source != home) {
            try {
                WorkOrigin.beforeTeleport(player);
            } catch (IllegalStateException unfinished) {
                throw new IllegalStateException("visit_pending", unfinished);
            }
            requirePermission(player);
            if (!player.canChangeDimensions(player.serverLevel(), level)) {
                throw new IllegalStateException("dimension");
            }
        }

        double dx = center.x - landing.x;
        double dz = center.z - landing.z;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.toDegrees(Math.atan2(landing.y + player.getEyeHeight() - center.y,
                Math.hypot(dx, dz)));
        if (!player.teleportTo(level, landing.x, landing.y, landing.z, Set.of(), yaw, pitch)) {
            throw new IllegalStateException("dimension");
        }
        player.resetFallDistance();
        player.setDeltaMovement(Vec3.ZERO);
        if (hovering && !abilities.flying && abilities.mayfly) {
            abilities.flying = true;
            player.onUpdateAbilities();
        }
        var reply = new JsonObject();
        reply.addProperty("visited", true);
        return reply;
    }

    private static final class Search {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final boolean hovering;
        private final boolean noClip;
        private final EntityDimensions body;
        private final CollisionContext context;
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private final LongLinkedOpenHashSet cold = new LongLinkedOpenHashSet();

        Search(ServerPlayer player, ServerLevel level, boolean hovering, boolean noClip) {
            this.player = player;
            this.level = level;
            this.hovering = hovering;
            this.noClip = noClip;
            body = player.getDimensions(Pose.STANDING);
            context = CollisionContext.of(player);
        }

        Vec3 find(List<BlockPos> sides) {
            for (int ring = 0; ring <= 8; ring++) {
                for (var side : sides) {
                    for (int dx = -ring; dx <= ring; dx++) {
                        for (int dz = -ring; dz <= ring; dz++) {
                            if (Math.max(Math.abs(dx), Math.abs(dz)) == ring) {
                                var landing = column(side.getX() + dx, side.getZ() + dz, side.getY(), ring);
                                if (landing != null) {
                                    return landing;
                                }
                            }
                        }
                    }
                }
            }
            return null;
        }

        private Vec3 column(int x, int z, int base, int ring) {
            var border = level.getWorldBorder();
            double halfWidth = body.width() * .5;
            if (x + .5 - halfWidth < border.getMinX() || x + .5 + halfWidth > border.getMaxX()
                    || z + .5 - halfWidth < border.getMinZ() || z + .5 + halfWidth > border.getMaxZ()) {
                return null;
            }
            int margin = 1 + Mth.ceil(halfWidth - .5);
            boolean loaded = true;
            for (int cx = (x - margin) >> 4; cx <= (x + margin) >> 4; cx++) {
                for (int cz = (z - margin) >> 4; cz <= (z + margin) >> 4; cz++) {
                    if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                        loaded = false;
                        if (cold.size() < MAX_COLUMNS) {
                            cold.add(ChunkPos.asLong(cx, cz));
                        }
                    }
                }
            }
            if (!loaded) {
                return null;
            }
            LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
            int vertical = ring <= 2 ? 12 : 3;
            for (int dy = 0; dy <= vertical; dy++) {
                var landing = landing(chunk, x, base + dy, z);
                if (landing != null) {
                    return landing;
                }
                if (dy != 0) {
                    landing = landing(chunk, x, base - dy, z);
                    if (landing != null) {
                        return landing;
                    }
                }
            }
            int surface = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
            int distance = Math.abs(surface - base);
            return distance > vertical && distance <= 24 ? landing(chunk, x, surface, z) : null;
        }

        private Vec3 landing(LevelChunk chunk, int x, int y, int z) {
            if (!level.isInWorldBounds(pos.set(x, y, z))) {
                return null;
            }
            var state = chunk.getBlockState(pos);
            if (!state.isAir() && (hazardous(state) || state.isCollisionShapeFullBlock(level, pos))) {
                return null;
            }
            double feet = y;
            if (!hovering) {
                if (y <= level.getMinBuildHeight()) {
                    return null;
                }
                pos.setY(y - 1);
                var floor = chunk.getBlockState(pos);
                if (floor.isAir() || hazardous(floor)) {
                    return null;
                }
                var shape = floor.getCollisionShape(level, pos, context);
                double height = shape.max(Direction.Axis.Y, .5, .5);
                if (!Double.isFinite(height) || height <= 0 || height > 1) {
                    return null;
                }
                feet = y - 1 + height;
            }
            var bounds = body.makeBoundingBox(x + .5, feet, z + .5);
            if (bounds.maxY > level.getMaxBuildHeight() || affectsBody(bounds)
                    || !(noClip ? level.noBlockCollision(null, bounds) : level.noCollision(player, bounds))) {
                return null;
            }
            return new Vec3(x + .5, feet, z + .5);
        }

        private boolean affectsBody(AABB bounds) {
            for (var cell : BlockPos.betweenClosed(Mth.floor(bounds.minX), Mth.floor(bounds.minY),
                    Mth.floor(bounds.minZ), Mth.floor(Math.nextDown(bounds.maxX)),
                    Mth.floor(Math.nextDown(bounds.maxY)),
                    Mth.floor(Math.nextDown(bounds.maxZ)))) {
                if (hazardous(level.getBlockState(cell))) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean hazardous(BlockState state) {
        return !state.isAir() && (!state.getFluidState().isEmpty() || state.is(BlockTags.FIRE)
                || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.CACTUS) || state.is(Blocks.CAMPFIRE)
                || state.is(Blocks.SOUL_CAMPFIRE) || state.is(Blocks.POWDER_SNOW) || state.is(Blocks.POINTED_DRIPSTONE)
                || state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.WITHER_ROSE)
                || state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY));
    }
}
