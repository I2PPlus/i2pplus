package net.i2p.router.message;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The two rows a direct send writes when it cannot deliver.
 * <p>Both used to name the message type and then the word "message" after it - every
 * I2NP message class already ends in "Message", so 374 rows of one live router's 7h
 * window read {@code DatabaseSearchReplyMessage message}. One of the two also printed
 * the search time as a raw millisecond difference, which reads as a count of nothing.
 *
 * @since 0.9.72+
 */
public class SendMessageDirectRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A peer hash in the six-character base64 form the rows carry. */
    private static final String PEER = "zhFw2s";

    /**
     * <p>Runs the cases; each supplies its own values.
     */
    public SendMessageDirectRowTest() {
    }

    /**
     * <p>The type name stands alone. "message" after a class that is already named
     * for being a message repeats the value beside it.
     */
    @Test
    public void theTypeNameIsNotFollowedByTheWordMessage() {
        String row = SendMessageDirectJob.timeoutRow("DatabaseSearchReplyMessage", PEER, 301);
        assertFalse("no doubled word: " + row, row.toLowerCase().contains("message message"));
        assertTrue("the type is still named: " + row, row.contains("DatabaseSearchReplyMessage"));
        row = SendMessageDirectJob.notFoundRow(PEER, "DatabaseStoreMessage", 12000);
        assertFalse("no doubled word: " + row, row.toLowerCase().contains("message message"));
    }

    /**
     * <p>The peer is a bracketed six-character base64 hash - the only form the console
     * linkifier turns into a link, and an eight-character base32 string would be read
     * as a lease set.
     */
    @Test
    public void thePeerIsNamedInTheLinkableForm() {
        String row = SendMessageDirectJob.timeoutRow("DatabaseStoreMessage", PEER, 1600);
        assertTrue("bracketed hash: " + row, row.contains("[" + PEER + "]"));
        assertFalse("never a bare hash: " + row, row.contains(" " + PEER));
    }

    /**
     * <p>Both durations come from the formatter. A raw millisecond difference prints
     * 12000 where 12s reads, and prints 400 as 400ms beside a value the row has no
     * unit for.
     */
    @Test
    public void durationsAreFormattedNotCounted() {
        String row = SendMessageDirectJob.notFoundRow(PEER, "DatabaseStoreMessage", 12000);
        assertTrue("the search time is a duration: " + row, row.contains("Searched: 12s"));
        assertFalse("no raw milliseconds: " + row, row.matches("(?s).*\\d{4,}ms.*"));
        row = SendMessageDirectJob.timeoutRow("DatabaseStoreMessage", PEER, 301);
        assertTrue("the expiry age is a duration: " + row, row.contains("Expired 301ms ago"));
    }

    /**
     * <p>The finding and its outcome are joined by an arrow, so the row says what the
     * router did rather than listing values at it.
     */
    @Test
    public void eachRowPointsAtWhatTheRouterDid() {
        String row = SendMessageDirectJob.timeoutRow("GarlicMessage", PEER, 2200);
        assertTrue("an arrow on the finding: " + row, row.contains(" -> "));
        row = SendMessageDirectJob.notFoundRow(PEER, "DatabaseStoreMessage", 30000);
        assertTrue("an arrow on the finding: " + row, row.startsWith("Unable to find router ["));
        assertTrue("and what happened next: " + row, row.contains("-> Not sent"));
    }

    /**
     * <p>Every rendered line fits the log page, at the longest message name the
     * router sends.
     */
    @Test
    public void everyLineFitsThePage() {
        for (String row : new String[] {
                SendMessageDirectJob.timeoutRow("DatabaseSearchReplyMessage", PEER, 3600000),
                SendMessageDirectJob.notFoundRow(PEER, "DatabaseSearchReplyMessage", 3600000)}) {
            for (String line : row.split("\n")) {
                assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
            }
        }
    }
}
