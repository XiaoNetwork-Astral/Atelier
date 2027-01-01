package me.bluefunny.atelier.edit;

/** Server thread only. Reserve whole groups, then charge elapsed time, not time spent waiting for chunks. */
final class ConstructionBudget {
    private static final long MILLIS = 1_000_000L;
    private final ConstructionLimits limits;
    private final long[] baseline = new long[20];
    private int index;
    private int samples;
    private long sum;
    private long costPerCell;
    private int slowTicks;
    private int paused;
    private int probeIn;
    private boolean overloaded;
    private int ramp;
    private ConstructionLimits.Band band;
    private int ceiling;
    private int remaining;
    private long spent;

    ConstructionBudget(ConstructionLimits limits) {
        this.limits = limits;
        band = limits.band(0);
    }

    void begin() {
        spent = 0;
        long baselineNanos = samples == 0 ? 0 : sum / samples;
        band = limits.band(baselineNanos);
        overloaded = baselineNanos >= 100 * MILLIS;
        ceiling = 0;
        if (paused > 0) {
            paused--;
        } else if (band.period() > 1 && probeIn > 0) {
            probeIn--;
        } else {
            probeIn = band.period() - 1;
            ceiling = ramp == 0 ? band.cells() : Math.min(ramp, band.cells());
        }
        remaining = ceiling;
    }

    int ceiling() {
        return ceiling;
    }

    int batchSize() {
        boolean open = open();
        int maximum = maxBatch();
        if (open) {
            maximum = Math.min(remaining, maximum);
        }
        if (maximum == 0 || costPerCell == 0) {
            return maximum;
        }
        // Re-evaluate between short slices even when the entire tick could fit a very large build.
        long nanos = open ? band.nanos() - spent : band.nanos();
        long target = Math.min(MILLIS, nanos);
        return (int) Math.clamp(target / costPerCell, 1L, maximum);
    }

    long spent() {
        return spent;
    }

    int maxBatch() {
        return Math.min(ceiling, limits.maxBatch());
    }

    boolean open() {
        return remaining > 0 && spent < band.nanos();
    }

    boolean fits(int cells) {
        // A group larger than a whole tick is indivisible. It gets a turn of its own, never the tail of a turn.
        return open() && (cells <= remaining || remaining == ceiling);
    }

    void charge(int cells, long nanos) {
        spent += nanos;
        if (cells == 0) {
            return;
        }
        long sample = Math.max(1L, nanos / cells);
        costPerCell = costPerCell == 0 ? sample : (costPerCell * 3 + sample) / 4;
        remaining = overloaded ? 0 : Math.max(0, remaining - cells);
    }

    void end(long tickNanos) {
        long base = Math.max(0L, tickNanos - spent);
        long prior = samples == 0 ? base : sum / samples;
        boolean worked = remaining < ceiling;
        int pauseTicks = limits.pauseTicks();
        // A new sustained host load may already fill the whole pause while the 20-tick band still lags.
        // Re-arm on a new spike, not merely on observing that same load again in a recovery slice.
        if (ramp > 0 && worked && samples > pauseTicks) {
            long recent = 0;
            for (int i = 1; i <= pauseTicks; i++) {
                recent += baseline[(index + baseline.length - i) % baseline.length];
            }
            prior = Math.max(prior, recent / pauseTicks);
        }
        sum += base - baseline[index];
        baseline[index] = base;
        index = (index + 1) % baseline.length;
        samples = Math.min(samples + 1, baseline.length);

        // Only a new spike during construction can arm the brake. A persistently slow host must still progress.
        boolean jump = worked && tickNanos > 100 * MILLIS && (prior < 100 * MILLIS || tickNanos - prior > 25 * MILLIS);
        slowTicks = worked && tickNanos > 50 * MILLIS && prior < 50 * MILLIS ? slowTicks + 1 : 0;
        if (jump || slowTicks >= 3) {
            paused = pauseTicks;
            probeIn = 0;
            ramp = limits.recoveryCells();
            slowTicks = 0;
        } else if (worked && ramp > 0 && slowTicks == 0) {
            ramp = ramp >= limits.band(0).cells() ? 0 : ramp * 2;
        }
    }
}
