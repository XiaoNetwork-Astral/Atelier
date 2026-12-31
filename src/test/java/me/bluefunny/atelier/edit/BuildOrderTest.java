package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Random;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;

class BuildOrderTest {
    @Test
    void aZeroIntervalKeepsLoadBasedPacingUnlessPaceIsExplicit() {
        assertEquals(4096, pace("{}"));
        assertEquals(pace("{}"), pace("{\"interval\":0}"));
        assertEquals(32, pace("{\"interval\":1}"));
        assertEquals(2048, pace("{\"pace\":2048,\"interval\":0}"));
        assertEquals(7, pace("{\"pace\":7,\"interval\":1}"));
    }

    private static int pace(String options) {
        return BuildPlan.pace(JsonParser.parseString(options).getAsJsonObject());
    }

    @Test
    void everyStepInASolidSectionTouchesTheNextIncludingAtBatchBoundaries() {
        for (int sx = -1; sx <= 1; sx++) {
            for (int sz = -1; sz <= 1; sz++) {
                var positions = new ArrayList<BlockPos>();
                for (int i = 0; i < 4096; i++) {
                    positions.add(new BlockPos((sx << 4) + (i & 15), -2032 + (i >> 8), (sz << 4) + (i >> 4 & 15)));
                }

                Collections.shuffle(positions, new Random(21));
                positions.sort(BuildOrder.POSITIONS);
                for (int i = 1; i < positions.size(); i++) {
                    assertEquals(1, positions.get(i).distManhattan(positions.get(i - 1)));
                }
            }
        }
    }

    @Test
    void neighboringSectionsDoNotJumpBackToTheStartOfEachRow() {
        var sections = new ArrayList<BlockPos>();
        for (int x = -3; x < 4; x++) {
            for (int z = -7; z < 6; z++) {
                for (int y = -5; y < 4; y++) {
                    sections.add(new BlockPos(x << 4, y << 4, z << 4));
                }
            }
        }

        Collections.shuffle(sections, new Random(9));
        sections.sort(BuildOrder.POSITIONS);
        for (int i = 1; i < sections.size(); i++) {
            assertEquals(16, sections.get(i).distManhattan(sections.get(i - 1)));
        }
    }
}
