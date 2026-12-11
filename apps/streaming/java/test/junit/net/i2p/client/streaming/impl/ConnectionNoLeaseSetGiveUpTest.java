package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The two pure decisions behind a No LeaseSet status: {@link
 * Connection#noLeaseSetAbandonsConnect(int, boolean, int)} - when a connect has
 * been told often enough to stop attempting it - and {@link
 * Connection#hardDisconnectCause(String, String)} reporting that reason on the
 * disconnect line.
 * <p>
 * Before the router held a client message through its LeaseSet search, every send
 * to a destination being searched was dropped with NO_LEASESET and streaming
 * treated that as a soft failure: 56% of the failed connects in one 62-minute
 * window were this status repeating, at 9.4 SYNs and 16-61s each, and all of them
 * were reported to the application as "SYN not acknowledged" - a verdict on the
 * peer, for a destination this router had no LeaseSet for.
 *
 * @since 0.9.72+
 */
public class ConnectionNoLeaseSetGiveUpTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the class carries no per-test state, only the production limit
     * the pure decision is called with.
     *
     * @since 0.9.72+
     */
    public ConnectionNoLeaseSetGiveUpTest() {}

    /** <p>The production give-up count, so the boundary cases track the real gate. */
    private static final int LIMIT = Connection.NO_LEASESET_STATUS_LIMIT;

    /**
     * <p>Reports below the limit keep the connect alive: the first report is routine
     * for a destination the netDB has not fetched yet, and the router is now
     * holding the send while it searches.
     */
    @Test
    public void keepsAttemptingBelowTheLimit() {
        for (int i = 1; i < LIMIT; i++) {
            assertFalse("report " + i, Connection.noLeaseSetAbandonsConnect(i, false, LIMIT));
        }
    }

    /**
     * <p>The limit is exact: the report that reaches it ends the connect, since the
     * router has now searched, held the send, and failed both.
     */
    @Test
    public void abandonsTheConnectAtTheLimit() {
        assertTrue(Connection.noLeaseSetAbandonsConnect(LIMIT, false, LIMIT));
        assertTrue(Connection.noLeaseSetAbandonsConnect(LIMIT + 1, false, LIMIT));
    }

    /**
     * <p>An established connection is never abandoned on this status: it is already
     * carrying acknowledged data, so the LeaseSet it was sent through works and a
     * later send that cannot be routed is not evidence that the stream is dead.
     */
    @Test
    public void leavesAnEstablishedConnectionAlone() {
        assertFalse(Connection.noLeaseSetAbandonsConnect(0, true, LIMIT));
        assertFalse(Connection.noLeaseSetAbandonsConnect(LIMIT, true, LIMIT));
        assertFalse(Connection.noLeaseSetAbandonsConnect(LIMIT * 4, true, LIMIT));
    }

    /**
     * <p>A status count of zero - the state a fresh connection carries - never
     * abandons under the production limit; a limit of zero is the degenerate
     * gate, where every report reaches it.
     */
    @Test
    public void aFreshConnectionIsNeverAbandoned() {
        assertFalse(Connection.noLeaseSetAbandonsConnect(0, false, LIMIT));
        // a limit of zero is the degenerate gate: every report, the first
        // included, reaches it
        assertTrue(Connection.noLeaseSetAbandonsConnect(0, false, 0));
    }

    /**
     * <p>The disconnect line says what actually stopped the connect. Reporting the
     * SYN timeout here blames the peer for a destination this router has no
     * LeaseSet for, which is the misdiagnosis that hid 154 of 267 failed connects
     * in the window measured above.
     */
    @Test
    public void reportsTheMissingLeaseSetAsTheCause() {
        assertEquals("No LeaseSet for the destination",
                     Connection.hardDisconnectCause(null, Connection.ERR_NO_LEASESET));
        // a caller-named reason still wins over the recorded error
        assertEquals("Peer reset",
                     Connection.hardDisconnectCause("Peer reset", Connection.ERR_NO_LEASESET));
    }
}
