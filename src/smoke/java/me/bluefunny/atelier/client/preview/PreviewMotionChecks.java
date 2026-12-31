package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.Design;
import me.bluefunny.atelier.client.Team;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.network.ProjectionWire;

/** Checks render geometry with explicit times so the assertions are independent of frame rate. */
public final class PreviewMotionChecks {
    private static final long START = 1_000_000_000L;

    private PreviewMotionChecks() {
    }

    private static void blockTints() {
        var client = Minecraft.getInstance();
        var pos = client.player.blockPosition();
        var stone = Blocks.STONE.defaultBlockState();
        var grass = Blocks.GRASS_BLOCK.defaultBlockState();
        require(PreviewRenderer.modelTint(client, stone, pos, 0) == -1
                && PreviewRenderer.modelTint(client, grass, pos, -1) == -1,
                "A missing tint must preserve the model texture");
        int expected = BiomeColors.getAverageGrassColor(client.level, pos);
        require(expected != -1 && PreviewRenderer.modelTint(client, grass, pos, 0) == expected,
                "A registered biome tint was not applied");
    }

    public static void run() {
        blockTints();
        rangeAndCoverage();
        biomeOverview();
        projectionShell();
        restoredStream();
        clippedProjectionShell();
        adjacentLayers();
        surfaceCoverage();
        independentLayers(AtelierClient.session().conversations().active().design(), null);
        stableCallouts();
        progressCallouts();
        resizedCallouts();
        marksChangedFaces();
        stableGrid();
        followsReverseTurn();
        animatesDefaultBatch();
        animatesConfirmedEdits();
        distinguishesSeparatedParts();
    }

    public static void currentAdjustment(Minecraft c, AtelierSession source, AtelierSession other,
            Team.Question question) {
        var book = source.conversations();
        var previous = book.active();
        independentLayers(source.design(), other.design());
        var renderer = new PreviewRenderer(source.anchors(), source.workspace());
        boolean hidden = c.options.hideGui;
        try {
            c.options.hideGui = false;
            book.select(source);
            renderer.selectionAdjustments(source);
            var frame = frames(renderer, c, START);
            require(frame.size() == 1 && frame.getFirst().region() == question.region()
                    && frame.getFirst().original().equals(question.originalBounds().aabb())
                    && frame.getFirst().proposed().equals(question.proposedBounds().aabb()),
                    "The current chat did not show its exact adjustment bounds");

            c.options.hideGui = true;
            require(frames(renderer, c, START).isEmpty(), "Hidden HUD retained an adjustment frame");
            c.options.hideGui = false;
            book.select(other);
            require(frames(renderer, c, START).isEmpty(), "Another conversation's proposal was visible");
            renderer.selectionAdjustments(other);
            book.select(source);
            require(frames(renderer, c, START).isEmpty(), "Switching back replayed a stale frame before refresh");
            renderer.selectionAdjustments(source);
            require(frames(renderer, c, START).size() == 1, "Returning to the requesting chat lost its live proposal");
        } finally {
            c.options.hideGui = hidden;
            book.select(previous);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<RegionOverlay.BoundsPreview> frames(PreviewRenderer renderer, Minecraft c, long now) {
        try {
            var frame = PreviewRenderer.class.getDeclaredMethod("adjustmentFrames", Minecraft.class, long.class);
            frame.setAccessible(true);
            return (List<RegionOverlay.BoundsPreview>) frame.invoke(renderer, c, now);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    public static Runnable adjustment(Anchors anchors, Team.Question question, Team.AdjustmentState decision) {
        try {
            var type = Class.forName(PreviewRenderer.class.getName() + "$AdjustmentMotion");
            var create = type.getDeclaredConstructor(Team.Question.class);
            var frame = type.getDeclaredMethod("frame", long.class);
            var update = type.getDeclaredMethod("update", Anchors.class, List.class, long.class);
            var finished = type.getDeclaredMethod("finished", long.class);
            create.setAccessible(true);
            frame.setAccessible(true);
            update.setAccessible(true);
            finished.setAccessible(true);
            Object motion = create.newInstance(question);

            var opening = (RegionOverlay.BoundsPreview) frame.invoke(motion, START);
            var midway = (RegionOverlay.BoundsPreview) frame.invoke(motion, START + 210_000_000L);
            long waiting = START + 600_000_000L;
            var fullyOpen = (RegionOverlay.BoundsPreview) frame.invoke(motion, waiting);
            require(opening.reveal() == 0 && midway.reveal() > 0 && midway.reveal() < 1
                    && fullyOpen.reveal() == 1 && fullyOpen.actual() == 0
                    && fullyOpen.equals(frame.invoke(motion, waiting + 800_000_000L)),
                    "An unanswered proposal did not expand once and stay still");
            return () -> {
                long settled = START + 1_600_000_000L;
                require(question.adjustmentState() == decision, "Unexpected result for selection adjustment");
                try {
                    boolean visible = (boolean) update.invoke(motion, anchors, List.of(), settled);
                    if (decision == Team.AdjustmentState.INVALID) {
                        require(!visible, "Expired selection adjustment was retained");
                        return;
                    }

                    var start = (RegionOverlay.BoundsPreview) frame.invoke(motion, settled);
                    var middle = (RegionOverlay.BoundsPreview) frame.invoke(motion, settled + 170_000_000L);
                    long endTime = settled + 340_000_000L;
                    var end = (RegionOverlay.BoundsPreview) frame.invoke(motion, endTime);
                    boolean accepted = decision == Team.AdjustmentState.ACCEPTED;
                    require(visible && start.equals(fullyOpen) && (accepted
                            ? middle.reveal() == 1 && middle.actual() > 0 && middle.actual() < 1 && end.actual() == 1
                            : middle.reveal() > 0 && middle.reveal() < 1 && middle.actual() == 0 && end.reveal() == 0)
                            && !(boolean) finished.invoke(motion, settled + 170_000_000L)
                            && (boolean) finished.invoke(motion, endTime),
                            "Selection bounds jumped, failed to retract, or stayed after settling");
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            };
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void projectionShell() {
        var cube = new ArrayList<BlockPos>();
        for (var pos : BlockPos.betweenClosed(BlockPos.ZERO, new BlockPos(15, 15, 15))) {
            cube.add(pos.immutable());
        }
        var packet = window(cube, false);
        packet.addProperty("design", "shell");
        var preview = new Preview();
        preview.apply(packet, START);
        preview.collectNearby(Vec3.ZERO, 128 * 128);
        var section = preview.nearby.getFirst();
        var shell = section.visible(false);
        var center = new BlockPos(7, 8, 9);
        require(shell.size() == 4096 - 14 * 14 * 14 && shell.stream().noneMatch(c -> c.pos.equals(center)),
                "A steady opaque preview still draws its enclosed volume");
        require(section.visible(true).size() == 4096
                && section.visible(true).stream().anyMatch(c -> c.pos.equals(center)),
                "Interaction or layer clipping lost the interior of the design");
        cube.remove(center);
        packet = window(cube, false);
        packet.addProperty("design", "cavity");
        preview.apply(packet, START);
        preview.collectNearby(Vec3.ZERO, 128 * 128);
        var cavity = preview.nearby.getFirst().visible(false);
        for (var face : Direction.values()) {
            require(cavity.stream().anyMatch(c -> c.pos.equals(center.relative(face))),
                    "A hollow design lost an interior face: " + face);
        }
    }

    private static void restoredStream() {
        var session = AtelierClient.session();
        var renderer = new PreviewRenderer(session.anchors(), session.workspace());
        var pos = new BlockPos(3, 12, 7);
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var target = BlockImage.of(Blocks.QUARTZ_BLOCK.defaultBlockState());
        try (var pages = EditPages.store(List.of(new Edit(pos, before, target)))) {
            var constructor = Design.class.getDeclaredConstructor(AtelierSession.class);
            constructor.setAccessible(true);
            var design = constructor.newInstance(session);
            var state = Design.class.getDeclaredField("draft");
            state.setAccessible(true);
            var draft = state.get(design);
            var version = draft.getClass().getDeclaredField("version");
            version.setAccessible(true);
            version.set(draft, "draft");
            var attach = Design.class.getDeclaredMethod("renderer", BiConsumer.class);
            attach.setAccessible(true);
            attach.invoke(design, (BiConsumer<JsonObject, Design>) renderer::receive);
            var begin = Design.class.getDeclaredMethod("beginRestore");
            begin.setAccessible(true);
            var end = Design.class.getDeclaredMethod("endRestore");
            end.setAccessible(true);
            var receive = Design.class.getDeclaredMethod("receive", JsonObject.class);
            receive.setAccessible(true);
            var previews = PreviewRenderer.class.getDeclaredField("previews");
            previews.setAccessible(true);
            var displayed = (Map<?, ?>) previews.get(renderer);

            var manifest = new JsonObject();
            manifest.addProperty("action", "action");
            manifest.addProperty("design", "draft");
            manifest.addProperty("stream", 1L);
            manifest.addProperty("phase", "preview");
            manifest.addProperty("planned", 1);
            manifest.add("heights", new JsonArray());
            var page = pages.pages().getFirst();
            var detail = manifest.deepCopy();
            detail.remove("heights");
            detail.addProperty("section", page.section());
            detail.addProperty("runs", ProjectionWire.encode(pages, page));
            String section = "action/" + page.section();

            begin.invoke(design);
            receive.invoke(design, manifest);
            end.invoke(design);
            receive.invoke(design, detail);
            require(displayed.containsKey(section), "Initial stream did not display");

            renderer.clear();
            var wrong = manifest.deepCopy();
            wrong.addProperty("stream", 2L);
            receive.invoke(design, wrong);
            receive.invoke(design, detail);
            require(displayed.isEmpty(), "A different revision restored an idle projection");

            receive.invoke(design, manifest);
            receive.invoke(design, detail);
            require(displayed.get(section) instanceof Preview restored && restored.cells.size() == 1
                    && restored.cells.getFirst().pos.equals(pos) && restored.cells.getFirst().state == target.state(),
                    "The recovered stream's real geometry did not reach the renderer");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void clippedProjectionShell() {
        var cut = solidPreview("cut", new BlockPos(0, -16, 0), new BlockPos(15, 15, 15));
        var untouched = solidPreview("untouched", new BlockPos(32, 0, 0), new BlockPos(47, 15, 15));
        var lower = sectionAt(cut, new BlockPos(7, -1, 8));
        var upper = sectionAt(cut, new BlockPos(7, 5, 8));
        var unrelated = untouched.sections().getFirst();
        var views = List.of(cut, untouched);
        var layers = new ProjectionLayers();
        layers.update(List.of(), views, START);
        var layer = cut.cells.getFirst().layer;
        var sliceTop = new BlockPos(7, 5, 8);
        var lowerInterior = new BlockPos(7, -9, 8);
        layer.step(-10, Vec3.ZERO, START);
        long settled = START + 1_000_000_000L;
        layers.update(List.of(), views, settled);
        require(layers.selection(upper, false).stream().anyMatch(c -> c.pos.equals(sliceTop)
                && (layers.hiddenFaces(c) & 1 << Direction.UP.ordinal()) == 0),
                "A cut did not select and uncover the interior");
        require(layers.selection(lower, false).stream().noneMatch(c -> c.pos.equals(lowerInterior))
                && layers.selection(unrelated, false).size() == 4096 - 14 * 14 * 14,
                "A cut made an unaffected section or draft traverse enclosed cells");

        layer.step(-6, Vec3.ZERO, settled);
        settled += 1_000_000_000L;
        layers.update(List.of(), views, settled);
        var boundary = new BlockPos(7, -1, 8);
        require(layers.selection(lower, false).stream().anyMatch(c -> c.pos.equals(boundary)
                && (layers.hiddenFaces(c) & 1 << Direction.UP.ordinal()) == 0),
                "A cut on a section boundary left its lower face hidden");
        require(layers.selection(upper, false).size() < 4096 && layers.selection(unrelated, true).size() == 4096,
                "Hidden sections were expanded or ray selection could not access the interior");
    }

    private static void adjacentLayers() {
        var preview = solidPreview("seam", BlockPos.ZERO, new BlockPos(31, 15, 15));
        var anchor = new Anchors.Anchor(1, new BlockPos(16, 0, 0), new BlockPos(31, 15, 15),
                true, "", 1, false, "minecraft:overworld");
        var exposed = new BlockPos(15, 9, 8);
        var occluded = exposed.below();
        var west = sectionAt(preview, exposed);
        var east = sectionAt(preview, exposed.east());
        var layers = new ProjectionLayers();
        var anchors = List.of(anchor);
        var views = List.of(preview);
        layers.update(anchors, views, START);
        var clipped = east.cells.getFirst().layer;
        int face = 1 << Direction.EAST.ordinal();
        require(layers.selection(west, false).stream().noneMatch(c -> c.pos.equals(exposed)),
                "A solid seam was not culled before the cut");
        clipped.step(-7, new Vec3(16, 0, 0), START);
        long settled = START + 1_000_000_000L;
        layers.update(anchors, views, settled);
        var selected = layers.selection(west, false);
        require(selected.stream().anyMatch(c -> c.pos.equals(exposed)
                && (layers.hiddenFaces(c) & face) == 0),
                "A cut failed to expose its uncut neighbor across a section boundary");
        require(selected.stream().anyMatch(c -> c.pos.equals(occluded)
                && (layers.hiddenFaces(c) & face) != 0),
                "The seam exposed a face still occluded by the adjacent layer");
        clipped.step(0, new Vec3(16, 0, 0), settled);
        layers.update(anchors, views, settled + 1_000_000_000L);
        require(layers.selection(west, false).stream().noneMatch(c -> c.pos.equals(exposed)),
                "A restored seam did not return to the shell");
    }

    private static Preview solidPreview(String id, BlockPos from, BlockPos to) {
        var cells = new ArrayList<BlockPos>();
        BlockPos.betweenClosed(from, to).forEach(pos -> cells.add(pos.immutable()));
        var packet = window(cells, false);
        packet.addProperty("design", id);
        var preview = new Preview();
        preview.apply(packet, START);
        return preview;
    }

    private static Preview.Section sectionAt(Preview preview, BlockPos point) {
        var center = Vec3.atCenterOf(point);
        return preview.sections().stream().filter(section -> section.bounds.contains(center)).findFirst().orElseThrow();
    }

    private static void independentLayers(Design activeDesign, Design other) {
        var packet = window(List.of(BlockPos.ZERO, BlockPos.ZERO.above()), false);
        packet.addProperty("design", "two-layers");
        var first = new Preview();
        first.design = activeDesign;
        first.apply(packet, START);
        var second = new Preview();
        second.design = other;
        second.apply(packet, START);
        var anchors = new Anchors().entries();
        var layers = new ProjectionLayers();
        var views = List.of(first, second);
        layers.update(anchors, views, START);
        var a = first.cells.getFirst().layer;
        var b = second.cells.getFirst().layer;
        a.step(-1, Vec3.ZERO, START);
        b.step(-1, Vec3.ZERO, START);
        layers.update(anchors, views, START + 1_000_000_000L);
        require(a.ceiling == 1 && b.ceiling == 1, "Cannot isolate overlapping cuts");
        layers.step(activeDesign, 0, new Vec3(2048, 2, 2048));
        layers.update(anchors, views, START + 2_000_000_000L);
        require(a.ceiling == Double.POSITIVE_INFINITY && b.ceiling == 1,
                "Restoring a design from afar also restored a different projection");
    }

    private static void rangeAndCoverage() {
        Preview preview = new Preview();
        preview.apply(window(List.of(new BlockPos(455, 230, 0), new BlockPos(528, 100, 0)), true), START);
        int far = ProjectionRange.blocks(32);
        preview.collectNearby(Vec3.ZERO, far * far);
        require(preview.nearby.size() == 1 && preview.nearby.getFirst().cells.getFirst().pos.getX() == 455,
                "32 chunks must include distant, tall previews and still cull beyond 512");
        preview.collectNearby(Vec3.ZERO, 128 * 128);
        require(preview.nearby.isEmpty(), "Reducing view distance retained a distant preview");
        var mask = new BitSet();
        mask.set(0, 4096);
        mask.clear(128);
        var removed = new BitSet();
        removed.set(60, 76);
        var json = new JsonObject();
        json.addProperty("section", 0L);
        json.addProperty("coverage", Base64.getEncoder().encodeToString(mask.toByteArray()));
        json.addProperty("removed", Base64.getEncoder().encodeToString(removed.toByteArray()));

        var merged = new ProjectionCoverage(json);
        merged.partition(List.of());
        for (var part : merged.parts) {
            for (var box : part.boxes()) {
                for (var pos : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ),
                        BlockPos.containing(box.maxX - 1, box.maxY - 1, box.maxZ - 1))) {
                    int slot = SectionPos.sectionRelativePos(pos);
                    require(mask.get(slot) && part.removal == removed.get(slot), "Merged across a gap or removal");
                    mask.clear(slot);
                }
            }
        }

        require(mask.isEmpty() && merged.parts.stream().mapToInt(part -> part.boxes().size()).sum() < 24,
                "Missing or fragmented distant projection");
        var inner = new Anchors.Anchor(2, new BlockPos(0, 2, 3), new BlockPos(9, 10, 6),
                true, "", 2, false, "minecraft:overworld");
        var outer = new Anchors.Anchor(1, BlockPos.ZERO, new BlockPos(20, 20, 20),
                true, "", 1, false, "minecraft:overworld");
        merged.partition(List.of(inner, outer));
        var innerBounds = inner.bounds();

        for (var part : merged.parts) {
            for (var box : part.boxes()) {
                for (var pos : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ),
                        BlockPos.containing(box.maxX - 1, box.maxY - 1, box.maxZ - 1))) {
                    int slot = SectionPos.sectionRelativePos(pos);
                    require(!mask.get(slot) && slot != 128 && part.removal == removed.get(slot)
                            && part.owner == (innerBounds.contains(pos) ? inner : outer),
                            "Repartitioning lost a gap, removal or selection boundary");
                    mask.set(slot);
                }
            }
        }

        require(mask.cardinality() == 4095, "Repartitioning dropped covered blocks");
    }

    private static void surfaceCoverage() {
        var mask = new BitSet();
        var random = new Random(37);
        int[] shift = {8, 0, 4};
        for (int sample = 0; sample < 10; sample++) {
            for (int i = 0; i < 4096; i++) {
                mask.set(i, random.nextInt(9) < sample);
            }

            for (int axis = 0; axis < 3; axis++) {
                for (boolean high : new boolean[]{false, true}) {
                    int[] seen = new int[256];
                    Arrays.fill(seen, -1);
                    var faces = ProjectionSurface.merge(mask, axis, high);
                    if (sample == 9) {
                        require(faces.length == 1, "Solid plane did not merge");
                    }

                    for (int rect : faces) {
                        for (int u = 0; u <= (rect >> 8 & 15); u++) {
                            for (int v = 0; v <= (rect >> 12 & 15); v++) {
                                int i = (rect & 255) + u + 16 * v;
                                require(seen[i] == -1, "Overlapping surface");
                                seen[i] = (rect >>> 16) - (high ? 1 : 0);
                            }
                        }
                    }

                    for (int i = 0; i < 256; i++) {
                        int base = (i & 15) << shift[(axis + 1) % 3] | (i >>> 4) << shift[(axis + 2) % 3];
                        int expected = -1;
                        for (int j = 0; j < 16; j++) {
                            int depth = high ? 15 - j : j;
                            if (mask.get(base | depth << shift[axis])) {
                                expected = depth;
                                break;
                            }
                        }

                        require(seen[i] == expected, "A distant face filled a gap or hid the first edited block");
                    }
                }
            }
        }
    }

    private static void biomeOverview() {
        var origin = new BlockPos(-16, 64, 16);
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()).withBiome(Biomes.PLAINS), 1L);
        var stone = new ObservedBlock(BlockImage.of(Blocks.STONE.defaultBlockState()).withBiome(Biomes.PLAINS), 1L);
        var door = BlockImage.of(Blocks.OAK_DOOR.defaultBlockState());
        var guard = origin.offset(3, 0, 3);
        var removal = origin.east(8);
        var removalAndPaint = removal.south();
        var placementAndPaint = removal.south(2);
        var input = new ArrayList<Edit>();
        var paint = new BitSet();
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 9; z++) {
                var pos = origin.offset(x, 0, z);
                if (!pos.equals(guard)) {
                    var before = (x + z) % 2 == 0 ? air : stone;
                    input.add(new Edit(pos, before, before.image().withBiome(Biomes.DESERT)));
                    paint.set(SectionPos.sectionRelativePos(pos));
                }
            }
        }
        input.add(new Edit(guard, new ObservedBlock(door, 1L), door));
        input.add(new Edit(removal, stone, air.image()));
        input.add(new Edit(removalAndPaint, stone, air.image().withBiome(Biomes.DESERT)));
        input.add(new Edit(placementAndPaint, air, stone.image().withBiome(Biomes.DESERT)));

        var event = new JsonObject();
        try (var edits = EditPages.store(input)) {
            var page = edits.pages().getFirst();
            event.addProperty("section", page.section());
            ProjectionWire.overview(event, edits, page);
        }
        var coverage = new ProjectionCoverage(event);
        coverage.partition(List.of());
        var surface = new BitSet();
        for (var part : coverage.parts) {
            if (!part.biomeOnly) {
                continue;
            }
            for (int rect : ProjectionSurface.merge(part.mask, 1, true)) {
                require(rect >>> 16 == 1, "Biome overview surface used the wrong height");
                for (int dz = 0; dz <= (rect >> 8 & 15); dz++) {
                    for (int dx = 0; dx <= (rect >> 12 & 15); dx++) {
                        int local = ((rect >> 4 & 15) + dx) << 8 | ((rect & 15) + dz) << 4;
                        require(!surface.get(local), "Biome overview surface overlapped itself");
                        surface.set(local);
                    }
                }
            }
        }
        require(surface.equals(paint), "Distant biome overview filled a guard hole or lost painted cells");

        var inner = new Anchors.Anchor(1, origin, origin.offset(3, 0, 8), true, "", 1, false, "minecraft:overworld");
        coverage.partition(List.of(inner));
        var innerBounds = inner.bounds();
        var seen = new BitSet();
        for (var part : coverage.parts) {
            for (var box : part.boxes()) {
                for (var pos : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ),
                        BlockPos.containing(box.maxX - 1, box.maxY - 1, box.maxZ - 1))) {
                    int local = SectionPos.sectionRelativePos(pos);
                    boolean removed = pos.equals(removal) || pos.equals(removalAndPaint);
                    require(!seen.get(local) && part.biomeOnly == paint.get(local) && part.removal == removed
                            && (paint.get(local) || removed || pos.equals(placementAndPaint))
                            && part.owner == (innerBounds.contains(pos) ? inner : null),
                            "Overview merged across an edit kind, guard hole or selection boundary");
                    seen.set(local);
                }
            }
        }
        require(seen.cardinality() == paint.cardinality() + 3, "Overview boxes lost displayed edits");
    }

    private static void progressCallouts() {
        var client = Minecraft.getInstance();
        var window = client.getWindow();
        int w = window.getGuiScaledWidth();
        int h = window.getGuiScaledHeight();
        var notices = AtelierClient.session().workspace().notices();
        var progress = notices.progress();
        try {
            var task = new JsonObject();
            task.addProperty("personal", true);
            task.addProperty("phase", "running");
            task.addProperty("planned", 1000000);
            task.addProperty("processed", 750000);
            for (int i = 0; i < 5; i++) {
                task.addProperty("action", "hover-task-" + i);
                progress.receive(task, System.nanoTime());
            }
            var stack = notices.hudBounds(w);
            require(stack != null && stack.width() >= 192 && stack.height() >= 3 * 32 + 16,
                    "Selection cards could cover the three active tasks or the additional-task count: " + stack);
            var reserved = new RegionCallout.Rect(stack.left(), stack.top(), stack.width(), stack.height());
            var crosshair = new RegionCallout.Rect(w / 2 - 20, h / 2 - 18, 40, 36);
            var card = new RegionCallout();
            float[] target = {.5f, .5f, .5f, .5f};
            var position = card.place(w, h, 86, 54, crosshair, List.of(reserved), null, target, START);
            require(position != null && !position.overlaps(reserved) && !position.overlaps(crosshair),
                    "Selection callout blocked progress or aiming while a free slot remained");
        } finally {
            for (int i = 0; i < 5; i++) {
                progress.dismiss("hover-task-" + i);
            }
        }
    }

    private static void resizedCallouts() {
        var card = new RegionCallout();
        var crosshair = new RegionCallout.Rect(300, 137, 40, 36);
        var progress = new RegionCallout.Rect(442, 6, 192, 112);
        var reserved = List.of(progress);
        float[] target = {.495f, .505f, .45f, .55f};
        var before = card.place(640, 310, 86, 62, crosshair, reserved, null, target, START);
        require(before != null && !before.overlaps(progress)
                && new RegionCallout.Rect(before.x(), before.y(), 160, 62).overlaps(progress),
                "Expected a short title just outside the construction area");
        var after = card.place(640, 310, 160, 62, crosshair, reserved, null, target, START + 16_000_000L);
        require(after != null && after.w() == 160 && !after.overlaps(progress) && !after.overlaps(crosshair),
                "A renamed selection reused its old footprint over the construction area");
        var taller = card.place(640, 310, 160, 84, crosshair, reserved, null, target, START + 32_000_000L);
        require(taller != null && taller.h() == 84 && !taller.overlaps(progress) && !taller.overlaps(crosshair),
                "Additional selection details reused the previous height");
    }

    private static void stableCallouts() {
        var first = new RegionCallout();
        var second = new RegionCallout();
        var crosshair = new RegionCallout.Rect(380, 207, 40, 36);
        var left = new RegionCallout.Rect(0, 0, 370, 450);
        var right = new RegionCallout.Rect(430, 0, 370, 450);
        float[] bounds = {.4f, .6f, .2f, .8f};

        for (int i = 0; i < 45; i++) {
            // Alternating obstacles should not flip the cards. A sustained change should.
            long now = START + i * 16_000_000L;
            var panel = i >= 18 || i % 2 == 1 ? right : left;
            var a = first.place(800, 450, 120, 63, crosshair, List.of(), panel, bounds, now);
            var b = second.place(800, 450, 120, 63, crosshair, List.of(a), panel, bounds, now);
            require(!a.overlaps(b), "Callouts competed for the same slot");
            if (i < 18) {
                require(a.x() >= 400 && b.x() >= 400, "Transient obstruction flipped callouts");
            }

            if (i == 44) {
                require(a.x() < 400 && b.x() < 400, "Callouts did not move after a sustained change");
            }
        }
    }

    private static void marksChangedFaces() {
        var original = new AABB(4, 1, -5, 10, 7, -1);
        var proposed = new AABB(2, 1, -5, 12, 7, -2);
        var partial = new AABB(3, 1, -5, 11, 7, -1.5);
        var guides = new ArrayList<PreviewGeometry.Guide>();
        PreviewGeometry.adjustmentGuides(original, partial, original, proposed, 1, guides);
        require(guides.size() == 3, "Resize marked unchanged faces or missed an affected face");
        require(guides.stream().anyMatch(g -> g.axis() == 0 && g.from().x == 4 && g.to().x == 3 && g.blocks() == 2)
                && guides.stream().anyMatch(g -> g.axis() == 0 && g.from().x == 10 && g.to().x == 11 && g.blocks() == 2)
                && guides.stream().anyMatch(g -> g.axis() == 2 && g.from().z == -1 && g.to().z == -1.5
                        && g.blocks() == -1),
                "Resize arrows lost direction or used the partial frame's distance instead of the requested blocks");
    }

    private static void stableGrid() {
        var box = new AABB(-20.014, -2.014, 3.986, 20.014, 7.014, 53.014);
        var west = box.move(.04, 0, 0);
        var east = box.move(-.04, 0, 0);
        float westAlpha = gridAlpha(west, Direction.Axis.X, west.minX, Double.NaN);
        float eastAlpha = gridAlpha(east, Direction.Axis.X, east.maxX, Double.NaN);
        require(westAlpha > 0 && westAlpha < .1f && eastAlpha == westAlpha
                && gridAlpha(west, Direction.Axis.X, west.maxX, Double.NaN) == 0
                && gridAlpha(east, Direction.Axis.X, east.minX, Double.NaN) == 0
                && gridAlpha(box, Direction.Axis.X, box.minX, Double.NaN) == 0
                && gridAlpha(box, Direction.Axis.Z, box.minZ, Double.NaN) > .9f,
                "A midpoint crossing flipped an opaque grid or faded its unchanged entry face");

        var edge = box.move(0, 0, -box.minZ);
        var shallow = edge.move(0, 0, -.04);
        var inside = edge.move(0, 0, -1);
        float shallowAlpha = gridAlpha(shallow, Direction.Axis.Z, shallow.maxZ, Double.NaN);
        require(gridAlpha(edge, Direction.Axis.Z, edge.maxZ, Double.NaN) == 0
                && shallowAlpha > 0 && shallowAlpha < .1f
                && gridAlpha(inside, Direction.Axis.Z, inside.maxZ, Double.NaN) > .9f,
                "The far grid snapped on at entry or never appeared inside");

        var limit = edge.move(0, 0, 512.75);
        var beyond = limit.move(0, 0, .5);
        float limitAlpha = gridAlpha(limit, Direction.Axis.Z, limit.minZ, Double.NaN);
        require(limitAlpha > 0 && limitAlpha < .1f
                && gridAlpha(beyond, Direction.Axis.Z, beyond.minZ, Double.NaN) == 0,
                "The range cutoff retained a grid beyond the viewport or dropped it at full opacity");

        for (int step : new int[]{1, 2}) {
            var near = new AABB(-2.014, -2.014, 128 * step - .25, 8.014, 7.014, 128 * step + 8);
            var far = near.move(0, 0, .5);
            int fine = step - 2;
            int major = 2 * step - 2;
            float fineAlpha = gridAlpha(near, Direction.Axis.Z, near.minZ, fine);
            float majorAlpha = gridAlpha(near, Direction.Axis.Z, near.minZ, major);
            require(fineAlpha > 0 && fineAlpha < majorAlpha * .04f
                    && gridAlpha(far, Direction.Axis.Z, far.minZ, fine) == 0
                    && majorAlpha > .6f
                    && Math.abs(majorAlpha - gridAlpha(far, Direction.Axis.Z, far.minZ, major)) < .01f,
                    "LOD " + step + " changed the coarse lattice or abruptly dropped the fine lines");
        }
    }

    private static float gridAlpha(AABB box, Direction.Axis normal, double plane, double tile) {
        var out = new GridAlpha(normal, (float) plane, tile);
        PreviewGeometry.grid(new PoseStack(), out, box, 512, 1, 1, 1, 1);
        return out.alpha;
    }

    private static final class GridAlpha implements VertexConsumer {
        private final Direction.Axis normal;
        private final float plane;
        private final double tile;
        private boolean second;
        private boolean firstMatches;
        private boolean vertexMatches;
        private float alpha;

        private GridAlpha(Direction.Axis normal, float plane, double tile) {
            this.normal = normal;
            this.plane = plane;
            this.tile = tile;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            float coordinate = switch (normal) {
                case X -> x;
                case Y -> y;
                case Z -> z;
            };
            vertexMatches = coordinate == plane && (Double.isNaN(tile) || Math.abs(x - tile) < .0001);
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            // Both endpoints must lie on this plane; an orthogonal line can meet it at one corner.
            if (!second) {
                firstMatches = vertexMatches;
            } else if (firstMatches && vertexMatches) {
                alpha = Math.max(alpha, a / 255f);
            }
            second = !second;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            throw new AssertionError("Unexpected grid texture coordinates");
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            throw new AssertionError("Unexpected grid overlay coordinates");
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            throw new AssertionError("Unexpected grid lightmap coordinates");
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }
    }

    private static void followsReverseTurn() {
        Preview preview = new Preview();
        List<BlockPos> cells = List.of(new BlockPos(4, 150, 1), new BlockPos(3, 150, 1), new BlockPos(2, 150, 1),
                new BlockPos(2, 150, 0));
        preview.apply(window(cells, true), START);
        preview.collectNearby(new Vec3(3, 150, 1), 128 * 128);
        var visible = preview.nearby.getFirst().cells;
        require(preview.reveal(START) == 0 && preview.reveal(START + 100_000_000L) < visible.get(2).distance
                && preview.reveal(START + 204_000_000L) > visible.getLast().distance, "Wrong sweep timing");
        require(visible.getFirst().enter == Direction.WEST && visible.get(2).exit == Direction.NORTH,
                "Reverse sweep cut across a turn");
        AABB part = PreviewGeometry.slice(new AABB(cells.getFirst()), Direction.WEST, 0, 0.25);
        require(part.minX == 4.75 && part.maxX == 5 && part.getXsize() == 0.25,
                "Partial selection did not grow inward from the entry face");
    }

    private static void animatesDefaultBatch() {
        var effects = new ConstructionEffects();
        var column = new ArrayList<BlockPos>();
        for (int y = 153; y <= 166; y++) {
            column.add(new BlockPos(0, y, 4));
        }

        effects.receive(window(column, false).getAsJsonArray("cells"), START);
        effects.advance(START, Vec3.ZERO, c -> true, c -> false);
        require(effects.size() == 0, "Animated before the client observed the edit");
        var cells = new LinkedHashSet<Integer>();
        for (int ms = 0; ms <= 1100; ms += 10) {
            effects.advance(START + (130L + ms) * 1_000_000L, Vec3.ZERO, c -> true, c -> true);
            int elapsed = ms;
            effects.visit((cell, time) -> {
                require(time >= 0 && time < 1 && !cell.removal() && !cell.adjustment(),
                        "Unexpected placement animation");
                if (elapsed == 500) {
                    require(time > 0.5 && time < .91, "Playback accelerated");
                }

                cells.add(cell.index);
            });
            if (ms == 90) {
                require(cells.contains(0) && !cells.contains(13), "Column did not sweep in order");
            }

            if (ms == 500) {
                require(effects.size() == 14, "Truncated the lifetime of confirmed placements");
            }
        }
        require(new ArrayList<>(cells).equals(IntStream.range(0, 14).boxed().toList()),
                "Lost placement or wrong sweep direction");
        require(effects.size() == 0, "Material overlay outlived confirmed placements");
    }

    private static void animatesConfirmedEdits() {
        var effects = new ConstructionEffects();
        var points = window(List.of(BlockPos.ZERO, BlockPos.ZERO.above(), BlockPos.ZERO.below()), false)
                .getAsJsonArray("cells");
        points.get(1).getAsJsonArray().add(true);
        points.get(0).getAsJsonArray().set(3,
                new JsonPrimitive(Block.getId(Blocks.AIR.defaultBlockState())));
        effects.receive(points, START);
        require(!effects.isEmpty(), "Pending edits would be skipped by an idle render pass");
        effects.advance(START, Vec3.ZERO, c -> c.index != 2, c -> true);
        effects.advance(START + 120_000_000L, Vec3.ZERO, c -> true, c -> true);
        var cells = new ArrayList<Preview.Cell>();
        effects.visit((cell, time) -> cells.add(cell));
        require(cells.size() == 2 && cells.getFirst().removal() && cells.getLast().adjustment(),
                "Lost a mixed batch effect or animated an invisible edit");
        effects.receive(points, START + 130_000_000L);
        effects.advance(START + 1_900_000_000L, Vec3.ZERO, c -> true, c -> true);
        require(effects.size() == 0 && effects.isEmpty(), "Effects did not expire");

        var batch = new ArrayList<BlockPos>();
        for (int i = 180; i > 0; i--) {
            batch.add(new BlockPos(i, 0, 0));
        }
        effects.receive(window(batch, false).getAsJsonArray("cells"), START);
        effects.advance(START, Vec3.ZERO, c -> true, c -> true);
        require(effects.size() == 16, "Unbounded batch");
        effects.advance(START + 450_000_000L, Vec3.ZERO, c -> true, c -> true);
        effects.visit((cell, time) -> require(cell.pos.getX() <= 16 && time < .81, "Lost nearby priority or rushed"));
    }

    private static void distinguishesSeparatedParts() {
        Preview preview = new Preview();
        List<BlockPos> lamps = List.of(new BlockPos(0, 150, 0), new BlockPos(0, 151, 0),
                new BlockPos(4, 150, 0), new BlockPos(4, 151, 0));
        JsonObject event = window(lamps, false);
        preview.apply(event, START);
        preview.collectNearby(new Vec3(0, 150, 0), 128 * 128);
        var section = preview.nearby.getFirst();
        require(!preview.approximate() && preview.parts == 2 && section.cells.get(0).part == 1
                && section.cells.get(2).part == 2,
                "Separate lamp fixtures shared an identity");

        event.addProperty("planned", 3_000);
        event.addProperty("offset", 1024);
        preview.apply(event, START + 200_000_000L);
        preview.collectNearby(new Vec3(0, 150, 0), 128 * 128);
        require(preview.approximate() && preview.parts == 0
                && preview.nearby.getFirst().cells.stream().noneMatch(cell -> cell.part != 0),
                "Bounded detail window reported complete part numbers after replacing the window");
    }

    private static JsonObject window(List<BlockPos> positions, boolean removal) {
        JsonObject event = new JsonObject();
        event.addProperty("phase", "preview");
        event.addProperty("planned", positions.size());
        JsonArray cells = new JsonArray();
        int state = Block.getId((removal ? Blocks.AIR : Blocks.QUARTZ_BLOCK).defaultBlockState());
        for (BlockPos pos : positions) {
            JsonArray cell = new JsonArray();
            cell.add(pos.getX());
            cell.add(pos.getY());
            cell.add(pos.getZ());
            cell.add(state);
            cells.add(cell);
        }

        event.add("cells", cells);
        return event;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
