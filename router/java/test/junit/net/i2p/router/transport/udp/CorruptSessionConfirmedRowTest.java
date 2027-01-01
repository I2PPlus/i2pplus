package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a SessionConfirmed the router could not accept.
 * <p>The event used to read "Corrupt SessionConfirmed received", and an 82-column head left no
 * room for the peer beside it: the packer moved the peer down, then the repeat count moved the
 * reason down too, so the dominant case - a peer with no address in the family we connected over -
 * cost three lines. 38 of the 44 rows in a 44-minute live window were that row, 114 lines for one
 * finding repeated some 3,700 times.
 *
 * @since 0.9.72+
 */
public class CorruptSessionConfirmedRowTest {

    /**
     * <p>A fixture group for the corrupt-confirmation rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public CorruptSessionConfirmedRowTest() {}

    /**
     * <p>The case that filled the log: hold-off outcome, an IPv4 peer, one reason, and a repeat
     * count. Two lines, and the peer sits on the head line where the reader sees who it is about
     * without scanning down.
     */
    @Test
    public void theDominantCaseHoldsTwoLines() {
        String row = EstablishmentManager.corruptConfirmRow(
                EstablishmentManager.corruptConfirmOutcome(true), " (1/106 shown)",
                "Peer: 135.181.113.98:40821",
                "Reason: No SSU2 address for the IPv4 family we connected over");
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals(row, "[SSU] Corrupt SessionConfirmed -> Rejected, handshakes refused for 5m" +
                          " * Peer: 135.181.113.98:40821", lines[0]);
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }

    /**
     * <p>A rejection with no hold-off says nothing beyond what happened, and the peer still sits
     * on the head line - a row that promises a hold-off the branch never applied is a prediction,
     * not a finding.
     */
    @Test
    public void aPlainRejectionPromisesNothing() {
        String row = EstablishmentManager.corruptConfirmRow(
                EstablishmentManager.corruptConfirmOutcome(false), "",
                "Peer: 50.20.123.63:26887", "Reason: Too many introducers");
        assertTrue(row, row.startsWith("[SSU] Corrupt SessionConfirmed -> Rejected * Peer: "));
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>A peer named by an IPv6 address cannot share the head's line at any wording, and the row
     * still never renders a line over the column.
     */
    @Test
    public void anIPv6PeerStillFitsTheColumn() {
        String row = EstablishmentManager.corruptConfirmRow(
                EstablishmentManager.corruptConfirmOutcome(true), " (1/106 shown)",
                "Peer: 2001:db8::1:12345:9",
                "Reason: No SSU2 address for the IPv6 family we connected over");
        String[] lines = row.split("\n");
        assertTrue(row, lines.length <= 3);
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }

    /**
     * <p>The stage the confirmation arrived in is a real segment when the branch has one, and it
     * must not push the row past the column either.
     */
    @Test
    public void aStageSegmentStillFitsTheColumn() {
        String row = EstablishmentManager.corruptConfirmRow(
                EstablishmentManager.corruptConfirmOutcome(false), " (1/9 shown)",
                "Peer: 23.128.248.39:22353 * State: Already failing the session",
                "Reason: Payload rejected after the session was gone");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.contains("State: Already failing the session"));
    }

    /**
     * <p>The longest stage name the handler can print, on the outcome half of the head: the head
     * alone stays inside the column, which the old wording did not manage.
     */
    @Test
    public void theLongestStageNameKeepsTheHeadInsideTheColumn() {
        String row = EstablishmentManager.corruptConfirmRow(
                "Rejected while request received, sending the creation packet", "",
                "Peer: 23.128.248.39:22353", "Reason: Key rejected");
        String head = row.split("\n")[0];
        assertTrue(head + " is " + head.length() + " cols", head.length() <= 100);
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }

    /**
     * <p>No suppression, no count clause - the reader is not asked to wonder what was hidden.
     */
    @Test
    public void nothingIsCountedWhenNothingWasSuppressed() {
        String row = EstablishmentManager.corruptConfirmRow(
                EstablishmentManager.corruptConfirmOutcome(false), "",
                "Peer: 50.20.123.63:26887", "Reason: Key rejected");
        assertFalse(row, row.contains("(1/"));
        assertFalse(row, row.contains("received"));
    }
}
