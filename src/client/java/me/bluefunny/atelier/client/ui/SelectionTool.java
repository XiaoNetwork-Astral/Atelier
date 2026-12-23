package me.bluefunny.atelier.client.ui;

import java.util.EnumSet;

import com.moulberry.axiom.ClientEvents;
import com.moulberry.axiom.ContextMenuManager;
import com.moulberry.axiom.buildertools.BuilderTool;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.lwjgl.glfw.GLFW;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.HitResult;

import me.bluefunny.atelier.client.AtelierClient;

/** Axiom owns input dispatch. Atelier's references survive switching tools. */
public final class SelectionTool implements BuilderTool {
    private static int airDistance = 5;
    private static net.minecraft.world.phys.Vec3 dragOrigin;
    private static BlockPos dragGrip;
    private static double distanceAtGrab;

    private record Handle(me.bluefunny.atelier.client.Anchors.Anchor anchor, BlockPos cell,
            boolean move, double distance) {
    }
    private static Handle handle(Minecraft mc) {
        if (mc.player == null || mc.level == null || mc.screen != null || Screen.hasAltDown()
                || !AtelierClient.session().workspace().showRegions())
            return null;
        var anchors = AtelierClient.session().anchors();
        if (anchors.dragging())
            return null;
        var eye = mc.player.getEyePosition();
        var view = mc.player.getViewVector(1f);
        var end = anchors.visibleEnd(eye,
                eye.add(view.scale(AtelierControls.reach(mc))));
        Handle closest = null;
        var hits = anchors.regionsAlong(eye, end);
        for (var a : hits)
            if (anchors.editable(a)) {
                for (var p : java.util.List.of(a.from(), a.to())) {
                    var grip = new net.minecraft.world.phys.AABB(p);
                    var hit = grip.clip(eye, end).orElse(null);
                    if (hit != null && (closest == null || eye.distanceTo(hit) < closest.distance()))
                        closest = new Handle(a, p, false, eye.distanceTo(hit));
                }
            }
        if (closest != null)
            return closest;
        for (var a : hits) {
            if (!anchors.editable(a))
                continue;
            var box = a.bounds().aabb();
            boolean inside = box.contains(eye);
            var point = (inside ? box.clip(end, eye) : box.clip(eye, end)).orElse(null);
            if (point == null)
                continue;
            var cell = BlockPos.containing(point.add(view.scale(inside ? -.001 : .001)));
            if (!a.bounds().contains(cell))
                continue;
            double[] gaps = {Math.abs(point.x - box.minX), Math.abs(point.x - box.maxX), Math.abs(point.y - box.minY),
                    Math.abs(point.y - box.maxY), Math.abs(point.z - box.minZ), Math.abs(point.z - box.maxZ)};
            int edges = 0;
            for (double gap : gaps)
                if (gap < .20)
                    edges++;
            if (edges > 1)
                return new Handle(a, cell, true, eye.distanceTo(point));
        }
        return null;
    }
    static boolean grab(Minecraft mc) {
        dragOrigin = null;
        var h = handle(mc);
        if (h == null || !AtelierClient.session().anchors().beginEdit(h.anchor(), h.cell(), h.move()))
            return false;
        distanceAtGrab = h.distance();
        dragOrigin = mc.player.getEyePosition().add(mc.player.getViewVector(1f).scale(distanceAtGrab));
        dragGrip = h.cell();
        return true;
    }
    static BlockPos target(Minecraft mc) {
        var anchors = AtelierClient.session().anchors();
        if (Screen.hasAltDown())
            anchors.holdAir();
        if (dragOrigin == null || !anchors.editing() || anchors.airDrag())
            return AtelierControls.aim(mc, anchors.airDrag());
        var delta = mc.player.getEyePosition().add(mc.player.getViewVector(1f).scale(distanceAtGrab))
                .subtract(dragOrigin);
        if (AtelierClient.session().anchors().sizing()) {
            if (delta.lengthSqr() < 0.000001)
                return dragGrip;
            return AtelierControls.aim(mc, false);
        }
        return dragGrip.offset((int) Math.round(delta.x), (int) Math.round(delta.y), (int) Math.round(delta.z));
    }
    private static ScreenRectangle hints;

    static void scratchHints(GuiGraphics g, net.minecraft.client.KeyMapping back,
            net.minecraft.client.KeyMapping manage) {
        int width = g.guiWidth(), height = g.guiHeight();
        hint(g, width, height, 0, I18n.get("atelier.scratch.return_hint", back.getTranslatedKeyMessage().getString()));
        hint(g, width, height, 1,
                I18n.get("atelier.scratch.manage_hint", manage.getTranslatedKeyMessage().getString()));
        int stride = Minecraft.getInstance().font.lineHeight + 4;
        hints = new ScreenRectangle(width / 2 - 100, height / 2 + stride - 4, 200, 2 * stride + 4);
    }

    public static ScreenRectangle hintBounds() {
        var mc = Minecraft.getInstance();
        if (mc.options.hideGui)
            return null;
        if (mc.level != null && me.bluefunny.atelier.server.ScratchSpace.isScratch(mc.level.dimension()))
            return mc.screen == null && !mc.options.hideGui ? hints : null;
        return BuilderToolManager.isToolSlotActive() && BuilderToolManager.selectedToolIs(SelectionTool.class)
                && !ContextMenuManager.getInstance().isActive() ? hints : null;
    }

    static int distance() {
        return airDistance;
    }

    static String airKey() {
        var menu = ClientEvents.contextMenuKeyBind;
        if (menu.matches(GLFW.GLFW_KEY_LEFT_ALT, 0))
            return I18n.get("key.keyboard.right.alt");
        if (menu.matches(GLFW.GLFW_KEY_RIGHT_ALT, 0))
            return I18n.get("key.keyboard.left.alt");
        return "Alt";
    }
    public static BlockPos airPreview(Minecraft client) {
        if (client.screen != null || client.player == null || client.level == null
                || ContextMenuManager.getInstance().isActive() || !BuilderToolManager.isToolSlotActive()
                || !BuilderToolManager.selectedToolIs(SelectionTool.class) || !Screen.hasAltDown())
            return null;
        return AtelierControls.aim(client, true);
    }

    public static BlockPos cursorPreview(Minecraft client) {
        if (client.player == null || client.level == null || !active(client))
            return null;
        var target = AtelierControls.aim(client, true);
        if (Screen.hasAltDown())
            return target;
        // Outside the build height there is no solid block to hit.
        return !me.bluefunny.atelier.client.Anchors.selectable(target) && AtelierControls.aim(client, false) == null
                ? target
                : null;
    }

    @Override
    public String getName() {
        return I18n.get("atelier.tool");
    }
    @Override
    public EnumSet<AxiomPermission> requiredPermissions() {
        return EnumSet.of(AxiomPermission.BUILD_SECTION);
    }
    @Override
    public void leftClick(HitResult hit) {
        AtelierControls.corner(false, hit);
    }
    @Override
    public void rightClick(HitResult hit) {
        AtelierControls.corner(true, hit);
    }
    @Override
    public boolean setPos1(BlockPos pos) {
        if (Minecraft.getInstance().options.hideGui || !AtelierControls.inReach(pos))
            return false;
        return AtelierClient.session().anchors().add(pos);
    }
    @Override
    public boolean setPos2(BlockPos pos) {
        return !Minecraft.getInstance().options.hideGui && AtelierControls.inReach(pos)
                && AtelierClient.session().anchors().extend(pos);
    }
    @Override
    public boolean scroll(int amount) {
        return wheel(amount);
    }

    public static boolean active(Minecraft mc) {
        return !mc.options.hideGui && mc.screen == null && BuilderToolManager.isToolSlotActive()
                && BuilderToolManager.selectedToolIs(SelectionTool.class)
                && !ContextMenuManager.getInstance().isActive();
    }
    private static double partial;
    public static boolean wheel(double delta) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || !active(mc))
            return false;
        var anchors = AtelierClient.session().anchors();
        boolean air = Screen.hasAltDown();
        if (!air && !(anchors.dragging() && mc.options.keyAttack.isDown()))
            return false;
        if (partial * delta < 0)
            partial = 0;
        partial += delta;
        int amount = (int) partial;
        partial -= amount;
        if (air)
            airDistance = Math.clamp((long) airDistance + amount, 1, Integer.MAX_VALUE);
        else {
            var v = mc.player.getViewVector(1f);
            Direction axis;
            if (Math.abs(v.y) >= Math.max(Math.abs(v.x), Math.abs(v.z)))
                axis = v.y > 0 ? Direction.UP : Direction.DOWN;
            else if (Math.abs(v.x) >= Math.abs(v.z))
                axis = v.x > 0 ? Direction.EAST : Direction.WEST;
            else
                axis = v.z > 0 ? Direction.SOUTH : Direction.NORTH;
            anchors.scroll(axis, amount);
        }
        return true;
    }
    @Override
    public boolean shouldRenderBlockOutline(BlockPos pos) {
        return !Screen.hasAltDown() && !AtelierClient.session().anchors().airDrag();
    }
    @Override
    public void reset(boolean apply) {
        AtelierClient.session().anchors().finishDrag();
    }
    @Override
    public void renderScreen(GuiGraphics graphics, int width, int height, float tick) {
        var mc = Minecraft.getInstance();
        if (!mc.options.hideGui && mc.level != null
                && !me.bluefunny.atelier.server.ScratchSpace.isScratch(mc.level.dimension()))
            drawHints(graphics, width, height);
    }

    private static void drawHints(GuiGraphics graphics, int width, int height) {
        var mc = Minecraft.getInstance();
        if (mc.screen != null || mc.player == null)
            return;
        var anchors = AtelierClient.session().anchors();
        var cursor = cursorPreview(mc);
        boolean air = cursor != null && Screen.hasAltDown();
        boolean invalid = anchors.rejectedDrag() != null
                || !anchors.dragging() && cursor != null && !me.bluefunny.atelier.client.Anchors.selectable(cursor);
        var point = anchors.dragging() ? null : anchors.extendablePoint();
        // Keep the hints below the selected block when Alt is released.
        float distance = air ? airDistance : 0;
        if (!air && point != null && AtelierClient.session().workspace().showRegions()) {
            var eye = mc.player.getEyePosition();
            var box = point.bounds().aabb();
            if (box.clip(eye, eye.add(mc.player.getViewVector(1f).scale(eye.distanceTo(box.getCenter()) + 1)))
                    .isPresent())
                distance = (float) eye.distanceTo(box.getCenter());
        }
        int clearance = distance > 0
                ? Math.min(Math.max(0, height / 2 - 110), Math.round(height * .85f / distance))
                : 0;
        int hintHeight = height + clearance * 2;
        int row = 0;
        if (invalid)
            hint(graphics, width, hintHeight, row++, I18n.get("atelier.hint.out_of_bounds"));
        if (anchors.dragHints()) {
            inline(graphics, width, hintHeight, row++, I18n.get("atelier.hint.cancel_drag"), mc.options.keyUse);
            if (!air && anchors.sizing())
                hint(graphics, width, hintHeight, row++, I18n.get("atelier.hint.stretch"));
            hint(graphics, width, hintHeight, row++, I18n.get("atelier.hint.alt", airKey()));
        } else {
            var h = handle(mc);
            inline(graphics, width, hintHeight, row++,
                    I18n.get(h != null
                            ? (h.move() ? "atelier.hint.move" : "atelier.hint.endpoint")
                            : "atelier.hint.select"),
                    mc.options.keyAttack);
            if (point != null)
                inline(graphics, width, hintHeight, row++, I18n.get("atelier.hint.extend"), mc.options.keyUse);
            inline(graphics, width, hintHeight, row++, I18n.get("atelier.hint.drag"), mc.options.keyAttack);
            if (!air)
                hint(graphics, width, hintHeight, row++, I18n.get("atelier.hint.alt", airKey()));
        }
        if (air)
            BuilderTool.renderScrollHelp(graphics, width, hintHeight, I18n.get("atelier.hint.air", airDistance), row);
        int heightPerRow = mc.font.lineHeight + 4;
        hints = new ScreenRectangle(width / 2 - 128, hintHeight / 2 + heightPerRow - 4, 256,
                (row + (air ? 1 : 0)) * heightPerRow + 4);
    }

    private static void inline(GuiGraphics g, int width, int height, int row, String text,
            net.minecraft.client.KeyMapping mapping) {
        var key = net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper.getBoundKeyOf(mapping);
        var icon = key.getType() == com.mojang.blaze3d.platform.InputConstants.Type.MOUSE ? switch (key.getValue()) {
            case 0 -> BuilderTool.MOUSE_LEFT;
            case 1 -> BuilderTool.MOUSE_RIGHT;
            case 2 -> BuilderTool.MOUSE_SCROLL;
            default -> null;
        } : null;
        if (icon == null || text.indexOf('|') < 0) {
            hint(g, width, height, row, text.replace("|", "[" + key.getDisplayName().getString() + "]"));
            return;
        }
        var font = Minecraft.getInstance().font;
        String prefix = text.substring(0, text.indexOf('|')), suffix = text.substring(text.indexOf('|') + 1);
        int x = (width - font.width(prefix) - 16 - font.width(suffix)) / 2,
                y = height / 2 + (font.lineHeight + 4) * (row + 1);
        g.drawString(font, prefix, x, y, 0x80ffffff);
        x += font.width(prefix);
        g.blit(net.minecraft.client.renderer.RenderPipelines.GUI_TEXTURED, icon, x, y - 4, 0f, 0f, 16, 16, 16, 16,
                0x80ffffff);
        g.drawString(font, suffix, x + 16, y, 0x80ffffff);
    }

    private static void hint(GuiGraphics g, int width, int height, int row, String text) {
        var font = Minecraft.getInstance().font;
        g.drawString(font, text, (width - font.width(text)) / 2, height / 2 + (font.lineHeight + 4) * (row + 1),
                0x80ffffff);
    }
    @Override
    public void renderWorld(AxiomWorldRenderContext context) {
    }

    public static void drawIcon(GuiGraphics g, int x, int y) {
        g.fill(x + 1, y + 1, x + 15, y + 15, 0xff142938);
        g.renderOutline(x + 3, y + 3, 10, 10, Panel.AQUA);
        g.fill(x + 1, y + 1, x + 6, y + 6, Panel.INK);
        g.fill(x + 10, y + 10, x + 15, y + 15, Panel.AQUA);
        g.fill(x + 7, y + 7, x + 9, y + 9, Panel.INK);
    }
}
