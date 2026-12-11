package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Chunked fetching: the Range a piece asks for, and the decision to ask for the
 * next one. A large transfer over I2P fails in the middle - the measured case
 * lost a 185 MB file 30 MB in, then again at 130 MB - so a piece is asked for at
 * a time, each piece is on disk before the next is requested, and a stalled
 * attempt costs one piece rather than the remainder.
 */
public class EepGetChunkResumeTest {

    private static final long MB = 1024L * 1024L;

    /** <p>A chunk asks for an inclusive end byte, not an open-ended range. */
    @Test
    public void testAChunkRangeIsBounded() {
        assertEquals("bytes=93424950-110202165",
                     EepGet.rangeHeaderValue(93424950L, 16 * MB));
    }

    /** <p>With chunking off the request is the open-ended range it always was. */
    @Test
    public void testNoChunkingKeepsTheOpenEndedRange() {
        assertEquals("bytes=93424950-", EepGet.rangeHeaderValue(93424950L, 0));
    }

    /**
     * <p>Chunking asks for a piece even at offset 0 - the first request of a fresh
     * fetch is bounded like every other one, which is the whole point.
     */
    @Test
    public void testTheFirstChunkIsBoundedToo() {
        assertEquals("bytes=0-1023", EepGet.rangeHeaderValue(0, 1024));
    }

    /** <p>A chunk size near the ceiling cannot wrap the end below the start. */
    @Test
    public void testTheEndByteDoesNotWrap() {
        assertEquals(Long.MAX_VALUE, EepGet.chunkEnd(Long.MAX_VALUE - 3, 1024));
        assertEquals(Long.MAX_VALUE - 1, EepGet.chunkEnd(Long.MAX_VALUE - 1024, 1024));
    }

    /** <p>A piece that is not the whole file is followed by another piece. */
    @Test
    public void testAPartialPieceContinues() {
        assertTrue(EepGet.chunkContinues(16 * MB, false, 194_035_712L, 110_202_166L, true));
    }

    /** <p>The last piece ends the transfer - no empty request after it. */
    @Test
    public void testTheLastPieceStops() {
        assertFalse(EepGet.chunkContinues(16 * MB, false, 194_035_712L, 194_035_712L, true));
        assertFalse("and never past it",
                    EepGet.chunkContinues(16 * MB, false, 100L, 120L, true));
    }

    /**
     * <p>With no total from the server there is no way to know whether more is
     * coming, so chunking stops rather than looping on an unsatisfiable range.
     */
    @Test
    public void testAnUnknownTotalStopsTheChunkLoop() {
        assertFalse(EepGet.chunkContinues(16 * MB, false, -1, 1000L, true));
    }

    /** <p>A chunk that asked for data and wrote none is a stall, not a boundary. */
    @Test
    public void testAChunkThatWroteNothingIsNotABoundary() {
        assertFalse(EepGet.chunkContinues(16 * MB, false, 1000L, 100L, false));
    }

    /** <p>A failed attempt is handled by the retry path, not the chunk path. */
    @Test
    public void testAFailedAttemptIsNotAChunkBoundary() {
        assertFalse(EepGet.chunkContinues(16 * MB, true, 1000L, 100L, true));
    }

    /** <p>Chunking off leaves the one-shot fetch exactly as it was. */
    @Test
    public void testChunkingOffChangesNothing() {
        assertFalse(EepGet.chunkContinues(0, false, 1000L, 100L, true));
    }

    /** <p>Sizes may be given in bytes or with a k / m suffix. */
    @Test
    public void testChunkSizesParse() {
        assertEquals(16 * MB, EepGet.parseChunkSize("16m"));
        assertEquals(8 * MB, EepGet.parseChunkSize(" 8 M "));
        assertEquals(64 * 1024L, EepGet.parseChunkSize("64k"));
        assertEquals(4194304L, EepGet.parseChunkSize("4194304"));
    }

    /** <p>A size that is not a size is rejected, so the CLI can say so. */
    @Test
    public void testBadChunkSizesAreRejected() {
        assertEquals(-1, EepGet.parseChunkSize(null));
        assertEquals(-1, EepGet.parseChunkSize(""));
        assertEquals(-1, EepGet.parseChunkSize("abc"));
        assertEquals(-1, EepGet.parseChunkSize("0"));
        assertEquals(-1, EepGet.parseChunkSize("-5"));
        assertEquals(-1, EepGet.parseChunkSize("m"));
    }
}
