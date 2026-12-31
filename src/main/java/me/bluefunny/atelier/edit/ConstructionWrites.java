package me.bluefunny.atelier.edit;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

import me.bluefunny.atelier.AtelierPaths;

/** A single meter per server, shared by every dimension and every owner. Runs on the server thread. */
public final class ConstructionWrites {
    private static final Map<MinecraftServer, ConstructionWrites> SERVERS = new HashMap<>();

    interface Ready {
        UUID owner();

        int cells();

        boolean defer();

        boolean cancelled();

        void discard();

        int commit(int maximum);
    }

    private final ConstructionBudget budget;
    private final LongSupplier clock;

    /** One worksite may submit one slice per turn; it must settle completed receipts even on a closed tick. */
    public interface Turn {
        boolean advance();

        void finish();
    }

    private static final class Lane {
        final ArrayDeque<Ready> ready = new ArrayDeque<>();
        final ArrayDeque<Turn> turns = new ArrayDeque<>();

        boolean empty() {
            return ready.isEmpty() && turns.isEmpty();
        }
    }

    private final LinkedHashMap<UUID, Lane> owners = new LinkedHashMap<>();
    private UUID dispatching;
    private long start;

    ConstructionWrites(ConstructionLimits limits, LongSupplier clock) {
        this.budget = new ConstructionBudget(limits);
        this.clock = clock;
    }

    public static void register() {
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            var path = AtelierPaths.configuration(FabricLoader.getInstance().getConfigDir())
                    .resolve("construction.toml");
            SERVERS.put(server, new ConstructionWrites(ConstructionLimits.read(path), System::nanoTime));
        });
        ServerTickEvents.START_SERVER_TICK.register(server -> SERVERS.get(server).begin());
        ServerTickEvents.END_SERVER_TICK.register(server -> SERVERS.get(server).end());
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> SERVERS.remove(server).stop());
    }

    static ConstructionBudget budget(MinecraftServer server) {
        return SERVERS.get(server).budget;
    }

    public static void schedule(MinecraftServer server, UUID owner, Turn turn) {
        SERVERS.get(server).schedule(owner, turn);
    }

    public static long spent(MinecraftServer server) {
        return SERVERS.get(server).budget.spent();
    }

    public static int planningAllowance(MinecraftServer server) {
        return SERVERS.get(server).budget.ceiling();
    }

    static void ready(MinecraftServer server, Ready work) {
        var writes = SERVERS.get(server);
        if (writes == null) {
            work.discard();
        } else {
            writes.offer(work);
        }
    }

    void begin() {
        start = clock.getAsLong();
        budget.begin();
    }

    private Lane lane(UUID owner) {
        return owners.computeIfAbsent(owner, ignored -> new Lane());
    }

    void schedule(UUID owner, Turn turn) {
        lane(owner).turns.addLast(turn);
    }

    void offer(Ready work) {
        if (work.owner().equals(dispatching) && budget.fits(work.cells())) {
            // One immediate native delivery uses the submitting owner's turn, not a second turn.
            dispatching = null;
            run(work);
        } else if (work.defer()) {
            lane(work.owner()).ready.addLast(work);
        }
    }

    private void run(Ready work) {
        long before = clock.getAsLong();
        int cells = work.commit(budget.maxBatch());
        budget.charge(cells, clock.getAsLong() - before);
    }

    // Both world ticks and native chunk delivery must have a chance to register before we spend this tick.
    private void drain() {
        if (owners.isEmpty()) {
            return;
        }
        var lanes = owners.values().iterator();
        while (lanes.hasNext()) {
            var lane = lanes.next();
            var items = lane.ready.iterator();
            while (items.hasNext()) {
                var item = items.next();
                if (item.cancelled()) {
                    items.remove();
                    item.discard();
                }
            }
            if (lane.empty()) {
                lanes.remove();
            }
        }
        while (budget.open() && !owners.isEmpty()) {
            var entry = owners.firstEntry();
            var owner = entry.getKey();
            var lane = entry.getValue();
            if (!lane.ready.isEmpty()) {
                if (!budget.fits(lane.ready.getFirst().cells())) {
                    break;
                }
                run(lane.ready.removeFirst());
            } else {
                var turn = lane.turns.removeFirst();
                dispatching = owner;
                boolean again;
                try {
                    again = turn.advance();
                } finally {
                    dispatching = null;
                }
                if (again) {
                    lane.turns.addLast(turn);
                } else {
                    turn.finish();
                }
            }
            if (lane.empty()) {
                owners.remove(owner);
            } else {
                owners.putLast(owner, lane);
            }
        }
        // Keep every unfinished owner's place until the next drain, but never retain a stale player or turn.
        // Re-registering a synchronous site must not put it behind the same backlogged owners every tick.
        for (var lane : owners.values()) {
            while (!lane.turns.isEmpty()) {
                lane.turns.removeFirst().finish();
            }
        }
    }

    void end() {
        drain();
        budget.end(clock.getAsLong() - start);
    }

    void stop() {
        while (!owners.isEmpty()) {
            owners.pollFirstEntry().getValue().ready.forEach(Ready::discard);
        }
    }
}
