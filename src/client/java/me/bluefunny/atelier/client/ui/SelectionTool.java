package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;
import com.moulberry.axiom.ClientEvents;
import com.moulberry.axiom.ContextMenuManager;
import com.moulberry.axiom.buildertools.BuilderTool;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.server.ScratchSpace;

/** Axiom owns input dispatch. Atelier's references survive switching tools. */
public final class SelectionTool implements BuilderTool {
    private static int airDistance = 5;
    private static Vec3 dragOrigin;
    private static BlockPos dragGrip;
    private static double distanceAtGrab;

    private record Handle(Anchors.Anchor anchor, BlockPos cell,
            boolean move, double distance) {
    }

    private static Handle handle(Minecraft mc) {
        if (mc.player == null || mc.level == null || mc.gui.screen() != null || Minecraft.getInstance().hasAltDown()
                || !AtelierClient.session().workspace().showRegions()) {
            return null;
        }

        var anchors = AtelierClient.session().anchors();
        if (anchors.dragging()) {
            return null;
        }
        var eye = mc.player.getEyePosition();
        var view = mc.player.getViewVector(1f);
        var end = anchors.visibleEnd(eye,
                eye.add(view.scale(AtelierControls.reach(mc))));
        Handle closest = null;
        var hits = anchors.regionsAlong(eye, end);

        for (var a : hits) {
            if (anchors.editable(a)) {
                for (var p : List.of(a.from(), a.to())) {
                    var grip = new AABB(p);
                    var hit = grip.clip(eye, end).orElse(null);
                    if (hit != null && (closest == null || eye.distanceTo(hit) < closest.distance())) {
                        closest = new Handle(a, p, false, eye.distanceTo(hit));
                    }
                }
            }
        }

        if (closest != null) {
            return closest;
        }
        for (var a : hits) {
            if (!anchors.editable(a)) {
                continue;
            }

            var box = a.bounds().aabb();
            boolean inside = box.contains(eye);
            var point = (inside ? box.clip(end, eye) : box.clip(eye, end)).orElse(null);
            if (point == null) {
                continue;
            }

            var cell = BlockPos.containing(point.add(view.scale(inside ? -.001 : .001)));
            if (!a.bounds().contains(cell)) {
                continue;
            }
            double[] gaps = {Math.abs(point.x - box.minX), Math.abs(point.x - box.maxX), Math.abs(point.y - box.minY),
                    Math.abs(point.y - box.maxY), Math.abs(point.z - box.minZ), Math.abs(point.z - box.maxZ)};
            int edges = 0;

            for (double gap : gaps) {
                if (gap < .20) {
                    edges++;
                }
            }

            if (edges > 1) {
                return new Handle(a, cell, true, eye.distanceTo(point));
            }
        }
        return null;
    }

    static boolean grab(Minecraft mc) {
        dragOrigin = null;
        var h = handle(mc);
        if (h == null || !AtelierClient.session().anchors().beginEdit(h.anchor(), h.cell(), h.move())) {
            return false;
        }

        distanceAtGrab = h.distance();
        dragOrigin = mc.player.getEyePosition().add(mc.player.getViewVector(1f).scale(distanceAtGrab));
        dragGrip = h.cell();
        return true;
    }

    static BlockPos target(Minecraft mc) {
        var anchors = AtelierClient.session().anchors();
        if (Minecraft.getInstance().hasAltDown()) {
            anchors.holdAir();
        }

        if (dragOrigin == null || !anchors.editing() || anchors.airDrag()) {
            return AtelierControls.aim(mc, anchors.airDrag());
        }
        var delta = mc.player.getEyePosition().add(mc.player.getViewVector(1f).scale(distanceAtGrab))
                .subtract(dragOrigin);
        if (AtelierClient.session().anchors().sizing()) {
            if (delta.lengthSqr() < 0.000001) {
                return dragGrip;
            }

            return AtelierControls.aim(mc, false);
        }
        return dragGrip.offset((int) Math.round(delta.x), (int) Math.round(delta.y), (int) Math.round(delta.z));
    }

    private static final int AXIOM_HINT = 0x80ffffff;
    private static ScreenRectangle hints;
    private static String feedback;
    private static long feedbackUntil;

    static void feedback(String key) {
        feedback = key;
        feedbackUntil = System.nanoTime() + 1_800_000_000L;
    }

    static void scratchHints(GuiGraphicsExtractor g, KeyMapping back,
            KeyMapping manage, KeyMapping focus) {
        drawHints(g, g.guiWidth(), g.guiHeight(), 0, List.of(
                Hint.text(I18n.get("atelier.scratch.return_hint", back.getTranslatedKeyMessage().getString())),
                Hint.text(I18n.get("atelier.scratch.manage_hint", manage.getTranslatedKeyMessage().getString())),
                Hint.text(I18n.get("atelier.scratch.chat_hint", focus.getTranslatedKeyMessage().getString()))));
    }

    public static ScreenRectangle hintBounds() {
        var mc = Minecraft.getInstance();
        if (mc.gui.hud.isHidden()) {
            return null;
        }

        if (mc.level != null && ScratchSpace.isScratch(mc.level.dimension())) {
            return mc.gui.screen() == null && !mc.gui.hud.isHidden() ? hints : null;
        }
        return BuilderToolManager.isToolSlotActive() && BuilderToolManager.selectedToolIs(SelectionTool.class)
                && !ContextMenuManager.getInstance().isActive() ? hints : null;
    }

    static int distance() {
        return airDistance;
    }

    static String airKey() {
        var menu = ClientEvents.contextMenuKeyBind;
        if (menu.matches(InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_LALT))) {
            return I18n.get("key.keyboard.right.alt");
        }

        if (menu.matches(InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_RALT))) {
            return I18n.get("key.keyboard.left.alt");
        }
        return "Alt";
    }

    public static BlockPos airPreview(Minecraft client) {
        if (client.gui.screen() != null || client.player == null || client.level == null
                || ContextMenuManager.getInstance().isActive() || !BuilderToolManager.isToolSlotActive()
                || !BuilderToolManager.selectedToolIs(SelectionTool.class) || !Minecraft.getInstance().hasAltDown()) {
            return null;
        }

        return AtelierControls.aim(client, true);
    }

    public static BlockPos cursorPreview(Minecraft client) {
        if (client.player == null || client.level == null || !active(client)) {
            return null;
        }
        var target = AtelierControls.aim(client, true);
        if (Minecraft.getInstance().hasAltDown()) {
            return target;
        }
        // Outside the build height there is no solid block to hit.
        return !Anchors.selectable(target) && AtelierControls.aim(client, false) == null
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
        if (Minecraft.getInstance().gui.hud.isHidden() || !AtelierControls.inReach(pos)) {
            return false;
        }

        return AtelierClient.session().anchors().add(pos);
    }

    @Override
    public boolean setPos2(BlockPos pos) {
        return !Minecraft.getInstance().gui.hud.isHidden() && AtelierControls.inReach(pos)
                && AtelierClient.session().anchors().extend(pos);
    }

    @Override
    public boolean scroll(int amount) {
        return wheel(amount);
    }

    public static boolean active(Minecraft mc) {
        return !mc.gui.hud.isHidden() && mc.gui.screen() == null && BuilderToolManager.isToolSlotActive()
                && BuilderToolManager.selectedToolIs(SelectionTool.class)
                && !ContextMenuManager.getInstance().isActive();
    }

    private static double partial;

    public static boolean wheel(double delta) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || !active(mc)) {
            return false;
        }

        var anchors = AtelierClient.session().anchors();
        boolean air = Minecraft.getInstance().hasAltDown();
        if (!air && !(anchors.dragging() && mc.options.keyAttack.isDown())) {
            return false;
        }
        if (partial * delta < 0) {
            partial = 0;
        }

        partial += delta;
        int amount = (int) partial;
        partial -= amount;
        if (air) {
            airDistance = Math.clamp((long) airDistance + amount, 1, Integer.MAX_VALUE);
        } else {
            var v = mc.player.getViewVector(1f);
            Direction axis;
            if (Math.abs(v.y) >= Math.max(Math.abs(v.x), Math.abs(v.z))) {
                axis = v.y > 0 ? Direction.UP : Direction.DOWN;
            } else if (Math.abs(v.x) >= Math.abs(v.z)) {
                axis = v.x > 0 ? Direction.EAST : Direction.WEST;
            } else {
                axis = v.z > 0 ? Direction.SOUTH : Direction.NORTH;
            }

            anchors.scroll(axis, amount);
        }
        return true;
    }

    @Override
    public boolean shouldRenderBlockOutline(BlockPos pos) {
        return !Minecraft.getInstance().hasAltDown() && !AtelierClient.session().anchors().airDrag();
    }

    @Override
    public void reset(boolean apply) {
        feedback = null;
        hints = null;
        AtelierClient.session().anchors().finishDrag();
    }

    @Override
    public void renderScreen(GuiGraphicsExtractor graphics, int width, int height, float tick) {
        var mc = Minecraft.getInstance();
        if (!mc.gui.hud.isHidden() && mc.level != null
                && !ScratchSpace.isScratch(mc.level.dimension())) {
            drawHints(graphics, width, height);
        }
    }

    private static void drawHints(GuiGraphicsExtractor graphics, int width, int height) {
        var mc = Minecraft.getInstance();
        if (mc.gui.screen() != null || mc.player == null) {
            return;
        }

        var anchors = AtelierClient.session().anchors();
        var cursor = cursorPreview(mc);
        boolean air = cursor != null && Minecraft.getInstance().hasAltDown();
        boolean invalid = anchors.rejectedDrag() != null
                || !anchors.dragging() && cursor != null && !Anchors.selectable(cursor);
        var point = anchors.dragging() ? null : anchors.extendablePoint();
        // Keep the hints below the selected block when Alt is released.
        float distance = air ? airDistance : 0;
        if (!air && point != null && AtelierClient.session().workspace().showRegions()) {
            var eye = mc.player.getEyePosition();
            var box = point.bounds().aabb();
            if (box.clip(eye, eye.add(mc.player.getViewVector(1f).scale(eye.distanceTo(box.getCenter()) + 1)))
                    .isPresent()) {
                distance = (float) eye.distanceTo(box.getCenter());
            }
        }

        int clearance = distance > 0
                ? Math.min(Math.max(0, height / 2 - 110), Math.round(height * .85f / distance))
                : 0;
        var help = new ArrayList<Hint>(5);
        if (invalid || feedback != null && System.nanoTime() < feedbackUntil) {
            help.add(new Hint(I18n.get(invalid ? "atelier.hint.out_of_bounds" : feedback), null, "",
                    Panel.alpha(Panel.RED, .8f)));
        }

        if (anchors.dragHints()) {
            help.add(Hint.key("atelier.hint.cancel_drag", mc.options.keyUse));
            if (!air && anchors.sizing()) {
                help.add(Hint.text(I18n.get("atelier.hint.stretch")));
            }

            help.add(Hint.text(I18n.get("atelier.hint.alt", airKey())));
        } else {
            var h = handle(mc);
            help.add(Hint.key(h != null
                    ? (h.move() ? "atelier.hint.move" : "atelier.hint.endpoint")
                    : "atelier.hint.select", mc.options.keyAttack));
            if (point != null) {
                help.add(Hint.key("atelier.hint.extend", mc.options.keyUse));
            }

            help.add(Hint.key("atelier.hint.drag", mc.options.keyAttack));
            if (!air) {
                help.add(Hint.text(I18n.get("atelier.hint.alt", airKey())));
            }
        }

        if (air) {
            help.add(new Hint("", BuilderTool.MOUSE_SCROLL, " " + I18n.get("atelier.hint.air", airDistance),
                    AXIOM_HINT));
        }
        drawHints(graphics, width, height, clearance, help);
    }

    private record Hint(String before, Identifier icon, String after, int color) {
        static Hint text(String value) {
            return new Hint(value, null, "", AXIOM_HINT);
        }

        static Hint key(String name, KeyMapping mapping) {
            var binding = KeyMappingHelper.getBoundKeyOf(mapping);
            var image = binding.getType() == InputConstants.Type.MOUSE
                    ? switch (binding.getValue()) {
                        case InputConstants.MOUSE_BUTTON_LEFT -> BuilderTool.MOUSE_LEFT;
                        case InputConstants.MOUSE_BUTTON_RIGHT -> BuilderTool.MOUSE_RIGHT;
                        case InputConstants.MOUSE_BUTTON_MIDDLE -> BuilderTool.MOUSE_SCROLL;
                        default -> null;
                    }

                    : null;
            String label = I18n.get(name);
            int split = label.indexOf('|');
            if (image == null || split < 0) {
                return text(label.replace("|", "[" + binding.getDisplayName().getString() + "]"));
            }

            return new Hint(label.substring(0, split), image, label.substring(split + 1), AXIOM_HINT);
        }
    }

    private static void drawHints(GuiGraphicsExtractor g, int width, int height, int clearance, List<Hint> rows) {
        Font font = Minecraft.getInstance().font;
        int leading = 0;
        int trailing = 0;
        int widest = 0;
        for (var hint : rows) {
            if (hint.icon == null) {
                widest = Math.max(widest, font.width(hint.before));
            } else {
                leading = Math.max(leading, font.width(hint.before));
                trailing = Math.max(trailing, font.width(hint.after));
            }
        }

        int group = leading + 16 + trailing;
        int w = Math.min(width - 12, Math.max(widest, group) + 16);
        int h = (rows.size() - 1) * 13 + 20;
        int x = (width - w) / 2;
        int y = Math.max(height / 2 + 7, Math.min(height / 2 + clearance + 9, height - 48 - h));
        hints = new ScreenRectangle(x, y, w, h);
        int iconX = Math.max(x + 8, (width - group) / 2) + leading;
        int line = y + 6;

        for (var hint : rows) {
            if (hint.icon == null) {
                String text = Panel.fit(font, hint.before, w - 16);
                g.text(font, text, (width - font.width(text)) / 2, line, hint.color);
            } else {
                g.text(font, hint.before, iconX - font.width(hint.before), line, hint.color);
                g.blit(RenderPipelines.GUI_TEXTURED, hint.icon, iconX, line - 4,
                        0f, 0f, 16, 16, 16, 16, AXIOM_HINT);
                g.text(font, Panel.fit(font, hint.after, x + w - iconX - 24), iconX + 16, line, hint.color);
            }

            line += 13;
        }
    }

    @Override
    public void renderWorld(AxiomWorldRenderContext context) {
    }

    public static void drawIcon(GuiGraphicsExtractor g, int x, int y) {
        g.fill(x + 1, y + 1, x + 15, y + 15, 0xff142938);
        g.outline(x + 3, y + 3, 10, 10, Panel.AQUA);
        g.fill(x + 1, y + 1, x + 6, y + 6, Panel.INK);
        g.fill(x + 10, y + 10, x + 15, y + 15, Panel.AQUA);
        g.fill(x + 7, y + 7, x + 9, y + 9, Panel.INK);
    }
}
