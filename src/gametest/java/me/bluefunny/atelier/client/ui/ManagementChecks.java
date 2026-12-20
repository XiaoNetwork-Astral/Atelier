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
        ctx.runOnClient(c -> c.setScreen(null));
    }
}
