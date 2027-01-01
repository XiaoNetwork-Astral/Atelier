package me.bluefunny.atelier.client;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.AtelierScreen.Line;
import me.bluefunny.atelier.client.ui.GuideScreen;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.server.SelectionAccess;

public final class ScopeProbe {
    private static final String REVISE = "Revise the draft";
    private static final String BUILD = "Place the stone pair";
    private static final String REWIND = "atelier.rewind.";

    private final Consumer<String> capture;
    private final FixtureModel provider = new FixtureModel();
    private AtelierSession root;
    private AtelierSession session;
    private Screen previousScreen;
    private AtelierScreen chat;
    private int claim;
    private int guard;
    private BlockPos draft;
    private BlockPos live;
    private Line target;
    private List<Line> transcript;
    private CompletableFuture<?> pending;
    private AssertionError failure;
    private int step;
    private int ticks;
    private boolean seekNewest;
    private long choiceVisible;
    private boolean ownsCells;
    private boolean connected;

    public ScopeProbe(Consumer<String> capture) {
        this.capture = capture;
    }

    public boolean tick(Minecraft client) {
        if (failure != null) {
            if (pending != null && !pending.isDone() && ++ticks < 240) {
                return false;
            }
            if (pending != null && pending.isDone()) {
                try {
                    pending.join();
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
        try {
            require(++ticks < 240, "Timed out" + (session == null ? "" : ": " + session.status()));
            if (pending != null) {
                if (!pending.isDone()) {
                    return false;
                }
                pending.join();
                pending = null;
            }
            if (advance(client)) {
                return true;
            }
        } catch (IOException | ReflectiveOperationException | RuntimeException | AssertionError error) {
            failure = error instanceof AssertionError assertion
                    ? assertion
                    : new AssertionError("Scope step " + step, error);
            ticks = 0;
            try {
                cleanup(client);
                if (ownsCells) {
                    server(client, this::clearCells);
                    pending = CompletableFuture.allOf(root.accessReady(), pending);
                } else {
                    pending = null;
                }
            } catch (RuntimeException | AssertionError cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
                throw failure;
            }
        }
        return false;
    }

    private boolean advance(Minecraft client) throws IOException, ReflectiveOperationException {
        switch (step) {
            case 0 -> {
                if (client.player == null || client.level == null || client.getSingleplayerServer() == null) {
                    return false;
                }
                root = AtelierClient.session();
                require(!root.ready() && !root.connected() && !root.connecting() && !root.design().hasDraft(),
                        "Expected an idle, disconnected root session");
                GlobalPreferenceChecks.run();
                previousScreen = client.gui.screen();
                var player = client.player.blockPosition();
                draft = new BlockPos((player.getX() & ~15) + 6, 73, (player.getZ() & ~15) + 7);
                live = draft.east(2);
                server(client, level -> {
                    checkDraftAir(level);
                    require(level.getBlockState(live).isAir() && level.getBlockState(live.east()).isAir(),
                            "World fixture overlaps existing construction");
                });
            }
            case 1 -> {
                ownsCells = true;
                var anchors = root.anchors();
                require(anchors.add(draft) && anchors.extend(live.east()), "Could not select fixture area");
                claim = anchors.lastId();
                anchors.permission(anchors.find(claim), Permission.WRITE);
                // Keep the protection handle independent of the region locked by the active claim.
                require(anchors.add(draft), "Could not add the old draft's protection handle");
                guard = anchors.lastId();
                anchors.permission(anchors.find(guard), Permission.WRITE);
                root.connectApi(provider);
                connected = true;
                root.conversations().syncInitial();
                root.conversations().create();
                session = root.conversations().active();
                require(session != root && provider.child != null && session.ready(), "Could not open fixture chat");
                session.design().automatic(false);
                pending = root.accessReady();
            }
            case 2 -> send("Save the original draft");
            case 3 -> {
                if (!modelWaiting()) {
                    return false;
                }
                claim();
            }
            case 4 -> build(draft, draft, "gold_block");
            case 5 -> present();
            case 6 -> provider.child.answer();
            case 7 -> {
                if (!session.design().ready()) {
                    return false;
                }
                requireDraft(1);
                send(REVISE);
            }
            case 8 -> {
                if (!modelWaiting()) {
                    return false;
                }
                build(draft.east(), draft.east(), "stone");
            }
            case 9 -> present();
            case 10 -> provider.child.answer();
            // WORK was checked with the old draft protected. Relaxing access may not expand it to DRAFT.
            case 11 -> {
                if (!session.design().ready()) {
                    return false;
                }
                requireDraft(2);
                remember(REVISE);
                chat = new AtelierScreen(session, root.anchors());
                client.gui.setScreen(chat);
                protect(client, true);
            }
            case 12, 16, 21, 32 -> {
                if (!openRewind(client)) {
                    return false;
                }
            }
            case 13 -> {
                if (!settledChoice(REWIND + "work")) {
                    return false;
                }
                capture.accept("keep-current");
                requireDraft(2);
                require(button(REWIND + "draft_work") == null, "Protected draft was offered for restoration");
                require(button(REWIND + "keep", 0) != null, "Missing work-only notice");
                protect(client, false);
            }
            case 14 -> press(REWIND + "work");
            case 15 -> {
                if (button(REWIND + "cancel") != null) {
                    return false;
                }
                require(session.status().contains(I18n.get(REWIND + "work_unchanged")),
                        "Work-only rewind did not complete as work only: " + session.status());
                requireDraft(2);
                require(session.lines().equals(transcript), "Work-only rewind changed the conversation");
                server(client, this::checkDraftAir);
            }
            // DRAFT was checked as writable. Tightening access must reject the combined choice and keep the dialog.
            case 17 -> {
                if (!settledChoice(REWIND + "draft_both")) {
                    return false;
                }
                capture.accept("restore-draft");
                protect(client, true);
            }
            case 18 -> press(REWIND + "draft_both");
            case 19 -> {
                require(client.gui.screen() == chat && button(REWIND + "cancel") != null,
                        "Rejected draft recovery dismissed the dialog");
                if (!active(REWIND + "work")) {
                    return false;
                }
                require(active(REWIND + "chat") && button(REWIND + "draft_both") == null,
                        "Rejected draft recovery did not refresh the options");
                requireDraft(2);
                require(session.lines().equals(transcript), "Rejected draft recovery truncated the conversation");
                protect(client, false);
            }
            case 20 -> press(REWIND + "cancel");
            case 22 -> {
                if (!active(REWIND + "draft_work")) {
                    return false;
                }
                press(REWIND + "draft_work");
            }
            case 23 -> {
                if (button(REWIND + "cancel") != null || !session.design().ready()) {
                    return false;
                }
                requireDraft(1);
                require(session.status().contains(I18n.get(REWIND + "draft_done")), "Old draft was not restored");
                require(session.lines().size() >= transcript.size()
                        && session.lines().subList(0, transcript.size()).equals(transcript),
                        "Draft-only recovery changed prior conversation lines");
                server(client, this::checkDraftAir);
            }
            case 24 -> session.design().discard();
            // A real approved action supplies the message boundary for the ABA continuity check.
            case 25 -> {
                if (session.design().hasDraft() || root.anchors().locked(root.anchors().find(claim))
                        || !session.link().idle()) {
                    return false;
                }
                send(BUILD);
            }
            case 26 -> {
                if (!modelWaiting()) {
                    return false;
                }
                claim();
            }
            case 27 -> build(live, live.east(), "stone");
            case 28 -> present();
            case 29 -> provider.child.answer();
            case 30 -> {
                if (!active("atelier.design.build")) {
                    return false;
                }
                press("atelier.design.build");
            }
            case 31 -> {
                if (session.design().hasDraft() || session.results().active()
                        || !client.level.getBlockState(live).is(Blocks.STONE)
                        || !client.level.getBlockState(live.east()).is(Blocks.STONE)) {
                    return false;
                }
                remember(BUILD);
            }
            case 33 -> {
                if (!active(REWIND + "both")) {
                    return false;
                }
                server(client, level -> {
                    checkStonePair(level);
                    require(level.setBlock(live, Blocks.GOLD_BLOCK.defaultBlockState(), 2)
                            && level.setBlock(live, Blocks.STONE.defaultBlockState(), 2),
                            "Could not change and restore the visible block without rewinding history");
                });
            }
            case 34 -> press(REWIND + "both");
            case 35 -> {
                if (!settledChoice(REWIND + "chat_only")) {
                    return false;
                }
                capture.accept("conflicted");
                require(button(REWIND + "conflict", 1) != null && button(REWIND + "work") == null
                        && button(REWIND + "both") == null, "Continuity conflict still offered world rewind");
                require(session.lines().equals(transcript), "Continuity conflict changed the conversation");
                server(client, this::checkStonePair);
            }
            case 36 -> press(REWIND + "chat_only");
            case 37 -> {
                require(button(REWIND + "cancel") == null && session.draft().equals(BUILD)
                        && session.lines().equals(transcript.subList(0, transcript.indexOf(target))),
                        "Chat-only choice did not restore the input and retain the earlier transcript");
                server(client, level -> {
                    checkStonePair(level);
                    checkDraftAir(level);
                    clearCells(level);
                });
            }
            case 38 -> {
                ownsCells = false;
                require(root.conversations().remove(session), "Could not remove the fixture conversation");
                cleanup(client);
                pending = root.accessReady();
            }
            case 39 -> checkExternalSwitches();
            case 40 -> checkDetachedApiHistory();
            default -> {
                return true;
            }
        }
        step++;
        choiceVisible = 0;
        ticks = 0;
        return false;
    }

    private void checkExternalSwitches() throws IOException, ReflectiveOperationException {
        connected = true;
        var select = modeSelector();
        select.invoke(root.workspace(), Mode.MCP);
        root.connectMcp();
        String mcpScope = root.scope;
        root.draft("MCP fixture draft");
        root.interrupt();

        // ConnectionScreen persists the new mode before disconnecting the old provider.
        select.invoke(root.workspace(), Mode.CLAUDE);
        root.disconnect();
        root.connectMcp(true);
        String claudeScope = root.scope;
        require(root.activeMode() == Mode.CLAUDE && root.constructionPaused() && root.draft().isEmpty()
                && !claudeScope.equals(mcpScope), "Switching to Claude lifted the stop or kept the MCP scope");
        var mcp = detached(mcpScope);
        require(mcp.constructionPaused() && mcp.draft().equals("MCP fixture draft"),
                "The MCP archive lost its own stop or draft");
        require(root.conversations().remove(mcp), "Could not remove the old MCP scope before switching back");

        root.draft("Claude fixture draft");
        root.disconnect();
        select.invoke(root.workspace(), Mode.MCP);
        root.disconnect();
        root.connectMcp();
        require(root.activeMode() == Mode.MCP && root.constructionPaused() && root.draft().isEmpty()
                && !root.scope.equals(claudeScope) && !root.scope.equals(mcpScope),
                "Disconnecting first lifted the stop or carried the Claude scope into MCP");
        require(detached(claudeScope).draft().equals("Claude fixture draft"), "The Claude archive lost its draft");

        select.invoke(root.workspace(), Mode.CLAUDE);
        root.disconnect();
        root.connectMcp(true);
        require(root.scope.equals(claudeScope) && root.constructionPaused()
                && root.draft().equals("Claude fixture draft"),
                "Reopening Claude did not restore its own archived scope and stop");
        root.disconnect();
        connected = false;
    }

    private void checkDetachedApiHistory() throws ReflectiveOperationException {
        var first = new ApiProfile(URI.create("https://first.fixture.invalid"), "",
                ApiOptions.defaults("scope-fixture", false));
        var second = new ApiProfile(URI.create("https://second.fixture.invalid"), "",
                ApiOptions.defaults("scope-fixture", false));
        connected = true;
        modeSelector().invoke(root.workspace(), Mode.API);
        root.applyApi(first);
        String firstScope = root.scope;
        root.draft("Original API draft");
        root.disconnect();
        detached(firstScope).draft("Edited while detached");

        root.applyApi(second);
        require(!root.scope.equals(firstScope) && root.draft().isEmpty()
                && detached(firstScope).draft().equals("Edited while detached"),
                "Connecting to a new endpoint lost the detached edit or copied it into the new scope");
        root.disconnect();
        root.applyApi(first);
        require(root.scope.equals(firstScope) && root.draft().equals("Edited while detached"),
                "Reopening the first endpoint did not restore the detached edit");

        root.disconnect();
        require(root.conversations().remove(detached(firstScope)), "Could not delete the offline API history");
        root.applyApi(second);
        require(root.conversations().all().stream().noneMatch(chat -> chat.scope.equals(firstScope)),
                "Connecting to the second endpoint resurrected the deleted history");
        root.disconnect();
        root.applyApi(first);
        require(!root.scope.equals(firstScope) && root.draft().isEmpty(),
                "Reopening the first endpoint restored a deleted draft");
        root.disconnect();
        connected = false;
    }

    private static Method modeSelector() throws NoSuchMethodException {
        var select = Workspace.class.getDeclaredMethod("selectMode", Mode.class);
        select.setAccessible(true);
        return select;
    }

    private AtelierSession detached(String scope) {
        return root.conversations().all().stream().filter(chat -> chat != root && chat.scope.equals(scope))
                .findFirst().orElseThrow();
    }

    private void send(String text) {
        require(session.send(text), "Could not send " + text);
    }

    private boolean modelWaiting() {
        return provider.child.waiting() && session.link().idle();
    }

    private void claim() {
        tool("action", "{'op':'claim','regions':[" + claim + "]}");
    }

    private void build(BlockPos from, BlockPos to, String block) {
        tool("build", "{'parts':[{'from':" + point(from) + ",'to':" + point(to) + ",'block':'" + block + "'}]}");
    }

    private void present() {
        tool("action", "{'op':'present'}");
    }

    private void tool(String tool, String args) {
        pending = session.invoke("atelier_" + tool, JsonParser.parseString(args).getAsJsonObject())
                .thenAccept(reply -> {
                    require(!reply.has("error") && !reply.has("isError"), "Tool failed: " + tool + " " + reply);
                    var content = reply.getAsJsonArray("content").get(0).getAsJsonObject();
                    var receipt = JsonParser.parseString(content.get("text").getAsString()).getAsJsonObject();
                    require(!receipt.has("error"), "Tool failed: " + tool + " " + receipt);
                });
    }

    private static String point(BlockPos pos) {
        return "[" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "]";
    }

    private void remember(String text) {
        seekNewest = true;
        transcript = session.lines();
        target = transcript.stream().filter(line -> line.player() && line.text().equals(text)).findFirst()
                .orElseThrow(() -> new AssertionError("Missing rewind target " + text));
        require(session.canRewind(target), "Message cannot be rewound: " + text);
    }

    private void protect(Minecraft client, boolean readOnly) {
        var permission = readOnly ? Permission.READ : Permission.WRITE;
        var anchors = root.anchors();
        var selection = anchors.find(guard);
        anchors.permission(selection, permission);
        require(anchors.permission(selection) == permission, "Permission slider did not change the guard selection");
        var server = client.getSingleplayerServer();
        pending = root.accessReady().thenCompose(ignored -> server.submit(() -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            var access = SelectionAccess.current(player);
            require(access.readOnly().stream().anyMatch(box -> box.contains(draft)) == readOnly,
                    "Server did not install the requested protection");
            return null;
        }));
    }

    private boolean openRewind(Minecraft client) throws ReflectiveOperationException {
        if (client.gui.screen() instanceof GuideScreen guide) {
            guide.onClose();
            return false;
        }
        require(client.gui.screen() == chat, "Fixture chat lost focus");
        require(session.canRewind(target), "Rewind target disappeared: " + target.text());
        var area = (ScreenRectangle) ChatHit.BOUNDS.invoke(chat, chat.width, chat.height);
        int x = area.right() - 20;
        // A previous rewind can leave the transcript pinned above the new message.
        if (seekNewest && ChatHit.SCROLL.getInt(chat) > 0) {
            chat.mouseScrolled(x, area.top() + 15, 0, -1);
            return false;
        }
        seekNewest = false;
        for (int y = area.bottom() - 1; y >= area.top(); y--) {
            if (ChatHit.HISTORY.invoke(chat, (double) x, (double) y) == target) {
                click(x, y);
                require(button(REWIND + "cancel") != null, "Rewind icon did not open the dialog");
                return true;
            }
        }
        if (ticks % 5 == 0) {
            chat.mouseScrolled(x, area.top() + 15, 0, 1);
        }
        return false;
    }

    private Button button(String key, Object... args) {
        var label = Component.translatable(key, args).getContents();
        return chat.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.visible && b.getMessage().getContents().equals(label)).findFirst().orElse(null);
    }

    private boolean settledChoice(String key) {
        if (!active(key)) {
            choiceVisible = 0;
            return false;
        }
        long now = System.nanoTime();
        if (choiceVisible == 0) {
            choiceVisible = now;
        }
        // The active widgets can be newer than the framebuffer during a rewind transition.
        return now - choiceVisible >= 360_000_000L;
    }

    private boolean active(String key) {
        var button = button(key);
        return button != null && button.active;
    }

    private void press(String key) {
        var button = button(key);
        require(button != null && button.active && Minecraft.getInstance().gui.screen() == chat,
                "Missing or inactive button " + key);
        click(button.getX() + button.getWidth() / 2, button.getY() + button.getHeight() / 2);
    }

    private void click(int x, int y) {
        var event = new MouseButtonEvent(x, y, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        require(chat.mouseClicked(event, false), "Fixture click was not accepted");
        chat.mouseReleased(event);
    }

    private void requireDraft(int cells) {
        require(session.design().hasDraft() && session.design().size() == cells,
                "Expected an editable draft of " + cells + " cells, got " + session.design().size());
    }

    private void checkDraftAir(ServerLevel level) {
        require(level.getBlockState(draft).isAir() && level.getBlockState(draft.east()).isAir(),
                "Draft cells were written to the world");
    }

    private void checkStonePair(ServerLevel level) {
        require(level.getBlockState(live).is(Blocks.STONE) && level.getBlockState(live.east()).is(Blocks.STONE),
                "The approved pair was not left intact");
    }

    private void clearCells(ServerLevel level) {
        for (int i = 0; i < 4; i++) {
            level.setBlock(draft.east(i), Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private void server(Minecraft client, Consumer<ServerLevel> operation) {
        var server = client.getSingleplayerServer();
        pending = server.submit(() -> {
            operation.accept(server.overworld());
            return null;
        });
    }

    private void cleanup(Minecraft client) {
        if (guard != 0) {
            removeSelection(guard);
            guard = 0;
        }
        if (connected) {
            root.disconnect();
            connected = false;
        }
        if (claim != 0) {
            removeSelection(claim);
            claim = 0;
        }
        if (chat != null) {
            client.gui.setScreen(previousScreen);
            chat = null;
        }
    }

    private void removeSelection(int id) {
        var anchors = root.anchors();
        var selection = anchors.find(id);
        if (selection != null) {
            anchors.remove(anchors.managed().indexOf(selection));
            require(anchors.find(id) == null, "Could not remove fixture selection " + id);
        }
    }

    private void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("Scope step " + step + ": " + message);
        }
    }

    private static final class ChatHit {
        // Read layout and hit testing only; the actual click enters through Window.mouseClicked.
        private static final Field SCROLL;
        static {
            try {
                SCROLL = AtelierScreen.class.getDeclaredField("scroll");
                SCROLL.setAccessible(true);
            } catch (ReflectiveOperationException error) {
                throw new AssertionError(error);
            }
        }
        private static final Method BOUNDS = method("detailBounds", int.class, int.class);
        private static final Method HISTORY = method("historyAction", double.class, double.class);

        private static Method method(String name, Class<?>... types) {
            try {
                var method = AtelierScreen.class.getDeclaredMethod(name, types);
                method.setAccessible(true);
                return method;
            } catch (ReflectiveOperationException error) {
                throw new AssertionError(error);
            }
        }
    }

    static final class FixtureModel implements ModelConnection {
        private FixtureModel child;
        private CompletableFuture<JsonObject> response;

        @Override
        public String provider() {
            return "Scope fixture";
        }

        @Override
        public FixtureModel fork() {
            child = new FixtureModel();
            return child;
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            response = new CompletableFuture<>();
            return response;
        }

        boolean waiting() {
            return response != null && !response.isDone();
        }

        void answer() {
            var reply = new JsonObject();
            reply.addProperty("role", "assistant");
            reply.addProperty("content", "Ready.");
            if (!waiting() || !response.complete(reply)) {
                throw new AssertionError("No fixture turn to complete");
            }
        }

        @Override
        public void close() {
            if (response != null) {
                response.cancel(false);
            }
        }
    }
}
