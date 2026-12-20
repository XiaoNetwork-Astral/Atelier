package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Pure vanilla shape functions. No placement, world writes or scheduled updates. */
@Mixin(WallBlock.class)
public interface WallShape {
    @Invoker("connectsTo")
    boolean atelier$connects(BlockState adjacent, boolean sturdy, Direction face);

    @Invoker("updateSides")
    BlockState atelier$sides(BlockState state, boolean north, boolean east, boolean south, boolean west,
            VoxelShape cap);

    @Invoker("shouldRaisePost")
    boolean atelier$post(BlockState state, BlockState above, VoxelShape cap);
}
