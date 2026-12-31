package me.bluefunny.atelier.client.ui;

import java.awt.AWTError;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.client.Conversations;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.subscription.PlanInference;
import me.bluefunny.atelier.subscription.SignIn;

public final class SubscriptionScreen extends ConnectionForm {
    private final AtelierSession session;
    private final ClientLevel world;
    private final Supplier<SignIn> createSignIn;
    private final Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> loadDirectory;
    private final Consumer<URI> browse;
    private SignIn signIn;
    private volatile boolean closed;
    private boolean transferred;
    private boolean busy;
    private boolean loadingStarted;
    private boolean restoreChecked;
    private boolean awaitingStartup;
    private boolean otherAccount;
    private List<ModelChoice> models = List.of();
    private String effort = "";
    private int modelIndex;
    private int offset;
    private int panelTop;
    private int noticeY;
    private int maxOffset;
    private boolean revealProblem;
    private int contentWidth;
    private int contentX;
    private Component notice = Component.empty();
    private int noticeColor = Panel.ON_SELECTED;
    private CompletableFuture<?> pending;

    public SubscriptionScreen(ConnectionScreen parent, AtelierSession session) {
        this(parent, session, AtelierPaths.registrations(Path.of(System.getProperty("user.home"))));
    }

    SubscriptionScreen(ConnectionScreen parent, AtelierSession session, Path registrationDirectory) {
        this(parent, session, () -> new SignIn(registrationDirectory), PlanInference::models,
                browserAvailable() ? SubscriptionScreen::openBrowser : null);
    }

    SubscriptionScreen(ConnectionScreen parent, AtelierSession session, Supplier<SignIn> createSignIn,
            Function<Supplier<CompletableFuture<String>>, CompletableFuture<List<ModelChoice>>> loadDirectory,
            Consumer<URI> browse) {
        super(Component.translatable(session.subscriptionLogin() == null
                ? "atelier.subscription.title"
                : "atelier.subscription.settings"), parent);
        this.session = session;
        this.world = AtelierClient.workLevel();
        this.createSignIn = createSignIn;
        this.loadDirectory = loadDirectory;
        this.browse = browse;
        signIn = session.subscriptionLogin();
        transferred = signIn != null;
        restoreChecked = transferred;
    }

    private boolean sameContext() {
        return !closed && present() && world == AtelierClient.workLevel()
                && session.workspace().selectedMode() == Mode.SUBSCRIPTION;
    }

    private boolean current(SignIn login) {
        return sameContext() && signIn == login && (transferred
                ? session.subscriptionLogin() == login
                : session.subscriptionLogin() == null && !session.connected() && !session.connecting());
    }

    private void restoreLogin() {
        if (transferred || !sameContext()) {
            return;
        }
        var connectedLogin = session.subscriptionLogin();
        if (connectedLogin != null) {
            var previous = signIn;
            signIn = connectedLogin;
            if (previous != null && previous != connectedLogin) {
                previous.close();
            }
            pending = null;
            busy = awaitingStartup = false;
            restoreChecked = transferred = true;
            title = Component.translatable("atelier.subscription.settings");
            notice = Component.empty();
            models = session.planModels();
            loadingStarted = !models.isEmpty();
            reset();
            return;
        }
        if (session.connecting()) {
            awaitingStartup = true;
            status("atelier.subscription.loading_models");
            return;
        }
        if (awaitingStartup) {
            awaitingStartup = false;
            notice = Component.empty();
        }
        if (restoreChecked || signIn != null || session.connected()) {
            return;
        }

        restoreChecked = true;
        try {
            signIn = createSignIn.get();
            signIn.restore();
        } catch (RuntimeException failure) {
            problem(error(failure));
        }
    }

    @Override
    protected void positioned(int x, int y) {
        contentX = x + Panel.INSET - 1;
        panelTop = y;
    }

    @Override
    protected void init() {
        restoreLogin();
        contentWidth = width - 2 * Panel.INSET + 1;
        int y = panelTop + 5 - offset;
        y += textHeight(Component.translatable("atelier.subscription.explanation")) + 4;
        var account = signIn == null ? null : signIn.activeAccount();
        boolean authorized = signIn != null && signIn.hasPlanAccess();
        if (account != null && (!transferred || !authorized)) {
            y = action(Component.translatable("atelier.subscription.signed_in_as", account.label()), y, false, () -> {
            });
        }
        if (!transferred && !authorized && !awaitingStartup) {
            boolean consent = signIn != null && signIn.needsPlanConsent();
            y = primary(consent ? "atelier.subscription.grant_access" : "atelier.subscription.sign_in",
                    y, !busy && current(signIn), () -> signIn(consent));
        }

        if (authorized) {
            if (!busy && !loadingStarted && current(signIn)) {
                if (transferred) {
                    models = session.planModels();
                    if (!models.isEmpty()) {
                        reset();
                    }
                }
                loadModels();
                return;
            }
            if (!models.isEmpty()) {
                var selected = models.get(modelIndex);
                var labels = models.stream().map(m -> (Component) Component.literal(m.display())).toList();
                y = option("atelier.model", y, selected.display(), labels, modelIndex, index -> {
                    modelIndex = index;
                    effort = models.get(index).defaultEffort();
                    host.preferences().remember(Mode.SUBSCRIPTION, models.get(index).id(), effort);
                });

                var levels = selected.efforts();
                y = option("atelier.effort", y, Panel.level(effort).getString(),
                        levels.stream().map(Panel::level).toList(), levels.indexOf(effort),
                        index -> {
                            effort = levels.get(index);
                            host.preferences().remember(Mode.SUBSCRIPTION, selected.id(), effort);
                        });
            }

            y = action(Component.translatable("atelier.subscription.reload_models"), y, !busy, this::loadModels);
            if (!transferred) {
                y = primary("atelier.subscription.connect", y, !busy && !models.isEmpty(), this::connect);
            }
        }

        if (account != null) {
            y = action(Component.translatable("atelier.subscription.other_account"), y, !busy,
                    () -> host.guard(() -> signOut(true)));
            if (!transferred || !authorized) {
                y = action(Component.translatable("atelier.subscription.sign_out"), y, !busy, () -> signOut(false));
            }
        }
        noticeY = y - panelTop;
        int contentHeight = noticeY + offset + (notice.getString().isEmpty() ? 0 : textHeight(notice));
        maxOffset = Math.max(0, contentHeight - Math.max(0, height - 4));
        int target = Math.min(maxOffset, revealProblem ? noticeY + offset : offset);
        revealProblem = false;
        if (target != offset) {
            offset = target;
            rebuildWidgets();
        }
    }

    private int option(String key, int y, String value, List<Component> labels, int selected,
            IntConsumer change) {
        var button = addRenderableWidget(Panel.action(Component.translatable(key),
                source -> host.choices(source, labels, selected, change))
                .bounds(contentX, y, contentWidth, Panel.CONTROL)
                .value(value).aligned().dropdown());
        button.visible = y >= panelTop && y + Panel.CONTROL <= panelTop + height - 4;
        button.active = button.visible && !busy && !labels.isEmpty();
        return y + Panel.STEP;
    }

    private int primary(String key, int y, boolean enabled, Runnable run) {
        return action(Panel.action(Component.translatable(key), ignored -> run.run()).primary(), y, enabled);
    }

    private int action(Component label, int y, boolean enabled, Runnable run) {
        return action(Panel.action(label, ignored -> run.run()), y, enabled);
    }

    private int action(Panel.Action action, int y, boolean enabled) {
        var button = addRenderableWidget(action
                .bounds(contentX, y, contentWidth, Panel.CONTROL));
        button.visible = y >= panelTop && y + Panel.CONTROL <= panelTop + height - 4;
        button.active = button.visible && enabled;
        return y + Panel.STEP;
    }

    private int textHeight(Component text) {
        return font.split(text, contentWidth).size() * Panel.LINE;
    }

    private void status(String key) {
        notice = Component.translatable(key);
        noticeColor = Panel.ON_SELECTED;
    }

    private void problem(Component message) {
        notice = message;
        noticeColor = Panel.RED;
        revealProblem = true;
    }

    private void signOut(boolean switchAccount) {
        var login = signIn;
        if (busy || login == null || login.activeAccount() == null || !current(login)) {
            return;
        }
        if (transferred && session.stoppable()) {
            problem(Component.translatable("atelier.model.busy"));
            rebuildWidgets();
            return;
        }

        busy = true;
        loadingStarted = false;
        models = List.of();
        offset = 0;
        status("atelier.subscription.signing_out");
        var logout = transferred ? session.signOutSubscription() : login.signOut();
        logout.whenComplete((confirmed, failure) -> minecraft.execute(() -> {
            if (!sameContext() || signIn != login || session.subscriptionLogin() != null) {
                return;
            }

            busy = false;
            if (transferred) {
                transferred = false;
                signIn = null;
                title = Component.translatable("atelier.subscription.title");
            }

            otherAccount = switchAccount;
            if (failure != null) {
                problem(Component.translatable("atelier.subscription.sign_out_error"));
            } else if (!Boolean.TRUE.equals(confirmed)) {
                problem(Component.translatable("atelier.subscription.sign_out_unconfirmed"));
            } else if (switchAccount) {
                signIn(false);
                return;
            } else {
                status("atelier.subscription.sign_out_done");
            }

            rebuildWidgets();
        }));
        rebuildWidgets();
    }

    private void signIn(boolean requestConsent) {
        if (busy || transferred || !current(signIn)
                || requestConsent && (signIn == null || !signIn.needsPlanConsent())) {
            return;
        }
        if (browse == null) {
            problem(Component.translatable("atelier.subscription.browser_unavailable"));
            rebuildWidgets();
            return;
        }

        try {
            if (signIn == null) {
                signIn = createSignIn.get();
            }
        } catch (RuntimeException failure) {
            loginFailed(failure);
            return;
        }
        busy = true;
        loadingStarted = false;
        models = List.of();
        status("atelier.subscription.opening");

        var login = signIn;
        var account = login.activeAccount();
        boolean preferred = account == null && !otherAccount;
        boolean chinese = minecraft.getLanguageManager().getSelected().startsWith("zh_");
        rebuildWidgets();
        var opening = CompletableFuture.supplyAsync(() -> preferred
                ? login.beginPreferred(chinese)
                : login.begin(account == null ? null : account.id(), requestConsent, chinese));
        pending = opening;
        opening.whenComplete((attempt, failure) -> minecraft.execute(() -> {
            if (!current(login) || pending != opening) {
                if (attempt != null) {
                    login.cancel();
                }
                return;
            }
            pending = null;
            if (failure != null) {
                loginFailed(failure);
                return;
            }

            var authorization = attempt.completion();
            pending = authorization;
            CompletableFuture.runAsync(() -> {
                if (!closed && !authorization.isDone()) {
                    browse.accept(attempt.uri());
                }
            }).whenComplete((ignored, browserFailure) -> minecraft.execute(() -> {
                if (!current(login) || pending != authorization || authorization.isDone()) {
                    return;
                }
                if (browserFailure != null) {
                    pending = null;
                    login.cancel();
                    busy = false;
                    problem(Component.translatable("atelier.subscription.browser_failed"));
                } else {
                    status("atelier.subscription.waiting");
                }

                rebuildWidgets();
            }));
            authorization.whenComplete((verified, authFailure) -> minecraft.execute(() -> {
                if (!current(login) || pending != authorization) {
                    return;
                }

                pending = null;
                busy = false;
                if (authFailure != null) {
                    loginFailed(authFailure);
                } else if (login.activeAccount() != verified || !login.hasPlanAccess()) {
                    problem(Component.translatable(login.needsPlanConsent()
                            ? "atelier.subscription.scope_missing"
                            : "atelier.subscription.no_access"));
                    rebuildWidgets();
                } else {
                    loadModels();
                }
            }));
        }));
    }

    private void loginFailed(Throwable failure) {
        busy = false;
        problem(error(failure));
        rebuildWidgets();
    }

    private static boolean desktopAvailable() {
        try {
            return !GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported()
                    && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE);
        } catch (RuntimeException | AWTError unavailable) {
            return false;
        }
    }

    private static List<String> browserCommand() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            return List.of("rundll32.exe", "url.dll,FileProtocolHandler");
        }

        if (os.startsWith("mac")) {
            return List.of("open");
        }
        if (os.startsWith("linux")) {
            return List.of("xdg-open");
        }

        return List.of();
    }

    private static boolean browserAvailable() {
        return desktopAvailable() || !browserCommand().isEmpty();
    }

    private static void openBrowser(URI uri) {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !"auth.openai.com".equalsIgnoreCase(uri.getHost())
                || uri.getPort() != -1 || uri.getUserInfo() != null
                || !"/api/accounts/authorize".equals(uri.getPath())) {
            throw new IllegalArgumentException();
        }
        try {
            if (desktopAvailable()) {
                Desktop.getDesktop().browse(uri);
                return;
            }

            var command = new ArrayList<>(browserCommand());
            if (command.isEmpty()) {
                throw new IllegalStateException();
            }
            command.add(uri.toASCIIString());
            Process process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (process.waitFor(1, TimeUnit.SECONDS) && process.exitValue() != 0) {
                throw new IllegalStateException();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CompletionException(interrupted);
        } catch (IOException failure) {
            throw new CompletionException(failure);
        }
    }

    private void loadModels() {
        var login = signIn;
        if (busy || login == null || !current(login)) {
            return;
        }

        SignIn.Account account;
        Supplier<CompletableFuture<String>> tokens;
        synchronized (login) {
            if (!login.hasPlanAccess()) {
                return;
            }

            account = login.activeAccount();
            tokens = login.tokenSupplier();
        }
        loadingStarted = busy = true;
        status("atelier.subscription.loading_models");
        rebuildWidgets();
        CompletableFuture<List<ModelChoice>> request;
        try {
            request = loadDirectory.apply(tokens);
        } catch (RuntimeException failure) {
            busy = false;
            problem(modelError(failure));
            rebuildWidgets();
            return;
        }

        pending = request;
        request.whenComplete((available, failure) -> minecraft.execute(() -> {
            if (!current(login) || pending != request) {
                return;
            }

            pending = null;
            busy = false;
            if (login.activeAccount() != account || !login.hasPlanAccess()) {
                problem(Component.translatable("atelier.subscription.error_authorization"));
            } else if (failure != null) {
                problem(modelError(failure));
            } else {
                String previous = models.isEmpty() ? "" : models.get(modelIndex).id();
                models = List.copyOf(available);
                if (models.isEmpty()) {
                    problem(Component.translatable("atelier.subscription.no_models"));
                } else {
                    if (!selectModel(previous, effort)) {
                        reset();
                    }
                    notice = Component.empty();
                    if (transferred) {
                        session.planModels(models);
                    } else {
                        connect();
                        return;
                    }
                }
            }

            rebuildWidgets();
        }));
    }

    private static Component modelError(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }

        if (cause instanceof ModelConnection.Problem problem) {
            return Component.literal(problem.detail());
        }
        return Component.translatable("atelier.subscription.models_failed")
                .append(" (" + cause.getClass().getSimpleName() + ")");
    }

    private static Component error(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }

        if (cause instanceof SignIn.Failure auth) {
            return Component.literal(auth.detail());
        }
        return Component.translatable("atelier.subscription.error_generic")
                .append(" (" + cause.getClass().getSimpleName() + ")");
    }

    void reset() {
        if (models.isEmpty()) {
            return;
        }
        var service = models.getFirst();
        var active = session.planProvider();
        var saved = host.preferences().defaults(Mode.SUBSCRIPTION, active == null ? service.id() : active.model(),
                active == null ? service.defaultEffort() : active.effort());
        var scoped = transferred
                ? null
                : session.conversations().defaults(
                        Conversations.subscriptionKey(signIn.activeAccount().id()), saved.model(), saved.effort());
        var selected = selectDefaults(models, scoped, saved);
        selectModel(selected.model(), selected.effort());
    }

    public static Workspace.Defaults selectDefaults(List<ModelChoice> models, Workspace.Defaults scoped,
            Workspace.Defaults saved) {
        var choice = findModel(models, scoped);
        var preferred = scoped;
        if (choice == null) {
            choice = findModel(models, saved);
            preferred = saved;
        }
        if (choice == null) {
            var first = models.getFirst();
            return new Workspace.Defaults(first.id(), first.defaultEffort());
        }
        return new Workspace.Defaults(choice.id(), choice.efforts().contains(preferred.effort())
                ? preferred.effort()
                : choice.defaultEffort());
    }

    private static ModelChoice findModel(List<ModelChoice> models, Workspace.Defaults defaults) {
        if (defaults != null) {
            for (var model : models) {
                if (model.id().equals(defaults.model())) {
                    return model;
                }
            }
        }
        return null;
    }

    private boolean selectModel(String model, String level) {
        for (int i = 0; i < models.size(); i++) {
            var choice = models.get(i);
            if (choice.id().equals(model)) {
                modelIndex = i;
                effort = choice.efforts().contains(level) ? level : choice.defaultEffort();
                return true;
            }
        }
        return false;
    }

    private void connect() {
        var login = signIn;
        if (busy || transferred || login == null || !current(login) || !login.hasPlanAccess() || models.isEmpty()) {
            return;
        }
        if (session.stoppable()) {
            problem(Component.translatable("atelier.model.busy"));
            rebuildWidgets();
            return;
        }

        try {
            var selected = models.get(modelIndex);
            session.connectSubscription(login, selected.id(), host.preferences().vision(Mode.SUBSCRIPTION, selected),
                    effort, models);
        } catch (RuntimeException failure) {
            problem(Component.translatable("atelier.subscription.connect_failed"));
            rebuildWidgets();
            return;
        }

        transferred = session.subscriptionLogin() == login;
        if (transferred && session.activeMode() == Mode.SUBSCRIPTION && session.ready()) {
            host.subscriptionConnected();
        } else {
            problem(Component.translatable("atelier.subscription.connect_failed"));
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        graphics.enableScissor(contentX, panelTop, contentX + contentWidth, panelTop + height - 4);
        int y = panelTop + 5 - offset;
        Panel.paragraph(graphics, font, Component.translatable("atelier.subscription.explanation"), contentX, y,
                contentWidth, host.tint(Panel.MUTED));
        Panel.paragraph(graphics, font, notice, contentX, panelTop + noticeY, contentWidth,
                host.tint(noticeColor));
        graphics.disableScissor();
        if (maxOffset > 0) {
            int bar = panelTop + 3 + offset * (height - 23) / maxOffset;
            graphics.fill(contentX + contentWidth + 4, bar, contentX + contentWidth + 6, bar + 16,
                    host.tint(Panel.AQUA));
        }
        if (awaitingStartup && sameContext() && !session.connecting()) {
            rebuildWidgets();
        }
    }

    @Override
    protected boolean scroll(double x, double y, double horizontal, double vertical) {
        offset = Math.clamp(offset - (int) Math.signum(vertical) * Panel.LINE, 0, maxOffset);
        rebuildWidgets();
        return true;
    }

    @Override
    protected void dispose() {
        closed = true;
        if (pending != null) {
            pending.cancel(true);
        }

        if (!transferred) {
            var login = signIn;
            signIn = null;
            if (login != null) {
                login.cancel();
                CompletableFuture.runAsync(login::close);
            }
        }
    }

}
