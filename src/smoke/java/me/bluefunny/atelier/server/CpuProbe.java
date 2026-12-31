package me.bluefunny.atelier.server;

import java.util.UUID;
import java.util.function.LongSupplier;

import net.minecraft.server.MinecraftServer;

/** Supply CPU readings for scoped simulations and formal validation in disposable smoke worlds. */
public final class CpuProbe {
    private static final ThreadLocal<Script> SCRIPT = new ThreadLocal<>();
    private static final ThreadLocal<NbtLoadProbe> VALIDATION = new ThreadLocal<>();

    private CpuProbe() {
    }

    private static final class Script {
        private final MinecraftServer server;
        private final UUID lease;
        private final long[] spent;
        private ScratchTrial sampled;
        private int frames;
        private boolean loading;
        private boolean first;

        private Script(MinecraftServer server, UUID lease, long[] spent) {
            this.server = server;
            this.lease = lease;
            this.spent = spent;
        }

        private long start() {
            // Keep successive timestamps distinct; only the within-frame difference represents CPU use.
            return frames * 50_000_000L;
        }
    }

    public static void arm(MinecraftServer server, String lease, long[] spent) {
        checkWorld(server);
        if (SCRIPT.get() != null) {
            throw new AssertionError("A CPU script is already active");
        }
        SCRIPT.set(new Script(server, UUID.fromString(lease), spent));
    }

    public static void verify(MinecraftServer server, String lease) {
        verified(server, lease);
    }

    public static void verifyAndExpire(MinecraftServer server, String lease) {
        var trial = verified(server, lease).sampled;
        long now = server.overworld().getGameTime();
        if (trial == null || trial.expired() || trial.expiresAt <= now) {
            throw new AssertionError("The fixture must shorten a live trial's clock: " + lease);
        }
        // Move only the sampled lease's time boundary; renewal still goes through the normal approval flow.
        trial.expiresAt = now;
        trial.expire(now);
        trial.publishControl();
    }

    private static Script verified(MinecraftServer server, String lease) {
        checkWorld(server);
        var script = SCRIPT.get();
        SCRIPT.remove();
        if (script == null || script.server != server || !script.lease.equals(UUID.fromString(lease))) {
            throw new AssertionError("No CPU script for lease " + lease);
        }
        if (script.frames != script.spent.length) {
            throw new AssertionError("Lease " + lease + " used " + script.frames + " of " + script.spent.length
                    + " scripted frames");
        }
        return script;
    }

    static void validation(NbtLoadProbe probe) {
        if (probe == null) {
            VALIDATION.remove();
        } else {
            VALIDATION.set(probe);
        }
    }

    static NbtLoadProbe validation() {
        return VALIDATION.get();
    }

    public static Long validationNanos() {
        var probe = validation();
        return probe == null ? null : probe.cpuNanos();
    }

    private static void checkWorld(MinecraftServer server) {
        if (!server.isSameThread() || !server.getWorldData().getLevelName().startsWith("atelier-test-")) {
            throw new AssertionError("CPU probe requires the disposable world's server thread");
        }
    }

    private static Script active() {
        var script = SCRIPT.get();
        if (script == null) {
            return null;
        }
        var trial = ScratchTrial.active();
        if (trial == null || trial.server != script.server || !trial.id.equals(script.lease)) {
            return null;
        }
        script.sampled = trial;
        return script;
    }

    public static void begin(boolean loading) {
        var script = active();
        if (script != null) {
            script.loading = loading;
            if (!loading) {
                script.frames++;
                script.first = true;
            }
        }
    }

    public static long sample(LongSupplier actual) {
        var script = active();
        if (script == null || script.loading || script.frames == 0) {
            return actual.getAsLong();
        }
        if (script.first) {
            script.first = false;
            return script.start();
        }
        return script.start() + (script.frames <= script.spent.length ? script.spent[script.frames - 1] : 0L);
    }
}
