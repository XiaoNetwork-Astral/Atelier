package me.bluefunny.atelier.client.preview;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import net.fabricmc.loader.api.FabricLoader;

import me.bluefunny.atelier.network.ProjectionRange;

/** Optional Voxy integration. Do not link its renderer into either the server or an unmodded client. */
public final class DistantView {
    private record Voxy(Field config, Method active, Field distance) {
        int blocks() throws ReflectiveOperationException {
            Object settings = config.get(null);
            if (settings == null || !Boolean.TRUE.equals(active.invoke(settings))) {
                return 0;
            }
            // RenderDistanceTracker indexes top-level cells by shifting block coordinates by nine bits.
            return Math.clamp(Math.round(distance.getFloat(settings) * 512), 0, ProjectionRange.MAX_OVERVIEW);
        }
    }

    private static Voxy voxy = connect();

    private DistantView() {
    }

    private static Voxy connect() {
        if (!FabricLoader.getInstance().isModLoaded("voxy")) {
            return null;
        }
        try {
            var type = Class.forName("me.cortex.voxy.client.config.VoxyConfig", false,
                    DistantView.class.getClassLoader());
            return new Voxy(type.getField("CONFIG"), type.getMethod("isRenderingEnabled"),
                    type.getField("sectionRenderDistance"));
        } catch (ReflectiveOperationException | LinkageError unsupported) {
            return null;
        }
    }

    public static int overview() {
        if (voxy == null) {
            return 0;
        }
        try {
            return voxy.blocks();
        } catch (ReflectiveOperationException | IllegalArgumentException | LinkageError unsupported) {
            voxy = null;
            return 0;
        }
    }
}
