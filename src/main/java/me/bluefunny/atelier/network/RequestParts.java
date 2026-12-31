package me.bluefunny.atelier.network;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.netty.buffer.ByteBufUtil;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import me.bluefunny.atelier.network.AtelierPackets.Request;
import me.bluefunny.atelier.network.AtelierPackets.RequestPart;

final class RequestParts {
    static final int MAX_PACKET_BYTES = 24 * 1024;
    // Reserve the packet identifier, VarInts, and string and byte-array length prefixes.
    private static final int FRAME_BYTES = 64;

    private long sequence;
    private Assembly current;

    static int capacity(ResourceLocation dimension, String tool) {
        return MAX_PACKET_BYTES - FRAME_BYTES - dimension.getNamespace().length() - dimension.getPath().length()
                - 1 - ByteBufUtil.utf8Bytes(tool);
    }

    static List<CustomPacketPayload> split(Request request) {
        int capacity = capacity(request.dimension(), request.tool());
        if (capacity <= 0) {
            throw new IllegalArgumentException("Atelier request header too large");
        }

        byte[] bytes = request.arguments().getBytes(StandardCharsets.UTF_8);
        var parts = new ArrayList<CustomPacketPayload>((bytes.length + capacity - 1) / capacity);
        for (int offset = 0; offset < bytes.length; offset += capacity) {
            var slice = Arrays.copyOfRange(bytes, offset, Math.min(offset + capacity, bytes.length));
            parts.add(new RequestPart(request.id(), request.dimension(), request.tool(), bytes.length, offset, slice));
        }
        return parts;
    }

    void nextRequest(long id) {
        if (id > sequence) {
            sequence = id;
            discard();
        }
    }

    void discard() {
        current = null;
    }

    void expire(long now) {
        if (current != null && now - current.startedAt >= AtelierPackets.REPLY_TIMEOUT_NANOS) {
            discard();
        }
    }

    Request accept(RequestPart part, Object player, Object world, Object workWorld, ResourceLocation dimension,
            long now) {
        if (part.id() <= 0) {
            throw invalid();
        }
        expire(now);
        if (part.id() < sequence || part.id() == sequence && current == null) {
            return null;
        }

        nextRequest(part.id());
        int capacity = capacity(part.dimension(), part.tool());
        int total = part.total();
        int offset = part.offset();
        if (!dimension.equals(part.dimension()) || total <= 0 || total > AtelierPackets.transportLimit(part.tool())
                || capacity <= 0 || offset < 0 || offset >= total
                || part.bytes().length != Math.min(capacity, total - offset)
                || (current == null
                        ? offset != 0
                        : !current.matches(part, player, world, workWorld))) {
            discard();
            throw invalid();
        }

        if (current == null) {
            current = new Assembly(player, world, workWorld, part.tool(), total, now);
        }
        var assembly = current;
        assembly.chunks.add(part.bytes());
        assembly.received += part.bytes().length;
        if (assembly.received != total) {
            return null;
        }

        discard();
        try {
            var text = StandardCharsets.UTF_8.newDecoder().decode(assembly.complete()).toString();
            return new Request(part.id(), part.dimension(), part.tool(), text);
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("Invalid UTF-8 in Atelier request parts");
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid or out-of-order Atelier request parts");
    }

    private static final class Assembly {
        private final Object player;
        private final Object world;
        private final Object workWorld;
        private final String tool;
        private final int total;
        private final List<byte[]> chunks = new ArrayList<>();
        private final long startedAt;
        private int received;

        private Assembly(Object player, Object world, Object workWorld, String tool, int total, long startedAt) {
            this.player = player;
            this.world = world;
            this.workWorld = workWorld;
            this.tool = tool;
            this.total = total;
            this.startedAt = startedAt;
        }

        private boolean matches(RequestPart part, Object player, Object world, Object workWorld) {
            return this.player == player && this.world == world && this.workWorld == workWorld
                    && tool.equals(part.tool()) && total == part.total() && received == part.offset();
        }

        private ByteBuffer complete() {
            if (chunks.size() == 1) {
                return ByteBuffer.wrap(chunks.getFirst());
            }

            // Do not allocate the advertised message size before receiving the entire request.
            var complete = ByteBuffer.allocate(total);
            chunks.forEach(complete::put);
            return complete.flip();
        }
    }
}
