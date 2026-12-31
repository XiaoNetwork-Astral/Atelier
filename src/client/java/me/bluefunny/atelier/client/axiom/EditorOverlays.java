package me.bluefunny.atelier.client.axiom;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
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
import me.bluefunny.atelier.protocol.Values;

/** Client-only annotations use private ids. Never push to the shared annotation history. */
public final class EditorOverlays {
    private static final class Note {
        final AnnotationData data;
        final BlockBox bounds;
        final JsonObject config;
        long remaining;
        long sampled;
        boolean installed;

        Note(AnnotationData data, BlockBox bounds, JsonObject config, long remaining, long now) {
            this.data = data;
            this.bounds = bounds;
            this.config = config;
            this.remaining = remaining;
            this.sampled = now;
        }

        boolean owns(AnnotationData current) {
            installed &= current == data;
            return installed;
        }

        boolean expired(long now) {
            // Registration starts or resumes the display interval at the current sample.
            if (installed) {
                remaining -= now - sampled;
            }
            sampled = now;
            return remaining <= 0;
        }
    }

    private final Map<UUID, Note> notes = new LinkedHashMap<>();
    private final Predicate<String> supplied;
    private final LongSupplier clock;
    private ClientLevel level;
    private Anchors visibility;
    private RebuildPlayback replay;
    final TaskSymmetry symmetry = new TaskSymmetry();
    private long symmetryRevision;

    long symmetryRevision() {
        return symmetryRevision;
    }

    public void clearSymmetry() {
        symmetry.clear();
        symmetryRevision++;
    }

    public EditorOverlays(Predicate<String> supplied) {
        this(supplied, System::nanoTime);
    }

    EditorOverlays(Predicate<String> supplied, LongSupplier clock) {
        this.supplied = supplied;
        this.clock = clock;
    }

    public void tick(Anchors anchors, boolean active) {
        visibility = anchors;
        if (level == null) {
            return;
        }
        var mc = Minecraft.getInstance();
        if (level != mc.level) {
            clear();
            return;
        }

        long now = clock.getAsLong();
        boolean display = active && !mc.options.hideGui;
        notes.entrySet().removeIf(item -> {
            var id = item.getKey();
            var note = item.getValue();
            var current = Annotations.getData(id);
            boolean installed = note.owns(current);
            boolean remove = unavailable(note, now);
            if (installed && (remove || !display)) {
                Annotations.remove(id);
                note.installed = false;
            } else if (!remove && display && current == null) {
                Annotations.add(id, note.data);
                note.installed = true;
            }
            return remove;
        });
        if (replay != null && (replay.finished(now) || anchors.hidden(replay.bounds()))) {
            replay = null;
        }
    }

    public boolean replaying() {
        return replay != null && level == Minecraft.getInstance().level;
    }

    public void render(Vec3 eye, PoseStack poses, VertexConsumer lines, long now) {
        if (replaying()) {
            replay.draw(eye, poses, lines, now);
        }
    }

    private boolean unavailable(Note note, long now) {
        return note.expired(now) || visibility != null && visibility.hidden(note.bounds);
    }

    private boolean reap(UUID id, Note note, long now) {
        boolean installed = note.owns(Annotations.getData(id));
        if (!unavailable(note, now)) {
            return false;
        }
        if (installed) {
            Annotations.remove(id);
        }
        return true;
    }

    private void hide(UUID id, Note note) {
        if (note.installed && Annotations.getData(id) == note.data) {
            Annotations.remove(id);
        }
    }

    private void clearNotes() {
        notes.forEach(this::hide);
        notes.clear();
    }

    public void clear() {
        clearSymmetry();
        clearNotes();
        replay = null;
        level = null;
        visibility = null;
    }

    JsonObject show(Canvas canvas, AxiomTool tool, JsonObject cfg) {
        var world = Minecraft.getInstance().level;
        if (world != level) {
            var current = level == null ? visibility : null;
            clear();
            level = world;
            visibility = current;
        }

        if (tool == AxiomTool.TASK_SYMMETRY) {
            var result = symmetry.configure(cfg);
            if (!Values.required(cfg, "mode").equals("get")) {
                symmetryRevision++;
            }
            result.addProperty("local", true);
            return result;
        }
        var response = new JsonObject();
        response.addProperty("local", true);
        if (tool == AxiomTool.REBUILD) {
            if (Canvas.choice(cfg, "mode", "play", "cancel").equals("cancel")) {
                response.addProperty("cancelled", replay != null && !replay.finished(clock.getAsLong()));
                replay = null;
            } else {
                replay = new RebuildPlayback(canvas, cfg, clock);
                response.addProperty("blocks", replay.count());
                response.addProperty("duration", replay.duration());
                response.addProperty("seed", cfg.has("seed") ? cfg.get("seed").getAsInt() : 0);
            }
            return response;
        }

        String mode = Canvas.choice(cfg, "mode", cfg.has("text") ? "text" : "draw", "draw", "freehand", "lines", "box",
                "text", "image", "edit", "get", "erase", "clear");
        if (mode.equals("clear")) {
            validateAnnotationFields(cfg, mode, false);
            response.addProperty("cleared", notes.size());
            clearNotes();
            return response;
        }

        if (mode.equals("erase")) {
            validateAnnotationFields(cfg, mode, false);
            var id = Values.id(cfg, "id");
            var note = notes.remove(id);
            if (note != null) {
                hide(id, note);
            }
            response.addProperty("removed", note != null);
            return response;
        }

        long now = clock.getAsLong();
        boolean editing = mode.equals("edit");
        Note prior = null;
        UUID id;
        JsonObject spec;
        if (editing || mode.equals("get")) {
            id = Values.id(cfg, "id");
            prior = notes.get(id);
            if (prior != null && reap(id, prior, now)) {
                notes.remove(id);
                prior = null;
            }
            if (prior == null) {
                throw new IllegalArgumentException("No live annotation with that id in this task");
            }
            canvas.inside(prior.bounds);
            String originalMode = Values.required(prior.config, "mode");
            validateAnnotationFields(cfg, editing ? originalMode : mode, editing);
            spec = prior.config.deepCopy();
            mode = originalMode;
            if (!editing) {
                response.addProperty("id", id.toString());
                response.addProperty("mode", mode);
                response.add("config", spec);
                return response;
            }
            for (var entry : cfg.entrySet()) {
                if (!entry.getKey().equals("id") && !entry.getKey().equals("mode")) {
                    spec.add(entry.getKey(), entry.getValue().deepCopy());
                }
            }
        } else {
            if (cfg.has("id")) {
                throw new IllegalArgumentException("Use mode=edit to change an existing annotation");
            }
            validateAnnotationFields(cfg, mode, false);
            if (notes.size() >= 32) {
                notes.entrySet().removeIf(item -> reap(item.getKey(), item.getValue(), now));
                if (notes.size() >= 32) {
                    throw new IllegalStateException("Erase a session annotation before creating another");
                }
            }
            id = UUID.randomUUID();
            spec = cfg.deepCopy();
            spec.addProperty("mode", mode);
        }

        if (!spec.has("points") || !spec.get("points").isJsonArray()) {
            throw new IllegalArgumentException("Provide annotation points");
        }
        var path = canvas.path(spec);
        int duration = Values.integer(spec, "duration", 60, 1, 600);
        String imageUrl = mode.equals("image") ? Values.required(spec, "url") : null;
        if (imageUrl != null) {
            SharedOverlays.requireImage(imageUrl, supplied);
        }
        var note = renderAnnotation(mode, path, spec, imageUrl);
        var bounds = bounds(path);
        if (prior != null) {
            // Replace only after the entire new annotation passes validation.
            hide(id, prior);
        }
        notes.put(id, new Note(note, bounds, spec, duration * 1_000_000_000L, now));
        response.addProperty("id", id.toString());
        response.addProperty("duration", duration);
        response.addProperty("mode", mode);
        return response;
    }

    static AnnotationData renderAnnotation(String mode, List<BlockPos> path, JsonObject spec, String allowedImageUrl) {
        boolean anchored = mode.equals("text") || mode.equals("image");
        if (anchored && path.size() != 1) {
            throw new IllegalArgumentException("Annotation mode=" + mode + " expects one point");
        }
        if (!anchored && !mode.equals("box") && path.size() < 2) {
            throw new IllegalArgumentException("Supply at least two points");
        }
        var p = path.getFirst();
        var last = path.getLast();
        int rgb = Values.integer(spec, "color", 0x79deff, 0, 0xffffff);
        int color = 0xff000000 | rgb;
        float width = (float) Canvas.number(spec, "width", 1, .01, 32);
        int billboard = Values.integer(spec, "billboard", 1, 0, 2);
        var at = p.getCenter().toVector3f();
        var direction = Canvas.direction(spec);
        var text = Values.text(spec, "text", "");
        if (text.length() > 160 || text.chars().anyMatch(ch -> ch != '\n' && Character.isISOControl(ch))) {
            throw new IllegalArgumentException("Use a short plain text annotation");
        }

        return switch (mode) {
            case "box" -> {
                if (path.size() > 2) {
                    throw new IllegalArgumentException("Box expects opposite corners");
                }

                var box = BlockBox.of(p, last);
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
                        (float) Canvas.number(spec, "scale", 1, .05, 8), billboard, color,
                        Values.flag(spec, "shadow", true));
            }

            case "image" -> new ImageAnnotationData(allowedImageUrl, at, new Quaternionf(), direction, 0, width,
                    (float) Canvas.number(spec, "opacity", 1, 0, 1), billboard);
            case "lines", "freehand" -> new LinesOutlineAnnotationData(outline(path), color);
            default -> draw(path, width, color);
        };
    }

    private static void validateAnnotationFields(JsonObject cfg, String mode, boolean editing) {
        boolean metadata = mode.equals("clear") || mode.equals("get") || mode.equals("erase");
        for (String field : cfg.keySet()) {
            boolean allowed = switch (field) {
                case "mode" -> true;
                case "id" -> editing || mode.equals("get") || mode.equals("erase");
                case "points", "duration" -> !metadata;
                case "color" -> !metadata && !mode.equals("image");
                case "width" -> mode.equals("draw") || mode.equals("image");
                case "direction", "billboard" -> mode.equals("text") || mode.equals("image");
                case "text", "scale", "shadow" -> mode.equals("text");
                case "url", "opacity" -> mode.equals("image");
                default -> false;
            };
            if (!allowed) {
                throw new IllegalArgumentException("Unsupported annotation field '" + field + "' for mode=" + mode);
            }
        }
    }

    private static BlockBox bounds(List<BlockPos> path) {
        var first = path.getFirst();
        int x0 = first.getX(), x1 = x0;
        int y0 = first.getY(), y1 = y0;
        int z0 = first.getZ(), z1 = z0;
        for (var p : path) {
            x0 = Math.min(x0, p.getX());
            y0 = Math.min(y0, p.getY());
            z0 = Math.min(z0, p.getZ());
            x1 = Math.max(x1, p.getX());
            y1 = Math.max(y1, p.getY());
            z1 = Math.max(z1, p.getZ());
        }
        return BlockBox.of(new BlockPos(x0, y0, z0), new BlockPos(x1, y1, z1));
    }

    static long[] outline(List<BlockPos> path) {
        int size = 1;
        for (int i = 1; i < path.size(); i++) {
            size += path.get(i - 1).distManhattan(path.get(i));
            if (size > 8193) {
                throw new IllegalArgumentException("Shorten the outline");
            }
        }
        if (size == 1) {
            throw new IllegalArgumentException("An outline needs two different points");
        }

        // Trace block centers and emit a face-connected run, not a stroke between sparse sample points.
        var cells = new long[size];
        var from = path.getFirst();
        cells[0] = from.asLong();
        int next = 1;
        for (int i = 1; i < path.size(); i++) {
            var to = path.get(i);
            int x = from.getX(), y = from.getY(), z = from.getZ();
            int dx = to.getX() - x, dy = to.getY() - y, dz = to.getZ() - z;
            int sx = Integer.signum(dx), sy = Integer.signum(dy), sz = Integer.signum(dz);
            dx = Math.abs(dx);
            dy = Math.abs(dy);
            dz = Math.abs(dz);
            int ix = 0, iy = 0, iz = 0;
            while (ix < dx || iy < dy || iz < dz) {
                if (crossesFirst(ix, dx, iy, dy) && crossesFirst(ix, dx, iz, dz)) {
                    x += sx;
                    ix++;
                } else if (crossesFirst(iy, dy, iz, dz)) {
                    y += sy;
                    iy++;
                } else {
                    z += sz;
                    iz++;
                }
                cells[next++] = BlockPos.asLong(x, y, z);
            }
            from = to;
        }
        return cells;
    }

    private static boolean crossesFirst(int crossed, int span, int otherCrossed, int otherSpan) {
        return crossed < span && (otherCrossed == otherSpan
                || (2 * crossed + 1) * otherSpan <= (2 * otherCrossed + 1) * span);
    }

    private static LineAnnotationData draw(List<BlockPos> path, float width, int color) {
        var start = AnnotationInvoker.atelier$quantize(path.getFirst().getCenter());
        var prev = start;
        var bytes = new ByteArrayOutputStream();
        for (int k = 1; k < path.size(); k++) {
            var next = AnnotationInvoker.atelier$quantize(path.get(k).getCenter());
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
