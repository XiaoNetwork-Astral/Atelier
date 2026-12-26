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

    void begin(boolean initial) {
        consecutive = !initial && slow ? consecutive + 1 : 0;
        slow = false;
        limit = initial ? 8_000_000L : 4_000_000L;
        start = clock.getAsLong();
    }

    boolean exceeded(int updates, boolean loading) {
        if (updates > 2048) {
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
        return consecutive >= 2 || spent >= 32_000_000L;
    }
}
