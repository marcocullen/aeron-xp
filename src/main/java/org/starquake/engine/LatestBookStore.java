package org.starquake.engine;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * One book per slot, written by one thread and read by another, guarded by a sequence lock: the writer never waits, and
 * a reader that overlapped a write notices and reads again. An odd version means a write is in progress.
 */
public final class LatestBookStore {
    private static final VarHandle VERSION = MethodHandles.arrayElementVarHandle(long[].class);
    // 16 longs is 128 bytes, so two busy pairs never share a cache line (or an adjacent line prefetched with it).
    private static final int STRIDE = 16;

    private final CompositeBook[] books;
    private final long[] versions;

    public LatestBookStore(int slotCount) {
        books = new CompositeBook[slotCount];
        for (int slot = 0; slot < slotCount; slot++) {
            books[slot] = new CompositeBook();
        }
        versions = new long[(slotCount + 1) * STRIDE];
    }

    // Skips the first stride, which shares a cache line with the array length that every access reads.
    private static int index(int slot) {
        return (slot + 1) * STRIDE;
    }

    /** Single writer only. */
    public void write(int slot, CompositeBook book) {
        int index = index(slot);
        long version = versions[index];
        VERSION.setOpaque(versions, index, version + 1);
        // The odd version must be visible before any of the new data is.
        VarHandle.storeStoreFence();
        books[slot].copyFrom(book);
        VERSION.setRelease(versions, index, version + 2);
    }

    /**
     * Copies a consistent book into {@code into}, spinning while the writer is part way through one.
     *
     * @return how many attempts were thrown away
     */
    public int read(int slot, CompositeBook into) {
        int index = index(slot);
        int retries = 0;
        while (true) {
            long before = (long) VERSION.getAcquire(versions, index);
            if ((before & 1) == 0) {
                into.copyFrom(books[slot]);
                // The data must be read before the version is checked again.
                VarHandle.loadLoadFence();
                if ((long) VERSION.getOpaque(versions, index) == before) {
                    return retries;
                }
            }
            retries++;
            Thread.onSpinWait();
        }
    }
}
