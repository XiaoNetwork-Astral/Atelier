package me.bluefunny.atelier.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;

final class ApiSwitchChecks {
    private record Request(String path, String model, boolean matchingKey, String messages) {
    }

    private static ApiProfile profile(HttpServer server, String path, String model) {
        var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + path);
        return new ApiProfile(endpoint, "fixture-" + model,
                new ApiOptions(ApiOptions.Format.CHAT, model, false, false, "", null, null, null, 30));
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    static void run(ClientGameTestContext context) {
        var root = AtelierClient.session();
        var book = root.conversations();
        var requests = new CopyOnWriteArrayList<Request>();
        var release = new CompletableFuture<Void>();
        var interrupted = new CompletableFuture<Void>();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/", exchange -> {
                try (exchange) {
                    var request = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                            StandardCharsets.UTF_8)).getAsJsonObject();
                    String model = request.get("model").getAsString();
                    String path = exchange.getRequestURI().getPath();
                    var calls = request.getAsJsonArray("messages").toString();
                    var auth = exchange.getRequestHeaders().getFirst("Authorization");
                    requests.add(new Request(path, model, ("Bearer fixture-" + model).equals(auth), calls));

                    var answer = new JsonObject();
                    answer.addProperty("role", "assistant");
                    if (model.equals("first") && !calls.contains("fixtureTitle")) {
                        release.join();
                        var function = new JsonObject();
                        function.addProperty("name", "atelier_team");
                        function.addProperty("arguments", "{\"op\":\"title\",\"name\":\"Fixture\"}");
                        var tool = new JsonObject();
                        tool.addProperty("id", "fixtureTitle");
                        tool.addProperty("type", "function");
                        tool.add("function", function);
                        var tools = new JsonArray();
                        tools.add(tool);
                        answer.add("tool_calls", tools);
                    } else {
                        if (model.equals("blocked")) {
                            interrupted.join();
                        }

                        answer.addProperty("content", "received-" + model);
                    }
                    byte[] body = ("{\"choices\":[{\"message\":" + answer + "}]}").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();

            try {
                context.runOnClient(c -> {
                    root.anchors().add(new BlockPos(23, 90, 1));
                    root.applyApi(profile(server, "alpha", "first"));
                    check(root.send("private-alpha"), "Initial request refused");
                });
                context.waitFor(c -> requests.size() == 1, 200);
                var other = context.computeOnClient(c -> {
                    var original = root.chatApi();
                    root.applyApi(profile(server, "alpha", "superseded"));
                    root.applyApi(profile(server, "alpha", "second"));
                    check(root.chatApi() == original && root.busy(), "Applying settings cancelled the active request");
                    book.create();
                    var created = book.active();
                    check(created != root && created.chatApi().options().model().equals("second"),
                            "New conversation did not use the latest API profile");
                    check(created.send("second-conversation"), "Parallel request refused");
                    return created;
                });

                context.waitFor(c -> requests.size() >= 2 && !other.busy(), 200);
                release.complete(null);
                context.waitFor(c -> requests.size() >= 3 && !root.busy()
                        && root.chatApi().options().model().equals("second"), 200);
                check(requests.stream().map(Request::model).toList().equals(List.of("first", "second", "first"))
                        && requests.get(2).messages().contains("fixtureTitle"), "A tool follow-up crossed providers");
                context.runOnClient(c -> check(root.send("same-endpoint"), "Follow-up refused"));
                context.waitFor(c -> requests.size() >= 4 && !root.busy(), 200);
                check(requests.get(3).model().equals("second") && requests.get(3).messages().contains("private-alpha"),
                        "Same endpoint lost the transcript or retained the old model");
                var earlier = context.computeOnClient(c -> {
                    root.applyApi(profile(server, "alpha", "blocked"));
                    check(root.send("pause-at-alpha"), "Interrupt fixture refused");
                    return root.scope;
                });

                context.waitFor(c -> requests.size() == 5, 200);
                context.runOnClient(c -> {
                    root.applyApi(profile(server, "beta", "third"));
                    check(root.busy() && root.chatApi().options().model().equals("blocked"),
                            "Changing endpoints stopped ongoing work");
                    root.interrupt();
                    check(root.send("public-beta"), "New endpoint refused a request after stop");
                });
                interrupted.complete(null);
                context.waitFor(c -> requests.size() >= 6 && !root.busy(), 200);
                var last = requests.getLast();
                check(requests.size() == 6 && last.path().equals("/beta") && last.model().equals("third")
                        && last.messages().contains("public-beta") && !last.messages().contains("private-alpha")
                        && !last.messages().contains("pause-at-alpha")
                        && requests.stream().allMatch(Request::matchingKey),
                        "Endpoint change transferred history or mismatched API credentials");
                context.runOnClient(c -> {
                    check(!earlier.equals(root.scope) && root.connectionKey().equals("atelier.online"),
                            "New endpoint retained the previous authorization or was not verified");
                    root.applyApi(profile(server, "alpha", "fourth"));
                    check(book.all().stream().anyMatch(s -> s.scope.equals(earlier)
                            && s.lines().stream().anyMatch(l -> l.text().equals("private-alpha"))),
                            "Returning to an endpoint lost the archived conversation");
                });
            } finally {
                release.complete(null);
                interrupted.complete(null);
                server.stop(0);
                context.runOnClient(c -> {
                    root.disconnect();
                    root.anchors().clear();
                    root.clearConversation();
                });
            }
        } catch (IOException failure) {
            throw new AssertionError("Local API fixture failed", failure);
        }

        context.waitFor(c -> root.link().idle(), 100);
        System.out.println("Atelier API hot switch: parallel, multi-call, stop, endpoint isolation and restore passed");
    }
}
