package me.bluefunny.atelier.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.config.Toml;

final class WorkspacePreferencesTest {
    @TempDir
    Path directory;

    private Path config() {
        return directory.resolve("config/atelier");
    }

    private Path legacy() {
        return directory.resolve("legacy/workspace.properties");
    }

    private void legacy(String text) throws IOException {
        Files.createDirectories(legacy().getParent());
        Files.writeString(legacy(), text);
    }

    private Workspace reopen() {
        return new Workspace(config(), legacy().getParent());
    }

    @Test
    void migratesTheGlobalChoiceAndPersistsExplicitModeAndProviderChanges() throws Exception {
        String original = """
                connection=CODEX
                connection.world-a=API
                connection.world-a.API=API:first
                connection.world-b=CLAUDE
                connection.world-b.CODEX=CODEX:last
                playerReadOnly=true
                aiWritable=false
                selectionReach=5
                agentCount=0
                tips.off=true
                tips.welcome=3
                intro=true
                SUBSCRIPTION.model=subscription-model
                API.model=obsolete
                """;
        legacy(original);
        var workspace = reopen();
        assertEquals(Mode.CODEX, workspace.selectedMode());
        assertEquals("CODEX:last", workspace.selectedProvider());
        assertEquals(Permission.READ, workspace.defaultPermission(false));
        assertEquals(0, workspace.limit(false));
        assertEquals(5, workspace.selectionReach());
        assertEquals("fallback", workspace.defaults(Mode.API, "fallback", "").model());
        assertEquals("subscription-model", workspace.defaults(Mode.SUBSCRIPTION, "", "").model());
        assertEquals(3, Toml.read(config().resolve("state/guidance.toml")).get("tips.welcome").getAsInt());
        assertTrue(Toml.read(config().resolve("interface.toml")).get("tips.off").getAsBoolean());
        assertTrue(Toml.read(config().resolve("selection.toml")).get("playerReadOnly").getAsBoolean());
        assertFalse(Files.readString(config().resolve("connection.toml")).contains("world-"));

        workspace.selectMode(Mode.SUBSCRIPTION);
        assertEquals("SUBSCRIPTION", reopen().selectedProvider());
        workspace.rememberProvider("SUBSCRIPTION:first");
        workspace.rememberProvider("SUBSCRIPTION:last");
        workspace = reopen();
        assertEquals(Mode.SUBSCRIPTION, workspace.selectedMode());
        assertEquals("SUBSCRIPTION:last", workspace.selectedProvider());
        assertEquals(original, Files.readString(legacy()));
        workspace.selectMode(Mode.CODEX);
        assertEquals("CODEX:last", reopen().selectedProvider());
        workspace.resetTips();
        assertTrue(reopen().flag("tips.off"));
        assertEquals(0, reopen().tipStep("welcome"));
    }

    @Test
    void ambiguousScopedRecordsNeverChooseAProvider() throws Exception {
        String scoped = """
                connection.world-a=CODEX
                connection.world-a.CODEX=CODEX:one
                connection.world-b=CODEX
                connection.world-b.CODEX=CODEX:two
                """;
        legacy(scoped);
        assertNull(reopen().selectedMode());
        assertNull(reopen().selectedProvider());
        Files.delete(config().resolve("connection.toml"));
        legacy(scoped + "connection.world-c=API\n");
        assertNull(reopen().selectedMode());
        Files.delete(config().resolve("connection.toml"));
        legacy("connection=CODEX\n" + scoped);
        assertEquals(Mode.CODEX, reopen().selectedMode());
        assertNull(reopen().selectedProvider());
        Files.delete(config().resolve("connection.toml"));
        legacy("connection=CODEX:last\n" + scoped);
        assertEquals("CODEX:last", reopen().selectedProvider());
    }

    @Test
    void existingModulesWinWhileMissingModulesStillMigrate() throws Exception {
        legacy("connection=CODEX\nplayerDeny=true\ntoastLimit=2\ntips.welcome=6\n");
        Files.createDirectories(config());
        var connection = config().resolve("connection.toml");
        var display = config().resolve("interface.toml");
        String editedConnection = """
                # Hand edited
                connection = 'SUBSCRIPTION'
                "provider.SUBSCRIPTION" = 'SUBSCRIPTION:local'
                """;
        String editedDisplay = "# Hand edited\ntoastLimit = 7\n";
        Files.writeString(connection, editedConnection);
        Files.writeString(display, editedDisplay);
        var workspace = reopen();
        assertEquals("SUBSCRIPTION:local", workspace.selectedProvider());
        assertEquals(7, workspace.toastLimit());
        assertEquals(Permission.DENY, workspace.defaultPermission(false));
        assertEquals(6, workspace.tipStep("welcome"));
        workspace.selectionReach(3);
        assertEquals(editedConnection, Files.readString(connection));
        assertEquals(editedDisplay, Files.readString(display));
        assertEquals(3, reopen().selectionReach());
    }

    @Test
    void corruptModulesAndConflictingLegacyRestrictionsFailClosedWithoutRewrites() throws Exception {
        String original = "playerDeny=true\nplayerDeny=false\nselectionReach=-1\naiWritable=false\n";
        legacy(original);
        Files.createDirectories(config());
        var connection = config().resolve("connection.toml");
        String connectionText = """
                connection = 'SUBSCRIPTION'
                "provider.SUBSCRIPTION" = 'API:foreign'
                agentCount = 1
                """;
        Files.writeString(connection, connectionText);
        var workspace = reopen();
        assertEquals(Mode.SUBSCRIPTION, workspace.selectedMode());
        assertNull(workspace.selectedProvider());
        assertEquals(1, workspace.limit(false));
        assertEquals(0, workspace.limit(true));
        assertEquals(Permission.DENY, workspace.defaultPermission(false));
        assertEquals(Permission.READ, workspace.defaultPermission(true));
        assertEquals(1, workspace.selectionReach());

        workspace.selectionReach(20);
        workspace.rememberProvider("SUBSCRIPTION:new");
        assertEquals(1, workspace.selectionReach());
        assertNull(workspace.selectedProvider());
        assertFalse(Files.exists(config().resolve("selection.toml")));
        assertEquals(connectionText, Files.readString(connection));
        assertEquals(original, Files.readString(legacy()));

        var selection = config().resolve("selection.toml");
        String corrupt = "playerDeny = 'true'\n[unclosed\n";
        Files.writeString(selection, corrupt);
        workspace = reopen();
        assertEquals(Permission.DENY, workspace.defaultPermission(false));
        workspace.toastLimit(5);
        assertEquals(corrupt, Files.readString(selection));
        assertEquals(5, reopen().toastLimit());
    }

    @Test
    void emptyAndPartialExistingModulesCannotRestorePermissiveDefaults() throws Exception {
        Files.createDirectories(config());
        var selection = config().resolve("selection.toml");
        var connection = config().resolve("connection.toml");
        Files.writeString(selection, "");
        Files.writeString(connection, "# A comment is not an explicit limit.\n");

        var empty = reopen();
        assertEquals(Permission.DENY, empty.defaultPermission(false));
        assertEquals(Permission.READ, empty.defaultPermission(true));
        assertEquals(1, empty.selectionReach());
        assertEquals(0, empty.limit(false));
        assertEquals(0, empty.limit(true));
        var preferences = new WorkspacePreferences(config());
        preferences.load(legacy());
        assertTrue(preferences.loadFailed());
        empty.selectionReach(8);
        empty.limit(false, 4);
        assertEquals(1, empty.selectionReach());
        assertEquals(0, empty.limit(false));
        assertThrows(UncheckedIOException.class, () -> empty.selectMode(Mode.CODEX));
        var unrelated = empty.edit();
        unrelated.set("hideRegions", true);
        assertThrows(IOException.class, () -> empty.apply(unrelated));
        var appearance = empty.edit();
        appearance.toastLimit(5);
        empty.apply(appearance);
        assertEquals(5, reopen().toastLimit());
        assertEquals("", Files.readString(selection));
        assertEquals("# A comment is not an explicit limit.\n", Files.readString(connection));

        Files.writeString(selection, """
                playerDeny = false
                aiWritable = true
                selectionReach = 4
                """);
        Files.writeString(connection, """
                connection = "CODEX"
                "provider.CODEX" = "CODEX:chosen"
                agentCount = 1
                """);
        var partial = reopen();
        assertEquals(Permission.READ, partial.defaultPermission(false));
        assertEquals(Permission.WRITE, partial.defaultPermission(true));
        assertEquals(4, partial.selectionReach());
        assertEquals(1, partial.limit(false));
        assertEquals(0, partial.limit(true));
        assertEquals("CODEX:chosen", partial.selectedProvider());
        partial.selectionReach(5);
        assertEquals(5, reopen().selectionReach());
    }

    @Test
    void explicitUiRecoveryWritesCompletePermissionAndLimitDefaults() throws Exception {
        Files.createDirectories(config());
        var selection = config().resolve("selection.toml");
        var connection = config().resolve("connection.toml");
        Files.writeString(selection, "# Recover selection explicitly.\n");
        Files.writeString(connection, "");
        var workspace = reopen();

        var draft = workspace.edit();
        draft.defaultPermission(false, Permission.WRITE);
        draft.selectionReach(8);
        draft.limit(true, 2);
        draft.limit(false, 4);
        workspace.apply(draft);

        var restarted = reopen();
        assertEquals(Permission.WRITE, restarted.defaultPermission(false));
        assertEquals(Permission.READ, restarted.defaultPermission(true));
        assertEquals(8, restarted.selectionReach());
        assertEquals(2, restarted.limit(true));
        assertEquals(4, restarted.limit(false));
        var savedSelection = Toml.read(selection);
        assertFalse(savedSelection.get("playerDeny").getAsBoolean());
        assertFalse(savedSelection.get("playerReadOnly").getAsBoolean());
        assertFalse(savedSelection.get("aiWritable").getAsBoolean());
        assertEquals("", Toml.read(connection).get("connection").getAsString());
        var preferences = new WorkspacePreferences(config());
        preferences.load(legacy());
        assertFalse(preferences.loadFailed());
    }

    @Test
    void freshInstallRetainsIntentionalDefaultsOnRestart() {
        for (int launch = 0; launch < 2; launch++) {
            var workspace = reopen();
            assertEquals(Permission.WRITE, workspace.defaultPermission(false));
            assertEquals(Permission.READ, workspace.defaultPermission(true));
            assertEquals(8, workspace.selectionReach());
            assertEquals(4, workspace.limit(false));
            assertEquals(2, workspace.limit(true));
        }
    }

    @Test
    void applyMergesUnrelatedLiveChangesAndKeepsBothModulesOnSaveConflict() throws Exception {
        var workspace = reopen();
        var draft = workspace.edit();
        draft.toastLimit(6);
        draft.selectionReach(12);
        workspace.sidebars(false, true);
        workspace.tipStep("welcome", 2);
        workspace.rememberProvider("API:current");

        var display = config().resolve("interface.toml");
        var selection = config().resolve("selection.toml");
        String previousDisplay = Files.readString(display);
        String previousSelection = Files.readString(selection);
        String edited = "# Outside the UI\nselectionReach = 3\n";
        Files.writeString(selection, edited);
        assertThrows(IOException.class, () -> workspace.apply(draft));
        assertTrue(draft.modified());
        assertEquals(3, workspace.toastLimit());
        assertEquals(previousDisplay, Files.readString(display));
        assertEquals(edited, Files.readString(selection));

        Files.writeString(selection, previousSelection);
        workspace.apply(draft);
        assertFalse(draft.modified());
        var restarted = reopen();
        assertTrue(restarted.flag("hideSessions"));
        assertTrue(restarted.flag("showAgents"));
        assertEquals(2, restarted.tipStep("welcome"));
        assertEquals("API:current", restarted.selectedProvider());
        assertEquals(6, restarted.toastLimit());
        assertEquals(12, restarted.selectionReach());
    }
}
