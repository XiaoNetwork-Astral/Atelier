package me.bluefunny.atelier.client;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.protocol.ApiOptions;
import me.bluefunny.atelier.protocol.ApiProfile;

public final class ConnectionScopeChecks {
    private ConnectionScopeChecks() {
    }

    public static void run(ClientGameTestContext context) {
        var root = AtelierClient.session();
        context.runOnClient(client -> {
            require(client.player != null && client.level != null && client.getSingleplayerServer() != null
                    && client.level == AtelierClient.workLevel() && root.selectionReady(),
                    "Connection scope checks require the new integrated world to be ready");
            checkWorldEntry(root);
        });
        System.out.println(
                "Global MCP choice survived a new world without restoring the previous connection or history");

        GlobalPreferenceChecks.run();
        context.runOnClient(client -> {
            try {
                var selectMode = Workspace.class.getDeclaredMethod("selectMode", Mode.class);
                selectMode.setAccessible(true);
                checkExternalSwitches(root, selectMode);
                System.out.println(
                        "Atelier D01: MCP and Claude disconnects and switches preserved stop and draft scope");
                checkDetachedApiHistory(root, selectMode);
            } catch (IOException | ReflectiveOperationException failure) {
                throw new AssertionError("Could not replay isolated connection scopes", failure);
            } finally {
                root.disconnect();
            }
        });
        System.out.println("Atelier D03: Detached API edits survived reconnect and deleted history did not return");
    }

    private static void checkWorldEntry(AtelierSession root) {
        var workspace = root.workspace();
        require(workspace.selectedMode() == Mode.MCP && Mode.MCP.name().equals(workspace.selectedProvider()),
                "The selected MCP mode did not survive joining a different world");
        require(!root.ready() && !root.connected() && !root.connecting() && root.activeMode() == null
                && root.http() == null && root.chatApi() == null && root.planProvider() == null
                && root.subscriptionLogin() == null && !root.stoppable(),
                "The new world started with an active or pending connection from the previous world");
        require(root.conversations().active() == root && root.conversations().all().isEmpty()
                && root.draft().isEmpty() && root.lines().isEmpty() && !root.design().hasDraft(),
                "The new world restored history or drafts from the previous world");
    }

    private static void checkExternalSwitches(AtelierSession root, Method selectMode)
            throws IOException, ReflectiveOperationException {
        // Open local bridges only; no external assistant is launched or attached.
        selectMode.invoke(root.workspace(), Mode.MCP);
        root.connectMcp();
        String mcpScope = root.scope;
        root.draft("MCP fixture draft");
        root.interrupt();

        // ConnectionScreen persists the new mode before disconnecting the old provider.
        selectMode.invoke(root.workspace(), Mode.CLAUDE);
        root.disconnect();
        root.connectMcp(true);
        String claudeScope = root.scope;
        require(root.activeMode() == Mode.CLAUDE && root.constructionPaused() && root.draft().isEmpty()
                && !claudeScope.equals(mcpScope), "Switching to Claude lifted the stop or kept the MCP scope");
        var mcp = detached(root, mcpScope);
        require(mcp.constructionPaused() && mcp.draft().equals("MCP fixture draft"),
                "The MCP archive lost its own stop or draft");
        require(root.conversations().remove(mcp), "Could not remove the old MCP scope before switching back");

        root.draft("Claude fixture draft");
        root.disconnect();
        selectMode.invoke(root.workspace(), Mode.MCP);
        root.disconnect();
        root.connectMcp();
        require(root.activeMode() == Mode.MCP && root.constructionPaused() && root.draft().isEmpty()
                && !root.scope.equals(claudeScope) && !root.scope.equals(mcpScope),
                "Disconnecting first lifted the stop or carried the Claude scope into MCP");
        require(detached(root, claudeScope).draft().equals("Claude fixture draft"),
                "The Claude archive lost its draft");

        selectMode.invoke(root.workspace(), Mode.CLAUDE);
        root.disconnect();
        root.connectMcp(true);
        require(root.scope.equals(claudeScope) && root.constructionPaused()
                && root.draft().equals("Claude fixture draft"),
                "Reopening Claude did not restore its own archived scope and stop");
        root.disconnect();
    }

    private static void checkDetachedApiHistory(AtelierSession root, Method selectMode)
            throws ReflectiveOperationException {
        // These unsigned profiles exercise archive attachment only. No requests are sent.
        var first = new ApiProfile(URI.create("https://first.fixture.invalid"), "",
                ApiOptions.defaults("scope-fixture", false));
        var second = new ApiProfile(URI.create("https://second.fixture.invalid"), "",
                ApiOptions.defaults("scope-fixture", false));
        selectMode.invoke(root.workspace(), Mode.API);
        root.applyApi(first);
        String firstScope = root.scope;
        root.draft("Original API draft");
        root.disconnect();
        var archived = detached(root, firstScope);
        require(!root.connected() && !archived.connected(), "The first API draft was not offline before editing");
        archived.draft("Edited while detached");

        root.applyApi(second);
        require(!root.scope.equals(firstScope) && root.draft().isEmpty()
                && detached(root, firstScope).draft().equals("Edited while detached"),
                "Connecting to a new endpoint lost the detached edit or copied it into the new scope");
        root.disconnect();
        root.applyApi(first);
        require(root.scope.equals(firstScope) && root.draft().equals("Edited while detached"),
                "Reopening the first endpoint did not restore the detached edit");

        root.disconnect();
        require(root.conversations().remove(detached(root, firstScope)), "Could not delete the offline API history");
        root.applyApi(second);
        require(root.conversations().all().stream().noneMatch(chat -> chat.scope.equals(firstScope)),
                "Connecting to the second endpoint resurrected the deleted history");
        root.disconnect();
        root.applyApi(first);
        require(!root.scope.equals(firstScope) && root.draft().isEmpty(),
                "Reopening the first endpoint restored a deleted draft");
    }

    private static AtelierSession detached(AtelierSession root, String scope) {
        return root.conversations().all().stream().filter(chat -> chat != root && chat.scope.equals(scope))
                .findFirst().orElseThrow(() -> new AssertionError("No detached conversation for scope " + scope));
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
