package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ConstructionWritesTest {
    private static final long MS = 1_000_000L;
    private final ConstructionBudget budget = new ConstructionBudget(ConstructionLimits.defaults());
    private long now;
    private final ConstructionWrites server = new ConstructionWrites(ConstructionLimits.defaults(), () -> now);
    private final List<String> writes = new ArrayList<>();
    private final List<String> discarded = new ArrayList<>();

    @Test
    void aFastServerCanUseManyShortBatchesUntilTheCellLimit() {
        budget.begin();
        int cells = 0;
        while (budget.open()) {
            int slice = budget.batchSize();
            assertTrue(slice > 0 && slice <= 512 && budget.fits(slice));
            cells += slice;
            budget.charge(slice, 1_000);
            assertTrue(cells <= 32_768);
        }
        assertEquals(32_768, cells);
        assertFalse(budget.fits(1));
    }

    @Test
    void directCostIsRemovedFromTheTwentyTickBaselineButAffectsSliceSize() {
        for (int tick = 0; tick < 20; tick++) {
            budget.begin();
            budget.charge(100, 2 * MS);
            budget.end(16 * MS);
        }
        budget.begin();
        assertEquals(32_768, budget.ceiling());
        assertEquals(50, budget.batchSize());
        budget.end(34 * MS);
        budget.begin();
        assertEquals(16_384, budget.ceiling());
        for (int tick = 0; tick < 20; tick++) {
            budget.end(14 * MS);
            budget.begin();
        }
        assertEquals(32_768, budget.ceiling());
    }

    @Test
    void timeCanRunOutLongBeforeCellsAndADelayedBurstMustWait() {
        start(12);
        offer(1, "overworld", 40, 12 * MS);
        offer(2, "nether", 50, 4 * MS);
        offer(1, "end", 20, 0);
        next(12);
        assertEquals(List.of("overworld", "nether"), writes);
        next(12);
        assertEquals(List.of("overworld", "nether", "end"), writes);
    }

    @Test
    void ownerRotationPreservesOrderAcrossDimensionsAndOtherServersAreIndependent() {
        start(60);
        offer(1, "a:overworld", 256, 0);
        offer(1, "a:nether", 256, 0);
        offer(1, "a:end", 256, 0);
        offer(2, "b:nether", 256, 0);
        offer(2, "b:end", 256, 0);
        next(60);
        var other = new ConstructionWrites(ConstructionLimits.defaults(), () -> now);
        other.begin();
        other.offer(new Delivery(1, "other", 256, 0));
        other.end();
        assertEquals(List.of("a:overworld", "other"), writes);
        for (int tick = 0; tick < 4; tick++) {
            next(60);
        }
        assertEquals(List.of("a:overworld", "other", "b:nether", "a:nether", "b:end", "a:end"), writes);
    }

    @Test
    void aLinkedComponentCannotBorrowTheRemainderOfAnAlreadyUsedTick() {
        start(90);
        offer(1, "first", 100, 0);
        offer(1, "linked", 150, 0);
        offer(1, "tail", 2, 0);
        next(90);
        assertEquals(List.of("first"), writes);
        next(90);
        assertEquals(List.of("first", "linked"), writes);
        next(90);
        assertEquals(List.of("first", "linked", "tail"), writes);
    }

    @Test
    void sustainedSlowTicksNeverRenewAnEmergencyPause() {
        for (int baseline : List.of(45, 48, 50, 60, 75, 95, 100, 155)) {
            var meter = new ConstructionBudget(ConstructionLimits.defaults());
            meter.begin();
            meter.end(baseline * MS);
            for (int tick = 0; tick < 60; tick++) {
                meter.begin();
                assertEquals(baseline < 100 || tick % 5 == 0, meter.open(), baseline + ":" + tick);
                if (meter.open()) {
                    if (baseline >= 100) {
                        assertTrue(meter.batchSize() <= 32);
                    }
                    meter.charge(1, 100_000);
                    if (baseline >= 100) {
                        assertFalse(meter.open());
                    }
                }
                meter.end(baseline * MS + meter.spent());
            }
        }
    }

    @Test
    void bothTypesOfSpikePauseForTenTicksThenProbeAndRecover() {
        for (int ticks : List.of(1, 3)) {
            var meter = new ConstructionBudget(ConstructionLimits.defaults());
            for (int i = 0; i < 20; i++) {
                meter.begin();
                meter.end(10 * MS);
            }
            for (int i = 0; i < ticks; i++) {
                meter.begin();
                assertTrue(meter.open());
                meter.charge(10, MS);
                meter.end((ticks == 1 ? 101 : 51) * MS);
            }
            for (int i = 0; i < 10; i++) {
                meter.begin();
                assertFalse(meter.open());
                meter.end(10 * MS);
            }
            for (int cap : List.of(256, 512, 1024, 2048)) {
                meter.begin();
                assertEquals(cap, meter.ceiling());
                meter.charge(20, MS);
                meter.end(11 * MS);
            }
        }
    }

    @Test
    void cancellationAndShutdownReleaseQueuedCallbacksEvenDuringAPause() {
        start(10);
        offer(1, "spike", 40, 115 * MS);
        var stopped = offer(1, "stopped", 40, 0);
        offer(2, "queued", 20, 0);
        next(10);
        stopped.cancelled = true;
        next(10);
        assertEquals(List.of("stopped"), discarded);
        server.stop();
        assertEquals(List.of("stopped", "queued"), discarded);
        assertEquals(List.of("spike"), writes);
    }

    @Test
    void workArrivingOutsideTheTickCannotSpendThePreviousOrNextBudgetEarly() {
        start(60);
        now += 60 * MS;
        server.end();
        offer(1, "late", 256, 0);
        server.begin();
        assertTrue(writes.isEmpty());
        offer(2, "second", 1, 0);
        next(60);
        assertEquals(List.of("late"), writes);
        next(60);
        assertEquals(List.of("late", "second"), writes);
    }

    @Test
    void anOrdinarySliceCapDoesNotReserveTheWholeTickForOneDoor(@TempDir Path dir) throws IOException {
        var path = Files.writeString(dir.resolve("construction.toml"), "maxBatch = 1\n");
        var meter = new ConstructionBudget(ConstructionLimits.read(path));
        meter.begin();
        assertEquals(1, meter.batchSize());
        meter.charge(1, 50_000);
        for (int door = 0; door < 12; door++) {
            assertTrue(meter.fits(2));
            meter.charge(2, 100_000);
        }
        assertTrue(meter.open());
        assertEquals(1, meter.batchSize());
    }

    @Test
    void aSlowHostThroughoutThePauseDoesNotLookLikeAnotherConstructionSpike() {
        for (int baseline : List.of(60, 120)) {
            var meter = new ConstructionBudget(ConstructionLimits.defaults());
            for (int tick = 0; tick < 20; tick++) {
                meter.begin();
                meter.end(6 * MS);
            }
            int trigger = baseline == 60 ? 3 : 1;
            for (int tick = 0; tick < trigger; tick++) {
                meter.begin();
                meter.charge(16, 100_000);
                meter.end(baseline * MS + meter.spent());
            }
            for (int tick = 0; tick < 10; tick++) {
                meter.begin();
                assertFalse(meter.open());
                meter.end(baseline * MS);
            }
            int last = -1;
            for (int tick = 0; tick < 40; tick++) {
                meter.begin();
                if (meter.open()) {
                    meter.charge(16, 100_000);
                    last = tick;
                }
                assertTrue(last >= 0 && tick - last < (baseline == 60 ? 1 : 5), baseline + ":" + tick);
                meter.end(baseline * MS + meter.spent());
            }
        }
    }

    @Test
    void aNewSpikeDuringRecoveryBrakesAgainInsteadOfDoublingTheProbe() {
        for (int repetitions : List.of(1, 3)) {
            var meter = new ConstructionBudget(ConstructionLimits.defaults());
            for (int i = 0; i < 20; i++) {
                meter.begin();
                meter.end(8 * MS);
            }
            meter.begin();
            meter.charge(20, 95 * MS);
            meter.end(103 * MS);
            for (int cycle = 0; cycle < 2; cycle++) {
                for (int i = 0; i < 10; i++) {
                    meter.begin();
                    assertFalse(meter.open());
                    meter.end(8 * MS);
                }
                for (int i = 0; i < repetitions; i++) {
                    meter.begin();
                    assertEquals(256, meter.ceiling());
                    meter.charge(8, (repetitions == 1 ? 95 : 44) * MS);
                    meter.end(8 * MS + meter.spent());
                }
            }
        }
    }

    @Test
    void continuouslyResubmittingSitesAlternateWithinAndAcrossTicks() {
        start(8);
        for (int tick = 0; tick < 6; tick++) {
            continuous(1, "a:overworld", MS);
            continuous(2, "b:nether", MS);
            next(8);
            assertEquals((tick + 1) * 15, writes.size());
        }
        for (int i = 0; i < writes.size(); i++) {
            assertEquals(i % 2 == 0 ? "a:overworld" : "b:nether", writes.get(i));
        }
    }

    @Test
    void lowFrequencyProbesRotateThroughEveryNewlyReadySite() {
        start(120);
        for (int tick = 0; tick < 40; tick++) {
            for (int owner = 1; owner <= 8; owner++) {
                continuous(owner, "site-" + owner, 50_000);
            }
            next(120);
        }
        assertEquals(List.of("site-1", "site-2", "site-3", "site-4", "site-5", "site-6", "site-7", "site-8"), writes);
    }

    @Test
    void twoBacklogsCannotPushAResubmittingSiteToTheBackOnEveryProbe() {
        start(120);
        for (int i = 0; i < 4; i++) {
            offer(1, "a-" + i, 32, 50_000);
            offer(2, "b-" + i, 32, 50_000);
        }
        for (int tick = 0; tick < 45; tick++) {
            continuous(3, "c-at-" + tick, 50_000);
            next(120);
        }
        assertEquals(List.of("a-0", "b-0", "c-at-10", "a-1", "b-1", "c-at-25", "a-2", "b-2", "c-at-40"), writes);
        server.stop();
        assertEquals(List.of("a-3", "b-3"), discarded);
    }

    @Test
    void delayedAndSynchronousSitesSpendTheSameTimeBudget() {
        start(8);
        for (int i = 0; i < 14; i++) {
            offer(1, "delayed", 32, MS);
        }
        continuous(2, "immediate", MS);
        next(8);
        assertEquals(15, writes.size());
        for (int i = 0; i < writes.size(); i++) {
            assertEquals(i % 2 == 0 ? "delayed" : "immediate", writes.get(i));
        }
    }

    private void continuous(long owner, String name, long cost) {
        server.schedule(new UUID(0, owner), new ConstructionWrites.Turn() {
            private int submissions;

            @Override
            public boolean advance() {
                offer(owner, name, 32, cost);
                return ++submissions < 100;
            }

            @Override
            public void finish() {
                assertTrue(submissions < 100, "Exhausted the producer before applying the server budget");
            }
        });
    }

    private void start(int baselineMillis) {
        server.begin();
        next(baselineMillis);
    }

    private void next(int baselineMillis) {
        now += baselineMillis * MS;
        server.end();
        server.begin();
    }

    private Delivery offer(long owner, String name, int cells, long cost) {
        var item = new Delivery(owner, name, cells, cost);
        server.offer(item);
        return item;
    }

    private final class Delivery implements ConstructionWrites.Ready {
        private final UUID owner;
        private final String name;
        private final int cells;
        private final long cost;
        private boolean cancelled;

        Delivery(long owner, String name, int cells, long cost) {
            this.owner = new UUID(0, owner);
            this.name = name;
            this.cells = cells;
            this.cost = cost;
        }

        @Override
        public UUID owner() {
            return owner;
        }

        @Override
        public int cells() {
            return cells;
        }

        @Override
        public boolean defer() {
            return !cancelled;
        }

        @Override
        public boolean cancelled() {
            return cancelled;
        }

        @Override
        public void discard() {
            discarded.add(name);
        }

        @Override
        public int commit(int maximum) {
            writes.add(name);
            now += cost;
            return cells;
        }
    }
}
