package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.McpServer;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.subscription.PlanInference;
import me.bluefunny.atelier.subscription.SignIn;

/** Replays the session lifecycle in the isolated save while normal client ticks attach the selected transport. */
final class ConnectionRestoreProbe {
    private static final String SUBSCRIPTION_DRAFT = "Fixture subscription restore draft";
    private static final String API_DRAFT = "Fixture API restore draft";
    private static final String API_HISTORY = "Fixture API historical draft";
    private static final String SUBSCRIPTION_HISTORY = "Fixture selected subscription draft";
    private static final String UNOPENED_HISTORY = "Fixture unopened subscription draft";

    private enum Change {
        SWITCH_MODE,
        LEAVE_WORLD,
        REVOKE
    }

    private final AtelierSession session;
    private final ApiProfile profile;
    private final Supplier<SignIn> login;
    private final Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> models;
    private final IntSupplier apiRequests;
    private final Method selectionReady;
    private final Method usage;
    private final Method source;
    private final long permissionGeneration;
    private final String subscriptionProvider;
    private final RestoreTurns turns;
    private SignIn restoring;
    private CompletableFuture<List<ModelChoice>> reply;
    private CompletableFuture<List<ModelChoice>> delivery;

    ConnectionRestoreProbe(AtelierSession session, ApiProfile profile, Supplier<SignIn> login,
            Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> models,
            IntSupplier apiRequests, HttpServer replay) {
        this.session = session;
        this.profile = profile;
        this.login = login;
        this.models = models;
        this.apiRequests = apiRequests;
        subscriptionProvider = session.workspace().selectedProvider();
        require(subscriptionProvider != null && subscriptionProvider.startsWith("SUBSCRIPTION:")
                && session.usageAllowed(), "Expected an authorized subscription in the disposable login world");
        selectionReady = method("selectionReady");
        usage = method("usage", boolean.class, long.class);
        source = method("subscriptionRestoreSource", Supplier.class, Function.class, Function.class);
        permissionGeneration = (long) invoke(method("accessGeneration"));
        turns = new RestoreTurns(replay, profile);
    }

    SignIn run(ClientGameTestContext context) {
        Supplier<SignIn> loginSource = this::openLogin;
        Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> catalog = this::hold;
        Function<Supplier<CompletableFuture<String>>, PlanInference> inference = turns::inference;
        var restoreSource = context
                .computeOnClient(client -> (Runnable) invoke(source, loginSource, catalog, inference));
        try {
            context.runOnClient(client -> {
                client.setScreen(null);
                session.draft(SUBSCRIPTION_DRAFT);
                seedHistories(SUBSCRIPTION_HISTORY, UNOPENED_HISTORY);
                session.interrupt();
                session.leave();
            });
            enter(context, profile.providerKey(), false);
            context.waitFor(client -> session.ready(), 200);
            context.runOnClient(client -> {
                var direct = session.chatApi();
                require(session.activeMode() == Mode.API && direct != null && direct.calls() == 0
                        && profile.endpoint().equals(direct.profile().endpoint())
                        && profile.options().model().equals(direct.options().model())
                        && profile.providerKey().equals(session.workspace().selectedProvider())
                        && session.subscriptionLogin() == null && session.conversations().active() == session
                        && session.draft().isEmpty() && session.lines().isEmpty() && detached(SUBSCRIPTION_DRAFT)
                        && restoring == null && apiRequests.getAsInt() == 0,
                        "World entry did not attach the selected API with subscription history detached");
                session.draft(API_DRAFT);
                session.interrupt();
                session.leave();
            });
            enter(context, profile.providerKey(), false);
            context.waitFor(client -> session.ready(), 200);
            context.runOnClient(client -> {
                var direct = session.chatApi();
                require(direct != null && direct.calls() == 0 && session.conversations().active() == session
                        && detached(SUBSCRIPTION_DRAFT),
                        "Opening the stopped API conversation replayed a request or changed provider");
            });
            checkWork(context, session, null, API_DRAFT);
            context.runOnClient(client -> {
                require(session.chatApi().calls() == 1, "The restored API did not make exactly one fresh request");
                session.leave();
            });
            enter(context, profile.providerKey(), false);
            context.waitFor(client -> session.ready(), 200);
            context.waitTicks(3);
            context.runOnClient(client -> {
                turns.check();
                require(session.chatApi() != null && session.chatApi().calls() == 0
                        && session.conversations().active() == session,
                        "Automatic API restore made a new request for archived input");
                checkArchivedInput(session, Mode.API, API_DRAFT);
                seedHistories(API_HISTORY);
                session.disconnect();
                session.connectApi(profile.connect());
                session.conversations().select(history(SUBSCRIPTION_HISTORY));
                client.setScreen(new AtelierScreen(session, session.anchors()));
            });
            context.waitTicks(2);
            var apiHistory = context.computeOnClient(client -> {
                var foreign = history(SUBSCRIPTION_HISTORY);
                require(session.conversations().active() == foreign && !foreign.connected()
                        && !session.conversations().canResume(foreign),
                        "Opening subscription history while using API changed providers or attached the chat");
                var history = history(API_HISTORY);
                require(!history.connected(), "An unopened API conversation attached in the background");
                session.conversations().select(history);
                return history;
            });
            context.waitFor(client -> apiHistory.ready(), 200);
            context.runOnClient(client -> {
                require(apiHistory.chatApi() != null && apiHistory.chatApi().calls() == 0
                        && session.conversations().active() == apiHistory && API_HISTORY.equals(apiHistory.draft())
                        && detached(SUBSCRIPTION_HISTORY) && apiRequests.getAsInt() == 0,
                        "Opening API history missed its existing chat or sent input");
                session.conversations().select(session);
                client.setScreen(null);
                session.leave();
            });

            for (var change : Change.values()) {
                enter(context, subscriptionProvider, false);
                waitForCatalog(context);
                context.runOnClient(client -> {
                    var available = reply.join();
                    switch (change) {
                        case SWITCH_MODE -> session.workspace().selectMode(Mode.API);
                        case LEAVE_WORLD -> session.leave();
                        case REVOKE -> {
                            invoke(usage, false, permissionGeneration + 1);
                            require(!session.usageAllowed(), "The fixture did not revoke usage");
                        }
                    }
                    require(delivery.complete(available), "The fixture catalog was delivered before " + change);
                });
                context.waitTicks(3);
                context.runOnClient(client -> {
                    idle("after late catalog at " + change);
                    Mode selected = change == Change.SWITCH_MODE ? Mode.API : Mode.SUBSCRIPTION;
                    require(restoring.activeAccount() == null && session.workspace().selectedMode() == selected,
                            "The late catalog retained its account or changed the selected mode at " + change);
                    if (change != Change.LEAVE_WORLD) {
                        session.leave();
                    }
                });
            }

            var selected = openSubscriptionHistory(context);
            checkWork(context, selected, session, SUBSCRIPTION_HISTORY);
            context.runOnClient(client -> {
                session.conversations().select(session);
                client.setScreen(null);
                session.leave();
            });

            var reopened = openSubscriptionHistory(context);
            context.waitTicks(3);
            context.runOnClient(client -> {
                turns.check();
                checkArchivedInput(reopened, Mode.SUBSCRIPTION, SUBSCRIPTION_HISTORY);
                reopened.disconnect();
            });
            context.waitTicks(3);
            return context.computeOnClient(client -> {
                require(!reopened.connected() && session.conversations().canResume(reopened),
                        "An explicitly disconnected conversation reopened without a click");
                ConnectionScreenTest.press(client, "atelier.conversation.resume");
                require(reopened.ready() && session.conversations().active() == reopened,
                        "The disconnected conversation could not be manually restored");
                session.conversations().select(session);
                client.setScreen(null);
                turns.check();
                require(session.activeMode() == Mode.SUBSCRIPTION && session.subscriptionLogin() == restoring
                        && session.planProvider() != null && session.chatApi() == null
                        && subscriptionProvider.equals(session.workspace().selectedProvider())
                        && session.conversations().active() == session && SUBSCRIPTION_DRAFT.equals(session.draft())
                        && detached(API_DRAFT) && apiRequests.getAsInt() == 0,
                        "World entry did not attach the saved subscription with API history detached");
                return restoring;
            });
        } finally {
            context.runOnClient(client -> restoreSource.run());
            turns.close();
        }
    }

    private AtelierSession openSubscriptionHistory(ClientGameTestContext context) {
        enter(context, subscriptionProvider, true);
        waitForCatalog(context);
        var selected = context.computeOnClient(client -> {
            var history = history(SUBSCRIPTION_HISTORY);
            session.conversations().select(history);
            client.setScreen(new AtelierScreen(session, session.anchors()));
            return history;
        });
        context.waitTicks(2);
        context.runOnClient(client -> {
            require(!selected.connected() && !selected.connecting() && detached(UNOPENED_HISTORY),
                    "Archived chats connected before the subscription controller was ready");
            require(delivery.complete(reply.join()), "The catalog was delivered before the fixture released it");
        });
        context.waitFor(client -> selected.ready(), 200);
        context.runOnClient(client -> {
            require(selected.planProvider() != null && session.conversations().active() == selected
                    && SUBSCRIPTION_HISTORY.equals(selected.draft()) && selected.queued().isEmpty()
                    && detached(UNOPENED_HISTORY),
                    "A ready subscription did not restore just the open conversation without sending its draft");
        });
        return selected;
    }

    private static String freshInstruction(Mode mode) {
        return "Place one stone for the fresh " + mode + " instruction.";
    }

    private static void checkArchivedInput(AtelierSession chat, Mode mode, String draft) {
        try {
            require(chat.activeMode() == mode && (boolean) method("constructionPaused").invoke(chat)
                    && draft.equals(chat.draft()) && !chat.busy() && chat.queued().isEmpty()
                    && chat.lines().stream().filter(AtelierScreen.Line::player)
                            .map(AtelierScreen.Line::text).toList().equals(List.of(freshInstruction(mode))),
                    "Automatic restore lost, repeated, or granted construction from an archived instruction");
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not observe the restored work gate", failure);
        }
    }

    private void checkWork(ClientGameTestContext context, AtelierSession chat, AtelierSession sibling, String draft) {
        var check = context.computeOnClient(client -> {
            try {
                return new WorkCheck(client, chat, sibling, draft);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not observe the restored work gate", failure);
            }
        });
        context.waitFor(client -> {
            try {
                return check.tick(client);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not exercise the restored work gate", failure);
            }
        }, 200);
    }

    private void enter(ClientGameTestContext context, String provider, boolean usageFirst) {
        context.runOnClient(client -> {
            require(client.level != null && client.player != null && client.getSingleplayerServer() != null,
                    "World restore requires a live disposable singleplayer world");
            turns.check();
            restoring = null;
            reply = null;
            delivery = null;
            session.workspace().rememberProvider(provider);
            session.join(client.level);
            require(!session.usageAllowed() && !selectionReady(), "World join did not reset usage and selection");
            if (usageFirst) {
                invoke(usage, true, permissionGeneration);
            }
            idle("just after world join");
        });
        if (!usageFirst) {
            context.waitFor(client -> selectionReady(), 200);
            context.runOnClient(client -> {
                idle("before permission grant");
                require(!session.usageAllowed() && restoring == null,
                        "World restore read the saved login before usage permission");
                invoke(usage, true, permissionGeneration);
            });
        }
    }

    private void waitForCatalog(ClientGameTestContext context) {
        context.waitFor(client -> reply != null && reply.isDone(), 200);
        context.runOnClient(client -> require(!session.connected() && session.connecting()
                && session.subscriptionLogin() == null && restoring.activeAccount() != null && detached(API_DRAFT),
                "World entry did not hold the restored account while awaiting its catalog"));
    }

    private SignIn openLogin() {
        require(restoring == null && session.workspace().selectedMode() == Mode.SUBSCRIPTION
                && session.usageAllowed() && selectionReady(), "Unexpected or premature saved-login restore");
        restoring = login.get();
        return restoring;
    }

    private CompletableFuture<List<ModelChoice>> hold(Supplier<CompletableFuture<String>> tokens) {
        require(delivery == null && restoring != null && restoring.hasPlanAccess(),
                "The world restore requested an unexpected catalog");
        reply = models.apply(tokens);
        delivery = new CompletableFuture<>();
        return delivery;
    }

    private void seedHistories(String... drafts) {
        var anchors = session.anchors();
        int temporary = -1;
        if (!anchors.hasSelection()) {
            require(anchors.add(BlockPos.ZERO), "Could not create a temporary selection for the history fixture");
            temporary = anchors.managed().size() - 1;
        }
        var book = session.conversations();
        for (String draft : drafts) {
            book.create();
            require(book.active() != session && book.active().ready(), "Could not seed detached history");
            book.active().draft(draft);
            if (SUBSCRIPTION_HISTORY.equals(draft)) {
                book.active().interrupt();
            }
        }
        book.select(session);
        if (temporary >= 0) {
            anchors.remove(temporary);
        }
    }

    private AtelierSession history(String draft) {
        return session.conversations().all().stream().filter(chat -> draft.equals(chat.draft()))
                .findFirst().orElseThrow();
    }

    private boolean detached(String draft) {
        return session.conversations().all().stream()
                .anyMatch(chat -> chat != session && !chat.connected() && draft.equals(chat.draft()));
    }

    private boolean selectionReady() {
        return (boolean) invoke(selectionReady);
    }

    private void idle(String when) {
        require(!session.connected() && !session.connecting() && session.activeMode() == null
                && session.subscriptionLogin() == null && session.subscriptionAccount() == null
                && session.chatApi() == null && session.planProvider() == null && !session.stoppable(),
                "World restore left a connection or account " + when);
    }

    private final class WorkCheck {
        private final AtelierSession chat;
        private final AtelierSession sibling;
        private final String draft;
        private final String instruction;
        private final BlockPos target;
        private final Anchors.Anchor region;
        private final String buildRequest;
        private final Method paused = method("constructionPaused");
        private final Method call = method("call", long.class, McpServer.Peer.class, String.class, JsonObject.class);
        private final Field generation = field("generation");
        private CompletableFuture<?> pending;
        private CompletableFuture<Void> received;
        private int phase;

        WorkCheck(Minecraft client, AtelierSession chat, AtelierSession sibling, String draft)
                throws ReflectiveOperationException {
            this.chat = chat;
            this.sibling = sibling;
            this.draft = draft;
            instruction = freshInstruction(chat.activeMode());
            require(paused(chat) && draft.equals(chat.draft()) && chat.queued().isEmpty() && !chat.busy()
                    && chat.lines().stream().noneMatch(AtelierScreen.Line::player),
                    "Automatic restoration resumed construction, lost the draft, or delivered old input");
            if (sibling != null) {
                require(paused(sibling) && !sibling.busy()
                        && sibling.lines().stream().noneMatch(AtelierScreen.Line::player),
                        "Automatic restoration resumed the other subscription conversation");
            }
            target = client.player.blockPosition().offset(chat.activeMode() == Mode.API ? 3 : 6, 4, 0);
            var anchors = chat.anchors();
            require(client.level.isEmptyBlock(target) && anchors.add(target) && anchors.extend(target.east()),
                    "Could not select an empty site for the restored conversation");
            region = anchors.find(anchors.lastId());
            require(anchors.permission(region) == Anchors.Permission.WRITE,
                    "The restore work fixture needs actual write permission");
            String point = Values.point(target).toString();
            buildRequest = """
                    {"label":"Fixture restore gate","parts":[{"from":%1$s,"to":%1$s,"block":"stone"}]}
                    """.formatted(point);
        }

        boolean tick(Minecraft client) throws ReflectiveOperationException {
            turns.check();
            if (pending != null && !pending.isDone()) {
                return false;
            }
            switch (phase) {
                case 0 -> {
                    if (!selectionReady()) {
                        return false;
                    }
                    pending = denied(chat, "atelier_action", "{\"op\":\"resume\"}")
                            .thenCombine(denied(chat, "atelier_build", buildRequest), (resume, write) -> null);
                }
                case 1 -> {
                    pending.join();
                    require(paused(chat) && !chat.design().hasDraft() && client.level.isEmptyBlock(target),
                            "A stopped conversation submitted construction before new input");
                    received = turns.expect(chat.activeMode(), instruction, draft);
                    require(chat.send(instruction), "Could not submit a fresh player instruction after restoring");
                }
                case 2 -> {
                    if (!received.isDone() || chat.busy()) {
                        return false;
                    }
                    require(!paused(chat) && draft.equals(chat.draft()) && chat.queued().isEmpty()
                            && chat.lines().stream().filter(AtelierScreen.Line::player)
                                    .map(AtelierScreen.Line::text).toList().equals(List.of(instruction))
                            && chat.lines().stream().anyMatch(line -> RestoreTurns.ANSWER.equals(line.text())),
                            "Fresh input was not delivered to the restored conversation exactly once");
                    turns.finish();
                    pending = sibling == null ? null : denied(sibling, "atelier_build", buildRequest);
                }
                case 3 -> {
                    if (sibling != null) {
                        pending.join();
                        require(paused(sibling), "The new instruction resumed a sibling conversation");
                    }
                    pending = tool(chat, "atelier_action", "{\"op\":\"claim\",\"regions\":[" + region.id() + "]}");
                }
                case 4 -> {
                    success();
                    pending = tool(chat, "atelier_build", buildRequest);
                }
                case 5 -> {
                    var staged = success();
                    require("preview".equals(Values.required(staged, "phase")) && staged.get("planned").getAsInt() == 1,
                            "The fresh instruction could not stage one authorized block: " + staged);
                    pending = tool(chat, "atelier_action", "{\"op\":\"present\"}");
                }
                case 6 -> {
                    require(Values.flag(success(), "awaitingPlayer", false) && chat.design().canApprove()
                            && client.level.isEmptyBlock(target), "The fresh edit bypassed player approval");
                    chat.design().approve();
                }
                case 7 -> {
                    if (chat.design().hasDraft() || !client.level.getBlockState(target).is(Blocks.STONE)) {
                        return false;
                    }
                    require(!paused(chat) && (sibling == null || paused(sibling)),
                            "A confirmed write changed the wrong conversation's pause");
                    chat.interrupt();
                    var dimension = client.level.dimension();
                    var server = client.getSingleplayerServer();
                    pending = server.submit(() -> {
                        var level = server.getLevel(dimension);
                        require(level.getBlockState(target).is(Blocks.STONE),
                                "The approved edit never reached the disposable server");
                        level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
                    });
                }
                case 8 -> {
                    pending.join();
                    var anchors = chat.anchors();
                    var current = anchors.find(region.id());
                    if (current != null && anchors.locked(current) || !client.level.isEmptyBlock(target)) {
                        return false;
                    }
                    if (current != null) {
                        anchors.remove(anchors.managed().indexOf(current));
                    }
                    return true;
                }
                default -> throw new AssertionError(phase);
            }
            phase++;
            return false;
        }

        private boolean paused(AtelierSession targetChat) throws ReflectiveOperationException {
            return (boolean) paused.invoke(targetChat);
        }

        private CompletableFuture<Void> denied(AtelierSession targetChat, String name, String arguments)
                throws ReflectiveOperationException {
            return tool(targetChat, name, arguments).thenAccept(reply -> {
                var error = Values.text(body(reply), "error", "");
                require(Values.flag(reply, "isError", false)
                        && error.startsWith("Construction paused.") && error.contains("new player message"),
                        "Stopped conversation accepted " + name + " without its own fresh input: " + reply);
            });
        }

        @SuppressWarnings("unchecked")
        private CompletableFuture<JsonObject> tool(AtelierSession targetChat, String name, String arguments)
                throws ReflectiveOperationException {
            // Use the same tool callback and generation as the real provider loop.
            return (CompletableFuture<JsonObject>) call.invoke(targetChat, generation.getLong(targetChat), null,
                    name, JsonParser.parseString(arguments).getAsJsonObject());
        }

        private JsonObject success() {
            var reply = (JsonObject) pending.join();
            var body = body(reply);
            require(!Values.flag(reply, "isError", false) && !body.has("error"), "Fixture tool failed: " + reply);
            return body;
        }

        private JsonObject body(JsonObject reply) {
            return JsonParser.parseString(Values.required(reply.getAsJsonArray("content").get(0).getAsJsonObject(),
                    "text")).getAsJsonObject();
        }
    }

    private static final class RestoreTurns implements AutoCloseable {
        private static final String PLAN_PATH = "/world-restore/v1/responses";
        private static final String ANSWER = "The fixture received the new instruction.";
        private static final String API_REPLY = """
                {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"%s"}}]}
                """.formatted(ANSWER);
        private static final String PLAN_REPLY = """
                event: response.completed
                data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"%s"}]}]}}

                """
                .formatted(ANSWER);

        private record Turn(Mode mode, String instruction, String draft, CompletableFuture<Void> received) {
        }

        private final HttpServer replay;
        private final String apiPath;
        private final String apiModelsPath;
        private final URI planEndpoint;
        private volatile Turn turn;
        private volatile Throwable failure;

        RestoreTurns(HttpServer replay, ApiProfile profile) {
            this.replay = replay;
            var apiEndpoint = ApiProfile.requestEndpoint(profile.endpoint(), profile.options().format());
            require("http".equals(apiEndpoint.getScheme()) && "127.0.0.1".equals(apiEndpoint.getHost())
                    && apiEndpoint.getPort() == replay.getAddress().getPort(), "Expected the isolated API replay");
            apiPath = apiEndpoint.getPath();
            String suffix = "/" + profile.options().format().path;
            require(apiPath.endsWith(suffix), "Expected a normalized API turn route");
            apiModelsPath = apiPath.substring(0, apiPath.length() - suffix.length()) + "/models";
            planEndpoint = URI.create("http://127.0.0.1:" + apiEndpoint.getPort() + PLAN_PATH);
            var catalog = new JsonObject();
            var models = new JsonArray();
            var entry = new JsonObject();
            entry.addProperty("id", profile.options().model());
            entry.addProperty("vision", false);
            models.add(entry);
            catalog.add("data", models);
            byte[] metadata = catalog.toString().getBytes(StandardCharsets.UTF_8);
            replay.createContext(apiModelsPath, exchange -> apiModels(exchange, metadata));
            replay.createContext(apiPath, exchange -> respond(exchange, Mode.API, apiPath));
            replay.createContext(PLAN_PATH, exchange -> respond(exchange, Mode.SUBSCRIPTION, PLAN_PATH));
        }

        PlanInference inference(Supplier<CompletableFuture<String>> token) {
            try {
                var constructor = PlanInference.class.getDeclaredConstructor(Supplier.class, String.class,
                        boolean.class, String.class, URI.class, Duration.class, Duration.class, Duration.class);
                constructor.setAccessible(true);
                var timeout = Duration.ofSeconds(5);
                return constructor.newInstance(token, "fixture-default", false, "", planEndpoint,
                        timeout, timeout, timeout);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not bind the subscription turn to the isolated replay", failure);
            }
        }

        CompletableFuture<Void> expect(Mode mode, String instruction, String draft) {
            check();
            require(turn == null, "The earlier fixture turn is still active");
            var received = new CompletableFuture<Void>();
            turn = new Turn(mode, instruction, draft, received);
            return received;
        }

        void finish() {
            check();
            require(turn.received().isDone(), "The real provider did not send the fixture turn");
            turn = null;
        }

        private void apiModels(HttpExchange exchange, byte[] metadata) throws IOException {
            try (exchange) {
                var expected = turn;
                require(expected != null && expected.mode() == Mode.API && !expected.received().isDone()
                        && "GET".equals(exchange.getRequestMethod())
                        && apiModelsPath.equals(exchange.getRequestURI().getPath()),
                        "The API looked up metadata without a fresh player request");
                write(exchange, "application/json", metadata);
            } catch (IOException | RuntimeException | AssertionError problem) {
                failure = problem;
                throw problem;
            }
        }

        private static void write(HttpExchange exchange, String type, byte[] response) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }

        private void respond(HttpExchange exchange, Mode mode, String path) throws IOException {
            try (exchange) {
                var expected = turn;
                require(expected != null && expected.mode() == mode && !expected.received().isDone()
                        && "POST".equals(exchange.getRequestMethod())
                        && path.equals(exchange.getRequestURI().getPath()),
                        "Automatic restore or a different conversation sent an unexpected " + mode + " request");
                boolean plan = mode == Mode.SUBSCRIPTION;
                var wire = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8)).getAsJsonObject();
                var messages = wire.getAsJsonArray(plan ? "input" : "messages");
                var last = messages.get(messages.size() - 1).getAsJsonObject();
                var input = JsonParser.parseString(Values.required(last, "content")).getAsJsonObject();
                require("user".equals(Values.required(last, "role"))
                        && expected.instruction().equals(Values.required(input, "text"))
                        && !wire.toString().contains(expected.draft()),
                        "The provider received stale text instead of the fresh player instruction");
                byte[] response = (plan ? PLAN_REPLY : API_REPLY).getBytes(StandardCharsets.UTF_8);
                write(exchange, plan ? "text/event-stream" : "application/json", response);
                require(expected.received().complete(null), "The provider repeated the fixture turn");
            } catch (IOException | RuntimeException | AssertionError problem) {
                failure = problem;
                throw problem;
            }
        }

        void check() {
            if (failure != null) {
                throw new AssertionError("The isolated restore inference replay failed", failure);
            }
        }

        @Override
        public void close() {
            replay.removeContext(PLAN_PATH);
            replay.removeContext(apiPath);
            replay.removeContext(apiModelsPath);
        }
    }

    private static Field field(String name) throws ReflectiveOperationException {
        var field = AtelierSession.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Method method(String name, Class<?>... types) {
        try {
            var method = AtelierSession.class.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not find the world restore lifecycle hook " + name, failure);
        }
    }

    private Object invoke(Method method, Object... args) {
        try {
            return method.invoke(session, args);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not invoke the world restore lifecycle hook " + method.getName(), failure);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
