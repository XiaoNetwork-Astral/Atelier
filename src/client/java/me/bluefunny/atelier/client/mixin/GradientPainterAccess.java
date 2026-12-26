package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.brush_shapes.BrushShape;
import com.moulberry.axiom.pather.async.AsyncToolPather;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.gradient_painter.GradientPainterTool;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.world.phys.Vec3;

@Mixin(value = GradientPainterTool.class, remap = false)
public interface GradientPainterAccess {
    @Invoker("createToolPather")
    AsyncToolPather atelier$pather(BrushShape shape);

    @Accessor("chunkedBlockRegion")
    ChunkedBlockRegion atelier$output();

    @Accessor("direction")
    void atelier$direction(Vec3 direction);

    @Accessor("pos1")
    void atelier$start(Vec3 from);

    @Accessor("pos2")
    void atelier$end(Vec3 to);
}
