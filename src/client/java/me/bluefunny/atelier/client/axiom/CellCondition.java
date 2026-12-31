package me.bluefunny.atelier.client.axiom;

import java.util.function.Predicate;

import com.google.gson.JsonElement;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.protocol.Values;

/** Compile the bounded expression once. Each child receives its own unchanged query position. */
final class CellCondition {
    private static final Direction[] FACES = Direction.values();
    private final Canvas canvas;
    private int remaining = 64;

    private CellCondition(Canvas canvas) {
        this.canvas = canvas;
    }

    static Predicate<BlockPos> compile(Canvas c, JsonElement rule) {
        var predicate = new CellCondition(c).parse(rule, 0);
        return p -> c.known(p) && !c.at(p).is(Blocks.VOID_AIR) && predicate.test(p);
    }

    private Predicate<BlockPos> parse(JsonElement rule, int depth) {
        if (depth > 8 || --remaining < 0) {
            throw new IllegalArgumentException("Block conditions allow at most 64 nodes and 8 nested levels");
        }
        if (rule != null && rule.isJsonPrimitive() && rule.getAsJsonPrimitive().isString()) {
            var matcher = Canvas.match(rule.getAsString());
            return p -> matcher.test(canvas.at(p));
        }
        if (rule == null || !rule.isJsonObject() || rule.getAsJsonObject().size() != 1) {
            throw new IllegalArgumentException("Expected a block ID, #tag or one condition operator");
        }
        var entry = rule.getAsJsonObject().entrySet().iterator().next();
        var value = entry.getValue();
        int next = depth + 1;
        return switch (entry.getKey()) {
            case "all", "any" -> {
                if (!value.isJsonArray() || value.getAsJsonArray().isEmpty()
                        || value.getAsJsonArray().size() > remaining) {
                    throw new IllegalArgumentException("Expected a nonempty array of at most 64 conditions");
                }
                boolean all = entry.getKey().equals("all");
                var children = value.getAsJsonArray().asList().stream().map(v -> parse(v, next)).toList();
                yield p -> {
                    for (var child : children) {
                        canvas.cost(1);
                        if (child.test(p) != all) {
                            return !all;
                        }
                    }
                    return all;
                };
            }
            case "lua" -> ScriptPaint.condition(canvas, value);
            case "not" -> parse(value, next).negate();
            case "offset" -> {
                if (!value.isJsonObject() || value.getAsJsonObject().size() != 2) {
                    throw new IllegalArgumentException("offset requires {by:[dx,dy,dz],match:condition}");
                }
                var cfg = value.getAsJsonObject();
                var offset = Values.point(cfg, "by");
                var inner = parse(cfg.get("match"), next);
                yield p -> inner.test(neighbor(p.offset(offset)));
            }
            case "adjacent", "neighbor" -> {
                var inner = parse(value, next);
                boolean horizontal = entry.getKey().equals("adjacent");
                yield p -> {
                    for (var direction : FACES) {
                        if ((!horizontal || direction.getAxis().isHorizontal())
                                && inner.test(neighbor(p.relative(direction)))) {
                            return true;
                        }
                    }
                    return false;
                };
            }
            case "surface", "collision", "replaceable", "air" -> {
                boolean want = Values.flag(rule.getAsJsonObject(), entry.getKey(), true);
                Predicate<BlockPos> test = switch (entry.getKey()) {
                    case "surface" -> canvas::surface;
                    case "collision" -> canvas::collision;
                    case "replaceable" -> p -> canvas.at(p).canBeReplaced();
                    default -> p -> canvas.at(p).isAir();
                };
                yield want ? test : test.negate();
            }
            default -> throw new IllegalArgumentException("Unknown block condition: " + entry.getKey());
        };
    }

    private BlockPos neighbor(BlockPos pos) {
        canvas.cost(1);
        canvas.inside(pos);
        if (!canvas.known(pos) || canvas.at(pos).is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Unknown condition neighbor at " + pos.toShortString());
        }
        return pos;
    }
}
