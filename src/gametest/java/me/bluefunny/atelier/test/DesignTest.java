package me.bluefunny.atelier.test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.PlacementPresets;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.SelectionDetailsChecks;
import me.bluefunny.atelier.config.Toml;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.PlacementRules;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

final class DesignTest {
    private DesignTest() {
    }

    private static void require(boolean success, String message) {
        if (!success) {
            throw new AssertionError(message);
        }
    }

    private static void designBudget() {
        UUID owner = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        var history = new BuildHistory(owner);
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 37);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var edits = new ArrayList<NativeBatch.Edit>();

        for (var pos : BlockPos.betweenClosed(-35, -8, -32, 32, 3, -12)) {
            edits.add(new NativeBatch.Edit(pos.immutable(), before, stone));
        }
        var action = history.add(new BuildAction(UUID.randomUUID(), owner, "test", "draft", 1, edits, Map.of()));
        action.stage(version);
        var pages = action.pages();
        require(pages != null && pages.onDisk(), "Large design was not paged");
        var snapshot = action.draftSnapshot();

        for (var edit : edits) {
            require(edit.equals(pages.find(edit.pos())), "Lost position, material or revision");
        }
        var first = edits.getFirst().pos();
        var removed = new SectionCells();
        removed.add(first);
        try (var revision = action.new Revision(removed, null)) {
            while (revision.advance()) {
                require(action.pages() == pages && pages.onDisk(), "Revision replaced the live preview too soon");
            }
            require(revision.install() == action && pages.onDisk(), "Revision released the old pages before cleanup");
        }
        require(!pages.onDisk() && action.pages().find(first) == null, "Old scratch page survived revision");
        action.restoreDraft(snapshot);
        require(action.pages().find(first).equals(edits.getFirst()), "Packed draft lost an edited cell");
        var reopened = action.pages();
        require(action.replaceRemaining(stone, null, null) == 0 && reopened.onDisk(),
                "No-op revision changed scratch data");
        action.stop("Test");
        require(!reopened.onDisk() && action.pages().find(first).equals(edits.getFirst()),
                "No packed history after stop");
        var ids = new HashSet<String>();

        for (int i = 0; i < 300; i++) {
            ids.add(UUID.randomUUID().toString());
        }
        var request = AtelierPackets.designActions(ids);
        require(request.toString().length() < AtelierPackets.MAX_ARGUMENTS_LENGTH
                && AtelierPackets.matchesDesign(ids, request), "Long design failed to fit a review request");
        ids.remove(ids.iterator().next());
        require(!AtelierPackets.matchesDesign(ids, request), "Changed design passed a stale review");
        require(AtelierPackets.matchesDesign(Set.of("a", "b"), JsonParser.parseString("['b','a']"))
                && !AtelierPackets.matchesDesign(Set.of("a", "b"), JsonParser.parseString("['a','a']")),
                "Review IDs must be unique and independent of order");
    }

    private static void placementToml() {
        String missing = "absent_mod:leaves";
        var disabled = new JsonPrimitive(false);
        try {
            var directory = Files.createTempDirectory("atelier-rules-");
            var path = directory.resolve("placement.toml");
            try {
                Files.writeString(path, """
                        ["minecraft:oak_leaves"]
                        persistent = false

                        ["minecraft:copper_block"]
                        "$wax" = false

                        ["absent_mod:leaves"]
                        persistent = false
                        """);
                var presets = new PlacementPresets(path);
                require(!presets.unreadable() && !BuiltInRegistries.BLOCK.containsKey(ResourceLocation.parse(missing)),
                        "The placement fixture was unreadable or the missing block was registered");
                var leaves = presets.get(Blocks.OAK_LEAVES);
                require(PlacementRules.defaults(Blocks.OAK_LEAVES).get("persistent").getAsBoolean()
                        && !leaves.get("persistent").getAsBoolean()
                        && PlacementRules.defaults(Blocks.COPPER_BLOCK).get("$wax").getAsBoolean()
                        && !presets.get(Blocks.COPPER_BLOCK).get("$wax").getAsBoolean(),
                        "The TOML overrides did not disable leaf persistence and copper wax");

                var birch = new JsonObject();
                birch.add("persistent", disabled);
                require(presets.save(Blocks.BIRCH_LEAVES, birch), "Could not save a registered block override");
                var retained = Toml.read(path).getAsJsonObject(missing);
                require(retained != null && disabled.equals(retained.get("persistent")),
                        "Saving a rule dropped or changed a missing mod's preset");
                var args = JsonParser.parseString("""
                        {"parts":[{"block":"absent_mod:leaves"},{"block":"oak_leaves[distance=1]"},
                          {"palette":[{"block":"minecraft:copper_block"},{"block":"birch_leaves"}]}]}
                        """).getAsJsonObject();
                new PlacementPresets(path).attach(args);
                var sent = args.getAsJsonObject("placementRules");
                require(sent != null && sent.size() == 3 && !sent.has(missing)
                        && sent.has("minecraft:oak_leaves") && sent.has("minecraft:copper_block")
                        && sent.has("minecraft:birch_leaves")
                        && disabled.equals(sent.getAsJsonObject("minecraft:oak_leaves").get("persistent"))
                        && disabled.equals(sent.getAsJsonObject("minecraft:copper_block").get("$wax"))
                        && disabled.equals(sent.getAsJsonObject("minecraft:birch_leaves").get("persistent")),
                        "The build payload must send registered false overrides without the missing mod rule");
            } finally {
                Files.deleteIfExists(path);
                Files.delete(directory);
            }
        } catch (IOException ex) {
            throw new AssertionError("Could not replay the placement TOML fixture", ex);
        }
    }

    static int claimArea(ClientGameTestContext context, StdioClient mcp, BlockPos from, BlockPos to) {
        int id = context.computeOnClient(c -> {
            var anchors = AtelierClient.session().anchors();
            require(anchors.add(from) && anchors.extend(to), "Could not select the test area");
            return anchors.lastId();
        });
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + id + "]}");
        return id;
    }

    static void removeArea(Anchors anchors, int id) {
        int index = anchors.managed().indexOf(anchors.find(id));
        require(index >= 0, "Missing selection " + id);
        anchors.remove(index);
        require(anchors.find(id) == null, "Could not remove selection " + id);
    }

    static void release(ClientGameTestContext context, StdioClient mcp) {
        if (context.computeOnClient(c -> AtelierClient.session().anchors().hasLocks())) {
            mcp.call("action", "{\"op\":\"finish\"}");
        }
        context.waitFor(c -> !AtelierClient.session().anchors().hasLocks(), 240);
    }

    static void reclaim(ClientGameTestContext context, StdioClient mcp) {
        int id = context.computeOnClient(c -> {
            var anchors = AtelierClient.session().anchors();
            return anchors.managed().reversed().stream()
                    .filter(a -> anchors.permission(a) == Anchors.Permission.WRITE)
                    .findFirst().orElseThrow().id();
        });
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + id + "]}");
    }

    static void approve(ClientGameTestContext context, StdioClient mcp) {
        present(context, mcp);
        approvePresented(context);
    }

    static void present(ClientGameTestContext context, StdioClient mcp) {
        var review = mcp.call("action", "{\"op\":\"present\"}");
        require(review.has("awaitingPlayer"), "Expected a complete design awaiting review " + review);
        context.waitFor(c -> AtelierClient.session().design().ready(), 100);
    }

    static void approvePresented(ClientGameTestContext context) {
        var plan = AtelierClient.session().design();
        context.runOnClient(c -> plan.approve());
        context.waitFor(c -> !plan.hasDraft(), 100);
    }

    private static void inspectDraft(StdioClient mcp) {
        String floor = """
                {"parts":[{"from":[1,100,1],"to":[5,100,1],"block":"stone"}]}
                """;
        String wall = """
                {"parts":[{"from":[3,101,1],"to":[3,102,1],"block":"gold_block"}]}
                """;
        String route = """
                {"mode":"walk","from":[1,100,1],"to":[5,100,1],
                 "options":{"area":{"from":[1,100,1],"to":[5,104,1]}}}
                """;
        String section = """
                {"from":[3,101,1],"to":[3,102,1]}
                """;
        String shot = """
                {"from":[0,99,0],"to":[6,104,3],"view":"side","options":{"width":320,"height":240}}
                """;
        mcp.call("build", floor);
        require(mcp.call("survey", route).get("connected").getAsBoolean(), "Missing projected path");
        var open = mcp.raw("capture", shot).getAsJsonArray("content").get(1);
        mcp.call("build", wall);
        var solid = mcp.raw("capture", shot).getAsJsonArray("content").get(1);
        require(!open.equals(solid), "Camera ignored design wall");
        require(!mcp.call("survey", route).get("connected").getAsBoolean(), "Walk ignored design wall");
        var projected = mcp.call("section", section);
        require(projected.toString().contains("gold_block"), "Missing draft section " + projected);
        var actual = mcp.call("section", """
                {"from":[3,101,1],"to":[3,102,1],"source":"world"}
                """);
        var worldSection = actual.toString();
        require(worldSection.contains("air") && !worldSection.contains("gold_block"), "Draft affected world");
        mcp.call("build", wall.replace("\"block\":\"gold_block\"", "\"block\":\"air\",\"only\":\"gold_block\""));
        require(mcp.call("survey", route).get("connected").getAsBoolean(), "Removed projection still obstructs path");
        require(open.equals(mcp.raw("capture", shot).getAsJsonArray("content").get(1)), "Stale draft image");
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp) {
        context.runOnClient(c -> {
            designBudget();
            placementToml();
        });
        var session = AtelierClient.session();
        var design = session.design();
        var a = session.anchors();
        var target = new BlockPos(15, 81, 5);
        var corner = new BlockPos(17, 81, 5);
        var fixtureRegions = new ArrayList<Integer>();
        int facadeRegion = context.computeOnClient(c -> {
            require(a.add(target.west()) && a.extend(corner.above(3)), "Could not select the facade");
            int id = a.lastId();
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(target));
            c.setScreen(new AtelierScreen(session, a));
            ConnectionScreenTest.press(c, "atelier.design.manual");
            ConnectionScreenTest.press(c, "atelier.design.automatic");
            require(design.automatic() && !design.projectionVisible(), "Build mode must hide drafts by default");
            design.automatic(false);
            c.screen.onClose();
            return id;
        });
        fixtureRegions.add(facadeRegion);

        require("manual".equals(Values.text(mcp.call("context", "{}"), "permissionMode", "")), "Missing design mode");
        String large = """
                {"parts":[{"from":[0,100,0],"to":[15,108,15],"block":"stone"}]}
                """;
        var previous = context.computeOnClient(c -> {
            c.setScreen(new AtelierScreen(session, a));
            session.draft("Keep draft");
            var chat = c.screen;
            c.screen.onClose();
            return chat;
        });
        context.waitTicks(8);
        context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
        context.waitForScreen(AtelierScreen.class);
        context.runOnClient(c -> {
            require(c.screen == previous && session.draft().equals("Keep draft"), "Chat resume lost instance or draft");
            session.draft("");
            ConnectionScreenTest.press(c, "screen.atelier.close");
        });

        int upperRegion = claimArea(context, mcp, new BlockPos(0, 100, 0), new BlockPos(15, 108, 15));
        inspectDraft(mcp);
        var submitted = context.computeOnClient(c -> {
            var inFlight = design.present();
            require(session.send("保留地板，先不要开工"), "Lost input while the proposal was being presented");
            return inFlight;
        });
        context.waitFor(c -> submitted.isDone(), 100);
        require(Values.flag(submitted.join(), "awaitingPlayer", false) && context.computeOnClient(
                c -> design.ready() && design.projected() && c.level.getBlockState(new BlockPos(1, 100, 1)).isAir()),
                "Player input changed or started a pending manual review");
        mcp.call("context", "{}");
        context.runOnClient(c -> design.discard());
        String upperClaim = "{\"op\":\"claim\",\"regions\":[" + upperRegion + "]}";
        mcp.call("action", upperClaim);

        for (int i = 0; i < 35; i++) {
            String pos = "[" + i % 7 + ",100," + i / 7 + "]";
            mcp.call("build", "{\"parts\":[{\"from\":" + pos + ",\"to\":" + pos + ",\"block\":\"stone\"}]}");
        }
        mcp.call("action", "{\"op\":\"present\"}");
        context.waitFor(c -> design.ready() && design.size() == 35, 100);
        context.runOnClient(c -> design.discard());
        mcp.call("action", upperClaim);
        mcp.call("build", large);
        context.runOnClient(c -> c.player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(8, 157, 8)));
        mcp.call("build", large.replace("100", "155").replace("108", "158").replace("stone", "gold_block"));
        context.waitTicks(35);
        context.takeScreenshot("atelier-projection-distant");
        mcp.call("build", large.replace("100", "155").replace("108", "158").replace("stone", "air"));
        context.runOnClient(c -> c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(target)));
        context.runOnClient(c -> require(design.projected() && !design.ready(), "First step was not projected"));

        String present = "{\"op\":\"present\"}";
        mcp.call("action", present);
        context.waitFor(c -> design.ready() && design.size() == 2304, 100);
        boolean cards = true;
        boolean projection = true;
        for (String key : List.of("layer_down", "layer_up", "layer_down", "layer_all", "projection",
                "projection", "cards", "cards")) {
            context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.atelier." + key));
            context.waitTicks(2);
            cards ^= key.equals("cards");
            projection ^= key.equals("projection");
            boolean expectedCards = cards;
            boolean expectedProjection = projection;
            context.runOnClient(c -> require(session.workspace().showCards() == expectedCards
                    && session.workspace().showProjection() == expectedProjection, "Binding did not update " + key));
            context.runOnClient(c -> require(design.ready() && design.size() == 2304,
                    "Display shortcut changed the design"));
        }

        context.runOnClient(c -> {
            require(session.send("调整设计方案"), "Revision request failed");
            require(design.canApprove() && design.projected() && design.size() == 2304,
                    "A player message invalidated the unchanged review");
        });
        mcp.call("context", "{}");
        mcp.call("build", large.replace("stone", "gold_block").replace("15,108,15", "0,100,0"));
        context.runOnClient(
                c -> require(!design.ready() && design.size() == 2304 && design.projected(),
                        "A real revision kept the old approval or duplicated existing cells"));
        ConnectionScreenTest.draftRewind(context);
        var revision = context.computeOnClient(c -> session.lines().stream().filter(line -> line.player()
                && line.text().equals("调整设计方案")).findFirst().orElseThrow());
        var checkedRevision = context.computeOnClient(c -> session.checkWorkRewind(revision));
        context.waitFor(c -> checkedRevision.isDone(), 80);
        require(checkedRevision.join().scope() == AtelierSession.RewindScope.DRAFT, "No editable draft rewind");
        var recovered = context.computeOnClient(c -> session.rewind(revision, false, checkedRevision.join()));
        context.waitFor(c -> recovered.isDone() && design.ready(), 80);
        require(recovered.join() == 0 && design.size() == 2304, "Rewind lost previous draft");
        context.runOnClient(c -> require(session.send("误发"), "Send typo"));
        mcp.call("context", "{}");
        context.runOnClient(c -> session.interrupt());
        context.waitFor(c -> design.ready() && session.link().idle(), 100);
        context.runOnClient(c -> {
            require(!design.canApprove(), "Stopped draft can be started without a new instruction");
            design.approve();
        });

        var actions = mcp.call("action", "{\"op\":\"list\"}").getAsJsonArray("actions");
        var last = actions.get(actions.size() - 1).getAsJsonObject().get("action");
        mcp.call("action", "{\"op\":\"status\",\"action\":" + last + "}");
        require(mcp.raw("action", "{\"op\":\"stop\",\"action\":" + last + "}").has("isError")
                && mcp.raw("action", "{\"op\":\"stop\"}").has("isError"),
                "Model could cancel a retained draft during player stop");
        context.waitFor(c -> session.link().idle(), 80);
        context.runOnClient(c -> require(design.ready() && design.size() == 2304, "Lost paused draft"));
        var typo = context.computeOnClient(c -> session.lines().stream()
                .filter(line -> line.player() && line.text().equals("误发")).findFirst().orElseThrow());
        var unrelated = context.computeOnClient(c -> session.rewind(typo, true, checkedRevision.join()));
        context.waitFor(c -> unrelated.isDone(), 80);
        require(unrelated.isCompletedExceptionally(), "A different message's check authorized a rewind");
        context.runOnClient(c -> require(session.lines().contains(typo) && design.ready() && design.size() == 2304,
                "Rejecting a mismatched check changed the conversation or draft"));
        var checkedTypo = context.computeOnClient(c -> session.checkWorkRewind(typo));
        context.waitFor(c -> checkedTypo.isDone(), 80);
        var restored = context.computeOnClient(c -> session.rewind(typo, true, checkedTypo.join()));
        context.waitFor(c -> restored.isDone() && design.ready(), 100);
        require(restored.join() == 0 && design.projected() && design.size() == 2304,
                "Interrupt/rewind lost an accepted draft");
        context.runOnClient(c -> {
            require("误发".equals(session.draft()), "Rewind lost the input");
            session.draft("");
            require(session.send("调整设计方案"), "Retry revision");
        });

        mcp.call("context", "{}");
        mcp.call("build", large.replace("stone", "air"));
        context.runOnClient(c -> {
            require(design.size() == 0, "Restoring the site left pending edits");
            design.discard();
        });
        context.waitFor(c -> !a.locked(a.find(upperRegion)), 80);
        context.runOnClient(c -> removeArea(a, upperRegion));
        int approvalRestriction = context.computeOnClient(c -> {
            require(a.add(corner), "Could not select the corner before claiming the facade");
            return a.lastId();
        });
        fixtureRegions.add(approvalRestriction);
        String facade = """
                {"options":{"depends":[[17,81,5]],"pace":1},"parts":[{"from":[14,81,5],"to":[16,82,5],"block":"spruce_planks"},
                 {"from":[14,83,5],"to":[16,83,5],"block":"oak_stairs[facing=west]"}]}
                """;
        String side = """
                {"parts":[{"from":[17,81,5],"to":[17,83,5],"block":"stone_bricks"}]}
                """;
        String claim = "{\"op\":\"claim\",\"regions\":[" + facadeRegion + "]}";
        require(mcp.raw("action", claim.replace("]}", ",999999]}")).has("isError"), "Invalid lock allowed");
        context.runOnClient(c -> require(!a.locked(a.find(facadeRegion)), "Partial claim"));
        mcp.call("action", claim);
        context.waitTicks(48);
        context.runOnClient(c -> {
            var region = a.find(facadeRegion);
            require(a.locked(region) && a.activity(region).equals("inspect"), "Lost survey lock");
            require(!a.beginEdit(region, region.from(), false) && !a.dragging(), "Could edit a claimed selection");
            a.remove(a.managed().indexOf(region));
            require(region.equals(a.find(facadeRegion)) && a.locked(region)
                    && a.canSetPermission(region, Anchors.Permission.READ) && !a.add(corner),
                    "The claim must prevent removal and drawing but still allow explicit revocation");
        });

        var previewRefusal = mcp.forceBuildWithoutPreview(facade);
        require(previewRefusal.has("isError") && previewRefusal.get("isError").getAsBoolean()
                && previewRefusal.toString().contains("build.preview"),
                "Preview policy override accepted " + previewRefusal);
        var misplaced = mcp.raw("build", facade.replace("\"pace\":1", "\"pace\":1,\"protect\":[\"stone\"]"));
        require(misplaced.has("isError") && misplaced.get("isError").getAsBoolean()
                && misplaced.toString().contains("options.protect"), "Misplaced protection accepted " + misplaced);
        context.runOnClient(c -> require(design.size() == 0 && c.level.getBlockState(target).isAir(),
                "An invalid build changed the design or world"));
        var receipt = mcp.call("build", facade);
        require("preview".equals(Values.required(receipt, "phase")) && !design.ready(), "Premature review");
        context.runOnClient(c -> {
            int before = design.size();
            require(session.send("Keep the facade and add a side wall"), "Steer rejected");
            require(before > 0 && design.size() == before, "Steer discarded an unfinished proposal");
        });

        mcp.call("context", "{}");
        var start = "{\"op\":\"start\",\"action\":\"" + receipt.get("action").getAsString() + "\"}";
        require(mcp.rejectedAction(start).has("isError"), "Model approved its own design");
        mcp.call("build", side);
        mcp.call("action", present);
        context.waitFor(c -> design.ready(), 100);
        context.waitTicks(14);
        context.takeScreenshot("atelier-design-world");
        context.runOnClient(c -> {
            require(c.level.getBlockState(target).isAir(), "Design modified world");
            var region = a.find(facadeRegion);
            require(a.locked(region) && a.activity(region).equals("planning"), "Missing preview state");
            var restriction = a.find(approvalRestriction);
            a.permission(restriction, Anchors.Permission.READ);
            require(a.readOnly(restriction) && !a.readOnly(region), "The corner did not restrict the facade");
        });
        HistoryProbe.awaitSite(context, true);
        context.runOnClient(c -> design.approve());
        context.waitFor(c -> !design.locked() && session.link().idle(), 80);
        context.waitTicks(9);
        context.runOnClient(c -> {
            require(design.ready() && c.level.getBlockState(target).isAir(), "Partial design approval");
            a.permission(a.find(approvalRestriction), Anchors.Permission.WRITE);
        });
        context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
        context.waitForScreen(AtelierScreen.class);
        context.waitTicks(7);
        context.takeScreenshot("atelier-design-chat");
        context.runOnClient(c -> {
            ConnectionScreenTest.build(c);
            c.screen.onClose();
        });

        context.waitFor(c -> c.level.getBlockState(target).is(Blocks.SPRUCE_PLANKS)
                && c.level.getBlockState(corner).is(Blocks.STONE_BRICKS), 160);
        context.waitFor(c -> {
            var region = a.find(facadeRegion);
            return !a.locked(region) && a.activity(region).equals("complete");
        }, 80);
        world.getServer()
                .runOnServer(server -> server.getPlayerList().getPlayers().getFirst().teleportTo(15.5, 80, -28.5));
        context.waitTicks(9);
        context.takeScreenshot("atelier-design-toast");
        context.waitTicks(105);
        context.runOnClient(
                c -> require(a.activity(a.find(facadeRegion)).equals("complete"), "Remote completion expired"));
        world.getServer()
                .runOnServer(server -> server.getPlayerList().getPlayers().getFirst().teleportTo(15.5, 80, -1.5));
        context.waitTicks(16);
        context.takeScreenshot("atelier-design-complete");
        context.waitFor(c -> a.activity(a.find(facadeRegion)).equals("idle"), 130);
        context.runOnClient(c -> {
            var region = a.find(facadeRegion);
            require(a.beginEdit(region, region.from(), false), "Released facade selection is not editable");
            var endpoint = region.from().west();
            a.drag(endpoint);
            require(a.find(facadeRegion).from().equals(endpoint), "Could not move the released selection");
            a.cancelDrag();
            require(!a.dragging() && region.equals(a.find(facadeRegion)), "Cancel did not restore the facade");
        });
        String stale = """
                {"parts":[{"from":[13,86,7],"to":[14,86,7],"block":"gold_block"}]}
                """;
        fixtureRegions.add(claimArea(context, mcp, new BlockPos(13, 86, 7), new BlockPos(14, 86, 7)));
        mcp.call("build", stale);
        mcp.call("action", present);
        context.waitFor(c -> design.ready(), 60);
        var changed = new BlockPos(14, 86, 7);
        world.getServer().runOnServer(
                server -> server.overworld().setBlock(changed, Blocks.DIAMOND_BLOCK.defaultBlockState(), 2));
        context.runOnClient(c -> design.approve());
        context.waitFor(c -> !design.locked() && session.link().idle(), 80);
        context.waitTicks(9);
        world.getServer()
                .runOnServer(server -> require(
                        server.overworld().getBlockState(changed).is(Blocks.DIAMOND_BLOCK)
                                && server.overworld().getBlockState(changed.west()).isAir(),
                        "Stale design was partially written"));
        context.runOnClient(c -> {
            require(design.ready(), "Stale design started");
            design.discard();
            design.automatic(true);
            require(design.automatic(), "Failed to enter build mode");
        });

        mcp.call("action", claim);
        mcp.call("survey", "{\"from\":[15,81,5]}");
        context.runOnClient(c -> c.player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(15.5, 82.5, 5.5)));
        context.waitTicks(6);
        mcp.call("build", """
                {"parts":[{"from":[15,84,5],"block":"stone"},
                          {"from":[14,82,5],"block":"air"},
                          {"from":[16,82,5],"block":"chiseled_stone_bricks"}]}
                """);
        context.waitTicks(10);
        context.runOnClient(c -> require(c.level.isEmptyBlock(target.above(3)) && design.projected()
                && !design.projectionVisible(), "Build mode exposed or wrote an incomplete proposal"));
        require("automatic".equals(Values.text(mcp.call("context", "{}"), "permissionMode", "")), "Missing build mode");
        require(mcp.call("section", "{\"from\":[15,84,5],\"to\":[15,84,5]}")
                .toString().contains("minecraft:stone"), "Hidden projection missing from survey");
        String hiddenShot = """
                {"from":[13,81,4],"to":[17,86,6],"view":"side","options":{"width":320,"height":240}}
                """;
        var projectedImage = mcp.raw("capture", hiddenShot).getAsJsonArray("content").get(1);
        var worldImage = mcp.raw("capture", hiddenShot.replace("\"width\":", "\"source\":\"world\",\"width\":"))
                .getAsJsonArray("content").get(1);
        require(!projectedImage.equals(worldImage), "Hidden projection missing from camera");
        context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.atelier.projection"));
        context.waitTicks(4);
        context.runOnClient(c -> require(!design.projectionVisible() && c.level.isEmptyBlock(target.above(3)),
                "A projection shortcut exposed automatic work"));
        context.takeScreenshot("atelier-automatic-hidden");
        require(mcp.call("action", present).get("started").getAsBoolean(), "Explicit presentation was not started");
        context.waitFor(c -> c.level.getBlockState(target.above(3)).is(Blocks.STONE)
                && c.level.isEmptyBlock(target.above().west())
                && c.level.getBlockState(target.above().east()).is(Blocks.CHISELED_STONE_BRICKS), 80);
        context.waitTick();
        context.takeScreenshot("atelier-mixed-edits");
        context.runOnClient(
                c -> require(design.automatic() && !design.projectionVisible(), "Build mode did not carry over"));
        context.waitFor(c -> {
            var region = a.find(facadeRegion);
            return !a.locked(region) && a.activity(region).equals("complete");
        }, 80);
        ConnectionScreenTest.placement(context);

        var sample = new BlockPos(13, 92, 8);
        int presetRegion = claimArea(context, mcp, sample, new BlockPos(16, 94, 8));
        fixtureRegions.add(presetRegion);
        context.runOnClient(c -> {
            var rule = new JsonObject();
            rule.addProperty("persistent", false);
            require(session.presets().save(Blocks.OAK_LEAVES, rule), "Save rules");
        });
        mcp.call("build", """
                {"parts":[{"from":[13,92,8],"to":[14,92,8],"block":"oak_fence"},
                {"from":[15,92,8],"block":"oak_fence[west=false]"},
                {"from":[13,93,8],"block":"copper_block"},
                {"from":[14,93,8],"block":"copper_block","waxed":false},
                {"from":[15,93,8],"block":"oak_leaves[distance=1]"},
                {"from":[14,94,8],"block":"barrel"},
                {"from":[13,94,8],"block":"oak_sign"},
                {"from":[16,93,8],"block":"oak_leaves[persistent=true]"}]}
                """);
        context.runOnClient(c -> require(c.level.isEmptyBlock(sample) && !design.projectionVisible(),
                "The second design was visible or committed before presentation"));
        require(mcp.call("action", present).get("started").getAsBoolean(), "Second design required new approval");
        context.waitFor(c -> c.level.getBlockState(sample.east(3).above()).is(Blocks.OAK_LEAVES), 80);
        context.runOnClient(c -> {
            design.automatic(false);
            require(design.projectionVisible() && !design.automatic(), "Design mode did not restore the projection");
        });

        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            require(level.getBlockState(sample.above(2))
                    .getValue(StandingSignBlock.ROTATION) == 2,
                    "Saved rotation was not applied");
            require(level.getBlockEntity(
                    sample.east().above(2)) instanceof BarrelBlockEntity barrel
                    && barrel.isEmpty(), "Unexpected barrel contents");
            require(level.getBlockState(sample).getValue(FenceBlock.EAST)
                    && level.getBlockState(sample.east()).getValue(FenceBlock.WEST)
                    && !level.getBlockState(sample.east(2)).getValue(FenceBlock.WEST),
                    "Fence auto and pinned state");
            require(level.getBlockState(sample.above()).is(Blocks.WAXED_COPPER_BLOCK)
                    && level.getBlockState(sample.above().east()).is(Blocks.COPPER_BLOCK), "Wax defaults");
            require(!level.getBlockState(sample.above().east(2))
                    .getValue(LeavesBlock.PERSISTENT)
                    && level.getBlockState(sample.above().east(3))
                            .getValue(LeavesBlock.PERSISTENT),
                    "Leaf presets");
        });

        context.runOnClient(c -> session.presets().save(Blocks.OAK_LEAVES,
                PlacementRules.defaults(Blocks.OAK_LEAVES)));
        mcp.call("action", "{\"op\":\"finish\"}");
        context.runOnClient(c -> session.presets().save(Blocks.BARREL, new JsonObject()));
        context.runOnClient(c -> session.presets().save(Blocks.OAK_SIGN, new JsonObject()));
        context.waitFor(c -> !a.locked(a.find(presetRegion)), 100);
        fixtureRegions.add(claimArea(context, mcp, sample.west(), sample));
        mcp.call("build", """
                {"parts":[{"from":[12,92,8],"block":"oak_fence"}]}
                """);
        approve(context, mcp);
        context.waitFor(c -> c.level.getBlockState(sample.west()).is(Blocks.OAK_FENCE)
                && c.level.getBlockState(sample.west()).getValue(FenceBlock.EAST)
                && c.level.getBlockState(sample).getValue(FenceBlock.WEST), 80);
        mcp.call("action", "{\"op\":\"finish\"}");
        var rewindTarget = new BlockPos(13, 90, 8);

        for (boolean conflict : new boolean[]{false, true}) {
            var message = context.computeOnClient(c -> {
                require(session.send("Rewind test"), "Rewind request");
                return session.lines().size();
            });
            mcp.call("context", "{}");
            fixtureRegions.add(claimArea(context, mcp, rewindTarget, rewindTarget.east()));
            mcp.call("build", "{\"parts\":[{\"from\":[13,90,8],\"to\":[14,90,8],\"block\":\"stone\"}]}");
            approve(context, mcp);
            context.waitFor(c -> c.level.getBlockState(rewindTarget.east()).is(Blocks.STONE), 80);
            mcp.call("action", "{\"op\":\"finish\"}");
            context.runOnClient(
                    c -> require(!session.canRewind(session.lines().get(message)), "Rewind raced readback"));
            context.waitFor(c -> session.canRewind(session.lines().get(message)), 80);
            var scope = context.computeOnClient(c -> session.checkWorkRewind(session.lines().get(message)));
            context.waitFor(c -> scope.isDone(), 80);
            require(scope.join().scope() == AtelierSession.RewindScope.WORK && scope.join().conflicts() == 0,
                    "A placed edit was marked as a draft or a conflict");
            if (conflict) {
                ConnectionScreenTest.changeDuringRewind(context, () -> world.getServer().runOnServer(
                        s -> s.overworld().setBlock(rewindTarget, Blocks.GOLD_BLOCK.defaultBlockState(), 2)));
            }

            var result = context.computeOnClient(c -> session.rewind(session.lines().get(message), true, scope.join()));
            context.waitFor(c -> result.isDone(), 100);
            require(result.join() == (conflict ? 1 : 0), "Unexpected conflict count");
            if (conflict) {
                world.getServer()
                        .runOnServer(s -> require(s.overworld().getBlockState(rewindTarget).is(Blocks.GOLD_BLOCK)
                                && s.overworld().getBlockState(rewindTarget.east()).is(Blocks.STONE),
                                "Conflict partially rewound work"));
                ConnectionScreenTest.rewindConflict(context);
                world.getServer().runOnServer(s -> require(
                        s.overworld().getBlockState(rewindTarget).is(Blocks.GOLD_BLOCK)
                                && s.overworld().getBlockState(rewindTarget.east()).is(Blocks.STONE),
                        "Conversation-only rewind altered the site"));
            } else {
                context.waitFor(c -> c.level.getBlockState(rewindTarget).isAir()
                        && c.level.getBlockState(rewindTarget.east()).isAir(), 80);
            }

            context.runOnClient(c -> {
                require(session.lines().size() == message && session.draft().equals("Rewind test"),
                        "Did not restore the draft");
                session.draft("");
            });
        }

        context.waitFor(c -> fixtureRegions.stream().map(a::find).noneMatch(a::locked), 80);
        context.runOnClient(c -> fixtureRegions.forEach(id -> removeArea(a, id)));
        repairs(context, world, mcp);
    }

    private static void repairs(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp) {
        var session = AtelierClient.session();
        var a = session.anchors();
        var min = new BlockPos(1, 112, 1);
        var max = new BlockPos(7, 112, 7);
        var damaged = context.computeOnClient(c -> {
            a.add(min);
            a.extend(max);
            return a.find(a.lastId());
        });
        var intact = context.computeOnClient(c -> {
            a.add(new BlockPos(9, 112, 1));
            return a.find(a.lastId());
        });
        String fields = """
                {"parts":[{"from":[1,112,1],"to":[7,112,7],"block":"tall_grass[half=upper]"},
                          {"from":[9,112,1],"block":"stone"}],"protect":["gold_block"]}
                """;
        String claim = "{\"op\":\"claim\",\"regions\":[" + damaged.id() + "," + intact.id() + "]}";
        mcp.call("action", claim);
        mcp.call("build", fields);
        var invalid = mcp.raw("action", "{\"op\":\"present\"}");
        require(invalid.has("isError") && invalid.toString().contains("Incomplete linked structure"),
                "Orphan plant halves were not rejected before presentation " + invalid);
        context.runOnClient(c -> {
            require(!session.design().ready() && c.level.getBlockState(min).isAir()
                    && c.level.getBlockState(intact.from()).isAir(), "Invalid proposal was applied");
            session.design().discard();
        });

        mcp.call("action", claim);
        var broken = mcp.call("build", fields.replace("tall_grass[half=upper]", "stone"));
        approve(context, mcp);
        context.waitFor(c -> c.level.getBlockState(max).is(Blocks.STONE)
                && c.level.getBlockState(intact.from()).is(Blocks.STONE), 100);
        world.getServer().runOnServer(server -> {
            for (var pos : BlockPos.betweenClosed(min, max)) {
                server.overworld().setBlock(pos.immutable(), Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            }
        });

        finishWithDifferences(context, mcp, 49);
        context.waitFor(c -> !a.hasLocks(), 160);
        context.runOnClient(c -> {
            require(a.activity(damaged).equals("conflict") && session.results().problem(damaged).contains("49"),
                    "Missing 49 protected residuals: " + session.results().problem(damaged));
            var differences = session.results().differences(damaged);
            var expected = BlockPos.betweenClosedStream(min, max).map(BlockPos::immutable).sorted().toList();
            require(differences.unlocated() == 0 && differences.positions().equals(expected)
                    && session.results().residuals().containsAll(expected),
                    "The browser omitted, duplicated or misplaced protected residuals: " + differences);
            SelectionDetailsChecks.empty(a, intact.id());
            require(a.activity(intact).equals("complete") && session.results().problem(intact).isEmpty()
                    && session.results().problemLabel(intact).getString().isEmpty(),
                    "Conflict leaked to the unaffected selection");
        });
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + damaged.id() + "]}");
        String partial = """
                {"parts":[{"from":[1,112,1],"to":[7,112,6],"block":"stone"}]}
                """;
        var rejected = mcp.raw("build", partial);
        var stale = StdioClient.read(rejected, 0);
        require(rejected.has("isError") && "world_changed".equals(Values.text(stale, "code", ""))
                && stale.get("total").getAsInt() == 42 && !stale.has("from") && !stale.has("to"),
                "Changed repair site allowed or replaced with a bounding box: " + stale);
        String page = """
                {"op":"change_page","ticket":"%s","options":{"offset":%d}}
                """.formatted(Values.required(stale, "ticket"), stale.get("nextOffset").getAsInt());
        var tail = mcp.call("action", page);
        require(tail.equals(mcp.call("action", page)) && !tail.has("nextOffset"),
                "Change cursor was not replayable or did not terminate");
        var remaining = new HashSet<BlockPos>();
        BlockPos.betweenClosed(min, max.north()).forEach(pos -> remaining.add(pos.immutable()));
        for (var part : List.of(stale, tail)) {
            for (var point : part.getAsJsonArray("changes")) {
                require(remaining.remove(Values.point(point, "changes")), "Duplicate or unrequested change: " + point);
            }
        }
        require(remaining.isEmpty(), "Missing changed cells: " + remaining);
        require(mcp.raw("build", partial).toString().contains("world_changed"),
                "Looking up change coordinates granted a world read");
        mcp.reread(min, max);
        mcp.call("build", partial);
        context.runOnClient(
                c -> require(session.results().problem(damaged).contains("49"), "Draft falsely resolved conflicts"));
        approve(context, mcp);
        mcp.call("action", "{\"op\":\"finish\"}");
        context.waitFor(c -> !a.hasLocks(), 160);
        context.runOnClient(c -> require(a.activity(damaged).equals("conflict")
                && session.results().problem(damaged)
                        .equals(I18n.get("atelier.conflicts", 7)),
                "Partial repair miscounted: " + session.results().problem(damaged)));
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + damaged.id() + "]}");
        mcp.call("build", """
                {"parts":[{"from":[1,112,7],"to":[7,112,7],"block":"moss_block"}]}
                """);
        approve(context, mcp);
        mcp.call("action", "{\"op\":\"finish\"}");
        context.waitFor(c -> !a.hasLocks(), 160);
        var receipt = mcp.call("action",
                "{\"op\":\"status\",\"action\":\"" + broken.get("action").getAsString() + "\"}");
        require(receipt.get("skipped").getAsInt() == 0 && "complete".equals(Values.required(receipt, "phase")),
                "Repair rewrote the original receipt");
        context.runOnClient(c -> {
            require(a.activity(damaged).equals("complete") && session.results().problem(damaged).isEmpty(),
                    "Successful repair still showed a conflict");
            removeArea(a, damaged.id());
            removeArea(a, intact.id());
        });
        browseDisplacedThenDeny(context, world, mcp);
    }

    private static void browseDisplacedThenDeny(ClientGameTestContext context, TestSingleplayerContext world,
            StdioClient mcp) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var from = new BlockPos(1, 114, 1);
        var to = from.east();
        var expected = BlockPos.betweenClosedStream(from, to).map(BlockPos::immutable).sorted().toList();
        world.getServer().runOnServer(game -> expected.forEach(pos -> require(game.overworld().isEmptyBlock(pos),
                "Displacement fixture is occupied at " + pos)));
        int id = claimArea(context, mcp, from, to);
        mcp.call("build", """
                {"parts":[{"from":%s,"to":%s,"block":"stone"}],"protect":["gold_block"]}
                """.formatted(Values.point(from), Values.point(to)));
        approve(context, mcp);
        context.waitFor(c -> expected.stream().allMatch(pos -> c.level.getBlockState(pos).is(Blocks.STONE)), 100);
        world.getServer().runOnServer(game -> expected.forEach(pos -> require(
                game.overworld().setBlock(pos, Blocks.GOLD_BLOCK.defaultBlockState(), 2),
                "Could not displace approved fixture at " + pos)));
        finishWithDifferences(context, mcp, expected.size());
        context.waitFor(c -> !anchors.hasLocks(), 160);
        context.runOnClient(c -> anchors.permission(anchors.find(id), Anchors.Permission.READ));
        HistoryProbe.awaitSite(context, true);
        context.waitFor(c -> session.link().idle(), 100);
        context.runOnClient(c -> {
            var selection = anchors.find(id);
            var differences = session.results().differences(selection);
            require(differences.positions().equals(expected) && differences.unlocated() == 0,
                    "Read-only lost the real displaced coordinates: " + differences);
            SelectionDetailsChecks.displacedThenDenied(anchors, id, expected);
            require(session.results().differences(selection).positions().isEmpty(),
                    "DENY retained located differences");
            removeArea(anchors, id);
        });
        HistoryProbe.awaitSite(context, true);
    }

    private static void finishWithDifferences(ClientGameTestContext context, StdioClient mcp, int count) {
        var delivery = mcp.raw("action", "{\"op\":\"finish\"}");
        require(!delivery.has("isError"), "Could not finish protected batch: " + delivery);
        for (int i = 0; i < 32 && delivery.getAsJsonArray("content").size() == 1; i++) {
            context.waitTicks(5);
            delivery = mcp.raw("context", "{}");
        }
        require(delivery.getAsJsonArray("content").size() == 2, "Missing verification request " + delivery);
        var messages = StdioClient.read(delivery, 1).getAsJsonArray("playerMessages");
        require(messages.size() == 1, "Unexpected verification delivery: " + messages);
        String prompt = messages.get(0).getAsJsonObject().get("text").getAsString();
        require(prompt.contains("自动验收"), "Expected verification, got " + prompt);
        var report = JsonParser.parseString(prompt.substring(prompt.indexOf('{'))).getAsJsonObject();
        require(report.get("remaining").getAsInt() == count && report.get("blocked").getAsInt() == count,
                "Protected changes were not reported: " + report);
        mcp.call("action", """
                {"op":"repair_end","ticket":"%s","reason":"%d 处金块受保护，等待玩家确认"}
                """.formatted(Values.required(report, "ticket"), count));
    }
}
