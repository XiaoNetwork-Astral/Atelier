package me.bluefunny.atelier.client;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.util.TriState;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.bridge.LocalBridge.Peer;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.CodexChat;
import me.bluefunny.atelier.protocol.CodexTranscript;
import me.bluefunny.atelier.protocol.Mailbox;
import me.bluefunny.atelier.subscription.PlanInference;

final class ApiSwitchChecks {
    private record Request(String path, String model, boolean matchingKey, String messages) {
    }

    private enum UseAccess {
        DEFAULT,
        UNAVAILABLE,
        DENIED
    }

    private static ApiProfile profile(HttpServer server, String path, String model) {
        var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + path);
        return new ApiProfile(endpoint, "fixture-" + model,
                new ApiOptions(ApiOptions.Format.CHAT, model, false, false, "", null, null, null, 30));
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static JsonObject toolCall(String id, String name, String arguments) {
        var function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments);
        var tool = new JsonObject();
        tool.addProperty("id", id);
        tool.addProperty("type", "function");
        tool.add("function", function);
        return tool;
    }

    private static JsonObject toolResult(Request request, String id) {
        for (var item : JsonParser.parseString(request.messages()).getAsJsonArray()) {
            var message = item.getAsJsonObject();
            if (message.has("tool_call_id") && id.equals(message.get("tool_call_id").getAsString())) {
                return JsonParser.parseString(message.get("content").getAsString()).getAsJsonObject();
            }
        }
        throw new AssertionError("Missing tool response for " + id);
    }

    private static void localWithoutUse(ClientGameTestContext context, HttpServer server,
            List<Request> requests, AtomicReference<UseAccess> access) {
        var root = AtelierClient.session();
        var position = new BlockPos(23, 90, 1);
        var beforeBlock = context.computeOnClient(c -> c.level.getBlockState(position));
        int selection = context.computeOnClient(c -> {
            root.anchors().clear();
            root.anchors().add(position);
            root.draft("Unsubmitted beta draft");
            return root.anchors().lastId();
        });
        for (var state : List.of(UseAccess.UNAVAILABLE, UseAccess.DENIED)) {
            boolean pending = state == UseAccess.UNAVAILABLE;
            String model = pending ? "pending-access" : "revoked-access";
            String notice = pending ? "atelier.access_failed" : "atelier.access.revoked";
            int before = requests.size();
            access.set(state);
            context.waitFor(c -> I18n.get(notice).equals(root.externalAccessProblem()), 100);
            context.runOnClient(c -> {
                if (!pending) {
                    var previous = c.screen;
                    var api = root.chatApi();
                    c.setScreen(new ConnectionScreen(previous, root));
                    try {
                        ConnectionScreenTest.press(c, "atelier.modes");
                        ConnectionScreenTest.press(c, "atelier.harness");
                        ConnectionScreenTest.press(c, "atelier.claude_open");
                        check(root.chatApi() == api && root.activeMode() == AtelierSession.Mode.API,
                                "Denied Claude switch closed the player's API session");
                    } finally {
                        c.setScreen(previous);
                    }
                }
                check(root.draft().equals("Unsubmitted beta draft") && root.anchors().find(selection) != null
                        && root.lines().stream().anyMatch(line -> line.text().equals("public-beta")),
                        "Losing site access or rejecting a switch erased the player's text or selection");
                root.applyApi(profile(server, "beta", model));
                check(root.send("local-only-" + model), "Site permission blocked the player's local question");
            });
            context.waitFor(c -> requests.size() >= before + 2 && !root.busy(), 200);
            var followUp = requests.get(before + 1);
            check(requests.size() == before + 2 && followUp.path().equals("/beta")
                    && followUp.model().equals(model) && followUp.matchingKey(),
                    "Access change replayed work or transferred the question to a different provider");
            var help = toolResult(followUp, model + "-help");
            check(help.get("tool").getAsString().equals("atelier_section")
                    && !help.get("usage").getAsString().isBlank(), "Site permission blocked local help");
            for (var operation : List.of("read", "write")) {
                var denied = toolResult(followUp, model + "-" + operation);
                check(!denied.get("ok").getAsBoolean(), "Unauthorized site " + operation + " succeeded");
                check(denied.get("error").getAsString().equals(I18n.get(notice))
                        && denied.get("code").getAsString().equals(pending ? "access_pending" : "access_revoked"),
                        "Site " + operation + " did not distinguish a pending decision from an explicit denial");
            }
            context.runOnClient(c -> {
                check(root.lines().stream().anyMatch(line -> line.text().equals("received-" + model)),
                        "The answer to the local question did not reach chat");
                check(!root.design().hasDraft() && c.level.getBlockState(position).equals(beforeBlock),
                        "An unauthorized write changed the draft or world");
            });
        }
    }

    private static void stalledPlan(ClientGameTestContext context, HttpServer server, List<Request> requests,
            AtomicInteger planRegion) {
        var root = AtelierClient.session();
        int before = requests.size();
        context.runOnClient(c -> {
            root.anchors().clear();
            root.anchors().add(new BlockPos(24, 90, 1));
            planRegion.set(root.anchors().lastId());
            root.connectApi(profile(server, "planning", "planning").connect());
        });
        context.waitFor(c -> root.usageAllowed() && root.accessReady().isDone()
                && !root.accessReady().isCompletedExceptionally(), 100);
        context.runOnClient(c -> check(root.send("Inspect the selection before drafting."), "Plan request refused"));
        context.waitFor(c -> root.runState() == AtelierSession.RunState.PAUSED
                && !root.results().owns(planRegion.get()) && root.link().idle(), 200);
        check(requests.size() == before + 2
                && toolResult(requests.getLast(), "plan-only").get("current").getAsString().equals("inspect")
                && toolResult(requests.getLast(), "claim-only").getAsJsonArray("regions").get(0)
                        .getAsInt() == planRegion.get(),
                "The plan-only turn did not establish its checklist and selection claim");
        context.runOnClient(c -> check(!root.results().claimed() && root.tasks().active().equals("inspect")
                && root.tasks().describe(false).get("paused").getAsString().equals("stalled")
                && root.lines().stream().anyMatch(line -> line.text().equals(I18n.get("atelier.task.stalled"))),
                "An unfinished plan did not pause and release its selection without another model turn"));
    }

    private static void checkSavedModel(Minecraft client, AtelierSession root, String scope, String model,
            String effort) {
        var archive = new ConversationArchive();
        try {
            var legacy = AtelierPaths.legacy(FabricLoader.getInstance().getConfigDir());
            archive.open(AtelierPaths.conversationDirectory(root.configDirectory(), legacy), client);
            var saved = archive.pages().stream().flatMap(page -> page.chats().stream())
                    .filter(chat -> chat.scope().toString().equals(scope)).findFirst().orElseThrow();
            check(saved.model().equals(model) && saved.effort().equals(effort),
                    "Disconnect lost the conversation model or thinking level: " + saved.model() + "/"
                            + saved.effort());
        } finally {
            archive.close();
        }
    }

    private static void rememberModels(Minecraft client, AtelierSession root, HttpServer server) {
        var direct = profile(server, "archived", "initial-api").connect();
        root.connectApi(direct);
        root.title("Saved API chat");
        root.conversations().checkpoint();
        direct.configure(direct.options().withModel("chosen-api", "high"));
        String scope = root.scope;
        root.disconnect();
        checkSavedModel(client, root, scope, "chosen-api", "high");

        var plan = new PlanInference(() -> {
            throw new AssertionError("Archiving must not request a Plan credential");
        }, "initial-plan", false, "low");
        root.connectApi(plan);
        root.title("Saved Plan chat");
        root.conversations().checkpoint();
        plan.configure("chosen-plan", "medium", false);
        scope = root.scope;
        root.disconnect();
        checkSavedModel(client, root, scope, "chosen-plan", "medium");
    }

    private static void checkBridgeVision(ClientGameTestContext context, Method request, AtelierSession session,
            long generation, boolean channel, boolean managed, boolean images) {
        var reply = CompletableFuture.supplyAsync(() -> {
            try {
                return (CompletableFuture<?>) request.invoke(session, generation, null, channel,
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }).thenCompose(response -> response);
        context.waitFor(c -> reply.isDone(), 100);
        var result = JsonParser.parseString((String) reply.join()).getAsJsonObject().getAsJsonObject("result");
        var tools = result.getAsJsonArray("tools").asList().stream().map(item -> item.getAsJsonObject()).toList();
        check(tools.stream().anyMatch(tool -> "atelier_capture".equals(tool.get("name").getAsString())) == images,
                "Bridge published the wrong camera availability");
        var contextSchema = tools.stream().filter(tool -> "atelier_context".equals(tool.get("name").getAsString()))
                .findFirst().orElseThrow().getAsJsonObject("inputSchema");
        check(contextSchema.getAsJsonObject("properties").has("message_id") == managed,
                "Bridge published stale Codex-only selection lookup capability");
        var survey = tools.stream().filter(tool -> "atelier_survey".equals(tool.get("name").getAsString()))
                .findFirst().orElseThrow();
        String description = survey.get("description").getAsString();
        var modes = survey.getAsJsonObject("inputSchema").getAsJsonObject("properties").getAsJsonObject("mode")
                .getAsJsonArray("enum");
        check(modes.asList().stream().anyMatch(mode -> "map".equals(mode.getAsString()))
                && description.contains("等高图") && description.contains("options.image") == images,
                "Bridge did not preserve text map discovery while adjusting the image option: " + survey);
    }

    private static void bridgeVision(ClientGameTestContext context) throws ReflectiveOperationException {
        // Supply an attached model catalog without requiring an installed Codex process.
        var managed = AtelierSession.class.getDeclaredField("codexCatalog");
        var codex = AtelierSession.class.getDeclaredField("codex");
        var generation = AtelierSession.class.getDeclaredField("generation");
        var settings = Workspace.class.getDeclaredField("settings");
        var request = AtelierSession.class.getDeclaredMethod("bridgeRequest", long.class, Peer.class, boolean.class,
                String.class);
        for (var member : List.of(managed, codex, generation, settings, request)) {
            member.setAccessible(true);
        }

        var images = new AtomicBoolean();
        var session = context.computeOnClient(c -> new AtelierSession());
        var preferences = context.computeOnClient(c -> {
            try {
                var properties = (Properties) settings.get(session.workspace());
                properties.setProperty("codex.vision", "false");
                managed.setBoolean(session, true);
                return properties;
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            }
        });

        try {
            long connected = generation.getLong(session);
            checkBridgeVision(context, request, session, connected, false, true, false);
            context.runOnClient(c -> preferences.setProperty("codex.vision", "true"));
            checkBridgeVision(context, request, session, connected, false, true, true);
            context.runOnClient(c -> preferences.setProperty("codex.vision", "auto"));
            checkBridgeVision(context, request, session, connected, false, true, false);

            var chat = context.computeOnClient(c -> {
                var attached = new CodexChat(c, new Mailbox(), "fixture-thread", new CodexTranscript(), ignored -> {
                }, (message, delivery) -> {
                }, (method, params) -> {
                    check("model/list".equals(method), "Unexpected fixture RPC: " + method);
                    return CompletableFuture.completedFuture(JsonParser.parseString(
                            "{\"data\":[{\"model\":\"fixture-model\",\"vision\":" + images.get() + "}]}")
                            .getAsJsonObject());
                });
                try {
                    codex.set(session, attached);
                } catch (IllegalAccessException failure) {
                    throw new AssertionError(failure);
                }
                attached.history(JsonParser.parseString("{\"model\":\"fixture-model\",\"turns\":[]}")
                        .getAsJsonObject());
                attached.refreshModels();
                return attached;
            });
            context.waitFor(c -> !chat.models().loading(), 100);
            checkBridgeVision(context, request, session, connected, false, true, false);

            images.set(true);
            context.runOnClient(c -> chat.refreshModels());
            context.waitFor(c -> !chat.models().loading(), 100);
            checkBridgeVision(context, request, session, connected, false, true, true);

            context.runOnClient(c -> preferences.setProperty("codex.vision", "false"));
            checkBridgeVision(context, request, session, connected, false, true, false);
        } finally {
            context.runOnClient(c -> session.disconnect());
        }

        long replacement = generation.getLong(session);
        checkBridgeVision(context, request, session, replacement, false, false, true);
        checkBridgeVision(context, request, session, replacement, true, false, true);
    }

    static void run(ClientGameTestContext context) {
        var root = AtelierClient.session();
        var book = root.conversations();
        context.runOnClient(c -> check(book.all().isEmpty(), "API switch fixture requires an empty history"));
        var requests = new CopyOnWriteArrayList<Request>();
        var planRegion = new AtomicInteger();
        var release = new CompletableFuture<Void>();
        var interrupted = new CompletableFuture<Void>();
        var access = new AtomicReference<>(UseAccess.DEFAULT);
        var playerId = context.computeOnClient(c -> c.player.getUUID());
        PermissionCheckEvent.EVENT.register((source, node) -> {
            if (!node.equals("atelier.use") || !(source instanceof CommandSourceStack stack)
                    || stack.getEntity() == null || !playerId.equals(stack.getEntity().getUUID())) {
                return TriState.DEFAULT;
            }
            return switch (access.get()) {
                case DEFAULT -> TriState.DEFAULT;
                case DENIED -> TriState.FALSE;
                case UNAVAILABLE -> throw new IllegalStateException("Fixture permission provider unavailable");
            };
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/", exchange -> {
                try (exchange) {
                    var request = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                            StandardCharsets.UTF_8)).getAsJsonObject();
                    String model = request.get("model").getAsString();
                    String path = exchange.getRequestURI().getPath();
                    var calls = request.getAsJsonArray("messages").toString();
                    var auth = exchange.getRequestHeaders().getFirst("Authorization");
                    requests.add(new Request(path, model, ("Bearer fixture-" + model).equals(auth), calls));

                    var answer = new JsonObject();
                    answer.addProperty("role", "assistant");
                    if (model.equals("first") && !calls.contains("fixtureTitle")) {
                        release.join();
                        var tools = new JsonArray();
                        tools.add(toolCall("fixtureTitle", "atelier_team", "{\"op\":\"title\",\"name\":\"Fixture\"}"));
                        answer.add("tool_calls", tools);
                    } else if (model.equals("planning") && !calls.contains("plan-only")) {
                        var tools = new JsonArray();
                        tools.add(toolCall("plan-only", "atelier_task",
                                "{\"op\":\"set\",\"steps\":[{\"id\":\"inspect\",\"title\":\"Inspect the area\"}]}"));
                        tools.add(toolCall("claim-only", "atelier_action",
                                "{\"op\":\"claim\",\"regions\":[" + planRegion.get() + "]}"));
                        answer.add("tool_calls", tools);
                    } else if (model.endsWith("-access") && !calls.contains(model + "-help")) {
                        var tools = new JsonArray();
                        tools.add(toolCall(model + "-help", "atelier_context", "{\"help\":\"section\"}"));
                        tools.add(toolCall(model + "-read", "atelier_section",
                                "{\"from\":[23,90,1],\"to\":[23,90,1],\"source\":\"world\"}"));
                        tools.add(toolCall(model + "-write", "atelier_build",
                                "{\"parts\":[{\"from\":[23,90,1],\"block\":\"glass\"}]}"));
                        answer.add("tool_calls", tools);
                    } else {
                        if (model.equals("blocked")) {
                            interrupted.join();
                        }

                        answer.addProperty("content", "received-" + model);
                    }
                    String finish = answer.has("tool_calls") ? "tool_calls" : "stop";
                    byte[] body = ("""
                            {"choices":[{"finish_reason":"%s","message":%s}]}
                            """.formatted(finish, answer)).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();

            try {
                context.runOnClient(c -> {
                    root.anchors().add(new BlockPos(23, 90, 1));
                    root.applyApi(profile(server, "alpha", "first"));
                    check(root.send("private-alpha"), "Initial request refused");
                });
                context.waitFor(c -> requests.size() == 1, 200);
                var other = context.computeOnClient(c -> {
                    var original = root.chatApi();
                    root.applyApi(profile(server, "alpha", "superseded"));
                    root.applyApi(profile(server, "alpha", "second"));
                    check(root.chatApi() == original && root.busy()
                            && root.liveApiProfile().options().model().equals("first")
                            && root.pendingApiProfile().options().model().equals("second"),
                            "Applying settings cancelled the active request or hid the pending destination");
                    book.create();
                    var created = book.active();
                    check(created != root && created.chatApi().options().model().equals("second"),
                            "New conversation did not use the latest API profile");
                    check(created.send("second-conversation"), "Parallel request refused");
                    return created;
                });

                context.waitFor(c -> requests.size() >= 2 && !other.busy(), 200);
                release.complete(null);
                context.waitFor(c -> requests.size() >= 3 && !root.busy()
                        && root.chatApi().options().model().equals("second"), 200);
                check(requests.stream().map(Request::model).toList().equals(List.of("first", "second", "first"))
                        && requests.get(2).messages().contains("fixtureTitle"), "A tool follow-up crossed providers");
                context.runOnClient(c -> check(root.send("same-endpoint"), "Follow-up refused"));
                context.waitFor(c -> requests.size() >= 4 && !root.busy(), 200);
                check(requests.get(3).model().equals("second") && requests.get(3).messages().contains("private-alpha"),
                        "Same endpoint lost the transcript or retained the old model");
                var earlier = context.computeOnClient(c -> {
                    var local = other.chatApi();
                    local.configure(local.options().withModel("local-alpha", "high"));
                    root.applyApi(profile(server, "alpha", "blocked"));
                    check(other.chatApi().options().model().equals("local-alpha")
                            && other.chatApi().options().effort().equals("high"),
                            "Applying a shared profile overwrote a valid per-chat model and reasoning level");
                    check(book.branch(other, null), "Could not branch the completed local conversation");
                    var branch = book.active();
                    check(branch != other && branch.chatApi().options().model().equals("local-alpha")
                            && branch.chatApi().options().effort().equals("high"),
                            "Branching restored the shared model instead of the source conversation's model");
                    check(root.send("pause-at-alpha"), "Interrupt fixture refused");
                    return root.scope;
                });

                context.waitFor(c -> requests.size() == 5, 200);
                context.runOnClient(c -> {
                    root.applyApi(profile(server, "beta", "third"));
                    check(root.busy() && root.chatApi().options().model().equals("blocked")
                            && root.pendingApiProfile().endpoint().getPath().equals("/beta"),
                            "Changing endpoints stopped ongoing work or retained the old pending destination");
                    root.draft("Hold this until beta");
                    check(!root.send(root.draft()) && root.draft().equals("Hold this until beta"),
                            "A pending endpoint switch sent or discarded the next player draft");
                    root.interrupt();
                    check(root.send("public-beta"), "New endpoint refused a request after stop");
                });
                interrupted.complete(null);
                context.waitFor(c -> requests.size() >= 6 && !root.busy(), 200);
                var last = requests.getLast();
                check(requests.size() == 6 && last.path().equals("/beta") && last.model().equals("third")
                        && last.messages().contains("public-beta") && !last.messages().contains("private-alpha")
                        && !last.messages().contains("pause-at-alpha")
                        && requests.stream().noneMatch(request -> request.messages().contains("Hold this until beta"))
                        && requests.stream().allMatch(Request::matchingKey),
                        "Endpoint change transferred history or mismatched API credentials");
                context.runOnClient(
                        c -> check(!earlier.equals(root.scope) && root.connectionKey().equals("atelier.online"),
                                "New endpoint retained the previous authorization or was not verified"));
                localWithoutUse(context, server, requests, access);
                access.set(UseAccess.DEFAULT);
                context.waitFor(c -> root.externalAccessProblem() == null, 100);
                context.runOnClient(c -> {
                    root.applyApi(profile(server, "alpha", "fourth"));
                    check(book.all().stream().anyMatch(s -> s.scope.equals(earlier)
                            && s.lines().stream().anyMatch(l -> l.text().equals("private-alpha"))),
                            "Returning to an endpoint lost the archived conversation");
                    check(root.draft().equals("Unsubmitted beta draft"),
                            "Applying an endpoint without sending changed the unsent draft");
                });
                stalledPlan(context, server, requests, planRegion);
                context.runOnClient(c -> rememberModels(c, root, server));
            } finally {
                access.set(UseAccess.DEFAULT);
                release.complete(null);
                interrupted.complete(null);
                server.stop(0);
                context.runOnClient(c -> {
                    root.disconnect();
                    root.anchors().clear();
                    root.clearConversation();
                    root.draft("");
                });
            }
        } catch (IOException failure) {
            throw new AssertionError("Local API fixture failed", failure);
        }

        context.waitFor(c -> root.link().idle(), 100);
        context.runOnClient(c -> {
            for (var saved : book.all()) {
                check(book.remove(saved), "Failed to retire a completed API switch fixture");
            }
        });
        try {
            bridgeVision(context);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Managed bridge vision fixture failed", failure);
        }
        System.out.println("Atelier API hot switch: parallel, multi-call, stop, endpoint isolation and restore passed");
    }
}
