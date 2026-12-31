package me.bluefunny.atelier.server;

import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

public final class EntityScenarios {
    private static final class Denial {
        final ServerPlayer player;
        final AxiomPermission permission;
        boolean checked;

        Denial(ServerPlayer player, AxiomPermission permission) {
            this.player = player;
            this.permission = permission;
        }
    }

    private static final ThreadLocal<Denial> DENIAL = new ThreadLocal<>();

    private EntityScenarios() {
    }

    public static boolean nativeDenied(ServerPlayer player, AxiomPermission permission) {
        var denial = DENIAL.get();
        if (denial == null || denial.player != player || denial.permission != permission) {
            return false;
        }
        denial.checked = true;
        return true;
    }

    static void whileNativeDenied(ServerPlayer player, AxiomPermission permission, Runnable check) {
        var denial = new Denial(player, permission);
        DENIAL.set(denial);
        try {
            check.run();
            if (!denial.checked) {
                throw new AssertionError("Native authorization did not check " + permission.name());
            }
        } finally {
            DENIAL.remove();
        }
    }

    public static Runnable begin(ServerPlayer player, BlockPos base) {
        var level = player.serverLevel();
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
