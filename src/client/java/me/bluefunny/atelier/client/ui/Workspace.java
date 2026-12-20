package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.resources.ResourceLocation;

import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierSession.Mode;

/** Only preferences live across worlds. The passive HUD never owns the mouse. */
public final class Workspace {
    private final Path file;
    private final Properties settings = new Properties();
    private Window passive;
    private Window.Exit exit;
    void exit(Window.Exit exit) {
        this.exit = exit;
    }
    void renderExit(net.minecraft.client.gui.GuiGraphics g) {
        if (exit != null && !exit.render(g))
            exit = null;
    }
    Window focus() {
        var front = passive;
        passive = null;
        if (front != null) {
            var chat = front.find(AtelierScreen.class);
            if (chat != null)
                chat.resume();
            front.resumeWindow();
        }
        return front;
    }
    AtelierScreen resume() {
        if (passive == null || passive.find(AtelierScreen.class) == null)
            return null;
        var front = focus();
        var chat = front.find(AtelierScreen.class);
        if (front != chat)
            front.discard();
        chat.resumeWindow();
        return chat;
    }
    public Permission defaultPermission(boolean ai) {
        if (!ai && flag("playerDeny"))
            return Permission.DENY;
        boolean readOnly = ai ? !flag("aiWritable") : flag("playerReadOnly");
        return readOnly ? Permission.READ : Permission.WRITE;
    }

    void defaultPermission(boolean ai, Permission value) {
        if (ai) {
            if (value == Permission.DENY)
                throw new IllegalArgumentException("AI regions must start readable");
            set("aiWritable", value == Permission.WRITE);
        } else {
            settings.setProperty("playerDeny", Boolean.toString(value == Permission.DENY));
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
    me.bluefunny.atelier.client.AtelierSession.Mode mode;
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
        if (worldKey != null)
            settings.setProperty("connection." + worldKey, selected.name());
        save();
    }
    public void restoreMode(String provider) {
        for (Mode candidate : Mode.values())
            if (provider.equals(candidate.name()) || provider.startsWith(candidate.name() + ":")) {
                mode = candidate;
                return;
            }
    }

    int left = 8;
    int top = -1;

    public Workspace(Path file) {
        this.file = file;
        if (Files.isRegularFile(file))
            try (var reader = Files.newBufferedReader(file)) {
                settings.load(reader);
            } catch (IOException | IllegalArgumentException failure) {
                LoggerFactory.getLogger("Atelier").warn("Could not read interface preferences");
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
        if (visible != showProjection())
            set("hideProjection", !visible);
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
        settings.setProperty(key, index == 0 ? "auto" : Boolean.toString(index == 1));
        save();
    }
    public boolean vision(Mode mode, me.bluefunny.atelier.protocol.ModelChoice model) {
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
        settings.setProperty("codex.tier", tier);
        save();
    }
    String terminal() {
        String selected = settings.getProperty("codex.terminal", "");
        return switch (selected) {
            case "cmd", "PowerShell", "Bash" -> selected;
            default -> java.io.File.separatorChar == '\\' ? "PowerShell" : "Bash";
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

    void set(String key, boolean value) {
        settings.setProperty(key, Boolean.toString(value));
        if (key.equals("closeOnEscape") && value)
            suspend(null);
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

    void openChat(me.bluefunny.atelier.client.AtelierSession target, boolean reveal) {
        var client = Minecraft.getInstance();
        var window = client.screen instanceof Window front ? front : focus();
        if (window != null && client.screen != window)
            client.setScreen(window);
        var chat = window == null ? null : window.find(AtelierScreen.class);
        if (chat == null)
            chat = new AtelierScreen(target.rootSession(), target.anchors());
        if (window == null)
            client.setScreen(chat);
        else
            window.open(chat);
        if (reveal)
            chat.showResult(target);
    }

    public int toastLimit() {
        try {
            return Math.clamp(Integer.parseInt(settings.getProperty("toastLimit", "3")), 1, 8);
        } catch (NumberFormatException invalid) {
            return 3;
        }
    }
    void toastLimit(int count) {
        settings.setProperty("toastLimit", Integer.toString(count));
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
        settings.setProperty(depth ? "agentDepth" : "agentCount", Integer.toString(value));
        save();
    }
    private void save() {
        try {
            Files.createDirectories(file.getParent());
            try (var output = Files.newBufferedWriter(file)) {
                settings.store(output, null);
            }
        } catch (IOException failure) {
            LoggerFactory.getLogger("Atelier").warn("Could not save interface preferences");
        }
    }

    // In 1.21.8 even addLast runs inside the subtitles branch, which F1 skips.
    public static void hud(ResourceLocation after, ResourceLocation id,
            HudElement element) {
        HudElementRegistry.attachElementAfter(after, id, (graphics, tick) -> {
            if (!Minecraft.getInstance().options.hideGui)
                element.render(graphics, tick);
        });
    }

    void register() {
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (exit != null && System.nanoTime() - exit.start() > 160_000_000L)
                exit = null;
        });
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            ScreenEvents.afterRender(screen).register((view, graphics, x, y, delta) -> {
                if (!client.options.hideGui && client.screen == view && client.level != null)
                    notices.draw(graphics);
            });
            ScreenMouseEvents.allowMouseClick(screen)
                    .register((view, x, y, button) -> client.options.hideGui || button != 0 || client.screen != view
                            || client.level == null
                            || !notices.click(view.width, x, y));
        });
        HudElementRegistry.attachElementAfter(VanillaHudElements.SLEEP,
                ResourceLocation.fromNamespaceAndPath("atelier", "chat_hidden"), (graphics, tick) -> {
                    var mc = Minecraft.getInstance();
                    if (mc.options.hideGui && flag("chatInF1") && mc.screen == null && mc.level != null
                            && mc.player != null && passive != null && passive.find(AtelierScreen.class) != null)
                        passive.hud(graphics);
                });
        hud(VanillaHudElements.CHAT,
                ResourceLocation.fromNamespaceAndPath("atelier", "chat"),
                (graphics, tick) -> {
                    var mc = Minecraft.getInstance();
                    if (mc.screen == null && mc.level != null) {
                        renderExit(graphics);
                    }
                    var background = hudWindows(mc);
                    if (background != null)
                        background.hud(graphics);
                    if (mc.screen == null && mc.level != null)
                        notices.draw(graphics);
                });
    }

    Window hudWindows(Minecraft mc) {
        if (passive == null || mc.level == null || mc.player == null || mc.options.hideGui)
            return null;
        return mc.screen == null || mc.screen instanceof Window window && window.find(AtelierScreen.class) == null
                ? passive
                : null;
    }

    void suspend(Window screen) {
        if (passive != null && passive != screen)
            passive.discard();
        passive = screen;
    }
    public void leave() {
        notices.clear();
        exit = null;
        suspend(null);
    }
}
