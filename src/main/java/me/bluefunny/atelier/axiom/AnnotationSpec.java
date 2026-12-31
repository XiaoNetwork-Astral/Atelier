package me.bluefunny.atelier.axiom;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import me.bluefunny.atelier.protocol.Values;

/** An immutable shared annotation in absolute block coordinates. */
public final class AnnotationSpec {
    private static final int MAX_POINTS = 64;
    private static final int MAX_OUTLINE_DISTANCE = 8192;
    // Keep interpolated drawing strokes comfortably below the renderer's encoded offset budget.
    private static final int MAX_DRAW_DISTANCE = 1024;
    // The shared coordinates must preserve half-block centers in floats and fit packed block positions.
    private static final int HORIZONTAL_LIMIT = 1 << 23;
    private static final int VERTICAL_LIMIT = 1 << 11;

    private final String mode;
    private final List<BlockPos> points;
    private final BlockBox bounds;
    private final JsonObject style;

    private AnnotationSpec(String mode, List<BlockPos> points, JsonObject style) {
        this(mode, List.copyOf(points), bounds(mode, points), style);
    }

    private AnnotationSpec(String mode, List<BlockPos> points, BlockBox bounds, JsonObject style) {
        this.mode = mode;
        this.points = points;
        this.bounds = bounds;
        this.style = style;
    }

    public static AnnotationSpec parse(JsonObject config) {
        String mode = Values.text(config, "mode", "");
        return switch (mode) {
            case "draw", "freehand", "lines", "box", "text", "image" -> content(mode, config, null);
            default -> throw new IllegalArgumentException("Expected mode=draw/freehand/lines/box/text/image");
        };
    }

    public AnnotationSpec change(JsonObject command) {
        return switch (Values.text(command, "mode", "")) {
            case "edit" -> content(mode, command, this);
            case "move" -> move(command);
            case "rotate" -> rotate(command);
            default -> throw new IllegalArgumentException("Expected mode=edit/move/rotate");
        };
    }

    public String mode() {
        return mode;
    }

    public BlockBox bounds() {
        return bounds;
    }

    public List<BlockPos> points() {
        return points;
    }

    public JsonObject config() {
        var result = new JsonObject();
        result.addProperty("mode", mode);
        var path = new JsonArray(points.size());
        for (var point : points) {
            path.add(Values.point(point));
        }
        result.add("points", path);
        style.entrySet().forEach(entry -> result.add(entry.getKey(), entry.getValue()));
        return result;
    }

    private static AnnotationSpec content(String mode, JsonObject input, AnnotationSpec prior) {
        var style = prior == null ? new JsonObject() : prior.style.deepCopy();
        for (String field : input.keySet()) {
            switch (field) {
                case "mode", "points" -> {
                }
                case "color" -> {
                    require(!mode.equals("image"), mode);
                    style.addProperty(field, Values.integer(input, field, 0, 0, 0xffffff));
                }
                case "width" -> {
                    require(mode.equals("draw") || mode.equals("image"), mode);
                    style.addProperty(field, decimal(input.get(field), field, .01, 32));
                }
                case "direction" -> {
                    require(anchored(mode), mode);
                    style.addProperty(field, direction(input).name().toLowerCase(Locale.ROOT));
                }
                case "billboard" -> {
                    require(anchored(mode), mode);
                    style.addProperty(field, Values.integer(input, field, 0, 0, 2));
                }
                case "text" -> {
                    require(mode.equals("text"), mode);
                    style.addProperty(field, plainText(Values.text(input, field, "")));
                }
                case "scale" -> {
                    require(mode.equals("text"), mode);
                    style.addProperty(field, decimal(input.get(field), field, .05, 8));
                }
                case "shadow" -> {
                    require(mode.equals("text"), mode);
                    style.addProperty(field, Values.flag(input, field, true));
                }
                case "url" -> {
                    require(mode.equals("image"), mode);
                    style.addProperty(field, https(Values.text(input, field, "")));
                }
                case "opacity" -> {
                    require(mode.equals("image"), mode);
                    style.addProperty(field, decimal(input.get(field), field, 0, 1));
                }
                default -> throw new IllegalArgumentException("Unsupported annotation field for mode=" + mode);
            }
        }
        if (mode.equals("text") && !style.has("text") || mode.equals("image") && !style.has("url")) {
            throw new IllegalArgumentException(mode.equals("text") ? "Provide text" : "Provide a clean HTTPS URL");
        }
        if (prior != null && !input.has("points")) {
            return new AnnotationSpec(mode, prior.points, prior.bounds, style);
        }
        return new AnnotationSpec(mode, readPoints(mode, input.get("points")), style);
    }

    private AnnotationSpec move(JsonObject command) {
        transformFields(command, false);
        var offset = Values.point(command, "offset");
        if (offset.equals(BlockPos.ZERO)) {
            return this;
        }
        var moved = new ArrayList<BlockPos>(points.size());
        for (var point : points) {
            moved.add(position((long) point.getX() + offset.getX(), (long) point.getY() + offset.getY(),
                    (long) point.getZ() + offset.getZ()));
        }
        return new AnnotationSpec(mode, moved, style);
    }

    private AnnotationSpec rotate(JsonObject command) {
        transformFields(command, true);
        int angle = Values.integer(command, "angle", 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
        if (!command.has("angle") || angle % 90 != 0) {
            throw new IllegalArgumentException("Provide an angle in integer multiples of 90 degrees");
        }
        var axis = switch (Values.text(command, "axis", "y")) {
            case "x" -> Direction.Axis.X;
            case "y" -> Direction.Axis.Y;
            case "z" -> Direction.Axis.Z;
            default -> throw new IllegalArgumentException("Expected axis=x/y/z");
        };
        var center = command.has("center") ? absolutePoint(command.get("center"), "center") : points.getFirst();
        int turns = Math.floorMod(angle / 90, 4);
        if (turns == 0) {
            return this;
        }
        var rotated = new ArrayList<BlockPos>(points.size());
        for (var point : points) {
            rotated.add(rotate(point.getX(), point.getY(), point.getZ(), center, axis, turns));
        }
        var rotatedStyle = style;
        if (anchored(mode)) {
            var facing = direction(style);
            var normal = rotate(facing.getStepX(), facing.getStepY(), facing.getStepZ(), BlockPos.ZERO, axis, turns);
            if (normal.getX() != facing.getStepX() || normal.getY() != facing.getStepY()
                    || normal.getZ() != facing.getStepZ()) {
                rotatedStyle = style.deepCopy();
                rotatedStyle.addProperty("direction", facing(normal));
            }
        }
        return new AnnotationSpec(mode, rotated, rotatedStyle);
    }

    private static BlockPos rotate(long x, long y, long z, BlockPos center, Direction.Axis axis, int turns) {
        x -= center.getX();
        y -= center.getY();
        z -= center.getZ();
        for (int turn = 0; turn < turns; turn++) {
            switch (axis) {
                case X -> {
                    long previousY = y;
                    y = -z;
                    z = previousY;
                }
                case Y -> {
                    long previousX = x;
                    x = z;
                    z = -previousX;
                }
                case Z -> {
                    long previousX = x;
                    x = -y;
                    y = previousX;
                }
            }
        }
        return position(x + center.getX(), y + center.getY(), z + center.getZ());
    }

    private static boolean anchored(String mode) {
        return mode.equals("text") || mode.equals("image");
    }

    private static void require(boolean allowed, String mode) {
        if (!allowed) {
            throw new IllegalArgumentException("Unsupported annotation field for mode=" + mode);
        }
    }

    private static void transformFields(JsonObject command, boolean rotating) {
        for (String field : command.keySet()) {
            boolean allowed = field.equals("mode") || (rotating
                    ? field.equals("angle") || field.equals("axis") || field.equals("center")
                    : field.equals("offset"));
            require(allowed, rotating ? "rotate" : "move");
        }
    }

    private static List<BlockPos> readPoints(String mode, JsonElement raw) {
        int min = anchored(mode) || mode.equals("box") ? 1 : 2;
        int max = anchored(mode) ? 1 : mode.equals("box") ? 2 : MAX_POINTS;
        var array = raw != null && raw.isJsonArray() ? raw.getAsJsonArray() : null;
        if (array == null || array.size() < min || array.size() > max) {
            throw new IllegalArgumentException("Expected " + min + ".." + max + " absolute points for mode=" + mode);
        }
        var points = new ArrayList<BlockPos>(array.size());
        for (var point : array) {
            points.add(absolutePoint(point, "point"));
        }
        return points;
    }

    private static BlockPos absolutePoint(JsonElement raw, String field) {
        var point = Values.point(raw, field);
        checkPosition(point.getX(), point.getY(), point.getZ());
        return point;
    }

    private static BlockPos position(long x, long y, long z) {
        checkPosition(x, y, z);
        return new BlockPos((int) x, (int) y, (int) z);
    }

    private static void checkPosition(long x, long y, long z) {
        if (x < -HORIZONTAL_LIMIT || x >= HORIZONTAL_LIMIT || z < -HORIZONTAL_LIMIT || z >= HORIZONTAL_LIMIT
                || y < -VERTICAL_LIMIT || y >= VERTICAL_LIMIT) {
            throw new IllegalArgumentException("Annotation point is outside the displayable coordinate range");
        }
    }

    private static BlockBox bounds(String mode, List<BlockPos> points) {
        var previous = points.getFirst();
        int x0 = previous.getX(), x1 = x0;
        int y0 = previous.getY(), y1 = y0;
        int z0 = previous.getZ(), z1 = z0;
        int distance = 0;
        int maxDistance = mode.equals("draw") ? MAX_DRAW_DISTANCE : MAX_OUTLINE_DISTANCE;
        for (var point : points) {
            distance += previous.distManhattan(point);
            if (distance > maxDistance) {
                throw new IllegalArgumentException("Shorten the annotation path to " + maxDistance + " blocks");
            }
            x0 = Math.min(x0, point.getX());
            x1 = Math.max(x1, point.getX());
            y0 = Math.min(y0, point.getY());
            y1 = Math.max(y1, point.getY());
            z0 = Math.min(z0, point.getZ());
            z1 = Math.max(z1, point.getZ());
            previous = point;
        }
        if (distance == 0 && !mode.equals("box") && !anchored(mode)) {
            throw new IllegalArgumentException("An annotation path needs two different points");
        }
        return BlockBox.of(new BlockPos(x0, y0, z0), new BlockPos(x1, y1, z1));
    }

    private static Direction direction(JsonObject style) {
        var direction = Direction.byName(Values.text(style, "direction", "up"));
        if (direction == null) {
            throw new IllegalArgumentException("Unknown direction");
        }
        return direction;
    }

    private static String facing(BlockPos normal) {
        if (normal.getX() != 0) {
            return normal.getX() > 0 ? "east" : "west";
        }
        if (normal.getY() != 0) {
            return normal.getY() > 0 ? "up" : "down";
        }
        return normal.getZ() > 0 ? "south" : "north";
    }

    private static double decimal(JsonElement raw, String field, double min, double max) {
        if (raw.isJsonPrimitive() && raw.getAsJsonPrimitive().isNumber()) {
            try {
                var value = raw.getAsBigDecimal();
                if (value.compareTo(BigDecimal.valueOf(min)) >= 0 && value.compareTo(BigDecimal.valueOf(max)) <= 0) {
                    double number = value.doubleValue();
                    if ((float) number != 0 || value.signum() == 0) {
                        return number;
                    }
                }
            } catch (NumberFormatException ignored) {
                // Non-finite numeric primitives are not valid styles.
            }
        }
        throw new IllegalArgumentException("Expected a displayable " + field + " in " + min + ".." + max);
    }

    private static String plainText(String text) {
        if (text.length() > 160) {
            throw new IllegalArgumentException("Use at most 160 UTF-16 units of plain text");
        }
        boolean visible = false;
        for (int i = 0; i < text.length();) {
            int ch = text.codePointAt(i);
            i += Character.charCount(ch);
            if (ch == '\n') {
                continue;
            }
            int type = Character.getType(ch);
            if (Character.isISOControl(ch) || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.UNASSIGNED || type == Character.PRIVATE_USE || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || ch == '\u00a7' || ch == '\u034f') {
                throw new IllegalArgumentException("Use plain text without hidden controls or formatting");
            }
            visible |= !Character.isWhitespace(ch) && !Character.isSpaceChar(ch) && type != Character.NON_SPACING_MARK
                    && type != Character.COMBINING_SPACING_MARK && type != Character.ENCLOSING_MARK;
        }
        if (!visible) {
            throw new IllegalArgumentException("Provide visible text");
        }
        return text;
    }

    private static String https(String url) {
        if (url.length() <= 2048 && url.startsWith("https://") && url.chars().allMatch(ch -> ch > 32 && ch < 127)) {
            try {
                var uri = new URI(url);
                if (uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                        && !uri.getRawAuthority().endsWith(":") && uri.getRawAuthority().indexOf('%') < 0
                        && (uri.getPort() == -1 || uri.getPort() >= 1 && uri.getPort() <= 65535)
                        && cleanUrlComponent(uri.getPath()) && cleanUrlComponent(uri.getQuery())) {
                    return url;
                }
            } catch (URISyntaxException ignored) {
                // Invalid syntax must not reach a renderer or be echoed in an error.
            }
        }
        throw new IllegalArgumentException("Provide a clean HTTPS URL without credentials or fragments");
    }

    private static boolean cleanUrlComponent(String component) {
        return component == null || component.codePoints().noneMatch(ch -> Character.isISOControl(ch)
                || Character.getType(ch) == Character.FORMAT || ch == '\ufffd');
    }
}
