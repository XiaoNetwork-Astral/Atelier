package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.HashMap;
import java.util.Map;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;

final class StampAnchorChecks {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState GLASS = Blocks.GLASS.defaultBlockState();
    private static final BlockState WATER = Blocks.WATER.defaultBlockState();
    private static final BlockState CAVE_AIR = Blocks.CAVE_AIR.defaultBlockState();
    private static final BlockState VOID_AIR = Blocks.VOID_AIR.defaultBlockState();

    private StampAnchorChecks() {
    }

    static void run() {
        verify(StampAnchorChecks::worldOffsetAndOutputMask, StampAnchorChecks::boxContents,
                StampAnchorChecks::sparseSource, StampAnchorChecks::weightedSources,
                StampAnchorChecks::rotatedSpacing, StampAnchorChecks::columnGravity,
                StampAnchorChecks::foundation, StampAnchorChecks::matchModesWithFoundation,
                StampAnchorChecks::groundDepthLimit,
                StampAnchorChecks::unreadCells, StampAnchorChecks::blockEntityContents,
                StampAnchorChecks::invalidSourcesAndOffsets);
    }

    private static void worldOffsetAndOutputMask() {
        var cfg = config("""
                {source:{from:[0,64,0],to:[0,65,0]},points:[[5,67,0]],direction:'down',
                 offset:[2,-1,1],maskMode:'origin'}
                """);
        var before = Map.of(at(0, 64), STONE, at(0, 65), GOLD);
        var max = new BlockPos(7, 67, 1);
        var hit = at(5, 67);
        var top = new BlockPos(7, 65, 1);
        var bottom = new BlockPos(7, 64, 1);
        var shifted = canvas(at(0, 64), max, before);
        stamp(shifted, cfg);
        changes(shifted, Map.of(top, STONE, bottom, GOLD));

        var anchorOnly = canvas(at(0, 64), max, before);
        anchorOnly.filter(hit::equals);
        stamp(anchorOnly, cfg);
        changes(anchorOnly, Map.of());

        var clipped = canvas(at(0, 64), max, before);
        clipped.filter(p -> p.equals(hit) || p.equals(top));
        stamp(clipped, cfg);
        changes(clipped, Map.of(top, STONE));

        var replace = canvas(at(0, 64), max, before);
        stamp(replace, config("""
                {source:{from:[0,64,0]},points:[[5,67,0]],placeMode:'replace',offset:[-1,0,1]}
                """));
        changes(replace, Map.of(new BlockPos(4, 67, 1), STONE));
    }

    private static void boxContents() {
        var box = canvas(at(0, 64), new BlockPos(8, 67, 2), Map.of(at(0, 64), STONE,
                new BlockPos(1, 65, 1), GOLD, new BlockPos(2, 66, 2), GLASS));
        stamp(box, config("{blueprints:[{from:[0,64,0],to:[2,66,2]}],points:[[6,64,1]]}"));
        changes(box, Map.of(at(5, 65), STONE, new BlockPos(6, 66, 1), GOLD, new BlockPos(7, 67, 2), GLASS));
    }

    private static void sparseSource() {
        var sparse = canvas(at(0, 64), at(10, 65), Map.of(at(0, 64), STONE, at(1, 64), VOID_AIR,
                at(2, 64), CAVE_AIR, at(3, 64), STONE, at(4, 64), GOLD, at(7, 65), GLASS,
                at(8, 65), GLASS, at(9, 65), GLASS));
        sparse.filter(p -> p.getY() == 65);
        stamp(sparse, config("""
                {sourceSelector:{op:'box_select',config:{box:{from:[0,64,0],to:[4,64,0]}},steps:[
                    {combine:'subtract',op:'box_select',config:{box:{from:[1,64,0]}}},
                    {combine:'subtract',op:'box_select',config:{box:{from:[3,64,0]}}}]},
                 points:[[8,64,0]],air:true}
                """));
        changes(sparse, Map.of(at(6, 65), STONE, at(8, 65), CAVE_AIR, at(10, 65), GOLD));
    }

    private static void weightedSources() {
        var cfg = config("""
                {source:{from:[0,64,0]},blueprints:[{from:[1,64,0]}],weights:[2,3],seed:1,
                 points:[[5,64,0],[8,64,0]],minSpacingPercentage:0}
                """);
        var before = Map.of(at(0, 64), STONE, at(1, 64), GOLD);
        // The template draws are the second and fourth Java Random doubles: 0.41008... and 0.33271....
        var expected = Map.of(at(5, 65), GOLD, at(8, 65), STONE);
        for (int repeat = 0; repeat < 2; repeat++) {
            var weighted = canvas(at(0, 64), at(8, 65), before);
            stamp(weighted, cfg);
            changes(weighted, expected);
        }

        cfg.add("weights", config("{v:[0,1]}").get("v"));
        var zero = canvas(at(0, 64), at(8, 65), before);
        stamp(zero, cfg);
        changes(zero, Map.of(at(5, 65), GOLD, at(8, 65), GOLD));

        var bad = canvas(at(0, 64), at(8, 65), before);
        cfg.add("weights", config("{v:[1]}").get("v"));
        reject(() -> stamp(bad, cfg), "one entry per template");
        cfg.add("weights", config("{v:[0,0]}").get("v"));
        reject(() -> stamp(bad, cfg), "must be positive");
        cfg.add("weights", config("{v:[-1,2]}").get("v"));
        reject(() -> stamp(bad, cfg), "Stamp weight");
        changes(bad, Map.of());

        var uniform = canvas(at(0, 64), at(8, 65), before);
        stamp(uniform, config("""
                {source:{from:[0,64,0]},blueprints:[{from:[1,64,0]}],seed:2,points:[[5,64,0]]}
                """));
        changes(uniform, Map.of(at(5, 65), GOLD));
    }

    private static void rotatedSpacing() {
        var cfg = config("""
                {source:{from:[0,64,0],to:[2,64,0]},points:[[5,65,0],[5,67,0],[5,65,2]],
                 minSpacingPercentage:100,direction:'east'}
                """);
        var before = Map.of(at(0, 64), STONE, at(1, 64), STONE, at(2, 64), STONE);
        var max = new BlockPos(6, 68, 2);
        var spaced = canvas(at(0, 64), max, before);
        stamp(spaced, cfg);
        var expected = Map.of(at(6, 64), STONE, at(6, 65), STONE, at(6, 66), STONE,
                new BlockPos(6, 64, 2), STONE, new BlockPos(6, 65, 2), STONE, new BlockPos(6, 66, 2), STONE);
        changes(spaced, expected);

        cfg.addProperty("minSpacingPercentage", 0);
        var unspaced = canvas(at(0, 64), max, before);
        stamp(unspaced, cfg);
        var extra = new HashMap<>(expected);
        extra.put(at(6, 67), STONE);
        extra.put(at(6, 68), STONE);
        changes(unspaced, extra);
    }

    private static void columnGravity() {
        var cfg = config("{source:{from:[0,64,0],to:[1,66,0]},points:[[5,69,0]],gravity:true}");
        var before = Map.of(at(0, 64), STONE, at(0, 66), GOLD, at(1, 64), GLASS, at(1, 65), STONE,
                at(5, 69), GLASS, at(5, 71), GLASS, at(6, 66), GLASS, at(6, 69), WATER);
        var landed = canvas(at(0, 64), at(6, 72), before);
        landed.filter(p -> !p.equals(at(5, 69)) && !p.equals(at(6, 66)));
        stamp(landed, cfg);
        changes(landed, Map.of(at(5, 70), STONE, at(5, 72), GOLD, at(6, 67), GLASS, at(6, 68), STONE));

        var clipped = canvas(at(0, 64), at(6, 72), before);
        clipped.filter(p -> !p.equals(at(6, 68)));
        stamp(clipped, cfg);
        changes(clipped, Map.of(at(5, 70), STONE, at(5, 72), GOLD, at(6, 67), GLASS));
    }

    private static void foundation() {
        var cfg = config("{source:{from:[0,64,0],to:[2,65,0]},points:[[6,69,0]],extendToGround:true}");
        var before = Map.of(at(0, 64), STONE, at(0, 65), GOLD, at(1, 65), GLASS, at(2, 64), WATER,
                at(5, 66), GLASS, at(6, 68), STONE, at(7, 67), GLASS);
        var extended = canvas(at(0, 64), at(7, 71), before);
        stamp(extended, cfg);
        var expected = Map.of(at(5, 67), STONE, at(5, 68), STONE, at(5, 69), STONE, at(5, 70), STONE,
                at(5, 71), GOLD, at(6, 71), GLASS, at(7, 70), WATER);
        changes(extended, expected);

        var clipped = canvas(at(0, 64), at(7, 71), before);
        clipped.filter(p -> !p.equals(at(5, 68)));
        stamp(clipped, cfg);
        changes(clipped, Map.of(at(5, 69), STONE, at(5, 70), STONE, at(5, 71), GOLD,
                at(6, 71), GLASS, at(7, 70), WATER));

        cfg.addProperty("gravity", true);
        var both = canvas(at(0, 64), at(7, 71), before);
        stamp(both, cfg);
        changes(both, expected);
    }

    private static void matchModesWithFoundation() {
        var cfg = config("""
                {source:{from:[0,64,0]},points:[[4,69,0],[8,69,0],[12,69,0]],extendToGround:true,
                 match:{air:true}}
                """);
        var before = Map.of(at(0, 64), STONE, at(4, 70), GLASS, at(4, 68), GLASS,
                at(8, 69), GLASS, at(12, 68), WATER, at(12, 66), GLASS);
        var max = at(12, 70);
        var origin = canvas(at(0, 64), max, before);
        origin.filter(p -> !p.equals(at(12, 67)));
        stamp(origin, cfg);
        changes(origin, Map.of(at(4, 70), STONE, at(4, 69), STONE, at(12, 70), STONE, at(12, 69), STONE,
                at(12, 68), STONE));

        cfg.addProperty("maskMode", "blocks");
        var blocks = canvas(at(0, 64), max, before);
        stamp(blocks, cfg);
        changes(blocks, Map.of(at(8, 70), STONE, at(12, 70), STONE, at(12, 69), STONE));

        cfg.addProperty("maskMode", "all");
        var all = canvas(at(0, 64), max, before);
        stamp(all, cfg);
        changes(all, Map.of(at(12, 70), STONE, at(12, 69), STONE));
    }

    private static void groundDepthLimit() {
        var cfg = config("{source:{from:[0,64,0]},points:[[5,69,0]],gravity:true}");
        var lastSupport = canvas(at(0, 37), at(5, 70), Map.of(at(0, 64), STONE, at(5, 38), GLASS));
        stamp(lastSupport, cfg);
        changes(lastSupport, Map.of(at(5, 39), STONE));

        var belowLimit = Map.of(at(0, 64), STONE, at(5, 37), GLASS);
        var noLanding = canvas(at(0, 37), at(5, 70), belowLimit);
        stamp(noLanding, cfg);
        changes(noLanding, Map.of());

        cfg.addProperty("extendToGround", true);
        var extension = canvas(at(0, 37), at(5, 70), belowLimit);
        stamp(extension, cfg);
        var expected = new HashMap<BlockPos, BlockState>();
        for (int y = 38; y <= 70; y++) {
            expected.put(at(5, y), STONE);
        }
        changes(extension, expected);
    }

    private static void unreadCells() {
        var cfg = config("{source:{from:[0,64,0]},points:[[5,69,0],[8,69,0]]}");
        var unknownTarget = canvas(at(0, 64), at(8, 70), Map.of(at(0, 64), STONE, at(8, 70), VOID_AIR));
        reject(() -> stamp(unknownTarget, cfg), "Stamp destination is unreadable");
        changes(unknownTarget, Map.of());

        var unknownSource = canvas(at(0, 64), at(8, 70), Map.of(at(0, 64), VOID_AIR));
        reject(() -> stamp(unknownSource, cfg), "Source is void air");
        changes(unknownSource, Map.of());

        var before = Map.of(at(0, 64), STONE, at(5, 66), GLASS, at(5, 68), VOID_AIR);
        var unknownGround = canvas(at(0, 64), at(8, 70), before);
        var surface = config("{source:{from:[0,64,0]},points:[[5,69,0]],placeMode:'surface'}");
        reject(() -> stamp(unknownGround, surface), "Stamp surface is unreadable");
        var gravity = config("{source:{from:[0,64,0]},points:[[5,69,0]],gravity:true}");
        reject(() -> stamp(unknownGround, gravity), "Stamp support is unreadable");
        var extension = config("{source:{from:[0,64,0]},points:[[5,69,0]],extendToGround:true}");
        reject(() -> stamp(unknownGround, extension), "Stamp foundation is unreadable");
        changes(unknownGround, Map.of());

        var narrow = canvas(at(0, 64), at(5, 70), Map.of(at(0, 64), STONE));
        reject(() -> stamp(narrow, gravity), "Include");
        changes(narrow, Map.of());
    }

    private static void blockEntityContents() {
        var chest = Blocks.CHEST.defaultBlockState();
        var source = at(0, 64);
        var destination = at(5, 65);
        var c = canvas(source, destination, Map.of(source, chest, destination, chest),
                Map.of(source, Canvas.ENTITY_PRESENT, destination, Canvas.ENTITY_PRESENT));
        reject(() -> stamp(c, config("{source:{from:[0,64,0]},points:[[5,64,0]]}")),
                "Source contains a block entity");
        changes(c, Map.of());
    }

    private static void invalidSourcesAndOffsets() {
        var c = canvas(at(0, 64), at(5, 70), Map.of(at(0, 64), STONE));
        reject(() -> stamp(c, config("{source:{from:[0,64,0]},sourceSelector:{},points:[[5,69,0]]}")),
                "mutually exclusive");
        var empty = config("""
                {sourceSelector:{op:'box_select',config:{box:{from:[0,64,0]}},steps:[
                    {combine:'subtract',op:'box_select',config:{box:{from:[0,64,0]}}}]},points:[[5,69,0]]}
                """);
        reject(() -> stamp(c, empty), "Empty sourceSelector");
        reject(() -> stamp(c, config("{blueprints:[{from:[0,64,0],path:'module'}],points:[[5,69,0]]}")),
                "workspace from/to");
        reject(() -> stamp(c, config("{blueprints:[{from:[-1,64,0]}],points:[[5,69,0]]}")), "Include");
        reject(() -> stamp(c, config("{source:{from:[0,64,0]},points:[[5,69,0]],offset:[0.5,0,0]}")),
                "Expected an integer");
        reject(() -> stamp(c, config("{source:{from:[0,64,0]},points:[[5,69,0]],gravity:true,direction:'north'}")),
                "direction=up");
        changes(c, Map.of());
    }

    private static void stamp(Canvas c, JsonObject cfg) {
        Transform.apply(c, AxiomTool.STAMP, cfg);
    }

    private static BlockPos at(int x, int y) {
        return new BlockPos(x, y, 0);
    }
}
