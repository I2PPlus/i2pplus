package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which state left a connection unmatched by every streaming scheduler, and whether that
 * state is a gap or a race.
 *
 * <p>The row for a miss asserts that every task the connection queues is dropped, and both
 * states write the same row. One of them is a stream that stopped working; the other is a
 * connection that finished its teardown and has not been removed yet, so the tasks being
 * dropped are the last packets of a stream nobody is using. Measured live, both misses in a
 * 71-minute window were the second kind - each one sat beside a handshake failure or a
 * "data received after we closed the connection" row - and both read as the first.
 *
 * <p>The teardown window is the one every teardown scheduler uses, so the decisions here are
 * taken against the same stamp and the same timeout, not against a copy of them.
 *
 * @since 0.9.72+
 */
public class SchedulerChooserMissDecisionTest {

    /** <p>The teardown window the schedulers use, from the router's own default. */
    private static final int TIMEOUT = 2 * 60 * 1000;

    /** <p>The profile no scheduler covers, as an interactive client tunnel sets it. */
    private static final int INTERACTIVE = ConnectionOptions.PROFILE_INTERACTIVE;

    /** <p>The profile the connected scheduler owns. */
    private static final int BULK = ConnectionOptions.PROFILE_BULK;

    /** <p>A clock reading, in ms, well past the epoch so durations read at a glance. */
    private static final long NOW = 1_769_000_000_000L;

    /**
     * <p>Runs the decisions; they are static and pure, so the instance holds no state.
     */
    public SchedulerChooserMissDecisionTest() {
    }

    /**
     * <p>An established connection - one the peer has acknowledged - with a profile no
     * scheduler accepts is the gap worth a warning: it stops retransmitting.
     */
    @Test
    public void anEstablishedConnectionWithAnUncoveredProfileIsAGap() {
        assertTrue(SchedulerChooser.missIsUncoveredProfile(0, INTERACTIVE));
        assertTrue(SchedulerChooser.missIsUncoveredProfile(17, INTERACTIVE));
    }

    /**
     * <p>A bulk connection is covered by the connected scheduler, and a connection the peer
     * has never acknowledged is not established yet - neither is this gap.
     */
    @Test
    public void aBulkOrUnacknowledgedConnectionIsNotThisGap() {
        assertFalse(SchedulerChooser.missIsUncoveredProfile(0, BULK));
        assertFalse(SchedulerChooser.missIsUncoveredProfile(17, BULK));
        assertFalse(SchedulerChooser.missIsUncoveredProfile(-1, INTERACTIVE));
    }

    /**
     * <p>A teardown is stamped in up to four places depending on how it started, and the one
     * that decides the schedulers is the latest of them.
     */
    @Test
    public void theAnchorIsTheLatestTeardownStamp() {
        assertEquals(NOW - 1000, SchedulerChooser.teardownAnchor(NOW - 9_000, NOW - 5_000,
                                                                 NOW - 7_000, NOW - 1_000));
        assertEquals(NOW - 500, SchedulerChooser.teardownAnchor(0, 0, 0, NOW - 500));
        assertEquals("a connection with no teardown at all", 0,
                     SchedulerChooser.teardownAnchor(0, 0, 0, 0));
    }

    /**
     * <p>Past the window every teardown scheduler covers, the connection is finished and the
     * dropped tasks are the tail of a closed stream - a race, not a finding. The boundary
     * itself is past: the schedulers stop owning the connection at
     * {@code now - stamp >= timeout}.
     */
    @Test
    public void aConnectionPastTheTeardownWindowIsARace() {
        assertTrue(SchedulerChooser.missIsPastTeardownWindow(NOW, NOW - TIMEOUT, TIMEOUT));
        assertTrue(SchedulerChooser.missIsPastTeardownWindow(NOW,
                                                             NOW - TIMEOUT - 60_000,
                                                             TIMEOUT));
        assertFalse(SchedulerChooser.missIsPastTeardownWindow(NOW, NOW - TIMEOUT + 1, TIMEOUT));
    }

    /**
     * <p>A connection with no teardown stamp is not finished, however long it has been
     * around: a half-open handshake whose tasks are dropped is still a finding.
     */
    @Test
    public void aConnectionWithNoTeardownStampIsNotARace() {
        assertFalse(SchedulerChooser.missIsPastTeardownWindow(NOW, 0, TIMEOUT));
    }

    /**
     * <p>The live shape: a connection we closed more than the teardown window ago, still
     * receiving packets, bulk profile. It is a race, not the profile gap, and the row it
     * writes belongs at DEBUG.
     */
    @Test
    public void theLiveMissIsARaceNotAGap() {
        long closeSentOn = NOW - 5 * 60 * 1000L;
        long anchor = SchedulerChooser.teardownAnchor(closeSentOn, 0, 0, 0);
        assertTrue(SchedulerChooser.missIsPastTeardownWindow(NOW, anchor, TIMEOUT));
        assertFalse(SchedulerChooser.missIsUncoveredProfile(4, BULK));
    }
}
