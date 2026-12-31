package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.util.function.Consumer;

import com.mojang.blaze3d.platform.NativeImage;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.port.mixin.KeyboardAccess;
import me.bluefunny.atelier.port.mixin.ScrollAccess;

public final class TestWorld {
    private static int activeModifiers = -1;

    private TestWorld() {
    }

    static Block bed() {
        return Blocks.BED.red();
    }

    static void onFrame(Runnable sample) {
        LevelExtractionEvents.END_EXTRACTION
                .register(context -> sample.run());
    }

    static boolean ready(Minecraft client) {
        return client.isGameLoadFinished() && client.gui.overlay() == null;
    }

    static void create(Minecraft client, String name) {
        var settings = new LevelSettings(name, GameType.CREATIVE,
                LevelSettings.DifficultySettings.DEFAULT, true, WorldDataConfiguration.DEFAULT);
        client.createWorldOpenFlows().createFreshLevel(name, settings, new WorldOptions(12345L, false, false),
                WorldPresets::createTestWorldDimensions, new TitleScreen());
    }

    static Screen screen(Minecraft client) {
        return client.gui.screen();
    }

    static boolean click(Screen screen, int x, int y) {
        var event = new MouseButtonEvent(x, y, new MouseButtonInfo(0, 0));
        boolean accepted = screen.mouseClicked(event, false);
        screen.mouseReleased(event);
        return accepted;
    }

    static void type(Screen screen, String text) {
        for (char value : text.toCharArray()) {
            screen.charTyped(new CharacterEvent(value));
        }
        screen.keyPressed(new KeyEvent(GLFW.GLFW_KEY_BACKSPACE, 0, 0));
    }

    public static void press(Minecraft client, int key) {
        var keyboard = (KeyboardAccess) client.keyboardHandler;
        long handle = client.getWindow().handle();
        var event = new KeyEvent(key, 0, 0);
        keyboard.atelier$keyPress(handle, GLFW.GLFW_PRESS, event);
        keyboard.atelier$keyPress(handle, GLFW.GLFW_RELEASE, event);
    }

    public static void withModifiers(Minecraft client, int mods, Runnable action) {
        require(client.isSameThread(), "Smoke modifiers must be scoped to the client thread");
        int previous = activeModifiers;
        activeModifiers = mods;
        try {
            action.run();
        } finally {
            activeModifiers = previous;
        }
    }

    public static int modifiers(Minecraft client) {
        return client != null && client.isSameThread() ? activeModifiers : -1;
    }

    public static void scroll(Minecraft client, double amount) {
        ((ScrollAccess) client.mouseHandler).atelier$onScroll(client.getWindow().handle(), 0, amount);
    }

    static void show(Minecraft client, Screen screen) {
        client.gui.setScreen(screen);
    }

    static void settings(Minecraft client) {
        client.gui.setScreen(new ConnectionScreen(null,
                AtelierClient.session()));
    }

    public static void capture(Minecraft client, Consumer<NativeImage> result) {
        Screenshot.takeScreenshot(client.gameRenderer.mainRenderTarget(), result);
    }

    static void resume(Minecraft client) {
        if (client.gui.screen() != null) {
            client.gui.setScreen(null);
        }
    }
}
