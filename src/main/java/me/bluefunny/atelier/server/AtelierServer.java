package me.bluefunny.atelier.server;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiConsumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.level.Level;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlueprintUploads;
import me.bluefunny.atelier.edit.ConstructionWrites;
import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.edit.StructureUploads;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.survey.SceneData;

public final class AtelierServer {
    private static final Map<String, AtelierPermission> MANAGEMENT_CAPABILITIES = Map.of(
            "selectionManage", AtelierPermission.SELECTION_MANAGE,
            "selectionConfigure", AtelierPermission.SELECTION_CONFIGURE,
            "scratchManage", AtelierPermission.SCRATCH_MANAGE,
            "scratchConfigure", AtelierPermission.SCRATCH_CONFIGURE,
            "nbtConfigure", AtelierPermission.NBT_CONFIGURE);

    private final Map<ServerLevel, Map<UUID, Worksite>> worlds = new HashMap<>();

    private final Map<ServerLevel, HistoryStorage> histories = new HashMap<>();
    private final ScratchSpace scratch = new ScratchSpace();
    private final Map<UUID, ServerGamePacketListenerImpl> connections = new HashMap<>();
    private final Map<UUID, ServerGamePacketListenerImpl> historyConnections = new HashMap<>();
    private final ManagementServer management = new ManagementServer();
    private final SelectionVisit selectionVisits = new SelectionVisit();
    private final AnnotationStream annotations = new AnnotationStream();
    private final SelectionOutlineStream selectionOutlines = new SelectionOutlineStream();
    private final Map<UUID, LinkedHashMap<Long, Reply>> replies = new HashMap<>();

    @FunctionalInterface
    private interface Check {
        void require(ServerPlayer player);
    }

    private record Gate(boolean use, boolean masked, Check check) {

        private static final Gate OWN = new Gate(false, false, player -> {
        });
        private static final Gate SELECTION = new Gate(false, true, player -> {
        });
        private static final Gate CONTROL = new Gate(true, true, player -> {
        });
        private static final Gate READ = new Gate(true, true,
                player -> requireRead(AtelierPermission.READ.decision(player)));
        private static final Gate PROTECTION = new Gate(true, true, READ.check());
        private static final Gate BUILD = new Gate(true, true, AtelierServer::requireBuild);

        static Gate checked(Check check) {
            return new Gate(true, true, check);
        }
    }

    private static final class AccessFailure extends IllegalStateException {
        private final String code;

        AccessFailure(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    static void require(Decision decision, String denied) {
        if (decision == Decision.UNAVAILABLE) {
            throw new AccessFailure("access_pending", "Permission is temporarily unverifiable. Work is paused.");
        }
        if (decision == Decision.DENIED) {
            throw new AccessFailure("access_revoked", denied);
        }
    }

    private static Decision readDecision(ServerPlayer player, Decision use) {
        return use == Decision.DENIED ? use : use.and(AtelierPermission.READ.decision(player));
    }

    private static void requireRead(Decision decision) {
        require(decision, "World read access requires atelier.read and Atelier use.");
    }

    private static void requireBuild(ServerPlayer player) {
        requireRead(AtelierPermission.READ.decision(player));
        require(AtelierPermission.BUILD.decision(player), "World construction requires atelier.build.");
        require(WorkOrigin.axiomDecision(player, AxiomPermission.BUILD_SECTION),
                "World construction requires Axiom section editing. Check Axiom's permissions and activation.");
    }

    private Gate requestGate(String tool, JsonObject args) {
        String op = Values.text(args, "op", "");
        return switch (tool) {
            case "management", "scratch_settings", "selection_access", "selection_outlines", "selection_visit",
                    "selection_stash", "atelier_axiom" ->
                Gate.OWN;
            case "selection_masks", "selection_restored" -> Gate.SELECTION;
            case "receipt_lookup", "design_discard", "design_cancel_approval", "design_revise" -> Gate.CONTROL;
            case "selection_claim" -> args.get("regions") instanceof JsonArray regions && regions.isEmpty()
                    ? Gate.SELECTION
                    : Gate.READ;
            case "atelier_action" -> switch (op) {
                case "stop" -> Gate.SELECTION;
                case "", "list", "status", "details", "parameters", "readable", "change_page" -> Gate.READ;
                default -> Gate.BUILD;
            };
            case "atelier_project" -> op.equals("projects")
                    ? Gate.CONTROL
                    : Set.of("put", "remove").contains(op) && "protect".equals(Values.text(args, "kind", ""))
                            ? Gate.PROTECTION
                            : Gate.READ;
            case "atelier_survey", "axiom_scene", "scene",
                    "projection_view", "repair_check", "repair_page", "repair_manifest", "repair_accept",
                    "repair_replan", "repair_extend", "repair_close" ->
                Gate.READ;
            case "repair_select" -> "repair_apply".equals(Values.text(args, "decision", "")) ? Gate.BUILD : Gate.READ;
            case "annotation_shared", "annotation_commit" -> {
                boolean read = AtelierPackets.readOnly(tool, args);
                yield Gate.checked(viewer -> AnnotationWork.require(viewer, read));
            }
            case "atelier_entity", "entity_commit" -> {
                boolean read = AtelierPackets.readOnly(tool, args);
                yield Gate.checked(viewer -> EntityWork.require(viewer, read));
            }
            case "atelier_nbt" -> Gate.checked(viewer -> NbtTools.requireAccess(viewer, site(viewer), scratch, args));
            case "atelier_scratch" -> {
                Check check = viewer -> scratch.requireAccess(viewer, args);
                // Neither lease cleanup nor the exact allocation lookup returns block contents.
                yield op.equals("release") || op.equals("read") && args.has("request") && !args.has("lease")
                        ? new Gate(true, false, check)
                        : Gate.checked(check);
            }
            case "structure_export" -> Gate.checked(viewer -> Structures.requireExportAccess(viewer, args));
            case "blueprint_get", "blueprint_upload", "structure_import" -> {
                if (tool.equals("structure_import") && !args.has("shared")) {
                    yield Gate.checked(Structures.ImportAccess.BLOCKS::require);
                }
                // Keep only the permission recipe in receipts, not compressed blueprint pages.
                boolean contents = Values.flag(args, "contents", false);
                var access = new JsonObject();
                access.addProperty("contents", contents);
                if (tool.equals("blueprint_upload")) {
                    yield Gate.checked(viewer -> BlueprintUploads.require(viewer, access));
                }
                var building = tool.equals("structure_import");
                var placement = contents ? Structures.ImportAccess.CONTENTS : Structures.ImportAccess.BLOCKS;
                yield Gate.checked(viewer -> {
                    Structures.requireExportAccess(viewer, access);
                    if (building) {
                        placement.require(viewer);
                    }
                });
            }
            default -> Gate.BUILD;
        };
    }

    private Gate instrumentGate(ServerPlayer player, String tool, JsonObject args, Gate gate) {
        AxiomTool.Instruments tools;
        if (tool.equals("axiom_buffer") || tool.equals("axiom_apply")) {
            tools = site(player).canvasTools(args);
        } else if (tool.equals("axiom_scene") && !Values.flag(args, "abandon", false)) {
            tools = args.has("canvas") ? site(player).canvasTools(args) : AxiomTool.instruments(args);
        } else if (tool.equals("atelier_build") && nativeShape(args)) {
            tools = new AxiomTool.Instruments(Set.of(AxiomTool.SHAPE), false);
            args.addProperty("op", "shape");
            args.addProperty("instrument", "shape");
        } else {
            return gate;
        }

        tools.require(player);
        return Gate.checked(viewer -> {
            gate.check().require(viewer);
            tools.require(viewer);
        });
    }

    // Receipts retain an authorization recipe, never a transported structure, patch body or level.
    private Gate receiptGate(String tool, JsonObject args, Gate original, boolean stop) {
        if (!AtelierPackets.receiptLookup(tool, args)) {
            return null;
        }

        if (tool.equals("atelier_scratch")) {
            var lease = Values.id(args, "lease");
            String conversation = Values.required(args, "conversation");
            return Gate.checked(viewer -> scratch.requireExportReceiptAccess(viewer, conversation, lease));
        }
        return stop ? Gate.READ : tool.equals("atelier_nbt") ? Gate.BUILD : original.use() ? original : null;
    }

    private record Reply(ResourceKey<Level> dimension, String conversation, SelectionAccess mask, long generation,
            Gate gate, UUID action, boolean groupStop, String json) {
    }

    private void remember(Outstanding request, UUID action, boolean groupStop, String json) {
        var cache = replies.computeIfAbsent(request.player().getUUID(), ignored -> new LinkedHashMap<>());
        cache.put(request.id(), new Reply(request.level().dimension(), request.conversation(), request.mask(),
                request.generation(), request.receiptGate(), action, groupStop, json));
        while (cache.size() > 64 || cache.size() > 1
                && cache.values().stream().mapToLong(r -> r.json().length()).sum() > 1_000_000) {
            cache.pollFirstEntry();
        }
    }

    private JsonObject lookup(ServerPlayer player, JsonObject args) {
        long id = args.get("sequence").getAsLong();
        String scope = Values.text(args, "conversation", "");
        var level = WorkOrigin.level(player);
        var mask = SelectionAccess.current(player);
        long generation = access.get(player.getUUID()).generation();
        var cache = replies.get(player.getUUID());
        var reply = cache == null ? null : cache.get(id);
        if (reply != null && reply.dimension().equals(level.dimension()) && reply.conversation().equals(scope)
                && reply.generation() == generation && reply.mask() == mask) {
            try {
                reply.gate().check().require(player);
                var receipt = JsonParser.parseString(reply.json()).getAsJsonObject();
                if (reply.action() == null || actionReceiptAllowed(player, reply.action(), scope, receipt)) {
                    if (reply.groupStop()) {
                        int offset = Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE);
                        int limit = Values.integer(args, "limit", 128, 1, 128);
                        receipt = stopPage(receipt, id, offset, limit);
                        if (!stopReceiptAllowed(player, scope, receipt)) {
                            return receiptStatus("receiptUnavailable");
                        }
                        receipt.addProperty("receiptFound", true);
                    }
                    return receipt;
                }
            } catch (AccessFailure denied) {
                if (denied.code.equals("access_pending")) {
                    throw denied;
                }
            } catch (Structures.AccessFailure denied) {
                if (denied.code().equals("access_pending")) {
                    throw denied;
                }
            } catch (IllegalStateException | IllegalArgumentException denied) {
                // The operation's narrower authority no longer permits this receipt.
            }
        }

        for (var wait : outstanding) {
            if (wait.id() == id && wait.player() == player && wait.level() == level && wait.mask() == mask
                    && wait.receiptGate() != null && wait.conversation().equals(scope)
                    && wait.generation() == generation) {
                wait.receiptGate().check().require(player);
                return receiptStatus("receiptPending");
            }
        }
        return receiptStatus("receiptUnavailable");
    }

    private static JsonObject receiptStatus(String field) {
        var result = new JsonObject();
        result.addProperty(field, true);
        return result;
    }

    private Worksite existingSite(ServerPlayer player) {
        return worlds.getOrDefault(WorkOrigin.level(player), Map.of()).get(player.getUUID());
    }

    private boolean actionReceiptAllowed(ServerPlayer player, UUID action, String conversation, JsonObject receipt) {
        var site = existingSite(player);
        return site != null && site.requireActionReceipt(player, action, conversation)
                && (!(receipt.get("parts") instanceof JsonArray parts)
                        || actionReceiptsAllowed(player, site, conversation, parts));
    }

    private boolean stopReceiptAllowed(ServerPlayer player, String conversation, JsonObject receipt) {
        return actionReceiptsAllowed(player, existingSite(player), conversation, receipt.getAsJsonArray("actions"));
    }

    private static boolean actionReceiptsAllowed(ServerPlayer player, Worksite site, String conversation,
            JsonArray receipts) {
        for (var row : receipts) {
            if (site == null || !site.requireActionReceipt(player, Values.id(row.getAsJsonObject(), "action"),
                    conversation)) {
                return false;
            }
        }
        return true;
    }

    private final Map<UUID, Access> access = new HashMap<>();
    private final Map<UUID, JsonObject> capabilities = new HashMap<>();

    // Keep the last confirmed grant through a provider outage; no operation uses it to bypass a live check.
    private record Access(Decision use, Decision read, Decision confirmedRead, boolean granted, boolean outlines,
            long generation) {
    }

    private Access refresh(ServerPlayer player) {
        var id = player.getUUID();
        var node = AtelierPermission.USE.decision(player);
        var use = Atelier.useDecision(player, node);
        // The human-only outline stream requires both Atelier nodes, not access to Axiom tools.
        var outlineRead = readDecision(player, node);
        var read = use.and(outlineRead);
        boolean outlines = outlineRead == Decision.ALLOWED && use != Decision.UNAVAILABLE;
        var old = access.get(id);
        if (old != null && old.use() == use && old.read() == read && old.outlines() == outlines) {
            if (use == Decision.DENIED) {
                WorkOrigin.stopped(player);
            }
            return old;
        }

        boolean revoked = use == Decision.DENIED && old != null && old.granted();
        boolean granted = use == Decision.ALLOWED || use == Decision.UNAVAILABLE && old != null && old.granted();
        var previousRead = old == null ? Decision.UNAVAILABLE : old.confirmedRead();
        var confirmedRead = read == Decision.UNAVAILABLE ? previousRead : read;
        boolean readChanged = previousRead != Decision.UNAVAILABLE && confirmedRead != previousRead;
        long generation = old == null ? 0 : old.generation() + (revoked || readChanged ? 1 : 0);
        var next = new Access(use, read, confirmedRead, granted, outlines, generation);
        access.put(id, next);
        if (old != null && (old.use() == Decision.ALLOWED && use != Decision.ALLOWED || old.read() != read)) {
            AtelierPackets.discardRequestParts(player);
        }
        if (revoked || readChanged) {
            invalidateReadReceipts(id);
        }
        if (revoked) {
            stopPlayer(id, "Atelier access revoked");
            WorkOrigin.revoke(player);
            scratch.revoke(id);
        }
        if (use == Decision.DENIED) {
            WorkOrigin.stopped(player);
        }
        publishAccess(player, next, true);
        return next;
    }

    private static void capability(JsonObject result, String action, Decision decision, String reason) {
        var state = new JsonObject();
        state.addProperty("allowed", decision == Decision.ALLOWED);
        if (decision != Decision.ALLOWED) {
            state.addProperty("reason", decision == Decision.UNAVAILABLE ? "access_pending" : reason);
        }
        result.add(action, state);
    }

    private void publishAccess(ServerPlayer player, Access grant, boolean changed) {
        if (!ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            return;
        }

        var personal = new JsonObject();
        String readReason = "atelier.read";
        if (grant.use() == Decision.DENIED) {
            readReason = AtelierPermission.USE.decision(player) == Decision.DENIED
                    ? "atelier.use"
                    : WorkOrigin.axiomPermissionDecision(player, AxiomPermission.USE) == Decision.DENIED
                            ? "axiom_use"
                            : "axiom_activation";
        }
        capability(personal, "readWorld", grant.read(), readReason);
        capability(personal, "requestChunks", grant.read().and(WorkOrigin.axiomDecision(player,
                AxiomPermission.CHUNK_REQUEST)), grant.read() == Decision.DENIED ? "readWorld" : "axiom_chunk_request");
        var buildNode = AtelierPermission.BUILD.decision(player);
        var build = grant.read().and(buildNode).and(WorkOrigin.axiomDecision(player, AxiomPermission.BUILD_SECTION));
        capability(personal, "build", build,
                grant.read() == Decision.DENIED
                        ? "readWorld"
                        : buildNode == Decision.DENIED ? "atelier.build" : "axiom_build_section");
        capability(personal, "scratch", ScratchSpace.useDecision(player), "atelier.scratch.use");
        for (var entry : MANAGEMENT_CAPABILITIES.entrySet()) {
            capability(personal, entry.getKey(), entry.getValue().decision(player), entry.getValue().node);
        }
        var importNode = AtelierPermission.STRUCTURE_IMPORT.decision(player);
        var canImport = build.and(importNode).and(WorkOrigin.axiomDecision(player, AxiomPermission.CAN_IMPORT_BLOCKS));
        capability(personal, "structureImport", canImport,
                build == Decision.DENIED
                        ? "build"
                        : importNode == Decision.DENIED ? "atelier.structure.import" : "axiom_import_blocks");
        var share = AtelierPermission.STRUCTURE_SHARE.decision(player);
        capability(personal, "structureShare", canImport.and(share),
                canImport == Decision.DENIED ? "structureImport" : "atelier.structure.share");
        var exportNode = AtelierPermission.STRUCTURE_EXPORT.decision(player);
        capability(personal, "structureExport", grant.read().and(exportNode)
                .and(WorkOrigin.axiomDecision(player, AxiomPermission.CAN_EXPORT_BLOCKS)),
                grant.read() == Decision.DENIED
                        ? "readWorld"
                        : exportNode == Decision.DENIED ? "atelier.structure.export" : "axiom_export_blocks");
        personal.add("nbt", scratch.nbtCapabilities(player));
        var previous = capabilities.put(player.getUUID(), personal);
        if (!changed && personal.equals(previous)) {
            return;
        }

        var event = new JsonObject();
        management.settings(event);
        event.addProperty("usageAllowed", grant.granted());
        selectionOutlines.writeAccess(player, event, grant.outlines());
        event.addProperty("accessPending", grant.use() == Decision.UNAVAILABLE);
        event.addProperty("accessGeneration", grant.generation());
        event.add("capabilities", personal);
        if (grant.read() != Decision.ALLOWED) {
            annotations.invalidateBaseline(player);
        }
        ServerPlayNetworking.send(player, new AtelierPackets.Display(event.toString()));
        if (grant.read() == Decision.ALLOWED && previous != null
                && !previous.getAsJsonObject("readWorld").get("allowed").getAsBoolean()) {
            // A site tick can see recovery first. The client ignores any replay before this access event.
            var site = existingSite(player);
            if (site != null) {
                site.invalidateProjectionBaseline();
            }
        }
    }

    private void invalidateReadReceipts(UUID owner) {
        replies.remove(owner);
        for (var sites : worlds.values()) {
            var site = sites.get(owner);
            if (site != null) {
                site.invalidateRepairAccess();
            }
        }
    }

    private void stopPlayer(UUID owner, String reason) {
        for (var sites : worlds.values()) {
            var site = sites.get(owner);
            if (site != null) {
                site.clearClaims();
                try {
                    site.stop(reason);
                } finally {
                    site.discardRepairs();
                }
            }
        }
    }

    private void joined(ServerGamePacketListenerImpl connection) {
        var player = connection.player;
        var previous = connections.put(player.getUUID(), connection);
        if (previous != null && previous != connection) {
            var departing = previous.player;
            retireConnection(previous, departing);
            clearOwner(departing);
        }
        management.joined(player.getUUID());
        scratch.join(player);
    }

    private void disconnected(MinecraftServer server, ServerGamePacketListenerImpl connection, ServerPlayer player) {
        retireConnection(connection, player);
        var owner = player.getUUID();
        var current = server.getPlayerList().getPlayer(owner);
        if ((current == null || current == player || current.connection == connection)
                && connections.remove(owner, connection)) {
            clearOwner(player);
        }
    }

    private void retireConnection(ServerGamePacketListenerImpl connection, ServerPlayer player) {
        selectionOutlines.leave(connection);
        selectionVisits.disconnect(player);
        WorkOrigin.disconnect(player);
        outstanding.removeIf(wait -> wait.player().connection == connection);
    }

    private void clearOwner(ServerPlayer player) {
        var owner = player.getUUID();
        scratch.leave(owner);
        SelectionAccess.leave(owner);
        access.remove(owner);
        capabilities.remove(owner);
        annotations.leave(owner);
        invalidateReadReceipts(owner);
        stopPlayer(owner, "Disconnected");
        historyPreference(player, false);
    }

    public void register() {
        AtelierPackets.register(this::receive);
        // The camera may fly below build height; simulated players still obey the trial bounds.
        ServerLivingEntityEvents.ALLOW_DAMAGE
                .register((entity, source, amount) -> !(entity instanceof ServerPlayer player
                        && source.is(DamageTypes.FELL_OUT_OF_WORLD) && scratch.visiting(player)));
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> SiteMarks.loaded(level, chunk));
        ServerChunkEvents.CHUNK_UNLOAD.register(SiteMarks::unloaded);
        // Axiom reports personal and server licenses on the client. Trust that report only for
        // this connection's archive lifetime. It cannot grant access to a world, action or other owner.
        ServerPlayNetworking.registerGlobalReceiver(AtelierPackets.HISTORY_TYPE, (packet, context) -> {
            var player = context.player();
            if (connected(context.server(), player)) {
                historyPreference(player, packet.persistent());
            }
        });
        ConstructionWrites.register();
        ServerTickEvents.START_SERVER_TICK.register(server -> {
            management.tick(server);
            selectionVisits.tick(server);
            for (var player : server.getPlayerList().getPlayers()) {
                if ((access.containsKey(player.getUUID())
                        || ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE))
                        && WorkOrigin.finishDeparture(player)) {
                    WorkOrigin.reconcile(player);
                    var grant = refresh(player);
                    boolean periodic = server.getTickCount() % 20 == 0;
                    if (periodic) {
                        publishAccess(player, grant, false);
                    }
                    annotations.tick(player, grant.read() == Decision.ALLOWED, periodic);
                    selectionOutlines.tick(player, grant.outlines());
                } else {
                    annotations.withdraw(player);
                    selectionOutlines.tick(player, false);
                }
            }
            if (server.getTickCount() % 200 == 0) {
                outstanding.removeIf(wait -> !connected(server, wait.player()));
                for (var wait : outstanding) {
                    var player = wait.player();
                    var grant = access.get(player.getUUID());
                    boolean inWorld = wait.travel()
                            || WorkOrigin.finishDeparture(player) && WorkOrigin.level(player) == wait.level();
                    if (inWorld && (!wait.gate().use() || grant != null && grant.use() == Decision.ALLOWED
                            && grant.generation() == wait.generation())
                            && (!wait.gate().masked() || wait.mask() == SelectionAccess.current(player))) {
                        ServerPlayNetworking.send(player,
                                new AtelierPackets.Reply(wait.id(), AtelierPackets.WORKING));
                    }
                }
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(scratch::maintain);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            management.stop();
            selectionVisits.stop();
            for (var connection : connections.values()) {
                var player = connection.player;
                WorkOrigin.disconnect(player);
                SelectionAccess.leave(player.getUUID());
            }
            connections.clear();
            historyConnections.clear();
            outstanding.clear();
            replies.clear();
            access.clear();
            capabilities.clear();
            annotations.clear();
            selectionOutlines.clear();
            scratch.leave(null);
        });
        ServerTickEvents.END_LEVEL_TICK.register(level -> {
            var sites = worlds.get(level);
            if (sites != null) {
                long active = Math.max(1, sites.values().stream().filter(Worksite::active).count());
                var load = level.getServer().getCurrentSmoothedTickTime();
                long nanos = load >= 40 ? 1_500_000 : 4_000_000;
                for (var site : sites.values()) {
                    site.schedule(Math.max(100_000, nanos / active));
                }
                SiteMarks.get(level).maintain();
            }
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> joined(handler));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            // Fabric can fire channel inactivity on Netty before the server handles the logout.
            var player = handler.player;
            server.execute(() -> disconnected(server, handler, player));
        });

        ServerLevelEvents.LOAD.register((server, level) -> {
            if (!ScratchSpace.isScratch(level.dimension())) {
                SelectionAccess.refresh(level);
            }
        });
        ServerLevelEvents.UNLOAD.register((server, level) -> {
            annotations.unload(level);
            selectionOutlines.unload(level);
            outstanding.removeIf(wait -> wait.level() == level);
            replies.values()
                    .forEach(cache -> cache.values().removeIf(reply -> reply.dimension().equals(level.dimension())));
            var sites = worlds.remove(level);
            if (sites != null) {
                try {
                    sites.values().forEach(site -> site.close());
                } finally {
                    var storage = histories.remove(level);
                    if (storage != null) {
                        storage.close();
                    }
                }
            }
        });
    }

    private record Outstanding(ServerPlayer player, ServerLevel level, long id, boolean travel, Gate gate,
            long generation, String conversation, SelectionAccess mask, Gate receiptGate) {
    }

    private final Set<Outstanding> outstanding = new HashSet<>();

    private static boolean connected(MinecraftServer server, ServerPlayer player) {
        return !player.hasDisconnected() && server.getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private void receive(ServerPlayer player, AtelierPackets.Request request) {
        var server = player.level().getServer();
        if (!server.isSameThread()) {
            server.execute(() -> receive(player, request));
            return;
        }
        if (!connected(server, player)) {
            return;
        }

        String tool = request.tool();
        try {
            if (!WorkOrigin.finishDeparture(player)) {
                if (tool.equals("selection_visit") || tool.equals("management")
                        && Values.text(AtelierPackets.parseArguments(request), "op", "").equals("visit")) {
                    throw new IllegalStateException("visit_pending");
                }
                throw new AccessFailure("access_pending", "Return to the original world is still pending.");
            }
            var level = WorkOrigin.level(player);
            if (!level.dimension().identifier().equals(request.dimension())) {
                throw new IllegalStateException("Player changed dimension");
            }

            var args = AtelierPackets.parseArguments(request);
            var generation = args.remove("accessGeneration");
            var admission = requestGate(tool, args);
            String op = Values.text(args, "op", "");
            boolean stop = tool.equals("atelier_action") && op.equals("stop");
            var grant = admission.use() || stop ? refresh(player) : null;
            if (admission.use()) {
                require(grant.use(), "Atelier use requires atelier.use and active Axiom access.");
                checkGeneration(grant, generation == null ? 0 : generation.getAsLong());
            }
            AtelierPackets.checkArguments(request, args);
            admission.check().require(player);
            var gate = instrumentGate(player, tool, args, admission);

            String conversation = Values.text(args, "conversation", "");
            if (stop) {
                AtelierPackets.discardRequestParts(player);
                if (!args.has("action")) {
                    scratch.cancelValidations(player.getUUID(), conversation);
                }
            }
            boolean visiting = tool.equals("scratch_settings") && AtelierPackets.visit(args)
                    || tool.equals("selection_visit") || tool.equals("management") && op.equals("visit");
            long serial = grant == null ? 0 : grant.generation();
            boolean sideEffect = !AtelierPackets.readOnly(tool, args);
            if (tool.equals("selection_masks") && !args.has("dimension") && Values.flag(args, "restore", false)
                    && !ScratchSpace.isScratch(level.dimension())) {
                ProjectBook.get(level, player.getUUID()).migrateProtections(level, player);
            }
            var waiting = new Outstanding(player, level, request.id(), visiting, gate, serial, conversation,
                    SelectionAccess.current(player), receiptGate(tool, args, gate, stop));
            var publication = publication(tool, op, args);
            CompletableFuture<JsonObject> result;
            try {
                result = dispatch(player, tool, args, serial);
            } catch (RuntimeException failure) {
                result = CompletableFuture.failedFuture(failure);
            }
            if (!result.isDone()) {
                outstanding.add(waiting);
            }
            result.whenComplete((reply, failure) -> {
                if (server.isSameThread()) {
                    complete(server, waiting, publication, sideEffect, stop, reply, failure);
                } else {
                    server.execute(() -> complete(server, waiting, publication, sideEffect, stop, reply, failure));
                }
            });
        } catch (RuntimeException failure) {
            var error = failure instanceof JsonParseException
                    ? Values.error("Malformed Atelier tool arguments.")
                    : failed(failure, player, "", false);
            if (failure instanceof AccessFailure || failure instanceof Structures.AccessFailure
                    || failure instanceof IllegalArgumentException
                    || failure instanceof JsonParseException) {
                error.addProperty("submission", "rejected");
            }
            send(player, request.id(), error, false);
        }
    }

    private static void checkGeneration(Access grant, long generation) {
        if (grant.generation() != generation) {
            throw new AccessFailure("access_changed", "Atelier permissions changed. Refresh before a new request.");
        }
    }

    private BiConsumer<ServerPlayer, JsonObject> publication(String tool, String op, JsonObject args) {
        return switch (tool) {
            case "atelier_scratch" -> op.equals("limits")
                    ? null
                    : (player, reply) -> scratch.requireReceiptAccess(player, args, reply);
            case "structure_export" -> (player, reply) -> {
                if (Values.flag(reply, "contents", false) && Values.flag(reply, "contentsPermission", false)) {
                    require(Structures.contentsDecision(player), "Block entity contents access changed.");
                }
            };
            default -> null;
        };
    }

    private void complete(MinecraftServer server, Outstanding waiting, BiConsumer<ServerPlayer, JsonObject> publication,
            boolean sideEffect, boolean stop, JsonObject reply, Throwable failure) {
        outstanding.remove(waiting);
        var player = waiting.player();
        if (!connected(server, player) || !waiting.travel()
                && (!WorkOrigin.finishDeparture(player) || WorkOrigin.level(player) != waiting.level())) {
            return;
        }

        var gate = waiting.gate();
        var receipt = waiting.receiptGate();
        boolean unconfirmed = false;
        UUID action = null;
        Access current = null;
        try {
            if (gate.use() || stop) {
                current = refresh(player);
            }
            if (gate.use()) {
                require(current.use(), "Atelier access revoked.");
                checkGeneration(current, waiting.generation());
            }
            var mask = SelectionAccess.current(player);
            // A confirmed project edit changes its own read-only mask synchronously. Visibility must not change.
            if (gate.masked() && waiting.mask() != mask
                    && !(gate == Gate.PROTECTION && waiting.mask().hidden().equals(mask.hidden()))
                    && (failure != null || reply.size() != 1 || !Values.flag(reply, "cancelled", false))) {
                throw new SelectionAccess.MissingPermission("Selection permissions changed while preparing the reply.");
            }
            gate.check().require(player);
            if (publication != null && failure == null && !reply.has("error")) {
                publication.accept(player, reply);
            }
            if (stop && current.read() != Decision.ALLOWED && failure == null && !reply.has("error")) {
                reply = redactStop(reply);
            }
            if (receipt != null && failure == null && !reply.has("error") && reply.has("phase") && reply.has("action")
                    && !Values.flag(reply, "redacted", false)) {
                action = Values.id(reply, "action");
                if (!actionReceiptAllowed(player, action, waiting.conversation(), reply)) {
                    throw new IllegalStateException("Action receipt is unavailable in this scope.");
                }
            }
        } catch (RuntimeException denied) {
            unconfirmed = sideEffect;
            reply = null;
            failure = denied;
        }

        var response = failure == null ? reply : failed(failure, player, waiting.conversation(), sideEffect);
        if (unconfirmed) {
            response.addProperty("submission", "unconfirmed");
        }
        boolean groupStop = stop && response.get("actions") instanceof JsonArray;
        String submission = Values.text(response, "submission", "");
        boolean verified = receipt != null && !submission.equals("unknown") && !submission.equals("unconfirmed")
                && WorkOrigin.level(player) == waiting.level()
                && (!stop || current != null && current.read() == Decision.ALLOWED
                        && current.generation() == waiting.generation());
        if (verified && receipt != gate) {
            try {
                receipt.check().require(player);
            } catch (IllegalStateException | IllegalArgumentException denied) {
                verified = false;
            }
        }
        if (verified) {
            if (groupStop) {
                var saved = compactStop(response);
                remember(waiting, null, true, saved.toString());
                if (saved.getAsJsonArray("actions").size() > 128
                        || response.toString().length() > AtelierPackets.MAX_REPLY_JSON_LENGTH) {
                    response = stopPage(saved, waiting.id(), 0, 128);
                }
            } else {
                var saved = action == null ? response.deepCopy() : compactActionReceipt(response);
                saved.addProperty("receiptFound", true);
                String json = saved.toString();
                if (json.length() > AtelierPackets.MAX_REPLY_JSON_LENGTH) {
                    saved = limitedReply(saved, true);
                    saved.addProperty("receiptFound", true);
                    json = saved.toString();
                }
                if (!"unconfirmed".equals(Values.text(saved, "submission", ""))) {
                    remember(waiting, action, false, json);
                }
            }
        }

        if (groupStop) {
            try {
                if (!verified || !stopReceiptAllowed(player, waiting.conversation(), response)) {
                    response = redactStop(response);
                }
            } catch (IllegalStateException | IllegalArgumentException denied) {
                response = redactStop(response);
            }
        }
        send(player, waiting.id(), response, sideEffect);
    }

    private static JsonObject compactStop(JsonObject response) {
        var result = new JsonObject();
        result.add("scope", response.get("scope"));
        result.add("cancelledPlans", response.get("cancelledPlans"));
        var rows = new JsonArray();
        response.getAsJsonArray("actions").forEach(row -> rows.add(ActionReport.compactReceipt(row.getAsJsonObject())));
        result.add("actions", rows);
        return result;
    }

    private static JsonObject stopPage(JsonObject stop, long id, int offset, int limit) {
        var result = new JsonObject();
        var actions = stop.getAsJsonArray("actions");
        int start = Math.min(offset, actions.size());
        int end = start + Math.min(limit, actions.size() - start);
        var rows = new JsonArray(end - start);
        for (int i = start; i < end; i++) {
            rows.add(actions.get(i));
        }
        result.add("actions", rows);
        result.add("scope", stop.get("scope"));
        result.add("cancelledPlans", stop.get("cancelledPlans"));
        result.addProperty("actionTotal", actions.size());
        result.addProperty("receiptSequence", id);
        if (end < actions.size()) {
            result.addProperty("actionNextOffset", end);
        }
        return result;
    }

    private static void send(ServerPlayer player, long id, JsonObject reply, boolean write) {
        String json = reply.toString();
        if (json.length() > AtelierPackets.MAX_REPLY_JSON_LENGTH && write && !reply.has("error")
                && reply.has("action") && reply.get("parts") instanceof JsonArray) {
            var compact = compactActionReceipt(reply);
            compact.addProperty("truncated", true);
            json = compact.toString();
        }
        if (json.length() > AtelierPackets.MAX_REPLY_JSON_LENGTH) {
            json = limitedReply(reply, write).toString();
        }
        for (var packet : AtelierPackets.replyPayloads(id, json)) {
            ServerPlayNetworking.send(player, packet);
        }
    }

    private static JsonObject redactStop(JsonObject reply) {
        var result = new JsonObject();
        result.addProperty("redacted", true);
        for (var field : List.of("phase", "scope", "cancelledPlans")) {
            if (reply.has(field)) {
                result.add(field, reply.get(field));
            }
        }
        if (reply.get("actions") instanceof JsonArray actions) {
            result.addProperty("stoppedActions", Values.integer(reply, "actionTotal", actions.size(), 0,
                    Integer.MAX_VALUE));
        }
        return result;
    }

    private static JsonObject compactActionReceipt(JsonObject reply) {
        var summary = summarizeReceipt(reply);
        if (reply.get("parts") instanceof JsonArray parts) {
            var rows = new JsonArray(parts.size());
            for (var part : parts) {
                rows.add(summarizeReceipt(part.getAsJsonObject()));
            }
            summary.add("parts", rows);
        }
        return withDetails(summary);
    }

    private static JsonObject summarizeReceipt(JsonObject reply) {
        var summary = ActionReport.compactReceipt(reply);
        if (reply.has("designChanged")) {
            summary.add("designChanged", reply.get("designChanged"));
        }
        if (reply.has("manifestCount")) {
            summary.add("manifestCount", reply.get("manifestCount"));
        }
        return summary;
    }

    private static JsonObject limitedReply(JsonObject reply, boolean sideEffect) {
        if (!sideEffect && !reply.has("error")) {
            return Values.error("Read exceeds the Atelier reply limit. Narrow the read or use pagination.");
        }

        var summary = summarizeReceipt(reply);
        summary.addProperty("truncated", true);
        if (reply.has("error") && !summary.has("error")) {
            String message = "rejected".equals(Values.text(summary, "submission", ""))
                    ? "Request rejected before execution; error details exceed the reply limit."
                    : "The server reported a failure, but its diagnostic exceeds the reply limit.";
            summary.addProperty("error", message);
        } else if (reply.get("parts") instanceof JsonArray || !summary.has("error") && !summary.has("phase")
                && !summary.has("started") && !summary.has("presented") && !summary.has("ticket")
                && !summary.has("ok")) {
            summary.addProperty("error", "Receipt too large. Check the operation's outcome. Do not resubmit.");
            summary.addProperty("submission", "unconfirmed");
        }
        return withDetails(summary);
    }

    private static JsonObject withDetails(JsonObject receipt) {
        if (receipt.has("action")) {
            var details = new JsonObject();
            details.addProperty("op", "details");
            details.add("action", receipt.get("action"));
            receipt.add("check", details);
        }
        return receipt;
    }

    private static ServerLevel selectionLevel(ServerPlayer player, JsonObject args) {
        var level = WorkOrigin.level(player);
        if (args.has("dimension")) {
            var id = Identifier.parse(Values.required(args, "dimension"));
            level = level.getServer().getLevel(ResourceKey
                    .create(Registries.DIMENSION, id));
            if (level == null) {
                throw new IllegalArgumentException("Unknown selection dimension");
            }
        }

        if (ScratchSpace.isScratch(level.dimension())) {
            throw new IllegalArgumentException("Select a build dimension");
        }
        return level;
    }

    private static boolean nativeShape(JsonObject args) {
        return args.get("parts") instanceof JsonArray parts && parts.asList().stream()
                .anyMatch(part -> part instanceof JsonObject row && "native".equals(Values.text(row, "shape", "")));
    }

    private CompletableFuture<JsonObject> dispatch(ServerPlayer player, String tool, JsonObject args, long generation) {
        if (tool.equals("receipt_lookup")) {
            return CompletableFuture.completedFuture(lookup(player, args));
        }
        if (tool.equals("management")) {
            return Values.text(args, "op", "").equals("visit")
                    ? selectionVisits.request(player, () -> management.handle(player, args))
                    : management.handle(player, args);
        }
        if (tool.equals("selection_visit")) {
            return selectionVisits.request(player, () -> CompletableFuture.completedFuture(
                    SelectionVisit.teleport(player, args)));
        }

        if (tool.equals("scratch_settings")) {
            return CompletableFuture.completedFuture(scratch.manage(player, args));
        }
        if (tool.equals("atelier_scratch") && ScratchSpace.local(args)) {
            return scratch.call(player, null, args);
        }

        if (ScratchSpace.isScratch(WorkOrigin.level(player).dimension())) {
            throw new IllegalStateException("Original world unavailable for this visitor");
        }
        return switch (tool) {
            case "repair_check" -> site(player).verify(player, args);
            case "repair_page", "repair_select", "repair_accept", "repair_replan", "repair_extend", "repair_close" ->
                CompletableFuture.completedFuture(site(player).repairReport(player, tool, args));
            case "repair_manifest" -> CompletableFuture.completedFuture(site(player).repairManifest(player, args));
            case "repair_apply" -> site(player).repair(player, args);
            case "rewind_apply" -> site(player).rewind(player, args, true);
            case "rewind_check" -> site(player).rewind(player, args, false);
            case "rewind_mark" ->
                CompletableFuture.completedFuture(site(player).markRewind(player, args));
            case "projection_view" -> CompletableFuture.completedFuture(site(player).design(player, tool, args));
            case "design_cancel_approval", "design_revise", "design_present", "design_approve", "design_discard" ->
                site(player).prepareDesign(player, tool, args);
            case "annotation_shared", "annotation_commit" ->
                CompletableFuture.completedFuture(site(player).annotations(player, tool, args));
            case "atelier_entity", "entity_commit" ->
                CompletableFuture.completedFuture(site(player).entities(player, tool, args));
            case "selection_claim" -> CompletableFuture.completedFuture(site(player).claimSelection(player, args));
            case "selection_update" -> site(player).updateSelection(player, args);
            case "selection_masks" -> {
                if (args.has("dimension")) {
                    if (Values.flag(args, "restore", false) || !Values.flag(args, "persistent", false)) {
                        throw new IllegalArgumentException("Expected a persistent selection snapshot request");
                    }
                    // A snapshot read must not consume the world's stash or change the active masks.
                    var level = selectionLevel(player, args);
                    var snapshot = new JsonObject();
                    snapshot.addProperty("dimension", level.dimension().identifier().toString());
                    snapshot.addProperty("minY", level.getMinY());
                    snapshot.addProperty("maxY", level.getMaxY());
                    snapshot.add("persistent", PersistentSelections.get(level).entries(player.getUUID()));
                    yield CompletableFuture.completedFuture(snapshot);
                }
                SelectionAccess.sendMasks(player);
                if (Values.flag(args, "annotationSync", false)) {
                    annotations.subscribe(player);
                }

                var level = WorkOrigin.level(player);
                var owner = player.getUUID();
                boolean restore = Values.flag(args, "restore", false);
                var saved = restore
                        ? ProjectBook.get(level, owner).restoreSelections(SelectionAccess.current(player))
                        : new JsonObject();
                if (restore || Values.flag(args, "persistent", false)) {
                    saved.add("persistent", PersistentSelections.get(level).entries(owner));
                }
                var subscription = selectionOutlines.subscribe(player, args);
                if (subscription != SelectionOutlineStream.Subscription.NONE) {
                    saved.addProperty(SelectionOutlineMessage.SYNC, true);
                }
                if (subscription == SelectionOutlineStream.Subscription.NEW) {
                    // A replacement client world may have discarded its last capability event.
                    var previous = access.get(owner);
                    var grant = refresh(player);
                    if (grant == previous) {
                        publishAccess(player, grant, true);
                    }
                }
                yield CompletableFuture.completedFuture(saved);
            }

            case "selection_stash" -> CompletableFuture.completedFuture(
                    ProjectBook.get(WorkOrigin.level(player), player.getUUID()).stash(WorkOrigin.level(player), args));
            case "selection_restored" -> CompletableFuture.completedFuture(
                    ProjectBook.get(WorkOrigin.level(player), player.getUUID())
                            .acknowledgeSelections(args, SelectionAccess.current(player)));
            case "selection_access", "selection_outlines" -> {
                var level = selectionLevel(player, args);
                if (tool.equals("selection_outlines")) {
                    var live = SelectionOutlineStream.temporary(player, level, args);
                    SelectionAccess.outlines(level).apply(player.getUUID(), live, true, null);
                } else if (SelectionAccess.apply(level, player, args) || !args.has("outlines")) {
                    restrict(level);
                }
                var reply = new JsonObject();
                reply.addProperty("applied", true);
                yield CompletableFuture.completedFuture(reply);
            }

            case "atelier_axiom" ->
                CompletableFuture.completedFuture(AxiomTool.catalog(player, args));
            case "axiom_scene" -> site(player).readCanvas(player, args);
            case "axiom_buffer", "axiom_apply" ->
                site(player).receiveCanvas(player, args, tool.equals("axiom_apply"));
            case "scene" -> SceneData.read(player, args, site(player).projection(args));
            case "atelier_nbt" -> NbtTools.call(player, site(player), scratch, args, generation);
            case "atelier_scratch" -> scratch.call(player, site(player), args);
            case "atelier_survey" -> site(player).measure(player, args);
            case "atelier_build" -> site(player).build(player, args);
            case "atelier_stamp" -> site(player).stamp(player, args);
            case "atelier_terrain" -> site(player).terrain(player, args);
            case "structure_export" -> Structures.export(player, args);
            case "blueprint_get" -> CompletableFuture.completedFuture(BlueprintRequests.read(player, args));
            case "blueprint_upload" -> CompletableFuture.completedFuture(site(player).shareBlueprint(player, args));
            case "structure_import" -> {
                if (args.has("partIndex") || args.has("shared")) {
                    yield site(player).importStructure(player, args);
                }
                // Project history keeps the file reference but never embeds the transported structure.
                var parameters = args.deepCopy();
                parameters.remove("data");
                AtelierPackets.checkToolOptions(tool, parameters);

                yield site(player).submit(player, parameters,
                        () -> CompletableFuture.completedFuture(Structures.importPlan(player, args)));
            }
            case "atelier_action" -> "change_page".equals(Values.text(args, "op", ""))
                    ? CompletableFuture.completedFuture(site(player).changePage(player, args))
                    : site(player).actionRequest(player, args);
            case "atelier_project" -> {
                if (!args.has("projectRoots") || args.has("project") || "select".equals(Values.text(args, "op", ""))) {
                    throw new IllegalArgumentException("Projects follow visible selections. Use projects and region.");
                }

                yield CompletableFuture.completedFuture(site(player).project(player, args));
            }
            default -> throw new IllegalArgumentException("The server does not support this tool");
        };
    }

    private void restrict(ServerLevel level) {
        worlds.getOrDefault(level, Map.of())
                .forEach((owner, site) -> site.restrict(SelectionAccess.current(level, owner)));
    }

    private void historyPreference(ServerPlayer player, boolean requested) {
        UUID owner = player.getUUID();
        var connection = player.connection;
        boolean changed = requested
                ? historyConnections.put(owner, connection) != connection
                : historyConnections.remove(owner, connection);
        if (changed) {
            for (var sites : worlds.values()) {
                var site = sites.get(owner);
                if (site != null) {
                    site.retainHistory(requested);
                }
            }
        }
    }

    private Worksite site(ServerPlayer player) {
        var level = WorkOrigin.level(player);
        var sites = worlds.computeIfAbsent(level, ignored -> new HashMap<>());
        var storage = histories.computeIfAbsent(level, ignored -> new HistoryStorage());
        var site = sites.computeIfAbsent(player.getUUID(), owner -> new Worksite(player, sites, storage, scratch));
        site.retainHistory(historyConnections.get(player.getUUID()) == player.connection);
        return site;
    }

    private static JsonObject failed(Throwable failure, ServerPlayer player, String session, boolean submittedWrite) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException) {
            var result = Values.error(failure.getMessage());
            if (failure instanceof ScratchLevel.Reset reset) {
                reset.notifyLead(player, session);
                result.addProperty("code", "scratch_reset");
            }

            if (failure instanceof AccessFailure access) {
                result.addProperty("code", access.code);
            } else if (failure instanceof Structures.AccessFailure access) {
                result.addProperty("code", access.code());
            } else if (failure instanceof SelectionVisit.PermissionPending) {
                result.addProperty("code", "access_pending");
            } else if (failure instanceof SelectionAccess.MissingPermission) {
                result.addProperty("code", "selection_required");
            } else if (failure instanceof StructureUploads.Rejected upload) {
                result.addProperty("code", upload.code());
            } else if (!result.has("code")) {
                String code = Worksite.repairErrorCode(failure);
                if (code != null) {
                    result.addProperty("code", code);
                }
            }
            return result;
        }
        // Preserve the source of unexpected faults locally without logging payloads or provider messages.
        LoggerFactory.getLogger(AtelierServer.class).warn("[Atelier] Unexpected request failure {} at {}",
                failure.getClass().getSimpleName(), Arrays.stream(failure.getStackTrace()).limit(8).toList());
        var result = Values.error("Unexpected server error. Check the action receipt before retrying a write.");
        if (submittedWrite) {
            result.addProperty("submission", "unconfirmed");
        }
        return result;
    }
}
