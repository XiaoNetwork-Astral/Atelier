package me.bluefunny.atelier.port;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import com.mojang.blaze3d.platform.NativeImage;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.flat.FlatLayerInfo;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.test.mixin.ScrollAccess;

public final class TestWorld {
    private static Minecraft modifierClient;
    private static int modifierMask;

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
                access -> {
                    // Match the test worlds on the newer clients: feet at Y=4, not four blocks above the void.
                    var biome = access.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
                    var flat = new FlatLevelGeneratorSettings(Optional.of(HolderSet.direct(List.of())), biome,
                            List.of());
                    flat.getLayersInfo().add(new FlatLayerInfo(1, Blocks.BEDROCK));
                    flat.getLayersInfo().add(new FlatLayerInfo(64, Blocks.STONE));
                    flat.getLayersInfo().add(new FlatLayerInfo(2, Blocks.DIRT));
                    flat.getLayersInfo().add(new FlatLayerInfo(1, Blocks.GRASS_BLOCK));
                    flat.updateLayers();
                    return access.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.FLAT)
                            .value().createWorldDimensions()
                            .replaceOverworldGenerator(access, new FlatLevelSource(flat));
                }, new TitleScreen());
    }

    static void disconnect(Minecraft client) {
        client.level.disconnect();
        client.disconnect(new GenericMessageScreen(Component.translatable("menu.savingLevel")));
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

    public static void withModifiers(Minecraft client, int mods, Runnable action) {
        var previousClient = modifierClient;
        int previousMask = modifierMask;
        modifierClient = client;
        modifierMask = mods;
        try {
            action.run();
        } finally {
            modifierMask = previousMask;
            modifierClient = previousClient;
        }
    }

    /** Returns the scoped GLFW mask, or -1 to use real input. */
    public static int modifiers(Minecraft client) {
        return modifierClient == client && modifierClient != null ? modifierMask : -1;
    }

    public static void scroll(Minecraft client, double amount) {
        ((ScrollAccess) client.mouseHandler).atelier$onScroll(client.getWindow().getWindow(), 0, amount);
    }

    public static void capture(Minecraft client, Consumer<NativeImage> result) {
        result.accept(Screenshot.takeScreenshot(client.getMainRenderTarget()));
    }

    static void resume(Minecraft client) {
        if (client.screen != null) {
            client.setScreen(null);
        }
    }
}
