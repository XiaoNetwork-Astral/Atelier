package me.bluefunny.atelier.client.ui;

import java.util.List;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.AxiomClient;
import com.moulberry.axiom.ClientEvents;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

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
    private ManagementPage scratchChatFrom;

    public void register(PreviewRenderer previews) {
        if (registered) {
            return;
        }
        registered = true;
        // Minecraft persists custom bindings in options.txt under this original key.
        KeyMapping open = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.axiom_atelier.open",
                InputConstants.KEY_Y, CATEGORY));
        KeyMapping details = KeyMappingHelper
                .registerKeyMapping(new KeyMapping("key.atelier.details", InputConstants.KEY_K, CATEGORY));
        KeyMapping focus = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.atelier.focus",
                InputConstants.KEY_U, CATEGORY));
        KeyMapping manager = key("manage", InputConstants.KEY_I);
        KeyMapping regions = key("regions", InputConstants.KEY_B);
        KeyMapping cards = key("cards", InputConstants.KEY_H);
        KeyMapping show = key("projection", InputConstants.KEY_O);
        KeyMapping up = key("layer_up", InputConstants.KEY_PAGEUP);
        KeyMapping down = key("layer_down", InputConstants.KEY_PAGEDOWN);
        KeyMapping all = key("layer_all", InputConstants.KEY_HOME);
        session.workspace().register();
        Workspace.hud(VanillaHudElements.SUBTITLES,
                Identifier.fromNamespaceAndPath("atelier", "scratch_keys"),
                (graphics, tick) -> {
                    var client = Minecraft.getInstance();
                    if (client.gui.screen() == null && client.level != null
                            && ScratchSpace.isScratch(client.level.dimension())) {
                        SelectionTool.scratchHints(graphics, manager, open, focus);
                    }
                });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> {
            dispatcher.register(ClientCommands.literal("atelierintro").executes(context -> {
                replayIntro = true;
                return 1;
            }));
            dispatcher.register(ClientCommands.literal("atelierconfig").executes(context -> {
                openConfig = true;
                return 1;
            }));
        });

        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof ManagementPage list && client.level != null
                    && ScratchSpace.isScratch(client.level.dimension())) {
                ScreenKeyboardEvents.allowKeyPress(list).register((view, event) -> {
                    if (client.gui.screen() != view || client.gui.hud.isHidden()
                            || !focus.matches(event)
                            || list.guiding() || list.menuOpen()
                            || list.getFocused() instanceof EditBox field && field.canConsumeInput()) {
                        return true;
                    }

                    // Switch after the key's character event so it cannot reach the chat draft.
                    scratchChatFrom = list;
                    return false;
                });
            }
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            SelectionTool.updateInput(client);
            var chatFrom = scratchChatFrom;
            scratchChatFrom = null;
            if (client.gui.hud.isHidden()) {
                if (anchors.dragging()) {
                    stopDrag(client, anchors, true);
                }

                openConfig = replayIntro = false;
                for (var binding : List.of(manager, open, focus, details, regions, cards, show, up, down,
                        all)) {
                    while (binding.consumeClick()) {
                    }
                }

                if (client.gui.screen() instanceof Window window) {
                    window.hideForHud();
                }
                return;
            }
            if (client.level == null || client.player == null) {
                openConfig = replayIntro = false;
            } else if (openConfig) {
                openConfig = false;
                session.workspace().open(client, ConnectionScreen.class,
                        () -> new ConnectionScreen(client.gui.screen(), session));
            } else if (replayIntro && client.gui.screen() == null) {
                replayIntro = false;
                session.workspace().resetTips();
                session.workspace().open(client, GuideScreen.class, () -> new GuideScreen(session));
            }

            if (client.player != null && client.level != null && ScratchSpace.isScratch(client.level.dimension())) {
                while (manager.consumeClick()) {
                    if (client.gui.screen() == null) {
                        var back = new JsonObject();
                        back.addProperty("op", "back");
                        AtelierClient.scratch(back);
                    }
                }

                while (open.consumeClick()) {
                    if (client.gui.screen() == null) {
                        session.workspace().open(client, ScratchScreen.class, () -> new ScratchScreen(null));
                    }
                }

                if (chatFrom != null && client.gui.screen() == chatFrom) {
                    session.workspace().openChat(session, false);
                }
                while (focus.consumeClick()) {
                    if (client.gui.screen() == null) {
                        session.workspace().openChat(session, false);
                    }
                }
                while (details.consumeClick()) {
                    if (client.gui.screen() == null) {
                        // A spectator ray points at the display copy, not at an original-world selection.
                        manage(client, anchors);
                    }
                }
            }

            while (manager.consumeClick()) {
                if (client.gui.screen() == null && client.player != null && client.level != null) {
                    manage(client, anchors);
                }
            }

            if (client.level != null && client.player != null && client.gui.screen() == null
                    && client.gui.overlay() == null
                    && !session.workspace().hasPassive() && !session.workspace().flag("intro")
                    && AxiomClient.serverConfig != null && ClientEvents.allowedOnServer
                    && ClientEvents.serverSupportsAxiom
                    && Axiom.configuration.internal.shownIntroduction) {
                session.workspace().open(client, GuideScreen.class, () -> new GuideScreen(session));
            }

            while (regions.consumeClick()) {
                session.workspace().set("hideRegions", session.workspace().showRegions());
            }
            while (cards.consumeClick()) {
                session.workspace().set("hideCards", session.workspace().showCards());
            }

            while (show.consumeClick()) {
                var design = session.conversations().active().design();
                design.projectionVisible(!design.projectionVisible());
            }
            while (up.consumeClick()) {
                previews.layer(1);
            }

            while (down.consumeClick()) {
                previews.layer(-1);
            }
            while (all.consumeClick()) {
                previews.layer(0);
            }

            while (focus.consumeClick()) {
                if (client.gui.screen() == null && client.level != null && client.player != null) {
                    var window = session.workspace().focus();
                    if (window != null) {
                        window.raise();
                    }
                }
            }

            while (details.consumeClick()) {
                var pointed = SelectionTool.pointed(client);
                if (pointed != null) {
                    SelectionDetails.openLocal(session.workspace().windows(client), anchors, pointed.id(), null);
                }
            }

            while (open.consumeClick()) {
                if (client.player != null && client.level != null && client.gui.screen() == null) {
                    session.workspace().openChat(session, false);
                }
            }

            updateDrag(client);
        });
    }

    private void updateDrag(Minecraft client) {
        if (!anchors.dragging()) {
            return;
        }
        if (!SelectionTool.active(client)) {
            stopDrag(client, anchors, true);
        } else if (!client.options.keyAttack.isDown()) {
            stopDrag(client, anchors, false);
        } else {
            var point = SelectionTool.target(client);
            if (point != null) {
                anchors.drag(point);
            }
        }
    }

    private static void stopDrag(Minecraft client, Anchors anchors, boolean cancel) {
        if (cancel) {
            anchors.cancelDrag();
        } else {
            anchors.finishDrag();
        }
        SelectionTool.updateInput(client);
    }

    private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath("atelier", "atelier"));

    private static KeyMapping key(String name, int key) {
        return KeyMappingHelper
                .registerKeyMapping(new KeyMapping("key.atelier." + name, key, CATEGORY));
    }

    static void manage(Minecraft client, Anchors anchors) {
        AtelierClient.session().workspace().open(client, SelectionScreen.class,
                () -> new SelectionScreen(null, anchors, null));
    }

    static void corner(boolean second) {
        var client = Minecraft.getInstance();
        if (!SelectionTool.active(client)) {
            return;
        }

        var anchors = AtelierClient.session().anchors();
        boolean attack = client.options.keyAttack.isDown();
        SelectionTool.feedback(null);
        if (anchors.dragging()) {
            if (!second) {
                return;
            }
            stopDrag(client, anchors, attack);
            if (attack) {
                return;
            }
        }
        if (!second && attack && SelectionTool.grab(client)) {
            return;
        }

        boolean air = client.hasAltDown();
        var point = SelectionTool.aim(client, air);
        if (point == null) {
            return;
        }
        if (!Anchors.selectable(point)) {
            SelectionTool.feedback("atelier.hint.out_of_bounds");
            return;
        }
        if (second) {
            if (!anchors.extend(point)) {
                SelectionTool.feedback(anchors.extendablePoint() == null
                        ? "message.atelier.no_point"
                        : "atelier.hint.selection_blocked");
            }
        } else if (attack) {
            if (!anchors.begin(point)) {
                SelectionTool.feedback("atelier.hint.selection_blocked");
            } else if (air) {
                anchors.holdAir();
            }
        } else if (!anchors.add(point)) {
            SelectionTool.feedback("atelier.hint.selection_blocked");
        }
    }
}
