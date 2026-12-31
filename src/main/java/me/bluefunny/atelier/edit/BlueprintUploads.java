package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import me.bluefunny.atelier.protocol.BlueprintPath;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.WorkOrigin;

/** Pending shares belong to one workstation; only a complete upload is published. */
public final class BlueprintUploads {
    private static final int MAX_INCOMING = 4;
    private static final int MAX_RECENT = 16;
    private static final long IDLE_TICKS = 1200;
    private static final int MAX_PARTS = 2048;
    private static final int MAX_BLOCKS = 1 << 20;
    private static final int MAX_BYTES = 8 << 20;
    private static final Set<String> FIELDS = Set.of("shared", "revision", "size", "contents", "request",
            "conversation", "partAt", "partIndex", "lastPart", "data");

    private enum End {
        EXPIRED("The blueprint upload expired between pages"),
        STOPPED("The blueprint upload was stopped"),
        OWNER_CHANGED("The blueprint uploader or world changed"),
        ACCESS_REVOKED("Blueprint upload access was revoked"),
        REJECTED("The earlier blueprint page was rejected; start a new upload"),
        PUBLISHED("The blueprint upload already finished");

        final String message;

        End(String message) {
            this.message = message;
        }
    }

    private record Closed(End end, long expires) {
    }

    private record Header(String shared, long revision, BlockPos size, boolean contents, String conversation) {
        static Header read(JsonObject args) {
            for (String key : args.keySet()) {
                if (!FIELDS.contains(key)) {
                    throw new IllegalArgumentException("Unsupported blueprint upload field: " + key);
                }
            }
            String shared = BlueprintPath.check(Values.text(args, "shared", ""), false);
            long revision = Values.whole(args, "revision", 0);
            if (args.has("revision") && revision == 0) {
                throw new IllegalArgumentException("Blueprint revision must be positive");
            }
            var size = Values.point(args, "size");
            if (size.getX() <= 0 || size.getY() <= 0 || size.getZ() <= 0 || !packed(size.offset(-1, -1, -1))) {
                throw new IllegalArgumentException("Invalid blueprint dimensions");
            }
            if (!args.has("contents")) {
                throw new IllegalArgumentException("Missing blueprint contents flag");
            }
            return new Header(shared, revision, size, Values.flag(args, "contents", false),
                    Values.id(args, "conversation").toString());
        }
    }

    private static final class Upload {
        final ServerPlayer player;
        final ServerLevel level;
        final Header header;
        final List<BlueprintShelf.Page> pages = new ArrayList<>();
        final LongOpenHashSet seen = new LongOpenHashSet();
        final Bounds bounds = new Bounds();
        final Thumbnail thumbnail;
        int receivedBytes;
        int storedBytes;
        boolean carriesContents;
        long expires;

        Upload(ServerPlayer player, ServerLevel level, Header header) {
            this.player = player;
            this.level = level;
            this.header = header;
            thumbnail = new Thumbnail(header.size());
        }

        void append(Structures.DecodedPage page) {
            if (page.blocks().isEmpty()) {
                throw new IllegalArgumentException("A blueprint page must carry at least one block");
            }
            if (page.blocks().size() > MAX_BLOCKS - seen.size()) {
                throw new IllegalArgumentException("Blueprint exceeds 1048576 blocks");
            }
            if (page.compressedBytes() > MAX_BYTES - receivedBytes) {
                throw new IllegalArgumentException("Blueprint upload exceeds 8 MiB of compressed pages");
            }
            var size = header.size();
            var pageBounds = new Bounds();
            page.blocks().forEach((pos, image) -> {
                int x = pos.getX(), y = pos.getY(), z = pos.getZ();
                if (x < 0 || y < 0 || z < 0 || x >= size.getX() || y >= size.getY() || z >= size.getZ()) {
                    throw new IllegalArgumentException("Blueprint block is outside the declared dimensions");
                }
                // The dimensions already guarantee that every enclosed position is packable.
                if (!seen.add(pos.asLong())) {
                    throw new IllegalArgumentException("Duplicate block position across blueprint pages");
                }
                pageBounds.include(pos);
                thumbnail.include(pos, image.state());
            });
            var origin = pageBounds.min();
            byte[] bytes = Structures.encodeSharedPage(page, origin, pageBounds.size());
            if (bytes.length > MAX_BYTES - storedBytes) {
                throw new IllegalArgumentException("Normalized blueprint exceeds 8 MiB of compressed pages");
            }
            receivedBytes += page.compressedBytes();
            storedBytes += bytes.length;
            carriesContents |= page.contents();
            bounds.include(origin);
            bounds.include(pageBounds.max());
            pages.add(new BlueprintShelf.Page(origin, bytes));
        }
    }

    private final Map<UUID, Upload> incoming = new HashMap<>();
    private final LinkedHashMap<UUID, Closed> recent = new LinkedHashMap<>();

    public static void require(ServerPlayer player, JsonObject args) {
        Structures.require(AtelierPermission.STRUCTURE_SHARE.decision(player),
                "Blueprint sharing access is unavailable");
        Structures.ImportAccess.of(args).require(player);
    }

    public JsonObject receive(ServerPlayer player, JsonObject args) {
        UUID request = Values.id(args, "request");
        var level = WorkOrigin.level(player);
        long now = level.getGameTime();
        expire(now);
        discardOtherPlayers(player, level);
        var closed = recent.get(request);
        if (closed != null) {
            throw new IllegalArgumentException(closed.end().message);
        }
        var upload = incoming.get(request);
        boolean keep = false;
        End end = End.REJECTED;
        try {
            var header = Header.read(args);
            int part = Values.integer(args, "partIndex", -1, 0, MAX_PARTS - 1);
            if (!args.has("lastPart")) {
                throw new IllegalArgumentException("Missing blueprint lastPart flag");
            }
            boolean last = Values.flag(args, "lastPart", false);
            if (upload == null) {
                if (part != 0) {
                    throw new IllegalArgumentException("No active blueprint upload matches this page");
                }
                if (!last && incoming.size() >= MAX_INCOMING) {
                    throw new IllegalArgumentException("All four blueprint upload slots are occupied");
                }
            } else if (part != upload.pages.size() || !header.equals(upload.header)) {
                throw new IllegalArgumentException("Unexpected page index or metadata for this blueprint upload");
            }
            if (part == MAX_PARTS - 1 && !last) {
                throw new IllegalArgumentException("Blueprint exceeds 2048 pages");
            }
            var at = Values.point(args, "partAt");
            if (!packed(at)) {
                throw new IllegalArgumentException("Blueprint page origin is outside the packable coordinate range");
            }
            Structures.DecodedPage page;
            try {
                require(player, args);
                page = Structures.decode(player, args, at, true);
            } catch (Structures.AccessFailure failure) {
                keep = failure.code().equals("access_pending");
                end = End.ACCESS_REVOKED;
                throw failure;
            }
            if (upload == null) {
                upload = new Upload(player, level, header);
            }
            upload.append(page);
            if (!last) {
                upload.expires = now + IDLE_TICKS;
                incoming.put(request, upload);
                var result = new JsonObject();
                result.addProperty("received", true);
                result.addProperty("partIndex", part);
                keep = true;
                return result;
            }
            if (!upload.bounds.min().equals(BlockPos.ZERO) || !upload.bounds.size().equals(header.size())) {
                throw new IllegalArgumentException("Blueprint dimensions do not match the bounds of its blocks");
            }
            var result = BlueprintShelf.get(player).publish(player.getUUID(), header.shared(), header.revision(),
                    header.size(), upload.seen.size(), upload.carriesContents, upload.pages, upload.thumbnail.rows());
            end = End.PUBLISHED;
            result.addProperty("published", true);
            result.addProperty("request", request.toString());
            return result;
        } finally {
            if (!keep && upload != null) {
                incoming.remove(request);
                remember(request, end, now + IDLE_TICKS);
            }
        }
    }

    public void expire(long now) {
        recent.values().removeIf(closed -> now >= closed.expires());
        incoming.entrySet().removeIf(entry -> {
            if (now < entry.getValue().expires) {
                return false;
            }
            remember(entry.getKey(), End.EXPIRED, now + IDLE_TICKS);
            return true;
        });
    }

    public void recheck(ServerPlayer player) {
        if (incoming.isEmpty()) {
            return;
        }
        discardOtherPlayers(player, WorkOrigin.level(player));
        if (incoming.isEmpty()) {
            return;
        }
        if (AtelierPermission.STRUCTURE_SHARE.decision(player) == Decision.DENIED
                || Structures.ImportAccess.BLOCKS.decision(player) == Decision.DENIED) {
            discard(upload -> true, End.ACCESS_REVOKED);
        } else if (incoming.values().stream().anyMatch(upload -> upload.header.contents())
                && Structures.ImportAccess.CONTENTS.decision(player) == Decision.DENIED) {
            discard(upload -> upload.header.contents(), End.ACCESS_REVOKED);
        }
    }

    public void stop(String conversation) {
        discard(upload -> conversation.isEmpty() || conversation.equals(upload.header.conversation()), End.STOPPED);
    }

    private void discardOtherPlayers(ServerPlayer player, ServerLevel level) {
        discard(upload -> upload.player != player || upload.level != level, End.OWNER_CHANGED);
    }

    private void discard(Predicate<Upload> matches, End end) {
        incoming.entrySet().removeIf(entry -> {
            var upload = entry.getValue();
            if (!matches.test(upload)) {
                return false;
            }
            remember(entry.getKey(), end, upload.expires);
            return true;
        });
    }

    private void remember(UUID request, End end, long expires) {
        recent.putLast(request, new Closed(end, expires));
        if (recent.size() > MAX_RECENT) {
            recent.pollFirstEntry();
        }
    }

    private static boolean packed(BlockPos pos) {
        return BlockPos.of(pos.asLong()).equals(pos);
    }

    private static final class Bounds {
        private final BlockPos.MutableBlockPos min = new BlockPos.MutableBlockPos(Integer.MAX_VALUE, Integer.MAX_VALUE,
                Integer.MAX_VALUE);
        private final BlockPos.MutableBlockPos max = new BlockPos.MutableBlockPos(-1, -1, -1);

        void include(BlockPos pos) {
            min.set(Math.min(min.getX(), pos.getX()), Math.min(min.getY(), pos.getY()),
                    Math.min(min.getZ(), pos.getZ()));
            max.set(Math.max(max.getX(), pos.getX()), Math.max(max.getY(), pos.getY()),
                    Math.max(max.getZ(), pos.getZ()));
        }

        BlockPos min() {
            return min.immutable();
        }

        BlockPos max() {
            return max;
        }

        BlockPos size() {
            return max.subtract(min).offset(1, 1, 1);
        }
    }

    private static final class Thumbnail {
        private static final String HEIGHTS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        private final BlockPos size;
        private final int width;
        private final int depth;
        // Zero denotes empty; signed y + 1 distinguishes water from other visible blocks.
        private final int[] heights;

        Thumbnail(BlockPos size) {
            this.size = size;
            int span = Math.max(32, Math.max(size.getX(), size.getZ()));
            width = Math.max(1, (int) Math.round(size.getX() * 32.0 / span));
            depth = Math.max(1, (int) Math.round(size.getZ() * 32.0 / span));
            heights = new int[width * depth];
        }

        void include(BlockPos pos, BlockState state) {
            if (state.isAir() || state.getRenderShape() == RenderShape.INVISIBLE && state.getFluidState().isEmpty()) {
                return;
            }
            int x = (int) ((long) pos.getX() * width / size.getX());
            int z = (int) ((long) pos.getZ() * depth / size.getZ());
            int index = z * width + x;
            int y = pos.getY() + 1;
            int previous = Math.abs(heights[index]);
            if (y >= previous) {
                boolean water = state.is(Blocks.WATER) || state.is(Blocks.BUBBLE_COLUMN);
                if (y > previous || !water) {
                    heights[index] = water ? -y : y;
                }
            }
        }

        List<String> rows() {
            int span = Math.max(1, size.getY() - 1);
            var rows = new ArrayList<String>(depth);
            for (int z = 0; z < depth; z++) {
                var row = new StringBuilder(width);
                for (int x = 0; x < width; x++) {
                    int y = heights[z * width + x];
                    row.append(y == 0 ? '.' : y < 0 ? '~' : HEIGHTS.charAt((y - 1) * (HEIGHTS.length() - 1) / span));
                }
                rows.add(row.toString());
            }
            return rows;
        }
    }
}
