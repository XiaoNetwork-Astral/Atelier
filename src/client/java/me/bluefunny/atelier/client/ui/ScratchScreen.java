package me.bluefunny.atelier.client.ui;

import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockBox;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.DraftLabel;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;

final class ScratchScreen extends ManagementPage {
    private List<JsonObject> entries = List.of();
    private List<JsonObject> filtered = List.of();
    private Scope listing;
    private long refresh;
    private Scope content;
    private Confirmation<JsonObject> confirming;
    private Confirmation<JsonObject> renewing;
    private Confirmation<JsonObject> queuedDestroy;
    private Scope submitting;
    private boolean showBack;
    private boolean mayVisit;
    private boolean failed;
    private Issue issue;
    private Component storage;

    ScratchScreen(Screen parent) {
        super("atelier.scratch.manage", parent, "scratch");
    }

    @Override
    protected void resetPage(boolean switched) {
        confirming = renewing = null;
        if (switched) {
            listing = null;
            queuedDestroy = null;
            submitting = null;
            content = null;
            entries = List.of();
            failed = false;
            mayVisit = false;
            issue = null;
            storage = null;
            refresh = 0;
        }
    }

    private static String lease(JsonObject entry) {
        return Values.required(entry, "lease");
    }

    private static boolean sameEntry(JsonObject first, JsonObject second) {
        String key = first.has("lease") ? "lease" : "id";
        return first.has("lease") == second.has("lease") && first.get(key).equals(second.get(key));
    }

    private JsonObject currentEntry(JsonObject before) {
        String key = before.has("lease") ? "destroyVersion" : "state";
        var version = before.get(key);
        for (var row : entries) {
            if (sameEntry(before, row)) {
                return version != null && version.equals(row.get(key)) ? row : null;
            }
        }
        return null;
    }

    private boolean armed(JsonObject entry) {
        return confirming != null && sameEntry(confirming.target(), entry);
    }

    private boolean busy() {
        return submitting != null || queuedDestroy != null;
    }

    private boolean canRenew(JsonObject entry) {
        return !delegated() && Values.flag(entry, "expired", false)
                && !Values.text(entry, "renewVersion", "").isEmpty();
    }

    private boolean sameRenewal(JsonObject first, JsonObject second) {
        return sameEntry(first, second) && canRenew(second)
                && first.get("renewVersion").equals(second.get("renewVersion"));
    }

    private boolean validRenewal() {
        return valid(renewing) && minecraft.gui.screen() == this;
    }

    private void requestRenewal(JsonObject entry) {
        if (minecraft.gui.screen() != this || busy() || failed || !current(content) || listing != null
                || System.nanoTime() >= refresh || !canRenew(entry)) {
            return;
        }

        var latest = currentEntry(entry);
        if (latest == null || !sameRenewal(entry, latest)) {
            return;
        }

        if (!validRenewal() || !sameRenewal(renewing.target(), latest)) {
            confirming = null;
            renewing = confirm(latest);
            rebuildList();
        } else if (System.nanoTime() - renewing.readyAt() >= 0) {
            submit("renewApprove", latest);
        }
    }

    private void request(String op, JsonObject entry) {
        if (busy() || !current(content)) {
            return;
        }

        var latest = currentEntry(entry);
        if (latest == null || (op.equals("resume") && !Values.flag(latest, "mayResume", false))
                || (op.equals("freeze") && (Values.flag(latest, "expired", false)
                        || Values.required(latest, "state").equals("frozen")))) {
            return;
        }

        renewing = null;
        if (op.equals("destroy") || op.equals("cancelValidation")) {
            boolean confirmed = armed(entry) && valid(confirming) && currentEntry(confirming.target()) != null;
            if (!Minecraft.getInstance().hasShiftDown() && !confirmed) {
                confirming = confirm(entry);
                rebuildList();
                return;
            }

            if (op.equals("destroy") && (listing != null || System.nanoTime() >= refresh)) {
                queuedDestroy = confirmed ? confirming : confirm(entry);
                confirming = null;
                rebuildList();
                if (listing == null) {
                    list();
                }
                return;
            }
        }

        submit(op, latest);
    }

    private JsonObject arguments(String op) {
        var args = new JsonObject();
        args.addProperty("op", op);
        target(args);
        return args;
    }

    private void submit(String op, JsonObject entry) {
        confirming = renewing = null;
        var args = arguments(op);
        if (op.equals("cancelValidation")) {
            args.add("validation", entry.get("id"));
        } else {
            args.addProperty("lease", lease(entry));
        }
        switch (op) {
            case "destroy", "freeze", "resume" -> args.add("destroyVersion", entry.get("destroyVersion"));
            case "renewApprove" -> args.add("renewVersion", entry.get("renewVersion"));
        }
        var scope = scope();
        submitting = scope;
        listing = null;
        rebuildList();
        AtelierClient.scratch(args).whenComplete((response, error) -> minecraft.execute(() -> {
            if (submitting != scope) {
                return;
            }
            submitting = null;
            if (!current(scope)) {
                return;
            }

            if (op.equals("renewApprove")) {
                failed = error != null || response == null || response.has("error")
                        || !Values.flag(response, "renewed", false);
                content = null;
                rebuildList();
                list();
            } else if (op.equals("cancelValidation") && error == null && response != null
                    && response.has("cancelled")) {
                // A completed job may have left the queue before our cancellation reached the server.
                content = null;
                rebuildList();
                list();
            } else if (op.equals("visitDraft") && error == null && response != null && !response.has("error")
                    && Values.flag(response, "allowed", false)) {
                refresh = 0;
                rebuildList();
                hideForHud();
            } else {
                apply(response, error, scope, false);
                rebuildList();
            }
        }));
    }

    private void back() {
        if (!visiting()) {
            return;
        }

        confirming = renewing = queuedDestroy = null;
        listing = null;
        refresh = 0;
        var args = new JsonObject();
        args.addProperty("op", "back");
        AtelierClient.scratch(args);
        rebuildList();
        hideForHud();
    }

    private void list() {
        var scope = scope();
        if (!current(scope)) {
            return;
        }
        listing = scope;
        AtelierClient.scratch(arguments("list")).whenComplete((response, error) -> minecraft.execute(() -> {
            if (listing != scope) {
                return;
            }
            listing = null;
            if (!current(scope)) {
                return;
            }

            boolean changed = apply(response, error, scope, true);
            if (!current(scope)) {
                return;
            }

            var queued = queuedDestroy;
            queuedDestroy = null;
            var draft = valid(queued) ? currentEntry(queued.target()) : null;
            if (!failed && draft != null) {
                submit("destroy", draft);
                return;
            }

            if (confirming != null && (!valid(confirming) || currentEntry(confirming.target()) == null)) {
                confirming = null;
                changed = true;
            }
            if (renewing != null) {
                var latest = validRenewal() ? currentEntry(renewing.target()) : null;
                if (latest == null || !sameRenewal(renewing.target(), latest)) {
                    renewing = null;
                    changed = true;
                }
            }
            if (changed || queued != null) {
                rebuildList();
            }
        }));
    }

    private boolean apply(JsonObject response, Throwable error, Scope scope, boolean list) {
        boolean denied = error == null && response != null && !Values.flag(response, "allowed", true);
        boolean unavailable = error != null || response == null || denied || response.has("error")
                || !response.has("entries");
        boolean changed = failed != unavailable;
        failed = unavailable;
        refresh = System.nanoTime() + 2_000_000_000L;
        if (!failed) {
            boolean nextAdmin = Values.flag(response, "admin", false);
            boolean nextVisit = Values.flag(response, "mayVisit", true);
            var nextIssue = Issue.read(response);
            var nextStorage = storageUsage(response.getAsJsonObject("storage"));
            var items = response.getAsJsonArray("entries");
            var jobs = delegated() ? null : response.getAsJsonArray("validations");
            var next = new ArrayList<JsonObject>(items.size() + (jobs == null ? 0 : jobs.size()));
            if (jobs != null) {
                for (var job : jobs) {
                    next.add(job.getAsJsonObject());
                }
            }
            for (var item : items) {
                var row = item.getAsJsonObject();
                row.remove("elapsed");
                row.remove("remaining");
                next.add(row);
            }

            next.subList(next.size() - items.size(), next.size())
                    .sort(Comparator.comparingInt(row -> row.get("group").getAsInt()));
            changed |= !current(content) || admin != nextAdmin || mayVisit != nextVisit
                    || !Objects.equals(issue, nextIssue) || !Objects.equals(storage, nextStorage)
                    || !entries.equals(next);
            if (changed) {
                entries = next;
                admin = nextAdmin;
                mayVisit = nextVisit;
                issue = nextIssue;
                storage = nextStorage;
            }
            content = scope;
        } else if (list) {
            changed |= !entries.isEmpty() || mayVisit || issue != null || storage != null;
            content = null;
            entries = List.of();
            mayVisit = false;
            issue = null;
            storage = null;
            if (denied) {
                admin = false;
                if (delegated()) {
                    changeOwner(null);
                } else {
                    onClose();
                }
            }
        }
        return changed;
    }

    @Override
    protected void update() {
        boolean redraw = showBack != visiting();
        if (confirming != null && !valid(confirming)) {
            confirming = null;
            redraw = true;
        }
        if (renewing != null && !validRenewal()) {
            renewing = null;
            redraw = true;
        }
        if (queuedDestroy != null && !valid(queuedDestroy)) {
            queuedDestroy = null;
            redraw = true;
        }
        if (redraw) {
            rebuildList();
        }
        if (minecraft.gui.screen() == this && listing == null && !busy() && System.nanoTime() >= refresh) {
            list();
        }
    }

    @Override
    protected void init() {
        filtered = search.filter(entries, ScratchScreen::searchText);
        layoutActions(3);
        int stride = actions.stride();
        header(entries.size(), stride);
        rows = Math.max(1, (h - 68) / stride);
        pages = Math.max(1, (filtered.size() + rows - 1) / rows);
        page = Math.min(page, pages - 1);
        coordinates = new RegionCoordinates();

        boolean available = !busy() && current(content);
        for (int i = page * rows; i < Math.min(filtered.size(), (page + 1) * rows); i++) {
            var entry = filtered.get(i);
            int top = y + 35 + (i % rows) * stride;
            if (!entry.has("lease")) {
                boolean armed = armed(entry);
                var cancel = removal(armed ? "atelier.scratch.confirm_validation" : "atelier.scratch.cancel_validation",
                        armed ? confirming : null, false, () -> request("cancelValidation", entry));
                cancel.active = available;
                addRenderableWidget(cancel.bounds(x + w - Panel.INSET - Panel.CONTROL, top + 4,
                        Panel.CONTROL, Panel.CONTROL));
                continue;
            }
            boolean renewable = canRenew(entry);
            int rowWidth = actions.rowWidth(w - 2 * Panel.INSET);
            if (renewable && !actions.stacked()) {
                rowWidth -= Panel.STEP;
            }
            var row = new Row(entry, x + Panel.INSET, top, rowWidth);
            if (row.plot != null) {
                coordinates.measure(font, row.plot.min(), row.plot.max());
            }

            addRenderableWidget(row).active = available && row.plot != null && mayVisit;
            var jump = Panel.action(Component.translatable("atelier.jump"), b -> request("visitDraft", entry));
            jump.active = row.active;
            boolean frozen = row.state.equals("frozen") || row.expired;
            String op = frozen ? "resume" : "freeze";
            String label = "atelier.scratch." + (row.expired ? "resume_expired" : op);
            var edit = Panel.icon(0, 0, label, frozen ? Panel.Icon.PLAY : Panel.Icon.PAUSE,
                    () -> request(op, entry));
            edit.active = available && (!frozen || Values.flag(entry, "mayResume", false));
            Panel.Action renew = null;
            if (renewable) {
                boolean armed = renewing != null && sameRenewal(renewing.target(), entry);
                renew = Panel.icon(0, 0, armed ? "atelier.scratch.confirm_renew" : "atelier.scratch.renew",
                        armed ? Panel.Icon.CHECK : Panel.Icon.REFRESH, () -> requestRenewal(entry));
                if (armed) {
                    renew.tonal();
                }
                renew.active = available && !failed;
            }
            boolean armed = armed(entry);
            var remove = removal(armed ? "atelier.scratch.confirm" : "atelier.scratch.destroy",
                    armed ? confirming : null, false, () -> request("destroy", entry));
            remove.active = available;
            actionBar(top, jump, edit, remove, renew);
        }

        showBack = visiting();
        if (showBack) {
            addRenderableWidget(Panel.button(x + Panel.INSET, y + h - Panel.FOOTER_Y, returnWidth(),
                    Component.translatable("atelier.scratch.back"), this::back));
        }

        footer();
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        frame(g);
        for (int i = page * rows; i < Math.min(filtered.size(), (page + 1) * rows); i++) {
            var item = filtered.get(i);
            if (item.has("lease")) {
                break;
            }
            int top = y + 35 + (i % rows) * actions.stride();
            String label = Panel.fit(font, name(item), w - 2 * Panel.INSET - Panel.STEP - 7);
            g.text(font, label, x + Panel.INSET + 7, top + 9, tint(Panel.INK), false);
        }
        boolean available = !failed && current(content);
        if (filtered.isEmpty() && available) {
            boolean showIssue = entries.isEmpty() && issue != null;
            var empty = showIssue
                    ? issue.detail()
                    : Component.translatable(search.empty() ? "atelier.scratch.empty" : "atelier.search.empty");
            var lines = font.split(empty, w - 2 * Panel.INSET);
            int top = y + (h - lines.size() * Panel.LINE) / 2;
            int color = tint(showIssue ? Panel.WARN : Panel.MUTED);
            for (var line : lines) {
                g.text(font, line, x + (w - font.width(line)) / 2, top, color, false);
                top += Panel.LINE;
            }
        }

        paintFooter(g, mx, my, available);
        widgets(g, mx, my, delta);
        paintRefresh(g, x + 5, y + Panel.HEADER, w - 10, h - Panel.HEADER - Panel.FOOTER);
    }

    private void paintFooter(GuiGraphicsExtractor g, int mx, int my, boolean available) {
        int top = y + h - 20;
        int right = x + w - (pages > 1 ? Panel.ICON_END + Panel.STEP + Panel.GAP : Panel.INSET);
        if (available) {
            String count = (page + 1) + " / " + pages;
            right -= font.width(count);
            g.text(font, count, right, top, tint(Panel.MUTED), false);
            right -= Panel.GAP;
        }

        int left = x + Panel.INSET + (visiting() ? returnWidth() + Panel.GAP : 0);
        String tip = available ? Component.translatable("atelier.fast").getString() : "";
        boolean reportIssue = available && issue != null && !entries.isEmpty();
        if (failed || reportIssue || storage != null) {
            var label = failed
                    ? Component.translatable("atelier.scratch.failed")
                    : reportIssue ? issue.reason().copy() : Component.empty();
            if (storage != null) {
                if (failed || reportIssue) {
                    label.append("  ");
                }
                label.append(storage);
            }

            int gap = 2 * Panel.GAP;
            int space = right - left - (available ? font.width(tip) + gap : 0);
            String text = label.getString();
            String caption = Panel.fit(font, text, space);
            int end = left + font.width(caption);
            g.text(font, caption, left, top, tint(failed ? Panel.RED : reportIssue ? Panel.WARN : Panel.MUTED), false);
            if ((reportIssue || !caption.equals(text)) && mx >= left && mx < Math.max(end, left + Panel.GAP)
                    && my >= top - 2 && my < top + 10) {
                var detail = reportIssue && issue.recovery() != null
                        ? label.copy().append("\n").append(issue.recovery())
                        : label;
                Panel.tooltip(g, font, detail, mx, my);
            }
            if (!caption.isEmpty()) {
                left = end + gap;
            }
        }
        if (available) {
            g.text(font, Panel.fit(font, tip, right - left), left, top, tint(Panel.MUTED), false);
        }
    }

    private boolean visiting() {
        return minecraft.level != null && ScratchSpace.isScratch(minecraft.level.dimension());
    }

    private int returnWidth() {
        return Math.min(96, w / 3);
    }

    private static Component storageUsage(JsonObject storage) {
        if (storage == null || !storage.has("diskMiB")) {
            return null;
        }

        int limit = storage.get("diskMiB").getAsInt();
        long used = Values.whole(storage, "diskUsedBytes", -1);
        if (used < 0) {
            return Component.translatable("atelier.scratch.storage_unknown", limit);
        }

        var mib = NumberFormat.getNumberInstance();
        mib.setMaximumFractionDigits(2);
        mib.setRoundingMode(RoundingMode.DOWN);
        return Component.translatable(Values.flag(storage, "diskUsageAtLeast", false)
                ? "atelier.scratch.storage_at_least"
                : "atelier.scratch.storage_usage",
                mib.format(used / 1_048_576.0), limit);
    }

    record Issue(Component reason, Component recovery) {
        static Issue read(JsonObject status) {
            String reason = Values.text(status, "reason", "");
            if (reason.isEmpty()) {
                return null;
            }
            String recovery = Values.text(status, "recovery", "");
            return new Issue(Component.translatable("atelier.scratch.reason." + reason),
                    recovery.isEmpty() ? null : Component.translatable("atelier.scratch.recovery." + recovery));
        }

        Component detail() {
            return recovery == null ? reason : reason.copy().append("\n").append(recovery);
        }
    }

    private static String name(JsonObject item) {
        if (!item.has("lease")) {
            var key = "running".equals(Values.required(item, "state"))
                    ? "atelier.scratch.validation_running"
                    : "atelier.scratch.validation_queued";
            return Component.translatable(key, Values.required(item, "id").substring(0, 8)).getString();
        }
        return Component.translatable("atelier.scratch.name", item.get("number").getAsInt()).getString()
                + "  " + Values.required(item, "player");
    }

    private static String searchText(JsonObject item) {
        return !item.has("lease") || Values.flag(item, "statusOnly", false)
                ? name(item)
                : name(item) + " " + Values.text(item, "agent", "") + " " + Values.text(item, "title", "") + " "
                        + Values.required(item, "size");
    }

    private final class Row extends Button {
        private final JsonObject entry;
        private final String state;
        private final boolean expired;
        private final BlockBox plot;
        private final String label;
        private final String link;
        private final String subtitle;
        private final String usage;
        private final Component status;

        Row(JsonObject entry, int left, int top, int width) {
            super(left, top, width, Panel.ITEM, Component.literal(name(entry)),
                    btn -> request("visitDraft", entry), DEFAULT_NARRATION);
            this.entry = entry;
            state = Values.required(entry, "state");
            boolean statusOnly = Values.flag(entry, "statusOnly", false);
            boolean allocated = Values.flag(entry, "allocated", false);
            expired = Values.flag(entry, "expired", false);
            plot = !statusOnly && allocated ? Values.box(entry) : null;
            var heading = Component.translatable("atelier.scratch." + (expired ? "expired" : state));
            String headingText = heading.getString();
            label = Panel.fit(font, headingText, width / 3);
            link = statusOnly ? "" : DraftLabel.fit(entry, font, Integer.MAX_VALUE);

            var detail = heading.copy();
            var summary = new ArrayList<String>(4);
            String reason = Values.text(entry, "reason", "");
            var issue = Issue.read(entry);
            if (issue != null && !(expired && reason.equals("expired"))) {
                summary.add(issue.reason().getString());
                detail.append("\n").append(issue.detail());
            }

            String freezeReason = Values.text(entry, "freezeReason", "");
            String freeze = switch (freezeReason) {
                case "administrator" -> "administrator_frozen";
                case "player" -> "owner_frozen";
                case "expired" -> "";
                default -> freezeReason;
            };
            String trial = Values.text(entry, "trialHold", "");
            if (!freeze.isEmpty() && !freeze.equals(reason)) {
                var lock = Component.translatable("atelier.scratch.reason." + freeze);
                summary.add(lock.getString());
                detail.append("\n").append(lock);
            }
            if (!trial.isEmpty() && !trial.equals(reason) && !trial.equals(freeze)) {
                var hold = Component.translatable("atelier.scratch.reason." + trial);
                summary.add(hold.getString());
                detail.append("\n").append(hold);
            }
            if (!allocated && (expired || !state.equals("waiting_space"))) {
                var unallocated = Component.translatable("atelier.scratch.unallocated");
                summary.add(unallocated.getString());
                detail.append("\n").append(unallocated);
            }
            subtitle = Panel.fit(font, String.join(" · ", summary), width / 3);

            long overloads = Values.whole(entry, "overloads", 0);
            boolean resetUsed = Values.flag(entry, "resetUsed", false);
            if (overloads > 0 || resetUsed) {
                var counters = Component.translatable("atelier.scratch.overloads", overloads);
                if (resetUsed) {
                    counters.append(" · ").append(Component.translatable("atelier.scratch.reset_used"));
                }
                detail.append("\n").append(counters);
                usage = counters.getString();
            } else {
                usage = "";
            }
            status = summary.isEmpty() && usage.isEmpty() && label.equals(headingText) ? null : detail;
            measureStatus(label, subtitle);
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int left = getX();
            int top = getY();
            int accent = tint(switch (state) {
                case "running" -> Panel.GREEN;
                case "halted" -> Panel.RED;
                case "frozen", "waiting_space" -> Panel.WARN;
                default -> Panel.AQUA;
            });

            boolean armed = armed(entry);
            listItem(g, this, armed, state.equals("ready") ? 0 : accent);
            int end = armed
                    ? prompt(g, this, "atelier.scratch.confirm")
                    : metadata(g, this, mx, my, accent, label, subtitle, link, entry);
            int space = Math.max(1, end - left - 14);
            rowName(g, this, getMessage().getString(), end, mx, my);
            boolean showPlot = plot != null;
            if (!usage.isEmpty()) {
                // Keep precise coordinates available without shrinking six values to unreadable pixels.
                showPlot = plot != null && space - font.width(usage) - Panel.GAP >= coordinates.span(font) * 2 / 3;
                String text = Panel.fit(font, usage, space);
                int span = font.width(text);
                int start = left + 7 + (showPlot ? space - span : 0);
                g.text(font, text, start, top + 15, tint(Panel.WARN), false);
                if (mx >= start && mx < start + span && my >= top + 13 && my < top + getHeight()) {
                    var detail = !showPlot && plot != null
                            ? status.copy().append("\n").append(RegionCoordinates.point(plot.min()))
                                    .append(" → ").append(RegionCoordinates.point(plot.max()))
                            : status;
                    Panel.tooltip(g, font, detail, mx, my);
                }
                space -= span + Panel.GAP;
            }
            if (showPlot) {
                coordinates.draw(g, font, plot.min(), plot.max(), left + 7, top + 15, space, opacity);
            }
            if (!armed && status != null && mx >= statusLeft(this, label) && mx < left + getWidth() - 18
                    && my >= top && my < top + getHeight()) {
                Panel.tooltip(g, font, status, mx, my);
            }
        }
    }
}
