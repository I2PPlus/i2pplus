package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row a guaranteed send writes when its reply arrives, on time or late.
 *
 * <p>The elapsed time used to be keyed {@code Send time: 90s}. That is not what the
 * value is: it is how long ago the send went out, and a reader weighing the row
 * against the reply timeout could not tell from the key whether the 90s was the
 * budget, the round trip, or the age of the send. Measured over a 264-minute ring
 * on a live router, the late form wrote 1,455 rows, the message itself up to 103
 * characters - long because the message ID is, with a key that had to be read to
 * know what the number meant.
 *
 * @since 0.9.72+
 */
public class ReplyAckRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A destination in the bracketed form this job's own label uses. */
    private static final String PEER = "[nro2cwb7aaaa]";

    /** <p>Builds nothing - the row is a static that takes its inputs as arguments. */
    public ReplyAckRowTest() {}

    /**
     * <p>The elapsed time is an age and is written as one, on both forms of the row.
     */
    @Test
    public void theElapsedSendIsWrittenAsAnAge() {
        assertEquals("Reply arrived after the timeout -> Acknowledged by a DatabaseStoreMessage for " + PEER +
                     "\n* Message ID: 34789852 * Sent: 90s ago",
                     OutboundClientMessageOneShotJob.replyAckedMessage(true, PEER, 34789852L,
                                                                       90_000L));
        assertEquals("Reply received -> Acknowledged by a DatabaseStoreMessage for " + PEER +
                     "\n* Message ID: 34789852 * Sent: 57s ago",
                     OutboundClientMessageOneShotJob.replyAckedMessage(false, PEER, 34789852L,
                                                                       57_000L));
    }

    /**
     * <p>The two cases are different findings - one is the ordinary success of a
     * guaranteed send, the other says the send had already been written off as
     * failed - and the row says which before the arrow, where a reader sees it first.
     */
    @Test
    public void theTwoCasesNameWhichSideOfTheTimeoutTheySitOn() {
        String late = OutboundClientMessageOneShotJob.replyAckedMessage(true, PEER, 1L, 90_000L);
        String onTime = OutboundClientMessageOneShotJob.replyAckedMessage(false, PEER, 1L,
                                                                          90_000L);
        assertNotEquals(late, onTime);
        assertTrue(late, late.startsWith("Reply arrived after the timeout -> "));
        assertTrue(onTime, onTime.startsWith("Reply received -> "));
    }

    /**
     * <p>A late reply is a finding about one peer, so the peer is on the row: 655 of
     * these rows in 73 minutes on a live router named no destination, which left no
     * way to say which peer answers a guaranteed send a minute late. A message with
     * no ID prints no ID segment at all - {@code -1} is that absence, and printing it
     * as a value asks the reader to know the sentinel.
     */
    @Test
    public void theRowNamesThePeerAndSkipsAnAbsentMessageId() {
        String row = OutboundClientMessageOneShotJob.replyAckedMessage(true, PEER, 42L, 90_000L);
        assertTrue("the peer is named beside the reply: " + row,
                   row.contains("Acknowledged by a DatabaseStoreMessage for " + PEER));
        String noId = OutboundClientMessageOneShotJob.replyAckedMessage(true, PEER, -1L,
                                                                        102_000L);
        assertTrue("no ID segment for a message that has none: " + noId,
                   !noId.contains("Message ID"));
        assertTrue(noId, noId.contains("\n* Sent: 102s ago"));
    }

    /**
     * <p>The widest row this site writes - a peer label, a message ID, and a duration
     * long enough to render as hours - stays inside the log page on both lines.
     */
    @Test
    public void theRowFitsTheLogPage() {
        String row = OutboundClientMessageOneShotJob.replyAckedMessage(true, PEER, 3_478_985_212L,
                                                                       3_600_000L);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>A sub-second age still renders as a duration rather than vanishing: the
     * fast replies are the common case for the DEBUG form, and a row that prints
     * nothing for them reports a reply arriving at no time at all.
     */
    @Test
    public void aSubSecondAgeStillRenders() {
        String row = OutboundClientMessageOneShotJob.replyAckedMessage(false, PEER, 7L, 450L);
        assertTrue(row, row.contains("Sent: 450ms ago"));
    }
}
