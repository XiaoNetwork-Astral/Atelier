package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

class CodexRequestsTest {
    final LinkedHashMap<String, JsonObject> replies = new LinkedHashMap<>();
    CompletableFuture<CodexRequests.Answer> active;
    final CodexRequests inbox = new CodexRequests(p -> active = new CompletableFuture<>(),
            (id, r) -> replies.put(id.getAsString(), r));

    void send(int id, String method, String json) {
        var e = new JsonObject();
        e.addProperty("method", method);
        e.addProperty("id", id);
        var p = JsonParser.parseString(json).getAsJsonObject();
        p.addProperty("threadId", "A");
        e.add("params", p);
        inbox.event(e, "A", "T");
    }

    void answer(int index) {
        active.complete(new CodexRequests.Answer(index, ""));
    }

    @Test
    void fileApprovalUsesOnlyLivePathsAndNeverPatchContent() {
        var item = JsonParser.parseString("{type:'fileChange',id:'edit',changes:[{path:'model.txt',diff:'private'}]}")
                .getAsJsonObject();
        var seen = new ArrayList<String>();
        var test = new CodexRequests(p -> {
            seen.add(p.detail());
            return CompletableFuture.completedFuture(new CodexRequests.Answer(0, ""));
        }, (id, r) -> replies.put(id.getAsString(), r));
        var req = JsonParser.parseString(
                "{method:'item/fileChange/requestApproval',id:1,params:{threadId:'A',turnId:'T',itemId:'edit',reason:null,grantRoot:null}}")
                .getAsJsonObject();
        test.item(item, true);
        test.event(req, "A", "T");
        assertEquals(List.of("model.txt"), seen);
        assertEquals("accept", replies.get("1").get("decision").getAsString());
        test.item(item, false);
        req.addProperty("id", 2);
        test.event(req, "A", "T");
        assertEquals("decline", replies.get("2").get("decision").getAsString());
    }

    @Test
    void approvalsNeverGrantBeyondTheRequest() {
        send(1, "item/commandExecution/requestApproval", "{command:'pwd'}");
        answer(0);
        assertEquals("accept", replies.get("1").get("decision").getAsString());
        send(2, "item/fileChange/requestApproval", "{grantRoot:'local'}");
        answer(1);
        assertEquals("decline", replies.get("2").get("decision").getAsString());
        send(3, "item/permissions/requestApproval", "{permissions:{network:{enabled:true}}}");
        answer(0);
        assertEquals("turn", replies.get("3").get("scope").getAsString());
        send(4, "item/permissions/requestApproval", "{permissions:{network:{enabled:true}}}");
        active.complete(null);
        assertEquals(0, replies.get("4").getAsJsonObject("permissions").size());
        send(5, "mcpServer/elicitation/request",
                "{serverName:'atelier',mode:'form',message:'confirm',requestedSchema:{}}");
        answer(0);
        assertEquals("accept", replies.get("5").get("action").getAsString());
    }

    @Test
    void skipAnswersOnlyOrdinaryQuestions() {
        send(1, "item/tool/requestUserInput", "{questions:[{id:'q',question:'Where?',options:[{label:'here'}]}]}");
        active.complete(CodexRequests.Answer.skipped());
        assertTrue(replies.get("1").getAsJsonObject("answers").getAsJsonObject("q")
                .getAsJsonArray("answers").get(0).getAsString().contains("Skipped"));
        send(2, "item/commandExecution/requestApproval", "{command:'pwd'}");
        active.complete(CodexRequests.Answer.skipped());
        assertEquals("decline", replies.get("2").get("decision").getAsString());
    }

    @Test
    void rejectsAnUnsupportedLaterPageBeforePresentingAnyOfTheForm() {
        var shown = new ArrayList<CodexRequests.Prompt>();
        var reasons = new ArrayList<String>();
        var test = new CodexRequests(p -> {
            shown.add(p);
            return new CompletableFuture<>();
        }, (id, result) -> replies.put(id.getAsString(), result), reasons::add);
        var req = JsonParser.parseString("""
                {method:'item/tool/requestUserInput',id:1,params:{threadId:'A',turnId:'T',questions:[
                    {id:'first',question:'Which material?'},
                    {id:'second',question:'%s'}
                ]}}
                """.formatted("x".repeat(2401))).getAsJsonObject();
        test.event(req, "A", "T");
        assertTrue(shown.isEmpty());
        assertTrue(reasons.getFirst().contains("2400"));
        assertEquals(0, replies.get("1").getAsJsonObject("answers").size());
    }

    @Test
    void duplicateRequestsAndResolutionsCannotReopenAnAnswer() {
        var prompts = new ArrayList<CompletableFuture<CodexRequests.Answer>>();
        var sent = new ArrayList<String>();
        var test = new CodexRequests(p -> {
            var answer = new CompletableFuture<CodexRequests.Answer>();
            prompts.add(answer);
            return answer;
        }, (id, result) -> sent.add(result.get("decision").getAsString()));
        var req = JsonParser.parseString("""
                {method:'item/commandExecution/requestApproval',id:1,
                    params:{threadId:'A',turnId:'T',command:'pwd'}}
                """).getAsJsonObject();
        test.event(req, "A", "T");
        test.event(req, "A", "T");
        prompts.getFirst().complete(new CodexRequests.Answer(1, ""));
        test.event(req, "A", "T");
        assertEquals(1, prompts.size());
        assertEquals(List.of("decline"), sent);
        req.addProperty("id", 2);
        test.decline(req);
        test.event(req, "A", "T");
        assertEquals(1, prompts.size());
        assertEquals(List.of("decline", "decline"), sent);
    }

    private static JsonObject question(String thread, int id, String turn) {
        return JsonParser.parseString("""
                {method:'item/tool/requestUserInput',id:%d,params:{threadId:'%s',turnId:'%s',
                    questions:[{id:'q',question:'Which approach?',options:[{label:'North'}]}]}}
                """.formatted(id, thread, turn)).getAsJsonObject();
    }

    @Test
    void revealsOnlyUnresolvedQuestionsForTheVerifiedTurn() {
        inbox.awaitTurn(question("child", 1, "live"), "child");
        inbox.awaitTurn(question("child", 2, "old"), "child");
        inbox.awaitTurn(question("child", 3, "live"), "child");
        inbox.awaitTurn(question("another", 4, "live"), "child");
        inbox.event(JsonParser.parseString("""
                {method:'serverRequest/resolved',params:{threadId:'another',requestId:1}}
                """).getAsJsonObject(), "child", null);
        inbox.event(JsonParser.parseString("""
                {method:'serverRequest/resolved',params:{threadId:'child',requestId:3}}
                """).getAsJsonObject(), "child", null);
        inbox.awaitTurn(question("child", 3, "live"), "child");
        assertTrue(replies.isEmpty());
        assertNull(active);

        inbox.verifiedTurn("live");
        assertEquals(List.of("2"), List.copyOf(replies.keySet()));
        assertTrue(replies.get("2").getAsJsonObject("answers").isEmpty());
        answer(0);
        assertEquals(List.of("2", "1"), List.copyOf(replies.keySet()));
        assertEquals("North", replies.get("1").getAsJsonObject("answers").getAsJsonObject("q")
                .getAsJsonArray("answers").get(0).getAsString());
    }

    @Test
    void limitsUnverifiedQuestionsAndNeverRevivesTimedOutOrWithdrawnOnes() {
        for (int id = 1; id <= CodexRequests.MAX_PENDING; id++) {
            inbox.awaitTurn(question("child", id, "live"), "child");
        }
        int overflow = CodexRequests.MAX_PENDING + 1;
        inbox.awaitTurn(question("child", overflow, "live"), "child");
        assertEquals(List.of(Integer.toString(overflow)), List.copyOf(replies.keySet()));
        inbox.verifiedTurn(null);
        inbox.verifiedTurn("live");
        assertEquals(overflow, replies.size());
        assertTrue(replies.values().stream().allMatch(reply -> reply.getAsJsonObject("answers").isEmpty()));

        inbox.awaitTurn(question("child", overflow + 1, "live"), "child");
        inbox.expireAll();
        inbox.verifiedTurn("live");
        assertEquals(overflow, replies.size());
        assertNull(active);
    }

    @Test
    void withdrawAndDoNotLeakAcrossTurns() {
        send(1, "item/tool/requestUserInput",
                "{questions:[{id:'a',question:'where?'},{id:'b',question:'how?',options:[{label:'ok'}]}]}");
        active.complete(new CodexRequests.Answer(-1, "here"));
        answer(0);
        assertTrue(replies.get("1").toString().contains("here"));
        send(2, "item/commandExecution/requestApproval", "{command:'pwd'}");
        send(3, "serverRequest/resolved", "{requestId:2}");
        assertTrue(active.isCancelled());
        send(4, "item/commandExecution/requestApproval", "{command:'pwd'}");
        var expired = active;
        send(5, "item/commandExecution/requestApproval", "{command:'ls'}");
        inbox.expireAll();
        assertTrue(expired.isCancelled());
        assertTrue(active.isCancelled());
        assertEquals(1, replies.size());
        send(6, "item/commandExecution/requestApproval", "{turnId:'old',command:'pwd'}");
        assertEquals("decline", replies.get("6").get("decision").getAsString());
        send(4, "item/commandExecution/requestApproval", "{turnId:'T',command:'pwd'}");
        expired.complete(new CodexRequests.Answer(0, ""));
        assertEquals(List.of("1", "6"), List.copyOf(replies.keySet()));
        answer(0);
        assertEquals("accept", replies.get("4").get("decision").getAsString());
    }
}
