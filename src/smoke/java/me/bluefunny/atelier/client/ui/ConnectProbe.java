package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.subscription.PlanInference;
import me.bluefunny.atelier.subscription.SignIn;

/** Exercises the native sign-in and retry UI in a fresh, isolated PortSmoke instance. */
public final class ConnectProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("AtelierPortSmoke");
    private static final String PREFERRED = "fixture-preferred";
    private static final String EFFORT = "high";
    private static final String ACCOUNT = "Fixture Subscriber";
    private static final int CATALOG_REQUESTS_WITH_WORLD_RESTORE = 8;

    private enum Phase {
        START,
        DIRECT,
        CATALOG_ERROR,
        RETRY,
        WORLD_RESTORE,
        RESTORE,
        CONTROLS,
        DONE
    }

    private final Consumer<String> capture;
    private int stable;
    private Phase phase = Phase.START;
    private long deadline;
    private AtelierSession session;
    private ConnectionScreen screen;
    private Replay replay;
    private Login login;
    private SignIn.Account retryAccount;
    private int oauthBeforeRestore;
    private ApiProfile apiProfile;
    private Path profileFile;
    private Path replayDirectory;
    private ConnectionRestoreProbe worldRestore;
    private LoginControlsProbe controls;

    public ConnectProbe(Consumer<String> capture) {
        this.capture = capture;
    }

    private static boolean catalogFailed(SubscriptionScreen form) {
        try {
            var notice = SubscriptionScreen.class.getDeclaredField("notice");
            notice.setAccessible(true);
            String text = ((Component) notice.get(form)).getString();
            return text.contains("503") && text.contains("catalog_busy") && text.contains("Try again");
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private boolean captured(String page) {
        if (++stable == 10) {
            capture.accept(page);
        }
        if (stable <= 10) {
            return false;
        }
        stable = 0;
        return true;
    }

    public boolean tick(Minecraft client) {
        if (phase == Phase.DONE) {
            return true;
        }

        try {
            if (phase == Phase.START) {
                start(client);
                phase = Phase.DIRECT;
                return false;
            }

            require(System.nanoTime() < deadline, "Connection smoke timed out at " + phase);
            if (phase == Phase.CONTROLS) {
                require(replay.paidRequests.get() == 0, "Connection controls called the fixture API");
                if (!controls.tick(client)) {
                    return false;
                }
                close(client);
                require(session.workspace().selectedMode() == Mode.MCP && !session.connected()
                        && !session.connecting() && session.http() == null && !session.stoppable(),
                        "The connection smoke did not leave MCP selected with the client idle and disconnected");
                phase = Phase.DONE;
                LOGGER.info("API profile replacement and masked MCP token controls passed");
                return true;
            }

            if (phase == Phase.WORLD_RESTORE) {
                require(replay.browses.get() == 2 && replay.oauthRequests.get() == oauthBeforeRestore,
                        "World restoration repeated OAuth authorization");
                if (worldRestore.tick(client)) {
                    worldRestore.close();
                    worldRestore = null;
                    screen = new ConnectionScreen(null, session);
                    client.gui.setScreen(screen);
                    phase = Phase.RESTORE;
                }
                return false;
            }

            require(client.gui.screen() == screen, "Sign-in left the AI settings window at " + phase);
            require(replay.paidRequests.get() == 0 && session.workspace().selectedMode() == Mode.SUBSCRIPTION
                    && session.chatApi() == null && session.activeMode() != Mode.API
                    && session.conversations().active().activeMode() != Mode.API,
                    "ChatGPT sign-in fell back to the paid API at " + phase);
            boolean acknowledged = login.callbackComplete();
            int requests = replay.catalogRequests.get();
            switch (phase) {
                case DIRECT -> {
                    require(requests <= 1, "Successful sign-in requested the catalog more than once");
                    if (acknowledged && atHome()) {
                        if (!captured("connection-home")) {
                            return false;
                        }
                        checkHome(1, 1);
                        session.disconnect();
                        open(client, false);
                        phase = Phase.CATALOG_ERROR;
                    }
                }
                case CATALOG_ERROR -> {
                    require(requests <= 2 && screen.form instanceof SubscriptionScreen && !session.connected()
                            && !session.connecting() && session.subscriptionLogin() == null,
                            "Catalog failure did not leave an unconnected subscription form");
                    if (requests == 2 && acknowledged && catalogFailed((SubscriptionScreen) screen.form)) {
                        retryAccount = login.signIn.activeAccount();
                        require(retryAccount != null && login.signIn.hasPlanAccess() && login.exchanges.get() == 1,
                                "Catalog failure lost the verified account");
                        if (!captured("connection-catalog-failure")) {
                            return false;
                        }
                        var reload = button("atelier.subscription.reload_models");
                        for (int step = 0; step < 40 && reload == null; step++) {
                            screen.mouseScrolled(screen.width / 2.0, screen.height / 2.0, 0, 1);
                            reload = button("atelier.subscription.reload_models");
                        }
                        require(reload != null && reload.active, "Could not retry the failed catalog");
                        click(reload);
                        phase = Phase.RETRY;
                    }
                }
                case RETRY -> {
                    require(requests <= 3 && login.signIn.activeAccount() == retryAccount,
                            "Catalog retry repeated authorization or changed the account");
                    if (acknowledged && atHome()) {
                        if (!captured("connection-reloaded")) {
                            return false;
                        }
                        checkHome(3, 1);
                        restoreInWorld(client);
                        phase = Phase.WORLD_RESTORE;
                    }
                }
                case RESTORE -> {
                    require(requests == CATALOG_REQUESTS_WITH_WORLD_RESTORE && replay.browses.get() == 2
                            && !acknowledged && login.exchanges.get() == 0
                            && replay.oauthRequests.get() == oauthBeforeRestore,
                            "Restoring the saved login repeated authorization");
                    if (atHome() && button("atelier.subscription.account") != null) {
                        require(retryAccount.equals(login.signIn.activeAccount()) && login.signIn.hasPlanAccess(),
                                "Restoring the saved login changed the account or lost plan access");
                        checkHome(CATALOG_REQUESTS_WITH_WORLD_RESTORE, 0);
                        LOGGER.info("ChatGPT saved login replay passed without browser or paid API");
                        session.disconnect();
                        controls = new LoginControlsProbe(session, replay.uri("/paid/v1"),
                                replay.uri("/replacement/v1"), capture);
                        controls.start(client);
                        phase = Phase.CONTROLS;
                    }
                }
                default -> throw new AssertionError(phase);
            }
            return false;
        } catch (IOException | ReflectiveOperationException failure) {
            throw failed(client, new AssertionError("Could not start the local connection fixture", failure));
        } catch (RuntimeException | AssertionError failure) {
            throw failed(client, failure);
        }
    }

    private void start(Minecraft client) throws IOException, ReflectiveOperationException {
        var server = client.getSingleplayerServer();
        require(Boolean.getBoolean("atelier.portSmoke") && server != null && client.level != null
                && client.player != null && client.player.isCreative()
                && server.getWorldData().getLevelName().startsWith("atelier-test-"),
                "Connection smoke requires an isolated creative PortSmoke save");
        var loader = FabricLoader.getInstance();
        var game = loader.getGameDir().toRealPath();
        var config = loader.getConfigDir().toAbsolutePath().normalize();
        require(config.equals(game.resolve("config")) && !Files.isSymbolicLink(config),
                "Connection smoke requires configuration inside the disposable game directory");
        var root = AtelierClient.session();
        var data = root.configDirectory().toAbsolutePath().normalize();
        var legacy = root.legacyDirectory().toAbsolutePath().normalize();
        var runtime = root.descriptor().toAbsolutePath().normalize().getParent();
        require(data.equals(config.resolve("atelier")) && config.equals(legacy.getParent())
                && runtime.equals(data.resolve("runtime")) && !Files.isSymbolicLink(runtime)
                && !Files.isSymbolicLink(data) && !Files.isSymbolicLink(legacy) && !root.connected()
                && !root.connecting() && root.workspace().selectedMode() == null,
                "Connection smoke requires a fresh, unconnected game instance");
        var profile = data.resolve("api.toml");
        var legacyProfile = legacy.resolve("api-profiles.json");
        require(Files.notExists(profile, LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(data.resolve("api-profiles.json"), LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(legacyProfile, LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(data.resolve("mcp.toml"), LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(legacy.resolve("mcp-settings.json"), LinkOption.NOFOLLOW_LINKS),
                "Connection smoke refuses existing API or MCP configuration");

        replayDirectory = Files.createTempDirectory(game, "atelier-connect-");
        replay = new Replay(replayDirectory);
        // Leave a configured paid route available, but trap any request at the loopback fixture.
        apiProfile = new ApiProfile(replay.uri("/paid/v1"), "fixture-not-an-api-key",
                ApiOptions.defaults("fixture-paid", false));
        new ApiProfile.Store(profile, legacyProfile).save(apiProfile);
        profileFile = profile;
        session = root;
        session.workspace().selectMode(Mode.SUBSCRIPTION);
        deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        open(client, true);
    }

    private void open(Minecraft client, boolean direct) throws ReflectiveOperationException {
        if (login != null) {
            login.signIn.close();
        }
        login = replay.login(direct ? "direct" : "retry");
        screen = new ConnectionScreen(null, session);
        client.gui.setScreen(screen);
        if (direct) {
            screen.preferences().remember(Mode.SUBSCRIPTION, PREFERRED, EFFORT);
        }
        // Use the existing transport seam; constructing the production form would discover a real home directory.
        var fixture = login;
        screen.edit(new SubscriptionScreen(screen, session, () -> fixture.signIn, replay::models, fixture::browse));
        var signIn = reveal("atelier.subscription.sign_in");
        require(signIn != null && signIn.active, "The sign-in action is unreachable");
        click(signIn);
    }

    private void restoreInWorld(Minecraft client) throws ReflectiveOperationException {
        var directory = login.directory;
        oauthBeforeRestore = replay.oauthRequests.get();
        worldRestore = new ConnectionRestoreProbe(session, apiProfile, () -> {
            try {
                login = new Login(replay, directory);
                return login.signIn;
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not reopen the isolated login fixture", failure);
            }
        }, replay::models, replay.paidRequests::get, replay.server);
        client.gui.setScreen(null);
        screen = null;
        worldRestore.start(client);
    }

    private boolean atHome() {
        return screen.form == null && session.ready();
    }

    private void checkHome(int catalogRequests, int exchanges) {
        var account = button("atelier.subscription.account");
        var defaults = button("atelier.model.settings");
        require(button("atelier.tab.ai") != null, "Missing AI connection tab");
        require(button("atelier.modes") != null && button("gui.back") == null,
                "Sign-in did not return to connection mode on the AI home page");
        require(account != null, "Verified account row is not visible");
        require(ACCOUNT.equals(session.subscriptionAccount()), "Connected account label changed");
        require(ACCOUNT.equals(account.visibleValue(Minecraft.getInstance().font)),
                "Verified account label was clipped");
        require(defaults != null && defaults.active, "Model defaults are unavailable after sign-in");
        require(session.subscriptionLogin() == login.signIn && session.activeMode() == Mode.SUBSCRIPTION
                && "atelier.online".equals(session.connectionKey()), "Subscription did not stay connected");
        var provider = session.planProvider();
        require(provider != null && PREFERRED.equals(provider.model()) && EFFORT.equals(provider.effort())
                && session.planModels().stream().map(ModelChoice::id).toList()
                        .equals(List.of("fixture-default", PREFERRED))
                && replay.catalogRequests.get() == catalogRequests && login.exchanges.get() == exchanges,
                "Sign-in lost the preferred model or thinking effort, or repeated authorization");
        var reloaded = new Workspace(session.configDirectory(), session.legacyDirectory());
        var saved = reloaded.defaults(Mode.SUBSCRIPTION, "", "");
        require(reloaded.selectedMode() == Mode.SUBSCRIPTION && PREFERRED.equals(saved.model())
                && EFFORT.equals(saved.effort()),
                "The connected root did not retain the model and thinking preferences on disk");
    }

    private Panel.Action reveal(String key) {
        for (int step = 0; step < 40; step++) {
            var widget = button(key);
            if (widget != null) {
                return widget;
            }
            if (!screen.mouseScrolled(screen.width / 2.0, screen.height / 2.0, 0, -1)) {
                break;
            }
        }
        return null;
    }

    private Panel.Action button(String key) {
        var label = Component.translatable(key).getString();
        for (var child : screen.children()) {
            if (child instanceof Panel.Action action && action.visible
                    && label.equals(action.getMessage().getString())) {
                return action;
            }
        }
        return null;
    }

    private void click(Panel.Action action) {
        var event = new MouseButtonEvent(action.getX() + action.getWidth() / 2.0,
                action.getY() + action.getHeight() / 2.0, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        require(screen.mouseClicked(event, false), "Ignored input for " + action.getMessage().getString());
        screen.mouseReleased(event);
    }

    private AssertionError failed(Minecraft client, Throwable failure) {
        try {
            close(client);
        } catch (RuntimeException | IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
        return failure instanceof AssertionError assertion ? assertion : new AssertionError(failure);
    }

    private void close(Minecraft client) throws IOException {
        try {
            if (controls != null) {
                controls.close(client);
            } else if (screen != null && client.gui.screen() == screen) {
                client.gui.setScreen(null);
            }
        } finally {
            try {
                if (session != null) {
                    session.disconnect();
                }
            } finally {
                if (worldRestore != null) {
                    worldRestore.close();
                    worldRestore = null;
                }
                if (login != null) {
                    login.signIn.close();
                }
                if (replay != null) {
                    replay.close();
                    replay = null;
                }
                try {
                    if (profileFile != null) {
                        Files.deleteIfExists(profileFile);
                        profileFile = null;
                    }
                } finally {
                    if (replayDirectory != null) {
                        try (var files = Files.walk(replayDirectory)) {
                            for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
                                Files.deleteIfExists(file);
                            }
                        }
                        replayDirectory = null;
                    }
                }
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class Replay implements AutoCloseable {
        private static final String ACCESS = "fixture-chatgpt-access";
        private static final byte[] CATALOG = ("""
                {"models":[
                  {"slug":"fixture-default","visibility":"list","supported_reasoning_levels":["low"],
                   "default_reasoning_level":"low"},
                  {"slug":"fixture-preferred","visibility":"list","supported_reasoning_levels":["medium","high"],
                   "default_reasoning_level":"medium"}
                ]}
                """).getBytes(StandardCharsets.UTF_8);

        private final AtomicInteger catalogRequests = new AtomicInteger();
        private final AtomicInteger paidRequests = new AtomicInteger();
        private final AtomicInteger browses = new AtomicInteger();
        private final AtomicInteger oauthRequests = new AtomicInteger();
        private final Path directory;
        private final Constructor<?> oauth;
        private final Constructor<SignIn> signIn;
        private final Constructor<?> reply;
        private final Method catalog;
        private final HttpServer server;
        private final HttpClient http;

        Replay(Path directory) throws IOException, ReflectiveOperationException {
            this.directory = directory;
            // Bind the same package-private transport and parser seams used by the OAuth replay game test.
            var type = Class.forName(SignIn.class.getPackageName() + ".OpenAiOAuth");
            oauth = type.getDeclaredConstructor(Function.class);
            reply = Class.forName(type.getName() + "$Reply").getDeclaredConstructor(int.class, String.class);
            signIn = SignIn.class.getDeclaredConstructor(Path.class, type, Clock.class, Duration.class);
            catalog = PlanInference.class.getDeclaredMethod("readCatalog", HttpResponse.class, String.class);
            oauth.setAccessible(true);
            reply.setAccessible(true);
            signIn.setAccessible(true);
            catalog.setAccessible(true);

            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
            server.createContext("/", this::reply);
            server.start();
        }

        Login login(String name) throws ReflectiveOperationException {
            return new Login(this, directory.resolve(name));
        }

        URI uri(String path) {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
        }

        private void reply(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!"/catalog".equals(exchange.getRequestURI().getPath())) {
                    paidRequests.incrementAndGet();
                    exchange.sendResponseHeaders(404, -1);
                } else if (!"GET".equals(exchange.getRequestMethod())
                        || !("Bearer " + ACCESS).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                } else if (catalogRequests.incrementAndGet() == 2) {
                    byte[] error = """
                            {"error":{"code":"catalog_busy","message":"Try again"}}
                            """.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503, error.length);
                    exchange.getResponseBody().write(error);
                } else {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, CATALOG.length);
                    exchange.getResponseBody().write(CATALOG);
                }
            }
        }

        CompletableFuture<List<ModelChoice>> models(Supplier<CompletableFuture<String>> token) {
            return token.get().thenCompose(access -> http.sendAsync(
                    get(uri("/catalog")).header("Authorization", "Bearer " + access).build(),
                    HttpResponse.BodyHandlers.ofInputStream())).thenApply(response -> {
                        try {
                            var items = (List<?>) catalog.invoke(null, response, ACCESS);
                            return items.stream().map(ModelChoice.class::cast).toList();
                        } catch (InvocationTargetException failure) {
                            throw new CompletionException(failure.getCause());
                        } catch (ReflectiveOperationException failure) {
                            throw new AssertionError(failure);
                        }
                    });
        }

        static HttpRequest.Builder get(URI uri) {
            return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET();
        }

        @Override
        public void close() {
            server.stop(0);
            http.shutdownNow();
        }
    }

    private static final class Login {
        private static final String ISSUER = "https://auth.openai.com";
        private static final String CLIENT = "oaiapp_fixture_smoke";
        private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();

        private final Replay replay;
        private final Path directory;
        private final SignIn signIn;
        private final AtomicInteger exchanges = new AtomicInteger();
        private volatile CompletableFuture<Void> callback;
        private volatile String nonce;
        private KeyPair key;

        Login(Replay replay, Path directory) throws ReflectiveOperationException {
            this.replay = replay;
            this.directory = directory;
            Function<HttpRequest, CompletableFuture<?>> route = this::oauth;
            signIn = replay.signIn.newInstance(directory, replay.oauth.newInstance(route), Clock.systemUTC(),
                    Duration.ofSeconds(15));
        }

        void browse(URI uri) {
            replay.browses.incrementAndGet();
            try {
                require(authority(uri) && "/api/accounts/authorize".equals(uri.getPath()),
                        "Unexpected synthetic authorization URI");
                var query = new HashMap<String, String>();
                for (String pair : uri.getRawQuery().split("&")) {
                    var parameter = pair.split("=", 2);
                    query.put(parameter[0], URLDecoder.decode(parameter[1], StandardCharsets.UTF_8));
                }

                nonce = Objects.requireNonNull(query.get("nonce"));
                String state = Objects.requireNonNull(query.get("state"));
                var redirect = URI.create(query.get("redirect_uri"));
                require(redirect.toString().equals("http://127.0.0.1:" + redirect.getPort() + "/auth/callback")
                        && redirect.getPort() > 0 && redirect.getPort() <= 65535 && state.matches("[A-Za-z0-9_-]+"),
                        "Refused a non-loopback authorization callback");
                var local = URI.create(redirect + "?state=" + state + "&code=fixture-code&client_id=" + CLIENT);
                callback = replay.http.sendAsync(Replay.get(local).build(), HttpResponse.BodyHandlers.discarding())
                        .thenAccept(response -> require(response.statusCode() == 200, "Loopback callback rejected"));
            } catch (RuntimeException | AssertionError failure) {
                callback = CompletableFuture.failedFuture(failure);
            }
        }

        boolean callbackComplete() {
            var result = callback;
            if (result == null || !result.isDone()) {
                return false;
            }
            result.join();
            return true;
        }

        private CompletableFuture<?> oauth(HttpRequest request) {
            replay.oauthRequests.incrementAndGet();
            try {
                require(authority(request.uri()), "Unexpected issuer in the offline authorization fixture");
                var body = switch (request.method() + " " + request.uri().getPath()) {
                    case "POST /api/accounts/oauth/token" -> tokens();
                    case "GET /.well-known/jwks.json" -> signingKeys();
                    default -> throw new AssertionError("Unexpected offline OAuth route");
                };
                return CompletableFuture.completedFuture(replay.reply.newInstance(200, body.toString()));
            } catch (ReflectiveOperationException | GeneralSecurityException | AssertionError failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }

        private static boolean authority(URI uri) {
            return ISSUER.equals(uri.getScheme() + "://" + uri.getRawAuthority());
        }

        private JsonObject tokens() throws GeneralSecurityException {
            require(exchanges.incrementAndGet() == 1, "Catalog recovery exchanged the OAuth code again");
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            key = generator.generateKeyPair();
            long now = Instant.now().getEpochSecond();
            var claims = new JsonObject();
            claims.addProperty("iss", ISSUER);
            claims.addProperty("aud", CLIENT);
            claims.addProperty("nonce", nonce);
            claims.addProperty("sub", "atelier-connect-fixture");
            claims.addProperty("name", ACCOUNT);
            claims.addProperty("iat", now);
            claims.addProperty("exp", now + 60);
            String payload = encode("{\"alg\":\"RS256\",\"kid\":\"fixture\"}") + '.' + encode(claims.toString());
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key.getPrivate());
            signature.update(payload.getBytes(StandardCharsets.US_ASCII));

            var response = new JsonObject();
            response.addProperty("id_token", payload + '.' + BASE64.encodeToString(signature.sign()));
            response.addProperty("access_token", Replay.ACCESS);
            response.addProperty("token_type", "Bearer");
            response.addProperty("expires_in", 3600);
            response.addProperty("scope", "openid profile resource.invoke chatgpt.tokens.use.direct");
            return response;
        }

        private JsonObject signingKeys() {
            var publicKey = (RSAPublicKey) key.getPublic();
            byte[] modulus = publicKey.getModulus().toByteArray();
            var jwk = new JsonObject();
            jwk.addProperty("kid", "fixture");
            jwk.addProperty("kty", "RSA");
            jwk.addProperty("use", "sig");
            jwk.addProperty("alg", "RS256");
            jwk.addProperty("n", BASE64.encodeToString(Arrays.copyOfRange(modulus, 1, modulus.length)));
            jwk.addProperty("e", BASE64.encodeToString(publicKey.getPublicExponent().toByteArray()));
            var keys = new JsonArray();
            keys.add(jwk);
            var response = new JsonObject();
            response.add("keys", keys);
            return response;
        }

        private static String encode(String value) {
            return BASE64.encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }
    }
}
