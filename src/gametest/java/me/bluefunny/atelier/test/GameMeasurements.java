package me.bluefunny.atelier.test;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

/** Shared, non-overlapping measurement windows for client game tests. */
public final class GameMeasurements {
    private static final Logger LOGGER = LoggerFactory.getLogger(GameMeasurements.class);
    private static final int SAMPLE_LIMIT = 100000;
    private static final GameMeasurements INSTANCE = new GameMeasurements();

    private final List<Long> frames = new ArrayList<>();
    private final List<Long> ticks = new ArrayList<>();
    private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    private String label;
    private long displayBytes;
    private long lastFrame;
    private long tickStart;
    private long initialHeap;
    private long peakHeap;
    private int heapSamples;

    private GameMeasurements() {
        WorldRenderEvents.END.register(context -> frame());
        ServerTickEvents.START_SERVER_TICK.register(server -> tickStart());
        ServerTickEvents.END_SERVER_TICK.register(server -> tickEnd());
    }

    public static void display(String payload) {
        synchronized (INSTANCE) {
            if (INSTANCE.label != null) {
                INSTANCE.displayBytes += payload.getBytes(StandardCharsets.UTF_8).length;
            }
        }
    }

    static void baseline(ClientGameTestContext context, String label) {
        begin(label);
        try {
            context.waitTicks(40);
        } finally {
            end();
        }
    }

    static void begin(String label) {
        INSTANCE.start(label);
    }

    static void end() {
        INSTANCE.finish();
    }

    private synchronized void start(String nextLabel) {
        if (label != null) {
            throw new IllegalStateException("A measurement window is already active: " + label);
        }
        if (nextLabel == null) {
            throw new IllegalArgumentException("Measurement label must not be null");
        }

        frames.clear();
        ticks.clear();
        lastFrame = 0;
        tickStart = 0;
        initialHeap = memory.getHeapMemoryUsage().getUsed();
        peakHeap = initialHeap;
        heapSamples = 0;
        displayBytes = 0;
        label = nextLabel;
    }

    private synchronized void finish() {
        if (label == null) {
            throw new IllegalStateException("No measurement window is active");
        }
        String finishedLabel = label;
        label = null;
        LOGGER.info(
                "GameMeasurements [{}] frameIntervals={} ({}) serverTickWork={} ({}) heapStartMiB={} sampledHeapPeakMiB={} displayBytes={}",
                finishedLabel, summary(frames), frames.size(), summary(ticks), ticks.size(), initialHeap >> 20,
                heapSamples == 0 ? "unavailable" : Long.toString(peakHeap >> 20), displayBytes);
    }

    private synchronized void frame() {
        if (label == null) {
            return;
        }
        long now = System.nanoTime();
        if (lastFrame != 0 && frames.size() < SAMPLE_LIMIT) {
            frames.add(now - lastFrame);
        }

        lastFrame = now;
        peakHeap = Math.max(peakHeap, memory.getHeapMemoryUsage().getUsed());
        heapSamples++;
    }

    private synchronized void tickStart() {
        tickStart = label == null ? 0 : System.nanoTime();
    }

    private synchronized void tickEnd() {
        if (label != null && tickStart != 0 && ticks.size() < SAMPLE_LIMIT) {
            ticks.add(System.nanoTime() - tickStart);
        }
        tickStart = 0;
    }

    private static String summary(List<Long> samples) {
        if (samples.isEmpty()) {
            return "unavailable";
        }
        long[] sorted = samples.stream().mapToLong(Long::longValue).toArray();
        Arrays.sort(sorted);
        return String.format(Locale.ROOT, "p50=%.3fms/p95=%.3fms/max=%.3fms",
                millis(percentile(sorted, 0.50)), millis(percentile(sorted, 0.95)), millis(sorted[sorted.length - 1]));
    }

    private static long percentile(long[] sorted, double percentile) {
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * percentile) - 1)];
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }
}
