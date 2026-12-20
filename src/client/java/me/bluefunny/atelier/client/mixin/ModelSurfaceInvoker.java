package me.bluefunny.atelier.client.mixin;

import java.util.List;

import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.modelling.ModellingTool;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

@Mixin(value = ModellingTool.class, remap = false)
public interface ModelSurfaceInvoker {
    @Invoker("calculate")
    static ChunkedBlockRegion atelier$calculate(int mode, List<List<BlockPos>> grid, BlockState block, boolean hollow,
            int thickness) {
        throw new AssertionError();
    }
}
