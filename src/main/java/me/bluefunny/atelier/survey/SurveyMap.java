package me.bluefunny.atelier.survey;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.Base64;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.camera.PngImage;
import me.bluefunny.atelier.protocol.Values;

/** Both the diagram and the compact text use the same samples. Rows run north to south or top to bottom. */
public final class SurveyMap {
    private static final String BANDS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    private SurveyMap() {
    }

    static boolean flat(WorldSurvey.Dimensions s) {
        return s.x() == 1 || s.y() == 1 || s.z() == 1;
    }

    static JsonObject slice(BlockBox box, Function<BlockPos, BlockState> read) {
        var a = box.min();
        var b = box.max();
        boolean plan = a.getY() == b.getY();
        boolean acrossZ = !plan && a.getX() == b.getX();
        int width = (acrossZ ? b.getZ() - a.getZ() : b.getX() - a.getX()) + 1;
        int height = (plan ? b.getZ() - a.getZ() : b.getY() - a.getY()) + 1;
        var rows = new JsonArray();
        int air = 0;
        int water = 0;
        int unknown = 0;
        int occupied = 0;

        for (int v = 0; v < height; v++) {
            var line = new StringBuilder(width);
            for (int u = 0; u < width; u++) {
                var p = plan
                        ? a.offset(u, 0, v)
                        : new BlockPos(a.getX() + (acrossZ ? 0 : u), b.getY() - v, a.getZ() + (acrossZ ? u : 0));
                var state = read.apply(p);
                if (state == null) {
                    unknown++;
                    line.append('?');
                } else if (state.isAir()) {
                    air++;
                    line.append('.');
                } else if (state.is(Blocks.WATER)) {
                    water++;
                    line.append('~');
                } else {
                    occupied++;
                    line.append('#');
                }
            }

            rows.add(line.toString());
        }
        var result = base(box, rows, plan ? "east,south" : acrossZ ? "south,down" : "east,down");
        result.addProperty("legend", ". air, ~ water block, # other non-air, ? unknown");
        if (air > 0) {
            var best = largestAir(rows, width);
            var from = plan
                    ? a.offset(best[0], 0, best[1])
                    : new BlockPos(a.getX() + (acrossZ ? 0 : best[0]), b.getY() - best[3],
                            a.getZ() + (acrossZ ? best[0] : 0));
            var to = plan
                    ? a.offset(best[2], 0, best[3])
                    : new BlockPos(a.getX() + (acrossZ ? 0 : best[2]), b.getY() - best[1],
                            a.getZ() + (acrossZ ? best[2] : 0));
            result.add("largestAirRectangle", Values.box(BlockBox.of(from, to)));
            result.addProperty("airWidth", best[2] - best[0] + 1);
            result.addProperty(plan ? "airDepth" : "airHeight", best[3] - best[1] + 1);
        }

        result.addProperty("air", air);
        result.addProperty("occupied", occupied);
        result.addProperty("water", water);
        result.addProperty("unknown", unknown);
        return result;
    }

    // Each histogram gives the largest all-air rectangle ending at this row. Unknown cells are barriers.
    private static int[] largestAir(JsonArray rows, int width) {
        var h = new int[width + 1];
        var stack = new int[width];
        var rect = new int[4];
        int best = 0;
        for (int y = 0; y < rows.size(); y++) {
            String row = rows.get(y).getAsString();
            int n = 0;

            for (int x = 0; x <= width; x++) {
                if (x < width) {
                    h[x] = row.charAt(x) == '.' ? h[x] + 1 : 0;
                }
                while (n > 0 && h[stack[n - 1]] > h[x]) {
                    int high = h[stack[--n]];
                    int left = n == 0 ? 0 : stack[n - 1] + 1;
                    int area = high * (x - left);
                    if (area > best) {
                        best = area;
                        rect = new int[]{left, y - high + 1, x - 1, y};
                    }
                }

                if (x < width) {
                    stack[n++] = x;
                }
            }
        }

        return rect;
    }

    static JsonObject terrain(BlockBox box, JsonObject heightmap, int requested) {
        var tops = heightmap.getAsJsonArray("topY");
        var waters = heightmap.getAsJsonArray("waterSurfaceY");
        var axes = heightmap.getAsJsonObject("axes");
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        int lowX = 0;
        int lowZ = 0;
        int highX = 0;
        int highZ = 0;
        int unknown = 0;
        int water = 0;

        for (int z = 0; z < tops.size(); z++) {
            var row = tops.get(z).getAsJsonArray();
            for (int x = 0; x < row.size(); x++) {
                var cell = row.get(x);
                if (cell.isJsonNull()) {
                    continue;
                }
                if (!cell.getAsJsonPrimitive().isNumber()) {
                    unknown++;
                    continue;
                }

                int y = cell.getAsInt();
                if (y < min) {
                    min = y;
                    lowX = x;
                    lowZ = z;
                }

                if (y > max) {
                    max = y;
                    highX = x;
                    highZ = z;
                }
            }
        }

        int interval = max < min ? 1 : Math.max(requested, 1 + (max - min) / BANDS.length());
        var rows = new JsonArray();
        for (int z = 0; z < tops.size(); z++) {
            var row = tops.get(z).getAsJsonArray();
            var line = new StringBuilder();
            for (int x = 0; x < row.size(); x++) {
                var cell = row.get(x);
                if (cell.isJsonNull()) {
                    line.append('.');
                } else if (!cell.getAsJsonPrimitive().isNumber()) {
                    line.append('?');
                } else if (cell.equals(waters.get(z).getAsJsonArray().get(x))) {
                    line.append('~');
                    water++;
                } else {
                    line.append(BANDS.charAt((cell.getAsInt() - min) / interval));
                }
            }

            rows.add(line.toString());
        }
        var result = base(box, rows, "east,south");
        result.addProperty("legend", "0-9,A-Z ascending height bands from low Y; ~ surface water, . empty, ? unknown");
        result.addProperty("interval", interval);
        result.add("volume", heightmap.get("volume"));
        result.addProperty("surfaceWaterSamples", water);
        result.addProperty("unknown", unknown);
        if (max >= min) {
            result.add("low", point(axes, lowX, min, lowZ));
            result.add("high", point(axes, highX, max, highZ));
            result.addProperty("relief", max - min);
        }

        return result;
    }

    private static JsonArray point(JsonObject axes, int x, int y, int z) {
        return Values.point(new BlockPos(axes.getAsJsonArray("x").get(x).getAsInt(), y,
                axes.getAsJsonArray("z").get(z).getAsInt()));
    }

    private static JsonObject base(BlockBox box, JsonArray rows, String axes) {
        var result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("mode", "map");
        result.addProperty("right,down", axes);
        result.add("origin",
                Values.point(axes.endsWith("down")
                        ? new BlockPos(box.min().getX(), box.max().getY(), box.min().getZ())
                        : box.min()));
        result.add("rows", rows);
        return result;
    }

    /** Render only the bounded grid returned by the server. No screenshots or files are involved. */
    public static JsonObject image(JsonObject data) {
        var rows = data.getAsJsonArray("rows");
        int h = rows.size();
        int w = rows.get(0).getAsString().length();
        if (w < 1 || h < 1 || w > 256 || h > 256 || w * h > 4096) {
            throw new IllegalArgumentException("Split the map into smaller regions");
        }

        int scale = Math.clamp(720 / Math.max(w, h), 2, 36);
        var image = new BufferedImage(w * scale + 32, h * scale + 52, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            g.setColor(new Color(0x182638));
            g.fillRect(0, 0, image.getWidth(), image.getHeight());
            int highest = 1;

            for (var row : rows) {
                for (char c : row.getAsString().toCharArray()) {
                    highest = Math.max(highest, BANDS.indexOf(c));
                }
            }

            for (int y = 0; y < h; y++) {
                String row = rows.get(y).getAsString();
                if (row.length() != w) {
                    throw new IllegalArgumentException("Invalid grid");
                }

                for (int x = 0; x < w; x++) {
                    char c = row.charAt(x);
                    int band = BANDS.indexOf(c);
                    float t = (float) Math.max(0, band) / highest;
                    g.setColor(switch (c) {
                        case '?' -> new Color(0xb9588f);
                        case '.' -> new Color(0xf3f0e4);
                        case '#' -> new Color(0x516578);
                        case '~' -> new Color(0x449ed4);
                        default -> new Color(.25f + .72f * t, .58f + .27f * t, .45f + .10f * t);
                    });

                    int u = 16 + x * scale;
                    int v = 16 + y * scale;
                    g.fillRect(u, v, scale, scale);
                    g.setColor(new Color(0x253a42));
                    if (x > 0 && row.charAt(x - 1) != c) {
                        g.drawLine(u, v, u, v + scale - 1);
                    }

                    if (y > 0 && rows.get(y - 1).getAsString().charAt(x) != c) {
                        g.drawLine(u, v, u + scale - 1, v);
                    }
                }
            }

            g.setColor(Color.WHITE);
            g.drawString(data.get("right,down").getAsString() + "  " + w + " x " + h, 12, h * scale + 36);
        } finally {
            g.dispose();
        }

        var result = new JsonObject();
        result.addProperty("type", "image");
        result.addProperty("mimeType", "image/png");
        result.addProperty("data", Base64.getEncoder().encodeToString(PngImage.encode(image)));
        return result;
    }
}
