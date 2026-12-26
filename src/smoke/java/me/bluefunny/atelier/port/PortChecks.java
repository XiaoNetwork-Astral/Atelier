package me.bluefunny.atelier.port;

import net.minecraft.core.BlockPos;

final class PortChecks {
    static final BlockPos WEST = new BlockPos(15, 140, 5);
    static final String BUILDER = "PortBuilder";
    static final String OBSERVER = "PortObserver";

    private PortChecks() {
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
