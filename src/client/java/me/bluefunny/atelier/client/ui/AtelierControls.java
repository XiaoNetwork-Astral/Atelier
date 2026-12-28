package me.bluefunny.atelier.client.ui;

import java.util.List;

import com.google.gson.JsonObject;
import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.AxiomClient;
import com.moulberry.axiom.ClientEvents;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.capabilities.Capability;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.server.ScratchSpace;

public final class AtelierControls {
    private final AtelierSession session;
    private final Anchors anchors;
    private boolean registered;

    public AtelierControls(AtelierSession session, Anchors anchors) {
        this.session = session;
        this.anchors = anchors;
    }

    public static Component configTip() {
        var command = Component.literal("/atelierconfig")
                .withStyle(style -> style.withClickEvent(new ClickEvent.RunCommand("/atelierconfig")));
        return Component.translatable("atelier.config.tip", command).withColor(Panel.AQUA & 0xffffff);
    }

    private boolean replayIntro;
    private boolean openConfig;

    public void register(PreviewRenderer previews) {
        if (registered) {
            return;
        }
        registered = true;
        // Minecraft persists custom bindings in options.txt under this original key.
        KeyMapping open = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.axiom_atelier.open",
                GLFW.GLFW_KEY_Y, "key.categories.atelier"));
        KeyMapping details = KeyBindingHelper
                .registerKeyBinding(new KeyMapping("key.atelier.details", GLFW.GLFW_KEY_K, "key.categories.atelier"));
        KeyMapping focus = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.atelier.focus",
                GLFW.GLFW_KEY_U, "key.categories.atelier"));
        KeyMapping manager = key("manage", GLFW.GLFW_KEY_I);
        KeyMapping regions = key("regions", GLFW.GLFW_KEY_B);
        KeyMapping cards = key("cards", GLFW.GLFW_KEY_H);
        KeyMapping show = key("projection", GLFW.GLFW_KEY_O);
        KeyMapping up = key("layer_up", GLFW.GLFW_KEY_PAGE_UP);
        KeyMapping down = key("layer_down", GLFW.GLFW_KEY_PAGE_DOWN);
        KeyMapping all = key("layer_all", GLFW.GLFW_KEY_HOME);
        session.workspace().register();
        Workspace.hud(VanillaHudElements.SUBTITLES,
                ResourceLocation.fromNamespaceAndPath("atelier", "scratch_keys"),
                (graphics, tick) -> {
                    var client = Minecraft.getInstance();
                    if (client.screen == null && client.level != null
                            && ScratchSpace.isScratch(client.level.dimension())) {
                        SelectionTool.scratchHints(graphics, manager, open, focus);
                    }
                });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> {
            dispatcher.register(ClientCommandManager.literal("atelierintro").executes(context -> {
                replayIntro = true;
                return 1;
            }));
            dispatcher.register(ClientCommandManager.literal("atelierconfig").executes(context -> {
                openConfig = true;
                return 1;
            }));
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.options.hideGui) {
                if (anchors.dragging()) {
                    anchors.cancelDrag();
                }

                openConfig = replayIntro = false;
                for (var binding : List.of(manager, open, focus, details, regions, cards, show, up, down,
                        all)) {
                    while (binding.consumeClick()) {
                    }
                }

                if (client.screen instanceof Window window) {
                    window.hideForHud();
                }
                return;
            }
            if (client.level == null || client.player == null) {
                openConfig = replayIntro = false;
            } else if (openConfig) {
                openConfig = false;
                var current = client.screen instanceof Window window
                        ? window
                        : client.screen == null ? session.workspace().focus() : null;
                if (current == null) {
                    client.setScreen(new ConnectionScreen(client.screen, session));
                } else {
                    if (client.screen != current) {
                        client.setScreen(current);
                    }

                    current.open(new ConnectionScreen(current, session));
                }
            } else if (replayIntro && client.screen == null) {
                replayIntro = false;
                session.workspace().resetTips();
                client.setScreen(GuideScreen.setup(null, session));
            }

            if (client.level != null && ScratchSpace.isScratch(client.level.dimension())) {
                while (manager.consumeClick()) {
                    if (client.screen == null) {
                        var back = new JsonObject();
                        back.addProperty("op", "back");
                        AtelierClient.scratch(back);
                    }
                }

                while (open.consumeClick()) {
                    if (client.screen == null) {
                        client.setScreen(new ScratchScreen(null));
                    }
                }

                while (focus.consumeClick()) {
                    if (client.screen == null) {
                        session.workspace().openChat(session, false);
                    }
                }
                while (details.consumeClick()) {
                    if (client.screen == null) {
                        // A spectator ray points at the display copy, not at an original-world selection.
                        manage(client, anchors);
                    }
                }
            }

            while (manager.consumeClick()) {
                if (client.screen == null && client.player != null && client.level != null) {
                    manage(client, anchors);
                }
            }

            if (client.level != null && client.player != null && client.screen == null && client.getOverlay() == null
                    && !session.workspace().hasPassive() && !session.workspace().flag("intro")
                    && AxiomClient.serverConfig != null && ClientEvents.allowedOnServer
                    && ClientEvents.serverSupportsAxiom
                    && Axiom.configuration.internal.shownIntroduction) {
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

            while (regions.consumeClick()) {
                session.workspace().set("hideRegions", session.workspace().showRegions());
            }
            while (cards.consumeClick()) {
                session.workspace().set("hideCards", session.workspace().showCards());
            }

            var design = session.conversations().active().design();
            while (show.consumeClick()) {
                design.projectionVisible(!design.projectionVisible());
            }
            while (up.consumeClick()) {
                previews.layer(1, design);
            }

            while (down.consumeClick()) {
                previews.layer(-1, design);
            }
            while (all.consumeClick()) {
                previews.layer(0, design);
            }

            while (focus.consumeClick()) {
                if (client.screen == null && client.level != null && client.player != null
                        && session.workspace().hasPassive()) {
                    client.setScreen(session.workspace().focus());
                }
            }

            while (details.consumeClick()) {
                if (client.screen == null && client.player != null && client.level != null
                        && session.workspace().showRegions()) {
                    Vec3 eye = client.player.getEyePosition();
                    var pointed = anchors.pointed(eye,
                            eye.add(client.player.getViewVector(1f).scale(Anchors.HOVER_DISTANCE)));
                    if (pointed != null) {
                        var previous = session.workspace().focus();
                        if (previous == null) {
                            client.setScreen(new SelectionDetails(null, anchors, pointed.id()));
                        } else {
                            client.setScreen(previous);
                            var dialog = previous.find(SelectionDetails.class);
                            if (dialog != null) {
                                dialog.select(pointed.id(), null);
                            }

                            previous.open(new SelectionDetails(previous, anchors, pointed.id()));
                        }
                    }
                }
            }

            while (open.consumeClick()) {
                if (client.player != null && client.level != null && client.screen == null) {
                    session.workspace().openChat(session, false);
                }
            }
        });
    }

    private static KeyMapping key(String name, int key) {
        return KeyBindingHelper
                .registerKeyBinding(new KeyMapping("key.atelier." + name, key, "key.categories.atelier"));
    }

    static void manage(Minecraft client, Anchors anchors) {
        var previous = AtelierClient.session().workspace().focus();
        if (previous == null) {
            client.setScreen(new SelectionScreen(null, anchors, null));
        } else {
            client.setScreen(previous);
            previous.open(new SelectionScreen(previous, anchors, null));
        }
    }

    static void corner(boolean second, HitResult hit) {
        Minecraft client = Minecraft.getInstance();
        if (client.options.hideGui || client.level == null || client.player == null || client.screen != null) {
            return;
        }

        var anchors = AtelierClient.session().anchors();
        SelectionTool.feedback(null);
        if (anchors.dragging()) {
            if (!second) {
                return;
            }
            if (client.options.keyAttack.isDown()) {
                anchors.cancelDrag();
                return;
            }

            anchors.finishDrag();
        }
        if (!second && client.options.keyAttack.isDown() && SelectionTool.grab(client)) {
            return;
        }

        target(client, anchors, second, hit);
    }

    static double reach(Minecraft client) {
        return Capability.INFINITE_REACH.isEnabled()
                ? Math.max(128, client.options.getEffectiveRenderDistance() * 16)
                : client.player.blockInteractionRange() + 2;
    }

    static boolean inReach(BlockPos pos) {
        var client = Minecraft.getInstance();
        return client.player != null && new AABB(pos)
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
            if (selected != null && !outside) {
                return selected;
            }

            var hit = client.level.clip(new ClipContext(eye, eye.add(ray.scale(reach)), ClipContext.Block.OUTLINE,
                    client.player.isUnderWater() ? ClipContext.Fluid.NONE : ClipContext.Fluid.WATER, client.player));
            return hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : selected;
        }
        return BlockPos.containing(eye.add(ray.scale(SelectionTool.distance())));
    }

    private static void target(Minecraft client, Anchors anchors, boolean second, HitResult hit) {
        BlockPos point = aim(client, Screen.hasAltDown(), hit);
        if (point == null) {
            return;
        }
        if (!Anchors.selectable(point)) {
            feedback(client, "atelier.hint.out_of_bounds");
            return;
        }
        if (second) {
            if (!anchors.extend(point)) {
                feedback(client, "message.atelier.no_point");
            }
        } else if (client.options.keyAttack.isDown()) {
            anchors.begin(point);
            if (Screen.hasAltDown()) {
                anchors.holdAir();
            }
        } else {
            anchors.add(point);
        }
    }

    private static void feedback(Minecraft client, String key) {
        if (SelectionTool.active(client)
                && !ScratchSpace.isScratch(client.level.dimension())) {
            SelectionTool.feedback(key);
        } else {
            client.gui.setOverlayMessage(Component.translatable(key).withColor(Panel.AQUA & 0xffffff), false);
        }
    }
}
