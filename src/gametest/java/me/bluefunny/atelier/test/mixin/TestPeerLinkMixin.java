package me.bluefunny.atelier.test.mixin;

import com.google.gson.JsonParser;

import org.spongepowered.asm.mixin.Mixin;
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
    @Unique
    private boolean atelier$didDrop;
    @Unique
    private boolean atelier$didDropTail;
    @Unique
    private boolean atelier$expireDropped;

    @Inject(method = "receive", at = @At("HEAD"), cancellable = true)
    private void atelier$dropPeerReply(AtelierPackets.Reply packet, CallbackInfo callback) {
        String label = System.getProperty("atelier.test.peerLostLabel");
        if (label == null || (atelier$didDrop && atelier$didDropTail))
            return;
        var receipt = JsonParser.parseString(packet.json()).getAsJsonObject();
        if (!receipt.has("action") || !receipt.has("phase") || !receipt.has("label")) {
            return;
        }
        String phase = receipt.get("phase").getAsString();
        String name = receipt.get("label").getAsString();
        if (!atelier$didDrop && "queued".equals(phase) && label.equals(name)) {
            atelier$didDrop = true;
        } else if (!atelier$didDropTail && "stopping".equals(phase) && PeerTest.TAIL_LABEL.equals(name)
                && receipt.get("changed").getAsInt() == 20 && receipt.get("unconfirmed").getAsInt() == 10) {
            atelier$didDropTail = true;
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
