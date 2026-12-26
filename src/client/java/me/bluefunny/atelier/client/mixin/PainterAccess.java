package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.brush_shapes.BrushShape;
import com.moulberry.axiom.pather.async.AsyncToolPather;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.painter.PainterTool;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = PainterTool.class, remap = false)
public interface PainterAccess {
    @Invoker("createToolPather")
    AsyncToolPather atelier$pather(BrushShape shape);

    @Accessor("chunkedBlockRegion")
    ChunkedBlockRegion atelier$output();
}
