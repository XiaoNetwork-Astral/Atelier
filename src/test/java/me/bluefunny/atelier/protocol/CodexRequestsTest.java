package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        inbox.expireExcept("new");
        assertTrue(active.isCancelled());
        assertEquals(1, replies.size());
        send(5, "item/commandExecution/requestApproval", "{turnId:'old',command:'pwd'}");
        assertEquals("decline", replies.get("5").get("decision").getAsString());
    }
}
