package me.bluefunny.atelier.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.world.phys.AABB;

import me.bluefunny.atelier.protocol.Values;

public final class WorkResults {
    private final Anchors anchors;
    private final List<Job> jobs = new ArrayList<>();
    private final Map<String, Job> running = new HashMap<>();
    private final Map<Integer, Visit> visits = new HashMap<>();
    private final Map<Integer, String> problems = new HashMap<>();
    private final ArrayDeque<Toast> notices = new ArrayDeque<>();
    private Job current;
    private long nextTask;
    private final java.util.function.LongSupplier session;
    private int tick;
    private record Toast(String state, String message, int start) {
    }
    private int visibleTicks;
    private static final class Visit {
        final List<AABB> areas = new ArrayList<>();
        int nearby;
    }
    private static final class Job {
        final Anchors.Task owner;
        String phase;
        boolean claimed;
        Job(Anchors.Task owner, String phase) {
            this.owner = owner;
            this.phase = phase;
        }
        final Set<Integer> regions = new HashSet<>();
        final Set<String> pending = new HashSet<>();
        final List<AABB> areas = new ArrayList<>();
        String name = "", reason = "";
        int skipped, quiet;
        boolean stopped, sealed, disconnected;
    }
    WorkResults(Anchors anchors, java.util.function.LongSupplier session) {
        this.session = session;
        this.anchors = anchors;
    }
    void removed(int id) {
        visits.remove(id);
        problems.remove(id);
        for (var job : jobs)
            job.regions.remove(id);
    }
    boolean owns(int id) {
        return anchors.heldBy(id, session.getAsLong());
    }
    boolean claimed() {
        return current != null && !current.regions.isEmpty();
    }
    boolean controls(int id) {
        return current != null && current.regions.contains(id);
    }
    void attach(int id, boolean direct) {
        var j = job(direct ? "building" : "inspect");
        j.claimed = true;
        lock(j, id);
    }
    String phase() {
        return building() ? "building" : current == null ? "idle" : current.phase;
    }
    public String problem(Anchors.Anchor a) {
        return problems.getOrDefault(a.id(), "");
    }
    public void acknowledge(Anchors.Anchor a) {
        problems.remove(a.id());
        anchors.result(a, null);
    }
    private Job job(String phase) {
        if (current == null) {
            current = new Job(new Anchors.Task(session.getAsLong(), ++nextTask), phase);
            jobs.add(current);
        }
        return current;
    }

    JsonObject claim(JsonObject args, boolean direct) {
        if (!args.has("regions") || !args.get("regions").isJsonArray())
            throw new IllegalArgumentException("Pass regions as an array of selection IDs from context");
        var ids = args.getAsJsonArray("regions");
        if (ids.isEmpty() || ids.size() > 128)
            throw new IllegalArgumentException("Select 1 to 128 regions");
        var selected = new HashSet<Integer>();
        var available = anchors.entries();
        for (var value : ids) {
            var region = new JsonObject();
            region.add("id", value);
            int id = Values.integer(region, "id", 0, 1, Integer.MAX_VALUE);
            var a = available.stream().filter(candidate -> candidate.id() == id).findFirst().orElse(null);
            if (a == null || anchors.parent(a) != 0 || anchors.hidden(a.bounds()) || anchors.locked(a)
                    && (current == null || !current.regions.contains(id)))
                throw new IllegalArgumentException("Selection unavailable. Refresh context before retrying.");
            selected.add(id);
        }
        var job = job(direct ? "building" : "inspect");
        job.claimed = true;
        selected.forEach(id -> lock(job, id));
        var reply = new JsonObject();
        reply.add("regions", ids.deepCopy());
        reply.addProperty("phase", job.phase);
        return reply;
    }

    private void lock(Job job, int id) {
        if (anchors.foreign(anchors.find(id), job.owner.session()))
            return;
        job.regions.add(id);
        anchors.lock(job.owner, id, job.phase);
    }

    void proposal(JsonObject receipt) {
        if (!receipt.has("bounds"))
            return;
        var area = Values.box(receipt.getAsJsonObject("bounds")).aabb();
        for (var a : anchors.entries())
            if (area.intersects(a.bounds().aabb()) && !anchors.hidden(a.bounds()))
                lock(job("inspect"), a.id());
    }

    void phase(String phase) {
        if (current != null) {
            current.phase = phase;
            for (int id : current.regions)
                anchors.lock(current.owner, id, phase);
        }
    }

    void cancelDraft() {
        if (current != null && current.areas.isEmpty()) {
            anchors.release(current.owner);
            jobs.remove(current);
            current = null;
        }
    }

    void lostConnection() {
        for (var job : jobs)
            if (!job.sealed || !job.pending.isEmpty())
                job.disconnected = true;
    }
    boolean building() {
        return !running.isEmpty();
    }

    void stop() {
        if (current != null) {
            current.stopped = true;
            if (current.disconnected)
                current.reason = I18n.get("atelier.reason.connection");
        }
        seal();
    }

    void seal() {
        cancelDraft();
        if (current != null)
            current.sealed = true;
        current = null;
    }
    void leave() {
        reset();
        visits.clear();
        problems.clear();
    }
    void reset() {
        current = null;
        jobs.forEach(job -> anchors.release(job.owner));
        jobs.clear();
        running.clear();
        notices.clear();
        visibleTicks = 0;
    }
    void receive(JsonObject event) {
        if (!Values.flag(event, "personal", false) || !event.has("action") || !event.has("bounds"))
            return;
        String id = Values.required(event, "action");
        String phase = Values.required(event, "phase");
        if (phase.equals("preview"))
            return;
        boolean end = Set.of("complete", "conflict", "stopped").contains(phase);
        var job = running.get(id);
        if (job == null) {
            if (end)
                return;
            job = job("building");
            phase("building");
            running.put(id, job);
            job.pending.add(id);
            job.name = Values.text(event, "label", "Atelier");
            var area = Values.box(event.getAsJsonObject("bounds")).aabb();
            job.areas.add(area);
            for (var a : anchors.entries())
                if (a.bounds().aabb().intersects(area)) {
                    lock(job, a.id());
                    visits.remove(a.id());
                    acknowledge(a);
                }
        }
        job.quiet = tick;
        if (!end)
            return;
        running.remove(id);
        job.pending.remove(id);
        job.skipped += event.get("skipped").getAsInt();
        if (phase.equals("stopped")) {
            String reason = Values.text(event, "reason", "");
            if (event.has("referencePoint"))
                job.reason = I18n.get(Values.flag(event, "referenceUnloaded", false)
                        ? "atelier.reason.unloaded"
                        : "atelier.reason.reference",
                        Values.point(event, "referencePoint").toShortString());
            else if (job.disconnected && reason.equals("Stopped by player"))
                job.reason = I18n.get("atelier.reason.connection");
            else if (reason.equals("Stopped by player"))
                job.stopped = true;
            else
                job.reason = switch (reason) {
                    case "Player restricted access to this selection" -> I18n.get("atelier.reason.access");
                    case "Owner left the world or lost permission" -> I18n.get("atelier.reason.owner");
                    case "A new protection overlaps this action" -> I18n.get("atelier.reason.protected");
                    default -> reason.isBlank() ? I18n.get("atelier.unknown") : reason;
                };
            job.sealed = true;
            if (current == job)
                current = null;
        }
    }

    private void finish(Job job) {
        anchors.release(job.owner);
        if (job.areas.isEmpty())
            return;
        String state = !job.reason.isEmpty()
                ? "failed"
                : job.skipped > 0 ? "conflict" : job.stopped ? "stopped" : "complete";
        String detail = job.reason;
        if (job.skipped > 0)
            detail += (detail.isEmpty() ? "" : "  ") + I18n.get("atelier.conflicts", job.skipped);
        String label = null;
        for (var a : anchors.entries()) {
            if (!job.regions.contains(a.id()))
                continue;
            var bounds = a.bounds().aabb();
            var areas = job.areas.stream().filter(bounds::intersects).toList();
            if (areas.isEmpty())
                continue;
            if (label == null)
                label = a.title();
            anchors.result(a, state);
            if (state.equals("complete")) {
                var visit = new Visit();
                for (var area : areas)
                    visit.areas.add(bounds.intersect(area));
                visits.put(a.id(), visit);
            } else if (!detail.isEmpty())
                problems.put(a.id(), detail);
        }
        if (!state.equals("stopped"))
            notify(state, (label == null ? job.name : label) + (detail.isEmpty() ? "" : "  " + detail));
    }

    void tick(boolean busy) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.isPaused())
            return;
        tick++;
        for (var it = jobs.iterator(); it.hasNext();) {
            var job = it.next();
            if (!job.pending.isEmpty()
                    || !job.sealed && (job.claimed || job.areas.isEmpty() || busy || tick - job.quiet < 45))
                continue;
            finish(job);
            if (job == current)
                current = null;
            it.remove();
        }
        if (!visits.isEmpty()) {
            for (var a : anchors.managed()) {
                var visit = visits.get(a.id());
                if (visit == null)
                    continue;
                if (anchors.here(a)
                        && visit.areas.stream().anyMatch(box -> box.distanceToSqr(mc.player.position()) <= 256)) {
                    if (++visit.nearby >= 100) {
                        visits.remove(a.id());
                        anchors.result(a, null);
                    }
                } else
                    visit.nearby = 0;
            }
        }
        if (!mc.options.hideGui)
            visibleTicks++;
        notices.removeIf(t -> visibleTicks - t.start >= 76);
    }
    public void clearReview() {
        notices.removeIf(t -> t.state.equals("planning") || t.state.equals("blocked"));
    }
    public void notify(String state, String message) {
        clearReview();
        notices.removeIf(t -> t.message.equals(message));
        if (notices.size() >= 2)
            notices.removeFirst();
        notices.addLast(new Toast(state, message, visibleTicks));
    }
    public ScreenRectangle noticeBounds(int width) {
        if (notices.isEmpty())
            return null;
        int height = 0;
        for (var toast : notices)
            height += 25 + 11 * lines(toast, width).size();
        int w = Math.min(width - 12, 222);
        return new ScreenRectangle(width - w - 6, 7, w, height);
    }

    public void draw(GuiGraphics g) {
        int y = 7;
        for (var toast : notices.reversed())
            y += drawToast(g, toast, y) + 4;
    }
    private static int width(Toast toast, int screenWidth) {
        return Math.min(screenWidth - 12, Math.clamp(Minecraft.getInstance().font.width(toast.message) + 20, 128, 222));
    }
    private static List<net.minecraft.util.FormattedCharSequence> lines(Toast toast, int screenWidth) {
        return Minecraft.getInstance().font.split(net.minecraft.network.chat.Component.literal(toast.message),
                width(toast, screenWidth) - 17);
    }
    private int drawToast(GuiGraphics g, Toast toast, int y) {
        var font = Minecraft.getInstance().font;
        int color = Anchors.tint(toast.state, false);
        int age = visibleTicks - toast.start;
        boolean error = toast.state.equals("failed") || toast.state.equals("conflict") || toast.state.equals("blocked");
        String title = (error ? "!  " : "") + Anchors.state(toast.state);
        var rows = lines(toast, g.guiWidth());
        int w = width(toast, g.guiWidth()), height = 21 + rows.size() * 11;
        int x = g.guiWidth() - w - 6;
        x += (int) (w * Math.pow(Math.max(0, 1 - Math.min(age, 76 - age) / 5.0), 2));
        g.fill(x, y, x + w, y + height, 0xf1101f2b);
        g.fill(x, y, x + 2, y + height, color);
        g.drawString(font, title, x + 9, y + 6, color, false);
        for (int i = 0; i < rows.size(); i++)
            g.drawString(font, rows.get(i), x + 9, y + 18 + i * 11, 0xffe9f4fa, false);
        return height;
    }
}
