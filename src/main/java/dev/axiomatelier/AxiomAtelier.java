package dev.axiomatelier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;

import dev.axiomatelier.server.AtelierServer;

public final class AxiomAtelier implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Axiom Atelier");

    @Override
    public void onInitialize() {
        new AtelierServer().register();
        var axiom = FabricLoader.getInstance().getModContainer("axiom").orElseThrow();
        LOGGER.info("Axiom Atelier initialized with Axiom {}", axiom.getMetadata().getVersion().getFriendlyString());
    }
}
