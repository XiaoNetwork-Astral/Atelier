package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

final class AccountQuotaTest {
    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    private static final String WEEK = """
            {"windowDurationMins":10080,"usedPercent":8,"resetsAt":701000}
            """;
    private static final String SHORT = """
            {"windowDurationMins":300,"usedPercent":71,"resetsAt":1001}
            """;

    private static JsonObject snapshot(String first, String second) {
        var reply = json("{}");
        var limits = json("{}");
        limits.add("primary", JsonParser.parseString(first));
        limits.add("secondary", JsonParser.parseString(second));
        reply.add("rateLimits", limits);
        return reply;
    }

    @Test
    void doesNotInferFromPlanNamesOrInventMissingWindows() {
        var week = new AccountQuota.Window(10080, 92, 701000);
        var hours = new AccountQuota.Window(300, 29, 1001);
        assertEquals(List.of(week), AccountQuota.parse(snapshot("null", WEEK), "model", 500));
        assertEquals(List.of(hours, week), AccountQuota.parse(snapshot(SHORT, WEEK), "model", 500));
        assertEquals(List.of(week), AccountQuota.parse(snapshot(SHORT, WEEK), "model", 1001));
        assertEquals(List.of(hours), AccountQuota.parse(snapshot(SHORT, "null"), "model", 500));
        assertEquals(List.of(new AccountQuota.Window(90, 0, 1001)), AccountQuota.parse(
                snapshot(SHORT.replace("300", "90").replace("71", "100"), "null"), "model", 500));
        assertEquals(List.of(),
                AccountQuota.parse(snapshot(SHORT.replace("71", "101"), WEEK.replace("8,", "-1,")), "model", 500));
        assertEquals(List.of(), AccountQuota.parse(json("""
                {"planType":"pro","remainingTokens":900000,"credits":{"balance":"1000"}}
                """), "x", 500));
    }

    @Test
    void respectsModelSpecificAllowancesAndDropsOldAccountsAndStaleReads() {
        var q = new AccountQuota();
        var pending = new CompletableFuture<JsonObject>();
        q.tick("m", "a", 500, Runnable::run, (method, params) -> {
            assertEquals("account/rateLimits/read", method);
            assertEquals("a", params.get("threadId").getAsString());
            return pending;
        });

        q.event("account/updated", 501);
        pending.complete(snapshot(SHORT, WEEK));
        assertTrue(q.current("m", 502).isEmpty());
        var next = snapshot(WEEK, "null");
        var buckets = json("{}");
        var special = snapshot(SHORT, "null").getAsJsonObject("rateLimits");
        special.addProperty("normalModelSlug", "m");
        buckets.add("special", special);
        next.add("rateLimitsByLimitId", buckets);
        q.tick("m", "b", 502, Runnable::run, (method, params) -> CompletableFuture.completedFuture(next));
        assertEquals(29, q.current("m", 503).getFirst().remaining());
        assertTrue(q.current("other", 503).isEmpty());
        assertTrue(q.current("m", 682).isEmpty());
        q.tick("other", "a", 683, Runnable::run, (method, params) -> CompletableFuture.completedFuture(next));
        assertEquals(92, q.current("other", 684).getFirst().remaining());
    }

    @Test
    void inheritsAdvertisedTierButFallsBackForUnsupportedModels() {
        var catalog = json(
                """
                        {"data":[{"model":"m","inputModalities":["image","text"],"serviceTiers":[{"id":"priority","name":"Fast"}],
                        "supportedReasoningEfforts":["xhigh","max","ultra"]}]}
                        """);
        var lead = new CodexModels();
        lead.refresh((name, params) -> CompletableFuture.completedFuture(catalog), Runnable::run);
        lead.select(lead.catalog().getFirst(), "max");
        lead.tier("priority");
        assertTrue(lead.current().images());
        assertTrue(lead.current().effortHint("xhigh").isEmpty());
        assertFalse(lead.current().effortHint("max").isEmpty());
        assertFalse(lead.current().speedHint("priority").isEmpty());
        var worker = new CodexModels();
        worker.inherit(lead);
        var params = new JsonObject();
        worker.apply(params);
        assertEquals("priority", params.get("serviceTier").getAsString());
        worker.refresh((name, args) -> CompletableFuture.completedFuture(json("""
                {"data":[{"model":"m","inputModalities":["text"],"supportedReasoningEfforts":["max"]}]}
                """)), Runnable::run);
        worker.inherit(lead);
        assertFalse(worker.current().images());
        assertTrue(worker.tier().isEmpty());
        var limited = ModelChoice.parse(json("""
                {"model":"gpt-5.2-sample","supportedReasoningEfforts":["high","xhigh"],"defaultReasoningEffort":"high"}
                """), false);
        assertTrue(limited.effortHint("high").isEmpty());
        assertFalse(limited.effortHint("xhigh").isEmpty());
    }
}
