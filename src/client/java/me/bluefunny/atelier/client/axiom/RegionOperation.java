package me.bluefunny.atelier.client.axiom;

import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.moulberry.axiom.block_maps.FamilyMap;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

/** Operations use a single immutable input, including the neighbors of the selection. */
final class RegionOperation {
    private RegionOperation() {
    }

    /** These kernels have no neighbors, running state, or coordinate origin relative to the window. */
    static Consumer<Canvas> pointwise(AxiomTool tool, JsonObject cfg) {
        return switch (tool) {
            case FILL -> {
                if (!Values.text(cfg, "mode", "all").equals("all")) {
                    yield null;
                }
                var target = Canvas.block(cfg);
                yield c -> {
                    c.requireCost(2L * c.area.sizeX() * c.area.sizeY() * c.area.sizeZ());
                    c.each(p -> c.put(p, target));
                };
            }

            case DRAIN, WATERLOG -> {
                var key = BlockStateProperties.WATERLOGGED;
                boolean wet = tool == AxiomTool.WATERLOG && Values.flag(cfg, "water", true);
                yield c -> c.each(p -> {
                    var state = c.at(p);
                    if (tool == AxiomTool.DRAIN) {
                        if (!state.getFluidState().isEmpty()) {
                            c.put(p, state.hasProperty(key) ? state.setValue(key, false) : Canvas.AIR);
                        }
                    } else if (state.hasProperty(key)) {
                        c.put(p, state.setValue(key, wet));
                    } else if (wet && (state.is(Blocks.AIR)
                            || state.getBlock() instanceof LiquidBlock && state.canBeReplaced())) {
                        c.put(p, Blocks.WATER.defaultBlockState());
                    }
                });
            }

            case REPLACE, REPLACE_COPY_PROPERTIES -> replacement(tool, cfg);
            default -> null;
        };
    }

    private static Consumer<Canvas> replacement(AxiomTool tool, JsonObject cfg) {
        var target = Canvas.block(cfg);
        var specification = Values.required(cfg, "match");
        if (tool == AxiomTool.TYPE_REPLACE) {
            var base = Canvas.state(specification).getBlock();
            var from = FamilyMap.getFamilyForBase(base);
            var to = FamilyMap.getFamilyForBase(target.getBlock());
            return c -> c.each(p -> {
                if (!c.selected(p)) {
                    return;
                }
                var old = c.at(p);
                BlockState mapped;
                if (old.is(base)) {
                    mapped = from != null && to != null ? target : null;
                } else {
                    var source = from == null ? null : FamilyMap.typeReplace(old, from, p, c);
                    if (source == null || !old.is(source.getBlock())) {
                        return;
                    }
                    mapped = to == null ? null : FamilyMap.typeReplace(old, to, p, c);
                }
                if (mapped != null) {
                    c.put(p, mapped, false);
                } else {
                    c.unmappedVariant();
                }
            });
        }
        boolean copy = tool == AxiomTool.REPLACE_COPY_PROPERTIES;
        var match = copy && !specification.startsWith("#")
                ? Canvas.state(specification).getBlock()
                : null;
        Predicate<BlockState> filter = match == null ? Canvas.match(specification) : s -> s.is(match);
        var flags = new JsonObject();
        flags.addProperty("copyProperties", copy);
        return c -> c.each(p -> {
            if (filter.test(c.at(p))) {
                Paint.paint(c, p, target, flags);
            }
        });
    }

    private static void fillRegion(Canvas c, JsonObject cfg) {
        var target = Canvas.block(cfg);
        var mode = Canvas.choice(cfg, "mode", "all", "interior", "shell", "walls", "top", "bottom");
        c.each(p -> {
            if (!fillMember(c, p)) {
                return;
            }
            boolean include = switch (mode) {
                case "interior" -> !fillSideExposed(c, p) && fillMember(c, p.above()) && fillMember(c, p.below());
                case "shell" -> fillSideExposed(c, p) || !fillMember(c, p.above()) || !fillMember(c, p.below());
                case "walls" -> fillSideExposed(c, p);
                case "top" -> !fillMember(c, p.above());
                case "bottom" -> !fillMember(c, p.below());
                default -> throw new IllegalStateException("Unexpected fill region");
            };
            if (include) {
                c.put(p, target);
            }
        });
    }

    private static boolean fillMember(Canvas c, BlockPos p) {
        return c.selected(p) && ToolSelection.selectable(c, p);
    }

    private static boolean fillSideExposed(Canvas c, BlockPos p) {
        return !fillMember(c, p.west()) || !fillMember(c, p.east())
                || !fillMember(c, p.north()) || !fillMember(c, p.south());
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        var kernel = pointwise(tool, cfg);
        if (kernel != null) {
            kernel.accept(c);
            return;
        }
        switch (tool) {
            case FILL -> fillRegion(c, cfg);
            case FLOODFILL -> ToolSelection.fill(c, cfg, Canvas.block(cfg));

            case TYPE_REPLACE -> replacement(tool, cfg).accept(c);

            case FILL_NEAREST -> RegionNeighborhood.fillNearest(c, cfg);
            case GENERATE_COLOUR_FIELD, AUTOSHADE -> ColourRegion.apply(c, tool, cfg);
            case SIMULATE_GRAVITY -> RegionNeighborhood.gravity(c, cfg);
            case HOLLOW -> RegionNeighborhood.hollow(c, cfg);
            case SMOOTH_SNOW -> RegionNeighborhood.smoothSnow(c, cfg);
            case UPDATE_BLOCKS -> NeighborShapes.apply(c);
            default -> throw new IllegalArgumentException("Not a selection operation: " + tool.id());
        }
    }
}
