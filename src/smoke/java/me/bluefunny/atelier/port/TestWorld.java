package me.bluefunny.atelier.port;

import java.util.function.Consumer;

import com.mojang.blaze3d.platform.NativeImage;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.ConnectionScreen;

final class TestWorld {
    private TestWorld() {
    }

    static Block bed() {
        return Blocks.RED_BED;
    }

    static void onFrame(Runnable sample) {
        WorldRenderEvents.START
                .register(context -> sample.run());
    }

    static boolean ready(Minecraft client) {
        return client.isGameLoadFinished() && client.getOverlay() == null;
    }

    static void create(Minecraft client, String name) {
        var settings = new LevelSettings(name, GameType.CREATIVE,
                false, Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
        client.createWorldOpenFlows().createFreshLevel(name, settings, new WorldOptions(12345L, false, false),
                access -> access.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.FLAT)
                        .value().createWorldDimensions(),
                new TitleScreen());
    }

    static Screen screen(Minecraft client) {
        return client.screen;
    }

    static boolean click(Screen screen, int x, int y) {
        boolean accepted = screen.mouseClicked(x, y, 0);
        screen.mouseReleased(x, y, 0);
        return accepted;
    }

    static void type(Screen screen, String text) {
        for (char value : text.toCharArray()) {
            screen.charTyped(value, 0);
        }
        screen.keyPressed(GLFW.GLFW_KEY_BACKSPACE, 0, 0);
    }

    static void show(Minecraft client, Screen screen) {
        client.setScreen(screen);
    }

    static void settings(Minecraft client) {
        client.setScreen(new ConnectionScreen(null,
                AtelierClient.session()));
    }

    static void capture(Minecraft client, Consumer<NativeImage> result) {
        result.accept(Screenshot.takeScreenshot(client.getMainRenderTarget()));
    }

    static void resume(Minecraft client) {
        if (client.screen != null) {
            client.setScreen(null);
        }
    }
}
