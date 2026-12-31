package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Properties;
import java.util.function.Supplier;

import com.mojang.blaze3d.platform.InputConstants;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ModelChoice;

/** Only preferences live across worlds. The passive HUD never owns the mouse. */
public final class Workspace {
    private static final int DEFAULT_SELECTION_REACH = 8;
    private static final SystemToast.SystemToastId SAVE_FAILED = new SystemToast.SystemToastId(10000L);
    private final Path directory;
    private final WorkspacePreferences preferences;
    private final Properties settings;
    private Properties baseline;
    private Window passive;
    private boolean warn;

    private Workspace(Workspace saved) {
        directory = saved.directory;
        preferences = saved.preferences;
        settings = (Properties) saved.settings.clone();
        baseline = (Properties) settings.clone();
        selectGlobal();
    }

    Workspace edit() {
        return new Workspace(this);
    }

    boolean modified() {
        return baseline != null && !baseline.equals(settings);
    }

    void apply(Workspace draft) throws IOException {
        if (!draft.modified()) {
            return;
        }
        // Preserve unrelated live activity, such as sidebar and onboarding state.
        var merged = (Properties) settings.clone();
        for (var key : draft.baseline.keySet()) {
            if (!draft.settings.containsKey(key)) {
                merged.remove(key);
            }
        }
        draft.settings.forEach((key, value) -> {
            if (!value.equals(draft.baseline.get(key))) {
                merged.put(key, value);
            }
        });
        persist(merged, true);
        settings.clear();
        settings.putAll(merged);
        selectGlobal();
        draft.settings.clear();
        draft.settings.putAll(merged);
        draft.baseline = (Properties) merged.clone();
        draft.selectGlobal();
    }

    private Window.Exit exit;

    void exit(Window.Exit exit) {
        this.exit = exit;
    }

    Window.Exit exit() {
        return exit;
    }

    private void renderExit(GuiGraphicsExtractor g) {
        if (exit != null) {
            long now = System.nanoTime();
            var bounds = exit.bounds(now);
            if (bounds != null) {
                exit.render(g, bounds, now);
            }
        }
    }

    Window focus() {
        return passive;
    }

    AtelierScreen resume() {
        return passive == null ? null : passive.find(AtelierScreen.class);
    }

    Window windows(Minecraft client) {
        return client.gui.screen() instanceof Window front ? front : passive;
    }

    <T extends Window> T open(Minecraft client, Class<T> type, Supplier<T> create) {
        var front = windows(client);
        var existing = front == null ? null : front.find(type);
        if (existing != null) {
            existing.raise();
            return existing;
        }

        T next = create.get();
        if (front == null) {
            client.gui.setScreen(next);
        } else {
            front.open(next);
        }
        return next;
    }

    void activate(Window front) {
        if (passive != null) {
            front.join(passive);
            passive = null;
        }
    }

    void dismissed(Window window, Window remaining) {
        if (window == passive) {
            passive = remaining;
        }
    }

    public Permission defaultPermission(boolean ai) {
        if (!ai && flag("playerDeny")) {
            return Permission.DENY;
        }
        boolean readOnly = ai ? !flag("aiWritable") : flag("playerReadOnly");
        return readOnly ? Permission.READ : Permission.WRITE;
    }

    void defaultPermission(boolean ai, Permission value) {
        if (ai) {
            if (value == Permission.DENY) {
                throw new IllegalArgumentException("AI regions must start readable");
            }

            set("aiWritable", value == Permission.WRITE);
        } else {
            setting("playerDeny", Boolean.toString(value == Permission.DENY), "false");
            set("playerReadOnly", value == Permission.READ);
        }
    }

    public ScreenRectangle chatBounds(int width, int height) {
        var chat = resume();
        return chat == null ? null : chat.bounds(width, height);
    }

    boolean suspended(Window front) {
        return front == passive;
    }

    boolean hasPassive() {
        return passive != null;
    }

    Mode mode;
    private String selectedProvider;

    private void selectGlobal() {
        mode = modeOf(settings.getProperty("connection"));
        if (mode == null) {
            selectedProvider = null;
        } else {
            String provider = settings.getProperty("provider." + mode.name(), mode.name());
            selectedProvider = modeOf(provider) == mode ? provider : null;
        }
    }

    public Mode selectedMode() {
        return mode;
    }

    public String selectedProvider() {
        return selectedProvider;
    }

    void selectMode(Mode selected) {
        if (selected == mode) {
            return;
        }
        var next = (Properties) settings.clone();
        next.setProperty("connection", selected.name());
        try {
            persist(next, false);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }

        settings.setProperty("connection", selected.name());
        selectGlobal();
    }

    public void rememberProvider(String provider) {
        Mode attached = modeOf(provider);
        if (attached == null) {
            return;
        }
        String key = "provider." + attached.name();
        if (attached != mode || !provider.equals(settings.getProperty(key))) {
            settings.setProperty("connection", attached.name());
            settings.setProperty(key, provider);
            save();
            selectGlobal();
        }
    }

    private static Mode modeOf(String provider) {
        String name = WorkspacePreferences.modeOf(provider);
        return name == null ? null : Mode.valueOf(name);
    }

    int left = 8;
    int top = -1;

    public Workspace(Path directory, Path legacyDirectory) {
        this.directory = directory;
        preferences = new WorkspacePreferences(directory);
        settings = preferences.load(legacyDirectory.resolve("workspace.properties"));
        selectGlobal();
        if (preferences.loadFailed()) {
            warn = true;
            LoggerFactory.getLogger("Atelier")
                    .warn("[Atelier] Could not load all interface preferences. The original files were kept.");
        }
    }

    public boolean showRegions() {
        return !flag("hideRegions");
    }

    public boolean showCards() {
        return !flag("hideCards");
    }

    public boolean showProjection() {
        return !flag("hideProjection");
    }

    public void projectionVisible(boolean visible) {
        if (visible != showProjection()) {
            set("hideProjection", !visible);
        }
    }

    public boolean throughBlocks() {
        return flag("throughBlocks");
    }

    public int selectionReach() {
        String value = settings.getProperty("selectionReach");
        if (value == null) {
            return DEFAULT_SELECTION_REACH;
        }

        try {
            int reach = Integer.parseInt(value);
            return reach >= 0 ? reach : DEFAULT_SELECTION_REACH;
        } catch (NumberFormatException invalid) {
            return DEFAULT_SELECTION_REACH;
        }
    }

    void selectionReach(int reach) {
        setting("selectionReach", Integer.toString(reach), Integer.toString(DEFAULT_SELECTION_REACH));
        save();
    }

    int tipStep(String topic) {
        try {
            return Math.max(0, Integer.parseInt(settings.getProperty("tips." + topic, "0")));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    void tipStep(String topic, int step) {
        settings.setProperty("tips." + topic, Integer.toString(step));
        save();
    }

    void resetTips() {
        settings.keySet().removeIf(key -> key.toString().startsWith("tips.") && !key.equals("tips.off"));
        save();
    }

    boolean flag(String key) {
        return Boolean.parseBoolean(
                settings.getProperty(key, key.endsWith(".vision") ? settings.getProperty("vision") : null));
    }

    public int imagePolicy(Mode mode) {
        String key = mode == Mode.SUBSCRIPTION ? "subscription.vision" : "codex.vision";
        return switch (settings.getProperty(key, "auto")) {
            case "true" -> 1;
            case "false" -> 2;
            default -> 0;
        };
    }

    void imagePolicy(Mode mode, int index) {
        String key = mode == Mode.SUBSCRIPTION ? "subscription.vision" : "codex.vision";
        setting(key, index == 0 ? "auto" : Boolean.toString(index == 1), "auto");
        save();
    }

    public boolean vision(Mode mode, ModelChoice model) {
        return switch (imagePolicy(mode)) {
            case 1 -> true;
            case 2 -> false;
            default -> model != null && model.images();
        };
    }

    public String codexTier() {
        return settings.getProperty("codex.tier", "");
    }

    void codexTier(String tier) {
        setting("codex.tier", tier, "");
        save();
    }

    void sidebars(boolean left, boolean right) {
        settings.setProperty("hideSessions", Boolean.toString(!left));
        settings.setProperty("showAgents", Boolean.toString(right));
        save();
    }

    private void setting(String key, String value, String fallback) {
        if (baseline != null && !baseline.containsKey(key) && fallback.equals(value)) {
            settings.remove(key);
        } else {
            settings.setProperty(key, value);
        }
    }

    void set(String key, boolean value) {
        setting(key, Boolean.toString(value), "false");
        save();
    }

    public record Defaults(String model, String effort) {
    }

    public Defaults defaults(Mode mode, String model, String effort) {
        return new Defaults(settings.getProperty(mode + ".model", model),
                settings.getProperty(mode + ".effort", effort));
    }

    void remember(Mode mode, String model, String effort) {
        settings.setProperty(mode + ".model", model);
        settings.setProperty(mode + ".effort", effort);
        save();
    }

    private final WorkNotices notices = new WorkNotices(this);

    public WorkNotices notices() {
        return notices;
    }

    void openChat(AtelierSession target, boolean reveal) {
        var chat = open(Minecraft.getInstance(), AtelierScreen.class,
                () -> new AtelierScreen(target.rootSession(), target.anchors()));
        if (reveal) {
            chat.showResult(target);
        }
    }

    public int toastLimit() {
        try {
            return Math.clamp(Integer.parseInt(settings.getProperty("toastLimit", "3")), 1, 8);
        } catch (NumberFormatException invalid) {
            return 3;
        }
    }

    void toastLimit(int count) {
        setting("toastLimit", Integer.toString(count), "3");
        save();
    }

    public int limit(boolean depth) {
        try {
            return Math.clamp(
                    Integer.parseInt(settings.getProperty(depth ? "agentDepth" : "agentCount", depth ? "2" : "4")), 0,
                    depth ? 8 : 16);
        } catch (NumberFormatException e) {
            return depth ? 2 : 4;
        }
    }

    void limit(boolean depth, int value) {
        setting(depth ? "agentDepth" : "agentCount", Integer.toString(value), depth ? "2" : "4");
        save();
    }

    private void save() {
        if (baseline != null) {
            return;
        }
        try {
            persist(settings, false);
        } catch (IOException failure) {
            preferences.restore(settings);
            if (!warn) {
                LoggerFactory.getLogger("Atelier").warn("[Atelier] Could not save interface preferences");
            }
            warn = true;
        }
    }

    private void persist(Properties data, boolean explicit) throws IOException {
        preferences.persist(data, explicit);
        if (!preferences.loadFailed()) {
            warn = false;
        }
    }

    public static void hud(Identifier after, Identifier id,
            HudElement element) {
        HudElementRegistry.attachElementAfter(after, id, (graphics, tick) -> {
            if (!Minecraft.getInstance().gui.hud.isHidden()) {
                element.extractRenderState(graphics, tick);
            }
        });
    }

    void register() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (warn) {
                warn = false;
                var manager = client.gui.toastManager();
                if (manager.getToast(SystemToast.class, SAVE_FAILED) == null) {
                    var message = Component.translatable("atelier.settings.failed").append("\n")
                            .append(directory.getFileName().toString());
                    manager.addToast(new SystemToast(SAVE_FAILED, Component.translatable("screen.atelier.title"),
                            message));
                }
            }
            var hud = hudWindows(client);
            if (hud != null) {
                var selections = hud.find(SelectionScreen.class);
                if (selections != null) {
                    selections.update();
                }
            }

            if (exit != null && System.nanoTime() - exit.start() >= Motion.CLOSE) {
                exit = null;
            }
        });
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            ScreenEvents.afterExtract(screen).register((view, graphics, x, y, delta) -> {
                if (!client.gui.hud.isHidden() && client.gui.screen() == view && client.level != null) {
                    notices.draw(graphics, x, y);
                }
            });

            ScreenMouseEvents.allowMouseClick(screen)
                    .register((view, event) -> client.gui.hud.isHidden()
                            || event.button() != InputConstants.MOUSE_BUTTON_LEFT
                            || client.gui.screen() != view
                            || client.level == null
                            || !notices.click(view.width, event.x(), event.y()));
        });
        HudElementRegistry.attachElementAfter(VanillaHudElements.SLEEP,
                Identifier.fromNamespaceAndPath("atelier", "chat_hidden"), (graphics, tick) -> {
                    var mc = Minecraft.getInstance();
                    if (mc.gui.hud.isHidden() && flag("chatInF1") && mc.gui.screen() == null && mc.level != null
                            && mc.player != null && passive != null && passive.find(AtelierScreen.class) != null) {
                        passive.hud(graphics);
                    }
                });

        hud(VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("atelier", "chat"),
                (graphics, tick) -> {
                    var mc = Minecraft.getInstance();
                    if (mc.level != null && (mc.gui.screen() == null || mc.gui.screen() instanceof Window)) {
                        // The game HUD is painted before any active screen or passive window.
                        notices.drawProgress(graphics);
                    }
                    if (mc.gui.screen() == null && mc.level != null) {
                        var background = hudWindows(mc);
                        if (background != null) {
                            background.hud(graphics);
                        } else {
                            renderExit(graphics);
                        }
                        notices.draw(graphics, -1, -1);
                    }
                });
    }

    Window hudWindows(Minecraft mc) {
        return mc.gui.screen() == null && mc.level != null && mc.player != null && !mc.gui.hud.isHidden()
                ? passive
                : null;
    }

    void suspend(Window screen) {
        passive = screen;
    }

    public void leave() {
        notices.clear();
        exit = null;
        var front = passive;
        passive = null;
        if (front != null) {
            front.discard();
        }
    }
}
