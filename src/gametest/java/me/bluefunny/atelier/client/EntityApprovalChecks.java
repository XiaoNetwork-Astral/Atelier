package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.resources.RegistryOps;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Display;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.ui.AtelierScreen;

public final class EntityApprovalChecks {
    private static final String APPROVE = "atelier.prompt.accept";
    private static final String DENY = "atelier.prompt.deny";
    private static final String SAMPLE_ID = "minecraft:text_display ";
    private static final Pattern PAGE = Pattern.compile("(\\d+)/(\\d+) >");
    private static final BlockPos CELL = new BlockPos(0, 129, 0);
    private static final AABB BAND = new AABB(-10, 128, -10, 12, 133, 12);
    private static final String PREVIEW = "Cinema Cue A129: " + "Ｗ".repeat(62);
    private static final String TEXT = PREVIEW + " approved only inside the cinema fixture";

    private EntityApprovalChecks() {
    }

    public static void run(ClientGameTestContext ctx, TestServerContext server, AtelierSession session) {
        var previous = ctx.computeOnClient(client -> client.screen);
        var scope = ctx.computeOnClient(client -> {
            assertParent(session, session.scope);
            return session.scope;
        });
        assertWorld(server, null, false);
        var screen = ctx.computeOnClient(client -> {
            var chat = new AtelierScreen(session, session.anchors());
            client.setScreen(chat);
            return chat;
        });
        try {
            ctx.waitTicks(7);
            rejectMarker(ctx, server, screen, session);
            sharedSign(ctx, screen, session);
            var rejected = propose(ctx, screen, session, create("Rejected cinema cue"), "create",
                    BlockBox.of(CELL, CELL));
            assertWorld(server, null, false);
            ctx.runOnClient(client -> press(screen, button(screen, DENY)));
            assertDenied(receipt(ctx, rejected));
            assertWorld(server, null, false);

            var creation = propose(ctx, screen, session, create(TEXT), "create", BlockBox.of(CELL, CELL));
            var previewId = inspectPreview(ctx, screen);
            assertWorld(server, previewId, false);
            ctx.runOnClient(client -> {
                var approve = button(screen, APPROVE);
                require(!approve.active, "Approve was active on the first preview page");
                click(screen, approve);
            });
            ctx.waitTicks(2);
            ctx.runOnClient(client -> require(session.team().question() == creation.question()
                    && !creation.reply().isDone(), "A click on disabled Approve answered the request"));
            assertWorld(server, previewId, false);
            reviewPages(ctx, screen, true);
            assertWorld(server, previewId, false);
            ctx.runOnClient(client -> press(screen, button(screen, APPROVE)));
            var created = receipt(ctx, creation);
            require(created.has("applied") && created.get("applied").getAsBoolean(), created);
            require(created.has("action"), created);
            var action = UUID.fromString(created.get("action").getAsString());
            require(affectedId(created).equals(previewId), created);
            assertWorld(server, previewId, true);

            for (boolean approve : new boolean[]{false, true}) {
                var args = new JsonObject();
                args.addProperty("op", "undo");
                args.addProperty("action", action.toString());
                var undo = propose(ctx, screen, session, args, "undo", BlockBox.of(CELL, CELL));
                ctx.runOnClient(client -> {
                    var lines = undo.question().itemLabel().getString().lines().toList();
                    require(lines.contains(SAMPLE_ID + previewId)
                            && lines.contains(
                                    Component.translatable("atelier.entity.text", "\"" + PREVIEW + "…\"").getString())
                            && lines.contains(label("atelier.entity.text_shortened")), lines);
                });
                assertWorld(server, previewId, true);
                if (approve) {
                    reviewPages(ctx, screen, false);
                    assertWorld(server, previewId, true);
                }
                ctx.runOnClient(client -> press(screen, button(screen, approve ? APPROVE : DENY)));
                var result = receipt(ctx, undo);
                if (approve) {
                    require(result.has("applied") && result.get("applied").getAsBoolean()
                            && result.has("undone") && result.get("undone").getAsString().equals(action.toString())
                            && !result.has("action") && affectedId(result).equals(previewId), result);
                } else {
                    assertDenied(result);
                }
                assertWorld(server, previewId, !approve);
            }
        } finally {
            ctx.runOnClient(client -> {
                if (client.screen == screen) {
                    client.setScreen(previous);
                }
            });
        }
        ctx.runOnClient(client -> {
            require(client.screen == previous, "Entity check did not restore the previous screen");
            assertParent(session, scope);
        });
    }

    private static void rejectMarker(ClientGameTestContext ctx, TestServerContext server, AtelierScreen screen,
            AtelierSession session) {
        var args = JsonParser.parseString("""
                {"op":"create","type":"minecraft:marker","from":[1,130,1],"to":[0,129,0],"config":{"name":"Screen A"}}
                """).getAsJsonObject();
        var preview = propose(ctx, screen, session, args, "create", BlockBox.of(CELL, CELL.offset(1, 1, 1)));
        var id = ctx.computeOnClient(client -> {
            var lines = preview.question().itemLabel().getString().lines().toList();
            var label = Component.translatable("atelier.entity.marker.after", "0 129 0", "1 130 1", "\"Screen A\"");
            require(lines.contains(label.getString()), lines);
            require(lines.contains("minecraft:marker × 1"), lines);
            return sampleId(lines, "minecraft:marker ");
        });
        server.runOnServer(game -> require(game.overworld().getEntity(id) == null, "Preview created a world marker"));
        reviewPages(ctx, screen, false);
        screenshot(ctx, screen, "atelier-entity-approval-marker");
        ctx.runOnClient(client -> press(screen, button(screen, DENY)));
        assertDenied(receipt(ctx, preview));
        server.runOnServer(game -> require(game.overworld().getEntity(id) == null, "Denied marker was created"));
    }

    private static void sharedSign(ClientGameTestContext ctx, AtelierScreen screen, AtelierSession session) {
        var cfg = JsonParser.parseString("""
                {"scope":"shared","mode":"text","points":[[0,129,0]],"text":"Cinema entrance"}
                """).getAsJsonObject();
        assertDenied(noteDecision(ctx, screen, session, cfg, false));
        var created = noteDecision(ctx, screen, session, cfg, true);
        var id = created.get("id");
        require(created.get("persistent").getAsBoolean() && !created.get("local").getAsBoolean(), created);
        var edit = new JsonObject();
        edit.addProperty("scope", "shared");
        edit.addProperty("mode", "edit");
        edit.add("id", id);
        edit.add("revision", created.get("revision"));
        edit.addProperty("text", "Hall A\nEntrance");
        var updated = noteDecision(ctx, screen, session, edit, true);
        require(id.equals(updated.get("id")) && updated.getAsJsonObject("config").get("text").equals(edit.get("text"))
                && updated.get("revision").getAsLong() > created.get("revision").getAsLong(), updated);
        var erase = new JsonObject();
        erase.addProperty("scope", "shared");
        erase.addProperty("mode", "erase");
        erase.add("id", id);
        erase.add("revision", updated.get("revision"));
        var removed = noteDecision(ctx, screen, session, erase, true);
        require(id.equals(removed.get("id")) && removed.get("removed").getAsBoolean(), removed);
    }

    private static JsonObject noteDecision(ClientGameTestContext ctx, AtelierScreen screen, AtelierSession session,
            JsonObject config, boolean accept) {
        var args = new JsonObject();
        args.addProperty("op", "annotation");
        args.add("config", config);
        var reply = ctx.computeOnClient(client -> session.invoke("atelier_axiom_query", args));
        ctx.waitFor(client -> reply.isDone() || session.team().question() != null
                && find(screen, b -> b.getMessage().getString().equals(label(DENY))) != null, 120);
        var proposal = ctx.computeOnClient(client -> {
            var q = session.team().question();
            require(!reply.isDone() && q != null && q.approval() && q.actionApproval()
                    && BlockBox.of(CELL).equals(q.originalBounds())
                    && q.text().contains(label("atelier.annotation.visible"))
                    && !q.text().contains("annotationTicket"), "No isolated approval for " + config);
            return new Proposal(q, reply);
        });
        reviewPages(ctx, screen, false);
        ctx.runOnClient(client -> press(screen, button(screen, accept ? APPROVE : DENY)));
        var result = receipt(ctx, proposal);
        require(!result.has("annotationTicket"), result);
        return result;
    }

    private static JsonObject create(String text) {
        var args = JsonParser.parseString("""
                {"op":"create","at":[0.5,129,0.5],"config":{"kind":"text"}}
                """).getAsJsonObject();
        args.getAsJsonObject("config").addProperty("text", text);
        return args;
    }

    private static Proposal propose(ClientGameTestContext ctx, AtelierScreen screen, AtelierSession session,
            JsonObject args, String operation, BlockBox expected) {
        var reply = ctx.computeOnClient(client -> session.invoke("atelier_entity", args));
        ctx.waitFor(client -> reply.isDone() || session.team().question() != null
                && client.screen == screen && find(screen, b -> b.getMessage().getString().equals(label(DENY))) != null,
                120);
        return ctx.computeOnClient(client -> {
            require(!reply.isDone(), "Entity request did not wait for the player: " + reply.getNow(null));
            var q = session.team().question();
            require(q != null && q.actionApproval() && q.originalBounds() != null && q.approval(),
                    "No entity approval for " + operation);
            require(q.itemLabel().getString().startsWith(title(operation)), q.itemLabel());
            require(expected.equals(q.originalBounds()), q.originalBounds());
            return new Proposal(q, reply);
        });
    }

    private static UUID inspectPreview(ClientGameTestContext ctx, AtelierScreen screen) {
        return ctx.computeOnClient(client -> {
            var page = pager(screen);
            require(page != null && page.getMessage().getString().startsWith("1/"), "No first approval page");
            var heading = find(screen, b -> b.getMessage().getString().isEmpty() && b.getY() == page.getY()
                    && b.getHeight() == page.getHeight());
            require(heading != null, "No approval preview heading next to the page control");
            press(screen, heading);
            var card = find(screen, b -> b.getMessage().getString().startsWith(title("create")));
            require(card != null, "The collapsed action card did not show the creation title");
            var lines = card.getMessage().getString().lines().toList();
            var bounds = Component.translatable("atelier.entity.bounds", "0 129 0", "0 129 0");
            var text = Component.translatable("atelier.entity.text", "\"" + TEXT + "\"");
            require(lines.contains(Component.translatable("atelier.entity.counts", 1, 1, 0, 0).getString())
                    && lines.contains(bounds.getString())
                    && lines.contains("minecraft:text_display × 1")
                    && lines.contains(Component.translatable("atelier.entity.to", "[0.5, 129.0, 0.5]").getString())
                    && lines.contains(Component.translatable("atelier.entity.yaw", 0.0).getString()
                            + "  " + Component.translatable("atelier.entity.pitch", 0.0).getString())
                    && lines.contains(text.getString())
                    && !lines.contains(label("atelier.entity.text_shortened"))
                    && !card.getMessage().getString().contains("entityTicket"), lines);
            var id = sampleId(lines, SAMPLE_ID);
            press(screen, card);
            return id;
        });
    }

    private static UUID sampleId(List<String> lines, String prefix) {
        int index = lines.indexOf(label("atelier.entity.sample"));
        require(index >= 0 && index + 1 < lines.size(), lines);
        var sample = lines.get(index + 1);
        require(sample.startsWith(prefix), "Wrong entity in preview: " + lines);
        return UUID.fromString(sample.substring(prefix.length()));
    }

    private static void reviewPages(ClientGameTestContext ctx, AtelierScreen screen, boolean evidence) {
        int pages = ctx.computeOnClient(client -> {
            var page = pager(screen);
            if (page == null) {
                require(!evidence && button(screen, APPROVE).active, "Required paginated review is missing");
                return 1;
            }
            var count = PAGE.matcher(page.getMessage().getString());
            require(count.matches(), page.getMessage());
            int total = Integer.parseInt(count.group(2));
            require(total > 1, page.getMessage());
            return total;
        });
        for (int page = 1; pages > 1 && page <= pages; page++) {
            int shown = page;
            ctx.runOnClient(client -> {
                require(client.screen == screen, "The approval screen closed during review");
                var next = pager(screen);
                require(next != null && next.getMessage().getString().equals(shown + "/" + pages + " >"),
                        "Wrong approval page: " + shown + "/" + pages);
                require(button(screen, APPROVE).active == (shown == pages) && button(screen, DENY).active,
                        "Wrong decision controls on page " + shown + "/" + pages);
            });
            if (evidence) {
                screenshot(ctx, screen, "atelier-entity-approval-create-page-" + shown + "-of-" + pages
                        + (shown == pages ? "-ready" : "-locked"));
            }
            if (shown < pages) {
                ctx.runOnClient(client -> press(screen, pager(screen)));
            }
        }
    }

    private static void screenshot(ClientGameTestContext ctx, AtelierScreen screen, String name) {
        ctx.waitTicks(2);
        var saved = ctx.computeOnClient(client -> {
            require(client.screen == screen, "Cannot capture a hidden entity approval");
            var file = client.gameDirectory.toPath().resolve("verification").resolve(name + ".png");
            var captured = new CompletableFuture<Path>();
            Screenshot.takeScreenshot(client.getMainRenderTarget(), image -> {
                try (image) {
                    Files.createDirectories(file.getParent());
                    image.writeToFile(file);
                    if (Files.size(file) == 0) {
                        throw new IOException("Empty entity approval screenshot: " + file);
                    }
                    captured.complete(file);
                } catch (IOException failure) {
                    captured.completeExceptionally(failure);
                }
            });
            return captured;
        });
        ctx.waitFor(client -> saved.isDone(), 120);
        System.out.println("Entity approval screenshot: " + saved.join().toAbsolutePath());
    }

    private static JsonObject receipt(ClientGameTestContext ctx, Proposal proposal) {
        ctx.waitFor(client -> proposal.reply().isDone(), 120);
        var reply = proposal.reply().join();
        require(!reply.has("isError") && !reply.toString().contains("entityTicket"), reply);
        var content = reply.getAsJsonArray("content");
        require(content != null && content.size() == 1, reply);
        var item = content.get(0).getAsJsonObject();
        require(item.has("type") && item.get("type").getAsString().equals("text") && item.has("text"), item);
        var result = JsonParser.parseString(item.get("text").getAsString()).getAsJsonObject();
        require(!result.toString().contains("entityTicket"), result);
        return result;
    }

    private static UUID affectedId(JsonObject result) {
        var ids = result.getAsJsonArray("ids");
        require(ids != null && ids.size() == 1, result);
        return UUID.fromString(ids.get(0).getAsString());
    }

    private static void assertDenied(JsonObject result) {
        require(result.has("allowed") && !result.get("allowed").getAsBoolean() && !result.has("action")
                && !result.has("ids") && (!result.has("applied") || !result.get("applied").getAsBoolean()), result);
    }

    private static void assertWorld(TestServerContext server, UUID id, boolean present) {
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(CELL).isAir(), "Entity operation changed the target block");
            var displays = level.getEntitiesOfClass(Display.class, BAND, display -> true);
            require(displays.size() == (present ? 1 : 0), "Unexpected displays in the approval fixture: " + displays);
            if (!present) {
                require(id == null || level.getEntity(id) == null,
                        "Display remains loaded outside the fixture: " + id);
                return;
            }
            var entity = displays.getFirst();
            require(entity instanceof Display.TextDisplay && entity.getUUID().equals(id)
                    && entity.position().equals(new Vec3(0.5, 129, 0.5)), entity);
            var problems = new ProblemReporter.Collector();
            var output = TagValueOutput.createWithContext(problems, level.registryAccess());
            entity.saveWithoutId(output);
            require(problems.isEmpty(), "Could not read committed display data");
            var ops = RegistryOps.create(NbtOps.INSTANCE, level.registryAccess());
            var text = ComponentSerialization.CODEC.parse(ops, output.buildResult().get("text")).getOrThrow();
            require(text.equals(Component.literal(TEXT)), "Committed display text did not match the full literal");
        });
    }

    private static void assertParent(AtelierSession session, String scope) {
        require(session.conversations().active() == session && session.scope.equals(scope) && session.busy()
                && session.team().question() == null && !session.design().hasDraft(),
                "Entity approval did not leave the parent conversation waiting for its model");
    }

    private static String title(String operation) {
        return Component.translatable("atelier.entity.confirm", label("atelier.entity.op." + operation)).getString();
    }

    private static String label(String translation) {
        return Component.translatable(translation).getString();
    }

    private static Button button(AtelierScreen screen, String translation) {
        var button = find(screen, b -> b.getMessage().getString().equals(label(translation)));
        require(button != null, "Missing approval control " + translation);
        return button;
    }

    private static Button pager(AtelierScreen screen) {
        return find(screen, b -> PAGE.matcher(b.getMessage().getString()).matches());
    }

    private static Button find(AtelierScreen screen, Predicate<Button> match) {
        for (var child : screen.children()) {
            if (child instanceof Button button && button.visible && match.test(button)) {
                return button;
            }
        }
        return null;
    }

    private static void press(AtelierScreen screen, Button button) {
        require(button != null && button.active, "Approval screen button not active");
        require(click(screen, button), "Approval screen ignored " + button.getMessage().getString());
    }

    private static boolean click(AtelierScreen screen, Button button) {
        double x = button.getX() + button.getWidth() / 2.0;
        double y = button.getY() + button.getHeight() / 2.0;
        boolean handled = screen.mouseClicked(x, y, 0);
        screen.mouseReleased(x, y, 0);
        return handled;
    }

    private static void require(boolean condition, Object message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private record Proposal(Team.Question question, CompletableFuture<JsonObject> reply) {
    }
}
