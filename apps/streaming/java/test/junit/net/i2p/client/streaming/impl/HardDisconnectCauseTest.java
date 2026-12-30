package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Whether the hard-disconnect line can be left without a reason (§R-03).
 * The line used to read {@code Hard disconnecting from [x] -> Removed from
 * Connection Manager} - the arrow pointed at what the router did next and never
 * said why the stream was being killed, although the give-up path had usually
 * recorded the reason on the connection a moment earlier. These cases pin that
 * the recorded reason reaches the line, that a caller naming a reason of its own
 * wins, and that the application-facing prefixes the {@code ERR_} constants carry
 * are dropped so the arrow does not say "connection failed" twice.
 */
public class HardDisconnectCauseTest {

    /**
     * <p>Runs the cause-selection cases; the helper under test is static and pure.
     */
    public HardDisconnectCauseTest() {
    }

    /**
     * <p>A give-up path that recorded nothing says so instead of leaving the arrow
     * pointing at the connection-manager clause.
     */
    @Test
    public void nothingRecordedSaysSo() {
        assertEquals("No cause recorded on the connection",
                     Connection.hardDisconnectCause(null, null));
        assertEquals("No cause recorded on the connection",
                     Connection.hardDisconnectCause("", ""));
    }

    /**
     * <p>The error recorded on the connection is the reason when the caller does not
     * name one - every retransmit, SYN and connect-timeout path records it just
     * before it disconnects.
     */
    @Test
    public void theRecordedErrorIsTheReason() {
        assertEquals("Retransmission limit reached",
                     Connection.hardDisconnectCause(null, Connection.ERR_RETRANSMIT_LIMIT));
        assertEquals("Peer silent for the full inactivity window",
                     Connection.hardDisconnectCause(null, Connection.ERR_PEER_SILENT));
        assertEquals("SYN not acknowledged",
                     Connection.hardDisconnectCause(null, Connection.ERR_SYN_NOT_ACKNOWLEDGED));
        assertEquals("Closed by remote before establishment",
                     Connection.hardDisconnectCause(null, Connection.ERR_CONNECTION_REFUSED));
        assertEquals("Timed out while connecting",
                     Connection.hardDisconnectCause(null, Connection.ERR_CONNECTION_TIMED_OUT));
    }

    /**
     * <p>The two liveness backstops are different failures and say different things.
     * A stream whose retransmit budget ran out says the path is slow; one whose peer
     * answered nothing for the whole inactivity window says the destination is not
     * answering, and a client that is told "retransmission limit" for the second one
     * retries a path that was never the problem.
     */
    @Test
    public void theTwoBackstopsNameDifferentCauses() {
        String stall = Connection.hardDisconnectCause(null, Connection.ERR_RETRANSMIT_LIMIT);
        String silent = Connection.hardDisconnectCause(null, Connection.ERR_PEER_SILENT);
        assertFalse(stall + " == " + silent, stall.equals(silent));
        assertTrue(silent, silent.contains("inactivity window"));
        assertFalse("the silence cause must not claim a budget: " + silent,
                    silent.toLowerCase().contains("retransmission"));
    }

    /**
     * <p>A caller that decided the reason - a pooled stream evicted for age, the
     * manager shutting down - names it, and that name wins over whatever error is
     * still on the connection, because the error is what the application sees and
     * may predate this decision.
     */
    @Test
    public void aNamedCauseWinsOverTheRecordedError() {
        assertEquals("Pooled stream idle too long",
                     Connection.hardDisconnectCause("Pooled stream idle too long",
                                                    Connection.ERR_RETRANSMIT_LIMIT));
        assertEquals("Connection manager shutting down",
                     Connection.hardDisconnectCause("Connection manager shutting down", null));
    }

    /**
     * <p>A reason that is not one of the mapped constants passes through unchanged -
     * the message-status paths record an {@code I2PSocketException} message, whose
     * words are already the finding.
     */
    @Test
    public void anUnlistedReasonPassesThrough() {
        assertEquals("Connection failed: Message status failure (4)",
                     Connection.hardDisconnectCause(null, "Connection failed: Message status failure (4)"));
    }

    /**
     * <p>No mapped reason repeats the word "connection" - the subject of the line
     * already says the connection is being disconnected, so a mapped reason that
     * restated it would spend the arrow on the same fact twice.
     */
    @Test
    public void noMappedReasonRestatesTheSubject() {
        String[] mapped = {
            Connection.hardDisconnectCause(null, Connection.ERR_RETRANSMIT_LIMIT),
            Connection.hardDisconnectCause(null, Connection.ERR_PEER_SILENT),
            Connection.hardDisconnectCause(null, Connection.ERR_SYN_NOT_ACKNOWLEDGED),
            Connection.hardDisconnectCause(null, Connection.ERR_CONNECTION_REFUSED),
            Connection.hardDisconnectCause(null, Connection.ERR_CONNECTION_TIMED_OUT),
        };
        for (String s : mapped) {
            assertNotNull(s);
            assertTrue(s, !s.toLowerCase().contains("connection"));
            assertTrue(s, !s.isEmpty());
        }
    }

    /**
     * <p>The inactivity timer names its reason. It was the one close path that recorded
     * nothing at all: it told the application through the two stream error paths and left
     * the connection carrying no reason, so the disconnect row fell back to saying that
     * nothing had been recorded - 262 of them in 11 minutes on a live router on
     * 2026-12-30, the largest family of hard disconnects in the window and the only one
     * that named nothing.
     */
    @Test
    public void theInactivityTimerNamesItsCause() {
        String cause = Connection.hardDisconnectCause(Connection.CAUSE_INACTIVITY_TIMEOUT,
                                                      null);
        assertEquals(Connection.CAUSE_INACTIVITY_TIMEOUT, cause);
        assertNotEquals("No cause recorded on the connection", cause);
        assertTrue(cause, cause.contains("inactivity window"));
    }

    /**
     * <p>A stream that went quiet in both directions is not a path failure. The timer
     * fires on our own silence as much as the peer's - an application that stopped
     * reading or sending is what usually ends a stream this way - so the close must not
     * be filed with the closes that say the tunnels are broken, or every idle client
     * would read as a fabric problem.
     */
    @Test
    public void anInactivityTimeoutIsNotAPathFailure() {
        assertFalse(Connection.isPathFailureCause(Connection.CAUSE_INACTIVITY_TIMEOUT, null));
        String cls = Connection.closeBacklogClass(true, 4, Connection.CAUSE_INACTIVITY_TIMEOUT,
                                                  null, false);
        assertNotEquals(Connection.BACKLOG_PATH, cls);
    }

    /**
     * <p>The cause words do not blame the peer. The timer measures activity in both
     * directions, and a row that said "the peer went quiet" would send the operator after
     * a destination that was answering fine.
     */
    @Test
    public void theInactivityCauseDoesNotBlameThePeer() {
        String cause = Connection.hardDisconnectCause(Connection.CAUSE_INACTIVITY_TIMEOUT,
                                                      null);
        assertFalse(cause, cause.toLowerCase().contains("peer"));
        assertFalse(cause, cause.toLowerCase().contains("timeout:"));
    }

    /**
     * <p>The row with the new cause still fits one line with its suppression tally -
     * 262 events share one key, so the tally is always on the row.
     */
    @Test
    public void theInactivityRowFitsOneLine() {
        String line = Connection.hardDisconnectLine("[abcdefgh]",
                                                    Connection.CAUSE_INACTIVITY_TIMEOUT,
                                                    true) + " (1/262 shown)";
        assertTrue("over 100 chars (" + line.length() + "): " + line, line.length() <= 100);
        assertTrue(line, line.startsWith("Hard disconnect from [abcdefgh] -> "));
    }

    /**
     * <p>The entry itself is the cause and the peer, and nothing else: the RESET is
     * what a hard disconnect <em>is</em>, and dropping the connection is what
     * every caller but ConnectionManager does, so neither is a finding.
     */
    @Test
    public void entryCarriesTheCauseAndNothingImplied() {
        assertEquals("Hard disconnect from [abcdefgh] -> Data received after local close",
                     Connection.hardDisconnectLine("[abcdefgh]",
                                                   "Data received after local close", true));
    }

    /** <p>The one caller that kept the connection is the exception worth a row. */
    @Test
    public void aKeptConnectionSaysSo() {
        assertTrue(Connection.hardDisconnectLine("[abcdefgh]", "Timed out while connecting", false)
                   .endsWith(" * Not removed from Connection Manager"));
    }

    /**
     * <p>The entry and its suppression tally have to fit one row - the point of
     * dropping the implied segments is that a page of these stays readable.
     */
    @Test
    public void entryAndTallyFitOneLine() {
        String line = Connection.hardDisconnectLine("[abcdefgh]",
                                                    "Data received after local close", true) +
                      " (1/1000 shown)";
        assertTrue("over 100 chars (" + line.length() + "): " + line, line.length() <= 100);
    }
}
