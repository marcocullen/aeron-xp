package org.starquake.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Timeout(60)
class LatestBookStoreTest {
    private final LatestBookStore store = new LatestBookStore(2);

    @Test
    void readsBackWhatWasWritten() {
        CompositeBook written = new CompositeBook();
        fill(written, 7);
        store.write(1, written);

        CompositeBook read = new CompositeBook();
        assertEquals(0, store.read(1, read));
        assertConsistent(read);
        assertEquals(7, read.quoteId);
        store.read(0, read);
        assertEquals(0, read.levelCount);
    }

    @Test
    void neverShowsAReaderHalfAWrite() throws InterruptedException {
        long writes = 2_000_000;
        Thread writer = new Thread(() -> {
            CompositeBook book = new CompositeBook();
            for (long n = 1; n <= writes; n++) {
                fill(book, n);
                store.write(0, book);
            }
        });
        writer.start();

        CompositeBook read = new CompositeBook();
        long last = 0;
        // Stops if the writer dies, rather than waiting for ever for its last book.
        while (last < writes && writer.isAlive()) {
            store.read(0, read);
            assertConsistent(read);
            last = read.quoteId;
        }
        writer.join();
        store.read(0, read);
        assertEquals(writes, read.quoteId);
    }

    /** Every field follows from n, so a mix of two writes is detectable. */
    private static void fill(CompositeBook book, long n) {
        book.quoteId = n;
        book.sourceTimeNanos = n;
        book.pairId = (int) n;
        book.levelCount = 1 + (int) (n % CompositeBook.MAX_LEVELS);
        for (int i = 0; i < book.levelCount; i++) {
            book.volumes[i] = n + i;
            book.bids[i] = n - i;
            book.bidLpIds[i] = (int) n + i;
            book.bidFeeds[i] = (int) n + 3 * i;
            book.askFeeds[i] = (int) n - 3 * i;
            book.asks[i] = n + 2 * i;
            book.askLpIds[i] = (int) n - i;
        }
    }

    private static void assertConsistent(CompositeBook book) {
        long n = book.quoteId;
        if (n == 0) {
            assertEquals(0, book.levelCount);
            return;
        }
        assertEquals(n, book.sourceTimeNanos);
        assertEquals((int) n, book.pairId);
        assertEquals(1 + (int) (n % CompositeBook.MAX_LEVELS), book.levelCount);
        for (int i = 0; i < book.levelCount; i++) {
            assertEquals(n + i, book.volumes[i]);
            assertEquals(n - i, book.bids[i]);
            assertEquals((int) n + i, book.bidLpIds[i]);
            assertEquals((int) n + 3 * i, book.bidFeeds[i]);
            assertEquals((int) n - 3 * i, book.askFeeds[i]);
            assertEquals(n + 2 * i, book.asks[i]);
            assertEquals((int) n - i, book.askLpIds[i]);
        }
    }
}
