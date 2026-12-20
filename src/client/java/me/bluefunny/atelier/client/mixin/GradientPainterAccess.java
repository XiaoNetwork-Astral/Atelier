package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.brush_shapes.BrushShape;
import com.moulberry.axiom.pather.async.AsyncToolPather;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.gradient_painter.GradientPainterTool;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = GradientPainterTool.class, remap = false)
public interface GradientPainterAccess {
    @Invoker("createToolPather")
    AsyncToolPather atelier$pather(BrushShape shape);
    @Accessor("chunkedBlockRegion")
    ChunkedBlockRegion atelier$output();

    @Accessor("direction")
    void atelier$direction(net.minecraft.world.phys.Vec3 direction);
    @Accessor("pos1")
    void atelier$start(net.minecraft.world.phys.Vec3 from);
    @Accessor("pos2")
    void atelier$end(net.minecraft.world.phys.Vec3 to);
}
