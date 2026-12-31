package me.bluefunny.atelier.edit;

import java.util.List;
import java.util.Map;

public final class TestReceipts {
    private TestReceipts() {
    }

    public static void confirm(BuildAction action, long revision) {
        for (var edit : action.edits()) {
            action.restoreChange(new NativeBatch.Change(edit.pos(), edit.before(),
                    new ObservedBlock(edit.target(), revision++), edit.pinned()));
        }
        action.restoreReceipt(BuildAction.Phase.STOPPED, "Stopped after writes", action.requirements(),
                action.reverseRequirements(), List.of(), Map.of());
    }
}
