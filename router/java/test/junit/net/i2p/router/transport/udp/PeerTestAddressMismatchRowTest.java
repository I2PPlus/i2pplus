package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.transport.udp.PeerTestState.Role;

/**
 * <p>The row for starting a peer test on an address other than the one the connection to
 * Bob uses.
 *
 * <p>The row said "Peer test IP mismatch" whichever half differed. On a live router on
 * 2026-12-30 all five occurrences in eleven minutes carried one IP and two ports -
 * {@code Test: 198.51.100.7:17616 * Ours with Bob: 198.51.100.7:54453} - so the word that
 * named the finding was wrong every time it was written, and the two causes it was supposed
 * to separate read as one: an external address that changed, and a transport running on a
 * port other than the published one. The word is chosen from the same two booleans the
 * caller already computed, so a row can no longer name a difference it did not measure.
 *
 * <p>The row is a static taking its parts as arguments, so no transport, peer or network is
 * needed to run these cases.
 *
 * @since 0.9.72+
 */
public class PeerTestAddressMismatchRowTest {

    /** <p>Runs the cases; each supplies its own addresses and flags. */
    public PeerTestAddressMismatchRowTest() {
        super();
    }

    /** <p>The address the transport publishes and will test. */
    private static final String PUBLISHED = "198.51.100.7:17616";

    /** <p>The address this connection to Bob actually uses. */
    private static final String WITH_BOB = "198.51.100.7:54453";

    /**
     * <p>A peer test state in the form the caller passes it. The Bob peer is null because
     * the row only asks the state to name the test.
     *
     * @param role the role this router plays in the test
     * @param isIPv6 whether the test runs over IPv6
     * @param nonce the test's nonce
     * @return the state, for the row to name the test with
     */
    private static PeerTestState state(Role role, boolean isIPv6, long nonce) {
        return new PeerTestState(role, null, isIPv6, nonce, 0);
    }

    /**
     * <p>The live case: one host, two ports. Calling that an IP mismatch is the defect -
     * every row a reader saw said "IP" about two identical IPs.
     */
    @Test
    public void aPortOnlyDifferenceIsNotCalledAnIPMismatch() {
        String row = PeerTestManager.testAddressMismatchRow(PUBLISHED, WITH_BOB,
                                                            false, true,
                                                            state(Role.ALICE, false, 4092208189L));
        assertTrue(row, row.contains("Peer test port mismatch"));
        assertFalse("no IP difference was measured: " + row, row.contains("IP mismatch"));
    }

    /** <p>A host-only difference keeps the word the old row always used.</p> */
    @Test
    public void aHostOnlyDifferenceIsAnIPMismatch() {
        String row = PeerTestManager.testAddressMismatchRow("198.51.100.7:17616",
                                                            "198.51.100.99:17616",
                                                            true, false,
                                                            state(Role.ALICE, false, 7L));
        assertTrue(row, row.contains("Peer test IP mismatch"));
        assertFalse(row, row.contains("port mismatch"));
    }

    /**
     * <p>Both halves wrong is one finding - the address differs - not an IP mismatch plus a
     * port mismatch, which would read as two unrelated problems.
     */
    @Test
    public void bothHalvesDifferingIsOneAddressDifference() {
        String row = PeerTestManager.testAddressMismatchRow("198.51.100.7:17616",
                                                            "198.51.100.99:54453",
                                                            true, true,
                                                            state(Role.ALICE, false, 7L));
        assertTrue(row, row.contains("Peer test address mismatch"));
        assertFalse(row, row.contains("IP mismatch"));
        assertFalse(row, row.contains("port mismatch"));
    }

    /**
     * <p>The event leads and what the router did next follows the arrow: the test runs on
     * the published address regardless, so the row has to say that rather than leave the
     * reader to wonder whether the test was abandoned.
     */
    @Test
    public void theOutcomeFollowsTheArrow() {
        String row = PeerTestManager.testAddressMismatchRow(PUBLISHED, WITH_BOB,
                                                            false, true,
                                                            state(Role.ALICE, false, 7L));
        assertTrue(row, row.startsWith("Peer test port mismatch -> Using the address we publish"));
    }

    /**
     * <p>Both addresses are on the row and each is labelled with whose it is, since the
     * comparison is the whole finding and an unlabelled pair leaves the reader to guess
     * which one the router is about to use.
     */
    @Test
    public void bothAddressesAreNamedAndLabelled() {
        String row = PeerTestManager.testAddressMismatchRow(PUBLISHED, WITH_BOB,
                                                            false, true,
                                                            state(Role.ALICE, false, 7L));
        assertTrue(row, row.contains("Published: " + PUBLISHED));
        assertTrue(row, row.contains("With Bob: " + WITH_BOB));
    }

    /**
     * <p>The test keeps its nonce, family and role, the same form the other peer-test rows
     * use, so this row can be tied to the rest of the test it belongs to.
     */
    @Test
    public void theTestKeepsItsGreppableIdentity() {
        String row = PeerTestManager.testAddressMismatchRow(PUBLISHED, WITH_BOB, false, true,
                                                            state(Role.ALICE, true, 987654321L));
        assertTrue(row, row.contains("Peer test: 987654321 * Family: IPv6 * Role: ALICE"));
    }

    /**
     * <p>Every rendered line stays inside the log page's column, including the longest
     * combination - an IPv6 pair of addresses and a long test id.
     */
    @Test
    public void everyLineFitsThePage() {
        String row = PeerTestManager.testAddressMismatchRow(
                "[2001:db8::1]:17616", "[2001:db8::2]:54453", true, true,
                state(Role.CHARLIE, true, 1234567890123L));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= 100);
        }
        assertTrue(row, row.split("\n").length > 1);
    }

    /**
     * <p>The row never carries a bare status or an unexplained number: the only integers in
     * it are the two ports and the nonce, each beside the words that say what it is.
     */
    @Test
    public void noValueIsLeftUnnamed() {
        String row = PeerTestManager.testAddressMismatchRow(PUBLISHED, WITH_BOB, false, true,
                                                            state(Role.ALICE, false, 7L));
        assertTrue(row, row.contains("Published: "));
        assertTrue(row, row.contains("With Bob: "));
        assertTrue(row, row.contains("Peer test: "));
        assertEquals("no tab or trailing space: " + row, row, row.replaceAll("[ \t]+$", ""));
    }

    /**
     * <p>The same pair of addresses is one fact. A peer test starts every few minutes and
     * the gap between the published address and the port used with Bob does not close by
     * itself: a live router wrote 103 rows about one pair of addresses in two hours. The
     * row is due once per interval and the tests in between are counted, not written.
     */
    @Test
    public void theSameMismatchIsToldOncePerInterval() {
        String key = PUBLISHED + ' ' + WITH_BOB;
        long interval = 30 * 60 * 1000L;
        long start = 1_000_000L;
        assertTrue("the first row is always due",
                   PeerTestManager.mismatchReportDue(start, 0, key, null, interval));
        assertFalse(PeerTestManager.mismatchReportDue(start + 60_000, start, key, key, interval));
        assertFalse(PeerTestManager.mismatchReportDue(start + interval - 1, start, key, key,
                                                     interval));
        assertTrue(PeerTestManager.mismatchReportDue(start + interval, start, key, key, interval));
    }

    /**
     * <p>A different pair of addresses is a different finding - a transient IPv6 address,
     * a port that moved on a restart - and is told at once, whatever the interval says.
     */
    @Test
    public void aChangedMismatchIsToldAtOnce() {
        long interval = 30 * 60 * 1000L;
        long start = 1_000_000L;
        assertTrue(PeerTestManager.mismatchReportDue(start + 1000, start,
                                                     PUBLISHED + ' ' + WITH_BOB,
                                                     "[2001:db8::1]:17616 [2001:db8::2]:54453",
                                                     interval));
    }
}
