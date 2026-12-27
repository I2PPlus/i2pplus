package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import net.i2p.data.i2cp.MessageStatusMessage;

/**
 * <p>Tests how a message-status byte is reported: every code the router can send
 * has words beside its number, and the row that carries them stays on the log page.
 *
 * <p>It used to print the number alone - {@code Received Hard Failure but Already
 * Connected status (20)} - and a reader with no source open cannot tell that 20 is
 * an expired LeaseSet at the far end, which is the whole finding.
 *
 * @since 0.9.72+
 */
public class MessageStatusWordsTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>Every status constant the router can report, in the order the wire defines. */
    private static final int[] ALL_STATUSES = {
        MessageStatusMessage.STATUS_AVAILABLE,
        MessageStatusMessage.STATUS_SEND_ACCEPTED,
        MessageStatusMessage.STATUS_SEND_BEST_EFFORT_SUCCESS,
        MessageStatusMessage.STATUS_SEND_GUARANTEED_SUCCESS,
        MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE,
        MessageStatusMessage.STATUS_SEND_GUARANTEED_FAILURE,
        MessageStatusMessage.STATUS_SEND_SUCCESS_LOCAL,
        MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL,
        MessageStatusMessage.STATUS_SEND_FAILURE_ROUTER,
        MessageStatusMessage.STATUS_SEND_FAILURE_NETWORK,
        MessageStatusMessage.STATUS_SEND_FAILURE_BAD_SESSION,
        MessageStatusMessage.STATUS_SEND_FAILURE_BAD_MESSAGE,
        MessageStatusMessage.STATUS_SEND_FAILURE_BAD_OPTIONS,
        MessageStatusMessage.STATUS_SEND_FAILURE_OVERFLOW,
        MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED,
        MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL_LEASESET,
        MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS,
        MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION,
        MessageStatusMessage.STATUS_SEND_FAILURE_DESTINATION,
        MessageStatusMessage.STATUS_SEND_FAILURE_BAD_LEASESET,
        MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED_LEASESET,
        MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET,
        MessageStatusMessage.STATUS_SEND_FAILURE_META_LEASESET,
        MessageStatusMessage.STATUS_SEND_FAILURE_LOOPBACK,
    };

    /**
     * <p>Builds nothing - the helper under test is a static of {@link PacketQueue}
     * and its input is passed in as an argument.
     */
    public MessageStatusWordsTest() {
    }

    /**
     * <p>Every code has its own words. Two codes sharing a phrase would make the
     * row useless - the reader could not tell an expired LeaseSet from a missing
     * one, and those two have opposite fixes.
     */
    @Test
    public void everyStatusHasItsOwnWords() {
        Set<String> seen = new HashSet<>(ALL_STATUSES.length);
        for (int status : ALL_STATUSES) {
            String words = PacketQueue.statusWords(status);
            assertTrue("no words for status " + status, words.length() > 3);
            assertTrue("words repeat the number for status " + status,
                       !words.contains(String.valueOf(status)));
            assertTrue("words repeat the number for status " + status,
                       !words.matches(".*\\d.*"));
            assertTrue("duplicate words for status " + status + ": " + words,
                       seen.add(words));
        }
    }

    /**
     * <p>The two LeaseSet failures a connect actually hits are named apart: a
     * destination whose LeaseSet expired and one whose LeaseSet was never found
     * need different answers from the router.
     */
    @Test
    public void theTwoLeaseSetFailuresReadApart() {
        String expired = PacketQueue.statusWords(
            MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED_LEASESET);
        String missing = PacketQueue.statusWords(
            MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET);
        assertTrue(expired, expired.contains("expired"));
        assertTrue(missing, missing.contains("not found"));
    }

    /** <p>An unknown code says so, rather than echoing a number as if it meant something. */
    @Test
    public void unknownStatusSaysItIsUnknown() {
        assertEquals("A status this version does not know", PacketQueue.statusWords(-1));
        assertEquals("A status this version does not know", PacketQueue.statusWords(200));
    }

    /**
     * <p>The row a caller writes has to fit the log page with the words and the
     * greppable number both on it - the longest phrase against the longest status
     * number the wire can carry.
     */
    @Test
    public void theRowFitsTheLogPage() {
        String longest = "";
        for (int status : ALL_STATUSES) {
            String words = PacketQueue.statusWords(status);
            if (words.length() > longest.length()) {
                longest = words;
            }
        }
        String row = "Hard failure -> " + longest + " (Status: 255)";
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }
}
