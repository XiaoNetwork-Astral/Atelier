package me.bluefunny.atelier.client.axiom;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.moulberry.axiom.annotations.ImageAnnotationAllowedHosts;
import com.moulberry.axiom.annotations.data.AnnotationData;
import com.moulberry.axiom.render.annotations.Annotations;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.axiom.AnnotationSpec;
import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.protocol.Values;

/** Displays the current world's shared annotations without adding them to native history. */
public final class SharedOverlays {
    private static final class Note {
        final BlockBox bounds;
        final List<BlockPos> points;
        final JsonObject config;
        final String mode;
        final String url;
        long revision;
        AnnotationData data;

        Note(long revision, AnnotationSpec spec) {
            this.revision = revision;
            bounds = spec.bounds();
            points = spec.points();
            config = spec.config();
            mode = spec.mode();
            url = mode.equals("image") ? Values.required(config, "url") : null;
        }
    }

    private final Map<UUID, Note> notes = new HashMap<>();
    private final Predicate<String> supplied;

    public SharedOverlays(Predicate<String> supplied) {
        this.supplied = supplied;
    }

    public static void requireImage(String url, Predicate<String> supplied) {
        if (!imageAllowed(url, supplied)) {
            throw new IllegalArgumentException(
                    "Use only an Axiom-allowed HTTPS URL given verbatim in the player's latest message");
        }
    }

    private static boolean imageAllowed(String url, Predicate<String> supplied) {
        return url.length() <= 2048 && url.startsWith("https://") && supplied.test(url)
                && ImageAnnotationAllowedHosts.isAllowed(url) == ImageAnnotationAllowedHosts.AllowState.ALLOWED;
    }

    public void update(JsonObject change) {
        boolean replace = change.get("replace").getAsBoolean();
        var retained = replace ? new HashSet<UUID>() : null;
        if (!replace) {
            for (var removed : change.getAsJsonArray("removed")) {
                var id = UUID.fromString(removed.getAsString());
                var note = notes.remove(id);
                if (note != null) {
                    hide(id, note);
                }
            }
        }
        for (var item : change.getAsJsonArray("entries")) {
            var entry = item.getAsJsonObject();
            var id = Values.id(entry, "id");
            if (retained != null) {
                retained.add(id);
            }
            var prior = notes.get(id);
            long revision = entry.get("revision").getAsLong();
            if (prior != null && prior.revision == revision) {
                continue;
            }
            var config = entry.getAsJsonObject("config");
            if (prior != null && prior.config.equals(config)) {
                prior.revision = revision;
                continue;
            }
            var note = new Note(revision, AnnotationSpec.parse(config));
            if (prior != null) {
                hide(id, prior);
            }
            notes.put(id, note);
        }
        if (retained != null) {
            notes.entrySet().removeIf(item -> {
                if (retained.contains(item.getKey())) {
                    return false;
                }
                hide(item.getKey(), item.getValue());
                return true;
            });
        }
    }

    public void tick(Anchors anchors, boolean active) {
        boolean display = active && !Minecraft.getInstance().gui.hud.isHidden();
        for (var item : notes.entrySet()) {
            var id = item.getKey();
            var note = item.getValue();
            var current = Annotations.getData(id);
            if (current != null && current != note.data) {
                continue;
            }
            if (!display || anchors.hidden(note.bounds) || note.url != null && !imageAllowed(note.url, supplied)) {
                if (current != null) {
                    Annotations.remove(id);
                }
            } else if (current == null) {
                // Never create an image renderer before the current player authorizes its URL.
                if (note.data == null) {
                    note.data = EditorOverlays.renderAnnotation(note.mode, note.points, note.config, note.url);
                }
                Annotations.add(id, note.data);
            }
        }
    }

    private static void hide(UUID id, Note note) {
        if (note.data != null && Annotations.getData(id) == note.data) {
            Annotations.remove(id);
        }
    }

    public void clear() {
        notes.forEach(SharedOverlays::hide);
        notes.clear();
    }
}
