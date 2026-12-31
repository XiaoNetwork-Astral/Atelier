package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.protocol.CodexSocket;
import me.bluefunny.atelier.protocol.CodexThreads;

final class CodexGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(CodexGameTest.class);

    private CodexGameTest() {
    }

    static void run(ClientGameTestContext context) {
        String executable = System.getProperty("atelier.test.codex");
        if (executable == null) {
            offlineRecovery(context);
            return;
        }

        var session = AtelierClient.session();
        var game = context.computeOnClient(client -> client.gameDirectory.toPath());
        var events = new CopyOnWriteArrayList<JsonObject>();
        try (var fixture = CodexFixture.start(Path.of(executable), game)) {
            try (var external = connect(context, fixture, events)) {
                // The local API is synthetic. Verify the provider before sending either user's text.
                var config = await(context, external.request("config/read", new JsonObject()))
                        .getAsJsonObject("config");
                require("fixture".equals(config.get("model_provider").getAsString()), "Unexpected test provider");
                ConnectionScreenTest.invalidThread(context, fixture.endpoint().getPort());
                String apiScope = context.computeOnClient(c -> ConversationTest.leaveAutomaticApi());
                String id = attach(context, fixture, "");
                String codexScope = context.computeOnClient(c -> ConversationTest.checkCodexScope(apiScope));
                context.waitFor(client -> !session.codexModels().loading(), 600);
                context.runOnClient(client -> {
                    require(session.badge().equals(I18n.get("atelier.online") + " / Codex"), "Missing Codex badge");
                    require(session.codexModels().model().equals("gpt-6.3-astra"), "Lost the attached thread model");
                });

                require(fixture.unrelated.get() == 0, "Inherited MCP contacted before the first turn");
                if ("codex-child".equals(System.getProperty("atelier.test.workflow"))) {
                    CodexChildTest.run(context, fixture);
                    context.runOnClient(c -> session.disconnect());
                    offlineRecovery(context);
                    return;
                }

                ConnectionScreenTest.checkCodexModels(context);
                // App Server creates a persistent rollout when the first turn is sent.
                context.runOnClient(client -> session.send("Start the local test"));
                context.waitFor(client -> session.lines().size() >= 2 && !session.busy(), 600);
                context.runOnClient(client -> {
                    require(session.lines().size() == 2, "Duplicate first turn");
                    require(session.codexModels().model().equals(fixture.lastModel()),
                            "Wrong model in provider request");
                    require("high".equals(fixture.lastEffort()), "Wrong effort in provider request");
                });
                var params = new JsonObject();
                params.addProperty("threadId", id);
                params.addProperty("excludeTurns", true);
                var resumed = await(context, external.request("thread/resume", params));
                require("fixture".equals(resumed.get("modelProvider").getAsString()), "Unexpected model provider");
                require(resumed.getAsJsonObject("thread").has("name")
                        && ("atelier_" + codexScope)
                                .equals(resumed.getAsJsonObject("thread").get("name").getAsString()),
                        "New thread was not named after the game conversation UUID");
                context.runOnClient(c -> require(!session.title().startsWith("atelier_"), "Lost the in-game title"));

                var rename = new JsonObject();
                rename.addProperty("threadId", id);
                rename.addProperty("name", "Fixture user title");
                await(context, external.request("thread/name/set", rename));
                LOGGER.info("Codex test connected two clients to the same local thread");
                var input = new JsonObject();
                input.addProperty("threadId", id);
                var values = new JsonArray();
                var text = new JsonObject();
                text.addProperty("type", "text");
                text.addProperty("text", "Inspect the river");
                values.add(text);
                input.add("input", values);
                await(context, external.request("turn/start", input));
                context.waitFor(client -> session.lines().size() >= 4 && !session.busy(), 600);
                context.runOnClient(client -> {
                    var lines = session.lines();
                    require(lines.size() == 4 && lines.get(2).text().equals("Inspect the river")
                            && lines.getLast().text().equals("Atelier fixture response"),
                            "External messages did not reach the game exactly once");
                    session.anchors().add(RiverFixture.NORTH);
                    session.send("换成深色木板");
                    session.anchors().clear();
                });

                context.waitFor(client -> session.lines().size() >= 6 && !session.busy(), 600);
                require(fixture.lastUserText().equals("换成深色木板"), "The submitted user text was altered");
                require(fixture.requests() == 3, "The test unexpectedly issued a duplicate turn");
                require(events.stream().filter(event -> event.has("method")
                        && event.get("method").getAsString().equals("item/completed"))
                        .anyMatch(event -> event.toString().contains("换成深色木板")),
                        "The external client did not see the in-game message");
                var tool = new JsonObject();
                tool.addProperty("threadId", id);
                tool.addProperty("server", "atelier");
                tool.addProperty("tool", "atelier_context");
                tool.add("arguments", new JsonObject());
                var result = await(context, external.request("mcpServer/tool/call", tool));
                require(result.toString().contains("submitted") && result.toString().contains("clientUserMessageId"),
                        "MCP did not return the submitted selection");
                var snapshot = StdioClient.read(result, 0);
                require(snapshot.getAsJsonArray("points").isEmpty()
                        && snapshot.getAsJsonObject("submitted").getAsJsonArray("points").size() == 1,
                        "The submitted point followed a later selection change");
                context.runOnClient(client -> {
                    var lines = session.lines();
                    require(lines.get(4).player() && lines.get(4).status().isEmpty() && !lines.getLast().player()
                            && lines.getLast().author().equals(session.speaker()), "Wrong speaker or visible receipt");
                    require(lines.size() == 6 && lines.get(4).text().equals("换成深色木板")
                            && lines.getLast().text().equals("Atelier fixture response"), "Duplicate or leaked item");
                    session.disconnect();
                });

                context.waitFor(client -> session.link().idle(), 60);
                require(attach(context, fixture, id).equals(id), "Reconnected to a different thread");
                context.waitTicks(5);
                context.runOnClient(client -> {
                    require(session.lines().size() == 6, "Reconnect duplicated messages");
                    require(codexScope.equals(ConversationTest.checkCodexScope(apiScope)), "Reconnect changed scope");
                    require(apiScope.equals(ConversationTest.leaveAutomaticApi()), "Lost API scope");
                });
                context.waitFor(client -> session.link().idle(), 60);
                require(attach(context, fixture, id).equals(id), "Could not return from API");
                context.runOnClient(client -> {
                    require(codexScope.equals(ConversationTest.checkCodexScope(apiScope)), "Lost archived Codex scope");
                    require(session.lines().size() == 6, "Lost archived Codex history");
                });

                require(fixture.requests() == 3, "Reconnecting started another turn");
                var inspect = new JsonObject();
                inspect.addProperty("threadId", id);
                var persisted = await(context, external.request("thread/read", inspect)).getAsJsonObject("thread");
                require("Fixture user title".equals(persisted.get("name").getAsString()),
                        "Resuming an existing thread overwrote a custom name");
                var after = await(context, external.request("mcpServer/tool/call", tool));
                require(after.toString().contains("Codex"), "No working MCP bridge after reconnect");
                consecutiveSelections(context, external, tool);
                context.runOnClient(client -> client
                        .setScreen(new AtelierScreen(session, session.anchors())));
                context.waitTicks(12);
                context.takeScreenshot("atelier-chat-latest");
                context.runOnClient(client -> require(client.screen.mouseScrolled(100, client.screen.height / 2, 0, 1),
                        "Wheel up ignored"));
                context.waitTicks(3);
                context.takeScreenshot("atelier-chat-older");
                context.runOnClient(client -> require(client.screen.mouseScrolled(100, client.screen.height / 2, 0, -1),
                        "Wheel down ignored"));
                context.waitTicks(3);
                context.takeScreenshot("atelier-chat-return");
                context.runOnClient(client -> client.setScreen(null));
                context.runOnClient(client -> require(session.send("Revert only this test turn"), "Send failed"));
                context.waitFor(client -> session.lines().stream()
                        .anyMatch(line -> line.text().equals("Revert only this test turn") && session.canRewind(line)),
                        600);

                var rewindLine = context.computeOnClient(client -> session.lines().stream()
                        .filter(turn -> turn.text().equals("Revert only this test turn")).findFirst().orElseThrow());
                var checked = await(context, context.computeOnClient(client -> session.checkWorkRewind(rewindLine)));
                var rewind = context.computeOnClient(client -> session.rewind(rewindLine, true, checked));
                require(await(context, rewind) == 0, "Unexpected restore conflict");
                context.runOnClient(client -> require(session.ready() && id.equals(session.connectedThread())
                        && session.lines().stream().noneMatch(line -> line.text().equals("Revert only this test turn")),
                        "Reverting a turn lost the attached thread or retained the message"));
                require(await(context, external.request("mcpServer/tool/call", tool)).toString().contains("Codex"),
                        "Reverted thread has no verified MCP bridge");
                LOGGER.info("Atelier verified MCP after thread/revert");
                edit(context, external, tool);
                context.waitFor(client -> !session.codexModels().loading(), 600);
                var mismatches = new ArrayList<String>();

                for (var level : List.of("low", "medium", "high", "xhigh", "max", "ultra", "persistent")) {
                    int count = fixture.requests();
                    context.runOnClient(client -> {
                        var models = session.codexModels();
                        models.select(models.current(), level);
                        require(session.send("What is 1 + 1?"), "Cannot send at " + level);
                    });
                    context.waitFor(client -> !session.busy(), 600);
                    String attached = context.computeOnClient(client -> session.codexModels().effort());
                    LOGGER.info("Local test selected {}, attached {}, provider {}", level, attached,
                            fixture.lastEffort());
                    if (fixture.requests() != count + 1 || !fixture.lastModel().equals("gpt-6.3-astra")
                            || !attached.equals(level) || !fixture.lastUserText().equals("What is 1 + 1?")) {
                        mismatches.add(
                                level + " -> " + fixture.lastEffort() + " requests=" + (fixture.requests() - count));
                    }
                }

                require(mismatches.isEmpty(), "Wrong provider requests " + mismatches);
                LOGGER.info("All seven App Server selections completed against the local provider");
                int beforeReopen = fixture.requests();
                var messages = context.computeOnClient(client -> {
                    session.title("Codex test");
                    session.draft("Do not send");
                    // Draft review notifications are transient and must not reappear as chat messages.
                    var lines = session.lines();
                    for (String key : List.of("atelier.design.ready", "atelier.design.started")) {
                        require(lines.stream().anyMatch(line -> line.event() && line.text().equals(I18n.get(key))),
                                "Missing design notification " + key);
                    }

                    var total = lines.stream().filter(line -> !line.event()).toList();
                    ConversationTest.rejoin(client.level);
                    return total;
                });
                context.waitTicks(10);
                context.runOnClient(client -> require(!session.connected() && session.lastThread().equals(id)
                        && session.title().equals("Codex test") && session.draft().equals("Do not send")
                        && session.lines().equals(messages), "Lost offline Codex history"));
                require(attach(context, fixture, id).equals(id), "Did not resume archived thread");
                context.waitFor(client -> !session.codexModels().loading(), 600);
                context.runOnClient(client -> require(session.lines().equals(messages)
                        && session.codexModels().effort().equals("persistent")
                        && session.draft().equals("Do not send") && !session.busy()
                        && beforeReopen == fixture.requests(),
                        "Archive recovery: " + messages.size() + " -> " + session.lines().size() + " effort "
                                + session.codexModels().effort() + " draft " + session.draft().length() + " busy "
                                + session.busy() + " requests " + (fixture.requests() - beforeReopen)));
                LOGGER.info("Codex thread and MCP restored after clearing the client session");

                var book = session.conversations();
                context.runOnClient(client -> {
                    require(book.branch(session, session.lines().get(3)),
                            "Cannot branch restored turn " + session.lines().get(3).turn());
                    require(book.active() != session, "Did not switch to new branch");
                });
                context.waitFor(client -> !book.opening(), 600);
                var forkId = context.computeOnClient(client -> {
                    var branch = book.active();
                    require(branch != session && branch.ready() && !id.equals(branch.connectedThread()),
                            "No fresh Codex thread");
                    require(branch.lines().equals(messages.subList(0, 4)) && branch.draft().isEmpty()
                            && book.removable(branch), "Incorrect branch context");
                    require(session.lines().equals(messages) && session.draft().equals("Do not send")
                            && id.equals(session.connectedThread()), "Fork changed original");
                    require(beforeReopen == fixture.requests(), "Fork started another model turn");
                    return branch.connectedThread();
                });

                var check = new JsonObject();
                check.addProperty("threadId", forkId);
                check.addProperty("includeTurns", true);
                var nativeTurns = await(context, external.request("thread/read", check)).getAsJsonObject("thread")
                        .getAsJsonArray("turns");
                require(nativeTurns.size() == 2 && nativeTurns.toString().contains("Inspect the river")
                        && !nativeTurns.toString().contains("换成深色木板"), "Provider forked through wrong turn");
                context.runOnClient(client -> {
                    require(book.remove(book.active()) && book.active() == session, "Could not close branch");
                });

                LOGGER.info("Codex branch copied exactly two turns into an independent verified thread");
                boolean strict = Boolean.getBoolean("atelier.test.promptRead");
                for (String action : strict
                        ? List.of("rejectRead", "context", "survey", "deny", "allow")
                        : List.of("context", "survey", "deny", "allow")) {
                    boolean write = action.equals("deny") || action.equals("allow");
                    String operation = write ? "mark" : action.equals("rejectRead") ? "context" : action;
                    fixture.callNext(operation);
                    int count = fixture.requests();
                    context.runOnClient(
                            c -> require(session.send("Synthetic tool " + operation), "Cannot send synthetic tool"));
                    context.waitFor(c -> session.team().question() != null || fixture.requests() >= count + 2
                            || !session.busy(), 600);
                    boolean prompt = context.computeOnClient(c -> session.team().question() != null);
                    require(fixture.roleReceived, "Missing developer instructions for Atelier");
                    require(prompt == (write || strict && operation.equals("context")),
                            "Unexpected prompt policy for " + action);
                    if (prompt) {
                        context.runOnClient(c -> {
                            var q = session.team().question();
                            require(q.nativeRequest(), "Expected Codex prompt");

                            if (action.equals("allow") || action.equals("context")) {
                                q.answer(0);
                                return;
                            }
                            for (int i = 0; i < q.choices().size(); i++) {
                                String label = q.choices().get(i).toLowerCase(Locale.ROOT);
                                if (label.contains("decline") || label.contains("deny") || label.contains("拒绝")) {
                                    q.answer(i);
                                    return;
                                }
                            }

                            throw new AssertionError("Missing refusal action " + q.choices());
                        });
                    }
                    context.waitFor(c -> !session.busy(), 600);
                    String expected = switch (action) {
                        case "context" -> "points";
                        case "survey" -> "sampledColumns";
                        case "allow" -> "Local probe";
                        default -> "user rejected";
                    };

                    require(fixture.probeOutput.contains(expected),
                            "Unexpected " + action + " result " + fixture.probeOutput);
                    LOGGER.info("Synthetic {} prompt={} verified {}", action, prompt, expected);
                }
                LOGGER.info("Atelier E Codex two-way chat, exact user text, MCP snapshot and reconnect passed");
                context.runOnClient(client -> session.disconnect());
                context.waitFor(client -> session.link().idle(), 60);
                var separate = await(context, external.request("thread/start", new JsonObject()));
                require("fixture".equals(separate.get("modelProvider").getAsString()), "Unexpected provider");
                String second = separate.getAsJsonObject("thread").get("id").getAsString();
                input.addProperty("threadId", second);
                text.addProperty("text", "A separate external thread");
                await(context, external.request("turn/start", input));
                context.waitFor(client -> events.stream().anyMatch(event -> event.has("method")
                        && event.get("method").getAsString().equals("turn/completed")
                        && event.toString().contains(second)), 600);

                try {
                    attach(context, fixture, second);
                    throw new AssertionError("A tool-less thread was reported as ready");
                } catch (CompletionException e) {
                    require(CodexThreads.failureKey(e).equals("atelier.codex.failure.mcp"),
                            "Unexpected attach failure");
                }

                context.runOnClient(client -> {
                    require(!session.connected(), "The failed connection was retained");
                    try {
                        session.connectMcp();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
                var launcher = CodexThreads.launcher(Path.of(System.getProperty("atelier.test.jar")),
                        session.descriptor());
                String equipped = await(context, CodexThreads.open(external, "", launcher)).get("id").getAsString();
                input.addProperty("threadId", equipped);
                text.addProperty("text", "Start a town");
                await(context, external.request("turn/start", input));
                context.waitFor(client -> events.stream().anyMatch(event -> event.has("method")
                        && event.get("method").getAsString().equals("turn/completed")
                        && event.toString().contains(equipped)), 600);
                require(attach(context, fixture, equipped).equals(equipped), "Could not attach to an external thread");
                context.runOnClient(client -> require(session.lines().size() == 2
                        && session.lines().getFirst().text().equals("Start a town"), "Incorrect external history"));
                tool.addProperty("threadId", equipped);
                require(await(context, external.request("mcpServer/tool/call", tool)).toString().contains("Codex"),
                        "External thread did not get an MCP server");
                tool.addProperty("tool", "atelier_message");

                var staleArguments = new JsonObject();
                staleArguments.addProperty("text", "Do not display a duplicate");
                tool.add("arguments", staleArguments);
                try {
                    var cached = await(context, external.request("mcpServer/tool/call", tool));
                    require(cached.toString().contains("Reply directly in the connected Codex thread"),
                            "The shared bridge did not handle the previously discovered message tool");
                } catch (CompletionException e) {
                    require(e.getCause() instanceof CodexSocket.RpcException
                            && e.getCause().getMessage().contains("atelier_message"), "Unexpected cached tool error");
                }

                context.runOnClient(client -> require(session.lines().size() == 2, "Cached tool displayed a reply"));
                LOGGER.info("Atelier E attached to an externally created thread");
                // The external fixture was launched without --resume. Reopening a cached view
                // requires the managed bridge which follows its original descriptor.
                context.runOnClient(c -> session.disconnect());
                switchWithQueuedMessage(context, fixture, attach(context, fixture, ""));
            } finally {
                context.runOnClient(client -> session.disconnect());
            }
        }
        offlineRecovery(context);
    }

    private static void offlineRecovery(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var game = context.computeOnClient(client -> client.gameDirectory.toPath());
        try (var fixture = new CodexFixture.Offline(game)) {
            context.runOnClient(c -> session.workspace().rememberProvider(AtelierSession.Mode.CODEX.name()));
            String original = attach(context, fixture.endpoint(), "");
            context.waitFor(c -> session.ready() && session.link().idle(), 120);

            String instruction = "Inspect once before the short outage";
            String recovered = "Inspection finished while the socket was away";
            fixture.hold(instruction);
            context.runOnClient(c -> require(session.send(instruction), "Could not start the offline turn"));
            context.waitFor(c -> fixture.submissions(instruction) == 1 && session.busy()
                    && session.lines().stream().anyMatch(line -> line.text().equals(instruction)), 120);
            fixture.drop();
            fixture.completeWhileAway(original, recovered);
            context.waitFor(c -> session.ready() && original.equals(session.connectedThread()) && !session.busy()
                    && session.lines().stream().anyMatch(line -> line.text().equals(recovered)), 240);
            context.runOnClient(c -> {
                require(session.lines().stream().filter(line -> line.text().equals(instruction)).count() == 1
                        && session.lines().stream().filter(line -> line.text().equals(recovered)).count() == 1,
                        "A transport loss lost or duplicated an accepted turn");
                require(ConversationTest.paused(session), "Reconnection granted a new write lease");
            });
            require(fixture.starts.get() == 1 && fixture.resumes.contains(original)
                    && fixture.submissions(instruction) == 1, "Short recovery replaced or replayed the thread");

            context.runOnClient(c -> require(session.send("Inspect after the socket recovered"),
                    "Could not renew after transport loss"));
            context.waitFor(c -> !ConversationTest.paused(session) && !session.busy(), 120);
            context.runOnClient(c -> ConversationTest.pendingCodexAccess(session));
            context.waitFor(c -> session.ready() && session.link().idle(), 120);
            context.runOnClient(c -> require(session.send("Inspect under the new access check"),
                    "Could not renew by player input"));
            context.waitFor(c -> !ConversationTest.paused(session) && !session.busy(), 120);
            CodexChildTest.proofTimeout(context, fixture, original);
            ResumeTest.verifyOfflineCompletion(context, fixture, original);
            String late = "Stop before the start receipt";
            fixture.hold(late);
            context.runOnClient(c -> {
                // The real socket can reply only after this client callback has paused the session.
                require(session.send(late) && session.editQueued(true) == null,
                        "The late-start scenario did not hand the input to Codex");
                session.interrupt();
            });
            context.waitFor(c -> !session.busy() && session.link().idle() && session.queued().isEmpty()
                    && session.lines().stream().anyMatch(line -> line.player() && line.delivered()
                            && line.text().equals(late)),
                    120);
            context.runOnClient(c -> require(ConversationTest.paused(session)
                    && session.runState() == AtelierSession.RunState.PAUSED && fixture.submissions(late) == 1,
                    "Late acceptance restored work or replayed the stopped input: " + session.runState()));

            String interrupted = "Pause this acknowledged turn";
            String stoppedDraft = "Keep this unsent draft";
            String withdrawn = "Queued before stopping the acknowledged turn";
            String edited = "Keep this edit in the unsent transcript";
            String pending = "Still queued behind the stopped turn";
            fixture.hold(interrupted);
            context.runOnClient(c -> require(session.send(interrupted), "Could not start the turn to stop"));
            context.waitFor(c -> session.busy() && !ConversationTest.paused(session)
                    && fixture.submissions(interrupted) == 1 && session.lines().stream()
                            .anyMatch(line -> line.player() && line.delivered() && line.text().equals(interrupted)),
                    120);
            // A running turn alone can accept turn/steer immediately. Keep a real MCP call outstanding.
            var question = fixture.tool(original, original, "team", """
                    {"op":"ask","question":"Which wall?","choices":["North","West"]}
                    """);
            context.waitFor(c -> question.isDone() || session.team().question() != null, 120);
            for (boolean keyboard : List.of(false, true)) {
                String input = keyboard ? "Only use the top row" : "Keep the first wall";
                context.runOnClient(c -> require(!question.isDone() && session.send(input) && session.canSendNow(),
                        "The player could not send a correction while a tool was waiting"));
                ConversationTest.sendNowFromCodexChat(context, session, keyboard);
                context.waitFor(c -> session.queued().isEmpty() && fixture.submissions(input) == 1
                        && session.lines().stream().anyMatch(line -> line.player() && line.delivered()
                                && line.text().equals(input)),
                        120);
                context.runOnClient(c -> require(!session.sendNow() && !question.isDone() && session.busy(),
                        "Steering repeated input, ended the active turn, or answered the pending question"));
            }
            context.runOnClient(c -> c.screen.onClose());
            context.runOnClient(c -> {
                require(!question.isDone() && session.team().question() != null, "No active tool barrier");
                session.title("Keep the local Codex history");
                session.draft(stoppedDraft);
                require(session.send(withdrawn), "Could not queue input behind the acknowledged turn");
                var edit = session.editQueued(true);
                require(edit != null && edit.text().equals(withdrawn) && session.queued().isEmpty(),
                        "The Codex queue edit did not withdraw the message");
                edit.text(edited);
                require(session.send(pending) && session.queued().size() == 1
                        && session.queued().getFirst().text().equals(pending),
                        "Could not retain independent pending input");
                session.interrupt();
                require(!edit.active() && !edit.finish(true) && session.draft().equals(stoppedDraft),
                        "Stopping sent the edit or consumed independent player input");
                require(session.queued().isEmpty() && unsentCount(session, edited, "atelier.undelivered") == 1
                        && unsentCount(session, pending, "atelier.undelivered") == 1,
                        "Stopping lost the edited text or the pending message");
            });
            context.waitFor(c -> !session.busy() && question.isDone() && session.team().question() == null, 120);
            var retained = context.computeOnClient(c -> ConversationTest.stoppedCodexSnapshot(session));
            int starts = fixture.starts.get();
            fixture.missing = original;
            fixture.drop();
            context.waitFor(c -> session.ready() && !original.equals(session.connectedThread()), 240);
            String replacement = context.computeOnClient(c -> {
                retained.run();
                return session.connectedThread();
            });
            require(fixture.starts.get() == starts + 1 && fixture.submittedTo(replacement).isEmpty()
                    && fixture.submissions(instruction) == 1 && fixture.submissions(interrupted) == 1
                    && fixture.submissions("Only use the top row") == 1
                    && fixture.submissions("Keep the first wall") == 1
                    && fixture.submissions(withdrawn) == 0 && fixture.submissions(edited) == 0
                    && fixture.submissions(pending) == 0,
                    "Confirmed missing recovery replayed input or created multiple replacements");
            var replacementContext = await(context, fixture.tool(replacement, replacement, "context", "{}"));
            require(replacementContext.has("content") && !replacementContext.has("isError"),
                    "Replacement has no usable game bridge");

            context.runOnClient(c -> session.disconnect());
            fixture.wrongResumeId = "not-the-requested-thread";
            try {
                attach(context, fixture.endpoint(), replacement);
                throw new AssertionError("A mismatched resume ID was accepted");
            } catch (CompletionException ex) {
                require(CodexThreads.failureKey(ex).equals("atelier.codex.failure.resume"),
                        "A mismatched ID was classified as a missing rollout");
            }
            context.runOnClient(c -> {
                retained.run();
                require(!session.connected() && replacement.equals(session.lastThread()),
                        "Wrong resume ID displaced the verified thread");
            });
            require(fixture.starts.get() == starts + 1, "Mismatched resume started a new thread");

            fixture.wrongResumeId = "";
            require(attach(context, fixture.endpoint(), replacement).equals(replacement),
                    "Could not restore the verified replacement");
            fixture.missing = replacement;
            fixture.wrongProbe = true;
            fixture.drop();
            context.waitFor(c -> fixture.starts.get() > starts + 1 && session.connectionFailure() != null
                    && !session.connecting(), 240);
            context.runOnClient(c -> {
                retained.run();
                require(!session.ready() && replacement.equals(session.lastThread()),
                        "A replacement with the wrong game binding took ownership");
            });

            fixture.missing = "";
            fixture.wrongProbe = false;
            require(attach(context, fixture.endpoint(), replacement).equals(replacement),
                    "Could not return to the last verified thread");
            String newInstruction = "Continue only after this new player message";
            context.runOnClient(c -> {
                retained.run();
                require(session.send(newInstruction), "The original player could not resume");
            });
            context.waitFor(c -> !ConversationTest.paused(session) && !session.busy(), 120);
            require(fixture.submittedTo(replacement).equals(List.of(newInstruction)),
                    "A stopped or replaced thread resent an old instruction");
            coldRecovery(context, fixture, attach(context, fixture.endpoint(), ""));
            ResumeTest.selectedCodexHistory(context, fixture);
            LOGGER.info("Atelier offline Codex resume, replacement and paused work passed");
        } finally {
            context.runOnClient(c -> session.disconnect());
        }
    }

    private static void coldRecovery(ClientGameTestContext context, CodexFixture.Offline fixture, String thread) {
        var session = AtelierClient.session();
        context.waitFor(c -> session.ready() && session.link().idle(), 120);
        String repeated = "Inspect this crossing";
        String firstReply = "First inspection finished while offline";
        String secondReply = "Second inspection finished while offline";
        String draft = "Do not send this cold recovery note";
        fixture.hold(repeated);
        context.runOnClient(c -> require(session.send(repeated), "Could not start the first inspection"));
        context.waitFor(c -> session.busy() && session.link().idle()
                && session.lines().stream().anyMatch(line -> line.text().equals(repeated) && line.delivered()), 120);
        context.runOnClient(c -> ConversationTest.rejoin(c.level));
        fixture.completeWhileAway(thread, firstReply);
        context.waitFor(c -> thread.equals(session.lastThread()) && !session.connected() && session.usageAllowed(),
                120);
        require(thread.equals(attach(context, fixture.endpoint(), thread)), "Could not restore the first inspection");
        context.waitFor(c -> !session.codexModels().loading(), 120);
        context.runOnClient(c -> {
            var lines = session.lines();
            require(lines.stream().filter(line -> line.text().equals(repeated)).count() == 1
                    && lines.stream().filter(line -> line.text().equals(firstReply) && !line.turn().isEmpty())
                            .count() == 1
                    && ConversationTest.paused(session) && fixture.submissions(repeated) == 1,
                    "Cold recovery without a terminal checkpoint repeated an accepted message or lost its answer");
        });

        context.runOnClient(c -> {
            session.draft(draft);
            require(session.send(repeated), "Could not repeat the same instruction");
            // Let the fixture receive the request without allowing the client executor to handle the receipt.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (fixture.submissions(repeated) < 2 && System.nanoTime() - deadline < 0) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            require(fixture.submissions(repeated) == 2, "The fixture did not receive the second inspection");
            require(session.editQueued(true) == null, "The unacknowledged submission was editable");
            require(session.send(repeated), "Could not leave an identical instruction queued");
            ConversationTest.rejoin(c.level);
        });
        context.waitFor(c -> thread.equals(session.lastThread()) && !session.connected() && session.usageAllowed(),
                120);
        context.runOnClient(c -> require(unsentCount(session, repeated, "atelier.codex.unknown") == 1
                && unsentCount(session, repeated, "atelier.undelivered") == 1 && session.queued().isEmpty()
                && session.draft().equals(draft),
                "Disconnect confused the unacknowledged receipt with unsent input or lost the draft"));
        fixture.completeWhileAway(thread, secondReply);
        require(thread.equals(attach(context, fixture.endpoint(), thread)), "Could not restore the second inspection");
        context.runOnClient(c -> {
            var lines = session.lines();
            require(lines.stream().filter(line -> line.text().equals(repeated) && line.delivered()).count() == 2
                    && unsentCount(session, repeated, "atelier.undelivered") == 1
                    && unsentCount(session, repeated, "atelier.codex.unknown") == 0
                    && lines.stream().filter(line -> line.text().equals(firstReply) && !line.turn().isEmpty())
                            .count() == 1
                    && lines.stream().filter(line -> line.text().equals(secondReply)).count() == 1
                    && ConversationTest.paused(session) && session.queued().isEmpty() && session.draft().equals(draft)
                    && fixture.submissions(repeated) == 2
                    && fixture.submittedTo(thread).equals(List.of(repeated, repeated)),
                    "Cold recovery did not reconcile just the matching receipt, or sent old input again");
        });
    }

    static Runnable awaitServerReplacement(ClientGameTestContext context) {
        var game = context.computeOnClient(client -> client.gameDirectory.toPath());
        var fixture = new CodexFixture.Offline(game);
        var probe = fixture.pauseProbe();
        try {
            var opening = open(context, fixture.endpoint(), "");
            context.waitFor(c -> probe.arrived().isDone(), 120);
            fixture.closeWhenDisconnected();
            return () -> {
                probe.release().complete(null);
                context.waitFor(c -> opening.isDone(), 120);
                require(opening.isCompletedExceptionally(), "An old server's pending verification attached");
                context.runOnClient(c -> require(AtelierClient.session().connectedThread() == null,
                        "An unverified Codex thread crossed the replaced game server"));
            };
        } catch (RuntimeException | Error failure) {
            fixture.close();
            throw failure;
        }
    }

    private static void consecutiveSelections(ClientGameTestContext context, CodexSocket external, JsonObject tool) {
        var session = AtelierClient.session();
        int initial = context.computeOnClient(client -> session.lines().size());
        context.runOnClient(client -> {
            session.anchors().clear();
            session.anchors().add(RiverFixture.NORTH);
            session.send("Inspect the north endpoint");
            session.anchors().clear();
            session.anchors().add(RiverFixture.SOUTH);
            session.send("Inspect the south endpoint");
            session.anchors().clear();
        });

        context.waitFor(client -> session.lines().size() > initial + 2 && !session.busy(), 600);
        var current = StdioClient.read(await(context, external.request("mcpServer/tool/call", tool)), 0);
        var previous = current.getAsJsonArray("submittedMessages").asList().stream()
                .map(entry -> entry.getAsJsonObject())
                .filter(entry -> entry.get("message").getAsString().equals("Inspect the north endpoint"))
                .findFirst().orElseThrow();
        var args = new JsonObject();
        args.add("message_id", previous.get("clientUserMessageId"));
        tool.add("arguments", args);
        var north = StdioClient.read(await(context, external.request("mcpServer/tool/call", tool)), 0);
        var point = north.getAsJsonObject("submitted").getAsJsonArray("points").get(0).getAsJsonObject();
        require(point.getAsJsonArray("from").get(0).getAsInt() == RiverFixture.NORTH.getX()
                && point.getAsJsonArray("from").get(2).getAsInt() == RiverFixture.NORTH.getZ(),
                "The first of two messages lost its selection");
        tool.add("arguments", new JsonObject());

        int beforeExternal = context.computeOnClient(client -> session.lines().size());
        var outside = JsonParser.parseString("""
                {"input":[{"type":"text","text":"Look at today’s work"}]}
                """).getAsJsonObject();
        outside.add("threadId", tool.get("threadId"));
        await(context, external.request("turn/start", outside));
        context.waitFor(client -> session.lines().size() >= beforeExternal + 2 && !session.busy(), 600);
        var independent = StdioClient.read(await(context, external.request("mcpServer/tool/call", tool)), 0);
        require(!independent.has("submitted"), "An external user message inherited an unrelated selection");
    }

    private static long unsentCount(AtelierSession session, String text, String status) {
        return session.lines().stream().filter(line -> line.player() && line.text().equals(text) && !line.delivered()
                && line.statusText().equals(I18n.get(status))).count();
    }

    private static void switchWithQueuedMessage(ClientGameTestContext context, CodexFixture fixture, String thread) {
        var session = AtelierClient.session();
        String started = "First message for Codex";
        String first = "Only for the attached Codex thread";
        String second = "Also keep this in that thread";
        String merged = first + "\n" + second;
        String draft = "Unsubmitted note for this thread";
        context.runOnClient(client -> {
            // Persist the thread before testing a disconnect in the same tick as the pending inputs.
            require(session.send("Open the delivery test thread"), "Cannot initialize the delivery fixture");
        });
        context.waitFor(c -> session.lines().size() == 2 && !session.busy(), 600);
        int requests = fixture.requests();
        context.runOnClient(client -> {
            session.draft(draft);
            require(session.send(started),
                    "Could not start queued delivery on " + session.connectionKey());
            require(session.send(first) && session.send(second)
                    && session.queued().stream().map(AtelierScreen.Line::text)
                            .filter(text -> !text.equals(started)).toList().equals(List.of(merged)),
                    "The two pending Codex inputs did not merge before disconnect");
            session.disconnect();
            require(session.queued().isEmpty() && unsentCount(session, merged, "atelier.undelivered") == 1
                    && session.draft().equals(draft), "Disconnect lost the merged input or the independent draft");

            try {
                session.connectMcp();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }

            require(session.lines().stream().noneMatch(line -> line.text().contains(first))
                    && !session.draft().equals(draft), "The next session displayed input from the previous thread");
        });
        try (var successor = new StdioClient(context, session.descriptor())) {
            require(successor.raw("context", "{}").getAsJsonArray("content").size() == 1,
                    "The new client received text for the previous thread");
        }

        context.runOnClient(c -> session.disconnect());
        require(thread.equals(attach(context, fixture, thread)), "Could not reopen original Codex thread");
        context.waitFor(c -> !session.busy() && session.link().idle(), 120);
        context.runOnClient(c -> require(unsentCount(session, merged, "atelier.undelivered") == 1
                && session.draft().equals(draft) && session.queued().isEmpty(),
                "Reattaching lost the merged undelivered message or the original draft"));
        require(fixture.requests() <= requests + 1 && !fixture.lastUserText().contains(first)
                && !fixture.lastUserText().contains(second),
                "Reattaching replayed the undelivered Codex input");
    }

    private static void edit(ClientGameTestContext context, CodexSocket client, JsonObject tool) {
        var pos = new BlockPos(11, 110, 4);
        int region = context.computeOnClient(game -> {
            var session = AtelierClient.session();
            session.anchors().add(pos);
            session.design().automatic(false);
            return session.anchors().lastId();
        });
        tool.addProperty("tool", "atelier_action");
        tool.add("arguments", JsonParser.parseString("{\"op\":\"claim\",\"regions\":[" + region + "]}"));
        var claimed = StdioClient.read(await(context, client.request("mcpServer/tool/call", tool)), 0);
        require(claimed.has("regions"), "No claim: " + claimed);
        tool.addProperty("tool", "atelier_build");
        tool.add("arguments", JsonParser.parseString("""
                {"parts":[{"from":[11,110,4],"block":"polished_andesite"}]}
                """));
        var accepted = StdioClient.read(await(context, client.request("mcpServer/tool/call", tool)), 0);
        require("preview".equals(accepted.get("phase").getAsString()), "Codex edit bypassed design");
        tool.addProperty("tool", "atelier_action");
        tool.add("arguments", JsonParser.parseString("{\"op\":\"present\"}"));
        var review = StdioClient.read(await(context, client.request("mcpServer/tool/call", tool)), 0);
        require(review.has("awaitingPlayer") && review.get("awaitingPlayer").getAsBoolean(),
                "No player confirmation for Codex: " + review);
        var session = AtelierClient.session();
        context.runOnClient(game -> {
            require(game.level.getBlockState(pos).isAir(), "Codex wrote before approval");
            session.design().approve();
        });

        context.waitFor(game -> game.level.getBlockState(pos).is(Blocks.POLISHED_ANDESITE)
                && !session.design().hasDraft(), 200);
        context.runOnClient(game -> session.history(false));
        context.waitFor(game -> game.level.getBlockState(pos).isAir(), 200);
        tool.addProperty("tool", "atelier_context");
        tool.add("arguments", new JsonObject());
    }

    private static String attach(ClientGameTestContext context, CodexFixture fixture, String thread) {
        return attach(context, fixture.endpoint(), thread);
    }

    static String attach(ClientGameTestContext context, URI endpoint, String thread) {
        return await(context, open(context, endpoint, thread));
    }

    private static CompletableFuture<String> open(ClientGameTestContext context, URI endpoint, String thread) {
        return context.computeOnClient(client -> {
            try {
                var jar = Path.of(System.getProperty("atelier.test.jar", client.gameDirectory.getPath()));
                return AtelierClient.session().connectCodex(endpoint, thread, jar);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static CodexSocket connect(ClientGameTestContext context, CodexFixture fixture, List<JsonObject> events) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < end) {
            try (var probe = new Socket()) {
                probe.connect(new InetSocketAddress("127.0.0.1", fixture.endpoint().getPort()), 200);
            } catch (IOException e) {
                context.waitTicks(2);
                continue;
            }

            var socket = await(context, CodexSocket.connect(fixture.endpoint(), events::add, () -> {
            }));
            await(context, CodexThreads.initialize(socket));
            return socket;
        }

        throw new AssertionError("Local fixture did not bind");
    }

    private static <T> T await(ClientGameTestContext context, CompletableFuture<T> future) {
        context.waitFor(client -> future.isDone(), 1200);
        return future.join();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
