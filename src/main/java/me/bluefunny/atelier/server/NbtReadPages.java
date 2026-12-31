package me.bluefunny.atelier.server;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.UUID;

/** Keep only the next cursor for each active read, never the contents of a page. */
final class NbtReadPages {
    private static final int LIMIT = 64;

    record Receipt(WeakReference<Object> reader, WeakReference<Object> mask, String fingerprint,
            NbtDifferences.Cursor cursor, boolean omitted, boolean live) {
    }

    record Progress(String snapshot, boolean covered) {
    }

    private final LinkedHashMap<String, Receipt> next = new LinkedHashMap<>();

    Receipt resume(String token, int offset, Object reader, Object mask) {
        var receipt = next.get(token);
        if (receipt == null || receipt.cursor().field() != offset
                || receipt.reader().get() != reader || receipt.mask().get() != mask) {
            throw stale();
        }
        return receipt;
    }

    Progress advance(String previous, Receipt receipt, Object reader, Object mask, String fingerprint,
            NbtDifferences.Page page, boolean live, Runnable onCovered) {
        if (receipt != null && (resume(previous, receipt.cursor().field(), reader, mask) != receipt
                || !receipt.fingerprint().equals(fingerprint))) {
            throw stale();
        }
        boolean omitted = (receipt != null && receipt.omitted()) || (page != null && page.omitted() > 0);
        var cursor = page == null ? null : page.next();
        boolean covered = cursor == null && !omitted;
        if (covered && onCovered != null) {
            onCovered.run();
        }
        if (receipt != null) {
            next.remove(previous);
        }
        if (cursor == null) {
            return new Progress(null, covered);
        }
        String token = UUID.randomUUID().toString();
        next.put(token, new Receipt(new WeakReference<>(reader), new WeakReference<>(mask), fingerprint,
                cursor, omitted, live));
        if (next.size() > LIMIT) {
            next.pollFirstEntry();
        }
        return new Progress(token, false);
    }

    void revokeLive(Object reader) {
        next.values().removeIf(receipt -> receipt.live() && receipt.reader().get() == reader);
    }

    private static IllegalStateException stale() {
        return new IllegalStateException("NBT changed or read scope changed; start again at offset 0");
    }
}
