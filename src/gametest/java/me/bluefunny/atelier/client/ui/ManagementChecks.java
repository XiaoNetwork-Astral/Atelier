package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.UUID;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.components.AbstractWidget;

public final class ManagementChecks {
    private ManagementChecks() {
    }
    private static List<String> layout(ClientGameTestContext ctx) {
        return ctx.computeOnClient(c -> {
            var details = (SelectionDetails) c.screen;
            var widgets = details.children().stream().filter(AbstractWidget.class::isInstance)
                    .map(AbstractWidget.class::cast).toList();
            var origin = widgets.getFirst();
            return widgets.stream().map(b -> b.getMessage().getString() + "@" + (b.getX() - origin.getX()) + "," +
                    (b.getY() - origin.getY()) + "/" + b.getWidth() + "x" + b.getHeight()).toList();
        });
    }

    public static void inspect(ClientGameTestContext ctx, UUID owner) {
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.manage"));
        ctx.waitFor(c -> c.screen instanceof SelectionScreen panel && panel.admin, 80);
        ctx.waitTicks(6);
        ctx.runOnClient(c -> {
            var panel = (SelectionScreen) c.screen;
            String key = "atelier.management.my_selections";
            var home = net.minecraft.network.chat.Component.translatable(key);
            java.util.function.BooleanSupplier visible = () -> panel.children().stream()
                    .anyMatch(w -> w instanceof Panel.Action a && a.visible && a.getMessage().equals(home));
            if (visible.getAsBoolean())
                throw new AssertionError("Redundant return action on own list");
            panel.changeOwner(new ManagementPage.Owner(owner, "BlueFunny"));
            if (!visible.getAsBoolean())
                throw new AssertionError("Missing way back from another owner's list");
            ConnectionScreenTest.press(c, key);
            if (c.screen != panel || panel.delegated() || visible.getAsBoolean())
                throw new AssertionError("Switching back failed to restore the local list");
        });
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "Bridge B"));
        ctx.waitFor(c -> c.screen instanceof SelectionDetails details && !details.delegated(), 80);
        ctx.waitTicks(8);
        var local = layout(ctx);
        ctx.takeScreenshot("atelier-selection-local");
        ctx.runOnClient(c -> ((SelectionDetails) c.screen).dismiss(false));
        ctx.waitFor(c -> c.screen instanceof SelectionScreen, 80);
        ctx.runOnClient(c -> ((SelectionScreen) c.screen).changeOwner(new ManagementPage.Owner(owner, "BlueFunny")));
        ctx.waitFor(c -> c.screen.children().stream()
                .anyMatch(b -> b instanceof net.minecraft.client.gui.components.Button bt
                        && bt.getMessage().getString().equals("Bridge B")),
                100);
        ctx.waitTicks(8);
        ctx.takeScreenshot("atelier-selection-managed");
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "Bridge B"));
        ctx.waitTicks(8);
        ctx.waitFor(c -> c.screen instanceof SelectionDetails details && details.delegated(), 80);
        ctx.takeScreenshot("atelier-selection-delegated");
        var remote = layout(ctx);
        if (!local.equals(remote))
            throw new AssertionError("Different selection controls " + local + " / " + remote);
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.rename"));
        ctx.waitTicks(6);
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "gui.done"));
        ctx.waitFor(c -> c.screen instanceof SelectionDetails d
                && d.children().stream().noneMatch(Panel.Field.class::isInstance), 80);
        if (!local.equals(layout(ctx)))
            throw new AssertionError("Saving a name changed the panel layout");
        var release = ctx.computeOnClient(c -> {
            c.options.guiScale().set(1);
            c.resizeDisplay();
            return me.bluefunny.atelier.client.ConversationTest.managedTree(
                    me.bluefunny.atelier.client.AtelierClient.session().anchors());
        });
        ctx.waitFor(c -> c.screen instanceof SelectionDetails
                && c.screen.children().stream().anyMatch(SelectionTree.class::isInstance), 140);
        ctx.runOnClient(c -> {
            var tree = (SelectionTree) c.screen.children().stream().filter(SelectionTree.class::isInstance).findFirst()
                    .orElseThrow();
            int x = tree.getX() + tree.getWidth() / 2, y = tree.getY() + tree.getHeight() / 2 + 23;
            c.screen.mouseClicked(x, y, 0);
            c.screen.mouseReleased(x, y, 0);
        });
        ctx.waitFor(c -> c.screen instanceof SelectionDetails details && details.delegated() &&
                c.screen.children().stream().anyMatch(b -> b instanceof PermissionSlider slider &&
                        slider.getMessage().getString().equals(net.minecraft.network.chat.Component
                                .translatable("atelier.permission",
                                        net.minecraft.network.chat.Component
                                                .translatable(me.bluefunny.atelier.client.Anchors.Permission.READ.key))
                                .getString())),
                100);
        ctx.waitTicks(5);
        ctx.takeScreenshot("atelier-selection-delegated-tree");
        ctx.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.rename");
            if (c.screen.children().stream().noneMatch(w -> w instanceof Panel.Field f && "外廊".equals(f.getValue())))
                throw new AssertionError("Managed diagram switched to wrong selection");
            c.setScreen(null);
            release.run();
            c.options.guiScale().set(2);
            c.resizeDisplay();
        });
    }
}
