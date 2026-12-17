package me.bluefunny.atelier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;

import me.bluefunny.atelier.server.AtelierServer;

public final class Atelier implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");

    @Override
    public void onInitialize() {
        new AtelierServer().register();
        var axiom = FabricLoader.getInstance().getModContainer("axiom").orElseThrow();
        LOGGER.info("Atelier initialized with Axiom {}", axiom.getMetadata().getVersion().getFriendlyString());
    }
}
