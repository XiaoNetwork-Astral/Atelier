package me.bluefunny.atelier.client.ui;

import java.util.UUID;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

public final class ManagementChecks {
    private ManagementChecks() {
    }
    public static void inspect(ClientGameTestContext ctx, UUID owner) {
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.manage"));
        ctx.waitFor(c -> c.screen instanceof SelectionScreen panel && panel.admin, 80);
        ctx.runOnClient(c -> ((SelectionScreen) c.screen).changeOwner(new ManagementPage.Owner(owner, "BlueFunny")));
        ctx.waitFor(c -> c.screen.children().stream()
                .anyMatch(b -> b instanceof net.minecraft.client.gui.components.Button bt
                        && bt.getMessage().getString().equals("Bridge B")),
                100);
        ctx.waitTicks(8);
        ctx.takeScreenshot("atelier-selection-managed");
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, "Bridge B"));
        ctx.waitTicks(8);
        ctx.takeScreenshot("atelier-selection-editor");
        ctx.runOnClient(c -> c.setScreen(null));
    }
}
