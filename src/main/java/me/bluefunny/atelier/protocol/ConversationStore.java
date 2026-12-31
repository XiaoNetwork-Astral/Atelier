package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.google.gson.Gson;

/** Local transcripts only. Never serialize connections, tool inputs, selections or pending work. */
public final class ConversationStore {
    private static final Gson JSON = new Gson();
    private static final int VERSION = 1;
    private final Path file;
    private final boolean recovery;
    private boolean writable;
    private Revision revision;
    private UUID recoveryId;

    private record Revision(Object fileKey, long size, FileTime created, FileTime modified) {
    }

    public static final class StaleArchive extends IOException {
        private StaleArchive() {
            super("Conversation archive changed since loading");
        }
    }

    public record CodexMessage(String itemId, String clientId) {
        public CodexMessage {
            itemId = itemId == null || itemId.isBlank() ? null : itemId;
            clientId = clientId == null || clientId.isBlank() ? null : clientId;
            if (itemId == null && clientId == null) {
                throw new IllegalArgumentException("Missing Codex message identity");
            }
        }
    }

    /** Transcript-only identity; the footprint does not contain raw selection bounds or grant access. */
    public record PersistenceReceipt(UUID request, UUID selection, String footprint) {
        public PersistenceReceipt {
            Objects.requireNonNull(request);
            Objects.requireNonNull(selection);
            if (footprint == null || !footprint.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid persistence receipt identity");
            }
        }
    }

    public record Message(String author, String text, boolean player, String card, String turn, UUID workPoint,
            CodexMessage codex, PersistenceReceipt persistence) {
        public Message(String author, String text, boolean player, String card, String turn, UUID workPoint,
                CodexMessage codex) {
            this(author, text, player, card, turn, workPoint, codex, null);
        }

        public Message(String author, String text, boolean player, String card, String turn, UUID workPoint) {
            this(author, text, player, card, turn, workPoint, null);
        }

        public Message(String author, String text, boolean player, String card, String turn) {
            this(author, text, player, card, turn, null);
        }

        public Message(String author, String text, boolean player, String card) {
            this(author, text, player, card, "");
        }

        public Message(String author, String text, boolean player) {
            this(author, text, player, "");
        }

        public Message {
            card = card == null ? "" : card;
            turn = turn == null ? "" : turn;
            boolean pendingCodex = player && card.equals("delivery_unknown") && codex != null
                    && codex.clientId() != null;
            if (codex != null && (!card.isEmpty() && !pendingCodex || !player && codex.clientId() != null)) {
                throw new IllegalArgumentException("Invalid Codex message identity");
            }
            if (workPoint != null && (!player || !card.isEmpty() && !pendingCodex)) {
                throw new IllegalArgumentException("Invalid conversation checkpoint");
            }
            if (!turn.isEmpty() && (player || !card.isEmpty())) {
                throw new IllegalArgumentException("Only answers can end a turn");
            }
            if (persistence != null
                    ? player || !(card.equals("decision") || card.equals("denied") || card.equals("expired"))
                    : !card.isEmpty() && !validCard(card, player)) {
                throw new IllegalArgumentException("Invalid conversation receipt");
            }

            Objects.requireNonNull(author);
            Objects.requireNonNull(text);
        }

        private static boolean validCard(String card, boolean player) {
            return switch (card) {
                case "undelivered", "delivery_unknown" -> player;
                case "answered", "skipped", "decision", "plan", "compacted" -> !player;
                default -> false;
            };
        }
    }

    public record Chat(int number, String title, String draft, String model, String effort, String thread,
            UUID bridge, String throughTurn, List<Message> messages, UUID scope, boolean paused, String tier,
            List<TaskPlan.Step> steps, boolean hadClaims, CodexThreads.Binding binding, List<String> unverified) {
        public Chat(int number, String title, String draft, String model, String effort, String thread,
                UUID bridge, String throughTurn, List<Message> messages, UUID scope, boolean paused, String tier) {
            this(number, title, draft, model, effort, thread, bridge, throughTurn, messages, scope, paused, tier,
                    List.of(), false, null, List.of());
        }

        public Chat(int number, String title, String draft, String model, String effort, String thread,
                UUID bridge, String throughTurn, List<Message> messages, UUID scope, boolean paused, String tier,
                List<TaskPlan.Step> steps, boolean hadClaims) {
            this(number, title, draft, model, effort, thread, bridge, throughTurn, messages, scope, paused, tier,
                    steps, hadClaims, null, List.of());
        }

        public Chat {
            steps = steps == null ? List.of() : List.copyOf(steps);
            unverified = unverified == null ? List.of() : List.copyOf(unverified);
            if (tier == null) {
                tier = "";
            }

            if (number < 1 || number > 1_000_000) {
                throw new IllegalArgumentException("Invalid conversation number");
            }
            Objects.requireNonNull(draft);
            Objects.requireNonNull(model);
            Objects.requireNonNull(effort);
            Objects.requireNonNull(thread);
            Objects.requireNonNull(throughTurn);
            messages = List.copyOf(messages);
            if (scope == null) {
                scope = UUID.randomUUID();
            }
        }
    }

    public record Page(String provider, int selected, List<Chat> chats) {
        public Page {
            if (provider.isBlank()) {
                throw new IllegalArgumentException("Missing conversation provider");
            }
            chats = List.copyOf(chats);
            Objects.checkIndex(selected, chats.size());
        }
    }

    public record Archive(int version, List<Page> pages, UUID recoveryId) {
        public Archive {
            if (version != VERSION) {
                throw new IllegalArgumentException("Unsupported archive version");
            }

            pages = List.copyOf(pages);
            var providers = new HashSet<String>();
            var scopes = new HashSet<UUID>();
            for (var page : pages) {
                if (!providers.add(page.provider())) {
                    throw new IllegalArgumentException("Duplicate conversation provider");
                }
                for (var chat : page.chats()) {
                    if (!scopes.add(chat.scope())) {
                        throw new IllegalArgumentException("Duplicate conversation scope");
                    }
                }
            }
        }
    }

    public static String key(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public ConversationStore(Path directory, UUID player, String world) {
        if (world.isBlank()) {
            throw new IllegalArgumentException("Missing world identity");
        }
        file = directory.resolve("conversations").resolve(key(player + "\n" + world) + ".json");
        recovery = false;
    }

    private ConversationStore(Path file) {
        this.file = file;
        recovery = true;
    }

    public ConversationStore recovery() {
        return new ConversationStore(recoveryFile());
    }

    private Path recoveryFile() {
        String name = file.getFileName().toString().replace(".json", ".recovery.json");
        return file.resolveSibling(name);
    }

    public List<Page> read() throws IOException {
        writable = false;
        var before = revision();
        Archive archive = null;
        if (before != null) {
            try {
                archive = Objects.requireNonNull(JSON.fromJson(Files.readString(file), Archive.class));
            } catch (RuntimeException invalid) {
                throw new IOException("Unreadable conversation archive", invalid);
            }
            if (recovery && archive.recoveryId() == null) {
                throw new IOException("Missing conversation recovery identity");
            }
        }
        if (!Objects.equals(before, revision())) {
            throw new IOException("Conversation archive changed while loading");
        }

        revision = before;
        recoveryId = archive == null ? null : archive.recoveryId();
        writable = true;
        return archive == null ? List.of() : archive.pages();
    }

    private Revision revision() throws IOException {
        try {
            var attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return new Revision(attributes.fileKey(), attributes.size(), attributes.creationTime(),
                    attributes.lastModifiedTime());
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    public boolean loadedFile() {
        return writable && revision != null;
    }

    public boolean hasRecovery() {
        return recovery && writable && recoveryId != null;
    }

    public boolean includesRecovery(ConversationStore recovered) {
        return writable && ownsRecovery(recovered) && recovered.recoveryId.equals(recoveryId);
    }

    public boolean sameRevision(ConversationStore other) {
        return writable && other.writable && file.equals(other.file) && Objects.equals(revision, other.revision);
    }

    private boolean ownsRecovery(ConversationStore recovered) {
        return !recovery && recovered.hasRecovery() && recoveryFile().equals(recovered.file);
    }

    public void clearRecovery(ConversationStore recovered) throws IOException {
        if (includesRecovery(recovered)) {
            verifyUnchanged();
            recovered.verifyUnchanged();
            Files.deleteIfExists(recovered.file);
            recovered.revision = null;
            recovered.recoveryId = null;
        }
    }

    private void verifyUnchanged() throws IOException {
        if (!Objects.equals(revision, revision())) {
            throw new StaleArchive();
        }
    }

    public void write(List<Page> pages) throws IOException {
        write(pages, null);
    }

    public void write(List<Page> pages, ConversationStore recovered) throws IOException {
        if (!writable) {
            throw new IOException("Existing archive could not be loaded");
        }
        if (recovered != null && !ownsRecovery(recovered)) {
            throw new IllegalArgumentException("Recovery does not belong to this archive");
        }
        // Keep the commit marker even if later checkpoints run before interrupted cleanup can finish.
        UUID id = recovery ? UUID.randomUUID() : recovered == null ? recoveryId : recovered.recoveryId;
        var archive = new Archive(VERSION, pages, id);
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "chat-", ".tmp");

        try {
            try (var output = Files.newBufferedWriter(temp)) {
                JSON.toJson(archive, output);
            }
            if (recovered != null) {
                recovered.verifyUnchanged();
            }
            verifyUnchanged();
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            revision = revision();
            recoveryId = id;
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
