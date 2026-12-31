package me.bluefunny.atelier;

import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.AtelierServer;
import me.bluefunny.atelier.server.WorkOrigin;

public final class Atelier implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");

    public static boolean canUse(ServerPlayer player) {
        return useDecision(player) == Decision.ALLOWED;
    }

    public static Decision useDecision(ServerPlayer player) {
        return useDecision(player, AtelierPermission.USE.decision(player));
    }

    public static Decision useDecision(ServerPlayer player, Decision atelier) {
        return atelier == Decision.DENIED
                ? atelier
                : atelier.and(WorkOrigin.axiomDecision(player, AxiomPermission.USE));
    }

    @Override
    public void onInitialize() {
        new AtelierServer().register();
        var axiom = FabricLoader.getInstance().getModContainer("axiom").orElseThrow();
        LOGGER.info("[Atelier] Atelier initialized with Axiom {}",
                axiom.getMetadata().getVersion().getFriendlyString());
    }
}
