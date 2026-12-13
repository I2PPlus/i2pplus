package org.klomp.snark;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Tests for <code>PeerConnectionIn.maxMessageSize()</code>, the cap on an inbound
 * message body. The cap must be measured from the live pipeline settings:
 * <code>PeerState.PARTSIZE</code> is a runtime value read from
 * <code>i2psnark.pipeline.partsize</code>, and a bound left at the 16 KiB
 * class-load default disconnects every peer that correctly answers a request
 * for a larger part - a request we sent, so a behaving peer pays for it.
 *
 * @since 0.9.72+
 */
public class MaxMessageSizeDecisionTest {

    /**
     * <p>The pipeline bounds, chunk size and per-request cap as they were before a
     * case moved them, in the order {@link PeerState#setPipelineParams} takes them.
     * <p>All four are saved, not just the two sizes this class asserts on:
     * {@code setPipelineParams()} writes the pipeline bounds too, and a case that
     * passes a small {@code min} left {@code MIN_PIPELINE} at 1 for the rest of the
     * JVM. {@code PeerState.requestSize()} divides the in-flight budget by that
     * minimum, so every later case in {@code RequestSizeTest} asked for a block
     * five times the size it was pinning - three failures that only appeared in a
     * full run and passed when the class ran alone.
     */
    private int[] _saved;

    /**
     * <p>A fixture group for the inbound message-size cap; it holds no state of its
     * own beyond the saved pipeline settings.
     */
    public MaxMessageSizeDecisionTest() {}

    /**
     * <p>Snapshot the static pipeline settings so a test that raises the part size
     * cannot leak into the rest of the suite.
     */
    @Before
    public void setUp() {
        _saved = new int[] {PeerState.MIN_PIPELINE, PeerState.MAX_PIPELINE, PeerState.PARTSIZE,
                            PeerState.MAX_PARTSIZE};
    }

    /**
     * <p>Restore the static pipeline settings snapshotted by {@link #setUp()}, in
     * the same order they were read.
     */
    @After
    public void tearDown() {
        PeerState.setPipelineParams(_saved[0], _saved[1], _saved[2], _saved[3]);
    }

    /**
     * <p>At the shipped defaults the bound is the magnet term, unchanged from the
     * value frozen at class load before the fix: 16 KiB chunk + 100 for the
     * extension message dictionary, which beats 16 KiB part + 9.
     */
    @Test
    public void testDefaultIsTheMagnetTerm() {
        PeerState.setPipelineParams(
                PeerState.MIN_PIPELINE, PeerState.MAX_PIPELINE, 16 * 1024, 128 * 1024);
        assertEquals(MagnetState.CHUNK_SIZE + 100, PeerConnectionIn.maxMessageSize());
    }

    /**
     * <p>The bound tracks the live part size, not the value present at class load:
     * a 128 KiB part yields a 128 KiB + 9 bound, a 1 MiB part yields 1 MiB + 9.
     */
    @Test
    public void testTracksLivePartsize() {
        PeerState.PARTSIZE = 128 * 1024;
        assertEquals(128 * 1024 + 9, PeerConnectionIn.maxMessageSize());
        PeerState.PARTSIZE = 1024 * 1024;
        assertEquals(1024 * 1024 + 9, PeerConnectionIn.maxMessageSize());
    }

    /**
     * <p>The whole point of the fix: a peer's piece message is exactly the block we
     * asked for, at most {@link PeerState#PARTSIZE} plus the 9-byte header, so it
     * must always fit under the bound at every part size the config allows.
     */
    @Test
    public void testAlwaysCoversOurOwnRequests() {
        for (int partsize : new int[] {1024, 4096, 16 * 1024, 32 * 1024, 64 * 1024, 128 * 1024,
                                        256 * 1024, 512 * 1024, 1024 * 1024}) {
            PeerState.PARTSIZE = partsize;
            int reply = partsize + 9;
            assertTrue("part size " + partsize + " reply " + reply + " over bound "
                       + PeerConnectionIn.maxMessageSize(),
                       reply <= PeerConnectionIn.maxMessageSize());
        }
    }

    /**
     * <p>The smallest part size the setter allows (1 KiB) still accepts a magnet
     * chunk, so raising the part size can never lower the bound below the
     * extension message the magnet state downloads.
     */
    @Test
    public void testNeverBelowTheMagnetChunk() {
        PeerState.PARTSIZE = 1024;
        assertEquals(MagnetState.CHUNK_SIZE + 100, PeerConnectionIn.maxMessageSize());
        for (int partsize : new int[] {1024, 2048, 8192, 16 * 1024, 1024 * 1024}) {
            PeerState.PARTSIZE = partsize;
            assertTrue(PeerConnectionIn.maxMessageSize() >= MagnetState.CHUNK_SIZE + 100);
        }
    }

    /**
     * <p>The bound follows the part size, not the larger per-request cap used to
     * validate requests peers send to us: we only ever ask for PARTSIZE, so a
     * larger MAX_PARTSIZE must not widen what we accept inbound.
     */
    @Test
    public void testFollowsPartsizeNotMaxPartsize() {
        PeerState.setPipelineParams(1, 12, 64 * 1024, 1024 * 1024);
        assertEquals(64 * 1024, PeerState.PARTSIZE);
        assertEquals(1024 * 1024, PeerState.MAX_PARTSIZE);
        assertEquals(64 * 1024 + 9, PeerConnectionIn.maxMessageSize());
    }

    /**
     * <p>The restore covers the pipeline bounds as well as the two sizes this class
     * asserts on, because <code>setPipelineParams()</code> writes all four. A case
     * that passed a minimum of 1 left <code>MIN_PIPELINE</code> at 1 for the rest of
     * the JVM: <code>PeerState.requestSize()</code> divides the in-flight budget by
     * that minimum, so three cases in <code>RequestSizeTest</code> were handed a
     * block five times the size they pin. Those failures appeared only in a full
     * suite run and passed when either class ran on its own.
     */
    @Test
    public void allFourParamsComeBack() {
        PeerState.setPipelineParams(1, 12, 64 * 1024, 1024 * 1024);
        assertEquals(1, PeerState.MIN_PIPELINE);
        assertEquals(12, PeerState.MAX_PIPELINE);
        tearDown();
        assertEquals(_saved[0], PeerState.MIN_PIPELINE);
        assertEquals(_saved[1], PeerState.MAX_PIPELINE);
        assertEquals(_saved[2], PeerState.PARTSIZE);
        assertEquals(_saved[3], PeerState.MAX_PARTSIZE);
    }

    /**
     * <p>The boundary is exact, not padded: the bound is the largest piece message
     * we can have asked for, so raising the part size widens the guard by exactly
     * the part size and keeps it tight against a flood.
     */
    @Test
    public void testBoundaryIsExact() {
        PeerState.PARTSIZE = 256 * 1024;
        assertEquals(256 * 1024 + 9, PeerConnectionIn.maxMessageSize());
        PeerState.PARTSIZE = 256 * 1024 + 1;
        assertEquals(256 * 1024 + 10, PeerConnectionIn.maxMessageSize());
    }
}
