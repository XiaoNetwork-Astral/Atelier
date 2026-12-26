package me.bluefunny.atelier.client.axiom;

import java.io.ByteArrayOutputStream;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.moulberry.axiom.annotations.ImageAnnotationAllowedHosts;
import com.moulberry.axiom.annotations.data.AnnotationData;
import com.moulberry.axiom.annotations.data.BoxOutlineAnnotationData;
import com.moulberry.axiom.annotations.data.ImageAnnotationData;
import com.moulberry.axiom.annotations.data.LineAnnotationData;
import com.moulberry.axiom.annotations.data.LinesOutlineAnnotationData;
import com.moulberry.axiom.annotations.data.TextAnnotationData;
import com.moulberry.axiom.render.annotations.Annotations;
import com.moulberry.axiom.tools.annotation.AnnotationByteOffset;

import org.joml.Quaternionf;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.mixin.AnnotationInvoker;
import me.bluefunny.atelier.client.preview.PreviewFrame;
import me.bluefunny.atelier.protocol.Values;

/** Client-only annotations use private ids. Never push to the shared annotation history. */
public final class EditorOverlays {
    private record Note(AnnotationData data, BlockBox bounds, long until) {
    }

    private final Map<UUID, Note> notes = new LinkedHashMap<>();
    private final Set<UUID> shown = new HashSet<>();
    private final Predicate<String> supplied;
    private ClientLevel level;
    private RebuildPlayback replay;

    public EditorOverlays(Predicate<String> supplied) {
        this.supplied = supplied;
    }

    public void tick(Anchors anchors, boolean active) {
        if (level == null) {
            return;
        }
        var mc = Minecraft.getInstance();
        if (level != mc.level) {
            clear();
            return;
        }

        long now = System.nanoTime();
        notes.entrySet().removeIf(item -> {
            var id = item.getKey();
            var note = item.getValue();
            boolean expired = now >= note.until || anchors.hidden(note.bounds);
            if (expired || !active || mc.gui.hud.isHidden()) {
                hide(id);
            } else if (shown.add(id)) {
                Annotations.add(id, note.data);
            }

            return expired;
        });
        if (replay != null && (replay.finished(now) || anchors.hidden(replay.bounds()))) {
            replay = null;
        }
    }

    public void render(PreviewFrame ctx, long now) {
        if (replay != null && level == Minecraft.getInstance().level) {
            replay.draw(ctx, now);
        }
    }

    private void hide(UUID id) {
        if (shown.remove(id) && Annotations.getData(id) == notes.get(id).data) {
            Annotations.remove(id);
        }
    }

    private void clearNotes() {
        notes.keySet().forEach(this::hide);
        notes.clear();
    }

    public void clear() {
        clearNotes();
        replay = null;
        level = null;
    }

    JsonObject show(Canvas canvas, AxiomTool tool, JsonObject cfg) {
        var world = Minecraft.getInstance().level;
        if (world != level) {
            clear();
            level = world;
        }

        var response = new JsonObject();
        response.addProperty("local", true);
        if (tool == AxiomTool.REBUILD) {
            replay = new RebuildPlayback(canvas, cfg);
            response.addProperty("blocks", replay.count());
            response.addProperty("duration", replay.duration());
            return response;
        }

        String mode = Canvas.choice(cfg, "mode", cfg.has("text") ? "text" : "draw", "draw", "freehand", "lines", "box",
                "text", "image", "erase", "clear");
        if (mode.equals("clear")) {
            response.addProperty("cleared", notes.size());
            clearNotes();
            return response;
        }

        if (mode.equals("erase")) {
            var id = UUID.fromString(Values.required(cfg, "id"));
            hide(id);
            response.addProperty("removed", notes.remove(id) != null);
            return response;
        }

        if (notes.size() >= 32) {
            throw new IllegalStateException("Erase a session annotation before creating another");
        }
        var path = canvas.path(cfg);
        var p = path.getFirst();
        var last = path.getLast();
        int rgb = Values.integer(cfg, "color", 0x79deff, 0, 0xffffff);
        int color = 0xff000000 | rgb;
        float width = (float) Canvas.number(cfg, "width", 1, .01, 32);
        int billboard = Values.integer(cfg, "billboard", 1, 0, 2);
        var at = Vec3.atCenterOf(p).toVector3f();
        var direction = Canvas.direction(cfg);
        int duration = Values.integer(cfg, "duration", 60, 1, 600);
        var text = Values.text(cfg, "text", "");
        if (text.length() > 160 || text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Use a short plain text annotation");
        }
        if (path.size() < 2 && !Set.of("image", "text", "box").contains(mode)) {
            throw new IllegalArgumentException("Supply at least two points");
        }

        AnnotationData note = switch (mode) {
            case "box" -> {
                if (path.size() > 2) {
                    throw new IllegalArgumentException("Box expects opposite corners");
                }

                var box = new BlockBox(p, last);
                var lo = box.min();
                var hi = box.max();
                yield new BoxOutlineAnnotationData(lo.getX(), lo.getY(), lo.getZ(), hi.getX(), hi.getY(), hi.getZ(),
                        color);
            }

            case "text" -> {
                if (text.isBlank()) {
                    throw new IllegalArgumentException("Provide text");
                }
                yield new TextAnnotationData(text, at, new Quaternionf(), direction, 0,
                        (float) Canvas.number(cfg, "scale", 1, .05, 8), billboard, color,
                        Values.flag(cfg, "shadow", true));
            }

            case "image" -> {
                String url = Values.required(cfg, "url");
                if (url.length() > 2048 || !url.startsWith("https://") || !supplied.test(url)
                        || ImageAnnotationAllowedHosts
                                .isAllowed(url) != ImageAnnotationAllowedHosts.AllowState.ALLOWED) {
                    throw new IllegalArgumentException(
                            "Use only an Axiom-allowed HTTPS URL given verbatim in the player's latest message");
                }

                yield new ImageAnnotationData(url, at, new Quaternionf(), direction, 0, width,
                        (float) Canvas.number(cfg, "opacity", 1, 0, 1), billboard);
            }
            case "lines", "freehand" -> {
                int steps = 0;
                for (int i = 1; i < path.size(); i++) {
                    steps += path.get(i - 1).distManhattan(path.get(i));
                }

                if (steps > 8192) {
                    throw new IllegalArgumentException("Shorten the outline");
                }
                yield new LinesOutlineAnnotationData(path.stream().mapToLong(BlockPos::asLong).toArray(), color);
            }

            default -> draw(path, width, color);
        };
        UUID id = UUID.randomUUID();
        notes.put(id, new Note(note, canvas.area, System.nanoTime() + duration * 1_000_000_000L));
        response.addProperty("id", id.toString());
        response.addProperty("duration", duration);
        response.addProperty("mode", mode);
        return response;
    }

    private static LineAnnotationData draw(List<BlockPos> path, float width, int color) {
        var start = AnnotationInvoker.atelier$quantize(Vec3.atCenterOf(path.getFirst()));
        var prev = start;
        var bytes = new ByteArrayOutputStream();
        for (int k = 1; k < path.size(); k++) {
            var next = AnnotationInvoker.atelier$quantize(Vec3.atCenterOf(path.get(k)));
            var delta = next.subtract(prev);
            int count = (Math.max(Math.abs(delta.getX()), Math.max(Math.abs(delta.getY()), Math.abs(delta.getZ()))) + 3)
                    / 4;
            int x = 0;
            int y = 0;
            int z = 0;
            for (int i = 1; i <= count; i++) {
                int nx = (int) Math.round(delta.getX() * (double) i / count);
                int ny = (int) Math.round(delta.getY() * (double) i / count);
                int nz = (int) Math.round(delta.getZ() * (double) i / count);
                int dx = nx - x;
                int dy = ny - y;
                int dz = nz - z;
                if (dx != 0 || dy != 0) {
                    bytes.write(AnnotationByteOffset.offsetToId(dx, dy, 0, Direction.Axis.Z));
                }

                if (dz != 0) {
                    bytes.write(AnnotationByteOffset.offsetToId(0, 0, dz, Direction.Axis.X));
                }
                if (bytes.size() > 16384) {
                    throw new IllegalArgumentException("Shorten the line");
                }

                x = nx;
                y = ny;
                z = nz;
            }
            prev = next;
        }

        if (bytes.size() == 0) {
            throw new IllegalArgumentException("A line needs two different points");
        }
        return new LineAnnotationData(start, bytes.toByteArray(), width, color);
    }
}
