package me.bluefunny.atelier.client.ui;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.SelectionPanelData;
import me.bluefunny.atelier.protocol.Values;

/** The details view owns a snapshot, never another player's conversation or client. */
final class ManagedSelection {
    final ManagementPage.Owner owner;
    private final Runnable refreshList;
    private JsonObject row;
    private long refresh;
    private int sequence;
    private boolean writing;
    private String seen = "";
    Anchors.Anchor anchor;

    ManagedSelection(ManagementPage.Owner owner, JsonObject row, Runnable refreshList) {
        this.owner = owner;
        this.refreshList = refreshList;
        set(row);
        refresh = System.nanoTime() + 2_000_000_000L;
    }
    private void set(JsonObject entry) {
        var next = SelectionPanelData.unpack(entry);
        if (anchor != null && anchor.id() != next.id())
            throw new IllegalArgumentException("Selection changed");
        anchor = next;
        row = entry;
    }
    boolean locked() {
        return Values.flag(row, "locked", true);
    }
    int parent() {
        return row.get("parent").getAsInt();
    }
    Anchors.Permission permission() {
        return Anchors.Permission.valueOf(Values.required(row, "permission"));
    }
    String activity() {
        return Values.text(row, "activity", "idle");
    }
    String link() {
        return row.has("linkNumber")
                ? Component.translatable("atelier.conversation", row.get("linkNumber").getAsInt()).getString()
                : "";
    }
    Component problem() {
        String value = Values.text(row, "problem", "");
        return Component.literal(seen.equals(value) ? "" : value);
    }
    void acknowledge() {
        seen = Values.text(row, "problem", "");
    }
    void check(SelectionDetails screen) {
        if (!writing && System.nanoTime() >= refresh)
            request(screen, "inspect", "");
    }
    void request(SelectionDetails screen, String op, String value) {
        if (writing)
            return;
        writing = !op.equals("inspect");
        refresh = Long.MAX_VALUE;
        int version = ++sequence;
        var args = new JsonObject();
        args.addProperty("owner", owner.id().toString());
        args.addProperty("op", op);
        args.addProperty("value", value);
        args.add("expected", row);
        AtelierClient.management(args).whenComplete((result, failure) -> Minecraft.getInstance().execute(() -> {
            if (!op.equals("inspect"))
                refreshList.run();
            if (version != sequence || !screen.showing(this))
                return;
            writing = false;
            refresh = System.nanoTime() + 2_000_000_000L;
            if (failure != null || result == null || result.has("allowed")) {
                screen.onClose();
                return;
            }
            try {
                switch (Values.text(result, "error", "")) {
                    case "removed" -> screen.onClose();
                    case "children" -> screen.failed("atelier.management.children");
                    case "name" -> screen.failed("atelier.name_error");
                    case "" -> {
                        switch (op) {
                            case "visit" -> {
                                if (Values.flag(result, "valid", false))
                                    screen.travel(anchor);
                                else
                                    screen.onClose();
                            }
                            case "remove" -> screen.onClose();
                            default -> {
                                var next = result.getAsJsonObject("entry");
                                boolean changed = !row.equals(next);
                                if (changed || !op.equals("inspect")) {
                                    set(next);
                                    screen.refreshed(op.equals("inspect"));
                                }
                            }
                        }
                    }
                    default -> {
                        if (op.equals("inspect"))
                            screen.onClose();
                        else {
                            screen.failed("atelier.management.failed");
                            refresh = 0;
                        }
                    }
                }
            } catch (RuntimeException invalid) {
                screen.onClose();
            }
        }));
    }
}
