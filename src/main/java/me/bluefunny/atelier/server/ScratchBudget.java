package me.bluefunny.atelier.server;

import java.lang.management.ManagementFactory;
import java.util.function.LongSupplier;

/** Count work in the current trial only. Do not charge GC, descheduling, or other server work. */
final class ScratchBudget {
    private static final LongSupplier CPU = cpuClock();
    private final LongSupplier clock;
    private long start;
    private long limit;
    private int consecutive;
    private int updatesPerTick = 2048;
    private long nanosPerTick = 4_000_000L;
    private boolean slow;

    private static LongSupplier cpuClock() {
        try {
            var bean = ManagementFactory.getThreadMXBean();
            if (bean.isCurrentThreadCpuTimeSupported() && bean.isThreadCpuTimeEnabled()) {
                return bean::getCurrentThreadCpuTime;
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
            // Keep the operation ceiling even on VMs without a usable thread clock.
        }
        return () -> -1L;
    }

    ScratchBudget() {
        this(CPU);
    }

    ScratchBudget(LongSupplier clock) {
        this.clock = clock;
    }

    void configure(ScratchLimits limits) {
        updatesPerTick = limits.maxUpdates();
        nanosPerTick = limits.cpuMillis() * 1_000_000L;
    }

    boolean canLoad(int updates) {
        // Normal initialization yields between cells, reserving headroom for a neighbor cascade.
        if (updates >= Math.max(1, Math.min(1024, updatesPerTick / 2))) {
            return false;
        }
        return updates == 0 || updates % 16 != 0 || start < 0 || clock.getAsLong() - start < limit;
    }

    void begin(boolean initial) {
        consecutive = !initial && slow ? consecutive + 1 : 0;
        slow = false;
        limit = initial ? nanosPerTick * 2 : nanosPerTick;
        start = clock.getAsLong();
    }

    boolean exceeded(int updates, boolean loading) {
        if (updates > updatesPerTick) {
            return true;
        }
        if (loading || updates < 128 || start < 0 || updates % 32 != 0) {
            return false;
        }

        return overTime();
    }

    boolean overTime() {
        if (start < 0) {
            return false;
        }
        long spent = clock.getAsLong() - start;
        if (spent <= limit) {
            return false;
        }

        slow = true;
        return consecutive >= 2 || spent >= nanosPerTick * 8;
    }
}
