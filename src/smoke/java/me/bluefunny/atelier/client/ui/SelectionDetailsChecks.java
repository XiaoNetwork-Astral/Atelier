package me.bluefunny.atelier.client.ui;

import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.contents.TranslatableContents;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;

/** Client-thread checks against selections produced by a real worksite scenario. */
public final class SelectionDetailsChecks {
    private SelectionDetailsChecks() {
    }

    public static void empty(Anchors anchors, int region) {
        var details = SelectionDetails.openLocal(null, anchors, region, null);
        try {
            require(labeled(details, "atelier.differences.review") == null,
                    "The details offered a difference browser with no report");
        } finally {
            details.dismiss(false);
        }
    }

    public static void displacedThenDenied(Anchors anchors, int region, List<BlockPos> expected) {
        var a = anchors.find(region);
        var details = SelectionDetails.openLocal(null, anchors, region, null);
        try {
            require(!expected.isEmpty() && anchors.permission(a) == Anchors.Permission.READ,
                    "Expected a read-only selection with located differences");
            var link = AtelierClient.session().link();
            require(link.idle(), "Finish unrelated requests before testing visits");
            press(labeled(details, "atelier.differences.review"));
            for (int i = 0; i < expected.size(); i++) {
                require(coordinate(details, expected.get(i)) != null, "Missing coordinate " + expected.get(i));
                if (i + 1 < expected.size()) {
                    press(labeled(details, "atelier.next"));
                }
            }
            require(!labeled(details, "atelier.next").active, "Unexpected extra coordinate");
            if (expected.size() > 1) {
                press(labeled(details, "atelier.previous"));
                require(coordinate(details, expected.get(expected.size() - 2)) != null,
                        "Previous did not return to the preceding coordinate");
            }
            var visit = labeled(details, "atelier.visit");
            require(visit != null && visit.active && link.idle(), "Browsing should not send a visit request");
            anchors.permission(a, Anchors.Permission.DENY);
            require(anchors.permission(a) == Anchors.Permission.DENY && link.idle(), "Did not withdraw fixture access");
            // Fire the already displayed action before allowing the screen a normal refresh.
            activate(visit);
            require(link.idle(), "A stale difference action made a server visit request");
            details.update();
            for (var pos : expected) {
                require(coordinate(details, pos) == null, "Denied coordinate remains visible: " + pos);
            }
            require(!labeled(details, "atelier.visit").active, "Denied differences still allow visiting");
            press(labeled(details, "gui.back"));
            require(labeled(details, "atelier.differences.review") == null, "Denied selection can still be browsed");
        } finally {
            details.dismiss(false);
        }
    }

    public static void lockedToggles(Anchors anchors, int region) {
        var a = anchors.find(region);
        require(anchors.locked(a) && !anchors.dragging(a), "Expected a locked, stationary selection");
        var details = SelectionDetails.openLocal(null, anchors, region, null);
        try {
            boolean persisted = anchors.persistent(a);
            boolean shown = anchors.shown(a);
            var before = anchors.permission(a);
            press(labeled(details, persisted ? "atelier.region.persistent" : "atelier.region.temporary"));
            require(anchors.persistent(a) != persisted && anchors.locked(a), "Persistence changed the work lock");
            press(labeled(details, shown ? "atelier.region.shown" : "atelier.region.hidden"));
            require(anchors.shown(a) != shown && anchors.permission(a) == before && anchors.locked(a),
                    "Local visibility did not toggle independently of access and the work lock");
            require(!labeled(details, "atelier.rename").active && !labeled(details, "atelier.locked").active,
                    "Lock no longer protects rename or removal");
            press(labeled(details, persisted ? "atelier.region.temporary" : "atelier.region.persistent"));
            press(labeled(details, shown ? "atelier.region.hidden" : "atelier.region.shown"));
        } finally {
            details.dismiss(false);
        }
    }

    private static Button labeled(SelectionDetails details, String key) {
        return details.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.visible && b.getMessage().getContents() instanceof TranslatableContents label
                        && label.getKey().equals(key))
                .findFirst().orElse(null);
    }

    private static Button coordinate(SelectionDetails details, BlockPos pos) {
        var label = RegionCoordinates.point(pos);
        return details.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.visible && b.getMessage().equals(label)).findFirst().orElse(null);
    }

    private static void press(Button control) {
        require(control != null && control.active, "Expected an enabled details control");
        activate(control);
    }

    private static void activate(Button control) {
        control.onPress(new KeyEvent(InputConstants.KEY_RETURN, InputConstants.KEY_RETURN, 0));
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
