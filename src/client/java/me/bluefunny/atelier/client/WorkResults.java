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
    private int tick;
    private record Toast(String state, String message, int start) {
    }
    private int visibleTicks;
    private static final class Visit {
        final List<AABB> areas = new ArrayList<>();
        int nearby;
    }
    private static final class Job {
        final Set<Integer> regions = new HashSet<>();
        final Set<String> pending = new HashSet<>();
        final List<AABB> areas = new ArrayList<>();
        String name = "", reason = "";
        int skipped, quiet;
        boolean stopped, sealed, disconnected;
    }
    WorkResults(Anchors anchors) {
        this.anchors = anchors;
        anchors.onRemove(id -> {
            visits.remove(id);
            problems.remove(id);
            for (var job : jobs)
                job.regions.remove(id);
        });
    }
    public String problem(Anchors.Anchor a) {
        return problems.getOrDefault(a.id(), "");
    }
    public void acknowledge(Anchors.Anchor a) {
        problems.remove(a.id());
        anchors.result(a, null);
    }
    void lostConnection() {
        for (var job : jobs)
            if (!job.pending.isEmpty())
                job.disconnected = true;
    }
    boolean building() {
        return !running.isEmpty();
    }

    void seal() {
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
            if (current == null) {
                current = new Job();
                jobs.add(current);
            }
            job = current;
            running.put(id, job);
            job.pending.add(id);
            job.name = Values.text(event, "label", "Atelier");
            var area = Values.box(event.getAsJsonObject("bounds")).aabb();
            job.areas.add(area);
            for (var a : anchors.entries())
                if (a.bounds().aabb().intersects(area)) {
                    job.regions.add(a.id());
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
            if (job.disconnected && reason.equals("Stopped by player"))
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
        String state = !job.reason.isEmpty()
                ? "failed"
                : job.skipped > 0 ? "conflict" : job.stopped ? "stopped" : "complete";
        String detail = job.skipped > 0 ? I18n.get("atelier.conflicts", job.skipped) : job.reason;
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
            notify(state, (label == null ? job.name : label) + (detail.isEmpty() ? "" : " · " + detail));
    }

    void tick(boolean busy) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.isPaused())
            return;
        tick++;
        for (var it = jobs.iterator(); it.hasNext();) {
            var job = it.next();
            if (!job.pending.isEmpty() || !job.sealed && (busy || tick - job.quiet < 45))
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
    public void draw(GuiGraphics g) {
        int line = 0;
        for (var toast : notices.reversed())
            drawToast(g, toast, line++);
    }
    private void drawToast(GuiGraphics g, Toast toast, int line) {
        var font = Minecraft.getInstance().font;
        int color = Anchors.tint(toast.state, false);
        int age = visibleTicks - toast.start;
        boolean error = toast.state.equals("failed") || toast.state.equals("conflict") || toast.state.equals("blocked");
        String title = (error ? "!  " : "") + Anchors.state(toast.state);
        int w = Math.min(g.guiWidth() - 12, Math.clamp(font.width(toast.message) + 20, 128, 222));
        int x = g.guiWidth() - w - 6;
        int y = 7 + 36 * line;
        x += (int) (w * Math.pow(Math.max(0, 1 - Math.min(age, 76 - age) / 5.0), 2));
        g.fill(x, y, x + w, y + 32, 0xf1101f2b);
        g.fill(x, y, x + 2, y + 32, color);
        g.drawString(font, title, x + 9, y + 6, color, false);
        g.drawString(font, font.plainSubstrByWidth(toast.message, w - 17), x + 9, y + 18, 0xffe9f4fa, false);
    }
}
