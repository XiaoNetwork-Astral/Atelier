package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Server thread only. A pending chunk load does not occupy the queue while it waits. */
final class WorkSlices {
    private final ArrayDeque<Runnable> work = new ArrayDeque<>();

    <T> CompletableFuture<T> run(Supplier<CompletableFuture<Boolean>> step, Supplier<T> finish) {
        var result = new CompletableFuture<T>();
        class Task implements Runnable {
            @Override
            public void run() {
                if (result.isDone()) {
                    return;
                }

                try {
                    step.get().whenComplete((more, error) -> {
                        if (error != null) {
                            result.completeExceptionally(error);
                        } else if (more) {
                            work.add(this);
                        } else {
                            try {
                                result.complete(finish.get());
                            } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError failure) {
                                result.completeExceptionally(failure);
                            }
                        }
                    });
                } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError failure) {
                    result.completeExceptionally(failure);
                }
            }
        }

        work.add(new Task());
        return result;
    }

    boolean idle() {
        return work.isEmpty();
    }

    void advance() {
        work.remove().run();
    }

    void tick(long end) {
        while (!work.isEmpty() && System.nanoTime() < end) {
            advance();
        }
    }
}
