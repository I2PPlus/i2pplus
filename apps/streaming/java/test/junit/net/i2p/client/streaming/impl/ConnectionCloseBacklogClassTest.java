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
 * past the close handshake reports as the application ending a transfer.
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
}
