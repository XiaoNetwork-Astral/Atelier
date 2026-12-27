package me.bluefunny.atelier.client.ui;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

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
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.resources.Identifier;

import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ModelChoice;

/** Only preferences live across worlds. The passive HUD never owns the mouse. */
public final class Workspace {
    private final Path file;
    private final Properties settings = new Properties();
    private Properties baseline;
    private Window passive;

    private Workspace(Workspace saved) {
        file = saved.file;
        settings.putAll(saved.settings);
        baseline = (Properties) settings.clone();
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
        draft.settings.forEach((key, value) -> {
            if (!value.equals(draft.baseline.get(key))) {
                merged.put(key, value);
            }
        });
        persist(merged);
        settings.clear();
        settings.putAll(merged);
        draft.settings.clear();
        draft.settings.putAll(merged);
        draft.baseline = (Properties) merged.clone();
    }

    private Window.Exit exit;

    void exit(Window.Exit exit) {
        this.exit = exit;
    }

    void renderExit(GuiGraphicsExtractor g) {
        if (exit != null && !exit.render(g)) {
            exit = null;
        }
    }

    Window focus() {
        var front = passive;
        passive = null;
        if (front != null) {
            var chat = front.find(AtelierScreen.class);
            if (chat != null) {
                chat.resume();
            }

            front.resumeWindow();
        }
        return front;
    }

    AtelierScreen resume() {
        if (passive == null || passive.find(AtelierScreen.class) == null) {
            return null;
        }
        var front = focus();
        var chat = front.find(AtelierScreen.class);
        if (front != chat) {
            front.discard();
        }

        chat.resumeWindow();
        return chat;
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
        var chat = passive == null ? null : passive.find(AtelierScreen.class);
        return chat == null ? null : chat.bounds(width, height);
    }

    boolean suspended(Window front) {
        return front == passive;
    }

    boolean hasPassive() {
        return passive != null;
    }

    AtelierSession.Mode mode;
    private String worldKey;

    public void enter(String key, String previous) {
        worldKey = key;
        mode = null;
        String fallback = previous == null ? settings.getProperty("connection", "") : previous;
        restoreMode(key == null ? fallback : settings.getProperty("connection." + key, fallback));
    }

    public Mode selectedMode() {
        return mode;
    }

    void selectMode(Mode selected) {
        mode = selected;
        settings.setProperty("connection", selected.name());
        if (worldKey != null) {
            settings.setProperty("connection." + worldKey, selected.name());
        }

        save();
    }

    public void restoreMode(String provider) {
        for (Mode candidate : Mode.values()) {
            if (provider.equals(candidate.name()) || provider.startsWith(candidate.name() + ":")) {
                mode = candidate;
                return;
            }
        }
    }

    int left = 8;
    int top = -1;

    public Workspace(Path file) {
        this.file = file;
        if (Files.isRegularFile(file)) {
            try (var reader = Files.newBufferedReader(file)) {
                settings.load(reader);
            } catch (IOException | IllegalArgumentException failure) {
                LoggerFactory.getLogger("Atelier").warn("Could not read interface preferences");
            }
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

    boolean autoVision() {
        return Boolean.parseBoolean(settings.getProperty("api.autoVision",
                Boolean.toString(!settings.containsKey("api.vision") && !settings.containsKey("vision"))));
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
        settings.keySet().removeIf(key -> key.toString().startsWith("tips."));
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

    String terminal() {
        String selected = settings.getProperty("codex.terminal", "");
        return switch (selected) {
            case "cmd", "PowerShell", "Bash" -> selected;
            default -> File.separatorChar == '\\' ? "PowerShell" : "Bash";
        };
    }

    void terminal(String value) {
        settings.setProperty("codex.terminal", value);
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
        if (key.equals("closeOnEscape") && value) {
            suspend(null);
        }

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
        var client = Minecraft.getInstance();
        var window = client.gui.screen() instanceof Window front ? front : focus();
        if (window != null && client.gui.screen() != window) {
            client.gui.setScreen(window);
        }

        var chat = window == null ? null : window.find(AtelierScreen.class);
        if (chat == null) {
            chat = new AtelierScreen(target.rootSession(), target.anchors());
        }
        if (window == null) {
            client.gui.setScreen(chat);
        } else {
            window.open(chat);
        }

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
            persist(settings);
        } catch (IOException failure) {
            LoggerFactory.getLogger("Atelier").warn("Could not save interface preferences");
        }
    }

    private void persist(Properties data) throws IOException {
        Files.createDirectories(file.getParent());
        var temp = Files.createTempFile(file.getParent(), ".workspace-", ".tmp");
        try {
            try (var output = Files.newBufferedWriter(temp)) {
                data.store(output, null);
            }

            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    // In 1.21.8 even addLast runs inside the subtitles branch, which F1 skips.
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
                    if (mc.gui.screen() == null && mc.level != null) {
                        renderExit(graphics);
                    }

                    var background = hudWindows(mc);
                    if (background != null) {
                        background.hud(graphics);
                    }
                    if (mc.gui.screen() == null && mc.level != null) {
                        notices.draw(graphics, -1, -1);
                    }
                });
    }

    Window hudWindows(Minecraft mc) {
        if (passive == null || mc.level == null || mc.player == null || mc.gui.hud.isHidden()) {
            return null;
        }
        return mc.gui.screen() == null
                || mc.gui.screen() instanceof Window window && window.find(AtelierScreen.class) == null
                        ? passive
                        : null;
    }

    void suspend(Window screen) {
        if (passive != null && passive != screen) {
            passive.discard();
        }
        passive = screen;
    }

    public void leave() {
        notices.clear();
        exit = null;
        suspend(null);
    }
}
