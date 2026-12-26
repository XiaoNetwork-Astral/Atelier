package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;

final class HistoryStorageTest {
    @Test
    void coldPagesKeepTheirOffsetsAcrossEvictionsAndCloseWithTheLevel() {
        var store = new HistoryStorage(96);
        var pages = new ArrayList<HistoryStorage.Block>();
        try (store) {
            for (int i = 0; i < 800; i++) {
                pages.add(store.store(ByteBuffer.allocate(16).putLong(i).putLong(~i).flip()));
                assertTrue(store.residentBytes() <= 96);
            }

            for (int pass = 0; pass < 3; pass++) {
                for (int i = 799; i >= 0; i--) {
                    var bytes = pages.get(i).read();
                    assertEquals(i, bytes.getLong(0));
                    assertEquals(~i, bytes.getLong(8));
                    assertTrue(store.residentBytes() <= 96);
                }
            }
        }

        assertEquals(0, store.residentBytes());
        assertThrows(IllegalStateException.class, pages.getFirst()::read);
    }

    @Test
    void oversizedBlockCanBeReadEvenWhenItCannotStayResident() {
        try (var store = new HistoryStorage(1)) {
            var page = store.store(ByteBuffer.allocate(1024).putLong(0, 41L));
            assertEquals(0, store.residentBytes());
            assertEquals(41L, page.read().getLong(0));
            assertEquals(0, store.residentBytes());
        }
    }
}
