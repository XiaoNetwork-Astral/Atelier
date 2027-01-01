package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.contents.TranslatableContents;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.GuideScreen;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.protocol.ChatApi;
import me.bluefunny.atelier.test.mixin.KeyboardAccess;

/** Drives Intro and settings in the disposable integrated client, without sending a model request. */
final class IntroProbe implements Predicate<Minecraft> {
    private static final long SETTLE_NANOS = 400_000_000L;
    private static final Class<?> WINDOW = GuideScreen.class.getSuperclass();
    private static final Method PAGE = method(GuideScreen.class, "page");
    private static final Method GUIDING = method(WINDOW, "guiding");
    private static final Method MENU_OPEN = method(WINDOW, "menuOpen");
    private static final Field TIPS = field(WINDOW, "tips");
    private static final Field STEPS = field(TIPS.getType(), "steps");
    private static final Method FLAG = method(Workspace.class, "flag", String.class);
    private static final Method SET_FLAG = method(Workspace.class, "set", String.class, boolean.class);
    private static final Method TIP_STEP = method(Workspace.class, "tipStep", String.class);
    private static final Method SET_TIP_STEP = method(Workspace.class, "tipStep", String.class, int.class);
    private static final Field SETTINGS = field(Workspace.class, "settings");
    private static final Method EDIT = method(Workspace.class, "edit");
    private static final Method APPLY = method(Workspace.class, "apply", Workspace.class);

    private enum Phase {
        START,
        AREA,
        CONNECT,
        SETUP,
        BACK_AT_CONNECT,
        SEND,
        REVIEW,
        FINISHED,
        SETTINGS_AI,
        SETTINGS_APPLY,
        SETTINGS_DONE,
        CHAT_SETTINGS,
        SELECTION_TAB,
        SELECTION_ADVANCED,
        SELECTION_TOOLTIP,
        SCRATCH_TAB,
        SCRATCH_ADVANCED,
        SCRATCH_TOOLTIP,
        SCRATCH_BACK,
        PLACEMENT_TAB,
        PLACEMENT,
        SETTINGS_BACK,
        SETTINGS_AI_RETURN,
        REOPEN_SETTINGS,
        SETTINGS_REOPENED,
        LEGACY_SETTINGS,
        REPLAY,
        SKIPPED,
        SETTINGS_DISABLED,
        OPEN_CHAT,
        CHAT,
        MODEL
    }

    private final Consumer<String> capture;
    private Phase phase = Phase.START;
    private Screen observed;
    private long stableSince = System.nanoTime();
    private boolean photographed;
    private AtelierSession session;
    private Workspace workspace;
    private Properties original;
    private String screenshotPrefix;
    private boolean modelAttached;

    IntroProbe(Consumer<String> capture) {
        this.capture = capture;
    }

    @Override
    public boolean test(Minecraft client) {
        if (workspace == null) {
            if (AtelierClient.workLevel() != client.level || !AtelierClient.session().usageAllowed()) {
                return false;
            }
            session = AtelierClient.session();
            workspace = session.workspace();
            original = (Properties) preferences(workspace).clone();
            screenshotPrefix = "intro-" + client.getLanguageManager().getSelected() + "-";
            require(!flag("tips.off") && settingsStep() == 0, "Intro requires fresh guidance settings");
        }
        if (!modelAttached) {
            require(!session.ready() && !session.connected() && !session.connecting() && session.activeMode() == null
                    && workspace.selectedMode() == null && session.connectionFailure() == null,
                    "A connection was attempted during the offline Intro flow at " + phase);
        }

        var screen = TestWorld.screen(client);
        long now = System.nanoTime();
        if (observed != screen) {
            observed = screen;
            stableSince = now;
        }
        if (now - stableSince < SETTLE_NANOS) {
            return false;
        }

        try {
            switch (phase) {
                case START -> {
                    if (screen instanceof GuideScreen) {
                        // If automatic onboarding opened, dismiss it through the real skip path before the command.
                        press(client, GLFW.GLFW_KEY_ESCAPE);
                        gameplay(TestWorld.screen(client));
                        require(flag("intro"), "Skipping automatic onboarding did not mark Intro seen");
                    }
                    command(client, "atelierintro");
                }
                case AREA -> {
                    page(screen, "AREA");
                    if (!shot("01-area")) {
                        return false;
                    }
                    click(screen, "gui.continue");
                }
                case CONNECT -> {
                    page(screen, "CONNECT");
                    require(button(screen, "atelier.guide.later") != null, "Offline CONNECT is missing Later");
                    if (!shot("02-connect")) {
                        return false;
                    }
                    click(screen, "atelier.setup");
                }
                case SETUP -> {
                    settings(screen, 0, null);
                    if (!shot("03-connect-settings")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_ESCAPE);
                }
                case BACK_AT_CONNECT -> {
                    page(screen, "CONNECT");
                    click(screen, "atelier.guide.later");
                }
                case SEND -> {
                    page(screen, "SEND");
                    if (!shot("04-send-after-later")) {
                        return false;
                    }
                    click(screen, "gui.continue");
                }
                case REVIEW -> {
                    page(screen, "REVIEW");
                    if (!shot("05-review")) {
                        return false;
                    }
                    click(screen, "gui.done");
                }
                case FINISHED -> {
                    gameplay(screen);
                    require(flag("intro"), "Done did not mark Intro seen");
                    command(client, "atelierconfig");
                }
                case SETTINGS_AI -> {
                    settings(screen, 0, "atelier.tab.ai");
                    if (!shot("06-settings-ai")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_RIGHT);
                }
                case SETTINGS_APPLY -> {
                    settings(screen, 1, "atelier.apply");
                    if (!shot("07-settings-apply")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_ENTER);
                }
                case SETTINGS_DONE -> {
                    settings(screen, 2, null);
                    click(screen, "atelier.tab.chat");
                }
                case CHAT_SETTINGS -> {
                    settings(screen, 2, null);
                    require(button(screen, "atelier.display.f1") != null
                            && button(screen, "atelier.display.toasts") != null,
                            "Chat display and notification settings are missing");
                    if (!shot("07a-chat-settings")) {
                        return false;
                    }
                    click(screen, "atelier.selections");
                }
                case SELECTION_TAB -> {
                    settings(screen, 2, null);
                    require(button(screen, "atelier.display.f1") == null
                            && button(screen, "atelier.display.toasts") == null,
                            "Chat options remained on the selection tab");
                    if (!shot("07b-selection-settings")) {
                        return false;
                    }
                    PortSmoke.revealSetting(client, "atelier.advanced", -1);
                    click(screen, "atelier.advanced");
                }
                case SELECTION_ADVANCED -> {
                    settings(screen, 2, null);
                    var reach = button(screen, "atelier.selection.reach");
                    require(reach != null, "Missing selection distance");
                    if (!shot("07c-reach-unfocused")) {
                        return false;
                    }
                    focus(client, screen, reach);
                }
                case SELECTION_TOOLTIP -> {
                    var reach = button(screen, "atelier.selection.reach");
                    require(reach != null && reach.isFocused(), "Selection distance lost keyboard focus");
                    if (!shot("07d-reach-tooltip")) {
                        return false;
                    }
                    click(screen, "atelier.scratch.tab");
                }
                case SCRATCH_TAB -> {
                    settings(screen, 2, null);
                    require(button(screen, "atelier.scratch.manage") != null, "Wrong draft settings tab");
                    if (button(screen, "atelier.advanced") == null && now - stableSince < 8_000_000_000L) {
                        return false;
                    }
                    click(screen, "atelier.advanced");
                }
                case SCRATCH_ADVANCED -> {
                    var quota = scratchQuota(screen);
                    require(!quota.isHovered() && !quota.isFocused(), "Draft quota is already hovered or focused");
                    if (!shot("08-draft-quota-unfocused")) {
                        return false;
                    }
                    focus(client, screen, quota);
                }
                case SCRATCH_TOOLTIP -> {
                    var quota = scratchQuota(screen);
                    require(quota.isFocused() && client.getLastInputType().isKeyboard(),
                            "Draft quota lost keyboard focus");
                    if (!shot("09-draft-quota-tooltip")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_ESCAPE);
                }
                case SCRATCH_BACK -> {
                    settings(screen, 2, null);
                    require(button(screen, "atelier.scratch.manage") != null, "Escape did not return to the draft tab");
                    click(screen, "atelier.rules.tab");
                }
                case PLACEMENT_TAB -> {
                    settings(screen, 2, null);
                    click(screen, "atelier.rules.manage");
                }
                case PLACEMENT -> {
                    untaught(screen, "atelier.rules.manage", "atelier.rules.add");
                    if (!shot("10-placement-no-repeat")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_ESCAPE);
                }
                case SETTINGS_BACK -> {
                    settings(screen, 2, null);
                    click(screen, "atelier.tab.ai");
                }
                case SETTINGS_AI_RETURN -> {
                    settings(screen, 2, null);
                    press(client, GLFW.GLFW_KEY_ESCAPE);
                }
                case REOPEN_SETTINGS -> command(client, "atelierconfig");
                case SETTINGS_REOPENED -> {
                    settings(screen, 2, null);
                    if (!shot("11-settings-reopened")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_ESCAPE);
                    // Seed the old completed value before a new window reads it.
                    invoke(SET_TIP_STEP, workspace, "settings", 3);
                    command(client, "atelierconfig");
                }
                case LEGACY_SETTINGS -> {
                    settings(screen, 3, null);
                    if (!shot("12-settings-legacy-complete")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_ESCAPE);
                    invoke(SET_FLAG, workspace, "tips.off", true);
                    command(client, "atelierintro");
                }
                case REPLAY -> {
                    page(screen, "AREA");
                    require(flag("tips.off") && settingsStep() == 0, "Replay did not reset progress with tips off");
                    if (!shot("13-manual-replay-tips-off")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_ESCAPE);
                }
                case SKIPPED -> {
                    gameplay(screen);
                    require(flag("intro") && flag("tips.off"), "Esc changed Intro completion or tip preference");
                    command(client, "atelierconfig");
                }
                case SETTINGS_DISABLED -> {
                    settings(screen, 0, null);
                    if (!shot("14-settings-tips-off")) {
                        return false;
                    }
                    press(client, GLFW.GLFW_KEY_ESCAPE);
                }
                case OPEN_CHAT -> {
                    gameplay(screen);
                    // Keep tips enabled so a duplicate model hint cannot hide behind the preference.
                    invoke(SET_FLAG, workspace, "tips.off", false);
                    modelAttached = true;
                    session.connectApi(new ChatApi(URI.create("http://127.0.0.1:1"), "intro-fixture", "", false));
                    require(session.ready() && session.anchors().add(client.player.blockPosition().offset(0, 0, 3)),
                            "Could not prepare the offline model settings fixture");
                    var mapping = Arrays.stream(client.options.keyMappings)
                            .filter(binding -> "key.axiom_atelier.open".equals(binding.getName())).findFirst()
                            .orElseThrow(() -> new AssertionError("Missing Atelier chat shortcut"));
                    var key = KeyBindingHelper.getBoundKeyOf(mapping);
                    switch (key.getType()) {
                        case KEYSYM -> press(client, key.getValue());
                        case SCANCODE -> press(client, GLFW.GLFW_KEY_UNKNOWN, key.getValue());
                        default -> throw new AssertionError("Chat shortcut is not a keyboard key");
                    }
                }
                case CHAT -> {
                    require(screen instanceof AtelierScreen && session.ready(), "Ready chat opened a second tour");
                    if (!shot("15-chat-no-tour")) {
                        return false;
                    }
                    click(screen, "atelier.conversation.settings");
                }
                case MODEL -> {
                    untaught(screen, "atelier.conversation.settings", "atelier.effort");
                    return shot("16-model-no-repeat");
                }
            }
        } catch (AssertionError failure) {
            throw new AssertionError("Intro " + phase + ": " + failure.getMessage(), failure);
        }
        phase = Phase.values()[phase.ordinal() + 1];
        stableSince = now;
        photographed = false;
        return false;
    }

    void close() {
        if (original == null) {
            return;
        }
        try {
            if (modelAttached) {
                session.disconnect();
            }
        } finally {
            // Restore through the real preference transaction; never leave a synthetic user setting behind.
            var draft = (Workspace) invoke(EDIT, workspace);
            var settings = preferences(draft);
            settings.clear();
            settings.putAll(original);
            invoke(APPLY, workspace, draft);
            original = null;
        }
    }

    private boolean shot(String name) {
        if (!photographed) {
            capture.accept(screenshotPrefix + name);
            photographed = true;
            return false;
        }
        return true;
    }

    private boolean flag(String key) {
        return (boolean) invoke(FLAG, workspace, key);
    }

    private int settingsStep() {
        return (int) invoke(TIP_STEP, workspace, "settings");
    }

    private void settings(Screen screen, int index, String anchor) {
        require(screen instanceof ConnectionScreen, "Expected the actual connection settings, got " + screen);
        int stepIndex = settingsStep();
        require(stepIndex == index, "Expected settings progress " + index + ", got " + stepIndex);
        boolean guiding = guiding(screen);
        require(guiding == (anchor != null), "Unexpected settings hint visibility at progress " + index);
        if (guiding) {
            var steps = (List<?>) get(STEPS, get(TIPS, screen));
            var step = steps.get(index);
            require(anchor.equals(invoke(method(step.getClass(), "control"), step)) && button(screen, anchor) != null,
                    "Wrong settings hint anchor, expected " + anchor);
        }
    }

    private Button scratchQuota(Screen screen) {
        settings(screen, 2, null);
        require(!(boolean) invoke(MENU_OPEN, screen), "Unexpected popup on advanced draft settings");
        var quota = button(screen, "atelier.scratch.perPlayer");
        require(quota != null, "Per-player draft quota is not visible");
        return quota;
    }

    private static boolean guiding(Screen screen) {
        return WINDOW.isInstance(screen) && (boolean) invoke(GUIDING, screen);
    }

    private static void untaught(Screen screen, String title, String control) {
        require(WINDOW.isInstance(screen) && screen.getTitle().getContents() instanceof TranslatableContents label
                && title.equals(label.getKey()) && button(screen, control) != null,
                "Expected settings screen " + title + " and control " + control);
        require(!guiding(screen), "Subsettings repeated a tutorial: " + title);
    }

    private static void page(Screen screen, String expected) {
        require(screen instanceof GuideScreen, "Expected GuideScreen, got " + screen);
        require(expected.equals(((Enum<?>) invoke(PAGE, screen)).name()), "Expected Intro page " + expected);
    }

    private static void gameplay(Screen screen) {
        require(screen == null, "Expected gameplay, got " + screen);
    }

    private static void command(Minecraft client, String name) {
        gameplay(TestWorld.screen(client));
        client.getConnection().sendCommand(name);
    }

    private static Button button(Screen screen, String key) {
        for (var child : screen.children()) {
            if (child instanceof Button button && button.visible && button.active
                    && button.getMessage().getContents() instanceof TranslatableContents label
                    && key.equals(label.getKey())) {
                return button;
            }
        }
        return null;
    }

    private static void click(Screen screen, String key) {
        var button = button(screen, key);
        require(button != null, "Missing actionable control " + key);
        require(TestWorld.click(screen, button.getX() + button.getWidth() / 2, button.getY() + button.getHeight() / 2),
                "Click ignored for " + key);
    }

    private static void focus(Minecraft client, Screen screen, Button target) {
        for (int i = 0, limit = screen.children().size(); i <= limit && !target.isFocused(); i++) {
            press(client, GLFW.GLFW_KEY_TAB);
        }
        require(target.isFocused(), "Tab could not focus " + target.getMessage());
    }

    private static void press(Minecraft client, int key) {
        press(client, key, 0);
    }

    private static void press(Minecraft client, int key, int scan) {
        long handle = client.getWindow().getWindow();
        ((KeyboardAccess) client.keyboardHandler).atelier$keyPress(handle, key, scan, GLFW.GLFW_PRESS, 0);
        ((KeyboardAccess) client.keyboardHandler).atelier$keyPress(handle, key, scan, GLFW.GLFW_RELEASE, 0);
    }

    private static Properties preferences(Workspace workspace) {
        return (Properties) get(SETTINGS, workspace);
    }

    private static Field field(Class<?> owner, String name) {
        try {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Method method(Class<?> owner, String name, Class<?>... types) {
        try {
            var method = owner.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Object get(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Object invoke(Method method, Object owner, Object... values) {
        try {
            return method.invoke(owner, values);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }
}
