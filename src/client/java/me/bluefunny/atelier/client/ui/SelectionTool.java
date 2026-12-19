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
import net.minecraft.world.phys.HitResult;

import me.bluefunny.atelier.client.AtelierClient;

/** Axiom owns input dispatch. Atelier's references survive switching tools. */
public final class SelectionTool implements BuilderTool {
    private static int airDistance = 5;
    private static net.minecraft.world.phys.Vec3 dragOrigin;
    private static BlockPos dragGrip;
    private static double distanceAtGrab;

    private record Handle(me.bluefunny.atelier.client.Anchors.Anchor anchor, BlockPos cell,
            net.minecraft.core.Direction face, boolean move, boolean onGrip, double distance) {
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
        var end = eye.add(view.scale(Math.max(128, mc.options.getEffectiveRenderDistance() * 16)));
        for (var a : anchors.pointedRegions(eye, end)) {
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
            int nearest = 0, edges = 0;
            for (int j = 0; j < 6; j++) {
                if (gaps[j] < gaps[nearest])
                    nearest = j;
                if (gaps[j] < .20)
                    edges++;
            }
            var face = switch (nearest) {
                case 0 -> net.minecraft.core.Direction.WEST;
                case 1 -> net.minecraft.core.Direction.EAST;
                case 2 -> net.minecraft.core.Direction.DOWN;
                case 3 -> net.minecraft.core.Direction.UP;
                case 4 -> net.minecraft.core.Direction.NORTH;
                default -> net.minecraft.core.Direction.SOUTH;
            };
            boolean endpoint = cell.equals(a.from()) || cell.equals(a.to());
            return new Handle(a, cell, face, !endpoint, endpoint || edges > 1, eye.distanceTo(point));
        }
        return null;
    }
    static boolean grab(Minecraft mc) {
        dragOrigin = null;
        var h = handle(mc);
        if (h == null || !h.onGrip() || !AtelierClient.session().anchors().beginEdit(h.anchor(), h.cell(), h.move()))
            return false;
        distanceAtGrab = h.distance();
        dragOrigin = mc.player.getEyePosition().add(mc.player.getViewVector(1f).scale(distanceAtGrab));
        dragGrip = h.cell();
        return true;
    }
    static BlockPos target(Minecraft mc) {
        if (dragOrigin == null || !AtelierClient.session().anchors().editing() || Screen.hasAltDown())
            return AtelierControls.aim(mc, Screen.hasAltDown());
        var delta = mc.player.getEyePosition().add(mc.player.getViewVector(1f).scale(distanceAtGrab))
                .subtract(dragOrigin);
        return dragGrip.offset((int) Math.round(delta.x), (int) Math.round(delta.y), (int) Math.round(delta.z));
    }
    private static ScreenRectangle hints;

    public static ScreenRectangle hintBounds() {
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
        AtelierClient.session().anchors().add(pos);
        return true;
    }
    @Override
    public boolean setPos2(BlockPos pos) {
        return AtelierClient.session().anchors().extend(pos);
    }
    @Override
    public boolean scroll(int amount) {
        var mc = Minecraft.getInstance();
        if (airPreview(mc) == null) {
            var h = handle(mc);
            if (h == null)
                return false;
            AtelierClient.session().anchors().stretch(h.anchor(), h.face(), amount);
            return true;
        }
        airDistance = Math.clamp(airDistance + amount, 1, 32);
        return true;
    }
    @Override
    public boolean shouldRenderBlockOutline(BlockPos pos) {
        return !Screen.hasAltDown();
    }
    @Override
    public void reset(boolean apply) {
        AtelierClient.session().anchors().finishDrag();
    }
    @Override
    public void renderScreen(GuiGraphics graphics, int width, int height, float tick) {
        var mc = Minecraft.getInstance();
        if (!mc.options.hideGui)
            drawHints(graphics, width, height);
    }

    // Axiom's own tool overlay may be skipped with the vanilla HUD.
    static void hiddenHud(GuiGraphics graphics) {
        if (BuilderToolManager.isToolSlotActive() && BuilderToolManager.selectedToolIs(SelectionTool.class)
                && !ContextMenuManager.getInstance().isActive())
            drawHints(graphics, graphics.guiWidth(), graphics.guiHeight());
    }

    private static void drawHints(GuiGraphics graphics, int width, int height) {
        var mc = Minecraft.getInstance();
        if (mc.screen != null || mc.player == null)
            return;
        var anchors = AtelierClient.session().anchors();
        boolean air = airPreview(mc) != null;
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
        if (anchors.dragHints()) {
            hint(graphics, width, hintHeight, row++, I18n.get("atelier.hint.alt", airKey()));
            hint(graphics, width, hintHeight, row++, I18n.get("atelier.hint.ctrl",
                    net.minecraft.network.chat.Component.keybind("key.axiom_atelier.select").getString()));
        } else {
            var h = handle(mc);
            if (h != null)
                hint(graphics, width, hintHeight, row++, I18n.get("atelier.hint.stretch"));
            inline(graphics, width, hintHeight, row++,
                    I18n.get(h != null && h.onGrip()
                            ? (h.move() ? "atelier.hint.move" : "atelier.hint.endpoint")
                            : "atelier.hint.select"),
                    mc.options.keyAttack);
            if (point != null)
                inline(graphics, width, hintHeight, row++, I18n.get("atelier.hint.extend"), mc.options.keyUse);
            inline(graphics, width, hintHeight, row++, I18n.get("atelier.hint.drag"), mc.options.keyAttack);
            if (!air)
                hint(graphics, width, hintHeight, row++, I18n.get("atelier.hint.alt", airKey()));
            var shift = mc.options.keyShift;
            String key = shift.matches(GLFW.GLFW_KEY_LEFT_SHIFT, 0)
                    ? "Shift"
                    : shift.getTranslatedKeyMessage().getString();
            inline(graphics, width, hintHeight, row++, I18n.get("atelier.hint.manage", key), mc.options.keyUse);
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
