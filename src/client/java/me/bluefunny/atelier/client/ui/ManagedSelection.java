package me.bluefunny.atelier.client.ui;

import java.util.List;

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
    private boolean checking;
    private int queued;
    private int inspecting;
    private List<SelectionPanelData.Node> family = List.of();
    private String seen = "";
    Anchors.Anchor anchor;

    ManagedSelection(ManagementPage.Owner owner, JsonObject row, Runnable refreshList) {
        this.owner = owner;
        this.refreshList = refreshList;
        set(row);
        refresh = row.has("descendants") ? 0 : System.nanoTime() + 2_000_000_000L;
    }

    private void set(JsonObject entry) {
        var next = SelectionPanelData.unpack(entry);
        if (anchor != null && anchor.id() != next.id()) {
            throw new IllegalArgumentException("Selection changed");
        }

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
        return link(row);
    }

    static String link(JsonObject row) {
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

    List<SelectionPanelData.Node> family() {
        return family;
    }

    boolean navigating() {
        return checking && (queued != 0 || inspecting != anchor.id());
    }

    void select(SelectionDetails screen, int id) {
        if (writing || family.stream().noneMatch(n -> n.id() == id)) {
            return;
        }
        if (checking) {
            queued = id;
        } else {
            request(screen, "inspect", "", id);
        }
    }

    void check(SelectionDetails screen) {
        if (!writing && !checking && System.nanoTime() >= refresh) {
            request(screen, "inspect", "");
        }
    }

    void request(SelectionDetails screen, String op, String value) {
        request(screen, op, value, anchor.id());
    }

    private void request(SelectionDetails screen, String op, String value, int id) {
        if (writing || navigating()) {
            return;
        }
        inspecting = id;
        checking = op.equals("inspect");
        writing = !checking;
        boolean switching = id != anchor.id();
        queued = 0;
        refresh = Long.MAX_VALUE;
        int version = ++sequence;
        var args = new JsonObject();
        args.addProperty("owner", owner.id().toString());
        args.addProperty("op", op);
        args.addProperty("value", value);
        if (checking) {
            var expected = new JsonObject();
            expected.addProperty("id", id);
            args.add("expected", expected);
        } else {
            args.add("expected", row);
        }

        AtelierClient.management(args).whenComplete((result, failure) -> Minecraft.getInstance().execute(() -> {
            if (!op.equals("inspect")) {
                refreshList.run();
            }
            if (version != sequence || !screen.showing(this)) {
                return;
            }

            writing = checking = false;
            if (queued != 0) {
                int next = queued;
                queued = 0;
                select(screen, next);
                return;
            }

            refresh = System.nanoTime() + 2_000_000_000L;
            if (failure != null || result == null || result.has("allowed")) {
                screen.onClose();
                return;
            }

            try {
                switch (Values.text(result, "error", "")) {
                    case "removed" -> screen.onClose();
                    case "permission" -> screen.failed("atelier.no_permission");
                    case "unsafe", "bounds", "dimension" -> screen.failed("atelier.no_landing");
                    case "children" -> screen.failed("atelier.management.children");
                    case "name" -> screen.failed("atelier.name_error");
                    case "" -> {
                        switch (op) {
                            case "visit", "remove" -> screen.onClose();
                            default -> {
                                var next = result.getAsJsonObject("entry");
                                var diagram = op.equals("inspect") ? SelectionPanelData.nodes(result, id) : family;
                                if (switching) {
                                    var selected = SelectionPanelData.unpack(next);
                                    if (selected.id() != id || diagram.isEmpty()
                                            || diagram.getFirst().id() != family.getFirst().id()) {
                                        screen.onClose();
                                        return;
                                    }

                                    anchor = selected;
                                    row = next;
                                    family = diagram;
                                    seen = "";
                                    screen.switched(id);
                                    return;
                                }

                                boolean changed = !row.equals(next);
                                boolean redraw = !family.equals(diagram);
                                family = diagram;
                                if (changed || !op.equals("inspect")) {
                                    set(next);
                                    screen.refreshed(op.equals("inspect"));
                                    if (!op.equals("inspect")) {
                                        refresh = 0;
                                    }
                                } else if (redraw) {
                                    screen.diagramChanged();
                                }
                            }
                        }
                    }

                    default -> {
                        if (op.equals("inspect")) {
                            screen.onClose();
                        } else {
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
