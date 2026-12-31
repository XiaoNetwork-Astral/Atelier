package me.bluefunny.atelier.port;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

/** Use normal packets so this covers request codecs, access checks, scratch ticking and replies. */
final class ScratchProbe {
    private static final String PARTS = """
            {"op":"write","parts":[{"block":"stone","from":[1,1,1]},
            {"block":"stone_button[face=floor]","from":[1,2,1]},
            {"block":"redstone_lamp","from":[2,1,1]},
            {"block":"piston[facing=east]","from":[3,1,3]},
            {"block":"stone","from":[4,1,3]},
            {"block":"redstone_block","from":[2,1,3]}]}
            """;

    private CompletableFuture<JsonObject> reply;
    private String lease;
    private int stage;
    private int next;
    private VisitProbe.Picker picker;

    boolean tick(int tick) {
        return tick(tick, null, null);
    }

    boolean tick(int tick, Minecraft client, String peer) {
        if (tick < next || reply != null && !reply.isDone()) {
            if (tick - next >= 360) {
                throw new AssertionError("Scratch request stalled at stage " + stage);
            }
            return false;
        }
        if (picker != null) {
            if (picker.tick(client)) {
                picker = null;
                call("{\"op\":\"release\"}");
            }
            return false;
        }

        var result = reply == null ? new JsonObject() : reply.join();
        require(!result.has("error") && !result.has("halted"), result);
        switch (stage++) {
            case 0 -> call("{\"op\":\"allocate\",\"chunks\":[1,1]}");
            case 1 -> {
                int height = Minecraft.getInstance().level.dimensionType().height();
                require(result.has("lease") && "ready".equals(result.get("state").getAsString())
                        && BlockPos.ZERO.equals(Values.point(result, "from"))
                        && new BlockPos(15, height - 1, 15).equals(Values.point(result, "to")), result);
                lease = result.get("lease").getAsString();
                call(PARTS);
            }

            case 2 -> call("{\"op\":\"run\",\"ticks\":1,\"press\":[1,2,1]}");
            case 3 -> {
                require(result.get("elapsed").getAsInt() == 1, result);
                call("{\"op\":\"read\"}");
            }

            case 4 -> {
                require(result.getAsJsonArray("blocks").toString().contains("lit=true"), result);
                call("{\"op\":\"run\",\"ticks\":26}");
            }
            case 5 -> {
                require(result.get("elapsed").getAsInt() == 27, result);
                call("{\"op\":\"read\"}");
            }

            case 6 -> {
                var blocks = result.getAsJsonArray("blocks").toString();
                require(blocks.contains("lit=false") && blocks.contains("5, 1, 3 minecraft:stone"), result);
                if (peer == null) {
                    call("{\"op\":\"release\"}");
                } else {
                    picker = new VisitProbe.Picker(client, lease, peer);
                }
            }

            case 7 -> {
                var args = JsonParser.parseString("{\"op\":\"inspect\",\"block\":\"barrel\"}").getAsJsonObject();
                args.addProperty("conversation", "port-test");
                reply = AtelierClient.session().link().call("atelier_nbt", args);
            }

            default -> {
                var fields = result.getAsJsonObject("observedFields");
                require("list<codec>".equals(fields.get("Items").getAsString())
                        && result.get("defaultDecoded").getAsBoolean()
                        && !result.get("canEdit").getAsBoolean(), result);
                return true;
            }
        }

        next = tick + (stage == 4 ? 32 : 3);
        return false;
    }

    private void call(String json) {
        var args = JsonParser.parseString(json).getAsJsonObject();
        args.addProperty("conversation", "port-test");
        if (lease != null) {
            args.addProperty("lease", lease);
        }

        reply = AtelierClient.session().link().call("atelier_scratch", args);
    }

    private void require(boolean condition, JsonObject result) {
        if (!condition) {
            throw new AssertionError("Scratch check " + stage + " failed: " + result);
        }
    }
}
