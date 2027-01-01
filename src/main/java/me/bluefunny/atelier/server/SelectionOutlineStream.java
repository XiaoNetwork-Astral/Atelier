package me.bluefunny.atelier.server;

import static me.bluefunny.atelier.server.SelectionOutlineMessage.MAX_OUTLINES;
import static me.bluefunny.atelier.server.SelectionOutlineMessage.ROWS_PER_PART;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionOutlineMessage.Change;
import me.bluefunny.atelier.server.SelectionOutlineMessage.Id;

/** A read-only display subscription; neither published geometry nor viewer state is an access rule. */
final class SelectionOutlineStream {
    static final int PARTS_PER_TICK = 4;
    private final Map<ServerGamePacketListenerImpl, Subscriber> viewers = new HashMap<>();

    private record Subscriber(ServerLevel level, View view) {
    }

    enum Subscription {
        NONE,
        EXISTING,
        NEW
    }

    record Owner(String creator, Map<UUID, BlockBox> boxes) {
        static Owner of(UUID owner, String name, Map<UUID, BlockBox> boxes) {
            return boxes.isEmpty()
                    ? null
                    : new Owner(SelectionOutlineMessage.validCreator(name)
                            ? name
                            : owner.toString(), Map.copyOf(boxes));
        }
    }

    static final class World {
        private final Map<UUID, Owner> temporary = new HashMap<>();
        private final Map<UUID, Owner> persistent = new HashMap<>();
        private final Map<UUID, Owner> visible = new HashMap<>();
        private long revision;
        private long count;

        void apply(UUID owner, Owner live, boolean hasLive, PersistentSelections ledger) {
            boolean changed = hasLive && put(temporary, owner, live);
            if (ledger != null) {
                changed |= put(persistent, owner, saved(ledger, owner));
            }
            if (changed) {
                update(owner);
            }
        }

        void refresh(PersistentSelections ledger) {
            var previous = new ArrayList<>(persistent.keySet());
            ledger.forEachOwner((owner, name) -> {
                if (put(persistent, owner, saved(ledger, owner))) {
                    update(owner);
                }
            });
            for (var owner : previous) {
                if (ledger.rows(owner).isEmpty()) {
                    persistent.remove(owner);
                    update(owner);
                }
            }
        }

        void leave(UUID owner) {
            if (temporary.remove(owner) != null) {
                update(owner);
            }
        }

        private static Owner saved(PersistentSelections ledger, UUID owner) {
            var entries = ledger.rows(owner);
            if (entries.isEmpty()) {
                return null;
            }
            var boxes = new HashMap<UUID, BlockBox>();
            entries.forEach((key, row) -> boxes.put(key, row.bounds()));
            return Owner.of(owner, ledger.ownerName(owner), boxes);
        }

        private void update(UUID owner) {
            var live = temporary.get(owner);
            var saved = persistent.get(owner);
            Owner next;
            if (live == null) {
                next = saved;
            } else if (saved == null) {
                next = live;
            } else {
                var boxes = new HashMap<>(live.boxes());
                boxes.putAll(saved.boxes());
                next = new Owner(live.creator(), Map.copyOf(boxes));
            }
            var old = visible.get(owner);
            if (Objects.equals(next, old)) {
                return;
            }
            if (next == null) {
                visible.remove(owner);
            } else {
                visible.put(owner, next);
            }
            count += (next == null ? 0 : next.boxes().size()) - (old == null ? 0 : old.boxes().size());
            revision++;
        }

        private static boolean put(Map<UUID, Owner> map, UUID owner, Owner next) {
            if (next == null) {
                return map.remove(owner) != null;
            }
            if (Objects.equals(map.get(owner), next)) {
                return false;
            }
            map.put(owner, next);
            return true;
        }
    }

    static Owner temporary(ServerPlayer player, ServerLevel level, JsonObject args) {
        if (!(args.get("outlines") instanceof JsonObject declarations)) {
            throw new IllegalArgumentException("Expected a temporary outline snapshot");
        }
        return parseTemporary(player.getUUID(), player.getGameProfile().getName(), declarations,
                level::isInWorldBounds);
    }

    static Owner parseTemporary(UUID owner, String creator, JsonObject declarations, Predicate<BlockPos> inBounds) {
        var boxes = new HashMap<UUID, BlockBox>();
        for (var field : declarations.entrySet()) {
            var key = SelectionOutlineMessage.uuid(field.getKey());
            if (!(field.getValue() instanceof JsonObject geometry)) {
                throw new IllegalArgumentException("Expected an outline box");
            }
            var box = SelectionOutlineMessage.bounds(geometry);
            if (!inBounds.test(box.min()) || !inBounds.test(box.max())) {
                throw new IllegalArgumentException("Outline outside this world");
            }
            boxes.put(key, box);
        }
        return Owner.of(owner, creator, boxes);
    }

    Subscription subscribe(ServerPlayer player, JsonObject args) {
        if (!args.has(SelectionOutlineMessage.SYNC)) {
            return Subscription.NONE;
        }
        long epoch;
        try {
            epoch = Values.whole(args, SelectionOutlineMessage.SYNC, 0);
        } catch (IllegalArgumentException invalid) {
            return Subscription.NONE;
        }
        var level = player.serverLevel();
        if (epoch == 0 || ScratchSpace.isScratch(level.dimension()) || level != WorkOrigin.level(player)
                || !ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            return Subscription.NONE;
        }
        var old = viewers.get(player.connection);
        if (old != null && old.view.epoch >= epoch) {
            return old.view.epoch == epoch && old.level == level ? Subscription.EXISTING : Subscription.NONE;
        }
        String dimension = level.dimension().location().toString();
        if (dimension.length() > SelectionOutlineMessage.MAX_DIMENSION_LENGTH) {
            return Subscription.NONE;
        }
        viewers.put(player.connection, new Subscriber(level, new View(dimension, epoch)));
        return Subscription.NEW;
    }

    void writeAccess(ServerPlayer player, JsonObject event, boolean readable) {
        var subscriber = readable ? null : viewers.get(player.connection);
        View.writeAccess(subscriber == null ? null : subscriber.view, event, readable);
    }

    void tick(ServerPlayer player, boolean readable) {
        var subscriber = viewers.get(player.connection);
        if (subscriber == null) {
            return;
        }
        var view = subscriber.view;
        var level = subscriber.level;
        if (!readable || player.serverLevel() != level || WorkOrigin.level(player) != level
                || player.hasDisconnected() || !ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            view.suspend();
            return;
        }
        if (!view.hasTransfer()) {
            view.update(SelectionAccess.outlines(level), player.getUUID());
        }
        if (view.hasTransfer()) {
            view.send(event -> ServerPlayNetworking.send(player, new AtelierPackets.Display(event.toString())));
        }
    }

    void leave(ServerGamePacketListenerImpl connection) {
        viewers.remove(connection);
    }

    void unload(ServerLevel level) {
        viewers.values().removeIf(subscriber -> subscriber.level == level);
    }

    void clear() {
        viewers.clear();
    }

    static final class View {
        private final String dimension;
        private final long epoch;
        private Map<UUID, Owner> known;
        private long revision = -1;
        private long sequence;
        private boolean overflow;
        private Transfer transfer;

        View(String dimension, long epoch) {
            this.dimension = dimension;
            this.epoch = epoch;
        }

        static void writeAccess(View view, JsonObject event, boolean readable) {
            if (!readable && view != null) {
                // The client withdraws its baseline on this event, even between stream ticks.
                view.suspend();
            }
            event.addProperty("viewOutlines", readable);
        }

        private void suspend() {
            known = null;
            revision = -1;
            transfer = null;
            overflow = false;
        }

        void update(World world, UUID viewer) {
            if (revision == world.revision) {
                return;
            }
            revision = world.revision;
            var own = world.visible.get(viewer);
            if (world.count - (own == null ? 0 : own.boxes().size()) > MAX_OUTLINES) {
                if (!overflow) {
                    transfer = new Transfer(++sequence, true, List.of());
                    known = null;
                    overflow = true;
                }
                return;
            }
            overflow = false;
            boolean replace = known == null;
            var changes = new ArrayList<Change>();
            if (replace) {
                snapshot(world, viewer, changes);
            } else {
                for (var entry : known.entrySet()) {
                    if (!world.visible.containsKey(entry.getKey())) {
                        append(entry.getKey(), entry.getValue(), null, changes);
                    }
                }
                world.visible.forEach((owner, next) -> {
                    if (!owner.equals(viewer)) {
                        var before = known.get(owner);
                        if (before != next) {
                            append(owner, before, next, changes);
                        }
                    }
                });
                if (changes.isEmpty()) {
                    return;
                }
                if (changes.size() > MAX_OUTLINES) {
                    changes.clear();
                    snapshot(world, viewer, changes);
                    replace = true;
                }
            }
            known = new HashMap<>(world.visible);
            known.remove(viewer);
            transfer = new Transfer(++sequence, replace, changes);
        }

        boolean hasTransfer() {
            return transfer != null;
        }

        void send(Consumer<JsonObject> emit) {
            if (transfer.send(this, emit)) {
                transfer = null;
            }
        }
    }

    private static void snapshot(World world, UUID viewer, List<Change> changes) {
        world.visible.forEach((owner, value) -> {
            if (!owner.equals(viewer)) {
                append(owner, null, value, changes);
            }
        });
    }

    private static void append(UUID owner, Owner before, Owner next, List<Change> changes) {
        var last = before == null ? Map.<UUID, BlockBox>of() : before.boxes();
        var now = next == null ? Map.<UUID, BlockBox>of() : next.boxes();
        for (var key : last.keySet()) {
            if (!now.containsKey(key)) {
                changes.add(new Change(new Id(owner, key), null));
            }
        }
        if (next == null) {
            return;
        }
        var creator = next.creator();
        boolean creatorChanged = before == null || !before.creator().equals(creator);
        now.forEach((key, box) -> {
            if (creatorChanged || !box.equals(last.get(key))) {
                changes.add(Change.put(owner, key, creator, box));
            }
        });
    }

    private static final class Transfer {
        final long sequence;
        final boolean replace;
        final List<Change> changes;
        final int count;
        int part;

        Transfer(long sequence, boolean replace, List<Change> changes) {
            this.sequence = sequence;
            this.replace = replace;
            this.changes = changes;
            count = Math.max(1, Math.ceilDiv(changes.size(), ROWS_PER_PART));
        }

        boolean send(View view, Consumer<JsonObject> emit) {
            int until = Math.min(part + PARTS_PER_TICK, count);
            while (part < until) {
                int from = part * ROWS_PER_PART;
                int to = Math.min(from + ROWS_PER_PART, changes.size());
                // 64 rows of bounded UUIDs, integer corners and creator names, plus the ASCII dimension ID,
                // fit in 96 KiB even when all creator characters need JSON escapes.
                emit.accept(SelectionOutlineMessage.encode(view.dimension, view.epoch, sequence, replace, part,
                        count, changes.subList(from, to)));
                part++;
            }
            return part == count;
        }
    }
}
