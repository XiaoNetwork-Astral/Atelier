package me.bluefunny.atelier.edit;

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.UUID;

import org.slf4j.LoggerFactory;

/** Packed history shared by all players in a level. Only the server thread accesses the file. */
public final class HistoryStorage implements AutoCloseable {
    private final LinkedHashMap<Block, ByteBuffer> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final int budget;
    private long resident;
    private FileChannel file;
    private boolean closed;
    private boolean failed;

    public HistoryStorage() {
        this(8 * 1024 * 1024);
    }

    HistoryStorage(int budget) {
        this.budget = budget;
    }

    final class Block {
        private final int size;
        private long offset = -1;

        private Block(int size) {
            this.size = size;
        }

        ByteBuffer read() {
            checkOpen();
            var bytes = cache.get(this);
            if (bytes != null) {
                return bytes;
            }

            bytes = ByteBuffer.allocate(size);
            try {
                while (bytes.hasRemaining()) {
                    if (file.read(bytes, offset + bytes.position()) < 0) {
                        throw new EOFException("Incomplete history page");
                    }
                }
            } catch (IOException failure) {
                throw new UncheckedIOException("Cannot read construction history", failure);
            }

            var data = bytes.flip().asReadOnlyBuffer();
            remember(this, data);
            return data;
        }
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("History closed");
        }
    }

    private FileChannel channel() throws IOException {
        if (file == null) {
            Path path = Path.of(System.getProperty("java.io.tmpdir"), "atelier-" + UUID.randomUUID() + ".history");
            file = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                    StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
        }

        return file;
    }

    // The caller relinquishes the buffer. Never evict a page until its full write succeeds.
    Block store(ByteBuffer data) {
        checkOpen();
        var block = new Block(data.remaining());
        remember(block, data.slice().asReadOnlyBuffer());
        return block;
    }

    private void remember(Block block, ByteBuffer data) {
        cache.put(block, data);
        resident += block.size;
        while (resident > budget || cache.size() > 512) {
            var oldest = cache.firstEntry();
            var page = oldest.getKey();
            if (page.offset < 0) {
                try {
                    var out = channel();
                    long start = out.size();
                    var bytes = oldest.getValue().duplicate();

                    while (bytes.hasRemaining()) {
                        out.write(bytes, start + bytes.position());
                    }
                    page.offset = start;
                    failed = false;
                } catch (IOException | SecurityException failure) {
                    // A full disk must not discard undo data or interrupt a batch that has already written blocks.
                    if (!failed) {
                        LoggerFactory.getLogger("Atelier")
                                .warn("[Atelier] History storage unavailable. Retaining construction history in memory.");
                    }
                    failed = true;
                    return;
                }
            }

            cache.pollFirstEntry();
            resident -= page.size;
        }
    }

    long residentBytes() {
        return resident;
    }

    @Override
    public void close() {
        closed = true;
        cache.clear();
        resident = 0;
        try {
            if (file != null) {
                file.close();
            }
        } catch (IOException failure) {
            LoggerFactory.getLogger("Atelier").warn("[Atelier] Could not close temporary construction history");
        }
    }
}
