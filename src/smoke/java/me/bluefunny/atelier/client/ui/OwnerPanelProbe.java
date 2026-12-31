package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.blaze3d.platform.InputConstants;

import org.lwjgl.sdl.SDLKeyboard;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionAccess;

public final class OwnerPanelProbe {
    private static final String NAME = "Owner persistence probe";
    private static final String TEMPORARY = "atelier.region.temporary";
    private static final String PERSISTENT = "atelier.region.persistent";
    private static final String CLOSE = "screen.atelier.close";
    private static final int CLEANUP = 16, DONE = 17;
    private static final int PERMISSION_STOPS = Permission.values().length;
    private static final long TIMEOUT = 12_000_000_000L;
    private static final MouseButtonInfo LEFT = new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0);

    private record Observation(JsonObject rows, SelectionAccess masks) {
    }

    private final Consumer<String> capture;
    private final JsonObject query = new JsonObject();
    private AtelierSession root;
    private UUID owner;
    private BlockPos from, to;
    private int id, step;
    private boolean intro, tipsOff, restoreTips;
    private long deadline, settledAt;
    private SelectionScreen list;
    private SelectionDetails details, closed;
    private CompletableFuture<Observation> pending;
    private Observation last;
    private String savedKey;
    private JsonObject savedRow;
    private AssertionError failure;

    public OwnerPanelProbe(Consumer<String> capture) {
        this.capture = capture;
        query.addProperty("persistent", true);
    }

    public boolean tick(Minecraft client) {
        if (step == DONE) {
            return true;
        }
        if (deadline == 0) {
            deadline = System.nanoTime() + TIMEOUT;
        }
        try {
            require(System.nanoTime() < deadline, "Timed out; last server observation: " + last);
            return advance(client);
        } catch (RuntimeException | AssertionError error) {
            if (failure != null) {
                if (error != failure)
                    failure.addSuppressed(error);
                restoreTips();
                throw failure;
            }
            failure = new AssertionError("Owner panel step " + step + " failed", error);
            try {
                cleanLocal();
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
                restoreTips();
                throw failure;
            }
            if (id == 0) {
                restoreTips();
                throw failure;
            }
            pending = null;
            step = CLEANUP;
            deadline = System.nanoTime() + TIMEOUT;
            return false;
        }
    }

    private boolean advance(Minecraft client) {
        switch (step) {
            case 0 -> {
                root = AtelierClient.session();
                if (client.player == null || client.level == null || client.getSingleplayerServer() == null
                        || client.gui.overlay() != null || AtelierClient.workLevel() != client.level
                        || !root.usageAllowed()) {
                    return false;
                }
                require(client.gui.screen() == null && !client.gui.hud.isHidden() && client.player.isCreative(),
                        "Start in creative gameplay with the HUD visible and onboarding closed");
                require(!root.connected() && !root.connecting() && root.anchors().size() == 0,
                        "Expected a disconnected model session and no existing selections");
                owner = client.player.getUUID();
                from = client.player.blockPosition().east(2);
                to = from.east().south();
                var workspace = root.workspace();
                intro = workspace.flag("intro");
                tipsOff = workspace.flag("tips.off");
                restoreTips = !intro || !tipsOff;
                if (restoreTips)
                    FeedbackWindows.dismissIntro(root);
            }
            case 1 -> {
                var initial = observe(client);
                if (initial == null) {
                    return false;
                }
                require(initial.rows().isEmpty() && masksMatch(initial.masks(), Permission.WRITE),
                        "The owner's server selection state was not empty: " + initial);
                var anchors = root.anchors();
                require(anchors.add(from), "Could not add the player selection");
                id = anchors.lastId();
                require(anchors.extend(to) && anchors.rename(0, NAME), "Could not size and name the selection");
                require(NAME.equals(anchor().name()) && anchor().box() && !anchor().ai()
                        && !anchors.adopted(anchor()) && anchors.here(anchor()) && anchors.parent(anchor()) == 0
                        && from.equals(anchor().from()) && to.equals(anchor().to()), "Wrong player selection fixture");
                pressManage(client);
            }
            case 2 -> {
                if (!(client.gui.screen() instanceof SelectionScreen panel)) {
                    return false;
                }
                list = panel;
                require(!list.delegated(), "Management did not open the player's own selection list");
                if (!ready(list) || !list.admin) {
                    return false;
                }
                openDetails(client);
            }
            case 3 -> {
                if (!ready(details)) {
                    return false;
                }
                var permission = root.anchors().permission(anchor());
                var toggle = checkDetails(false, permission);
                if (permission != Permission.WRITE) {
                    changePermission(Permission.WRITE);
                    return false;
                }
                click(details, toggle, 0.5);
            }
            case 4 -> {
                if (!verify(client, true, Permission.WRITE, "01-persistent"))
                    return false;
            }
            case 5 -> {
                closed = details;
                click(details, button(details, Component.translatable(CLOSE)), 0.5);
            }
            case 6 -> {
                if (!ready(list))
                    return false;
                require(!closed.present(), "Closing details left the previous window in the stack");
                openDetails(client);
                require(details != closed, "The row did not open a new detail window after closing");
            }
            case 7 -> {
                if (!verify(client, true, Permission.WRITE, "02-reopened"))
                    return false;
            }
            case 8 -> changePermission(Permission.READ);
            case 9 -> {
                if (!verify(client, true, Permission.READ, "03-persistent-read-only"))
                    return false;
            }
            case 10 -> changePermission(Permission.DENY);
            case 11 -> {
                if (!verify(client, true, Permission.DENY, "04-persistent-no-access"))
                    return false;
            }
            case 12 -> click(details, checkDetails(true, Permission.DENY), 0.5);
            case 13 -> {
                if (!verify(client, false, Permission.DENY, "05-temporary-no-access"))
                    return false;
            }
            case 14 -> click(details, button(details, Component.translatable(CLOSE)), 0.5);
            case 15 -> {
                if (!ready(list))
                    return false;
                click(list, button(list, Component.translatable(CLOSE)), 0.5);
                require(client.gui.screen() == null, "Closing the owner list did not return to gameplay");
                cleanLocal();
            }
            case CLEANUP -> {
                require(client.gui.screen() == null && root.anchors().find(id) == null,
                        "Cleanup did not restore gameplay and remove the fixture selection");
                if (!settled() || !confirmed(client, false, Permission.WRITE))
                    return false;
                restoreTips();
                if (failure != null)
                    throw failure;
            }
            default -> throw new AssertionError("Unexpected owner panel step " + step);
        }
        ++step;
        deadline = System.nanoTime() + TIMEOUT;
        return step == DONE;
    }

    private boolean verify(Minecraft client, boolean persistent, Permission permission, String shot) {
        if (!ready(details)) {
            return false;
        }
        checkDetails(persistent, permission);
        if (!confirmed(client, persistent, permission)) {
            return false;
        }
        capture.accept("owner-panel-" + shot);
        return true;
    }

    private boolean confirmed(Minecraft client, boolean persistent, Permission permission) {
        var state = observe(client);
        if (state == null || persistent == state.rows().isEmpty()) {
            return false;
        }
        if (persistent) {
            require(state.rows().size() == 1, "Expected exactly the new selection in the owner's saved rows: " + state);
            var only = state.rows().entrySet().iterator().next();
            require(only.getValue() instanceof JsonObject, "Invalid saved selection: " + only);
            var row = only.getValue().getAsJsonObject();
            if (!permission.name().equals(Values.text(row, "permission", ""))) {
                return false;
            }
            require(new JsonPrimitive(NAME).equals(row.get("name")) && Values.point(from).equals(row.get("from"))
                    && Values.point(to).equals(row.get("to")) && new JsonPrimitive(true).equals(row.get("box"))
                    && new JsonPrimitive(false).equals(row.get("ai"))
                    && new JsonPrimitive(false).equals(row.get("adopted")),
                    "The server did not save the named, player-originated selection and exact bounds: " + row);
            if (savedKey == null) {
                savedKey = UUID.fromString(only.getKey()).toString();
                savedRow = row;
            }
            require(savedKey.equals(only.getKey()) && row.size() == savedRow.size() && savedRow.entrySet().stream()
                    .allMatch(e -> e.getKey().equals("permission") || e.getValue().equals(row.get(e.getKey()))),
                    "Reopening or changing permission changed the saved selection identity: " + state.rows());
        }
        return masksMatch(state.masks(), permission);
    }

    private Observation observe(Minecraft client) {
        if (pending == null) {
            var server = client.getSingleplayerServer();
            require(server != null, "Lost the integrated server");
            // Observe the real owner's RPC and then read the effective masks on the server thread.
            pending = root.link().call("selection_masks", query).thenCompose(reply -> {
                require(!reply.has("error") && reply.get("persistent") instanceof JsonObject,
                        "Invalid server selection_masks reply: " + reply);
                return server.submit(() -> {
                    var player = server.getPlayerList().getPlayer(owner);
                    require(player != null, "The probe owner is not on the integrated server");
                    return new Observation(reply.getAsJsonObject("persistent"), SelectionAccess.current(player));
                });
            });
        }
        if (!pending.isDone()) {
            return null;
        }
        last = pending.join();
        pending = null;
        return last;
    }

    private boolean masksMatch(SelectionAccess masks, Permission permission) {
        return matchingLayer(masks.readOnly(), permission == Permission.READ)
                && matchingLayer(masks.hidden(), permission == Permission.DENY);
    }

    private boolean matchingLayer(List<BlockBox> boxes, boolean restricted) {
        return !restricted
                ? boxes.isEmpty()
                : boxes.size() == 1 && from.equals(boxes.getFirst().min()) && to.equals(boxes.getFirst().max());
    }

    private void openDetails(Minecraft client) {
        click(list, button(list, Component.literal(NAME)), 0.5);
        require(client.gui.screen() instanceof SelectionDetails next && !next.delegated(),
                "The named row did not open the owner's selection details");
        details = (SelectionDetails) client.gui.screen();
    }

    private Button checkDetails(boolean persistent, Permission permission) {
        var anchors = root.anchors();
        var anchor = anchor();
        require(!details.delegated() && anchors.persistent(anchor) == persistent
                && anchors.permission(anchor) == permission,
                "The local selection did not change to " + permission + (persistent ? " persistent" : " temporary"));
        var toggle = button(details, Component.translatable(persistent ? PERSISTENT : TEMPORARY));
        require(toggle instanceof Panel.Action && toggle.active
                && button(details, Component.translatable(persistent ? TEMPORARY : PERSISTENT)) == null,
                "The persistence toggle does not show the current editable state");
        require(slider().getMessage()
                .equals(Component.translatable("atelier.permission", Component.translatable(permission.key))),
                "The permission slider does not display " + permission);
        return toggle;
    }

    private void changePermission(Permission permission) {
        var slider = slider();
        // Click the center of the requested slider stop and commit on release.
        click(details, slider, (permission.ordinal() + 0.5) / PERMISSION_STOPS);
    }

    private PermissionSlider slider() {
        for (var child : details.children()) {
            if (child instanceof PermissionSlider slider && slider.visible && slider.active)
                return slider;
        }
        throw new AssertionError("Missing editable permission slider");
    }

    private static Button button(Window window, Component label) {
        for (var child : window.children()) {
            if (child instanceof Button button && button.visible && button.getMessage().equals(label))
                return button;
        }
        return null;
    }

    private void click(Window window, Button button, double horizontal) {
        require(ready(window) && button != null && button.active, "Expected an exposed window and an active control");
        var event = new MouseButtonEvent(button.getX() + button.getWidth() * horizontal,
                button.getY() + button.getHeight() / 2.0, LEFT);
        require(window.mouseClicked(event, false), "Click was not accepted: " + button.getMessage().getString());
        var current = Minecraft.getInstance().gui.screen();
        if (current != null)
            current.mouseReleased(event);
        settledAt = System.nanoTime() + Motion.OPEN;
    }

    private boolean ready(Window window) {
        return window != null && window.exposed() && !window.guiding() && settled();
    }

    private boolean settled() {
        var exit = root.workspace().exit();
        long now = System.nanoTime();
        return now >= settledAt && (exit == null || exit.bounds(now) == null);
    }

    private void pressManage(Minecraft client) {
        var mapping = KeyMapping.get("key.atelier.manage");
        require(mapping != null && !mapping.isUnbound(), "Missing Manage regions shortcut");
        var key = InputConstants.getKey(mapping.saveString());
        require(key.getType() == InputConstants.Type.KEYBOARD, "Manage regions must have a keyboard binding");
        int scan = key.getValue();
        var event = new KeyEvent(scan, SDLKeyboard.SDL_GetKeyFromScancode(scan, (short) 0, true), 0);
        long handle = client.getWindow().handle();
        client.keyboardHandler.keyPress(handle, InputConstants.PRESS, event);
        client.keyboardHandler.keyPress(handle, InputConstants.RELEASE, event);
    }

    private Anchors.Anchor anchor() {
        var anchor = root.anchors().find(id);
        require(anchor != null, "The fixture selection disappeared");
        return anchor;
    }

    private void cleanLocal() {
        if (root == null)
            return;
        var anchors = root.anchors();
        var fixture = anchors.find(id);
        if (fixture != null)
            anchors.remove(anchors.managed().indexOf(fixture));
        if (details != null)
            details.dismiss(false);
        if (list != null)
            list.dismiss(false);
    }

    private void restoreTips() {
        if (!restoreTips)
            return;
        restoreTips = false;
        if (!intro)
            root.workspace().set("intro", false);
        if (!tipsOff)
            root.workspace().set("tips.off", false);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}
