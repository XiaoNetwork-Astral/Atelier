package dev.axiomatelier.client.ui;

import org.lwjgl.glfw.GLFW;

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

import dev.axiomatelier.client.Anchors;

public final class AtelierControls {
    private final AtelierScreen.Session session;
    private final Anchors anchors;
    private boolean registered;

    public AtelierControls(AtelierScreen.Session session, Anchors anchors) {
        this.session = session;
        this.anchors = anchors;
    }

    public void register() {
        if (registered) {
            return;
        }
        registered = true;
        KeyMapping open = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.axiom_atelier.open",
                GLFW.GLFW_KEY_Y, "key.categories.axiom_atelier"));
        KeyMapping select = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.axiom_atelier.select",
                GLFW.GLFW_KEY_J, "key.categories.axiom_atelier"));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (open.consumeClick()) {
                if (client.player != null && client.level != null && client.screen == null) {
                    client.setScreen(new AtelierScreen(session, anchors));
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
            anchors.clear();
            feedback(client, "message.axiom_atelier.cleared");
            return;
        }
        if (Screen.hasAltDown()) {
            if (anchors.undo()) {
                feedback(client, "message.axiom_atelier.undone");
            }
            return;
        }
        Vec3 eye = client.player.getEyePosition();
        Vec3 end = eye.add(client.player.getViewVector(1f).scale(32));
        BlockHitResult hit = client.level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.WATER, client.player));
        if (hit.getType() != HitResult.Type.BLOCK) {
            feedback(client, "message.axiom_atelier.no_target");
            return;
        }
        BlockPos point = hit.getBlockPos();
        if (Screen.hasShiftDown()) {
            if (anchors.extend(point)) {
                feedback(client, "message.axiom_atelier.extended_numbered", anchors.all().size(), point.getX(),
                        point.getY(), point.getZ());
            } else {
                feedback(client, "message.axiom_atelier.no_point");
            }
        } else {
            anchors.add(point);
            feedback(client, "message.axiom_atelier.selected_numbered", anchors.all().size(), point.getX(),
                    point.getY(), point.getZ());
        }
    }

    private static void feedback(Minecraft client, String key, Object... args) {
        client.gui.setOverlayMessage(Component.translatable(key, args), false);
    }
}
