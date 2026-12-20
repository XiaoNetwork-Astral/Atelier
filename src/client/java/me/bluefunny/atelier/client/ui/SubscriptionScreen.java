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

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ModelChoice;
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
    private int images;
    private boolean authorizedSelection;
    private boolean consentAvailable;
    private List<ModelChoice> models = List.of();
    private String effort = "";
    private int modelIndex;
    private int offset;
    private int panelTop;
    private int panelHeight;
    private int contentHeight;
    private int contentWidth;
    private int contentX;
    private Component notice = Component.empty();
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
        images = session.workspace().imagePolicy(Mode.SUBSCRIPTION);
        this.registrationDirectory = registrationDirectory;
    }

    @Override
    protected void positioned(int x, int y) {
        contentX = x + 11;
        panelTop = y;
    }

    @Override
    protected void init() {
        contentWidth = width - 22;
        panelHeight = height;
        int y = panelTop + 10 - offset;
        y += textHeight(Component.translatable("atelier.subscription.explanation")) + 8;
        y += textHeight(notice) + 8;
        var account = signIn == null ? null : signIn.activeAccount();
        if (account == null) {
            y = action(Component.translatable("atelier.subscription.sign_in"), y, !busy, () -> signIn(false));
        } else if (!authorizedSelection) {
            y = action(Component.translatable("atelier.subscription.signed_in_as", account.label()), y, false, () -> {
            });
            y = action(Component.translatable("atelier.subscription.sign_out"), y, !busy, this::signOut);
        }
        if (consentAvailable) {
            y = action(Component.translatable("atelier.subscription.grant_access"), y, !busy,
                    () -> signIn(true));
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
                });
                var levels = selected.efforts();
                y = option("atelier.effort", y, Panel.level(effort).getString(),
                        levels.stream().map(Panel::level).toList(), levels.indexOf(effort),
                        index -> effort = levels.get(index));
            }
            y = action(Component.translatable("atelier.subscription.reload_models"), y, !busy, this::loadModels);
            var imageOptions = CodexScreen.images();
            y = option("atelier.api.send", y, imageOptions.get(images).getString(), imageOptions, images,
                    index -> images = index);
            y = action(
                    Component.translatable(
                            session.planProvider() == null ? "atelier.subscription.connect" : "atelier.apply"),
                    y,
                    !busy && !models.isEmpty(), this::connect);
        }
        contentHeight = y + offset - panelTop;
        int maxOffset = Math.max(0, contentHeight - Math.max(0, panelHeight - 4));
        if (offset > maxOffset) {
            offset = maxOffset;
            rebuildWidgets();
            return;
        }

    }

    private int option(String key, int y, String value, List<Component> labels, int selected,
            java.util.function.IntConsumer change) {
        var button = addRenderableWidget(Panel.action(Component.translatable(key),
                source -> host.choices(source, labels, selected, change)).bounds(contentX, y, contentWidth, 20)
                .value(value).aligned().dropdown());
        button.visible = y >= panelTop && y + 20 <= panelTop + panelHeight - 4;
        button.active = button.visible && !busy && !labels.isEmpty();
        return y + 24;
    }

    private int action(Component label, int y, boolean enabled, Runnable run) {
        Button button = addRenderableWidget(Panel.action(label, ignored -> run.run())
                .bounds(contentX, y, contentWidth, 20));
        button.visible = y >= panelTop && y + 20 <= panelTop + panelHeight - 4;
        button.active = button.visible && enabled;
        return y + 24;
    }

    private int textHeight(Component text) {
        return font.split(text, contentWidth).size() * 10;
    }

    private void signOut() {
        busy = true;
        authorizedSelection = false;
        consentAvailable = false;
        models = List.of();
        notice = Component.translatable("atelier.subscription.signing_out");
        signIn.signOut().whenComplete((confirmed, failure) -> minecraft.execute(() -> {
            if (closed)
                return;
            busy = false;
            notice = Component.translatable(failure != null
                    ? "atelier.subscription.sign_out_error"
                    : Boolean.TRUE.equals(confirmed)
                            ? "atelier.subscription.sign_out_done"
                            : "atelier.subscription.sign_out_unconfirmed");
            rebuildWidgets();
        }));
        rebuildWidgets();
    }

    private void signIn(boolean requestConsent) {
        if (busy || requestConsent && (!consentAvailable || signIn == null || !signIn.needsPlanConsent()))
            return;
        if (!browserAvailable()) {
            notice = Component.translatable("atelier.subscription.browser_unavailable");
            rebuildWidgets();
            return;
        }
        busy = true;
        authorizedSelection = false;
        consentAvailable = false;
        models = List.of();
        modelIndex = 0;
        notice = Component.translatable("atelier.subscription.opening");
        if (signIn == null)
            signIn = new SignIn(registrationDirectory);
        String id = requestConsent ? signIn.activeAccount().id() : null;
        SignIn current = signIn;
        rebuildWidgets();
        CompletableFuture.supplyAsync(() -> {
            try {
                return current.begin(id, requestConsent);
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
                busy = false;
                consentAvailable = current.needsPlanConsent();
                notice = error(failure);
                rebuildWidgets();
                return;
            }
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
                if (closed || !present()) {
                    return;
                }
                if (!busy || authorizedSelection) {
                    return;
                }
                if (browserFailure != null) {
                    attempt.completion().cancel(true);
                    CompletableFuture.runAsync(current::cancel);
                    busy = false;
                    notice = Component.translatable("atelier.subscription.browser_failed");
                } else if (busy) {
                    notice = Component.translatable("atelier.subscription.waiting");
                }
                rebuildWidgets();
            }));
            pending = attempt.completion();
            attempt.completion().whenComplete((account, authFailure) -> minecraft.execute(() -> {
                if (closed || !present()) {
                    return;
                }
                if (authFailure != null) {
                    busy = false;
                    consentAvailable = current.needsPlanConsent();
                    notice = error(authFailure);
                    rebuildWidgets();
                } else {
                    if (!current.hasPlanAccess()) {
                        busy = false;
                        consentAvailable = current.activeAccount() != null
                                && current.activeAccount().id().equals(account.id()) && current.needsPlanConsent();
                        notice = Component.translatable(consentAvailable
                                ? "atelier.subscription.scope_missing"
                                : "atelier.subscription.no_access");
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
        notice = Component.translatable("atelier.subscription.loading_models");
        rebuildWidgets();
        CompletableFuture<List<ModelChoice>> request;
        try {
            request = PlanInference.models(signIn.tokenSupplier());
        } catch (RuntimeException failure) {
            busy = false;
            notice = modelError(failure);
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
                notice = modelError(failure);
            } else {
                String previous = !models.isEmpty()
                        ? models.get(modelIndex).id()
                        : session.planProvider() == null ? "" : session.planProvider().model();
                if (models.isEmpty() && session.planProvider() != null)
                    effort = session.planProvider().effort();
                if (models.isEmpty()) {
                    var defaults = session.conversations().defaults(Mode.SUBSCRIPTION, previous, effort);
                    previous = defaults.model();
                    effort = defaults.effort();
                }
                models = List.copyOf(available);
                modelIndex = 0;
                for (int i = 0; i < models.size(); i++)
                    if (models.get(i).id().equals(previous))
                        modelIndex = i;
                if (!models.isEmpty() && (!models.get(modelIndex).id().equals(previous)
                        || !models.get(modelIndex).efforts().contains(effort)))
                    effort = models.get(modelIndex).defaultEffort();
                notice = models.isEmpty()
                        ? Component.translatable("atelier.subscription.no_models")
                        : Component.empty();
            }
            rebuildWidgets();
        }));
    }

    private static Component modelError(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof SignIn.Failure) {
            return error(cause);
        }
        if (cause instanceof PlanInference.Failure plan) {
            String code = plan.code() == null ? "" : plan.code();
            String key = switch (code) {
                case "invalid_api_key", "subscription_sharing_invalid_user", "chatpass_v2_scope_not_authorized",
                        "chatpass_v2_invalid_authorization_context" ->
                    "atelier.subscription.error_authorization";
                case "subscription_sharing_user_not_eligible" -> "atelier.subscription.no_access";
                case "rate_limit_exceeded", "subscription_sharing_usage_limit_exceeded" ->
                    "atelier.subscription.usage_limited";
                case "model_not_found", "subscription_sharing_unsupported_capability",
                        "subscription_sharing_route_not_supported" ->
                    "atelier.subscription.model_unsupported";
                case "context_length_exceeded" -> "atelier.subscription.context_limit";
                default -> switch (plan.statusCode()) {
                    case 401 -> "atelier.subscription.error_authorization";
                    case 403 -> "atelier.subscription.no_access";
                    case 429 -> "atelier.subscription.usage_limited";
                    default -> "atelier.subscription.models_failed";
                };
            };
            return Component.translatable(key);
        }
        return Component.translatable("atelier.subscription.models_failed");
    }

    private static Component error(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof SignIn.Failure signInFailure) {
            String reason = signInFailure.reason().name();
            return Component.translatable(switch (reason) {
                case "LOCAL_STORAGE" -> "atelier.subscription.error_storage";
                case "ACCOUNT_MISMATCH" -> "atelier.subscription.error_account";
                case "INVALID_CLIENT" -> "atelier.subscription.error_client";
                case "PLAN_REQUIRED" -> "atelier.subscription.no_access";
                case "INVALID_GRANT", "SIGN_IN_REQUIRED", "TIMEOUT", "DECLINED" ->
                    "atelier.subscription.error_authorization";
                default -> "atelier.subscription.error_generic";
            });
        }
        return Component.translatable("atelier.subscription.error_generic");
    }

    private void connect() {
        if (!authorizedSelection || signIn == null || !signIn.hasPlanAccess() || models.isEmpty()) {
            return;
        }
        try {
            if (session.stoppable()) {
                notice = Component.translatable("atelier.model.busy");
                rebuildWidgets();
                return;
            }
            var active = session.planProvider();
            String model = models.get(modelIndex).id();
            String applied = active == null ? model : active.model();
            boolean vision = images == 1
                    || images == 0 && models.stream().anyMatch(m -> m.id().equals(applied) && m.images());
            session.connectSubscription(signIn, applied, vision, active == null ? effort : active.effort());
            session.workspace().imagePolicy(Mode.SUBSCRIPTION, images);
            session.workspace().remember(Mode.SUBSCRIPTION, model, effort);
            session.planModels(models);
            super.onClose();
        } catch (RuntimeException failure) {
            notice = Component.translatable("atelier.subscription.connect_failed");
            rebuildWidgets();
        }
    }

    @Override
    protected void paint(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        graphics.enableScissor(contentX, panelTop, contentX + contentWidth, panelTop + panelHeight - 4);
        int y = panelTop + 10 - offset;
        y = drawText(graphics, Component.translatable("atelier.subscription.explanation"), y, 0xffbde7f9) + 4;
        drawText(graphics, notice, y, 0xffb7deed);
        graphics.disableScissor();
    }

    private int drawText(GuiGraphics graphics, Component text, int y, int color) {
        graphics.drawWordWrap(font, text, contentX, y, contentWidth, host.tint(color));
        return y + textHeight(text) + 4;
    }

    @Override
    protected boolean scroll(double x, double y, double horizontal, double vertical) {
        int max = Math.max(0, contentHeight - Math.max(0, panelHeight - 4));
        offset = Math.max(0, Math.min(max, offset - (int) Math.signum(vertical) * 10));
        rebuildWidgets();
        return true;
    }

    @Override
    protected void dispose() {
        closed = true;
        if (pending != null)
            pending.cancel(true);
        if (!transferred) {
            SignIn current = signIn;
            signIn = null;
            if (current != null) {
                CompletableFuture.runAsync(current::close);
            }
        }
    }

}
