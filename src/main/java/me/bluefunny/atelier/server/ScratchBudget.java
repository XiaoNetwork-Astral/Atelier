package me.bluefunny.atelier.server;

import java.lang.management.ManagementFactory;
import java.util.function.LongSupplier;

/** Begin and sample each budget window within the same synchronous scratch callback. */
final class ScratchBudget {
    private static final long NANOS_PER_MILLISECOND = 1_000_000L;
    private static final LongSupplier CPU = cpuClock();

    private static final class Window {
        private final LongSupplier cpu;
        private final LongSupplier wall;
        private long cpuStart;
        private long lastCpu;
        private long wallStart;

        Window(LongSupplier cpu, LongSupplier wall) {
            this.cpu = cpu;
            this.wall = wall;
        }

        void begin() {
            // Keep the complete elapsed interval available if the CPU clock fails mid-callback.
            wallStart = wall.getAsLong();
            cpuStart = lastCpu = readCpu(cpu);
        }

        long sample() {
            if (lastCpu >= 0) {
                long now = readCpu(cpu);
                if (now >= lastCpu) {
                    lastCpu = now;
                    return now - cpuStart;
                }
                lastCpu = -1;
            }
            return wall.getAsLong() - wallStart;
        }

        boolean usingCpu() {
            return lastCpu >= 0;
        }
    }

    static final class Trial {
        private final long allowance;
        private final Window frame = new Window(CPU, System::nanoTime);
        private long sampleCpu;

        Trial(int cpuMillis) {
            allowance = cpuMillis * NANOS_PER_MILLISECOND;
        }

        void beginFrame() {
            frame.begin();
        }

        boolean frameSpent() {
            return frame.sample() >= allowance;
        }

        void beginSample() {
            sampleCpu = readCpu(CPU);
        }

        long sampleNanos() {
            // NBT verification keeps its own per-sample operation ceiling without a CPU clock.
            if (sampleCpu < 0) {
                return 0;
            }
            return Math.max(0, readCpu(CPU) - sampleCpu);
        }

        boolean sampleOverTime(long nanos) {
            return nanos > allowance;
        }

        boolean sampleSpike(long nanos) {
            return nanos >= allowance * 8;
        }
    }

    private final Window frame;
    private long allowance = ScratchLimits.DEFAULT_CPU_MILLIS * NANOS_PER_MILLISECOND;
    private long elapsedNanos;
    private String timingSource;
    private int precedingSlowFrames;
    private int slowFrames;
    private boolean initial;

    private static LongSupplier cpuClock() {
        try {
            var bean = ManagementFactory.getThreadMXBean();
            if (bean.isCurrentThreadCpuTimeSupported()) {
                return bean::getCurrentThreadCpuTime;
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
            return () -> -1L;
        }
        return () -> -1L;
    }

    private static long readCpu(LongSupplier clock) {
        try {
            return clock.getAsLong();
        } catch (UnsupportedOperationException | SecurityException ignored) {
            return -1;
        }
    }

    ScratchBudget() {
        this(CPU, System::nanoTime);
    }

    ScratchBudget(LongSupplier cpu, LongSupplier wall) {
        frame = new Window(cpu, wall);
    }

    void configure(ScratchLimits limits) {
        long configured = limits.cpuMillis() * NANOS_PER_MILLISECOND;
        if (allowance != configured) {
            allowance = configured;
            resetRun();
        }
    }

    void resetRun() {
        precedingSlowFrames = 0;
        slowFrames = 0;
        resetReceipt();
    }

    void resetReceipt() {
        elapsedNanos = 0;
        timingSource = null;
    }

    void begin(boolean initial) {
        this.initial = initial;
        precedingSlowFrames = initial ? 0 : slowFrames;
        slowFrames = 0;
        frame.begin();
    }

    boolean canLoad() {
        return sample() < allowance * 2;
    }

    boolean overTime() {
        long spent = sample();
        slowFrames = !initial && spent > allowance ? precedingSlowFrames + 1 : 0;
        return !initial && (slowFrames >= 3 || spent >= allowance * 8);
    }

    long elapsedNanos() {
        return elapsedNanos;
    }

    String timingSource() {
        return timingSource;
    }

    int slowFrames() {
        return slowFrames;
    }

    private long sample() {
        elapsedNanos = frame.sample();
        timingSource = frame.usingCpu() ? "thread_cpu" : "callback_elapsed";
        return elapsedNanos;
    }
}
