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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.SceneData;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class AtelierServer {
    private final Map<ServerLevel, Map<UUID, Worksite>> worlds = new HashMap<>();

    private final Map<ServerLevel, HistoryStorage> histories = new HashMap<>();
    private final ScratchSpace scratch = new ScratchSpace();
    private final Set<UUID> persistentUndo = new HashSet<>();
    private final ManagementServer management = new ManagementServer();
    private final Map<UUID, LinkedHashMap<Long, Reply>> replies = new HashMap<>();

    // A delayed response or a receipt retry still needs the original operation's permission.
    private enum Scope {
        CONTROL,
        READ,
        BUILD,
        SCRATCH,
        SCRATCH_EXPORT,
        IMPORT,
        IMPORT_CONTENTS;

        static Scope forRequest(String tool, JsonObject args) {
            return switch (tool) {
                case "design_discard", "design_cancel_approval", "receipt_lookup", "selection_stash", "atelier_axiom" ->
                    CONTROL;
                case "selection_claim" -> args.getAsJsonArray("regions").isEmpty() ? CONTROL : READ;
                case "atelier_action" -> "stop".equals(Values.text(args, "op", ""))
                        ? CONTROL
                        : AtelierPackets.readOnly(tool, args) ? READ : BUILD;
                case "atelier_project", "atelier_survey", "axiom_scene", "scene", "structure_export" -> READ;
                case "atelier_nbt" -> AtelierPackets.readOnly(tool, args) ? READ : BUILD;
                case "atelier_scratch" -> "export".equals(Values.text(args, "op", "")) ? SCRATCH_EXPORT : SCRATCH;
                case "structure_import" -> Values.flag(args, "contents", false) ? IMPORT_CONTENTS : IMPORT;
                default -> BUILD;
            };
        }

        boolean allows(ServerPlayer player) {
            return switch (this) {
                case CONTROL -> true;
                case READ -> WorldSurvey.canRead(player);
                case BUILD -> NativeBatch.canBuild(player);
                case SCRATCH -> ScratchSpace.canUse(player);
                case SCRATCH_EXPORT -> ScratchSpace.canUse(player) && NativeBatch.canBuild(player);
                case IMPORT -> Structures.ImportAccess.BLOCKS.allowed(player);
                case IMPORT_CONTENTS -> Structures.ImportAccess.CONTENTS.allowed(player);
            };
        }
    }

    // A cached receipt must not retain a closed temporary level or grant access to its successor.
    private record Reply(ResourceKey<Level> dimension,
            SelectionAccess access, Scope scope, String json) {
    }

    private void remember(ServerPlayer player, long id, SelectionAccess mask, Scope scope, String json) {
        var cache = replies.computeIfAbsent(player.getUUID(), ignored -> new LinkedHashMap<>());
        cache.put(id, new Reply(WorkOrigin.level(player).dimension(), mask, scope, json));
        while (cache.size() > 64 || cache.values().stream().mapToInt(r -> r.json().length()).sum() > 1000000) {
            cache.pollFirstEntry();
        }
    }

    private JsonObject lookup(ServerPlayer player, JsonObject args) {
        var cache = replies.get(player.getUUID());
        var reply = cache == null ? null : cache.get(args.get("sequence").getAsLong());
        if (reply != null && reply.dimension() == WorkOrigin.level(player).dimension()
                && reply.access() == SelectionAccess.current(player)
                && reply.scope().allows(player)) {
            return JsonParser.parseString(reply.json()).getAsJsonObject();
        }

        var result = new JsonObject();
        result.addProperty("receiptUnavailable", true);
        return result;
    }

    private final Map<UUID, Access> access = new HashMap<>();

    // A new grant cannot authorize a request sent before revocation.
    private record Access(boolean allowed, long generation) {
    }

    private Access refresh(ServerPlayer player) {
        var id = player.getUUID();
        boolean allowed = Atelier.canUse(player);
        var old = access.get(id);
        if (old != null && old.allowed() == allowed) {
            if (!allowed) {
                WorkOrigin.stopped(player);
            }
            return old;
        }

        var next = new Access(allowed, old == null ? 0 : old.generation() + (allowed ? 0 : 1));
        access.put(id, next);
        if (!allowed && old != null) {
            replies.remove(id);
            stopPlayer(id, "Owner left the world or lost permission");
            WorkOrigin.revoke(player);
            scratch.revoke(id);
        }
        if (!allowed) {
            WorkOrigin.stopped(player);
        }

        if (ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            var event = new JsonObject();
            management.settings(event);
            event.addProperty("usageAllowed", allowed);
            event.addProperty("accessGeneration", next.generation());
            ServerPlayNetworking.send(player, new AtelierPackets.Display(event.toString()));
        }

        return next;
    }

    private void stopPlayer(UUID owner, String reason) {
        for (var sites : worlds.values()) {
            var site = sites.get(owner);
            if (site != null) {
                site.clearClaims();
                site.stop(reason);
            }
        }
    }

    private static boolean requiresAccess(String tool) {
        // Privacy masks, player navigation and server administration have independent checks.
        return switch (tool) {
            case "selection_access", "selection_masks", "selection_restored", "selection_visit", "scratch_settings",
                    "management" ->
                false;
            default -> true;
        };
    }

    public void register() {
        AtelierPackets.register();
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> ScratchLevel.loaded(level, chunk));
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> SiteMarks.loaded(level, chunk));
        ServerChunkEvents.CHUNK_UNLOAD.register(SiteMarks::unloaded);
        // Axiom reports personal and server licenses on the client. Trust that report only for
        // this player's archive lifetime. It cannot grant access to a world, action or other owner.
        ServerPlayNetworking.registerGlobalReceiver(AtelierPackets.HISTORY_TYPE, (packet, context) -> {
            var player = context.player();
            if (!player.hasDisconnected()) {
                historyPreference(player.getUUID(), packet.persistent());
            }
        });
        ServerPlayNetworking.registerGlobalReceiver(AtelierPackets.REQUEST_TYPE,
                (packet, context) -> receive(context.player(), packet));
        ServerTickEvents.START_SERVER_TICK.register(server -> {
            management.tick(server);
            if (server.getTickCount() % 200 == 0) {
                outstanding.removeIf(wait -> wait.player().hasDisconnected()
                        || !wait.localTrial() && WorkOrigin.finishDeparture(wait.player())
                                && WorkOrigin.level(wait.player()).dimension() != wait.dimension());

                for (var wait : outstanding) {
                    ServerPlayNetworking.send(wait.player(),
                            new AtelierPackets.Reply(wait.id(), AtelierPackets.WORKING));
                }
            }

            for (var player : server.getPlayerList().getPlayers()) {
                if ((access.containsKey(player.getUUID())
                        || ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE))
                        && WorkOrigin.finishDeparture(player)) {
                    WorkOrigin.reconcile(player);
                    refresh(player);
                }
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(scratch::maintain);
        ServerLifecycleEvents.SERVER_STOPPING
                .register(server -> scratch.leave(null));
        ServerTickEvents.END_LEVEL_TICK.register(level -> {
            var sites = worlds.get(level);
            if (sites != null) {
                long active = Math.max(1, sites.values().stream().filter(Worksite::active).count());
                var load = level.getServer().getCurrentSmoothedTickTime();
                int cells = load >= 47 ? 256 : load >= 40 ? 1024 : load >= 32 ? 2048 : 4096;
                long nanos = load >= 40 ? 1_500_000 : 4_000_000;
                for (var site : sites.values()) {
                    site.tick((int) Math.max(1, cells / active), Math.max(100_000, nanos / active));
                }
                SiteMarks.get(level).maintain();
            }
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> scratch.join(handler.player));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            scratch.leave(handler.player.getUUID());
            WorkOrigin.disconnect(handler.player);
            SelectionAccess.leave(handler.player.getUUID());
            outstanding.removeIf(wait -> wait.player() == handler.player);
            access.remove(handler.player.getUUID());
            replies.remove(handler.player.getUUID());
            stopPlayer(handler.player.getUUID(), "Disconnected");
            historyPreference(handler.player.getUUID(), false);
        });

        ServerLevelEvents.UNLOAD.register((server, level) -> {
            replies.values().forEach(cache -> cache.values().removeIf(reply -> reply.dimension() == level.dimension()));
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

    private record Outstanding(ServerPlayer player,
            ResourceKey<Level> dimension, long id,
            boolean localTrial) {
    }

    private final Set<Outstanding> outstanding = new HashSet<>();

    private void receive(ServerPlayer player, AtelierPackets.Request request) {
        var server = player.level().getServer();
        if (!server.isSameThread()) {
            server.execute(() -> receive(player, request));
            return;
        }
        if (player.hasDisconnected()) {
            return;
        }

        boolean available = WorkOrigin.finishDeparture(player);
        var level = WorkOrigin.level(player);
        var grant = available && requiresAccess(request.tool()) ? refresh(player) : null;
        var mask = SelectionAccess.current(player);
        boolean write = false;
        boolean trial = false;
        String conversation = "";
        Scope scope = Scope.CONTROL;
        CompletableFuture<JsonObject> result;

        try {
            if (!available) {
                throw new IllegalStateException("Return to the original world is still pending. Retry.");
            }
            if (!level.dimension().identifier().equals(request.dimension())) {
                throw new IllegalStateException("Player changed dimension");
            }
            var args = JsonParser.parseString(request.arguments()).getAsJsonObject();
            var generation = args.remove("accessGeneration");
            if (grant != null && (!grant.allowed()
                    || grant.generation() != (generation == null ? 0 : generation.getAsLong()))) {
                throw new IllegalStateException("Atelier access revoked");
            }
            if (request.tool().equals("atelier_build")
                    && request.arguments().length() > AtelierPackets.MAX_ARGUMENTS_LENGTH) {
                var options = args.deepCopy();
                var rules = options.remove("placementRules");
                if (rules == null || rules.toString().length() > AtelierPackets.MAX_PLACEMENT_RULES_LENGTH
                        || options.toString().length() > AtelierPackets.MAX_ARGUMENTS_LENGTH) {
                    throw new IllegalArgumentException("Build or placement rule data too large");
                }
            }

            if (grant != null) {
                scope = Scope.forRequest(request.tool(), args);
                if (!scope.allows(player)) {
                    throw new IllegalStateException("Missing Atelier or Axiom permission for " + request.tool());
                }
            }

            trial = request.tool().equals("atelier_scratch") && ScratchSpace.local(args)
                    || request.tool().equals("scratch_settings") && AtelierPackets.visit(args);
            conversation = Values.text(args, "conversation", "");
            write = !AtelierPackets.readOnly(request.tool(), args);
            result = dispatch(player, request.tool(), args);
        } catch (RuntimeException failure) {
            result = CompletableFuture.failedFuture(failure);
        }

        String session = conversation;
        boolean submitted = write;
        boolean localTrial = trial;
        Scope required = scope;
        var waiting = new Outstanding(player, level.dimension(), request.id(), localTrial);
        if (!result.isDone()) {
            outstanding.add(waiting);
        }

        result.whenComplete((reply, failure) -> {
            outstanding.remove(waiting);
            if (player.hasDisconnected() || !localTrial && available
                    && (!WorkOrigin.finishDeparture(player) || WorkOrigin.level(player) != level)) {
                return;
            }

            boolean revoked = grant != null && (access.get(player.getUUID()) != grant || !required.allows(player));
            String json = revoked && failure == null
                    ? Values.error("Atelier access revoked").toString()
                    : (failure == null ? reply : failed(failure, player, session)).toString();
            if (json.length() > 200_000) {
                if (submitted) {
                    var shortReply = new JsonObject();
                    if (reply != null) {
                        for (var field : List.of("action", "phase", "started", "ok", "request", "version",
                                "ticket", "presented", "changed", "processed", "skipped", "planned")) {
                            if (reply.has(field) && reply.get(field).isJsonPrimitive()
                                    && reply.get(field).toString().length() < 128) {
                                shortReply.add(field, reply.get(field));
                            }
                        }
                    }

                    shortReply.addProperty("truncated", true);
                    if (!shortReply.has("phase") && !shortReply.has("started")) {
                        shortReply.addProperty("error",
                                "Write receipt too large. Inspect the world and action status. Do not resubmit.");
                    }

                    json = shortReply.toString();
                } else {
                    json = Values.error("Narrow the read or use pagination.").toString();
                }
            }

            if (submitted && grant != null && !revoked && WorkOrigin.level(player) == level) {
                remember(player, request.id(), mask, required, json);
            }
            ServerPlayNetworking.send(player, new AtelierPackets.Reply(request.id(), json));
        });
    }

    private CompletableFuture<JsonObject> dispatch(ServerPlayer player, String tool, JsonObject args) {
        if (tool.equals("receipt_lookup")) {
            return CompletableFuture.completedFuture(lookup(player, args));
        }
        if (tool.equals("management")) {
            return management.handle(player, args);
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
            case "repair_page", "repair_accept", "repair_replan", "repair_extend", "repair_close" ->
                CompletableFuture.completedFuture(site(player).repairReport(player, tool, args));
            case "repair_apply" -> site(player).repair(player, args);
            case "rewind_apply" -> site(player).rewind(player, args, true);
            case "rewind_check" -> site(player).rewind(player, args, false);
            case "rewind_mark" ->
                CompletableFuture.completedFuture(site(player).markRewind(player, args));
            case "projection_view" -> CompletableFuture.completedFuture(site(player).design(player, tool, args));
            case "design_cancel_approval", "design_revise", "design_present", "design_approve", "design_discard" ->
                site(player).prepareDesign(player, tool, args);
            case "selection_claim", "selection_outline", "selection_update" ->
                CompletableFuture.completedFuture(site(player).selection(player, tool, args));
            case "selection_masks" -> {
                SelectionAccess.sendMasks(player);

                var saved = Values.flag(args, "restore", false)
                        ? ProjectBook.get(WorkOrigin.level(player), player.getUUID())
                                .restoreSelections(SelectionAccess.current(player))
                        : new JsonObject();
                yield CompletableFuture.completedFuture(saved);
            }

            case "selection_stash" -> CompletableFuture.completedFuture(
                    ProjectBook.get(WorkOrigin.level(player), player.getUUID()).stash(WorkOrigin.level(player), args));
            case "selection_restored" -> CompletableFuture.completedFuture(
                    ProjectBook.get(WorkOrigin.level(player), player.getUUID())
                            .acknowledgeSelections(args, SelectionAccess.current(player)));
            case "selection_access" -> {
                var level = WorkOrigin.level(player);
                if (args.has("dimension")) {
                    var id = Identifier.parse(Values.required(args, "dimension"));
                    level = level.getServer().getLevel(ResourceKey
                            .create(Registries.DIMENSION, id));
                    if (level == null) {
                        throw new IllegalArgumentException("Unknown selection dimension");
                    }
                }

                SelectionAccess.install(level, player.getUUID(), args);
                var rules = SelectionAccess.current(level);
                worlds.getOrDefault(level, Map.of()).values().forEach(site -> site.restrict(rules));
                var reply = new JsonObject();
                reply.addProperty("applied", true);
                yield CompletableFuture.completedFuture(reply);
            }

            case "selection_visit" -> CompletableFuture.completedFuture(SelectionVisit.teleport(player, args));
            case "atelier_axiom" ->
                CompletableFuture.completedFuture(AxiomTool.catalog(player, args));
            case "axiom_scene" -> site(player).readCanvas(player, args);
            case "axiom_buffer", "axiom_apply" ->
                site(player).receiveCanvas(player, args, tool.equals("axiom_apply"));
            case "scene" -> SceneData.read(player, args, site(player).projection(args));
            case "atelier_nbt" -> NbtTools.call(player, site(player), scratch, args);
            case "atelier_scratch" -> scratch.call(player, site(player), args);
            case "atelier_survey" -> site(player).measure(player, args);
            case "atelier_build" -> {
                if (args.has("parts") && args.getAsJsonArray("parts").asList().stream()
                        .anyMatch(part -> "native".equals(Values.text(part.getAsJsonObject(), "shape", "")))) {
                    AxiomTool.SHAPE.require(player);
                    args.addProperty("op", "shape");
                    args.addProperty("instrument", "shape");
                }

                yield site(player).build(player, args);
            }
            case "atelier_stamp" -> site(player).stamp(player, args);
            case "atelier_terrain" -> site(player).terrain(player, args);
            case "structure_export" -> Structures.export(player, args);
            case "structure_import" -> {
                if (args.has("partIndex")) {
                    yield site(player).importStructure(player, args);
                }
                // Project history keeps the file reference but never embeds the transported structure.
                var parameters = args.deepCopy();
                parameters.remove("data");
                if (parameters.toString().length() > AtelierPackets.MAX_ARGUMENTS_LENGTH) {
                    throw new IllegalArgumentException("Too many structure options");
                }

                yield site(player).submit(player, parameters,
                        () -> CompletableFuture.completedFuture(Structures.importPlan(player, args)));
            }
            case "atelier_action" -> site(player).actionRequest(player, args);
            case "atelier_project" -> {
                if (!args.has("projectRoots") || args.has("project") || "select".equals(Values.text(args, "op", ""))) {
                    throw new IllegalArgumentException("Projects follow visible selections. Use projects and region.");
                }

                yield CompletableFuture.completedFuture(site(player).project(player, args));
            }
            default -> throw new IllegalArgumentException("The server does not support this tool");
        };
    }

    private void historyPreference(UUID owner, boolean requested) {
        if (requested ? persistentUndo.add(owner) : persistentUndo.remove(owner)) {
            for (var sites : worlds.values()) {
                var site = sites.get(owner);
                if (site != null) {
                    site.retainHistory(requested);
                }
            }
        }
    }

    private Worksite site(ServerPlayer player) {
        var sites = worlds.computeIfAbsent(WorkOrigin.level(player), level -> new HashMap<>());
        var storage = histories.computeIfAbsent(WorkOrigin.level(player),
                ignored -> new HistoryStorage());
        return sites.computeIfAbsent(player.getUUID(), owner -> {
            var site = new Worksite(player, sites, storage, scratch);
            site.retainHistory(persistentUndo.contains(owner));
            return site;
        });
    }

    private static JsonObject failed(Throwable failure, ServerPlayer player, String session) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException) {
            var result = Values.error(failure.getMessage());
            if (failure instanceof ScratchLevel.Reset reset) {
                reset.notifyLead(player, session);
                result.addProperty("code", "scratch_reset");
            }

            if (failure instanceof SelectionAccess.MissingPermission) {
                result.addProperty("code", "selection_required");
            }
            return result;
        }
        // Preserve the source of unexpected faults locally without logging payloads or provider messages.
        LoggerFactory.getLogger(AtelierServer.class).warn("Unexpected request failure {} at {}",
                failure.getClass().getSimpleName(), Arrays.stream(failure.getStackTrace()).limit(8).toList());
        return Values.error("Unexpected server error. Check the action receipt before retrying a write.");
    }
}
