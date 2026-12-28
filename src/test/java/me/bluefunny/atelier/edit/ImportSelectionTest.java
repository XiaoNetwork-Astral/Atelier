package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.geometry.ShapeMask;

final class ImportSelectionTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void readableConnectionInputsStayOutsideTheWriteSet() {
        var here = new BlockPos(15, 64, 0);
        var stone = Blocks.STONE.defaultBlockState();
        var input = Map.of(here, BlockImage.of(stone));
        var options = JsonParser.parseString("""
                {"tile":{"from":[14,64,0],"to":[16,64,2]},"depends":[[15,64,1]],
                 "select":[{"from":[15,64,0],"to":[17,64,2]}]}
                """).getAsJsonObject();
        var plan = BuildPlan.imported(input, options);
        assertTrue(plan.allowsNeighbor(null, here.east(), stone));
        assertFalse(plan.allowsNeighbor(null, here.west(), stone));
        assertFalse(plan.allowsNeighbor(null, here.east(2), stone));
        assertFalse(plan.allowsNeighbor(null, here.south(), stone));
        assertEquals(Set.of(here.south()), plan.observedReferences());
    }

    @Test
    void bothClipboardPathsFinishDeferredMasksEvenForOneBlock() {
        var here = new BlockPos(0, 64, 0);
        var stone = Blocks.STONE.defaultBlockState();
        var input = Map.of(here, BlockImage.of(stone));
        var nativeMask = new JsonObject();
        nativeMask.addProperty("shape", "native");
        nativeMask.add("mask", ShapeMask.encode(List.of(here)));
        var positions = JsonParser.parseString("""
                {"positions":[[0,64,0]]}
                """);
        var brush = JsonParser.parseString("""
                {"shape":"brush","brush":"cube","radius":1,"center":[0,64,0]}
                """);

        for (var mask : List.of(positions, brush, nativeMask)) {
            var masks = new JsonArray();
            masks.add(mask);
            var args = new JsonObject();
            args.add("protect", masks);
            args.add("select", masks);
            var stream = new BuildPlan.Import();
            stream.append(input);
            for (var plan : List.of(BuildPlan.imported(input, args), stream.finish(args))) {
                assertTrue(plan.paged());
                var targets = new HashSet<BlockPos>();
                while (plan.nextPage()) {
                    if (plan.hasPage()) {
                        assertFalse(plan.allowsNeighbor(null, here, stone));
                        assertFalse(plan.allowsNeighbor(null, here.above(3), stone));
                        targets.addAll(plan.targets());
                    }
                }
                assertEquals(input.keySet(), targets);
            }
        }
    }
}
