package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Uses a per-thread MCP override. Nothing is written to the player's Codex settings. */
public final class CodexThreads {
    private static final int HISTORY_PAGE_SIZE = 16;
    private static final int RECENT_TURNS = 64;
    private static final Set<String> PERSONAL_PLANS = Set.of("free", "go", "plus", "pro");

    public record Binding(String account, String cwd) {
    }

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
        private final boolean retryable;

        private AttachFailure(String stage, boolean retryable) {
            super(stage);
            this.retryable = retryable;
        }
    }

    private static final class MissingThread extends RuntimeException {
        private final CodexSocket socket;
        private final String thread;

        private MissingThread(CodexSocket socket, String thread) {
            super("missing");
            this.socket = socket;
            this.thread = thread;
        }
    }

    private static Throwable unwrap(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }

    public static String failureKey(Throwable error) {
        Throwable failure = unwrap(error);
        if (failure instanceof MissingThread) {
            return "atelier.codex.failure.missing";
        }
        if (unauthorized(failure) || failure instanceof AttachFailure && "auth".equals(failure.getMessage())) {
            return "atelier.codex.turn.auth";
        }
        return "atelier.codex.failure." + (failure instanceof AttachFailure ? failure.getMessage() : "launch");
    }

    public static boolean retryable(Throwable error) {
        Throwable failure = unwrap(error);
        if (failure instanceof AttachFailure attach) {
            return attach.retryable;
        }
        return !(failure instanceof CodexSocket.OversizedResponse) && !unauthorized(failure)
                && (failure instanceof IOException || failure instanceof TimeoutException);
    }

    private static boolean unauthorized(Throwable failure) {
        int status = switch (failure) {
            case CodexSocket.RpcException rpc -> rpc.code();
            case WebSocketHandshakeException handshake -> handshake.getResponse().statusCode();
            default -> 0;
        };
        return status == 401 || status == 403;
    }

    public static <T> CompletableFuture<T> stage(CompletableFuture<T> request, String stage) {
        return request.exceptionally(error -> {
            Throwable failure = unwrap(error);
            if (failure instanceof AttachFailure || failure instanceof MissingThread) {
                throw new CompletionException(failure);
            }
            throw new AttachFailure(unauthorized(failure) ? "auth" : stage, retryable(failure));
        });
    }

    static boolean missing(Throwable failure, String thread) {
        if (!(unwrap(failure) instanceof CodexSocket.RpcException rpc)
                || (rpc.code() != -32600 && rpc.code() != -32602) || rpc.getMessage() == null) {
            return false;
        }
        String message = rpc.getMessage().strip().toLowerCase(Locale.ROOT);
        String id = thread.toLowerCase(Locale.ROOT);
        return switch (message) {
            case "thread not found", "no rollout found", "no thread found" -> true;
            default -> message.equals("no rollout found for thread " + id)
                    || message.equals("no rollout found for thread: " + id)
                    || message.equals("no rollout found for thread id " + id)
                    || message.equals("no rollout found for thread id: " + id)
                    || message.equals("thread not found: " + id)
                    || message.equals("thread " + id + " not found")
                    || message.equals("no thread found with id " + id)
                    || message.equals("no thread found for id " + id);
        };
    }

    public static CompletableFuture<JsonObject> open(CodexSocket socket, String existing, JsonObject server) {
        return open(socket, existing, server, "", "");
    }

    public static CompletableFuture<JsonObject> open(CodexSocket socket, String existing, JsonObject server,
            String forkTurn, String checkpoint) {
        return config(socket, server)
                .thenCompose(params -> openConfigured(socket, existing, params, forkTurn, checkpoint));
    }

    private static CompletableFuture<JsonObject> config(CodexSocket socket, JsonObject server) {
        return socket.request("config/read", new JsonObject()).thenApply(result -> {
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

            entry.addProperty("enabled", true);
            entry.addProperty("required", true);
            servers.add("atelier", entry);
            var config = new JsonObject();
            config.add("mcp_servers", servers);
            var params = new JsonObject();
            params.add("config", config);
            params.addProperty("developerInstructions", BuildingGuidance.ROLE);
            return params;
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

    private static CompletableFuture<JsonObject> openConfigured(CodexSocket socket, String existing,
            JsonObject params, String forkTurn, String checkpoint) {
        if (existing.isBlank()) {
            return socket.request("thread/start", params).thenApply(result -> checkedThread(result, "", true));
        }

        params.addProperty("threadId", existing);
        params.addProperty("excludeTurns", true);
        boolean fork = !forkTurn.isBlank();
        if (fork) {
            params.addProperty("lastTurnId", forkTurn);
        }

        var reopened = socket.request(fork ? "thread/fork" : "thread/resume", params);
        if (!fork) {
            reopened = reopened.exceptionally(error -> {
                if (missing(error, existing)) {
                    throw new MissingThread(socket, existing);
                }
                throw new CompletionException(unwrap(error));
            });
        }
        return reopened.thenCompose(result -> {
            var thread = checkedThread(result, existing, fork);
            String id = text(thread, "id");
            return history(socket::request, id, fork ? forkTurn : checkpoint, fork).thenApply(turns -> {
                thread.add("turns", turns);
                return thread;
            });
        });
    }

    private static JsonObject checkedThread(JsonObject result, String existing, boolean newThread) {
        var thread = opened(result);
        String id = text(thread, "id");
        if (id.isBlank() || existing.equals(id) == newThread) {
            throw new IllegalStateException("App Server returned the wrong thread");
        }
        return thread;
    }

    public static CompletableFuture<JsonObject> replace(CodexSocket socket, String missing, JsonObject server,
            Binding previous, Throwable proof) {
        if (!(unwrap(proof) instanceof MissingThread absent) || absent.socket != socket
                || !absent.thread.equals(missing) || previous == null) {
            return CompletableFuture.failedFuture(proof);
        }
        return account(socket).thenCompose(account -> {
            if (account.isBlank() || !account.equals(previous.account()) || workspace(previous.cwd()).isBlank()) {
                return CompletableFuture.failedFuture(new AttachFailure("resume", false));
            }
            return config(socket, server).thenCompose(params -> {
                params.addProperty("cwd", previous.cwd());
                params.addProperty("modelProvider", "openai");
                return socket.request("thread/start", params);
            }).thenApply(result -> checkedThread(result, missing, true))
                    .thenCompose(thread -> binding(socket, thread).thenApply(actual -> {
                        var turns = thread.getAsJsonArray("turns");
                        if (!previous.equals(actual) || turns != null && !turns.isEmpty()) {
                            throw new AttachFailure("resume", false);
                        }
                        return thread;
                    }));
        }).exceptionally(error -> {
            Throwable failure = unwrap(error);
            if (failure instanceof AttachFailure attach) {
                throw attach;
            }
            // The start may already have been committed. Do not retry by starting another replacement.
            throw new AttachFailure(unauthorized(failure) ? "auth" : "start", false);
        });
    }

    public static CompletableFuture<Binding> binding(CodexSocket socket, JsonObject thread) {
        String cwd = workspace(text(thread, "cwd"));
        if (cwd.isBlank() || !"openai".equals(text(thread, "modelProvider"))) {
            return CompletableFuture.completedFuture(null);
        }
        return account(socket).thenApply(account -> account.isBlank() ? null : new Binding(account, cwd));
    }

    private static String workspace(String cwd) {
        if (cwd == null || cwd.isBlank()) {
            return "";
        }
        try {
            return Path.of(cwd).isAbsolute() ? cwd : "";
        } catch (InvalidPathException ignored) {
            return "";
        }
    }

    private static CompletableFuture<String> account(CodexSocket socket) {
        var params = new JsonObject();
        params.addProperty("refreshToken", false);
        return socket.request("account/read", params).handle((reply, error) -> {
            if (error != null) {
                Throwable failure = unwrap(error);
                if (failure instanceof CodexSocket.RpcException rpc && rpc.code() == -32601) {
                    return "";
                }
                throw new CompletionException(failure);
            }
            var value = reply.get("account");
            if (value == null || !value.isJsonObject()) {
                return "";
            }
            var account = value.getAsJsonObject();
            String email = text(account, "email").strip();
            String plan = text(account, "planType");
            // account/read gives only email/plan for ChatGPT, not a tenant ID for shared plans.
            if (!"chatgpt".equals(text(account, "type")) || email.isBlank() || !PERSONAL_PLANS.contains(plan)) {
                return "";
            }
            try {
                var digest = MessageDigest.getInstance("SHA-256");
                return HexFormat.of().formatHex(digest.digest(("atelier-codex\n" + email)
                        .getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException(unavailable);
            }
        });
    }

    static CompletableFuture<JsonArray> history(BiFunction<String, JsonObject, CompletableFuture<JsonObject>> request,
            String thread, String checkpoint, boolean fork) {
        var turns = new ArrayList<JsonElement>();
        return turnPages(request, thread, checkpoint, fork, null, new HashSet<>(), turns).thenApply(ignored -> {
            var ordered = new JsonArray(turns.size());
            turns.reversed().forEach(ordered::add);
            return ordered;
        });
    }

    private static CompletableFuture<Void> turnPages(
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> request, String thread, String checkpoint,
            boolean fork, String cursor, Set<String> cursors, List<JsonElement> turns) {
        var params = historyParams(thread, cursor);
        params.addProperty("sortDirection", "desc");
        params.addProperty("itemsView", "summary");
        return page(request, "thread/turns/list", params, HISTORY_PAGE_SIZE).exceptionallyCompose(error -> {
            if (!(unwrap(error) instanceof CodexSocket.OversizedResponse)) {
                return CompletableFuture.failedFuture(unwrap(error));
            }
            params.addProperty("itemsView", "notLoaded");
            return page(request, "thread/turns/list", params, 1);
        }).thenCompose(page -> {
            var entries = page.getAsJsonArray("data");
            CompletableFuture<Void> loaded = CompletableFuture.completedFuture(null);
            for (var entry : entries) {
                var turn = entry.getAsJsonObject();
                String id = text(turn, "id");
                boolean boundary = id.equals(checkpoint);
                if (id.isBlank() || fork && !boundary || boundary && "inProgress".equals(text(turn, "status"))) {
                    return CompletableFuture.failedFuture(new IllegalStateException("Unexpected history boundary"));
                }
                turns.add(turn);
                if ("notLoaded".equals(text(params, "itemsView"))
                        || !turn.has("items") || !turn.get("items").isJsonArray()) {
                    var items = new JsonArray();
                    loaded = loaded.thenCompose(ignored -> itemPages(request, thread, id, null, new HashSet<>(), items))
                            .thenRun(() -> turn.add("items", items));
                }
                if (boundary || checkpoint.isBlank() && turns.size() >= RECENT_TURNS) {
                    return loaded;
                }
            }
            String next = text(page, "nextCursor");
            if (next.isBlank()) {
                return checkpoint.isBlank()
                        ? loaded
                        : CompletableFuture.failedFuture(new IllegalStateException("Saved history boundary not found"));
            }
            if (!cursors.add(next)) {
                return CompletableFuture
                        .failedFuture(new IllegalStateException("App Server repeated a history cursor"));
            }
            return loaded.thenCompose(ignored -> turnPages(request, thread, checkpoint, fork, next, cursors, turns));
        });
    }

    private static CompletableFuture<Void> itemPages(
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> request, String thread, String turn,
            String cursor, Set<String> cursors, JsonArray items) {
        var params = historyParams(thread, cursor);
        params.addProperty("turnId", turn);
        params.addProperty("sortDirection", "asc");
        return page(request, "thread/items/list", params, HISTORY_PAGE_SIZE).thenCompose(page -> {
            for (var entry : page.getAsJsonArray("data")) {
                var stored = entry.getAsJsonObject();
                if (!turn.equals(text(stored, "turnId"))) {
                    return CompletableFuture.failedFuture(
                            new IllegalStateException("App Server returned the wrong turn"));
                }
                var item = stored.getAsJsonObject("item");
                switch (text(item, "type")) {
                    case "userMessage", "agentMessage", "contextCompaction" -> items.add(item);
                    default -> {
                    }
                }
            }
            String next = text(page, "nextCursor");
            if (next.isBlank()) {
                return CompletableFuture.completedFuture(null);
            }
            if (!cursors.add(next)) {
                return CompletableFuture.failedFuture(new IllegalStateException("App Server repeated an item cursor"));
            }
            return itemPages(request, thread, turn, next, cursors, items);
        });
    }

    private static JsonObject historyParams(String thread, String cursor) {
        var params = new JsonObject();
        params.addProperty("threadId", thread);
        if (cursor != null) {
            params.addProperty("cursor", cursor);
        }
        return params;
    }

    private static CompletableFuture<JsonObject> page(
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> request, String method,
            JsonObject params, int limit) {
        var query = params.deepCopy();
        query.addProperty("limit", limit);
        return request.apply(method, query)
                .exceptionallyCompose(error -> limit > 1 && unwrap(error) instanceof CodexSocket.OversizedResponse
                        ? page(request, method, params, limit / 2)
                        : CompletableFuture.failedFuture(unwrap(error)));
    }

    private static String text(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : "";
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
            if (!expected.equals(text(info, "connection")) || text(info, "peer").isBlank()) {
                throw new IllegalStateException("This thread does not have the current game's Atelier connection");
            }

            thread.add("atelierBridgePeer", info.get("peer"));
            return thread;
        });
    }
}
