package dev.axiomatelier.client.ui;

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
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import dev.axiomatelier.client.AtelierSession;
import dev.axiomatelier.subscription.PlanInference;
import dev.axiomatelier.subscription.SignIn;

public final class SubscriptionScreen extends Screen {
    private final Screen parent;
    private final AtelierSession session;
    private final Path registrationDirectory;
    private volatile SignIn signIn;
    private volatile boolean closed;
    private boolean transferred;
    private boolean initialized;
    private boolean busy = true;
    private boolean vision;
    private boolean authorizedSelection;
    private boolean consentAvailable;
    private List<SignIn.Account> accounts = List.of();
    private List<String> models = List.of();
    private int accountIndex;
    private int modelIndex;
    private int offset;
    private int contentHeight;
    private int contentWidth;
    private int contentX;
    private Component notice = Component.translatable("atelier.subscription.loading_accounts");
    private CompletableFuture<?> pending;

    public SubscriptionScreen(Screen parent, AtelierSession session) {
        this(parent, session, Path.of(System.getProperty("user.home"), ".axiom-atelier", "chatgpt"));
    }

    SubscriptionScreen(Screen parent, AtelierSession session, Path registrationDirectory) {
        super(Component.translatable("atelier.subscription.title"));
        this.parent = parent;
        this.session = session;
        this.registrationDirectory = registrationDirectory;
    }

    @Override
    protected void init() {
        contentWidth = Math.max(1, Math.min(360, width - 20));
        contentX = (width - contentWidth) / 2;
        if (!initialized) {
            initialized = true;
            loadAccounts();
        }
        int y = 8 - offset;
        y += textHeight(title) + 4;
        y += textHeight(Component.translatable("atelier.subscription.explanation")) + 8;
        y += textHeight(notice) + 8;
        y = action(accountText(), y, !busy && signIn != null, () -> {
            accountIndex = (accountIndex + 1) % (accounts.size() + 1);
            authorizedSelection = false;
            consentAvailable = false;
            models = List.of();
            notice = Component.translatable("atelier.subscription.choose_account");
            rebuildWidgets();
        });
        y = action(Component.translatable("atelier.subscription.sign_in"), y, !busy && signIn != null,
                () -> signIn(false));
        if (consentAvailable) {
            y = action(Component.translatable("atelier.subscription.grant_access"), y, !busy,
                    () -> signIn(true));
        }
        if (authorizedSelection && signIn != null && signIn.hasPlanAccess()) {
            y = action(modelText(), y, !busy && !models.isEmpty(), () -> {
                modelIndex = (modelIndex + 1) % models.size();
                rebuildWidgets();
            });
            y = action(Component.translatable("atelier.subscription.reload_models"), y, !busy, this::loadModels);
            y = action(Component.translatable(vision
                    ? "atelier.subscription.vision_on"
                    : "atelier.subscription.vision_off"), y, !busy, () -> {
                        vision = !vision;
                        rebuildWidgets();
                    });
            y = action(Component.translatable("atelier.subscription.connect"), y,
                    !busy && !models.isEmpty(), this::connect);
        }
        contentHeight = y + offset;
        int maxOffset = Math.max(0, contentHeight - Math.max(0, height - 30));
        if (offset > maxOffset) {
            offset = maxOffset;
            rebuildWidgets();
            return;
        }
        addRenderableWidget(Button.builder(Component.translatable("gui.back"), button -> onClose())
                .bounds(contentX, Math.max(0, height - 24), contentWidth, 20).build());
    }

    private Component accountText() {
        return accountIndex == 0
                ? Component.translatable("atelier.subscription.new_account")
                : Component.translatable("atelier.subscription.existing_account",
                        accounts.get(accountIndex - 1).label());
    }

    private Component modelText() {
        return models.isEmpty()
                ? Component.translatable("atelier.subscription.no_model")
                : Component.translatable("atelier.subscription.model", models.get(modelIndex));
    }

    private int action(Component label, int y, boolean enabled, Runnable run) {
        Button button = addRenderableWidget(Button.builder(label, ignored -> run.run())
                .bounds(contentX, y, contentWidth, 20).build());
        button.visible = y >= 0 && y + 20 <= height - 30;
        button.active = button.visible && enabled;
        return y + 24;
    }

    private int textHeight(Component text) {
        return font.split(text, contentWidth).size() * 10;
    }

    private void loadAccounts() {
        CompletableFuture.supplyAsync(() -> {
            SignIn created = null;
            try {
                created = new SignIn(registrationDirectory);
                List<SignIn.Account> found = created.accounts();
                if (closed) {
                    created.close();
                    return null;
                }
                signIn = created;
                if (closed) {
                    signIn = null;
                    created.close();
                    return null;
                }
                return found;
            } catch (Exception failure) {
                if (created != null) {
                    created.close();
                }
                throw new CompletionException(failure);
            }
        }).whenComplete((found, failure) -> minecraft.execute(() -> {
            if (closed || minecraft.screen != this) {
                return;
            }
            busy = false;
            if (failure != null) {
                notice = error(failure);
            } else {
                accounts = List.copyOf(found);
                notice = Component.translatable("atelier.subscription.choose_account");
            }
            rebuildWidgets();
        }));
    }

    private void signIn(boolean requestConsent) {
        if (signIn == null || (requestConsent && (!consentAvailable || accountIndex == 0
                || !signIn.needsPlanConsent() || signIn.activeAccount() == null
                || !signIn.activeAccount().id().equals(accounts.get(accountIndex - 1).id())))) {
            return;
        }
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
        String id = accountIndex == 0 ? null : accounts.get(accountIndex - 1).id();
        SignIn current = signIn;
        rebuildWidgets();
        CompletableFuture.supplyAsync(() -> {
            try {
                return current.begin(id, requestConsent);
            } catch (Exception failure) {
                throw new CompletionException(failure);
            }
        }).whenComplete((attempt, failure) -> minecraft.execute(() -> {
            if (closed || minecraft.screen != this) {
                if (attempt != null) {
                    attempt.completion().cancel(true);
                }
                return;
            }
            if (failure != null) {
                busy = false;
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
                if (closed || minecraft.screen != this) {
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
                if (closed || minecraft.screen != this) {
                    return;
                }
                if (authFailure != null) {
                    busy = false;
                    notice = error(authFailure);
                    rebuildWidgets();
                } else {
                    selectAccount(account);
                    if (!current.hasPlanAccess()) {
                        busy = false;
                        consentAvailable = current.activeAccount() != null
                                && current.activeAccount().id().equals(account.id()) && current.needsPlanConsent();
                        notice = Component.translatable(consentAvailable
                                ? "atelier.subscription.scope_missing"
                                : "atelier.subscription.no_access");
                        rebuildWidgets();
                    } else {
                        authorizedSelection = true;
                        loadModels();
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

    private void selectAccount(SignIn.Account account) {
        var updated = new ArrayList<>(accounts);
        int selected = -1;
        for (int index = 0; index < updated.size(); index++) {
            if (updated.get(index).id().equals(account.id())) {
                selected = index;
                updated.set(index, account);
                break;
            }
        }
        if (selected < 0) {
            selected = updated.size();
            updated.add(account);
        }
        accounts = List.copyOf(updated);
        accountIndex = selected + 1;
    }

    private void loadModels() {
        if (!authorizedSelection || signIn == null || !signIn.hasPlanAccess()) {
            return;
        }
        busy = true;
        notice = Component.translatable("atelier.subscription.loading_models");
        rebuildWidgets();
        CompletableFuture<List<String>> request;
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
            if (closed || minecraft.screen != this) {
                return;
            }
            busy = false;
            if (failure != null) {
                models = List.of();
                notice = modelError(failure);
            } else {
                models = List.copyOf(available);
                modelIndex = 0;
                notice = models.isEmpty()
                        ? Component.translatable("atelier.subscription.no_models")
                        : Component.translatable("atelier.subscription.ready", signIn.activeAccount().label());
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
            session.connectSubscription(signIn, models.get(modelIndex), vision);
            transferred = true;
            minecraft.setScreen(parent);
        } catch (RuntimeException failure) {
            notice = Component.translatable("atelier.subscription.connect_failed");
            rebuildWidgets();
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.render(graphics, mouseX, mouseY, delta);
        graphics.enableScissor(contentX, 0, contentX + contentWidth, Math.max(0, height - 30));
        int y = 8 - offset;
        y = drawText(graphics, title, y, 0xffffffff);
        y = drawText(graphics, Component.translatable("atelier.subscription.explanation"), y, 0xffbde7f9) + 4;
        drawText(graphics, notice, y, 0xffb7deed);
        graphics.disableScissor();
    }

    private int drawText(GuiGraphics graphics, Component text, int y, int color) {
        graphics.drawWordWrap(font, text, contentX, y, contentWidth, color);
        return y + textHeight(text) + 4;
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        int max = Math.max(0, contentHeight - Math.max(0, height - 30));
        offset = Math.max(0, Math.min(max, offset - (int) Math.signum(vertical) * 10));
        rebuildWidgets();
        return true;
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    @Override
    public void removed() {
        closed = true;
        if (!transferred) {
            if (pending != null) {
                pending.cancel(true);
            }
            SignIn current = signIn;
            signIn = null;
            if (current != null) {
                CompletableFuture.runAsync(current::close);
            }
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
