package me.bluefunny.atelier.client.ui;

import com.moulberry.axiom.buildertools.BuilderToolManager;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;

public final class AtelierControls {
    private final AtelierSession session;
    private final Anchors anchors;
    private boolean registered;

    public AtelierControls(AtelierSession session, Anchors anchors) {
        this.session = session;
        this.anchors = anchors;
    }

    private int idleTicks;
    private boolean replayIntro;
    public void register(me.bluefunny.atelier.client.preview.PreviewRenderer previews) {
        if (registered) {
            return;
        }
        registered = true;
        // Minecraft persists custom bindings in options.txt under these two original keys.
        KeyMapping open = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.axiom_atelier.open",
                GLFW.GLFW_KEY_Y, "key.categories.atelier"));
        KeyMapping select = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.axiom_atelier.select",
                GLFW.GLFW_KEY_J, "key.categories.atelier"));
        KeyMapping details = KeyBindingHelper
                .registerKeyBinding(new KeyMapping("key.atelier.details", GLFW.GLFW_KEY_K, "key.categories.atelier"));
        KeyMapping focus = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.atelier.focus",
                GLFW.GLFW_KEY_U, "key.categories.atelier"));
        KeyMapping manager = key("manage", GLFW.GLFW_KEY_I);
        KeyMapping regions = key("regions", GLFW.GLFW_KEY_B);
        KeyMapping cards = key("cards", GLFW.GLFW_KEY_H), show = key("projection", GLFW.GLFW_KEY_O),
                up = key("layer_up", GLFW.GLFW_KEY_PAGE_UP), down = key("layer_down", GLFW.GLFW_KEY_PAGE_DOWN),
                all = key("layer_all", GLFW.GLFW_KEY_HOME);
        session.workspace().register();
        Workspace.hud(net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements.SUBTITLES,
                net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("atelier", "scratch_keys"),
                (graphics, tick) -> {
                    var client = Minecraft.getInstance();
                    if (client.screen == null && client.level != null
                            && client.level.dimension() == me.bluefunny.atelier.server.ScratchSpace.KEY)
                        SelectionTool.scratchHints(graphics, manager, open);
                });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> dispatcher
                .register(ClientCommandManager.literal("atelierintro").executes(context -> {
                    replayIntro = true;
                    return 1;
                })));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.options.hideGui) {
                idleTicks = 0;
                replayIntro = false;
                for (var binding : java.util.List.of(manager, open, focus, details, regions, cards, show, up, down, all,
                        select))
                    while (binding.consumeClick()) {
                    }
                if (anchors.dragging() && !client.options.keyAttack.isDown())
                    anchors.finishDrag();
                if (client.screen instanceof Window window) {
                    session.workspace().suspend(window);
                    client.setScreen(null);
                }
                return;
            }
            if (client.level != null && client.level.dimension() == me.bluefunny.atelier.server.ScratchSpace.KEY) {
                while (manager.consumeClick()) {
                    if (client.screen == null) {
                        var back = new com.google.gson.JsonObject();
                        back.addProperty("op", "back");
                        me.bluefunny.atelier.client.AtelierClient.scratch(back);
                    }
                }
                while (open.consumeClick()) {
                    if (client.screen == null)
                        client.setScreen(new ScratchScreen(null));
                }
                while (cards.consumeClick())
                    if (client.screen == null)
                        session.workspace().set("hideCards", session.workspace().showCards());
                for (var binding : java.util.List.of(focus, details, regions, show, up, down, all, select))
                    while (binding.consumeClick()) {
                    }
                return;
            }

            while (manager.consumeClick())
                if (client.screen == null && client.player != null && client.level != null)
                    manage(client, anchors);
            if (replayIntro) {
                replayIntro = false;
                if (client.level != null && client.screen == null)
                    client.setScreen(GuideScreen.setup(null, session));
            }
            if (client.level == null || client.player == null || client.screen != null || client.getOverlay() != null
                    || !client.player.isCreative() || session.workspace().hasPassive()
                    || session.workspace().flag("intro")
                    || !net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
                            .canSend(me.bluefunny.atelier.network.AtelierPackets.REQUEST_TYPE))
                idleTicks = 0;
            else if (++idleTicks >= 30) {
                idleTicks = 0;
                client.setScreen(GuideScreen.setup(null, session));
            }
            if (anchors.dragging()) {
                if (client.player == null || client.level == null || client.screen != null
                        || !client.options.keyAttack.isDown() || !BuilderToolManager.isToolSlotActive()
                        || !BuilderToolManager.selectedToolIs(SelectionTool.class)) {
                    anchors.finishDrag();
                } else {
                    anchors.drag(SelectionTool.target(client));
                }
            }
            while (regions.consumeClick())
                session.workspace().set("hideRegions", session.workspace().showRegions());
            while (cards.consumeClick())
                session.workspace().set("hideCards", session.workspace().showCards());
            var design = session.conversations().active().design();
            while (show.consumeClick())
                design.projectionVisible(!design.projectionVisible());
            while (up.consumeClick())
                previews.layer(1, design);
            while (down.consumeClick())
                previews.layer(-1, design);
            while (all.consumeClick())
                previews.layer(0, design);
            while (focus.consumeClick()) {
                if (client.screen == null && client.level != null && client.player != null
                        && session.workspace().hasPassive())
                    client.setScreen(session.workspace().focus());
            }
            while (details.consumeClick()) {
                if (client.screen == null && client.player != null && client.level != null
                        && session.workspace().showRegions()) {
                    Vec3 eye = client.player.getEyePosition();
                    var pointed = anchors.pointed(eye,
                            eye.add(client.player.getViewVector(1f).scale(Anchors.HOVER_DISTANCE)));
                    if (pointed != null) {
                        var previous = session.workspace().focus();
                        if (previous == null)
                            client.setScreen(new SelectionDetails(null, anchors, pointed.id()));
                        else {
                            client.setScreen(previous);
                            var dialog = previous.find(SelectionDetails.class);
                            if (dialog != null)
                                dialog.select(pointed.id(), null);
                            previous.open(new SelectionDetails(previous, anchors, pointed.id()));
                        }
                    }
                }
            }
            while (open.consumeClick()) {
                if (client.player != null && client.level != null && client.screen == null) {
                    var previous = session.workspace().focus();
                    if (previous == null)
                        client.setScreen(new AtelierScreen(session, anchors));
                    else {
                        client.setScreen(previous);
                        if (previous.find(AtelierScreen.class) == null)
                            previous.open(new AtelierScreen(session, anchors));
                    }
                }
            }
            while (select.consumeClick()) {
                if (client.player != null && client.level != null && client.screen == null) {
                    select(client);
                }
            }
        });
    }

    private void select(Minecraft client) {
        if (Screen.hasControlDown()) {
            if (anchors.hasLocks()) {
                feedback(client, "atelier.locked");
                return;
            }
            anchors.clear();
            feedback(client, "message.atelier.cleared");
            return;
        }
        if (Screen.hasAltDown()) {
            if (anchors.undo()) {
                feedback(client, "message.atelier.undone");
            }
            return;
        }
        target(client, anchors, Screen.hasShiftDown(), false, client.hitResult);
    }

    private static KeyMapping key(String name, int key) {
        return KeyBindingHelper
                .registerKeyBinding(new KeyMapping("key.atelier." + name, key, "key.categories.atelier"));
    }
    static void manage(Minecraft client, Anchors anchors) {
        var previous = AtelierClient.session().workspace().focus();
        if (previous == null)
            client.setScreen(new SelectionScreen(null, anchors, null));
        else {
            client.setScreen(previous);
            previous.open(new SelectionScreen(previous, anchors, null));
        }
    }

    static void corner(boolean second, HitResult hit) {
        Minecraft client = Minecraft.getInstance();
        var anchors = AtelierClient.session().anchors();
        if (anchors.dragging()) {
            if (!second)
                return;
            if (client.options.keyAttack.isDown()) {
                anchors.cancelDrag();
                return;
            }
            anchors.finishDrag();
        }
        if (!second && client.options.keyAttack.isDown() && SelectionTool.grab(client))
            return;
        target(client, anchors, second, true, hit);
    }

    static double reach(Minecraft client) {
        return com.moulberry.axiom.capabilities.Capability.INFINITE_REACH.isEnabled()
                ? Math.max(128, client.options.getEffectiveRenderDistance() * 16)
                : client.player.blockInteractionRange() + 2;
    }
    static boolean inReach(BlockPos pos) {
        var client = Minecraft.getInstance();
        return client.player != null && new net.minecraft.world.phys.AABB(pos)
                .distanceToSqr(client.player.getEyePosition()) <= Math.pow(reach(client), 2);
    }
    static BlockPos aim(Minecraft client, boolean air) {
        return aim(client, air, client.hitResult);
    }

    private static BlockPos aim(Minecraft client, boolean air, HitResult target) {
        Vec3 eye = client.player.getEyePosition();
        Vec3 ray = client.player.getViewVector(1f);
        if (!air) {
            // Axiom starts its search one cell past the world entry point when flying below the floor.
            boolean outside = eye.y < client.level.getMinY() || eye.y >= client.level.getMaxY() + 1;
            double reach = reach(client);
            BlockPos selected = target instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK
                    && block.getLocation().distanceToSqr(eye) <= reach * reach && inReach(block.getBlockPos())
                            ? block.getBlockPos()
                            : null;
            if (selected != null && !outside)
                return selected;
            var hit = client.level.clip(new ClipContext(eye, eye.add(ray.scale(reach)), ClipContext.Block.OUTLINE,
                    client.player.isUnderWater() ? ClipContext.Fluid.NONE : ClipContext.Fluid.WATER, client.player));
            return hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : selected;
        }
        BlockPos pos = BlockPos.containing(eye.add(ray.scale(SelectionTool.distance())));
        return client.level.isInWorldBounds(pos) && client.level.getWorldBorder().isWithinBounds(pos) ? pos : null;
    }

    private static void target(Minecraft client, Anchors anchors, boolean second, boolean builder, HitResult hit) {
        BlockPos point = aim(client, builder && Screen.hasAltDown(), hit);
        if (point == null) {
            if (!builder && !(BuilderToolManager.isToolSlotActive()
                    && BuilderToolManager.selectedToolIs(SelectionTool.class)))
                feedback(client, "message.atelier.no_target");
            return;
        }
        if (second) {
            if (anchors.extend(point)) {
                if (!builder)
                    feedback(client, "message.atelier.extended_numbered", anchors.lastTitle(),
                            RegionCoordinates.point(point));
            } else {
                feedback(client, "message.atelier.no_point");
            }
        } else {
            if (builder && client.options.keyAttack.isDown()) {
                anchors.begin(point);
                if (Screen.hasAltDown())
                    anchors.holdAir();
            } else
                anchors.add(point);
            if (!builder)
                feedback(client, "message.atelier.selected_numbered", anchors.lastTitle(),
                        RegionCoordinates.point(point));
        }
    }

    private static void feedback(Minecraft client, String key, Object... args) {
        client.gui.setOverlayMessage(Component.translatable(key, args), false);
    }
}
