package me.bluefunny.atelier.server;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

public final class EntityScenarios {
    private EntityScenarios() {
    }

    public static Runnable begin(ServerPlayer player, BlockPos base) {
        var level = player.level();
        EntityTransactionChecks.run(level, base);
        DisplayEditsChecks.run(level, base);
        EntityPlannerChecks.run(level, base);
        EntityLedgerChecks.run(level, base);
        EntityWorkChecks.run(player, base);
        var verify = EntityTransactionChecks.beginTickCheck(level, base);
        long start = level.getGameTime();
        return () -> {
            if (start >= level.getGameTime()) {
                throw new AssertionError("The entity harness did not advance the world");
            }
            verify.run();
            System.out.println(
                    "Atelier entities: ordinary, displays, groups, permission changes, conflicts and undo passed");
        };
    }
}
