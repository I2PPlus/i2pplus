package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;
import net.i2p.util.StallRegistry;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>The mark a connect leaves behind when its SYN is never acknowledged, and the
 * cooldown the router honours on it.
 * <p>The router rotates a destination's outbound tunnel only while a mark is in
 * effect, and the only other writer of that mark is the retransmit-stall
 * watchdog, which needs {@link Connection#STALL_GRACE_MS} of no forward progress
 * on a connection that has something acknowledged. A connect dies on an
 * unacknowledged SYN well inside that grace period, so without the SYN-phase
 * writer every retry is handed the path that just failed.
 */
public class ConnectionEgressMarkTest {

    /**
     * <p>How long the router keeps a mark in effect
     * ({@code OutboundClientMessageOneShotJob.STALL_ROTATION_COOLDOWN_MS}). The
     * writer has to outlast the router's own patience, so the value is restated
     * here and pinned against it.
     */
    private static final long ROTATION_COOLDOWN_MS = 3 * 60 * 1000L;

    /** <p>The measured connect window: {@code Elapsed: 22s} to SYN give-up. */
    private static final long MEASURED_SYN_WINDOW_MS = 22 * 1000L;

    private static final Hash DEST = hashOf(1);

    /** <p>The local end of the connection, the other half of the registry key. */
    private static final Hash LOCAL = hashOf(9);

    /**
     * <p>JUnit fixture object; the registry is static and each case clears it, so the
     * instance carries no state.
     */
    public ConnectionEgressMarkTest() {
    }

    /**
     * <p>A distinct destination hash, built the way the other tests in this tree do
     * it - {@code Hash} has no random factory.
     *
     * @param seed written into the first byte so two calls differ
     * @return a hash of {@code Hash.HASH_LENGTH} bytes
     */
    private static Hash hashOf(int seed) {
        byte[] b = new byte[Hash.HASH_LENGTH];
        b[0] = (byte) seed;
        return new Hash(b);
    }

    /** <p>Empties the registry so a case cannot pass on a mark a previous one left. */
    @Before
    public void clearRegistry() {
        StallRegistry.clear();
    }

    /** <p>A SYN give-up leaves a mark the router will act on. */
    @Test
    public void testAGiveUpMarksTheDestination() {
        long now = 1_764_000_000_000L;
        Connection.markEgressUnusable(LOCAL, DEST, now);
        assertTrue(StallRegistry.recentlyStalled(LOCAL, DEST, now, ROTATION_COOLDOWN_MS));
        assertEquals(0, StallRegistry.stallAge(LOCAL, DEST, now, ROTATION_COOLDOWN_MS));
    }

    /**
     * <p>The mark has to outlast a connect attempt: a mark that expired before the
     * next attempt would leave that attempt on the failed path, which is the defect
     * this writer exists to remove.
     */
    @Test
    public void testTheMarkOutlastsAConnectAttempt() {
        long now = 1_764_000_000_000L;
        Connection.markEgressUnusable(LOCAL, DEST, now);
        assertTrue("still in effect a connect window later",
                   StallRegistry.recentlyStalled(LOCAL, DEST, now + MEASURED_SYN_WINDOW_MS,
                                                 ROTATION_COOLDOWN_MS));
        assertTrue("and one ms before its own lifetime ends",
                   StallRegistry.recentlyStalled(LOCAL, DEST, now + Connection.SYN_MARK_TTL_MS - 1,
                                                 ROTATION_COOLDOWN_MS));
    }

    /**
     * <p>The mark must not stand for the router's whole cooldown. One unacknowledged
     * SYN is one packet and the 16-22s spent waiting for its SYN-ACK; holding a
     * healthy established tunnel off its path for the full 3 minutes is what measured
     * as 304 marks a minute re-rotating the same destinations.
     */
    @Test
    public void testTheMarkExpiresBeforeTheRotationCooldown() {
        long now = 1_764_000_000_000L;
        Connection.markEgressUnusable(LOCAL, DEST, now);
        assertFalse("the SYN verdict has expired well inside the cooldown",
                    StallRegistry.recentlyStalled(LOCAL, DEST, now + Connection.SYN_MARK_TTL_MS,
                                                  ROTATION_COOLDOWN_MS));
        assertFalse(StallRegistry.recentlyStalled(LOCAL, DEST, now + ROTATION_COOLDOWN_MS - 1,
                                                  ROTATION_COOLDOWN_MS));
    }

    /**
     * <p>The retransmit-stall verdict keeps the long lifetime: the cooldown is a
     * ceiling on how long a mark may stand, never a floor, and a verdict backed by
     * {@link Connection#STALL_GRACE_MS} of no progress plus every retransmit pass
     * after it earns the router's full patience.
     */
    @Test
    public void testTheStallVerdictKeepsTheLongerLifetime() {
        long now = 1_764_000_000_000L;
        StallRegistry.markStalled(LOCAL, DEST, now, Connection.STALL_MARK_WINDOW_MS);
        assertTrue("still in effect one ms before the cooldown ends",
                   StallRegistry.recentlyStalled(LOCAL, DEST, now + ROTATION_COOLDOWN_MS - 1,
                                                 ROTATION_COOLDOWN_MS));
        assertFalse("and no longer in effect past it",
                    StallRegistry.recentlyStalled(LOCAL, DEST, now + ROTATION_COOLDOWN_MS,
                                                  ROTATION_COOLDOWN_MS));
    }

    /**
     * <p>A stronger verdict arriving inside the write window is suppressed, but it
     * must not inherit the shorter lifetime of the weak mark that got there first -
     * otherwise a SYN give-up would silently cut the life of a stall verdict one
     * second later.
     */
    @Test
    public void testAStrongerVerdictInsideTheWindowKeepsTheLongerLifetime() {
        long now = 1_764_000_000_000L;
        Connection.markEgressUnusable(LOCAL, DEST, now);
        assertFalse("inside the window the second mark is suppressed",
                    StallRegistry.markStalled(LOCAL, DEST, now + 1,
                                              Connection.STALL_MARK_WINDOW_MS));
        assertTrue("and the path still stands for the longer lifetime",
                   StallRegistry.recentlyStalled(LOCAL, DEST, now + ROTATION_COOLDOWN_MS - 1,
                                                 ROTATION_COOLDOWN_MS));
    }

    /**
     * <p>The lifetime has to sit between the two intervals it is chosen against:
     * longer than one measured connect window, so the retry after a give-up is not
     * handed the failed path, and shorter than the rotation cooldown, so a weak
     * verdict cannot hold a healthy tunnel aside indefinitely.
     */
    @Test
    public void testTheSynLifetimeSitsBetweenTheIntervalsItDamps() {
        assertTrue("ttl " + Connection.SYN_MARK_TTL_MS + "ms must outlast a connect window",
                   Connection.SYN_MARK_TTL_MS > MEASURED_SYN_WINDOW_MS);
        assertTrue("ttl " + Connection.SYN_MARK_TTL_MS + "ms must stay inside the cooldown",
                   Connection.SYN_MARK_TTL_MS < ROTATION_COOLDOWN_MS);
    }

    /**
     * <p>A connect torn down before its peer was known marks nothing - a null hash
     * would otherwise add a meaningless entry to a bounded registry.
     */
    @Test
    public void testAnUnknownPeerMarksNothing() {
        long now = 1_764_000_000_000L;
        Connection.markEgressUnusable(LOCAL, null, now);
        assertEquals(0, StallRegistry.size());
        assertFalse(StallRegistry.recentlyStalled(LOCAL, null, now, ROTATION_COOLDOWN_MS));
    }

    /** <p>The newest failure wins, so a retry that stalls again refreshes the mark. */
    @Test
    public void testTheNewestMarkWins() {
        long now = 1_764_000_000_000L;
        Connection.markEgressUnusable(LOCAL, DEST, now);
        Connection.markEgressUnusable(LOCAL, DEST, now + 60_000L);
        assertEquals("the age runs from the later failure", 30_000L,
                     StallRegistry.stallAge(LOCAL, DEST, now + 90_000L, ROTATION_COOLDOWN_MS));
        assertTrue("and its lifetime runs from the later failure",
                   StallRegistry.recentlyStalled(LOCAL, DEST,
                                                 now + 60_000L + Connection.SYN_MARK_TTL_MS - 1,
                                                 ROTATION_COOLDOWN_MS));
        assertFalse("and it is over once that lifetime passes",
                    StallRegistry.recentlyStalled(LOCAL, DEST,
                                                  now + 60_000L + Connection.SYN_MARK_TTL_MS,
                                                  ROTATION_COOLDOWN_MS));
    }

    /**
     * <p>Why the SYN phase needs its own writer at all: the watchdog's grace period
     * is longer than the whole connect window, so a connect can never reach the
     * point where the watchdog would have marked it.
     */
    @Test
    public void testTheStallWatchdogCannotFireDuringAConnect() {
        assertTrue("grace " + Connection.STALL_GRACE_MS + "ms exceeds the measured window",
                   Connection.STALL_GRACE_MS > MEASURED_SYN_WINDOW_MS);
    }

    /** <p>Marks are per destination, so one bad path does not set others aside. */
    @Test
    public void testAnotherDestinationIsNotMarked() {
        long now = 1_764_000_000_000L;
        Connection.markEgressUnusable(LOCAL, DEST, now);
        assertFalse(StallRegistry.recentlyStalled(LOCAL, hashOf(2), now, ROTATION_COOLDOWN_MS));
    }

    /**
     * <p>And per local destination: a give-up by one client must not set the egress
     * aside for another client sending to the same peer. Measured on a live router,
     * 304 marks a minute from one client's failed connects held every other local
     * destination rotating off healthy paths to that peer.
     */
    @Test
    public void testAnotherLocalDestinationIsNotMarked() {
        long now = 1_764_000_000_000L;
        Connection.markEgressUnusable(LOCAL, DEST, now);
        assertFalse(StallRegistry.recentlyStalled(hashOf(10), DEST, now, ROTATION_COOLDOWN_MS));
    }

    /**
     * <p>A stream the liveness backstop closes without the floor watchdog ever
     * declaring a stall still owes the router a mark: the watchdog arms on the first
     * acknowledged progress, so a stream that dies before its first ACK has published
     * nothing, and the next stream to that destination would otherwise be built on
     * the path that just killed this one.
     */
    @Test
    public void testAGiveUpMarksADestinationTheWatchdogNeverSaw() {
        assertTrue(Connection.publishStallOnGiveUp(0));
    }

    /**
     * <p>A stream that already published a stall on its first path is not marked
     * again at close: the mark exists, and re-anchoring a connection that is being
     * torn out cannot buy it another trial.
     */
    @Test
    public void testAGiveUpDoesNotRemarkAnAlreadyPublishedStall() {
        assertFalse(Connection.publishStallOnGiveUp(1_764_000_000_000L));
    }
}
