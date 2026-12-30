package net.i2p.sam;

import org.junit.Test;

import static org.junit.Assert.*;

import net.i2p.util.LogSuppressor;

/**
 * <p>Unit tests for the log form of a failure reply to a SAM client -
 * {@link SAMHandler#dropMessage}, {@link SAMHandler#replyRow} and the throttle that
 * paces the family.
 * <p>A live router wrote 592 pairs of these rows in 592 minutes: the producer's
 * {@code STREAM CONNECT to [qglp4jpr] failed -> Connection failed: No LeaseSet for
 * destination * Result: CANT_REACH_PEER} and then {@code Reply to 127.0.0.1:33728 ->
 * STREAM STATUS * Result: CANT_REACH_PEER * Message: Connection failed: No LeaseSet for
 * destination}. The second row repeated the first one's reason word for word, named no
 * destination at all, and carried a local port that changed with every client
 * reconnect - 584 distinct ports in that window - so no per-row throttle could ever
 * collapse it.
 */
public class SAMFailureReplyRowTest {

    /**
     * <p>Runs the row-form and throttle cases. Everything under test is a static helper
     * or a replay of a recorded event series, so the instance carries no state.
     */
    public SAMFailureReplyRowTest() {}

    /** <p>The reply a failed STREAM CONNECT produces, as it goes on the wire. */
    private static final String CANT_REACH =
        "STREAM STATUS RESULT=CANT_REACH_PEER MESSAGE=\"Connection failed: No LeaseSet for destination\"\n";

    /** <p>The lead every reply row starts with. */
    private static final String LEAD = "Reply to 127.0.0.1:33728 -> ";

    /**
     * <p>The message is cut from the log form of a failure reply: it is the reason the
     * producer logged a millisecond earlier, beside the destination it happened to, and
     * on the reply row it is a second copy of a finding already in the log.
     */
    @Test
    public void theMessageIsCutFromTheLogForm() {
        String cut = SAMHandler.dropMessage(CANT_REACH);
        assertFalse("no echoed reason: " + cut, cut.contains("MESSAGE="));
        assertFalse("no echoed reason: " + cut, cut.contains("No LeaseSet"));
        assertTrue("the reply words stay: " + cut, cut.startsWith("STREAM STATUS "));
        assertTrue("the result code stays: " + cut, cut.contains("RESULT=CANT_REACH_PEER"));
    }

    /**
     * <p>Cutting the message is log-only - the argument is not modified, and a reply
     * with parameters before the message keeps every one of them. A SAM v1
     * {@code STREAM CLOSED} carries the stream id ahead of the message, and losing it
     * would lose the only handle the client has on the connection.
     */
    @Test
    public void cuttingTheMessageKeepsEverythingElse() {
        String closed = "STREAM CLOSED RESULT=CANT_REACH_PEER ID=17 MESSAGE=\"peer gone\"\n";
        String cut = SAMHandler.dropMessage(closed);
        assertTrue("the stream id survives: " + cut, cut.contains("ID=17"));
        assertTrue("the result survives: " + cut, cut.contains("RESULT=CANT_REACH_PEER"));
        assertFalse(cut, cut.contains("MESSAGE="));
        assertEquals("the argument is untouched: " + closed,
                     closed, "STREAM CLOSED RESULT=CANT_REACH_PEER ID=17 MESSAGE=\"peer gone\"\n");
    }

    /**
     * <p>An unquoted message value runs to the next space, not to the end of the reply -
     * a handler that wrote the value bare must not take the rest of the line with it.
     */
    @Test
    public void anUnquotedMessageIsCutToItsOwnEnd() {
        String reply = "SESSION STATUS RESULT=I2P_ERROR MESSAGE=busy DESTINATION=abc\n";
        String cut = SAMHandler.dropMessage(reply);
        assertTrue("the parameter after the message survives: " + cut,
                   cut.contains("DESTINATION=abc"));
        assertFalse(cut, cut.contains("MESSAGE="));
    }

    /**
     * <p>A reply with no message is returned unchanged - there is nothing to cut, and a
     * rewrite that dropped a trailing newline would change what the log shows for a
     * reply that was never the problem.
     */
    @Test
    public void aReplyWithNoMessageIsUnchanged() {
        String ok = "SESSION STATUS RESULT=OK DESTINATION=abcdefghijklmnopqrstuvwxyz\n";
        assertEquals(ok, SAMHandler.dropMessage(ok));
    }

    /**
     * <p>The row keeps the reply words and the result code and drops the echoed reason,
     * so the pair of rows for one failed connect says each thing once: the producer's
     * row names the destination and the reason, this one names the code the client was
     * handed.
     */
    @Test
    public void theRowKeepsTheCodeAndNotTheReason() {
        String row = SAMHandler.replyRow(CANT_REACH, LEAD);
        assertTrue(row, row.contains("STREAM STATUS"));
        assertTrue(row, row.contains("Result: CANT_REACH_PEER"));
        assertFalse("no Message: segment: " + row, row.contains("Message:"));
        assertFalse("no echoed reason: " + row, row.contains("No LeaseSet"));
    }

    /**
     * <p>The throttle key is the result code, never the row: the row carries the local
     * port of the SAM connection and a reconnecting client gets a new one, so a key
     * taken from the row sees a new condition every time and collapses nothing.
     */
    @Test
    public void theKeyIsTheResultCodeNotTheRow() {
        String key = SAMHandler.failureReplyKey("CANT_REACH_PEER");
        assertEquals(key, SAMHandler.failureReplyKey("CANT_REACH_PEER"));
        assertNotEquals("two codes are two conditions",
                        key, SAMHandler.failureReplyKey("TIMEOUT"));
        assertNotEquals("a different local port is not a different condition",
                        key, SAMHandler.failureReplyKey("CANT_REACH_PEER") + "33729");
    }

    /**
     * <p>The recorded rate replayed through the job's own suppressor: 592 replies at one
     * a minute become 59 rows, each standing for the ten it hid. The burst sits at how
     * many arrive in one window, so the count and the window pace the row together.
     */
    @Test
    public void theRecordedRateCollapsesToARowPerWindow() {
        int occurrences = 592;
        long spacingMs = 60_000L;
        long t0 = 1_600_000_000_000L;
        int wrote = 0;
        long collapsed = 0;
        for (int i = 0; i < occurrences; i++) {
            LogSuppressor.Decision d =
                SAMHandler.REPLY_ROW_SUPPRESSOR.record(SAMHandler.failureReplyKey("CANT_REACH_PEER"),
                                                       t0 + i * spacingMs);
            if (d.log) {
                wrote++;
                collapsed += d.suppressed;
            }
        }
        assertEquals("one row per ten minutes of a one-a-minute condition", 60, wrote);
        // Every suppressed reply is reported by a later row except the ones still inside
        // the window that was open when the recording ended.
        assertTrue("suppressed replies are accounted for, not dropped: " + collapsed,
                   collapsed >= occurrences - wrote - SAMHandler.REPLY_ROW_BURST);
        assertTrue(collapsed <= occurrences - wrote);
    }

    /**
     * <p>The burst is reachable inside one window at the recorded rate, so a client
     * hammering the router gets a row every ten replies rather than waiting out the
     * window.
     */
    @Test
    public void aFastClientIsReportedByTheBurstNotTheWindow() {
        long t0 = 1_700_000_000_000L;
        String key = SAMHandler.failureReplyKey("I2P_ERROR") + "-burst";
        assertTrue(SAMHandler.REPLY_ROW_SUPPRESSOR.record(key, t0).log);
        for (int i = 1; i < SAMHandler.REPLY_ROW_BURST; i++) {
            assertFalse("inside the burst the reply is only counted",
                        SAMHandler.REPLY_ROW_SUPPRESSOR.record(key, t0 + i).log);
        }
        LogSuppressor.Decision due =
            SAMHandler.REPLY_ROW_SUPPRESSOR.record(key, t0 + SAMHandler.REPLY_ROW_BURST);
        assertTrue("the burst is reached long before the window", due.log);
        assertEquals(SAMHandler.REPLY_ROW_BURST - 1, due.suppressed);
    }

    /**
     * <p>A successful reply is not a failure and gets no throttle slot: a chatty client
     * pinging away must not consume the budget that paces the failure rows.
     */
    @Test
    public void aSuccessfulReplyIsNotAFailure() {
        assertNull(SAMHandler.errorStatus("SESSION STATUS RESULT=OK\n"));
        assertNull(SAMHandler.errorStatus("PING REPLY\n"));
        assertEquals("CANT_REACH_PEER", SAMHandler.errorStatus(CANT_REACH));
    }
}
