package me.bluefunny.atelier.protocol;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** The local agent loop is shared by direct API and user-authorized subscription connections. */
public interface ModelConnection extends AutoCloseable {
    String provider();

    default boolean vision() {
        return false;
    }

    default void role(ToolRole role) {
    }

    default ModelConnection fork() {
        throw new IllegalStateException("This provider cannot start another conversation");
    }

    default LiveReply live() {
        return null;
    }

    CompletableFuture<JsonObject> complete(JsonArray history);

    default int contextWindow() {
        return 0;
    }

    default int outputReserve() {
        return 0;
    }

    /** Only the ordinary turn may return executable calls or visible streaming deltas. */
    enum Purpose {
        TURN,
        COMPACT,
        SUMMARY
    }

    default boolean nativeCompaction() {
        return false;
    }

    default CompletableFuture<JsonObject> condense(JsonArray history, boolean nativeRequest) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Compaction is unavailable"));
    }

    @Override
    void close();

    /** Codes may reach the player. Provider response bodies and credentials must never appear here. */
    interface Problem {
        String code();

        default Duration retryAfter() {
            return Duration.ZERO;
        }

        default boolean transportFailure() {
            return false;
        }

        default String detail() {
            return code();
        }
    }
}
