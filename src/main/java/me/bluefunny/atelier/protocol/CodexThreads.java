package me.bluefunny.atelier.protocol;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Uses a per-thread MCP override. Nothing is written to the player's Codex settings. */
public final class CodexThreads {
    private static final int HISTORY_PAGE_SIZE = 16;
    private static final int HISTORY_PAGES = 4;

    private CodexThreads() {
    }

    public static CompletableFuture<Void> initialize(CodexSocket socket) {
        var info = new JsonObject();
        info.addProperty("name", "atelier");
        info.addProperty("title", "Atelier");
        info.addProperty("version", "0.1.0");
        var params = new JsonObject();
        params.add("clientInfo", info);
        return socket.request("initialize", params)
                .thenAccept(result -> socket.notify("initialized", new JsonObject()));
    }

    public static JsonObject launcher(Path jar, Path descriptor) {
        return launcher(jar, descriptor, false);
    }

    public static JsonObject launcher(Path jar, Path descriptor, boolean resume) {
        var config = new JsonObject();
        var args = new JsonArray();
        args.add("-jar");
        args.add(jar.toAbsolutePath().toString());
        args.add(descriptor.toAbsolutePath().toString());
        if (resume) {
            args.add("--resume");
        }

        config.addProperty("command", Path.of(System.getProperty("java.home"), "bin", "java").toString());
        config.add("args", args);
        return config;
    }

    private static JsonObject opened(JsonObject result) {
        var thread = result.getAsJsonObject("thread");
        for (String key : List.of("model", "reasoningEffort", "serviceTier")) {
            if (result.has(key)) {
                thread.add(key, result.get(key));
            }
        }

        return thread;
    }

    public static final class AttachFailure extends RuntimeException {
        private AttachFailure(String stage) {
            super(stage);
        }
    }

    public static String failureKey(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) {
            error = error.getCause();
        }
        return "atelier.codex.failure." + (error instanceof AttachFailure ? error.getMessage() : "launch");
    }

    public static <T> CompletableFuture<T> stage(CompletableFuture<T> request, String stage) {
        return request.exceptionally(failure -> {
            while (failure instanceof CompletionException && failure.getCause() != null) {
                failure = failure.getCause();
            }

            if (failure instanceof AttachFailure known) {
                throw known;
            }
            String detail = String.valueOf(failure.getMessage()).toLowerCase(Locale.ROOT);
            if ("resume".equals(stage) && failure instanceof CodexSocket.RpcException
                    && (detail.contains("thread not found") || detail.contains("no rollout found")
                            || detail.contains("no thread found"))) {
                throw new AttachFailure("missing");
            }

            throw new AttachFailure(stage);
        });
    }

    public static CompletableFuture<JsonObject> open(CodexSocket socket, String existing, JsonObject server) {
        return open(socket, existing, server, "");
    }

    public static CompletableFuture<JsonObject> open(CodexSocket socket, String existing, JsonObject server,
            String lastTurn) {
        return socket.request("config/read", new JsonObject()).thenCompose(result -> {
            var inherited = result.getAsJsonObject("config").get("mcp_servers");
            var servers = new JsonObject();
            // Thread overrides merge by name. Never pass inherited URLs, commands or secrets back.
            if (inherited != null && inherited.isJsonObject()) {
                for (String name : inherited.getAsJsonObject().keySet()) {
                    var disabled = new JsonObject();
                    disabled.addProperty("enabled", false);
                    servers.add(name, disabled);
                }
            }

            var entry = server.deepCopy();
            var prior = inherited != null && inherited.isJsonObject()
                    ? inherited.getAsJsonObject().get("atelier")
                    : null;
            if (prior == null || prior.isJsonNull()) {
                configureReply(entry);
            }

            return open(socket, existing, entry, servers, lastTurn);
        });
    }

    // Scope the internal challenge response to our own thread and server. Leave tools that
    // can change the world or request player permissions under the usual Codex policy.
    private static void configureReply(JsonObject entry) {
        var reply = new JsonObject();
        reply.addProperty("approval_mode", "approve");
        var tools = new JsonObject();
        tools.add("atelier_agent_reply", reply);
        entry.add("tools", tools);
    }

    private static CompletableFuture<JsonObject> open(CodexSocket socket, String existing,
            JsonObject entry, JsonObject servers, String lastTurn) {
        entry.addProperty("enabled", true);
        entry.addProperty("required", true);
        servers.add("atelier", entry);
        var config = new JsonObject();
        config.add("mcp_servers", servers);
        var params = new JsonObject();
        params.add("config", config);
        params.addProperty("developerInstructions", BuildingGuidance.ROLE);
        if (existing.isBlank()) {
            return socket.request("thread/start", params).thenApply(CodexThreads::opened);
        }

        params.addProperty("threadId", existing);
        params.addProperty("excludeTurns", true);
        boolean fork = !lastTurn.isBlank();
        if (fork) {
            params.addProperty("lastTurnId", lastTurn);
        }

        return socket.request(fork ? "thread/fork" : "thread/resume", params).thenCompose(result -> {
            var thread = opened(result);
            String id = thread.get("id").getAsString();
            if (existing.equals(id) == fork) {
                throw new IllegalStateException("App Server returned the wrong thread");
            }

            var recent = new ArrayList<JsonElement>();
            return history(socket, id, null, HISTORY_PAGES, recent).thenApply(ignored -> {
                if (fork && (recent.isEmpty()
                        || !lastTurn.equals(recent.getFirst().getAsJsonObject().get("id").getAsString()))) {
                    throw new IllegalStateException("Unexpected fork boundary");
                }

                var turns = new JsonArray();
                for (var turn : recent.reversed()) {
                    turns.add(turn);
                }
                thread.add("turns", turns);
                return thread;
            });
        });
    }

    private static CompletableFuture<Void> history(CodexSocket socket, String thread, String cursor, int pages,
            List<JsonElement> turns) {
        var params = new JsonObject();
        params.addProperty("threadId", thread);
        params.addProperty("limit", HISTORY_PAGE_SIZE);
        params.addProperty("itemsView", "summary");
        if (cursor != null) {
            params.addProperty("cursor", cursor);
        }

        return socket.request("thread/turns/list", params).thenCompose(page -> {
            page.getAsJsonArray("data").forEach(turns::add);
            var next = page.get("nextCursor");
            if (pages == 1 || next == null || next.isJsonNull()) {
                return CompletableFuture.completedFuture(null);
            }

            return history(socket, thread, next.getAsString(), pages - 1, turns);
        });
    }

    /** A running thread can ignore a resume-time configuration override. Check the actual connection. */
    public static CompletableFuture<JsonObject> verify(CodexSocket socket, JsonObject thread, String expected) {
        var params = new JsonObject();
        params.add("threadId", thread.get("id"));
        params.addProperty("server", "atelier");
        params.addProperty("tool", "atelier_context");
        var args = new JsonObject();
        args.addProperty("help", "connection");
        params.add("arguments", args);
        return socket.request("mcpServer/tool/call", params).thenApply(result -> {
            var text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            var info = JsonParser.parseString(text).getAsJsonObject();
            if (!info.has("connection") || !expected.equals(info.get("connection").getAsString())
                    || !info.has("peer")) {
                throw new IllegalStateException("This thread does not have the current game's Atelier connection");
            }

            thread.add("atelierBridgePeer", info.get("peer"));
            return thread;
        });
    }
}
