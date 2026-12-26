package me.bluefunny.atelier.test.mixin;

import java.util.Map;

import com.google.gson.JsonParser;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import me.bluefunny.atelier.client.ServerLink;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.test.PeerTest;

@Mixin(value = ServerLink.class, remap = false)
abstract class TestPeerLinkMixin {
    @Shadow
    @Final
    private Map<Long, ?> pending;

    // Lose the first submission and its recovery lookup. A same-ID retry must still work.
    @Unique
    private int atelier$draftDrops = 2;
    @Unique
    private int atelier$stopDrops = 2;
    @Unique
    private boolean atelier$dropTailDraft = true;
    @Unique
    private boolean atelier$expireDropped;

    @Inject(method = "receive", at = @At("HEAD"), cancellable = true)
    private void atelier$dropPeerReply(AtelierPackets.Reply packet, CallbackInfo callback) {
        String label = System.getProperty("atelier.test.peerLostLabel");
        if (label == null || !pending.containsKey(packet.id()) || AtelierPackets.WORKING.equals(packet.json())) {
            return;
        }

        var receipt = JsonParser.parseString(packet.json()).getAsJsonObject();
        if (!receipt.has("action") || !receipt.has("phase") || !receipt.has("label")) {
            return;
        }
        String phase = receipt.get("phase").getAsString();
        String name = receipt.get("label").getAsString();
        if (atelier$draftDrops > 0 && "preview".equals(phase) && label.equals(name)) {
            atelier$draftDrops--;
        } else if (atelier$dropTailDraft && "preview".equals(phase) && PeerTest.TAIL_LABEL.equals(name)) {
            // A single lost reply should be recovered transparently by receipt_lookup.
            atelier$dropTailDraft = false;
        } else if (atelier$stopDrops > 0 && "stopping".equals(phase) && PeerTest.TAIL_LABEL.equals(name)
                && receipt.get("changed").getAsInt() == 20 && receipt.get("unconfirmed").getAsInt() == 10) {
            atelier$stopDrops--;
        } else {
            return;
        }

        atelier$expireDropped = true;
        callback.cancel();
    }

    @ModifyConstant(method = "tick", constant = @Constant(longValue = 60_000_000_000L))
    private long atelier$peerTimeout(long nanos) {
        // The test has one request in flight on this client. Let the normal timeout handle the dropped reply.
        return atelier$expireDropped ? 0L : nanos;
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void atelier$restoreTimeout(CallbackInfo callback) {
        atelier$expireDropped = false;
    }
}
