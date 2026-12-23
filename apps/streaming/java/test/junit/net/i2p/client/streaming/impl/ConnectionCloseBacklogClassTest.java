package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which closes that leave data unacknowledged actually cut a transfer short, and why.
 *
 * <p>The bare guard "established and something unacked" is satisfied by every ordinary
 * close, because our own CLOSE packet is unacked data at the moment of the close.
 * Measured on a live router on 2026-12-23, that made up 785 of 785 backlog events in 13
 * minutes - 1 or 2 packets outstanding, 870 bytes to 4.8 Ki sent, the peer silent 0-2 ms
 * - and the throttle those events shared collapsed them into four rows, so the mid-body
 * stall the row exists to report was the least likely of the four to print.
 *
 * <p>These pin the classification that replaces the bare guard: the benign population
 * reports nothing, a path verdict or an open stall reports at one packet, and a backlog
 * past the close handshake reports as the application ending a transfer. They also pin
 * the throttle keys that keep the three classes from collapsing into each other.
 *
 * @since 0.9.72+
 */
public class ConnectionCloseBacklogClassTest {

    /** <p>The cause of the benign population measured live: a packet for a closed stream. */
    private static final String BENIGN = Connection.CAUSE_DATA_AFTER_LOCAL_CLOSE;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state.
     */
    public ConnectionCloseBacklogClassTest() {}

    /**
     * <p>The 785 events in 13 minutes: established, one or two packets outstanding, a
     * close-handshake cause and no stall open. None of them is a truncated transfer, so
     * none of them may take a row or a count.
     */
    @Test
    public void testCloseHandshakeBacklogIsNotReported() {
        for (int outstanding = 1; outstanding <= Connection.CLOSE_HANDSHAKE_PACKETS;
             outstanding++) {
            assertNull("outstanding " + outstanding,
                       Connection.closeBacklogClass(true, outstanding, BENIGN, null, false));
        }
    }

    /**
     * <p>A path verdict is a finding at a single outstanding packet. The stall that
     * killed the 151 MB fetch held one packet - sequence 10729, 66 resends - at the head
     * of the window, so a count floor alone would have missed the case entirely.
     */
    @Test
    public void testPathFailureReportsAtOnePacket() {
        assertEquals(Connection.BACKLOG_PATH,
                     Connection.closeBacklogClass(true, 1, null,
                                                  Connection.ERR_RETRANSMIT_LIMIT, false));
        assertEquals(Connection.BACKLOG_PATH,
                     Connection.closeBacklogClass(true, 1, null,
                                                  Connection.ERR_PEER_SILENT, false));
        assertEquals(Connection.BACKLOG_PATH,
                     Connection.closeBacklogClass(true, 1, Connection.CAUSE_SEND_FAILED,
                                                  null, false));
        assertEquals(Connection.BACKLOG_PATH,
                     Connection.closeBacklogClass(true, 1, Connection.CAUSE_SYN_ACK_UNANSWERED,
                                                  null, false));
    }

    /**
     * <p>An open retransmit-stall episode is the router mid-recovery on another tunnel.
     * That is a finding whatever the cause says, because the cause of the close is often
     * the application's read timeout rather than the path.
     */
    @Test
    public void testOpenStallReportsAtOnePacket() {
        assertEquals(Connection.BACKLOG_STALL,
                     Connection.closeBacklogClass(true, 1, BENIGN, null, true));
        assertEquals(Connection.BACKLOG_STALL,
                     Connection.closeBacklogClass(true, 1, null, null, true));
    }

    /**
     * <p>A backlog larger than a close handshake with no path verdict and no open stall
     * is the application giving up on a transfer the router was still carrying - the
     * case the clean-close row was written for.
     */
    @Test
    public void testBacklogPastTheHandshakeReportsAsApplication() {
        assertEquals(Connection.BACKLOG_APP,
                     Connection.closeBacklogClass(true, Connection.CLOSE_HANDSHAKE_PACKETS + 1,
                                                  BENIGN, null, false));
        assertEquals(Connection.BACKLOG_APP,
                     Connection.closeBacklogClass(true, 12, null, null, false));
    }

    /**
     * <p>A close that is both a path failure and mid-stall is filed as the path. The
     * stall flag is already a segment of the row, so the class carries the part the row
     * would otherwise not say, and the throttle key follows the actionable class.
     */
    @Test
    public void testPathOutranksStall() {
        assertEquals(Connection.BACKLOG_PATH,
                     Connection.closeBacklogClass(true, 1, null,
                                                  Connection.ERR_RETRANSMIT_LIMIT, true));
        assertEquals(Connection.BACKLOG_PATH,
                     Connection.closeBacklogClass(true, 40, Connection.CAUSE_SEND_FAILED,
                                                  null, true));
    }

    /**
     * <p>A connect that was never established had no transfer to truncate, whatever the
     * cause says. This is what keeps the SYN-phase constants out of the backlog counts:
     * 1,091 handshake give-ups in 13 minutes, none of them a truncated body.
     */
    @Test
    public void testNeverEstablishedIsNeverBacklog() {
        assertNull(Connection.closeBacklogClass(false, 40, Connection.CAUSE_SEND_FAILED,
                                                Connection.ERR_RETRANSMIT_LIMIT, true));
        assertNull(Connection.closeBacklogClass(false, 1, null,
                                                Connection.ERR_SYN_NOT_ACKNOWLEDGED, false));
        assertNull(Connection.closeBacklogClass(false, 1, null, Connection.ERR_NO_LEASESET,
                                                false));
    }

    /**
     * <p>The cause a caller names wins over the error recorded on the connection, the
     * same precedence {@link Connection#hardDisconnectCause(String, String)} prints with
     * - so the class and the words on the row cannot disagree about who ended the stream.
     */
    @Test
    public void testNamedCauseWinsOverRecordedError() {
        assertEquals(Connection.BACKLOG_PATH,
                     Connection.closeBacklogClass(true, 1, Connection.CAUSE_SEND_FAILED,
                                                  Connection.ERR_CONNECTION_TIMED_OUT, false));
        assertEquals(Connection.BACKLOG_STALL,
                     Connection.closeBacklogClass(true, 1, BENIGN,
                                                  Connection.ERR_RETRANSMIT_LIMIT, true));
    }

    /**
     * <p>The path set is closed: the connect-phase causes and the application's own
     * causes are not path failures, and a close with no recorded reason at all is not
     * one either - it is the application, and only a backlog past the handshake makes it
     * worth a row.
     */
    @Test
    public void testPathSetIsClosed() {
        assertTrue(Connection.isPathFailureCause(null, Connection.ERR_RETRANSMIT_LIMIT));
        assertTrue(Connection.isPathFailureCause(Connection.CAUSE_SEND_FAILED, null));
        assertFalse("already closed here",
                    Connection.isPathFailureCause(Connection.CAUSE_DATA_AFTER_LOCAL_CLOSE, null));
        assertFalse("connect phase",
                    Connection.isPathFailureCause(null, Connection.ERR_SYN_NOT_ACKNOWLEDGED));
        assertFalse("connect phase",
                    Connection.isPathFailureCause(null, Connection.ERR_NO_LEASESET));
        assertFalse("connect phase",
                    Connection.isPathFailureCause(null, Connection.ERR_CONNECTION_REFUSED));
        assertFalse("no reason recorded", Connection.isPathFailureCause(null, null));
        assertFalse("empty reason", Connection.isPathFailureCause("", ""));
    }

    /**
     * <p>The cause strings the close paths compare on are the strings the writers write.
     * A drifted literal silently reclassifies every close of that kind, and no gate
     * catches it - the row still prints, it just files the events under the wrong class.
     */
    @Test
    public void testCauseConstantsMatchTheWriters() {
        assertEquals("Packet send failed", Connection.CAUSE_SEND_FAILED);
        assertEquals("SYN-ACK unanswered", Connection.CAUSE_SYN_ACK_UNANSWERED);
        assertEquals("Data received after local close", Connection.CAUSE_DATA_AFTER_LOCAL_CLOSE);
    }

    /**
     * <p>The handshake bound is a count of packets, not a rate: two is our CLOSE plus at
     * most one packet still in flight behind it, and the third is already a transfer.
     */
    @Test
    public void testHandshakeBoundIsTheDocumentedCount() {
        assertEquals(2, Connection.CLOSE_HANDSHAKE_PACKETS);
    }

    /**
     * <p>Each backlog class throttles on its own key. One shared key measured 785 events
     * in 13 minutes into four rows, one of them {@code (1/356 shown)}, and all 356 were
     * the benign class - the path-failure row the throttle was meant to protect was the
     * one it collapsed.
     */
    @Test
    public void testEachBacklogClassThrottlesAlone() {
        assertEquals("connHardDisconnectBacklog-path",
                     Connection.hardDisconnectKey(Connection.BACKLOG_PATH, true));
        assertEquals("connHardDisconnectBacklog-stall",
                     Connection.hardDisconnectKey(Connection.BACKLOG_STALL, true));
        assertEquals("connHardDisconnectBacklog-app",
                     Connection.hardDisconnectKey(Connection.BACKLOG_APP, true));
    }

    /**
     * <p>A close with no truncated transfer keeps the two keys it had before, and they
     * are distinct from every backlog key - the ordinary hard disconnects are the
     * population the backlog rows must not be buried under.
     */
    @Test
    public void testNoBacklogKeepsItsOwnKeys() {
        assertEquals("connHardDisconnectReset", Connection.hardDisconnectKey(null, true));
        assertEquals("connHardDisconnect", Connection.hardDisconnectKey(null, false));
    }

    /**
     * <p>The key set is bounded and repeats. A key carrying the peer, the cause text or
     * a packet count never repeats, which turns a throttle into a no-op that still looks
     * like a throttle in the source - the failure mode the connect-row throttle fixed.
     * <p>Five keys for the whole hard-disconnect family: three backlog classes, which do
     * not vary with whether a RESET went out because the backlog row already carries the
     * cause, and the two no-backlog shapes.
     */
    @Test
    public void testKeysAreBoundedAndRepeat() {
        java.util.Set<String> keys = new java.util.HashSet<String>();
        for (String cls : new String[] {Connection.BACKLOG_PATH, Connection.BACKLOG_STALL,
                                        Connection.BACKLOG_APP, null}) {
            for (boolean reset : new boolean[] {true, false}) {
                keys.add(Connection.hardDisconnectKey(cls, reset));
                keys.add(Connection.hardDisconnectKey(cls, reset));
            }
        }
        assertEquals("five distinct keys, no per-occurrence variation", 5, keys.size());
    }

    /**
     * <p>The backlog counters read as one family: the total and the actionable path
     * subset share a prefix, so comparing them on the stats page compares one condition,
     * and the clean exit stays a separate counter so the two close paths can still be
     * added.
     */
    @Test
    public void testBacklogStatFamilyIsCoherent() {
        String total = Connection.STAT_HARD_CLOSE_BACKLOG;
        String path = Connection.STAT_HARD_CLOSE_BACKLOG_PATH;
        assertTrue(total.startsWith("stream.con."));
        assertTrue("subset shares the total's prefix",
                   path.startsWith("stream.con.hardClosedBacklog"));
        assertFalse("distinct counters", total.equals(path));
        assertFalse("the clean exit is its own counter",
                    Connection.STAT_CLEAN_CLOSE_BACKLOG.equals(total));
    }

    /**
     * <p>Only the path class takes the subset counter. The stall class is already counted
     * per episode as {@code stream.con.stallRotationUnresolved}, and the application
     * class is the total less the other two, so a counter for either would restate what
     * the two already give.
     */
    @Test
    public void testOnlyThePathClassTakesTheSubsetCounter() {
        assertTrue(Connection.BACKLOG_PATH.equals(
                   Connection.closeBacklogClass(true, 1, null,
                                                Connection.ERR_RETRANSMIT_LIMIT, false)));
        assertFalse("stall class",
                    Connection.BACKLOG_PATH.equals(
                    Connection.closeBacklogClass(true, 1, Connection.CAUSE_DATA_AFTER_LOCAL_CLOSE,
                                                 null, true)));
        assertFalse("application class",
                    Connection.BACKLOG_PATH.equals(
                    Connection.closeBacklogClass(true, 9, Connection.CAUSE_DATA_AFTER_LOCAL_CLOSE,
                                                 null, false)));
    }
}
