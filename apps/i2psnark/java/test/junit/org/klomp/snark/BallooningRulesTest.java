package org.klomp.snark;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the pre-allocation ballooning rules: {@link Storage#balloonBlockSize(long)},
 * {@link Storage#balloonBlockCount(long)} and {@link Storage#tracksAllocation(long)}.
 *
 * <p>A ballooning pass used to hold the per-file monitor for the whole file, so
 * every serving read and every other piece write against that file's single
 * RandomAccessFile waited for the entire pass - minutes for a multi-gigabyte
 * file. The pass now takes the monitor once per block, which makes the block
 * math load-bearing: the blocks have to cover the file exactly, with no byte
 * written twice and none missed, and the count is how many times other threads
 * get to run.
 *
 * @since 0.9.72+
 */
public class BallooningRulesTest {

    /** <p>Runs the cases; every rule under test is a static function. */
    public BallooningRulesTest() {}

    /**
     * <p>The block is 32 KB, or the file itself when the file is smaller, and an
     * empty file gets no block at all.
     */
    @Test
    public void blockSizeIsCappedAt32K() {
        assertEquals(0, Storage.balloonBlockSize(0));
        assertEquals(1, Storage.balloonBlockSize(1));
        assertEquals(1024, Storage.balloonBlockSize(1024));
        assertEquals(32 * 1024, Storage.balloonBlockSize(32 * 1024));
        assertEquals(32 * 1024, Storage.balloonBlockSize(32 * 1024 + 1));
        assertEquals(32 * 1024, Storage.balloonBlockSize(2L * 1024 * 1024 * 1024));
    }

    /**
     * <p>A file that fits in one block is one block; anything else rounds up, so
     * the last block is the short remainder rather than a missing tail.
     */
    @Test
    public void blockCountCoversTheFileExactly() {
        assertEquals(0, Storage.balloonBlockCount(0));
        assertEquals(1, Storage.balloonBlockCount(1));
        assertEquals(1, Storage.balloonBlockCount(32 * 1024));
        assertEquals(2, Storage.balloonBlockCount(32 * 1024 + 1));
        assertEquals(2, Storage.balloonBlockCount(64 * 1024));
        assertEquals(32, Storage.balloonBlockCount(1024 * 1024));
    }

    /**
     * <p>Summing the blocks the pass writes - each one the smaller of the block
     * size and what is left - must equal the file's length for every length, or
     * a byte is written twice or never.
     */
    @Test
    public void blocksSumToTheFileLength() {
        long[] lengths = {0, 1, 7, 32 * 1024 - 1, 32 * 1024, 32 * 1024 + 1,
                          1024 * 1024, 20 * 1024 * 1024, 20 * 1024 * 1024 + 1,
                          1L * 1024 * 1024 * 1024, 2L * 1024 * 1024 * 1024};
        for (long length : lengths) {
            int size = Storage.balloonBlockSize(length);
            long written = 0;
            for (int blocks = Storage.balloonBlockCount(length); blocks > 0; blocks--) {
                written += Math.min(length - written, size);
            }
            assertEquals("blocks must cover " + length + " bytes exactly", length, written);
        }
    }

    /**
     * <p>A 2 GB preallocation is 65,536 monitor acquisitions, not one - the point
     * of the block split. Pinned so a future "simplification" back to a single
     * lock across the pass shows up here.
     */
    @Test
    public void aTwoGigabytePassTakesTheMonitorOncePerBlock() {
        assertEquals(65536, Storage.balloonBlockCount(2L * 1024 * 1024 * 1024));
    }

    /**
     * <p>Only a pass long enough to be noticed is published as an in-flight
     * allocation; the 20 MB boundary is exclusive, so a 20 MB file is not
     * counted and one byte more is.
     */
    @Test
    public void onlyLongPassesAreReportedAsAllocating() {
        assertFalse(Storage.tracksAllocation(0));
        assertFalse(Storage.tracksAllocation(20 * 1024 * 1024));
        assertTrue(Storage.tracksAllocation(20 * 1024 * 1024 + 1));
        assertTrue(Storage.tracksAllocation(2L * 1024 * 1024 * 1024));
    }
}
