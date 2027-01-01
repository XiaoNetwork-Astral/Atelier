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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

/** Replays the session world callbacks inside the isolated save; the regular client tick attaches the transport. */
final class ConnectionRestoreProbe implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("AtelierPortSmoke");
    private static final String API_DRAFT = "Fixture API restore draft";
    private static final String SELECTED_HISTORY = "Fixture selected subscription history";
    private static final String UNOPENED_HISTORY = "Fixture unopened subscription history";

    private enum Step {
        API,
        API_REOPEN,
        API_HISTORY,
        SWITCH_MODE,
        LEAVE_WORLD,
        REVOKE,
        SUBSCRIPTION,
        SUBSCRIPTION_HISTORY
    }

    private final AtelierSession session;
    private final ApiProfile profile;
    private final String subscriptionProvider;
    private final Supplier<SignIn> login;
    private final Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> catalog;
    private final IntSupplier paidRequests;
    private final Method selectionReady;
    private final Method usage;
    private final long permissionGeneration;
    private final Runnable restoreSource;
    private final RestoreTurns turns;
    private WorkCheck work;
    private Step step = Step.API;
    private boolean permissionGranted;
    private AtelierSession selectedHistory;
    private int lateTicks;
    private int quietTicks;
    private int catalogs;
    private SignIn restoringLogin;
    private CompletableFuture<List<ModelChoice>> reply;
    private CompletableFuture<List<ModelChoice>> delivery;

    ConnectionRestoreProbe(AtelierSession session, ApiProfile profile, Supplier<SignIn> login,
            Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> catalog,
            IntSupplier paidRequests, HttpServer replay) throws ReflectiveOperationException {
        this.session = session;
        this.profile = profile;
        this.login = login;
        this.catalog = catalog;
        this.paidRequests = paidRequests;
        subscriptionProvider = session.workspace().selectedProvider();
        require(subscriptionProvider != null && subscriptionProvider.startsWith("SUBSCRIPTION:"),
                "Sign-in did not record the selected subscription provider");
        require(session.usageAllowed(), "The disposable world did not give its owner Atelier usage");
        selectionReady = method("selectionReady");
        usage = method("usage", boolean.class, long.class);
        permissionGeneration = (long) method("accessGeneration").invoke(session);
        Supplier<SignIn> source = this::openLogin;
        Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> models = this::holdCatalog;
        turns = new RestoreTurns(replay, profile);
        Function<Supplier<CompletableFuture<String>>, PlanInference> inference = turns::inference;
        restoreSource = (Runnable) method("subscriptionRestoreSource", Supplier.class, Function.class, Function.class)
                .invoke(session, source, models, inference);
    }

    void start(Minecraft client) throws ReflectiveOperationException {
        session.draft(LoginControlsProbe.SUBSCRIPTION_DRAFT);
        var anchors = session.anchors();
        int temporary = -1;
        if (!anchors.hasSelection()) {
            require(anchors.add(BlockPos.ZERO), "Could not create a selection for the history fixture");
            temporary = anchors.managed().size() - 1;
        }
        var book = session.conversations();
        for (String draft : List.of(SELECTED_HISTORY, UNOPENED_HISTORY)) {
            book.create();
            require(book.active() != session && book.active().ready(), "Could not seed archived subscription history");
            book.active().draft(draft);
            if (SELECTED_HISTORY.equals(draft)) {
                book.active().interrupt();
            }
        }
        book.select(session);
        session.interrupt();
        if (temporary >= 0) {
            anchors.remove(temporary);
        }
        session.leave();
        enter(client, Step.API);
    }

    private void enter(Minecraft client, Step next) throws ReflectiveOperationException {
        require(client.level != null && client.player != null && client.getSingleplayerServer() != null,
                "World restore requires the live disposable world");
        step = next;
        permissionGranted = false;
        lateTicks = 0;
        quietTicks = 0;
        selectedHistory = null;
        restoringLogin = null;
        reply = null;
        delivery = null;
        session.workspace().rememberProvider(apiStep() ? profile.providerKey() : subscriptionProvider);
        session.join(client.level);
        require(!session.usageAllowed() && !selectionSynchronized(),
                "World join did not start with usage and selection synchronization pending");
        requireIdle("just after joining for " + step);
        if (step == Step.SUBSCRIPTION || step == Step.SUBSCRIPTION_HISTORY) {
            // These entries grant usage first, while the normal tick still waits for the selection reply.
            grantUsage();
        }
    }

    private boolean apiStep() {
        return step == Step.API || step == Step.API_REOPEN || step == Step.API_HISTORY;
    }

    private int expectedCatalogs() {
        return step.ordinal() - Step.API_HISTORY.ordinal();
    }

    private SignIn openLogin() {
        require(!apiStep() && permissionGranted && session.usageAllowed() && selectionSynchronized()
                && restoringLogin == null,
                "The selected connection opened an unexpected saved-login request at " + step);
        restoringLogin = login.get();
        return restoringLogin;
    }

    private CompletableFuture<List<ModelChoice>> holdCatalog(Supplier<CompletableFuture<String>> token) {
        require(++catalogs == expectedCatalogs() && restoringLogin != null && restoringLogin.hasPlanAccess(),
                "The world restore loaded an unexpected catalog at " + step);
        reply = catalog.apply(token);
        delivery = new CompletableFuture<>();
        return delivery;
    }

    private boolean selectionSynchronized() {
        try {
            return (boolean) selectionReady.invoke(session);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not observe world selection synchronization", failure);
        }
    }

    private void grantUsage() throws ReflectiveOperationException {
        usage.invoke(session, true, permissionGeneration);
        permissionGranted = true;
    }

    boolean tick(Minecraft client) throws ReflectiveOperationException {
        turns.check();
        require(paidRequests.getAsInt() == 0, "World restore made an unrelated API request at " + step);
        if (!permissionGranted) {
            requireIdle("before permission at " + step);
            require(restoringLogin == null, "Read saved subscription before permission at " + step);
            if (!selectionSynchronized()) {
                return false;
            }
            require(!session.usageAllowed(), "World restore did not wait for the controlled permission grant");
            grantUsage();
            return false;
        }

        if (step == Step.API) {
            if (!session.ready()) {
                return false;
            }
            var direct = session.chatApi();
            require(session.activeMode() == Mode.API && direct != null && direct.calls() == 0
                    && profile.endpoint().equals(direct.profile().endpoint())
                    && profile.options().model().equals(direct.options().model())
                    && profile.providerKey().equals(session.workspace().selectedProvider())
                    && session.subscriptionLogin() == null && session.conversations().active() == session
                    && session.draft().isEmpty() && session.lines().isEmpty()
                    && detachedDraft(LoginControlsProbe.SUBSCRIPTION_DRAFT),
                    "World entry did not attach the selected API with the subscription history detached");
            LOGGER.info(
                    "World entry auto-restored the selected API after permission with other-provider history detached");
            session.draft(API_DRAFT);
            session.interrupt();
            session.leave();
            enter(client, Step.API_REOPEN);
            return false;
        }

        if (step == Step.API_REOPEN) {
            if (!session.ready()) {
                return false;
            }
            if (work == null) {
                var direct = session.chatApi();
                require(direct != null && direct.calls() == 0 && session.conversations().active() == session
                        && detachedDraft(LoginControlsProbe.SUBSCRIPTION_DRAFT),
                        "Opening the stopped API conversation replayed a request or changed provider");
                work = new WorkCheck(client, session, null, API_DRAFT);
            }
            if (!work.tick(client)) {
                return false;
            }
            require(session.chatApi().calls() == 1, "The restored API did not make exactly one fresh request");
            work = null;
            session.leave();
            enter(client, Step.API_HISTORY);
            return false;
        }

        if (step == Step.API_HISTORY) {
            if (!session.ready()) {
                return false;
            }
            require(session.chatApi() != null && session.chatApi().calls() == 0
                    && session.conversations().active() == session,
                    "Automatic API restore made a new request for archived input");
            checkArchivedInput(session, Mode.API, API_DRAFT);
            if (++quietTicks == 3) {
                session.leave();
                enter(client, Step.SWITCH_MODE);
            }
            return false;
        }

        if (lateTicks != 0) {
            requireIdle("after late catalog at " + step);
            require(restoringLogin.activeAccount() == null && catalogs == expectedCatalogs()
                    && session.workspace().selectedMode() == (step == Step.SWITCH_MODE ? Mode.API : Mode.SUBSCRIPTION),
                    "The stale catalog retained its account, changed the mode or started another request at " + step);
            if (++lateTicks == 3) {
                LOGGER.info("World entry ignored late subscription catalog after {}", step);
                if (step != Step.LEAVE_WORLD) {
                    session.leave();
                }
                enter(client, switch (step) {
                    case SWITCH_MODE -> Step.LEAVE_WORLD;
                    case LEAVE_WORLD -> Step.REVOKE;
                    case REVOKE -> Step.SUBSCRIPTION;
                    default -> throw new AssertionError(step);
                });
            }
            return false;
        }

        if (reply == null || !reply.isDone()) {
            return false;
        }
        if (!delivery.isDone()) {
            require(!session.connected() && session.connecting() && session.subscriptionLogin() == null
                    && restoringLogin.activeAccount() != null && detachedDraft(API_DRAFT),
                    "World entry did not hold the restored account while requesting its catalog at " + step);
            boolean success = step == Step.SUBSCRIPTION || step == Step.SUBSCRIPTION_HISTORY;
            if (success) {
                if (selectedHistory == null) {
                    var book = session.conversations();
                    selectedHistory = book.all().stream().filter(chat -> SELECTED_HISTORY.equals(chat.draft()))
                            .findFirst().orElseThrow();
                    book.select(selectedHistory);
                    client.gui.setScreen(new AtelierScreen(session, session.anchors()));
                    return false;
                }
                require(!selectedHistory.connected() && !selectedHistory.connecting()
                        && detachedDraft(UNOPENED_HISTORY), "History attached before its provider was ready");
            }
            var models = reply.join();
            switch (step) {
                case SWITCH_MODE -> session.workspace().selectMode(Mode.API);
                case LEAVE_WORLD -> session.leave();
                case REVOKE -> {
                    usage.invoke(session, false, permissionGeneration + 1);
                    require(!session.usageAllowed(), "The world restore probe did not revoke usage");
                }
                case SUBSCRIPTION, SUBSCRIPTION_HISTORY -> {
                }
                default -> throw new AssertionError(step);
            }
            require(delivery.complete(models), "The held catalog was completed before the lifecycle change");
            if (!success) {
                lateTicks = 1;
                return false;
            }
        }
        if (!selectedHistory.ready()) {
            return false;
        }
        var book = session.conversations();
        require(book.active() == selectedHistory && selectedHistory.planProvider() != null
                && detachedDraft(UNOPENED_HISTORY), "Restoring a subscription changed the foreground history");
        if (step == Step.SUBSCRIPTION) {
            if (work == null) {
                work = new WorkCheck(client, selectedHistory, session, SELECTED_HISTORY);
            }
            if (!work.tick(client)) {
                return false;
            }
            work = null;
            book.select(session);
            client.gui.setScreen(null);
            session.leave();
            enter(client, Step.SUBSCRIPTION_HISTORY);
            return false;
        }
        checkArchivedInput(selectedHistory, Mode.SUBSCRIPTION, SELECTED_HISTORY);
        if (++quietTicks < 3) {
            return false;
        }
        book.select(session);
        client.gui.setScreen(null);
        require(session.activeMode() == Mode.SUBSCRIPTION && session.subscriptionLogin() == restoringLogin
                && session.planProvider() != null && session.chatApi() == null
                && subscriptionProvider.equals(session.workspace().selectedProvider())
                && session.conversations().active() == session
                && LoginControlsProbe.SUBSCRIPTION_DRAFT.equals(session.draft()) && detachedDraft(API_DRAFT),
                "World entry did not attach the selected subscription with the API history detached");
        LOGGER.info(
                "World entry auto-restored the controller and the opened subscription history, not other histories");
        return true;
    }

    private static String freshInstruction(Mode mode) {
        return "Place one stone for the fresh " + mode + " instruction.";
    }

    private static void checkArchivedInput(AtelierSession chat, Mode mode, String draft)
            throws ReflectiveOperationException {
        require(chat.activeMode() == mode && (boolean) method("constructionPaused").invoke(chat)
                && draft.equals(chat.draft()) && !chat.busy() && chat.queued().isEmpty()
                && chat.lines().stream().filter(AtelierScreen.Line::player)
                        .map(AtelierScreen.Line::text).toList().equals(List.of(freshInstruction(mode))),
                "Automatic restore lost, repeated, or granted construction from an archived instruction");
    }

    private void requireIdle(String when) {
        require(!session.connected() && !session.connecting() && session.activeMode() == null
                && session.subscriptionLogin() == null && session.subscriptionAccount() == null
                && session.chatApi() == null && session.planProvider() == null && !session.stoppable(),
                "World restore left a connection or account " + when);
    }

    private boolean detachedDraft(String draft) {
        return session.conversations().all().stream()
                .anyMatch(chat -> chat != session && !chat.connected() && draft.equals(chat.draft()));
    }

    @Override
    public void close() {
        restoreSource.run();
        turns.close();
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
                    if (!selectionSynchronized()) {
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

    private static Method method(String name, Class<?>... types) throws ReflectiveOperationException {
        var method = AtelierSession.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
