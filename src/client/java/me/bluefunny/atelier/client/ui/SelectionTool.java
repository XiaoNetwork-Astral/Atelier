package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import com.moulberry.axiom.ClientEvents;
import com.moulberry.axiom.ContextMenuManager;
import com.moulberry.axiom.buildertools.BuilderTool;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.server.ScratchSpace;

/** Axiom owns input dispatch. Atelier's references survive switching tools. */
public final class SelectionTool implements BuilderTool {
    private static final double EPSILON = .00001;
    private static final double WIRE = .13;
    private static final double NO_HIT = Double.POSITIVE_INFINITY;
    private static final Pointing NO_POINTING = new Pointing(null, null);

    private static int airDistance = 5;
    private static DragGrip grip;

    private record Ray(Vec3 eye, Vec3 view, double limit, BlockPos block) {
        Vec3 at(double distance) {
            return eye.add(view.scale(distance));
        }
    }

    private record Handle(Anchors.Anchor anchor, BlockPos cell, boolean move, double distance) {
    }

    private record DragGrip(BlockPos cell, Vec3 origin, double distance) {
    }

    private record Pointing(Anchors.Anchor anchor, Handle handle) {
    }

    private static boolean worldSelection(Minecraft mc) {
        return mc.player != null && mc.level != null && mc.screen == null && mc.getOverlay() == null
                && !mc.options.hideGui && !ScratchSpace.isScratch(mc.level.dimension())
                && AtelierClient.session().workspace().showRegions();
    }

    private static boolean loaded(Minecraft mc, int x, int z) {
        return mc.level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false) != null;
    }

    static boolean inReach(Minecraft mc, BlockPos pos) {
        if (mc.player == null || mc.level == null) {
            return false;
        }

        int reach = AtelierClient.session().workspace().selectionReach();
        return (reach == 0 || new AABB(pos).distanceToSqr(mc.player.getEyePosition()) <= (double) reach * reach)
                && loaded(mc, pos.getX() >> 4, pos.getZ() >> 4);
    }

    private static double loadedDistance(Minecraft mc, Vec3 eye, Vec3 view, double limit) {
        int x = Mth.floor(view.x == 0 ? eye.x : Math.nextAfter(eye.x, Math.copySign(NO_HIT, view.x))) >> 4;
        int z = Mth.floor(view.z == 0 ? eye.z : Math.nextAfter(eye.z, Math.copySign(NO_HIT, view.z))) >> 4;
        int dx = view.x < 0 ? -1 : 1;
        int dz = view.z < 0 ? -1 : 1;
        double strideX = 16 / Math.abs(view.x);
        double strideZ = 16 / Math.abs(view.z);
        double nextX = view.x == 0 ? NO_HIT : ((x + (dx > 0 ? 1 : 0)) * 16 - eye.x) / view.x;
        double nextZ = view.z == 0 ? NO_HIT : ((z + (dz > 0 ? 1 : 0)) * 16 - eye.z) / view.z;
        double entered = 0;

        // Stop at the first gap instead of treating unsent chunks as empty space.
        while (loaded(mc, x, z)) {
            entered = Math.min(nextX, nextZ);
            if (entered > limit) {
                return limit;
            }
            if (nextX == entered) {
                x += dx;
                nextX += strideX;
            }
            if (nextZ == entered) {
                z += dz;
                nextZ += strideZ;
            }
        }

        // The block clip nudges its endpoint forward.
        return Math.max(0, entered - Math.max(EPSILON, entered * 1e-7));
    }

    private static double boundary(double eye, double view, double min, double max) {
        if (view > 0) {
            return (max - eye) / view;
        }
        if (view < 0) {
            return (min - eye) / view;
        }
        return eye >= min && eye < max ? NO_HIT : 0;
    }

    private static Ray ray(Minecraft mc, double requested) {
        var eye = mc.player.getEyePosition();
        var view = mc.player.getViewVector(1f).normalize();
        var world = mc.level;
        var border = world.getWorldBorder();
        double low = world.getMinBuildHeight();
        double high = world.getMaxBuildHeight();
        int reach = AtelierClient.session().workspace().selectionReach();
        double limit = reach == 0 ? requested : Math.min(requested, reach);
        limit = Math.min(limit, boundary(eye.x, view.x, border.getMinX(), border.getMaxX()));
        limit = Math.min(limit, boundary(eye.y, view.y, low, high));
        limit = Math.min(limit, boundary(eye.z, view.z, border.getMinZ(), border.getMaxZ()));
        if (limit <= 0) {
            return new Ray(eye, view, 0, null);
        }

        limit = loadedDistance(mc, eye, view, limit);
        double start = eye.y < low && view.y > 0
                ? (low - eye.y) / view.y
                : eye.y >= high && view.y < 0 ? (high - eye.y) / view.y : 0;
        if (start >= limit) {
            return new Ray(eye, view, limit, null);
        }

        var end = eye.add(view.scale(limit));
        var hit = world.clip(new ClipContext(start == 0 ? eye : eye.add(view.scale(start)), end,
                ClipContext.Block.OUTLINE, mc.player.isUnderWater() ? ClipContext.Fluid.NONE : ClipContext.Fluid.WATER,
                mc.player));

        BlockPos block = null;
        if (hit.getType() == HitResult.Type.BLOCK) {
            limit = Math.min(limit, eye.distanceTo(hit.getLocation()));
            end = hit.getLocation();
            block = hit.getBlockPos();
        }

        var entity = ProjectileUtil.getEntityHitResult(mc.player, eye, end,
                new AABB(eye, end).inflate(1), e -> !e.isSpectator() && e.isPickable(), limit * limit);
        if (entity != null) {
            double distance = eye.distanceTo(entity.getLocation());
            if (distance < limit || block == null) {
                return new Ray(eye, view, Math.max(0, distance - EPSILON), null);
            }
        }
        return new Ray(eye, view, limit, block);
    }

    private static double near(double eye, double view, double min, double max) {
        if (view == 0) {
            return eye >= min && eye <= max ? -NO_HIT : NO_HIT;
        }
        return ((view > 0 ? min : max) - eye) / view;
    }

    private static double far(double eye, double view, double min, double max) {
        if (view == 0) {
            return eye >= min && eye <= max ? NO_HIT : -NO_HIT;
        }
        return ((view > 0 ? max : min) - eye) / view;
    }

    private static double intersect(Ray ray, double x0, double y0, double z0, double x1, double y1, double z1,
            boolean exit) {
        var eye = ray.eye();
        var view = ray.view();
        double enter = Math.max(0, Math.max(near(eye.x, view.x, x0, x1),
                Math.max(near(eye.y, view.y, y0, y1), near(eye.z, view.z, z0, z1))));
        double leave = Math.min(far(eye.x, view.x, x0, x1),
                Math.min(far(eye.y, view.y, y0, y1), far(eye.z, view.z, z0, z1)));
        double distance = exit ? leave : enter;
        return enter <= leave && distance <= ray.limit() ? distance : NO_HIT;
    }

    private static boolean nearWire(Ray ray, AABB box) {
        return intersect(ray, box.minX - WIRE, box.minY - WIRE, box.minZ - WIRE,
                box.maxX + WIRE, box.maxY + WIRE, box.maxZ + WIRE, false) != NO_HIT;
    }

    private static double wireDepth(double limit, double band, double a, double b, double viewA, double viewB) {
        if (band == NO_HIT) {
            return NO_HIT;
        }

        // Tolerance widens the grip, but a wire behind the obstruction is still not a target.
        double depth = Math.max(0, band + (a - band * viewA) * viewA + (b - band * viewB) * viewB);
        return depth <= limit ? depth : NO_HIT;
    }

    private static double wire(Ray ray, AABB box) {
        var eye = ray.eye();
        var view = ray.view();
        double closest = NO_HIT;
        for (int i = 0; i < 2; i++) {
            double x = i == 0 ? box.minX : box.maxX;
            double y = i == 0 ? box.minY : box.maxY;
            for (int j = 0; j < 2; j++) {
                double ySide = j == 0 ? box.minY : box.maxY;
                double z = j == 0 ? box.minZ : box.maxZ;
                double horizontal = intersect(ray, box.minX, y - WIRE, z - WIRE,
                        box.maxX, y + WIRE, z + WIRE, false);
                double vertical = intersect(ray, x - WIRE, box.minY, z - WIRE,
                        x + WIRE, box.maxY, z + WIRE, false);
                double lateral = intersect(ray, x - WIRE, ySide - WIRE, box.minZ,
                        x + WIRE, ySide + WIRE, box.maxZ, false);
                closest = Math.min(closest, wireDepth(ray.limit(), horizontal, y - eye.y, z - eye.z, view.y, view.z));
                closest = Math.min(closest, wireDepth(ray.limit(), vertical, x - eye.x, z - eye.z, view.x, view.z));
                closest = Math.min(closest, wireDepth(ray.limit(), lateral, x - eye.x, ySide - eye.y, view.x, view.y));
            }
        }
        return closest;
    }

    private static Handle endpoint(Ray ray, Anchors.Anchor anchor, BlockPos cell, Handle chosen) {
        var box = new AABB(cell);
        double distance = nearWire(ray, box) ? wire(ray, box) : NO_HIT;
        if (distance != NO_HIT && (chosen == null || distance < chosen.distance()
                || (distance == chosen.distance() && chosen.move()))) {
            return new Handle(anchor, cell, false, distance);
        }
        return chosen;
    }

    private static Pointing pointing(Ray ray, Anchors anchors, List<Anchors.Anchor> entries, boolean handles) {
        if (ray.limit() <= 0 || entries.isEmpty()) {
            return NO_POINTING;
        }

        Anchors.Anchor outline = null;
        double nearest = NO_HIT;
        Handle handle = null;

        for (var anchor : entries) {
            if (!anchors.shown(anchor)) {
                continue;
            }
            var box = anchor.bounds().aabb();
            boolean inside = box.contains(ray.eye());
            double distance = intersect(ray, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, inside);
            if (distance < nearest) {
                outline = anchor;
                nearest = distance;
            }

            if (!handles || !nearWire(ray, box) || !anchors.editable(anchor)) {
                continue;
            }

            handle = endpoint(ray, anchor, anchor.from(), handle);
            handle = endpoint(ray, anchor, anchor.to(), handle);
            double edge = wire(ray, box);
            if (edge != NO_HIT && (handle == null || edge < handle.distance())) {
                var point = BlockPos.containing(ray.at(edge));
                var min = anchor.bounds().min();
                var max = anchor.bounds().max();
                var cell = new BlockPos(Math.clamp(point.getX(), min.getX(), max.getX()),
                        Math.clamp(point.getY(), min.getY(), max.getY()),
                        Math.clamp(point.getZ(), min.getZ(), max.getZ()));
                handle = new Handle(anchor, cell, true, edge);
            }
        }

        return new Pointing(handle != null ? handle.anchor() : outline, handle);
    }

    public static Anchors.Anchor pointed(Minecraft mc) {
        if (!worldSelection(mc)) {
            return null;
        }

        var anchors = AtelierClient.session().anchors();
        var entries = anchors.entries();
        if (entries.isEmpty()) {
            return null;
        }
        return pointing(ray(mc, NO_HIT), anchors, entries,
                active(mc) && !anchors.dragging() && !Screen.hasAltDown()).anchor();
    }

    static boolean grab(Minecraft mc) {
        grip = null;
        partial = 0;
        var anchors = AtelierClient.session().anchors();
        if (!active(mc) || Screen.hasAltDown() || anchors.dragging()) {
            return false;
        }
        var entries = anchors.entries();
        if (entries.isEmpty()) {
            return false;
        }

        var ray = ray(mc, NO_HIT);
        var handle = pointing(ray, anchors, entries, true).handle();
        if (handle == null || !anchors.beginEdit(handle.anchor(), handle.cell(), handle.move())) {
            return false;
        }

        grip = new DragGrip(handle.cell(), ray.at(handle.distance()), handle.distance());
        return true;
    }

    static BlockPos aim(Minecraft mc, boolean air) {
        if (air) {
            return BlockPos.containing(mc.player.getEyePosition().add(mc.player.getViewVector(1f).scale(airDistance)));
        }
        return ray(mc, NO_HIT).block();
    }

    static BlockPos target(Minecraft mc) {
        var anchors = AtelierClient.session().anchors();
        if (!active(mc)) {
            return null;
        }
        if (Screen.hasAltDown()) {
            anchors.holdAir();
        }
        if (anchors.airDrag()) {
            return aim(mc, true);
        }

        BlockPos point;
        if (grip != null && anchors.editing()) {
            var ray = ray(mc, grip.distance() + EPSILON);
            if (ray.limit() + EPSILON < grip.distance()) {
                return null;
            }
            var delta = ray.at(grip.distance()).subtract(grip.origin());
            point = grip.cell().offset((int) Math.round(delta.x), (int) Math.round(delta.y),
                    (int) Math.round(delta.z));
        } else {
            point = aim(mc, false);
        }
        return point != null && inReach(mc, anchors.dragTarget(point)) ? point : null;
    }

    private static final int AXIOM_HINT = 0x80ffffff;
    private static ScreenRectangle hints;
    private static String feedback;
    private static long feedbackUntil;

    static void feedback(String key) {
        feedback = key;
        feedbackUntil = System.nanoTime() + 1_800_000_000L;
    }

    static void scratchHints(GuiGraphics g, KeyMapping back,
            KeyMapping manage, KeyMapping focus) {
        drawHints(g, g.guiWidth(), g.guiHeight(), 0, List.of(
                Hint.text(I18n.get("atelier.scratch.return_hint", back.getTranslatedKeyMessage().getString())),
                Hint.text(I18n.get("atelier.scratch.manage_hint", manage.getTranslatedKeyMessage().getString())),
                Hint.text(I18n.get("atelier.scratch.chat_hint", focus.getTranslatedKeyMessage().getString()))));
    }

    public static ScreenRectangle hintBounds() {
        var mc = Minecraft.getInstance();
        if (mc.options.hideGui) {
            return null;
        }

        if (mc.level != null && ScratchSpace.isScratch(mc.level.dimension())) {
            return mc.screen == null && !mc.options.hideGui ? hints : null;
        }
        return active(mc) ? hints : null;
    }

    static String airKey() {
        var menu = ClientEvents.contextMenuKeyBind;
        if (menu.matches(GLFW.GLFW_KEY_LEFT_ALT, 0)) {
            return I18n.get("key.keyboard.right.alt");
        }

        if (menu.matches(GLFW.GLFW_KEY_RIGHT_ALT, 0)) {
            return I18n.get("key.keyboard.left.alt");
        }
        return "Alt";
    }

    public static BlockPos cursorPreview(Minecraft client) {
        if (!active(client)) {
            return null;
        }

        var anchors = AtelierClient.session().anchors();
        if (airMode(anchors)) {
            return aim(client, true);
        }
        if (anchors.dragging()) {
            return null;
        }

        var ray = ray(client, NO_HIT);
        if (ray.block() != null) {
            var entries = anchors.entries();
            return entries.isEmpty() || pointing(ray, anchors, entries, true).handle() == null ? ray.block() : null;
        }

        return outsideCursor(client, ray.eye(), ray.view());
    }

    private static BlockPos outsideCursor(Minecraft mc, Vec3 eye, Vec3 view) {
        if (eye.y >= mc.level.getMinBuildHeight() && eye.y < mc.level.getMaxBuildHeight()) {
            return null;
        }
        var pos = BlockPos.containing(eye.add(view));
        return Anchors.selectable(pos) ? null : pos;
    }

    @Override
    public String getName() {
        return I18n.get("atelier.tool");
    }

    @Override
    public EnumSet<AxiomPermission> requiredPermissions() {
        return EnumSet.noneOf(AxiomPermission.class);
    }

    @Override
    public void leftClick(HitResult hit) {
        if (active(Minecraft.getInstance())) {
            AtelierControls.corner(false);
        }
    }

    @Override
    public void rightClick(HitResult hit) {
        if (active(Minecraft.getInstance())) {
            AtelierControls.corner(true);
        }
    }

    @Override
    public boolean setPos1(BlockPos pos) {
        var mc = Minecraft.getInstance();
        return active(mc) && inReach(mc, pos) && AtelierClient.session().anchors().add(pos);
    }

    @Override
    public boolean setPos2(BlockPos pos) {
        var mc = Minecraft.getInstance();
        return active(mc) && inReach(mc, pos) && AtelierClient.session().anchors().extend(pos);
    }

    @Override
    public boolean scroll(int amount) {
        return wheel(amount);
    }

    public static boolean active(Minecraft mc) {
        return worldSelection(mc) && AtelierClient.session().usageAllowed()
                && BuilderToolManager.isToolSlotActive() && BuilderToolManager.selectedToolIs(SelectionTool.class)
                && !ContextMenuManager.getInstance().isActive();
    }

    private enum WheelMode {
        NONE,
        SIZE,
        AIR_CURSOR,
        AIR_DRAG
    }

    private static WheelMode wheelMode = WheelMode.NONE;
    private static boolean wheelAlt;
    private static double partial;

    private static boolean airMode(Anchors anchors) {
        return anchors.dragging() ? anchors.airDrag() : Screen.hasAltDown();
    }

    private static void clearInput() {
        grip = null;
        partial = 0;
        wheelMode = WheelMode.NONE;
        wheelAlt = false;
    }

    static void updateInput(Minecraft mc) {
        if (!active(mc)) {
            clearInput();
            return;
        }

        var anchors = AtelierClient.session().anchors();
        boolean held = anchors.dragging() && mc.options.keyAttack.isDown();
        boolean alt = Screen.hasAltDown();
        if (!held || !anchors.editing()) {
            grip = null;
        }
        if (held && alt) {
            anchors.holdAir();
        }

        WheelMode mode = WheelMode.NONE;
        if (held) {
            mode = anchors.airDrag() ? WheelMode.AIR_DRAG : anchors.sizing() ? WheelMode.SIZE : WheelMode.NONE;
        } else if (alt) {
            mode = WheelMode.AIR_CURSOR;
        }

        if (wheelMode != mode || wheelAlt != alt) {
            partial = 0;
            wheelMode = mode;
            wheelAlt = alt;
        }
    }

    public static boolean wheel(double delta) {
        var mc = Minecraft.getInstance();
        updateInput(mc);
        if (delta == 0 || wheelMode == WheelMode.NONE) {
            return false;
        }

        boolean air = wheelMode != WheelMode.SIZE;
        if (air && (delta < 0 && airDistance == 1 || delta > 0 && airDistance == Integer.MAX_VALUE)) {
            partial = 0;
            return false;
        }
        if (partial * delta < 0) {
            partial = 0;
        }

        double sum = partial + delta;
        int steps = (int) sum;
        partial = sum % 1;
        if (steps == 0) {
            return true;
        }
        if (air) {
            airDistance = Math.clamp((long) airDistance + steps, 1, Integer.MAX_VALUE);
            return true;
        }

        var view = mc.player.getViewVector(1f);
        Direction axis;
        if (Math.abs(view.y) >= Math.max(Math.abs(view.x), Math.abs(view.z))) {
            axis = view.y > 0 ? Direction.UP : Direction.DOWN;
        } else if (Math.abs(view.x) >= Math.abs(view.z)) {
            axis = view.x > 0 ? Direction.EAST : Direction.WEST;
        } else {
            axis = view.z > 0 ? Direction.SOUTH : Direction.NORTH;
        }

        if (AtelierClient.session().anchors().scroll(axis, steps, point -> inReach(mc, point))) {
            return true;
        }
        partial = 0;
        return false;
    }

    @Override
    public boolean shouldRenderBlockOutline(BlockPos pos) {
        return !active(Minecraft.getInstance());
    }

    @Override
    public void reset(boolean apply) {
        feedback = null;
        hints = null;
        clearInput();
        AtelierClient.session().anchors().finishDrag();
    }

    @Override
    public void renderScreen(GuiGraphics graphics, int width, int height, float tick) {
        var mc = Minecraft.getInstance();
        if (mc.level != null && !ScratchSpace.isScratch(mc.level.dimension()) && active(mc)) {
            drawHints(graphics, width, height);
        }
    }

    private static void drawHints(GuiGraphics graphics, int width, int height) {
        var mc = Minecraft.getInstance();
        if (mc.screen != null || mc.player == null) {
            return;
        }

        var anchors = AtelierClient.session().anchors();
        boolean air = airMode(anchors);
        boolean dragging = anchors.dragging();
        var ray = !air && !dragging ? ray(mc, NO_HIT) : null;
        var cursor = air
                ? aim(mc, true)
                : ray == null
                        ? null
                        : ray.block() != null ? ray.block() : outsideCursor(mc, ray.eye(), ray.view());
        boolean valid = Anchors.selectable(cursor);
        String warning = anchors.rejectedDrag() != null
                ? anchors.dragOutOfBounds() ? "atelier.hint.out_of_bounds" : "atelier.hint.selection_blocked"
                : !dragging && cursor != null && !valid ? "atelier.hint.out_of_bounds" : null;
        var point = !dragging && valid ? anchors.extendablePoint() : null;
        float distance = air ? airDistance : 0;
        var handle = ray == null ? null : pointing(ray, anchors, anchors.entries(), true).handle();
        if (handle != null) {
            distance = (float) handle.distance();
        }

        int clearance = distance > 0
                ? Math.min(Math.max(0, height / 2 - 110), Math.round(height * .85f / distance))
                : 0;
        var help = new ArrayList<Hint>(5);
        if (warning != null || feedback != null && System.nanoTime() < feedbackUntil) {
            help.add(new Hint(I18n.get(warning != null ? warning : feedback), null, "", Panel.alpha(Panel.RED, .8f)));
        }

        if (anchors.dragHints()) {
            help.add(Hint.key("atelier.hint.cancel_drag", mc.options.keyUse));
            if (!air && anchors.sizing()) {
                help.add(Hint.text(I18n.get("atelier.hint.stretch")));
            }

            if (!air) {
                help.add(Hint.text(I18n.get("atelier.hint.alt", airKey())));
            }
        } else {
            if (!dragging) {
                if (handle != null) {
                    String subject = handle.anchor().title();
                    if (!handle.move()) {
                        subject += " (" + handle.cell().toShortString() + ")";
                    }
                    help.add(Hint.key(handle.move() ? "atelier.hint.move" : "atelier.hint.endpoint",
                            mc.options.keyAttack).subject(subject));
                } else if (valid) {
                    help.add(Hint.key("atelier.hint.select", mc.options.keyAttack));
                    help.add(Hint.key("atelier.hint.drag", mc.options.keyAttack));
                }
                if (point != null) {
                    help.add(Hint.key("atelier.hint.extend", mc.options.keyUse).subject(point.title()));
                }
            }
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

    private record Hint(String before, ResourceLocation icon, String after, int color) {
        static Hint text(String value) {
            return new Hint(value, null, "", AXIOM_HINT);
        }

        Hint subject(String name) {
            String label = " (" + name + ")";
            return icon == null
                    ? new Hint(before + label, null, after, color)
                    : new Hint(before, icon, after + label, color);
        }

        static Hint key(String name, KeyMapping mapping) {
            var binding = KeyBindingHelper.getBoundKeyOf(mapping);
            var image = binding.getType() == InputConstants.Type.MOUSE
                    ? switch (binding.getValue()) {
                        case 0 -> BuilderTool.MOUSE_LEFT;
                        case 1 -> BuilderTool.MOUSE_RIGHT;
                        case 2 -> BuilderTool.MOUSE_SCROLL;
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

    private static void drawHints(GuiGraphics g, int width, int height, int clearance, List<Hint> rows) {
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
                g.drawString(font, text, (width - font.width(text)) / 2, line, hint.color);
            } else {
                g.drawString(font, hint.before, iconX - font.width(hint.before), line, hint.color);
                RenderSystem.enableBlend();
                g.setColor(1, 1, 1, (AXIOM_HINT >>> 24) / 255f);
                try {
                    g.blit(hint.icon, iconX, line - 4, 0f, 0f, 16, 16, 16, 16);
                } finally {
                    g.setColor(1, 1, 1, 1);
                    RenderSystem.disableBlend();
                }
                g.drawString(font, Panel.fit(font, hint.after, x + w - iconX - 24), iconX + 16, line, hint.color);
            }

            line += 13;
        }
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
