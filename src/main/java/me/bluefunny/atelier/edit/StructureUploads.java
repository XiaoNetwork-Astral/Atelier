package me.bluefunny.atelier.edit;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

import com.google.gson.JsonObject;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.WorkOrigin;

/** Uploads belong to one player and dimension. Nothing is staged before the final packet. */
public final class StructureUploads {
    private static final int MAX_INCOMING = 4;
    private static final int MAX_RECENT = 16;
    private static final long IDLE_TICKS = 1200;

    public static final class Rejected extends IllegalArgumentException {
        private final String code;

        private Rejected(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private enum End {
        EXPIRED("structure_expired", "The structure upload expired between pages. Start a new import."),
        CANCELLED("structure_cancelled", "The structure upload was stopped."),
        BAD_PART("structure_bad_part", "The structure upload was discarded after an invalid page."),
        FAILED("structure_failed", "The structure upload was discarded after a processing failure.");

        final String code;
        final String message;

        End(String code, String message) {
            this.code = code;
            this.message = message;
        }

        Rejected rejection() {
            return new Rejected(code, message, null);
        }
    }

    private record Closed(String conversation, End end, long expires) {
    }

    private static final class Upload {
        final JsonObject parameters;
        final String conversation;
        final BuildPlan.Import draft = new BuildPlan.Import();
        long expires;
        int next;
        boolean contents;

        Upload(JsonObject parameters, String conversation) {
            this.parameters = parameters;
            this.conversation = conversation;
        }
    }

    private final Map<UUID, Upload> incoming = new HashMap<>();
    private final LinkedHashMap<UUID, Closed> recent = new LinkedHashMap<>();

    public void expire(long now) {
        recent.values().removeIf(closed -> now >= closed.expires());
        incoming.entrySet().removeIf(entry -> {
            var upload = entry.getValue();
            if (now < upload.expires) {
                return false;
            }
            remember(entry.getKey(), upload.conversation, End.EXPIRED, now + IDLE_TICKS);
            return true;
        });
    }

    public void recheck(ServerPlayer player) {
        if (incoming.isEmpty()) {
            return;
        }

        var blocks = Structures.ImportAccess.BLOCKS.decision(player);
        Decision contents = null;
        var uploads = incoming.entrySet().iterator();
        while (uploads.hasNext()) {
            var entry = uploads.next();
            var upload = entry.getValue();
            if (blocks != Decision.DENIED && upload.contents && contents == null) {
                contents = Structures.ImportAccess.CONTENTS.decision(player);
            }
            if (blocks == Decision.DENIED || upload.contents && contents == Decision.DENIED) {
                uploads.remove();
                remember(entry.getKey(), upload.conversation, End.FAILED, upload.expires);
            }
        }
    }

    public void stop(String conversation) {
        incoming.entrySet().removeIf(entry -> {
            var upload = entry.getValue();
            if (!conversation.isEmpty() && !conversation.equals(upload.conversation)) {
                return false;
            }
            remember(entry.getKey(), upload.conversation, End.CANCELLED, upload.expires);
            return true;
        });
    }

    private void remember(UUID request, String conversation, End end, long expires) {
        recent.putLast(request, new Closed(conversation, end, expires));
        if (recent.size() > MAX_RECENT) {
            recent.pollFirstEntry();
        }
    }

    public BuildPlan receive(ServerPlayer player, JsonObject args, JsonObject parameters) {
        return receive(player, args, parameters, null);
    }

    public BuildPlan receive(ServerPlayer player, JsonObject args, JsonObject parameters,
            BiConsumer<ServerPlayer, JsonObject> resolvePage) {
        var request = Values.id(args, "request");
        int part = Values.integer(args, "partIndex", 0, 0, Integer.MAX_VALUE);
        boolean last = Values.flag(args, "lastPart", false);
        parameters.remove("data");
        parameters.remove("partAt");
        parameters.remove("partIndex");
        parameters.remove("lastPart");
        if (resolvePage != null && parameters.has("revision")) {
            // Keep pinned revisions integral so JSON equality cannot round them through a double.
            parameters.addProperty("revision", Values.whole(parameters, "revision", 0));
        }
        AtelierPackets.checkToolOptions("structure_import", parameters);

        String conversation = Values.id(parameters, "conversation").toString();
        long now = WorkOrigin.level(player).getGameTime();
        expire(now);
        var pending = incoming.get(request);
        if (pending == null) {
            if (part != 0) {
                var closed = recent.get(request);
                if (closed != null && conversation.equals(closed.conversation())) {
                    throw closed.end().rejection();
                }
                throw new Rejected("structure_unknown", "No active structure upload matches this page.", null);
            }
            if (!last && incoming.size() >= MAX_INCOMING) {
                throw new Rejected("structure_busy",
                        "All four structure upload slots are occupied. Wait for one to finish and try again.", null);
            }
        } else if (part != pending.next || !pending.parameters.equals(parameters)) {
            throw new Rejected(End.BAD_PART.code,
                    "Unexpected page index or options for this structure upload.", null);
        }

        if (resolvePage != null) {
            try {
                resolvePage.accept(player, args);
            } catch (IllegalArgumentException | IllegalStateException rejected) {
                // A shelf failure can only discard the upload that owns this exact page.
                if (pending != null) {
                    incoming.remove(request);
                    remember(request, conversation, End.BAD_PART, now + IDLE_TICKS);
                }
                throw rejected;
            }
        }
        if (pending == null) {
            recent.remove(request);
            pending = new Upload(parameters, conversation);
        }

        try {
            if (pending.contents) {
                Structures.ImportAccess.CONTENTS.require(player);
            }
            var page = Structures.decode(player, args, Values.point(args, "partAt"));
            // A pinned shared page may contain only explicit air, omitted by the placement options.
            if (!last && page.blocks().isEmpty() && !parameters.has("shared")) {
                throw new IllegalArgumentException("A non-final structure page must carry blocks");
            }
            boolean carriesContents = pending.contents || page.contents();
            // Authorization of the final upload depends on the merged data, not the last page's options.
            if (last && carriesContents) {
                Structures.ImportAccess.CONTENTS.require(player);
            }
            pending.draft.append(page.blocks());
            pending.contents = carriesContents;
            if (last) {
                incoming.remove(request);
                return pending.draft.finish(Structures.importOptions(parameters, carriesContents));
            }
        } catch (Structures.AccessFailure access) {
            if (!access.code().equals("access_pending")) {
                incoming.remove(request);
                remember(request, conversation, End.FAILED, now + IDLE_TICKS);
            }
            throw access;
        } catch (IllegalArgumentException badPart) {
            incoming.remove(request);
            remember(request, conversation, End.BAD_PART, now + IDLE_TICKS);
            throw new Rejected(End.BAD_PART.code, badPart.getMessage(), badPart);
        } catch (RuntimeException failure) {
            incoming.remove(request);
            remember(request, conversation, End.FAILED, now + IDLE_TICKS);
            throw new Rejected(End.FAILED.code, "The structure page could not be processed. No plan was submitted.",
                    failure);
        }

        pending.expires = now + IDLE_TICKS;
        pending.next++;
        incoming.put(request, pending);
        return null;
    }
}
