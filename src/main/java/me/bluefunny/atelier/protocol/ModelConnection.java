package me.bluefunny.atelier.protocol;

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

    @Override
    void close();

    /** Codes may reach the player. Provider response bodies and credentials must never appear here. */
    interface Problem {
        String code();

        default String detail() {
            return code();
        }
    }
}
