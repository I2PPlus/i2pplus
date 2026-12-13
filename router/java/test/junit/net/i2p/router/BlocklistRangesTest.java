package net.i2p.router;

import static org.junit.Assert.*;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

/**
 * <p>Tests for the published blocklist range pair. The binary search is bounded
 * only by the count it is handed - it never tests the array's length - so the
 * array and the count have to arrive as one value. These tests pin that a search
 * stays inside the entries that were published with it, and that an empty or
 * disabled list answers without touching an array.
 *
 * @since 0.9.72+
 */
public class BlocklistRangesTest {

    /** <p>No state - every test builds its own range arrays.</p> */
    public BlocklistRangesTest() {
    }

    /**
     * <p>Pack one range the way the blocklist stores it: {@code (from << 32) | to}.
     * Only 0-127 top-octets are used here, so signed and unsigned order agree and
     * the entries can be written in the order the search expects them.
     */
    private static long entry(int[] from, int[] to) {
        return pack(from) << 32 | pack(to) & 0xffffffffL;
    }

    /** <p>The four octets as an unsigned long, so the caller can shift it.</p> */
    private static long pack(int[] ip) {
        return (long) ip[0] << 24 | (long) ip[1] << 16 | (long) ip[2] << 8 | ip[3];
    }

    /** <p>An address as the signed int the search compares against.</p> */
    private static int ip(int a, int b, int c, int d) {
        return (int) pack(new int[] {a, b, c, d});
    }

    /** <p>Three filled ranges in an array with room to spare.</p> */
    private static Blocklist.Ranges threeRanges(int capacity) {
        long[] data = new long[capacity];
        data[0] = entry(new int[] {10, 0, 0, 0}, new int[] {10, 0, 0, 255});
        data[1] = entry(new int[] {11, 0, 0, 0}, new int[] {11, 0, 0, 10});
        data[2] = entry(new int[] {50, 0, 0, 0}, new int[] {50, 255, 255, 255});
        return new Blocklist.Ranges(data, 3);
    }

    /**
     * <p>An address inside a published range matches, at the first address, the
     * last address, and the gap between two ranges.
     */
    @Test
    public void testMatchesPublishedRanges() {
        Blocklist.Ranges ranges = threeRanges(8);
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 1), ranges));
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 255), ranges));
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(11, 0, 0, 10), ranges));
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(50, 255, 255, 255), ranges));
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(11, 0, 0, 11), ranges));
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(49, 255, 255, 255), ranges));
    }

    /**
     * <p>The count is the bound, not the array. Everything past it belongs to an
     * earlier reload or to spare capacity, and must not be searched: this is the
     * pairing that used to come out of two separate fields.
     */
    @Test
    public void testSearchStopsAtThePublishedSize() {
        long[] data = new long[8];
        data[0] = entry(new int[] {10, 0, 0, 0}, new int[] {10, 0, 0, 255});
        data[1] = entry(new int[] {11, 0, 0, 0}, new int[] {11, 0, 0, 10});
        data[2] = entry(new int[] {50, 0, 0, 0}, new int[] {50, 255, 255, 255});
        // two entries the published size leaves out
        data[3] = entry(new int[] {60, 0, 0, 0}, new int[] {60, 0, 0, 255});
        data[4] = entry(new int[] {99, 0, 0, 0}, new int[] {99, 0, 0, 255});
        Blocklist.Ranges ranges = new Blocklist.Ranges(data, 3);
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(60, 0, 0, 7), ranges));
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(99, 0, 0, 7), ranges));
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 7), ranges));
    }

    /**
     * <p>A count larger than the array is the half-pair that threw
     * ArrayIndexOutOfBoundsException on a transport thread. It cannot be built
     * any more, and an empty list answers false without reading the array.
     */
    @Test
    public void testEmptyListAnswersFalse() {
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 1), new Blocklist.Ranges(new long[0], 0)));
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 1), new Blocklist.Ranges(new long[512], 0)));
    }

    /**
     * <p>A list of one range is searched. A blocklist narrowed to a single country,
     * or a feed holding one address, published one entry, and the search used to
     * treat a count of one as "nothing to search" - so the whole list blocked
     * nothing while the console still showed it as loaded.
     */
    @Test
    public void testSingleRangeIsStillSearched() {
        Blocklist.Ranges one = new Blocklist.Ranges(new long[] {
            entry(new int[] {10, 0, 0, 0}, new int[] {10, 0, 0, 255})}, 1);
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 1), one));
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 255), one));
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 1, 0), one));
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(9, 255, 255, 255), one));
    }

    /**
     * <p>The smallest real search - two ranges - answers on both halves, including
     * the address above every range, which the search reaches only by stepping from
     * the first entry to the last.
     */
    @Test
    public void testTwoRangesAnswerOnBothSides() {
        long[] data = new long[4];
        data[0] = entry(new int[] {10, 0, 0, 0}, new int[] {10, 0, 0, 255});
        data[1] = entry(new int[] {50, 0, 0, 0}, new int[] {50, 0, 0, 255});
        Blocklist.Ranges ranges = new Blocklist.Ranges(data, 2);
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 9), ranges));
        assertTrue(Blocklist.isPermanentlyBlocklisted(ip(50, 0, 0, 9), ranges));
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(60, 0, 0, 9), ranges));
        assertFalse(Blocklist.isPermanentlyBlocklisted(ip(9, 0, 0, 9), ranges));
    }

    /**
     * <p>A reader swapping between two reloads of different size never sees one
     * size and the other array. The old shape made that a race; this asserts the
     * new shape holds it for the whole search.
     *
     * @throws InterruptedException if the join is interrupted while waiting for
     *                              the writer thread to stop
     */
    @Test
    public void testReaderNeverSeesAMismatchedPair() throws InterruptedException {
        final Blocklist.Ranges small = threeRanges(4);
        long[] bigData = new long[64];
        int n = 0;
        for (int i = 0; i < 32; i++) {
            bigData[n++] = entry(new int[] {i, 0, 0, 0}, new int[] {i, 0, 1, 255});
        }
        final Blocklist.Ranges big = new Blocklist.Ranges(bigData, n);
        final AtomicReference<Blocklist.Ranges> published = new AtomicReference<Blocklist.Ranges>(small);
        final AtomicBoolean done = new AtomicBoolean(false);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread writer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (!done.get()) {
                        published.set(big);
                        published.set(small);
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        });
        writer.start();
        try {
            for (int i = 0; i < 200000; i++) {
                Blocklist.Ranges ranges = published.get();
                // 31.0.1.255 is in the big list only; 10.0.0.1 is in both. Either
                // answer is fine, an out-of-bounds array access is not.
                Blocklist.isPermanentlyBlocklisted(ip(31, 0, 1, 255), ranges);
                Blocklist.isPermanentlyBlocklisted(ip(10, 0, 0, 1), ranges);
            }
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
        } finally {
            done.set(true);
            writer.join(5000);
        }
        assertNull("Search raced the publication: " + failure.get(), failure.get());
    }
}
