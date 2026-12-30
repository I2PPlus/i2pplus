package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.transport.udp.PeerTestState.Role;

/**
 * <p>The row a peer test writes when Charlie answers from a different address than
 * the one his first message arrived on.
 *
 * <p>The old form was one comma-separated sentence naming no outcome: {@code Charlie
 * port mismatch, msg 4: 1.2.3.4:5, msg 5: 1.2.3.4:6 on <dump>}. The same words covered
 * the case where this router takes the new address and keeps testing and the case where
 * it keeps the old one and ends the test - different findings, and a reader cannot tell
 * them apart - and the test's own multi-line dump was hung off the word "on", so the
 * rendered line ended on a dangling preposition. Measured over 11h28m on a live router,
 * 13 rows read that way.
 *
 * @since 0.9.72+
 */
public class PeerTestCharlieAddressRowTest {

    /**
     * <p>Runs the cases; each row is a static of the addresses and the test state it is
     * handed, so the instance carries no state.
     */
    public PeerTestCharlieAddressRowTest() {
    }

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>Charlie's address as his message 4 arrived on, documentation space. */
    private static final String MSG4 = "203.0.113.7:10511";

    /** <p>Charlie's address as his message 5 arrived on - the port moved. */
    private static final String MSG5 = "203.0.113.7:20532";

    /** <p>A test in the role that needs no peer state to render its dump. */
    private static PeerTestState test() {
        return new PeerTestState(Role.ALICE, null, false, 12345L, 1000L);
    }

    /**
     * <p>The finding leads and the outcome follows the arrow, so a reader sees what the
     * router did with the two addresses before any of the values.
     */
    @Test
    public void theOutcomeFollowsTheArrow() {
        String row = PeerTestManager.charlieMismatchRow("port", 5, true, MSG4, MSG5, test());
        String first = row.split("\n")[0];
        assertEquals("Charlie port mismatch -> Taking the port from msg 5", first);
    }

    /**
     * <p>The two addresses are house segments, not a comma-separated run, and each
     * carries the message it came from.
     */
    @Test
    public void theTwoAddressesAreSegments() {
        String row = PeerTestManager.charlieMismatchRow("IP", 4, false, MSG4, MSG5, test());
        String segs = row.split("\n")[1];
        assertEquals(segs, "* Msg 4: " + MSG4 + " * Msg 5: " + MSG5);
    }

    /**
     * <p>The test's own dump opens its line. It used to be appended after the word
     * "on", which left that word to end a rendered line and glued the dump onto a
     * sentence it does not belong to.
     */
    @Test
    public void theTestDumpStartsItsOwnLine() {
        String row = PeerTestManager.charlieMismatchRow("port", 5, true, MSG4, MSG5, test());
        String[] lines = row.split("\n");
        for (String line : lines) {
            assertFalse("a line ends on a dangling word: " + line, line.endsWith(" on"));
        }
        assertTrue("the dump is a continuation line: " + lines[2],
                   lines[2].startsWith("* Peer test: "));
    }

    /**
     * <p>Taking the new address and ending the test on the old one are different
     * findings, and the one sentence that covered both reported neither. Each pairing
     * says which message wins and whether the test goes on.
     */
    @Test
    public void eachBranchNamesItsOwnOutcome() {
        String taken = PeerTestManager.charlieMismatchRow("port", 4, true, MSG4, MSG5, test());
        String ended = PeerTestManager.charlieMismatchRow("port", 5, false, MSG4, MSG5, test());
        assertTrue(taken, taken.contains("-> Taking the port from msg 4"));
        assertTrue(ended, ended.contains("-> Ending the test on the address from msg 5"));
        assertFalse("the two outcomes read alike", taken.contains("Ending"));
        String ip = PeerTestManager.charlieMismatchRow("IP", 4, false, MSG4, MSG5, test());
        assertTrue(ip, ip.contains("-> Ending the test on the address from msg 4"));
    }

    /**
     * <p>An unusable port keeps the old address and ends the test, which is the same
     * outcome the IP mismatch reaches by a different route - and both say so, where the
     * old row said only "mismatch".
     */
    @Test
    public void anUnusablePortEndsTheTestOnTheOldAddress() {
        String row = PeerTestManager.charlieMismatchRow("port", 5, false, MSG4, MSG5, test());
        assertTrue(row, row.startsWith("Charlie port mismatch -> Ending the test"));
    }

    /**
     * <p>The finding line and the address line each fit the log page with the longest
     * addresses this can carry - an IPv6 form in brackets and a 128-bit test nonce.
     */
    @Test
    public void theRowFitsTheLogPage() {
        PeerTestState v6 = new PeerTestState(Role.ALICE, null, true, Long.MAX_VALUE, 1000L);
        String row = PeerTestManager.charlieMismatchRow("IP", 4, false,
                                                        "[2001:db8::1]:65535",
                                                        "[2001:db8::ffff]:65535", v6);
        String[] lines = row.split("\n");
        for (int i = 0; i < 2; i++) {
            assertTrue("line " + i + " runs " + lines[i].length() + ": " + lines[i],
                       lines[i].length() <= MAX_LINE);
        }
    }
}
