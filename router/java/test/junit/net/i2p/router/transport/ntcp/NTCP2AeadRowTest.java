package net.i2p.router.transport.ntcp;

import javax.crypto.AEADBadTagException;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The rows for a data-phase frame that would not decrypt, and the two closes that
 * follow it.
 * <p>All three used to concatenate the peer and the failure onto the end of the sentence.
 * On one live router 227 of the frame rows ran past the page - the direction, the address,
 * the bracketed hash and the exception's class name put the last 10 characters of every row
 * where nobody read them - and the two close rows named no outcome at all: "Delayed close,
 * AEAD failure after 5 good frames, to read: 137" never said that closing was what the
 * router was doing, and "to read" named a threshold where an amount belonged.
 *
 * @since 0.9.72+
 */
public class NTCP2AeadRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>A peer as {@link NTCPConnection#shortTag()} renders it, IPv6 for width. */
    private static final String TAG = "Inbound: 2001:db8:85a3:0:0:8a2e:370:7334:43588 [~HqEKq]";

    /**
     * <p>Runs the cases. Every row under test is a static of {@link NTCPConnection}, so no
     * connection, socket or router is needed.
     */
    public NTCP2AeadRowTest() {
    }

    /**
     * <p>The frame row states the failure and what the router does about it, and carries the
     * peer and the exception as segments rather than as the tail of the sentence.
     */
    @Test
    public void theFrameRowNamesTheFailureAndTheClose() {
        String row = NTCPConnection.aeadFrameRow(3, 1223, TAG, new AEADBadTagException("Tag mismatch"));
        assertTrue(row, row.contains("Bad AEAD data phase frame 3 with 1223 bytes -> Closing connection"));
        assertTrue("the peer is a segment: " + row, row.contains(TAG));
        assertTrue("the failure is words: " + row, row.contains("Error: Tag mismatch"));
    }

    /**
     * <p>An exception with no message names itself - the class is the diagnosis, and the row
     * must not end on "Error: null".
     */
    @Test
    public void aMessagelessExceptionNamesItself() {
        String row = NTCPConnection.aeadFrameRow(0, 926, TAG, new AEADBadTagException());
        assertTrue(row, row.contains("Error: javax.crypto.AEADBadTagException"));
        assertFalse(row, row.contains("null"));
    }

    /**
     * <p>No emitted line runs past the page, whatever the address family and the exception -
     * the live rows reached 110 characters because everything was concatenated onto one line.
     */
    @Test
    public void noLineRunsPastThePage() {
        String[] rows = {NTCPConnection.aeadFrameRow(5, 1223, TAG, new AEADBadTagException()),
                         NTCPConnection.aeadDelayedCloseRow(5, 218, TAG),
                         NTCPConnection.aeadImmediateCloseRow(5, TAG)};
        for (String row : rows) {
            for (String line : row.split("\n")) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }

    /**
     * <p>The probe read before closing is an amount, with its unit, after the outcome - not a
     * bare "to read: 137" that reads like a limit.
     */
    @Test
    public void theDelayedCloseRowNamesTheOutcomeAndTheAmount() {
        String row = NTCPConnection.aeadDelayedCloseRow(5, 137, TAG);
        assertTrue(row, row.contains("AEAD failure after 5 good frames -> Reading up to 137 bytes before closing"));
        assertTrue("the peer is named: " + row, row.contains(TAG));
    }

    /**
     * <p>The branch that sends a termination reads nothing, so it prints no read count - the
     * old row printed the amount the other branch would have read, which is a value the
     * branch never holds.
     */
    @Test
    public void theImmediateCloseRowPrintsNoReadCount() {
        String row = NTCPConnection.aeadImmediateCloseRow(5, TAG);
        assertTrue(row, row.contains("-> Sending a termination message and closing"));
        assertFalse("no read amount this branch never had: " + row, row.contains("bytes"));
    }

    /**
     * <p>One decrypted frame reads as one, not as a plural count of one.
     */
    @Test
    public void oneGoodFrameIsSingular() {
        String row = NTCPConnection.aeadDelayedCloseRow(1, 40, TAG);
        assertTrue(row, row.contains("after 1 good frame ->"));
        assertFalse(row, row.contains("1 good frames"));
    }

    /**
     * <p>The two closes are distinguishable from the rows alone - one reads first, one sends a
     * termination - because the outcome is after the arrow in both.
     */
    @Test
    public void theTwoClosesSayWhichOneHappened() {
        String delayed = NTCPConnection.aeadDelayedCloseRow(0, 60, TAG);
        String immediate = NTCPConnection.aeadImmediateCloseRow(0, TAG);
        assertTrue(delayed, delayed.contains("Reading up to 60 bytes before closing"));
        assertTrue(immediate, immediate.contains("Sending a termination message"));
        assertFalse(immediate, immediate.contains("Reading up to"));
    }
}
