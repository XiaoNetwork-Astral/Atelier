package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.google.gson.Gson;

/** Local transcripts only. Never serialize connections, tool inputs, selections or pending work. */
public final class ConversationStore {
    private static final Gson JSON = new Gson();
    private static final int VERSION = 1;
    private final Path file;
    private boolean writable;

    public record Message(String author, String text, boolean player, String card, String turn, UUID workPoint) {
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
            if (workPoint != null && !player) {
                throw new IllegalArgumentException("Only a player message can refer to a construction checkpoint");
            }
            if (!turn.isEmpty() && (player || !card.isEmpty())) {
                throw new IllegalArgumentException("Only answers can end a turn");
            }
            if (!card.isEmpty()
                    && (player || !Set.of("answered", "skipped", "decision", "plan", "compacted")
                            .contains(card))) {
                throw new IllegalArgumentException("Invalid conversation receipt");
            }

            Objects.requireNonNull(author);
            Objects.requireNonNull(text);
        }
    }

    public record Chat(int number, String title, String draft, String model, String effort, String thread,
            UUID bridge, String throughTurn, List<Message> messages, UUID scope, boolean paused, String tier,
            List<TaskPlan.Step> steps, boolean hadClaims) {
        public Chat(int number, String title, String draft, String model, String effort, String thread,
                UUID bridge, String throughTurn, List<Message> messages, UUID scope, boolean paused, String tier) {
            this(number, title, draft, model, effort, thread, bridge, throughTurn, messages, scope, paused, tier,
                    List.of(), false);
        }

        public Chat(int number, String title, String draft, String model, String effort, String thread,
                UUID bridge, String throughTurn, List<Message> messages, UUID scope, boolean paused) {
            this(number, title, draft, model, effort, thread, bridge, throughTurn, messages, scope, paused, "");
        }

        public Chat {
            steps = steps == null ? List.of() : List.copyOf(steps);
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
            Objects.requireNonNull(provider);
            chats = List.copyOf(chats);
            Objects.checkIndex(selected, chats.size());
        }
    }

    public record Archive(int version, List<Page> pages) {
        public Archive {
            if (version != VERSION) {
                throw new IllegalArgumentException("Unsupported archive version");
            }

            pages = List.copyOf(pages);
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
    }

    public List<Page> read() throws IOException {
        writable = false;
        List<Page> result;
        try {
            result = Files.notExists(file) ? List.of() : JSON.fromJson(Files.readString(file), Archive.class).pages();
        } catch (RuntimeException invalid) {
            throw new IOException("Unreadable conversation archive", invalid);
        }

        writable = true;
        return result;
    }

    public void write(List<Page> pages) throws IOException {
        if (!writable) {
            throw new IOException("Existing archive could not be loaded");
        }
        var archive = new Archive(VERSION, pages);
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "chat-", ".tmp");

        try {
            try (var output = Files.newBufferedWriter(temp)) {
                JSON.toJson(archive, output);
            }
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
