package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** Exercises multi-page decisions and their approval ledger against live server blocks. */
public final class RepairPageProbe {
    private static final int PAGE = 64;
    private static final int FENCES = PAGE + 1;
    private static final int REVISED = 3 * PAGE + 1;

    private final RepairManifestProbe manifest = new RepairManifestProbe();
    private final UUID conversation = UUID.randomUUID();
    private final UUID original = UUID.randomUUID();
    private final List<BlockPos> fences = new ArrayList<>();
    private final List<BlockBox> planes = new ArrayList<>();
    private final LinkedHashSet<BlockPos> stone = new LinkedHashSet<>();
    private final Set<BlockPos> fixture = new LinkedHashSet<>();
    private final List<List<BlockPos>> dependencies = new ArrayList<>();
    private BlockPos filtered;
    private BlockPos protectedCell;
    private BlockPos tail;
    private BlockPos shared;
    private BlockPos left;
    private BlockPos right;
    private BlockPos late;
    private BlockPos blocked;
    private Worksite site;
    private CompletableFuture<Void> scenario;
    private Awaiting awaiting;
    private String phase = "initial approval";
    private boolean done;

    private record Awaiting(Map<UUID, Integer> actions, CompletableFuture<Void> completion) {
    }

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (done) {
            return manifest.step(level, player);
        }
        try {
            if (scenario == null) {
                if (!level.hasChunkAt(player.blockPosition())) {
                    return false;
                }
                scenario = start(level, player)
                        .thenCompose(ignored -> acceptAcrossPages(level, player))
                        .thenCompose(ignored -> replanAcrossPages(level, player))
                        .thenCompose(ignored -> repairAcrossPages(level, player))
                        .thenCompose(ignored -> renewOrStop(level, player))
                        .thenCompose(ignored -> sharedDependency(level, player));
                return false;
            }
            site.tick();
            if (awaiting != null && complete(player, awaiting.actions())) {
                var ready = awaiting;
                awaiting = null;
                ready.completion().complete(null);
            }
            if (!scenario.isDone()) {
                return false;
            }
            scenario.join();
            clean(level);
            done = true;
            return false;
        } catch (RuntimeException | AssertionError failure) {
            var error = new AssertionError("Repair page probe: " + phase, unwrap(failure));
            try {
                clean(level);
            } catch (RuntimeException | AssertionError cleanup) {
                error.addSuppressed(cleanup);
            }
            throw error;
        }
    }

    private CompletableFuture<Void> start(ServerLevel level, ServerPlayer player) {
        var origin = new BlockPos(player.getBlockX() & ~15, 180, player.getBlockZ() & ~15);
        for (int i = 0; i < FENCES; i++) {
            var pos = origin.offset(1 + 3 * (i % 4), 3 * (i / 16), 1 + 3 * (i / 4 % 4));
            fences.add(pos);
            fixture.add(pos);
            fixture.add(pos.east());
        }
        for (int i = 0; i < 3; i++) {
            var from = origin.offset(2, 18 + 3 * i, 2);
            var plane = BlockBox.of(from, from.offset(7, 0, 7));
            planes.add(plane);
            plane.forEach(pos -> stone.add(pos.immutable()));
        }
        tail = origin.offset(11, 24, 2);
        stone.add(tail);
        fixture.addAll(stone);
        filtered = origin.offset(4, 26, 4);
        protectedCell = filtered.east();
        shared = origin.offset(6, 29, 6);
        left = shared.west();
        right = shared.east();
        fixture.addAll(List.of(filtered, protectedCell, shared, left, right));
        var fenceReference = origin.offset(17, 0, 1);
        var stoneReference = origin.offset(1, 0, 17);
        var columns = new LinkedHashSet<BlockPos>();
        for (int z = -8; z < 8; z++) {
            for (int x = -8; x < 8; x++) {
                if (x != 0 || z != 0) {
                    columns.add(origin.offset(16 * x + 1, 0, 16 * z + 1));
                }
            }
        }
        columns.add(origin.offset(129, 0, 1));
        columns.remove(fenceReference);
        columns.remove(stoneReference);
        var rest = columns.iterator();
        for (int i = 0; i < 4; i++) {
            var group = new ArrayList<BlockPos>(PAGE);
            if (i < 2) {
                group.add(i == 0 ? fenceReference : stoneReference);
            }
            while (group.size() < PAGE) {
                group.add(rest.next());
            }
            dependencies.add(group);
        }
        require(!rest.hasNext() && stone.size() == REVISED, "Wrong paging fixture size");
        // Only these two references are ever mutated directly. The worksite reads the others in native windows.
        fixture.addAll(List.of(fenceReference, stoneReference));
        for (var pos : fixture) {
            require(level.hasChunkAt(pos) && level.isEmptyBlock(pos), "Fixture unavailable at " + pos);
        }
        var area = BlockBox.of(origin, origin.offset(15, 30, 15));
        site = new Worksite(player);
        var claim = context();
        claim.addProperty("task", UUID.randomUUID().toString());
        var region = Values.box(area);
        region.addProperty("id", 1);
        var regions = new JsonArray();
        regions.add(region);
        claim.add("regions", regions);
        site.claimSelection(player, claim);

        var fenceParts = new JsonArray();
        fences.forEach(pos -> fenceParts.add(part(pos, "oak_fence")));
        var actions = new HashMap<UUID, Integer>();
        var initial = draft(player, original, fenceParts, dependencies.getFirst(), null)
                .thenAccept(id -> actions.put(id, FENCES));
        for (int i = 0; i < planes.size(); i++) {
            var parts = new JsonArray();
            parts.add(part(planes.get(i), "stone"));
            BlockPos protection = null;
            if (i == 0) {
                var only = part(filtered, "bricks");
                only.addProperty("only", "stone");
                parts.add(only);
                parts.add(part(protectedCell, "bricks"));
                protection = protectedCell;
            } else if (i == 2) {
                parts.add(part(tail, "stone"));
            }
            var refs = dependencies.get(i + 1);
            int count = i == 2 ? PAGE + 1 : PAGE;
            var protect = protection;
            initial = initial.thenCompose(ignored -> draft(player, original, parts, refs, protect))
                    .thenAccept(id -> actions.put(id, count));
        }
        return initial.thenCompose(ignored -> approve(player, original, actions));
    }

    private CompletableFuture<Void> acceptAcrossPages(ServerLevel level, ServerPlayer player) {
        phase = "cross-page no-write acceptance";
        states(level, stone, Blocks.STONE);
        states(level, List.of(filtered, protectedCell), Blocks.AIR);
        for (var pos : fences) {
            state(level, pos, Blocks.OAK_FENCE);
            change(level, pos.east(), Blocks.OAK_FENCE);
            require(level.getBlockState(pos).getValue(BlockStateProperties.EAST), "Fence did not connect: " + pos);
        }
        return site.verify(player, check(original)).thenCompose(first -> {
            counts(first, FENCES, 0, FENCES, 0, 3);
            var visible = items(first);
            require(visible.size() == PAGE, "Expected a full first page");
            late = fences.stream().filter(pos -> !visible.containsKey(pos)).findFirst().orElseThrow();
            var unseen = new LinkedHashSet<>(visible.keySet());
            unseen.add(late);
            rejected(decide(player, original, first, "repair_accept", unseen, null), Set.of(late));
            var all = pages(player, original, first);
            require(all.keySet().equals(Set.copyOf(fences)), "Wrong targets across acceptance pages");
            all.values().forEach(entry -> require(Values.flag(entry, "canAccept", false),
                    "Live connection was not selectable: " + entry));
            change(level, late, Blocks.BIRCH_FENCE);
            var invalid = new LinkedHashSet<>(all.keySet());
            invalid.add(filtered);
            invalid.add(protectedCell);
            invalid.add(stone.getFirst());
            rejected(decide(player, original, first, "repair_accept", invalid, null),
                    Set.of(late, filtered, protectedCell, stone.getFirst()));
            return site.verify(player, check(original));
        }).thenCompose(failed -> {
            counts(failed, FENCES, 0, FENCES, 0, 3);
            var all = pages(player, original, failed);
            var changed = all.get(late);
            require(changed != null && !Values.flag(changed, "canAccept", true)
                    && Values.required(changed, "actual").startsWith("minecraft:birch_fence"),
                    "Recheck concealed the late material change: " + changed);
            change(level, late.east(), Blocks.AIR);
            change(level, late, Blocks.OAK_FENCE);
            change(level, late.east(), Blocks.OAK_FENCE);
            return site.verify(player, check(original));
        }).thenCompose(fresh -> {
            counts(fresh, FENCES, 0, FENCES, 0, 3);
            var all = pages(player, original, fresh);
            var revisions = new HashMap<BlockPos, Long>();
            fences.forEach(pos -> revisions.put(pos, BlockRevisions.at(level.getChunkAt(pos), pos)));
            var result = decide(player, original, fresh, "repair_accept", all.keySet(), null);
            require(number(result, "pendingVerification") == FENCES, "Acceptance did not select both pages: " + result);
            // Keep the approval open even when all 65 accepted connections verify.
            change(level, stone.getFirst(), Blocks.GLASS);
            return site.verify(player, check(original)).thenApply(accepted -> {
                counts(accepted, 1, FENCES, 0, 0, 3);
                require(items(accepted).keySet().equals(Set.of(stone.getFirst())), "Acceptance hid another target");
                revisions.forEach((pos, revision) -> require(BlockRevisions.at(level.getChunkAt(pos), pos) == revision
                        && level.getBlockState(pos).getValue(BlockStateProperties.EAST),
                        "Acceptance wrote at " + pos));
                return accepted;
            });
        }).thenCompose(ignored -> {
            change(level, late, Blocks.BIRCH_FENCE);
            return site.verify(player, check(original));
        }).thenAccept(changed -> {
            counts(changed, 2, FENCES - 1, 1, 0, 3);
            require(items(changed).keySet().equals(Set.of(late, stone.getFirst())),
                    "A later change did not revoke exactly one accepted difference");
        });
    }

    private CompletableFuture<Void> replanAcrossPages(ServerLevel level, ServerPlayer player) {
        phase = "193-position revision and per-action reference isolation";
        for (var pos : fences) {
            change(level, pos.east(), Blocks.AIR);
        }
        change(level, late, Blocks.OAK_FENCE);
        for (var pos : stone) {
            if (!pos.equals(stone.getFirst())) {
                change(level, pos, Blocks.GLASS);
            }
        }
        change(level, dependencies.get(1).getFirst(), Blocks.COAL_BLOCK);
        var version = UUID.randomUUID();
        return site.verify(player, check(original)).thenCompose(report -> {
            counts(report, REVISED, 0, PAGE, 0, 3);
            var evidence = pages(player, original, report);
            require(evidence.keySet().equals(stone), "Revision evidence did not cover all four pages");
            evidence.forEach((pos, item) -> {
                difference(item, "minecraft:stone", "minecraft:glass");
                require(Values.flag(item, "canReplan", false)
                        && Values.flag(item, "requiresReplan", false) == planes.getFirst().contains(pos),
                        "An action's reference change leaked to or missed another target: " + item);
            });
            var invalid = new LinkedHashSet<>(evidence.keySet());
            invalid.addAll(List.of(late, protectedCell, filtered));
            rejected(decide(player, original, report, "repair_replan", invalid, version),
                    Set.of(late, protectedCell, filtered));
            replan(player, report, evidence.keySet(), version);

            var forbidden = revisionParts();
            forbidden.add(part(protectedCell, "bricks"));
            var stale = context();
            stale.addProperty("review", version.toString());
            stale.addProperty("request", UUID.randomUUID().toString());
            stale.addProperty("agent", "RepairPageProbe@" + conversation);
            stale.add("parts", revisionParts());
            return site.build(player, stale).thenCompose(result -> {
                require("world_changed".equals(Values.required(result, "code")) && number(result, "total") == REVISED,
                        "Replan should require a fresh reading of all changed cells: " + result);
                return reread(player, planes.getFirst().min(), tail.offset(0, 2, 7));
            }).thenCompose(ignored -> reject("Repair cannot override original protections",
                    () -> draft(player, version, forbidden, List.of(), null)))
                    .thenCompose(ignored -> draft(player, version, revisionParts(), List.of(), null))
                    .thenCompose(id -> {
                        states(level, stone, Blocks.GLASS);
                        states(level, List.of(filtered, protectedCell), Blocks.AIR);
                        return approve(player, version, Map.of(id, REVISED + 1));
                    });
        }).thenRun(() -> {
            states(level, stone, Blocks.GOLD_BLOCK);
            state(level, filtered, Blocks.BRICKS);
            state(level, protectedCell, Blocks.AIR);
        });
    }

    private CompletableFuture<Void> repairAcrossPages(ServerLevel level, ServerPlayer player) {
        phase = "mixed repair eligibility and latest targets";
        blocked = fences.getFirst();
        change(level, dependencies.getFirst().getFirst(), Blocks.COAL_BLOCK);
        change(level, blocked, Blocks.BIRCH_FENCE);
        var eligible = new LinkedHashSet<BlockPos>();
        for (var pos : stone) {
            eligible.add(pos);
            change(level, pos, Blocks.GLASS);
            if (eligible.size() == FENCES) {
                break;
            }
        }
        var version = UUID.randomUUID();
        return site.verify(player, check(original)).thenCompose(report -> {
            counts(report, FENCES + 1, 0, 1, 1, 2);
            var evidence = pages(player, original, report);
            require(Values.flag(evidence.get(blocked), "requiresReplan", false), "Changed fence reference was ignored");
            eligible.forEach(pos -> difference(evidence.get(pos), "minecraft:gold_block", "minecraft:glass"));
            var all = new LinkedHashSet<>(eligible);
            all.add(blocked);
            return site.repair(player, repair(original, report, version, all)).thenCompose(invalid -> {
                rejected(invalid, Set.of(blocked));
                states(level, eligible, Blocks.GLASS);
                return site.repair(player, repair(original, report, version, null));
            }).thenCompose(preview -> {
                var actions = retryActions(preview, FENCES);
                states(level, eligible, Blocks.GLASS);
                state(level, blocked, Blocks.BIRCH_FENCE);
                return approve(player, version, actions);
            });
        }).thenRun(() -> {
            states(level, stone, Blocks.GOLD_BLOCK);
            state(level, blocked, Blocks.BIRCH_FENCE);
        });
    }

    private CompletableFuture<Void> renewOrStop(ServerLevel level, ServerPlayer player) {
        phase = "third executed round and player renewal";
        var third = UUID.randomUUID();
        var renewed = UUID.randomUUID();
        return site.verify(player, check(original)).thenCompose(report -> {
            counts(report, 1, 0, 1, 2, 1);
            require(items(report).keySet().equals(Set.of(blocked)), "Pure repair touched the blocked position");
            replan(player, report, Set.of(blocked), third);
            var parts = new JsonArray();
            parts.add(part(blocked, "oak_fence"));
            return reread(player, blocked, blocked).thenCompose(ignored -> draft(player, third, parts, List.of(), null))
                    .thenCompose(id -> approve(player, third, Map.of(id, 1)));
        }).thenCompose(ignored -> {
            state(level, blocked, Blocks.OAK_FENCE);
            change(level, blocked.east(), Blocks.OAK_FENCE);
            return site.verify(player, check(original));
        }).thenCompose(report -> {
            counts(report, 1, 0, 1, 3, 0);
            var fence = items(report).get(blocked);
            require(fence != null && Values.flag(fence, "canAccept", false),
                    "The only remaining difference must be an acceptable connection");
            var request = repair(original, report, renewed, null);
            return reject("Player decision required", () -> CompletableFuture.completedFuture(
                    decide(player, original, report, "repair_accept", Set.of(blocked), null)))
                    .thenCompose(ignored -> reject("Player decision required", () -> site.repair(player, request)))
                    .thenCompose(ignored -> {
                        var extension = site.repairReport(player, "repair_extend", ticket(original, report));
                        require(number(extension, "additional") == 3, "Wrong player allowance: " + extension);
                        return reject("Verification is stale", () -> site.repair(player, request));
                    });
        }).thenCompose(ignored -> site.verify(player, check(original))).thenCompose(report -> {
            counts(report, 1, 0, 1, 3, 3);
            long revision = BlockRevisions.at(level.getChunkAt(blocked), blocked);
            var result = decide(player, original, report, "repair_accept", Set.of(blocked), null);
            require(number(result, "pendingVerification") == 1
                    && BlockRevisions.at(level.getChunkAt(blocked), blocked) == revision,
                    "Player-authorized acceptance did not remain no-write");
            change(level, stone.getFirst(), Blocks.GLASS);
            return site.verify(player, check(original));
        }).thenCompose(accepted -> {
            counts(accepted, 1, 1, 0, 3, 3);
            require(items(accepted).keySet().equals(Set.of(stone.getFirst())),
                    "Renewed acceptance did not verify just the fence");
            change(level, stone.getFirst(), Blocks.GOLD_BLOCK);
            change(level, blocked.east(), Blocks.AIR);
            change(level, blocked, Blocks.GLASS);
            return site.verify(player, check(original));
        }).thenCompose(report -> {
            counts(report, 1, 0, 0, 3, 3);
            return site.repair(player, repair(original, report, renewed, null)).thenAccept(preview -> {
                var id = retryActions(preview, 1).keySet().iterator().next();
                state(level, blocked, Blocks.GLASS);
                site.stop("Stopped by player");
                require("stopped".equals(Values.required(action(player, id), "phase")), "Stop did not cancel preview");
                state(level, blocked, Blocks.GLASS);
                var markers = ticket(original, report);
                markers.addProperty("points", true);
                var page = site.repairReport(player, "repair_page", markers);
                counts(page, 1, 0, 0, 3, 3);
                var points = page.getAsJsonArray("points");
                require(points.size() == 1 && points.get(0).getAsLong() == blocked.asLong(),
                        "Stop lost the remaining marker: " + page);
            });
        }).thenCompose(ignored -> site.verify(player, check(original))).thenAccept(verified -> {
            counts(verified, 1, 0, 0, 3, 3);
            var details = site.repairReport(player, "repair_page", ticket(original, verified));
            require(Values.required(items(details).get(blocked), "target").startsWith("minecraft:oak_fence")
                    && Values.required(items(details).get(blocked), "actual").equals("minecraft:glass"),
                    "Cancelled preview lost the original fence target");
            replan(player, verified, Set.of(blocked), UUID.randomUUID());
            site.stop("Cancel the fresh revision without consuming a round");
            state(level, blocked, Blocks.GLASS);
        });
    }

    private CompletableFuture<Void> sharedDependency(ServerLevel level, ServerPlayer player) {
        phase = "independent approval with shared support";
        var independent = UUID.randomUUID();
        var retry = UUID.randomUUID();
        change(level, shared, Blocks.STONE);
        var a = new JsonArray();
        a.add(part(left, "wall_torch[facing=west]"));
        var b = new JsonArray();
        b.add(part(right, "wall_torch[facing=east]"));
        return reread(player, left, right).thenCompose(ignored -> draft(player, independent, a, List.of(shared), null))
                .thenCompose(first -> draft(player, independent, b, List.of(shared), null)
                        .thenCompose(second -> approve(player, independent, Map.of(first, 1, second, 1))))
                .thenCompose(ignored -> {
                    states(level, List.of(left, right), Blocks.WALL_TORCH);
                    change(level, left, Blocks.AIR);
                    change(level, right, Blocks.AIR);
                    return site.verify(player, check(independent));
                }).thenCompose(report -> {
                    counts(report, 2, 0, 0, 0, 3);
                    require(items(report).keySet().equals(Set.of(left, right)),
                            "Independent approval inherited old targets");
                    return site.repair(player, repair(independent, report, retry, null));
                }).thenCompose(preview -> {
                    var actions = retryActions(preview, 2);
                    require(actions.size() == 2, "Retry lost independent action ownership");
                    var args = review(retry, actions.keySet());
                    return present(player, args).thenCompose(ignored -> {
                        change(level, shared, Blocks.AIR);
                        return site.prepareDesign(player, "design_approve", args);
                    }).thenCompose(rejected -> {
                        require("world_changed".equals(Values.required(rejected, "code"))
                                && pointSet(rejected.getAsJsonArray("changes")).equals(Set.of(shared)),
                                "A changed shared support did not invalidate approval: " + rejected);
                        states(level, List.of(left, right), Blocks.AIR);
                        return site.prepareDesign(player, "design_discard", args);
                    });
                }).thenCompose(ignored -> site.verify(player, check(independent))).thenAccept(changed -> {
                    counts(changed, 2, 0, 2, 0, 3);
                    require(items(changed).keySet().equals(Set.of(left, right)), "Shared support lost a dependent");
                    site.repairReport(player, "repair_close", ticket(independent, changed));
                    state(level, blocked, Blocks.GLASS);
                });
    }

    private CompletableFuture<Void> reread(ServerPlayer player, BlockPos from, BlockPos to) {
        var query = context();
        query.addProperty("source", "world");
        query.add("from", Values.point(from));
        query.add("to", Values.point(to));
        return site.measure(player, query).thenAccept(report -> require(!report.has("error"),
                "Unable to refresh the changed cells: " + report));
    }

    private JsonArray revisionParts() {
        var parts = new JsonArray();
        planes.forEach(plane -> parts.add(part(plane, "gold_block")));
        parts.add(part(tail, "gold_block"));
        parts.add(part(filtered, "bricks"));
        return parts;
    }

    private CompletableFuture<UUID> draft(ServerPlayer player, UUID version, JsonArray parts, List<BlockPos> refs,
            BlockPos protect) {
        var args = context();
        var request = UUID.randomUUID();
        args.addProperty("review", version.toString());
        args.addProperty("request", request.toString());
        args.addProperty("agent", "RepairPageProbe@" + conversation);
        args.add("parts", parts);
        if (!refs.isEmpty()) {
            args.add("depends", points(refs));
        }
        if (protect != null) {
            var protections = new JsonArray();
            protections.add(Values.box(BlockBox.of(protect)));
            args.add("protect", protections);
        }
        return site.build(player, args).thenApply(receipt -> {
            require(!receipt.has("error") && "preview".equals(Values.required(receipt, "phase"))
                    && request.equals(Values.id(receipt, "action")), "Draft failed: " + receipt);
            if (protect != null) {
                require(number(receipt, "excludedTotal") == 2, "Expected both kinds of exclusion: " + receipt);
            }
            return request;
        });
    }

    private CompletableFuture<Void> approve(ServerPlayer player, UUID version, Map<UUID, Integer> actions) {
        var args = review(version, actions.keySet());
        return present(player, args).thenCompose(ignored -> site.prepareDesign(player, "design_approve", args))
                .thenCompose(result -> {
                    require(Values.flag(result, "started", false), "Approval did not start: " + result);
                    var completion = new CompletableFuture<Void>();
                    require(awaiting == null, "Another approval is still in flight");
                    awaiting = new Awaiting(actions, completion);
                    return completion;
                });
    }

    private CompletableFuture<JsonObject> present(ServerPlayer player, JsonObject args) {
        return site.prepareDesign(player, "design_present", args).thenApply(result -> {
            require(Values.flag(result, "presented", false), "Preview was not presentable: " + result);
            return result;
        });
    }

    private boolean complete(ServerPlayer player, Map<UUID, Integer> actions) {
        for (var entry : actions.entrySet()) {
            var receipt = action(player, entry.getKey());
            var status = Values.required(receipt, "phase");
            if (status.equals("running") || status.equals("queued")) {
                return false;
            }
            require(status.equals("complete") && number(receipt, "changed") == entry.getValue(),
                    "Unexpected completed action: " + receipt);
        }
        return true;
    }

    private JsonObject action(ServerPlayer player, UUID id) {
        var args = context();
        args.addProperty("action", id.toString());
        return site.action(player, args);
    }

    private JsonObject review(UUID version, Set<UUID> actions) {
        var args = context();
        args.addProperty("version", version.toString());
        var ids = new HashSet<String>();
        actions.forEach(id -> ids.add(id.toString()));
        args.add("actions", AtelierPackets.designActions(ids));
        return args;
    }

    private JsonObject context() {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        return args;
    }

    private JsonObject check(UUID design) {
        var args = context();
        args.addProperty("design", design.toString());
        return args;
    }

    private JsonObject ticket(UUID design, JsonObject report) {
        var args = check(design);
        args.addProperty("ticket", Values.required(report, "ticket"));
        return args;
    }

    private JsonObject repair(UUID design, JsonObject report, UUID version, Set<BlockPos> selected) {
        var args = ticket(design, report);
        args.addProperty("review", version.toString());
        if (selected != null) {
            args.add("positions", points(selected));
        }
        return args;
    }

    private JsonObject decide(ServerPlayer player, UUID design, JsonObject report, String operation,
            Set<BlockPos> selected, UUID version) {
        var args = ticket(design, report);
        if (selected.size() > PAGE && selected.size() <= number(report, "remaining")) {
            var ordered = List.copyOf(selected);
            var upload = ticket(design, report);
            String selection = UUID.randomUUID().toString();
            upload.addProperty("selection", selection);
            upload.addProperty("decision", operation);
            for (int offset = 0; offset < ordered.size();) {
                int end = Math.min(offset + PAGE, ordered.size());
                upload.addProperty("offset", offset);
                upload.add("positions", points(ordered.subList(offset, end)));
                var reply = site.repairReport(player, "repair_select", upload);
                require(number(reply, "nextOffset") == end, "Wrong decision upload offset");
                offset = end;
            }
            args.addProperty("selection", selection);
            args.addProperty("count", selected.size());
        } else {
            args.add("positions", points(selected));
        }
        args.addProperty("reason", "Choose the final block for every inspected position");
        if (version != null) {
            args.addProperty("review", version.toString());
        }
        return site.repairReport(player, operation, args);
    }

    private void replan(ServerPlayer player, JsonObject report, Set<BlockPos> selected, UUID version) {
        var result = decide(player, original, report, "repair_replan", selected, version);
        require(Values.flag(result, "replan", false), "Revision did not select the whole set: " + result);
    }

    private Map<BlockPos, JsonObject> pages(ServerPlayer player, UUID design, JsonObject first) {
        var result = items(first);
        var page = first;
        while (page.has("nextOffset")) {
            int offset = number(page, "nextOffset");
            require(offset == result.size(), "Audit cursor skipped or repeated a row: " + offset);
            var args = ticket(design, first);
            args.addProperty("offset", offset);
            page = site.repairReport(player, "repair_page", args);
            require(number(page, "offset") == offset && page.get("ticket").equals(first.get("ticket")),
                    "Pages did not share one evidence ticket: " + page);
            counts(page, number(first, "remaining"), number(first, "accepted"), number(first, "blocked"),
                    number(first, "rounds"), number(first, "roundsLeft"));
            items(page).forEach((pos, entry) -> require(result.putIfAbsent(pos, entry) == null,
                    "Duplicate audit position: " + pos));
        }
        require(result.size() == number(first, "remaining"), "Incomplete paged evidence");
        return result;
    }

    private static Map<BlockPos, JsonObject> items(JsonObject page) {
        var result = new HashMap<BlockPos, JsonObject>();
        var differences = page.getAsJsonArray("differences");
        require(differences != null && differences.size() <= PAGE, "Invalid evidence page: " + page);
        differences.forEach(entry -> {
            var item = entry.getAsJsonObject();
            require(result.putIfAbsent(Values.point(item, "at"), item) == null, "Duplicate evidence row: " + item);
        });
        return result;
    }

    private static Map<UUID, Integer> retryActions(JsonObject preview, int expected) {
        var actions = new HashMap<UUID, Integer>();
        retryAction(preview, actions);
        if (preview.has("parts")) {
            preview.getAsJsonArray("parts").forEach(part -> retryAction(part.getAsJsonObject(), actions));
        }
        require(actions.values().stream().mapToInt(Integer::intValue).sum() == expected,
                "Wrong retry selected: " + preview);
        return actions;
    }

    private static void retryAction(JsonObject preview, Map<UUID, Integer> actions) {
        require("preview".equals(Values.required(preview, "phase")) && number(preview, "changed") == 0
                && actions.putIfAbsent(Values.id(preview, "action"), number(preview, "planned")) == null,
                "Retry was not a distinct unexecuted preview: " + preview);
    }

    private static void counts(JsonObject report, int remaining, int accepted, int blocked, int rounds, int left) {
        require(number(report, "remaining") == remaining && number(report, "accepted") == accepted
                && number(report, "blocked") == blocked && number(report, "rounds") == rounds
                && number(report, "roundsLeft") == left, "Wrong verification state: " + report);
    }

    private static void difference(JsonObject item, String target, String actual) {
        require(item != null && target.equals(Values.required(item, "target"))
                && actual.equals(Values.required(item, "actual")), "Wrong approved/live block: " + item);
    }

    private static int number(JsonObject value, String key) {
        require(value.has(key), "Missing " + key + ": " + value);
        return value.get(key).getAsInt();
    }

    private static JsonObject part(BlockBox box, String block) {
        var part = Values.box(box);
        part.addProperty("block", block);
        return part;
    }

    private static JsonObject part(BlockPos pos, String block) {
        return part(BlockBox.of(pos), block);
    }

    private static JsonArray points(Iterable<BlockPos> positions) {
        var points = new JsonArray();
        positions.forEach(pos -> points.add(Values.point(pos)));
        return points;
    }

    private static Set<BlockPos> pointSet(JsonArray points) {
        var result = new HashSet<BlockPos>();
        points.forEach(point -> require(result.add(Values.point(point, "positions")), "Duplicate point: " + point));
        return result;
    }

    private static void rejected(JsonObject result, Set<BlockPos> expected) {
        require(result.has("unselectable") && pointSet(result.getAsJsonArray("unselectable")).equals(expected)
                && !result.has("pendingVerification") && !result.has("replan") && !result.has("action"),
                "Mixed decision was not rejected as a whole: " + result);
    }

    private static CompletableFuture<Void> reject(String message, Supplier<CompletableFuture<?>> request) {
        try {
            return request.get().handle((result, failure) -> {
                require(failure != null && unwrap(failure).getMessage().contains(message),
                        "Expected rejection containing '" + message + "', got " + (failure == null ? result : failure));
                return null;
            });
        } catch (RuntimeException failure) {
            require(unwrap(failure).getMessage().contains(message), "Wrong rejection: " + failure);
            return CompletableFuture.completedFuture(null);
        }
    }

    private static Throwable unwrap(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    private static void change(ServerLevel level, BlockPos pos, Block block) {
        require(level.setBlock(pos, block.defaultBlockState(), Block.UPDATE_ALL), "Could not change " + pos);
    }

    private static void state(ServerLevel level, BlockPos pos, Block block) {
        require(level.getBlockState(pos).is(block),
                "At " + pos + ": expected " + block + ", got " + level.getBlockState(pos));
    }

    private static void states(ServerLevel level, Iterable<BlockPos> positions, Block block) {
        positions.forEach(pos -> state(level, pos, block));
    }

    private void clean(ServerLevel level) {
        if (site != null) {
            try {
                site.close();
            } finally {
                site.clearClaims();
                for (var pos : fixture) {
                    if (level.hasChunkAt(pos)) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    }
                }
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
