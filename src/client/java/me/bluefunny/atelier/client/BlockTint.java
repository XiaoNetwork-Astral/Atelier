package me.bluefunny.atelier.client;

import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

public final class BlockTint {
    private BlockTint() {
    }

    public static int color(BlockColors colors, BlockState state, int index, ClientLevel level, BlockPos pos) {
        // A model can request a tint that the block does not provide. White preserves the texture.
        var source = colors.getTintSource(state, index);
        return source == null ? -1 : source.colorInWorld(state, level, pos);
    }
}
