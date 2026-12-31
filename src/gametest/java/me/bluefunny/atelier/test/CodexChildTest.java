package me.bluefunny.atelier.test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ConversationTest;

final class CodexChildTest {
    private final int allowedRegion;
    private final String previousRequest;
    private volatile String answeredRequest;
    private boolean launched;
    private boolean tried;
    private final CompletableFuture<Void> claimed = new CompletableFuture<>();
    private volatile boolean done;
    private volatile boolean received;
    private volatile String error;

    private CodexChildTest(int allowedRegion, String previousRequest) {
        this.allowedRegion = allowedRegion;
        this.previousRequest = previousRequest;
    }

    static void run(ClientGameTestContext ctx, CodexFixture fixture) {
        var session = AtelierClient.session();
        int region = ctx.computeOnClient(c -> {
            session.anchors().clear();
            session.anchors().add(RiverFixture.NORTH);
            return session.anchors().lastId();
        });
        var deny = new CodexChildTest(0, "");
        deny.exercise(ctx, fixture);
        if (ctx.computeOnClient(c -> session.team().agent(1) != null)) {
            throw new AssertionError("The declined thread received an assignment");
        }

        var allow = new CodexChildTest(region, deny.answeredRequest);
        allow.exercise(ctx, fixture);
        ctx.waitFor(c -> session.team().agent(1) != null && !session.team().agent(1).active(), 100);
    }

    static void proofTimeout(ClientGameTestContext ctx, CodexFixture.Offline fixture, String lead) {
        var session = AtelierClient.session();
        var denied = fixture.tool(lead, "fixture-child", "context", "{}");
        ctx.waitFor(c -> denied.isDone(), 120);
        var reply = denied.join();
        if (!fixture.proofReads.equals(List.of("fixture-child", "fixture-parent"))
                || !reply.toString().contains("Child access denied or expired")) {
            throw new AssertionError("Timed-out ancestry did not reject the original child request");
        }
        ctx.runOnClient(c -> {
            if (session.team().question() != null || session.team().agent(1) != null || session.busy()) {
                throw new AssertionError("Failed ancestry proof reached the lead or received a grant");
            }
        });
    }

    private void exercise(ClientGameTestContext ctx, CodexFixture fixture) {
        var session = AtelierClient.session();
        fixture.child = this;
        ctx.runOnClient(c -> {
            if (!session.send("Native fixture lead " + allowedRegion)) {
                throw new AssertionError("Lead did not start");
            }
        });

        if (allowedRegion > 0) {
            ctx.waitFor(c -> answeredRequest != null || error != null, 200);
            ConversationTest.claim(ctx, session, allowedRegion);
            claimed.complete(null);
        }

        ctx.waitFor(c -> done && received || error != null || session.team().question() != null, 350);
        if (error != null) {
            throw new AssertionError(error);
        }
        if (!done || !received) {
            throw new AssertionError(
                    "Unexpected player prompt " + ctx.computeOnClient(c -> session.team().question().text()));
        }

        ctx.waitFor(c -> !session.busy(), 120);
        fixture.child = null;
    }

    boolean handle(HttpExchange ex, JsonObject req) throws IOException {
        try {
            if (!launched) {
                if (!req.has("tools")) {
                    launched = true;
                    CodexFixture.toolCall(ex, "multi_agent_v1", "spawn_agent", "{\"message\":\"probe_child_read\"}");
                    return true;
                }

                for (var entry : req.getAsJsonArray("tools")) {
                    var tool = entry.getAsJsonObject();
                    if (!tool.toString().contains("\"spawn_agent\"")) {
                        continue;
                    }

                    String parent = tool.get("name").getAsString();
                    launched = true;
                    String args = "{\"message\":\"probe_child_read\""
                            + (tool.toString().contains("\"task_name\"") ? ",\"task_name\":\"native_probe\"" : "")
                            + "}";
                    CodexFixture.toolCall(ex, parent.equals("spawn_agent") ? "" : parent, "spawn_agent", args);
                    return true;
                }

                error = "No native spawn tool in " + req.getAsJsonArray("tools").size() + " entries";
                return false;
            }
            String input = req.get("input").toString();
            boolean child = ex.getRequestHeaders().getFirst("x-openai-subagent") != null;
            String previous = "";
            for (var part : req.getAsJsonArray("input")) {
                if (part.isJsonObject() && part.getAsJsonObject().has("output")) {
                    previous = part.getAsJsonObject().get("output").toString();
                }
            }

            if (child && !tried) {
                tried = true;
                CodexFixture.toolCall(ex, "mcp__atelier", "atelier_context", "{}");
                return true;
            }

            boolean allow = allowedRegion != 0;
            var query = Pattern.compile("request=([0-9a-f-]{36})").matcher(input);
            if (!child && answeredRequest == null) {
                while (query.find()) {
                    if (previousRequest.equals(query.group(1))) {
                        continue;
                    }

                    answeredRequest = query.group(1);
                    var answer = new JsonObject();
                    answer.addProperty("op", allow ? "allow" : "deny");
                    answer.addProperty("request", answeredRequest);
                    if (allow) {
                        claimed.orTimeout(8, TimeUnit.SECONDS).join();
                        answer.addProperty("region", allowedRegion);
                        answer.addProperty("name", "FixtureObserver");
                        answer.addProperty("readOnly", true);
                        answer.addProperty("task", "Check dimensions");
                    }

                    CodexFixture.toolCall(ex, "mcp__atelier", "atelier_agent_reply", answer.toString());
                    return true;
                }
            }
            if (child) {
                if (answeredRequest == null || !previous.contains(allow ? "assignedRegion" : "Child access denied")
                        || allow && !previous.contains("\\\"readOnly\\\":true")) {
                    error = "Unexpected child reply " + previous.substring(0, Math.min(previous.length(), 270));
                }

                done = true;
            } else if (answeredRequest != null && !received) {
                if (!previous.contains(allow ? "FixtureObserver" : "denied")) {
                    error = "Unexpected lead reply " + previous.substring(0, Math.min(previous.length(), 270));
                }

                received = true;
            }
            return false;
        } catch (RuntimeException exn) {
            error = exn.toString();
            throw exn;
        }
    }
}
