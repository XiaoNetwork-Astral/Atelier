package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.function.Consumer;

import com.mojang.blaze3d.platform.InputConstants;

import org.lwjgl.sdl.SDLKeyboard;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.bridge.PrivateFile;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.HttpMcp;

/** Exercises the real settings controls without sending a model request or starting a listener. */
final class LoginControlsProbe {
    static final String SUBSCRIPTION_DRAFT = "Fixture subscription draft";
    private static final String API_DRAFT = "First world connection smoke draft";

    private enum Step {
        API,
        MCP,
        EDIT_MCP,
        SAVE_MCP,
        REOPEN,
        CAPTURE
    }

    private final AtelierSession session;
    private final URI previous;
    private final URI replacement;
    private final Consumer<String> capture;
    private final Path apiFile;
    private final Path mcpFile;
    private final ApiProfile.Store profiles;
    private ConnectionScreen host;
    private Screen dialog;
    private long dialogOpened;
    private Step step = Step.API;
    private boolean ownsMcpFile;
    private String savedToken;
    private int stable;

    LoginControlsProbe(AtelierSession session, URI previous, URI replacement, Consumer<String> capture) {
        this.session = session;
        this.previous = previous;
        this.replacement = replacement;
        this.capture = capture;
        apiFile = session.configDirectory().resolve("api.toml");
        mcpFile = session.configDirectory().resolve("mcp.toml");
        profiles = new ApiProfile.Store(apiFile, session.legacyDirectory().resolve("api-profiles.json"));
    }

    void start(Minecraft client) throws IOException {
        require(Files.notExists(mcpFile, LinkOption.NOFOLLOW_LINKS),
                "Connection smoke refuses an existing MCP profile");
        PrivateFile.write(mcpFile, """
                http = true

                [settings]
                address = "127.0.0.1"
                port = 0
                authenticate = true
                token = ""
                """);
        ownsMcpFile = true;
        open(client);
    }

    boolean tick(Minecraft client) throws IOException, ReflectiveOperationException {
        if (step == Step.EDIT_MCP || step == Step.CAPTURE) {
            require(client.gui.screen() == dialog, "The MCP service dialog stopped being the active screen");
            if (System.nanoTime() - dialogOpened < Motion.OPEN) {
                return false;
            }
        } else {
            require(client.gui.screen() == host, "Connection controls left their settings window");
            if (!host.exposed()) {
                return false;
            }
        }
        switch (step) {
            case API -> {
                api();
                reopen(client);
                step = Step.MCP;
            }
            case MCP -> {
                selectMcp();
                manage(client);
                step = Step.EDIT_MCP;
            }
            case EDIT_MCP -> {
                editMcp(client);
                step = Step.SAVE_MCP;
            }
            case SAVE_MCP -> {
                var exit = session.workspace().exit();
                if (exit != null && exit.bounds(System.nanoTime()) != null) {
                    return false;
                }
                saveMcp(client);
                step = Step.REOPEN;
            }
            case REOPEN -> {
                manage(client);
                step = Step.CAPTURE;
            }
            case CAPTURE -> {
                var field = token(dialog);
                if (stable == 0) {
                    require(savedToken.equals(field.getValue()), "Reopening MCP settings changed the saved token");
                }
                require(client.gui.screen() == dialog && savedToken.equals(field.getValue()),
                        "MCP token dialog did not stay open with the saved token");
                if (++stable == 10) {
                    // The live SecretEditBox renders the value as bullets; never render fixture data separately.
                    capture.accept("connection-token");
                }
                return stable > 10;
            }
        }
        return false;
    }

    private void api() throws IOException {
        choose(Mode.API);
        click(host, "atelier.advanced");
        click(host, "atelier.api.interface");
        var key = reveal(SecretEditBox.class, "atelier.api.key");
        String previousKey = key.getValue();
        require(!previousKey.isEmpty(), "The initial API profile did not load its fixture key");
        var endpoint = reveal(Panel.Field.class, "atelier.api.endpoint");
        require(previous.toString().equals(endpoint.getValue()),
                "The initial API profile did not load its fixture URL");
        replace(endpoint, replacement.toString());
        require(reveal(SecretEditBox.class, "atelier.api.key").getValue().isEmpty(),
                "Editing the API destination retained the previous key");
        click(host, "atelier.apply");

        var stored = profiles.selected();
        String source = PrivateFile.read(apiFile);
        require(stored != null && replacement.equals(stored.endpoint()) && stored.key().isEmpty()
                && profiles.credential(previous).isEmpty() && source != null
                && !source.contains(previous.toString()) && !source.contains(previousKey),
                "Saving the API destination did not replace the previous profile");
        require(session.chatApi() != null, "The fixture API profile did not apply");
        require(session.draft().isEmpty() && session.lines().isEmpty() && detachedDraft(SUBSCRIPTION_DRAFT),
                "The subscription draft did not stay detached from the fixture API profile");
        // Leave an unsent, locally archived draft to detect session bleed on the next disposable world.
        session.draft(API_DRAFT);
        session.disconnect();
    }

    private void selectMcp() throws IOException {
        choose(Mode.MCP);
        require(new Workspace(session.configDirectory(), session.legacyDirectory()).selectedMode() == Mode.MCP,
                "The MCP mode choice did not persist");
        require(detachedDraft(API_DRAFT), "The first world's API draft was not retained as detached history");
        require(profile().missingToken(), "Loading authenticated HTTP settings automatically supplied a token");
    }

    private void editMcp(Minecraft client) throws IOException, ReflectiveOperationException {
        require(token(dialog).getValue().isEmpty(), "Opening the MCP dialog automatically generated a token");
        click(dialog, "atelier.mcp.start");
        var notice = McpScreen.class.getDeclaredField("notice");
        notice.setAccessible(true);
        require(Component.translatable("atelier.mcp.token_required").equals(notice.get(host.form))
                && session.activeMode() == null && session.http() == null && profile().missingToken(),
                "Starting authenticated HTTP MCP without a token was not rejected");

        var field = token(dialog);
        var generate = widget(dialog, Panel.Action.class, "atelier.mcp.generate");
        var icon = Panel.Action.class.getDeclaredField("icon");
        icon.setAccessible(true);
        require(icon.get(generate) != null && generate.getWidth() == generate.getHeight()
                && generate.getY() == field.getY() && generate.getHeight() == field.getHeight()
                && generate.getX() - field.fieldRight() == Panel.GAP,
                "The MCP token generator is not a compact icon immediately to the right of its field");
        click(dialog, generate);
        String first = token(dialog).getValue();
        require(!first.isBlank() && profile().missingToken(), "Generating an MCP token did not only update the draft");
        click(dialog, widget(dialog, Panel.Action.class, "atelier.mcp.generate"));
        savedToken = token(dialog).getValue();
        require(!savedToken.isBlank() && !savedToken.equals(first),
                "Regenerating a nonempty MCP token did not change it");
        click(dialog, "screen.atelier.close");
        require(client.gui.screen() == host, "Closing the MCP dialog did not return to settings");
        dialog = null;
    }

    private void saveMcp(Minecraft client) throws IOException {
        click(host, "atelier.apply");
        var saved = profile();
        require(saved.http() && saved.settings().authenticate() && savedToken.equals(saved.settings().token())
                && session.http() == null && session.activeMode() == null,
                "Saving the MCP token did not persist the settings without starting a listener");
        reopen(client);
    }

    private boolean detachedDraft(String draft) {
        return session.conversations().all().stream()
                .anyMatch(chat -> chat != session && !chat.connected() && draft.equals(chat.draft()));
    }

    private HttpMcp.Profile profile() throws IOException {
        return HttpMcp.Profile.read(session.configDirectory(), session.legacyDirectory());
    }

    private void manage(Minecraft client) {
        click(host, "atelier.mcp.manage");
        dialog = client.gui.screen();
        require(dialog != null && dialog != host, "The MCP controls did not open a service dialog");
        dialogOpened = System.nanoTime();
    }

    private void reopen(Minecraft client) {
        click(host, "screen.atelier.close");
        require(client.gui.screen() == null, "Closing the applied connection settings did not return to the world");
        open(client);
    }

    private void open(Minecraft client) {
        host = new ConnectionScreen(null, session);
        client.gui.setScreen(host);
    }

    private void choose(Mode mode) {
        click(host, "atelier.modes");
        click(host, mode.label);
        require(session.workspace().selectedMode() == mode, "The connection mode did not change to " + mode);
    }

    private void replace(Panel.Field input, String text) {
        click(host, input);
        require(host.getFocused() == input, "The API destination did not take focus");
        int length = input.getValue().length();
        int end = InputConstants.KEY_END;
        host.keyPressed(new KeyEvent(end, SDLKeyboard.SDL_GetKeyFromScancode(end, (short) 0, true), 0));
        for (int i = 0; i < length; i++) {
            host.keyPressed(new KeyEvent(InputConstants.KEY_BACKSPACE, InputConstants.KEYCODE_BACKSPACE, 0));
        }
        for (int i = 0; i < text.length(); i++) {
            host.charTyped(new CharacterEvent(text.charAt(i)));
        }
        require(text.equals(input.getValue()), "The API destination editor did not accept the fixture address");
    }

    private <T extends AbstractWidget> T reveal(Class<T> type, String key) {
        for (int direction : new int[]{-1, 1}) {
            for (int i = 0; i < 40; i++) {
                var control = find(host, type, key);
                if (control != null) {
                    return control;
                }
                host.mouseScrolled(host.width / 2.0, host.height / 2.0, 0, direction);
            }
        }
        throw new AssertionError("Unreachable setting " + key);
    }

    private static SecretEditBox token(Screen screen) {
        return widget(screen, SecretEditBox.class, "atelier.mcp.token");
    }

    private static <T extends AbstractWidget> T widget(Screen screen, Class<T> type, String key) {
        var control = find(screen, type, key);
        require(control != null, "Missing active control " + key);
        return control;
    }

    private static <T extends AbstractWidget> T find(Screen screen, Class<T> type, String key) {
        String label = Component.translatable(key).getString();
        for (var child : screen.children()) {
            if (type.isInstance(child)) {
                var control = type.cast(child);
                if (control.visible && control.active && label.equals(control.getMessage().getString())) {
                    return control;
                }
            }
        }
        return null;
    }

    private static void click(Screen screen, String key) {
        click(screen, widget(screen, Panel.Action.class, key));
    }

    private static void click(Screen screen, AbstractWidget control) {
        var event = new MouseButtonEvent(control.getX() + control.getWidth() / 2.0,
                control.getY() + control.getHeight() / 2.0, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        require(screen.mouseClicked(event, false), "Ignored input for " + control.getMessage().getString());
        screen.mouseReleased(event);
    }

    void close(Minecraft client) throws IOException {
        try {
            var current = client.gui.screen();
            if (current != null && (current == host || current == dialog)) {
                client.gui.setScreen(null);
            }
        } finally {
            savedToken = null;
            if (ownsMcpFile) {
                Files.deleteIfExists(mcpFile);
                ownsMcpFile = false;
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
