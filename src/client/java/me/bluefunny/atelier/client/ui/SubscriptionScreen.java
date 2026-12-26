package me.bluefunny.atelier.client.ui;

import java.awt.AWTError;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.subscription.PlanInference;
import me.bluefunny.atelier.subscription.SignIn;

public final class SubscriptionScreen extends ConnectionForm {
    private final AtelierSession session;
    private final Path registrationDirectory;
    private volatile SignIn signIn;
    private volatile boolean closed;
    private boolean transferred;
    private boolean busy;
    private boolean loadingStarted;
    private boolean authorizedSelection;
    private boolean consentAvailable;
    private boolean otherAccount;
    private List<ModelChoice> models = List.of();
    private String effort = "";
    private int modelIndex;
    private int offset;
    private int panelTop;
    private int noticeY;
    private int panelHeight;
    private int contentHeight;
    private int contentWidth;
    private int contentX;
    private Component notice = Component.empty();
    private int noticeColor = Panel.ON_SELECTED;
    private CompletableFuture<?> pending;

    public SubscriptionScreen(ConnectionScreen parent, AtelierSession session) {
        this(parent, session, AtelierPaths.registrations(Path.of(System.getProperty("user.home"))));
    }

    SubscriptionScreen(ConnectionScreen parent, AtelierSession session, Path registrationDirectory) {
        super(Component.translatable(session.subscriptionLogin() == null
                ? "atelier.subscription.title"
                : "atelier.subscription.settings"), parent);
        signIn = session.subscriptionLogin();
        authorizedSelection = transferred = signIn != null;
        this.session = session;
        this.registrationDirectory = registrationDirectory;
    }

    @Override
    protected void positioned(int x, int y) {
        contentX = x + Panel.INSET - 1;
        panelTop = y;
    }

    @Override
    protected void init() {
        contentWidth = width - 2 * Panel.INSET + 1;
        panelHeight = height;
        int y = panelTop + 5 - offset;
        y += textHeight(Component.translatable("atelier.subscription.explanation")) + 4;
        var account = signIn == null ? null : signIn.activeAccount();
        if (account == null) {
            y = primary("atelier.subscription.sign_in", y, !busy, () -> signIn(false));
        } else if (!authorizedSelection) {
            y = action(Component.translatable("atelier.subscription.signed_in_as", account.label()), y, false, () -> {
            });

            y = action(Component.translatable("atelier.subscription.sign_out"), y, !busy, () -> signOut(false));
        }
        if (consentAvailable) {
            y = primary("atelier.subscription.grant_access", y, !busy, () -> signIn(true));
        }

        if (authorizedSelection && signIn != null && signIn.hasPlanAccess()) {
            if (!loadingStarted) {
                loadingStarted = true;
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
            if (session.planProvider() == null) {
                y = primary("atelier.subscription.connect", y,
                        !busy && !models.isEmpty(), this::connect);
            }
        }

        if (account != null) {
            y = action(Component.translatable("atelier.subscription.other_account"), y, !busy,
                    () -> host.guard(() -> signOut(true)));
        }
        noticeY = y - panelTop;
        contentHeight = y + offset - panelTop + (notice.getString().isEmpty() ? 0 : textHeight(notice));
        int maxOffset = Math.max(0, contentHeight - Math.max(0, panelHeight - 4));
        if (offset > maxOffset) {
            offset = maxOffset;
            rebuildWidgets();
            return;
        }

    }

    private int option(String key, int y, String value, List<Component> labels, int selected,
            IntConsumer change) {
        var button = addRenderableWidget(Panel.action(Component.translatable(key),
                source -> host.choices(source, labels, selected, change))
                .bounds(contentX, y, contentWidth, Panel.CONTROL)
                .value(value).aligned().dropdown());
        button.visible = y >= panelTop && y + Panel.CONTROL <= panelTop + panelHeight - 4;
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
        button.visible = y >= panelTop && y + Panel.CONTROL <= panelTop + panelHeight - 4;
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
    }

    private void signOut(boolean switchAccount) {
        if (closed || busy || signIn == null || signIn.activeAccount() == null) {
            return;
        }
        if (transferred && session.stoppable()) {
            problem(Component.translatable("atelier.model.busy"));
            rebuildWidgets();
            return;
        }

        busy = true;
        authorizedSelection = false;
        consentAvailable = false;
        models = List.of();
        offset = 0;
        status("atelier.subscription.signing_out");
        var logout = transferred ? session.signOutSubscription() : signIn.signOut();
        logout.whenComplete((confirmed, failure) -> minecraft.execute(() -> {
            if (closed) {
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
            } else if (switchAccount && present()) {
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
        if (busy || requestConsent && (!consentAvailable || signIn == null || !signIn.needsPlanConsent())) {
            return;
        }
        if (!browserAvailable()) {
            problem(Component.translatable("atelier.subscription.browser_unavailable"));
            rebuildWidgets();
            return;
        }

        busy = true;
        authorizedSelection = false;
        consentAvailable = false;
        models = List.of();
        modelIndex = 0;
        status("atelier.subscription.opening");
        if (signIn == null) {
            signIn = new SignIn(registrationDirectory);
        }

        String id = requestConsent ? signIn.activeAccount().id() : null;
        SignIn current = signIn;
        boolean fresh = requestConsent || otherAccount;
        boolean chinese = minecraft.getLanguageManager().getSelected().startsWith("zh_");
        rebuildWidgets();
        CompletableFuture.supplyAsync(() -> {
            try {
                return fresh
                        ? current.begin(id, requestConsent, chinese)
                        : current.beginPreferred(chinese);
            } catch (Exception failure) {
                throw new CompletionException(failure);
            }
        }).whenComplete((attempt, failure) -> minecraft.execute(() -> {
            if (closed || !present()) {
                if (attempt != null) {
                    attempt.completion().cancel(true);
                }

                return;
            }
            if (failure != null) {
                loginFailed(failure);
                return;
            }

            pending = attempt.completion();
            CompletableFuture.runAsync(() -> {
                if (closed) {
                    return;
                }

                try {
                    openBrowser(attempt.uri());
                } catch (Exception failureToOpen) {
                    throw new CompletionException(failureToOpen);
                }
            }).whenComplete((ignored, browserFailure) -> minecraft.execute(() -> {
                if (closed || !present() || pending != attempt.completion() || pending.isDone()) {
                    return;
                }
                if (browserFailure != null) {
                    pending = null;
                    attempt.completion().cancel(true);
                    current.cancel();
                    busy = false;
                    consentAvailable = current.needsPlanConsent();
                    problem(Component.translatable("atelier.subscription.browser_failed"));
                } else {
                    status("atelier.subscription.waiting");
                }

                rebuildWidgets();
            }));
            attempt.completion().whenComplete((account, authFailure) -> minecraft.execute(() -> {
                if (closed || !present() || pending != attempt.completion()) {
                    return;
                }

                pending = null;
                if (authFailure != null) {
                    loginFailed(authFailure);
                } else {
                    if (!current.hasPlanAccess()) {
                        busy = false;
                        consentAvailable = current.activeAccount() != null
                                && current.activeAccount().id().equals(account.id()) && current.needsPlanConsent();
                        problem(Component.translatable(consentAvailable
                                ? "atelier.subscription.scope_missing"
                                : "atelier.subscription.no_access"));
                        rebuildWidgets();
                    } else {
                        session.rememberSubscription(current);
                        transferred = true;
                        host.edit(new SubscriptionScreen(host, session, registrationDirectory));
                    }
                }
            }));
        }));
    }

    private void loginFailed(Throwable failure) {
        busy = false;
        consentAvailable = signIn.needsPlanConsent();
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

    private static void openBrowser(URI uri) throws Exception {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !"auth.openai.com".equalsIgnoreCase(uri.getHost())
                || uri.getPort() != -1 || uri.getUserInfo() != null
                || !"/api/accounts/authorize".equals(uri.getPath())) {
            throw new IllegalArgumentException();
        }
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
    }

    private void loadModels() {
        if (!authorizedSelection || signIn == null || !signIn.hasPlanAccess()) {
            return;
        }
        busy = true;
        status("atelier.subscription.loading_models");
        rebuildWidgets();
        CompletableFuture<List<ModelChoice>> request;

        try {
            request = PlanInference.models(signIn.tokenSupplier());
        } catch (RuntimeException failure) {
            busy = false;
            problem(modelError(failure));
            rebuildWidgets();
            return;
        }

        pending = request;
        request.whenComplete((available, failure) -> minecraft.execute(() -> {
            if (closed || !present()) {
                return;
            }

            busy = false;
            if (failure != null) {
                models = List.of();
                problem(modelError(failure));
            } else {
                String previous = !models.isEmpty()
                        ? models.get(modelIndex).id()
                        : session.planProvider() == null ? "" : session.planProvider().model();
                if (models.isEmpty() && session.planProvider() != null) {
                    effort = session.planProvider().effort();
                }

                if (models.isEmpty()) {
                    var defaults = session.conversations().defaults(Mode.SUBSCRIPTION, previous, effort);
                    defaults = host.preferences().defaults(Mode.SUBSCRIPTION, defaults.model(), defaults.effort());
                    previous = defaults.model();
                    effort = defaults.effort();
                }

                models = List.copyOf(available);
                session.planModels(models);
                modelIndex = 0;
                for (int i = 0; i < models.size(); i++) {
                    if (models.get(i).id().equals(previous)) {
                        modelIndex = i;
                    }
                }

                if (!models.isEmpty() && (!models.get(modelIndex).id().equals(previous)
                        || !models.get(modelIndex).efforts().contains(effort))) {
                    effort = models.get(modelIndex).defaultEffort();
                }
                if (models.isEmpty()) {
                    problem(Component.translatable("atelier.subscription.no_models"));
                } else {
                    notice = Component.empty();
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
        var active = session.planProvider();
        var saved = host.preferences().defaults(Mode.SUBSCRIPTION, active == null ? "" : active.model(),
                active == null ? "" : active.effort());
        modelIndex = 0;

        for (int i = 0; i < models.size(); i++) {
            if (models.get(i).id().equals(saved.model())) {
                modelIndex = i;
            }
        }

        var selected = models.get(modelIndex);
        effort = selected.efforts().contains(saved.effort()) ? saved.effort() : selected.defaultEffort();
    }

    private void connect() {
        if (!authorizedSelection || signIn == null || !signIn.hasPlanAccess() || models.isEmpty()) {
            return;
        }
        try {
            if (session.stoppable()) {
                problem(Component.translatable("atelier.model.busy"));
                rebuildWidgets();
                return;
            }

            var selected = models.get(modelIndex);
            session.connectSubscription(signIn, selected.id(), host.preferences().vision(Mode.SUBSCRIPTION, selected),
                    effort);
            host.preferences().remember(Mode.SUBSCRIPTION, selected.id(), effort);
            host.applySettings(false);
            if (!host.preferences().modified()) {
                super.onClose();
            }
        } catch (RuntimeException failure) {
            problem(Component.translatable("atelier.subscription.connect_failed"));
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        graphics.enableScissor(contentX, panelTop, contentX + contentWidth, panelTop + panelHeight - 4);
        int y = panelTop + 5 - offset;
        Panel.paragraph(graphics, font, Component.translatable("atelier.subscription.explanation"), contentX, y,
                contentWidth, host.tint(Panel.MUTED));
        Panel.paragraph(graphics, font, notice, contentX, panelTop + noticeY, contentWidth,
                host.tint(noticeColor));
        graphics.disableScissor();
        int limit = Math.max(0, contentHeight - Math.max(0, panelHeight - 4));
        if (limit > 0) {
            int bar = panelTop + 3 + offset * (panelHeight - 23) / limit;
            graphics.fill(contentX + contentWidth + 4, bar, contentX + contentWidth + 6, bar + 16,
                    host.tint(Panel.AQUA));
        }
    }

    @Override
    protected boolean scroll(double x, double y, double horizontal, double vertical) {
        int max = Math.max(0, contentHeight - Math.max(0, panelHeight - 4));
        offset = Math.max(0, Math.min(max, offset - (int) Math.signum(vertical) * Panel.LINE));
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
            SignIn current = signIn;
            signIn = null;
            if (current != null) {
                CompletableFuture.runAsync(current::close);
            }
        }
    }

}
