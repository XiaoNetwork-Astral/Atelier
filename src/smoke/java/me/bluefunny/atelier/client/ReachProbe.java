package me.bluefunny.atelier.client;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.mojang.blaze3d.platform.InputConstants;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.capabilities.Capability;

import org.lwjgl.sdl.SDLKeyboard;

import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.GuideScreen;
import me.bluefunny.atelier.client.ui.SelectionScreen;
import me.bluefunny.atelier.client.ui.SelectionTool;

/** Exercises Axiom input and the reach editor against server-sent blocks in a disposable creative world. */
public final class ReachProbe {
    private static final String DETAILS = "key.atelier.details";
    private static final String REGIONS = "key.atelier.regions";
    private static final String REACH = "atelier.selection.reach";
    private static final Capability AXIOM_REACH = Capability.INFINITE_REACH;

    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private final long deadline = System.nanoTime() + 45_000_000_000L;
    private AtelierSession session;
    private MinecraftServer server;
    private CompletableFuture<Origin> fixture;
    private CompletableFuture<Void> arrival;
    private CompletableFuture<Void> restore;
    private String phase = "waiting for the creative work world";
    private List<BlockPos> blocks;
    private BlockPos near;
    private BlockPos beyond;
    private BlockPos shortTarget;
    private BlockPos far;
    private BlockPos opposite;
    private Vec3 station;
    private int originalSlot;
    private boolean originalToolActive;
    private boolean originalAxiomReach;
    private double originalPlayerReach;
    private int farId;
    private int guiTick;
    private boolean held;
    private boolean done;

    private record Origin(Vec3 position, boolean flying) {
    }

    private record Step(String name, BooleanSupplier action) {
    }

    public boolean tick(Minecraft client) {
        if (done) {
            return true;
        }
        try {
            require(client.isSameThread(), "Expected the client thread");
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Timed out" + (station == null || client.player == null
                        ? ""
                        : ": position=" + client.player.position() + ", station=" + station
                                + ", flying=" + client.player.getAbilities().flying + ", missing="
                                + blocks.stream().filter(p -> !loaded(client, p)
                                        || !client.level.getBlockState(p).is(Blocks.STONE)).toList()));
            }
            if (fixture == null) {
                if (!prepareWorld(client)) {
                    return false;
                }
                start(client);
            }
            var step = steps.getFirst();
            phase = step.name();
            if (step.action().getAsBoolean()) {
                steps.removeFirst();
            }
            done = steps.isEmpty();
            return done;
        } catch (RuntimeException | AssertionError failure) {
            if (held && client.player != null) {
                attack(client, false);
            }
            if (fixture != null && restore == null) {
                restoreFixture();
            }
            throw new AssertionError("Selection reach probe: " + phase, failure);
        }
    }

    static boolean prepareWorld(Minecraft client) {
        if (client.getSingleplayerServer() == null || client.player == null || client.level == null
                || client.gui.overlay() != null || AtelierClient.workLevel() != client.level
                || !AtelierClient.session().usageAllowed()) {
            return false;
        }
        if (client.gui.screen() instanceof GuideScreen || client.gui.screen() instanceof PauseScreen) {
            client.gui.screen().onClose();
            return false;
        }
        return true;
    }

    private void start(Minecraft client) {
        PreviewMotionChecks.run();
        session = AtelierClient.session();
        server = client.getSingleplayerServer();
        require(client.player.isCreative() && client.gui.screen() == null && !client.gui.hud.isHidden(),
                "Expected an unobstructed creative player");
        require(anchors().size() == 0 && session.workspace().showRegions(), "Expected fresh, visible selections");
        require(reach() == 8, "Default selection reach is not eight blocks: " + reach());
        originalSlot = BuilderToolManager.getToolSlotSelected();
        originalToolActive = BuilderToolManager.isToolSlotActive();
        originalAxiomReach = AXIOM_REACH.isEnabled();
        originalPlayerReach = client.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE).getBaseValue();

        var spawn = client.player.blockPosition();
        var base = new BlockPos((spawn.getX() & ~15) + 7, 172, (spawn.getZ() & ~15) + 7);
        station = new Vec3(base.getX() + .5, base.getY() - 1, base.getZ() + .5);
        near = base.east(8);
        beyond = base.south(9);
        shortTarget = base.west(4);
        far = base.above(105).south(2).west(3);
        opposite = far.east(12);
        blocks = List.of(near, beyond, shortTarget, far, opposite);
        fixture = server.submit(() -> {
            var world = server.overworld();
            var player = server.getPlayerList().getPlayers().getFirst();
            var before = new Origin(player.position(), player.getAbilities().flying);
            for (var pos : blocks) {
                require(world.isEmptyBlock(pos), "Expected air at fixture " + pos);
            }
            for (var pos : blocks) {
                world.setBlock(pos, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            // Send the new airborne position before enabling flight: the old ground tick can cancel it.
            player.setDeltaMovement(Vec3.ZERO);
            player.teleportTo(station.x, station.y, station.z);
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
            return before;
        });

        await("server blocks and flying station", () -> {
            if (!fixture.isDone()) {
                return false;
            }
            fixture.join();
            if (arrival == null) {
                if (client.player.getAbilities().flying && client.player.position().distanceToSqr(station) < 4) {
                    arrival = alignStation(client, station);
                }
                return false;
            }
            if (!arrival.isDone()) {
                return false;
            }
            arrival.join();
            return client.player.getAbilities().flying && client.player.position().distanceToSqr(station) < .01
                    && blocks.stream().allMatch(pos -> loaded(client, pos) && client.level.getBlockState(pos)
                            .is(Blocks.STONE));
        });
        step("default reach with both Axiom and player ranges", () -> defaultReach(client));
        step("finite four-block reach and independent Alt input", () -> {
            setReach(client, 4);
            miss(client, near);
            point(client, shortTarget);
            air(client);
        });
        step("finite twelve-block reach", () -> {
            setReach(client, 12);
            point(client, beyond);
            miss(client, far);
        });
        step("unlimited reach selects two server-sent distant blocks", () -> unlimited(client));
        visibility(client);
        handles(client);
        step("default reach blocks distant outline and grips again", () -> {
            setReach(client, 8);
            look(client, edge().add(1, 0, 0));
            untargetable(client);
            look(client, Vec3.atLowerCornerOf(far.east().above()).add(-.035, 0, .5));
            untargetable(client);
        });
        step("restore fixture and original controls", () -> {
            anchors().clear();
            AXIOM_REACH.setEnabled(originalAxiomReach);
            client.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE).setBaseValue(originalPlayerReach);
            BuilderToolManager.setToolSlotSelected(originalSlot);
            BuilderToolManager.setToolSlotActive(originalToolActive, false);
            restoreFixture();
        });
        await("server cleanup reaches the client", () -> {
            if (!restore.isDone()) {
                return false;
            }
            restore.join();
            return client.player.position().distanceToSqr(fixture.join().position()) < .25
                    && blocks.stream().allMatch(client.level::isEmptyBlock);
        });
    }

    private void defaultReach(Minecraft client) {
        for (int slot = 0; slot < BuilderToolManager.getToolCount(); slot++) {
            if (BuilderToolManager.getToolForIndex(slot) instanceof SelectionTool) {
                BuilderToolManager.setToolSlotSelected(slot);
                break;
            }
        }
        BuilderToolManager.setToolSlotActive(true, false);
        require(SelectionTool.active(client), "Axiom did not activate Atelier's tool");
        require(AXIOM_REACH.allowedByServer(), "The isolated Axiom session does not allow testing infinite reach");
        for (boolean infinite : new boolean[]{false, true}) {
            AXIOM_REACH.setEnabled(infinite);
            require(AXIOM_REACH.isEnabled() == infinite, "Axiom reach did not switch to " + infinite);
            for (double range : new double[]{1, 64}) {
                client.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE).setBaseValue(range);
                require(reach() == 8, "Axiom or the player attribute changed the Atelier preference");
                if (!infinite) {
                    double vanilla = client.player.blockInteractionRange();
                    require(range == 1 ? vanilla < 7.5 : vanilla > 8.5,
                            "Vanilla reach did not cross the selection boundary: " + vanilla);
                }
                var placed = point(client, near);
                miss(client, beyond);
                click(client, UserAction.RIGHT_MOUSE);
                require(placed.equals(anchors().find(placed.id())), "Second corner exceeded eight blocks");
                require(!BuilderToolManager.setPos1(beyond) && !BuilderToolManager.setPos2(beyond),
                        "Axiom's coordinate shortcuts exceeded eight blocks");
                require(placed.equals(anchors().find(placed.id())), "Rejected shortcuts changed the point");
            }
        }
    }

    private void air(Minecraft client) {
        look(client, Vec3.atCenterOf(beyond));
        require(SelectionTool.cursorPreview(client) == null, "Finite block reach unexpectedly saw through to air");
        short modifiers = SDLKeyboard.SDL_GetModState();
        require(!client.hasAltDown(), "Alt was already down in the isolated client");
        long handle = client.getWindow().handle();
        short heldMods = (short) (modifiers | InputConstants.MOD_ALT);
        SDLKeyboard.SDL_SetModState(heldMods);
        try {
            client.keyboardHandler.keyPress(handle, InputConstants.PRESS, key(InputConstants.KEY_RALT, heldMods));
            require(client.hasAltDown(), "Minecraft did not receive the SDL Alt modifier");
            var initial = SelectionTool.cursorPreview(client);
            require(initial != null && client.level.isEmptyBlock(initial), "Alt did not preview an air cell");
            wheel(client, 16);
            try {
                var air = SelectionTool.cursorPreview(client);
                require(air != null && initial.distSqr(air) > 12 * 12 && client.level.isEmptyBlock(air)
                        && air.getZ() > beyond.getZ(), "Alt distance did not pass the unreachable real block");
                var selected = addPoint(client, air);
                require(selected.isPoint() && reach() == 4, "Alt changed the block reach or did not create a point");
            } finally {
                wheel(client, -16);
            }
            require(initial.equals(SelectionTool.cursorPreview(client)), "Alt wheel did not restore the air cursor");
        } finally {
            SDLKeyboard.SDL_SetModState(modifiers);
            client.keyboardHandler.keyPress(handle, InputConstants.RELEASE, key(InputConstants.KEY_RALT, modifiers));
        }
        require(!client.hasAltDown() && SelectionTool.cursorPreview(client) == null,
                "Releasing Alt left the air cursor active");
    }

    private void unlimited(Minecraft client) {
        client.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE).setBaseValue(1);
        AXIOM_REACH.setEnabled(false);
        require(!AXIOM_REACH.isEnabled() && client.player.blockInteractionRange() < 8,
                "Unlimited Atelier reach needs a short ordinary reach control");
        setReach(client, 0);
        require(loaded(client, far) && loaded(client, opposite)
                && client.player.getEyePosition().distanceTo(Vec3.atCenterOf(far)) > 100,
                "The distant fixture was not loaded more than 100 blocks away");
        int count = anchors().size();
        farId = point(client, far).id();
        look(client, Vec3.atCenterOf(opposite));
        require(opposite.equals(SelectionTool.cursorPreview(client)), "Zero reach missed the second distant block");
        click(client, UserAction.RIGHT_MOUSE);
        require(anchors().size() == count + 1 && corners(far, opposite) && !anchors().find(farId).isPoint(),
                "The distant second click did not extend the original point");
        var unloaded = far.east(8192);
        require(!loaded(client, unloaded) && !BuilderToolManager.setPos1(unloaded),
                "Unlimited reach accepted an unloaded coordinate");
    }

    private void visibility(Minecraft client) {
        step("details opens from the distant outline", () -> {
            look(client, edge());
            require(anchors().find(farId).equals(SelectionTool.pointed(client)), "Distant outline was not pointed");
            shortcut(client, DETAILS);
        });
        await("details screen from the outline", () -> {
            var screen = client.gui.screen();
            if (screen == null) {
                return false;
            }
            require(Component.translatable("atelier.details").equals(screen.getTitle()), "Wrong details window");
            require(SelectionTool.pointed(client) == null && SelectionTool.cursorPreview(client) == null,
                    "A visible screen did not suspend world targeting");
            screen.onClose();
            shortcut(client, REGIONS);
            return true;
        });
        await("regions shortcut hides world interactivity", () -> {
            if (session.workspace().showRegions()) {
                return false;
            }
            untargetable(client);
            look(client, Vec3.atCenterOf(far));
            miss(client, far);
            look(client, edge());
            shortcut(client, DETAILS);
            guiTick = client.gui.hud.getGuiTicks();
            return true;
        });
        await("hidden details shortcut is ignored", () -> {
            require(client.gui.screen() == null, "Hidden regions still opened details");
            if (client.gui.hud.getGuiTicks() - guiTick < 2) {
                return false;
            }
            shortcut(client, "key.atelier.manage");
            return true;
        });
        await("manager remains usable for hidden regions", () -> {
            var screen = client.gui.screen();
            if (screen == null) {
                return false;
            }
            require(screen instanceof SelectionScreen && corners(far, opposite), "Hidden area was lost to management");
            screen.onClose();
            shortcut(client, REGIONS);
            return true;
        });
        await("regions shortcut restores the outline", () -> {
            if (!session.workspace().showRegions()) {
                return false;
            }
            require(anchors().find(farId).equals(SelectionTool.pointed(client)), "Shown outline did not return");
            press(client, key(InputConstants.KEY_F1, (short) 0));
            return true;
        });
        await("F1 hides the outline and its grips", () -> {
            if (!client.gui.hud.isHidden()) {
                return false;
            }
            untargetable(client);
            press(client, key(InputConstants.KEY_F1, (short) 0));
            return true;
        });
        await("F1 restores the outline", () -> {
            if (client.gui.hud.isHidden()) {
                return false;
            }
            require(anchors().find(farId).equals(SelectionTool.pointed(client)),
                    "HUD return did not restore targeting");
            return true;
        });
    }

    private void handles(Minecraft client) {
        step("resize the actual distant endpoint with the wheel", () -> {
            look(client, Vec3.atLowerCornerOf(far).add(-.035, 0, .5));
            attack(client, true);
            click(client, UserAction.LEFT_MOUSE);
            require(anchors().editing() && anchors().sizing(), "Distant endpoint did not start a resize gesture");
            wheel(client, 1);
            require(corners(far.above(), opposite), "Wheel did not move only the held endpoint");
            attack(client, false);
        });
        await("endpoint resize commits on release", () -> {
            if (anchors().dragging()) {
                return false;
            }
            require(corners(far.above(), opposite), "Releasing the endpoint discarded the resize");
            return true;
        });
        step("move the distant box by its edge", () -> {
            look(client, edge());
            attack(client, true);
            click(client, UserAction.LEFT_MOUSE);
            require(anchors().editing() && !anchors().sizing(), "Box edge did not start a move gesture");
            look(client, edge().add(1, 0, 0));
        });
        await("client drag tick moves both endpoints", () -> {
            require(anchors().editing() && !anchors().sizing(), "Edge drag ended while attack was held");
            if (!corners(far.east().above(), opposite.east())) {
                return false;
            }
            attack(client, false);
            return true;
        });
        await("edge move commits on release", () -> {
            if (anchors().dragging()) {
                return false;
            }
            require(corners(far.east().above(), opposite.east()), "Releasing the edge discarded the move");
            return true;
        });
    }

    private Vec3 edge() {
        return Vec3.atLowerCornerOf(far).add(3.5, 0, .035);
    }

    private boolean corners(BlockPos from, BlockPos to) {
        var anchor = anchors().find(farId);
        return anchor != null && from.equals(anchor.from()) && to.equals(anchor.to());
    }

    private void untargetable(Minecraft client) {
        var original = anchors().find(farId);
        int count = anchors().size();
        require(SelectionTool.pointed(client) == null && SelectionTool.cursorPreview(client) == null,
                "A hidden or out-of-reach outline still targeted");
        attack(client, true);
        try {
            click(client, UserAction.LEFT_MOUSE);
            require(!anchors().dragging() && anchors().size() == count && original.equals(anchors().find(farId)),
                    "A hidden or out-of-reach gesture changed the region");
        } finally {
            attack(client, false);
        }
    }

    private void setReach(Minecraft client, int value) {
        int old = reach();
        var settings = new ConnectionScreen(null, session);
        client.gui.setScreen(settings);
        press(settings, "atelier.selections");
        var footer = button(settings, "atelier.apply");
        require(footer != null, "Settings Apply button missing");
        for (int i = 0; i < 24 && button(settings, "atelier.advanced") == null; i++) {
            settings.mouseScrolled(footer.getX() + 4, footer.getY() + 4, 0, -1);
        }
        press(settings, "atelier.advanced");
        press(settings, REACH);
        var editor = client.gui.screen();
        require(editor != null && editor != settings && editor.getTitle().equals(Component.translatable(REACH)),
                "Reach editor did not open");
        var field = editor.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                .filter(box -> box.getMessage().equals(Component.translatable(REACH))).findFirst().orElseThrow();
        require(field.isFocused() && field.getValue().equals(Integer.toString(old)),
                "Reach editor did not start with the live value " + old);
        editor.keyPressed(key(InputConstants.KEY_A, (short) InputConstants.MOD_CONTROL));
        String digits = Integer.toString(value);
        for (int i = 0; i < digits.length(); i++) {
            require(editor.charTyped(new CharacterEvent(digits.charAt(i))), "Reach editor rejected a digit");
        }
        require(digits.equals(field.getValue()), "Reach editor did not accept " + value);
        require(editor.keyPressed(key(InputConstants.KEY_RETURN, (short) 0)), "Reach editor ignored Return");
        require(client.gui.screen() == settings && reach() == old, "Draft reach leaked before Apply");
        press(settings, "atelier.apply");
        require(reach() == value, "Apply did not set reach to " + value);
        press(settings, "screen.atelier.close");
        require(client.gui.screen() == null && SelectionTool.active(client), "Tool did not resume after settings");
    }

    private Anchors.Anchor point(Minecraft client, BlockPos pos) {
        look(client, Vec3.atCenterOf(pos));
        require(pos.equals(SelectionTool.cursorPreview(client)), "Wrong block cursor at " + pos);
        return addPoint(client, pos);
    }

    private Anchors.Anchor addPoint(Minecraft client, BlockPos pos) {
        int count = anchors().size();
        click(client, UserAction.LEFT_MOUSE);
        require(anchors().size() == count + 1 && !anchors().dragging(), "Left click did not create a point at " + pos);
        var added = anchors().entries().getLast();
        require(added.isPoint() && added.from().equals(pos),
                "Left click selected " + added.from() + " instead of " + pos);
        return added;
    }

    private void miss(Minecraft client, BlockPos pos) {
        look(client, Vec3.atCenterOf(pos));
        int count = anchors().size();
        require(SelectionTool.cursorPreview(client) == null, "Unexpected block cursor at " + pos + " reach=" + reach());
        click(client, UserAction.LEFT_MOUSE);
        require(anchors().size() == count && !anchors().dragging(), "Left click unexpectedly selected " + pos);
    }

    private void attack(Minecraft client, boolean down) {
        KeyMapping.set(KeyMappingHelper.getBoundKeyOf(client.options.keyAttack), down);
        held = down;
    }

    private static void click(Minecraft client, UserAction action) {
        BuilderToolManager.callAction(action, client.hitResult);
    }

    private static void look(Minecraft client, Vec3 point) {
        client.player.lookAt(EntityAnchorArgument.Anchor.EYES, point);
    }

    private static void wheel(Minecraft client, int amount) {
        client.mouseHandler.onScroll(client.getWindow().handle(), 0, amount);
    }

    private static boolean loaded(Minecraft client, BlockPos pos) {
        return client.level.getChunkSource().getChunk(pos.getX() >> 4, pos.getZ() >> 4, ChunkStatus.FULL,
                false) != null;
    }

    private static void shortcut(Minecraft client, String name) {
        var mapping = KeyMapping.get(name);
        require(mapping != null && !mapping.isUnbound(), "Missing shortcut " + name);
        var bound = KeyMappingHelper.getBoundKeyOf(mapping);
        require(bound.getType() == InputConstants.Type.KEYBOARD, "Expected a keyboard shortcut for " + name);
        press(client, key(bound.getValue(), (short) 0));
    }

    private static KeyEvent key(int scancode, short mods) {
        return new KeyEvent(scancode, SDLKeyboard.SDL_GetKeyFromScancode(scancode, mods, true), mods);
    }

    private static void press(Minecraft client, KeyEvent event) {
        long handle = client.getWindow().handle();
        client.keyboardHandler.keyPress(handle, InputConstants.PRESS, event);
        client.keyboardHandler.keyPress(handle, InputConstants.RELEASE, event);
    }

    private static Button button(Screen screen, String key) {
        var label = Component.translatable(key).getContents();
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(widget -> widget.visible && widget.getMessage().getContents().equals(label))
                .findFirst().orElse(null);
    }

    private static void press(Screen screen, String key) {
        var button = button(screen, key);
        require(button != null && button.active, "Missing or inactive button " + key);
        var event = new MouseButtonEvent(button.getX() + button.getWidth() / 2, button.getY() + button.getHeight() / 2,
                new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        require(screen.mouseClicked(event, false), "Settings did not accept click on " + key);
        screen.mouseReleased(event);
    }

    // Wait for the client to enter flight before fixing the exact eye position. The first
    // airborne tick can integrate gravity before the abilities packet arrives.
    static CompletableFuture<Void> alignStation(Minecraft client, Vec3 station) {
        var server = client.getSingleplayerServer();
        var id = client.player.getUUID();
        return server.submit(() -> {
            var player = server.getPlayerList().getPlayer(id);
            require(player != null && player.getAbilities().flying, "Expected flight before positioning");
            player.setDeltaMovement(Vec3.ZERO);
            player.teleportTo(station.x, station.y, station.z);
        });
    }

    private void restoreFixture() {
        restore = fixture.thenCompose(before -> server.submit(() -> {
            var world = server.overworld();
            for (var pos : blocks) {
                world.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            var player = server.getPlayerList().getPlayers().getFirst();
            var pos = before.position();
            player.teleportTo(pos.x, pos.y, pos.z);
            player.getAbilities().flying = before.flying();
            player.onUpdateAbilities();
            return null;
        }));
    }

    private Anchors anchors() {
        return session.anchors();
    }

    private int reach() {
        return session.workspace().selectionReach();
    }

    private void await(String name, BooleanSupplier action) {
        steps.addLast(new Step(name, action));
    }

    private void step(String name, Runnable action) {
        await(name, () -> {
            action.run();
            return true;
        });
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
