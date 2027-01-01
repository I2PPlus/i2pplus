package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.router.transport.udp.PeerTestState.Role;
import org.junit.Test;

/**
 * <p>Unit tests for {@link PeerTestManager#failedTestRow}, the row that fails a peer test
 * and names Charlie's RouterInfo.
 * <p>The row measured on a live router was one line of 133 columns:
 * {@code Signature failed on peer test message #4 -> Failing the test * Peer test:
 * 3192141799 * Family: IPv4 * Role: ALICE * Charlie: [WxWW~0]}. The finding and the test's
 * own three segments filled the page, so Charlie's hash - the value that says which peer
 * test failed, and the one the reader greps for - sat past the end of it.
 */
public class PeerTestFailedRowTest {

    /**
     * <p>Runs the cases; the row is a function of the finding, the test state and a hash,
     * so no transport, peer state or router is needed.
     */
    public PeerTestFailedRowTest() {
    }

    /** <p>How long an emitted log line may run, per the house logging rules. */
    private static final int LINE_LIMIT = 100;

    /** <p>The longest of the three findings that use this row, as measured live. */
    private static final String SIG_FAIL = "Signature failed on peer test message #4 -> Failing the test";

    /** <p>A Charlie that failed its signature check, at a documentation hash. */
    private static final Hash CHARLIE = charlie(7);

    /**
     * <p>A Charlie hash of the form the row names it by.
     *
     * @param b the first byte, so different Charlies render differently
     * @return the hash, never null
     */
    private static Hash charlie(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) b;
        Hash h = new Hash();
        h.setData(data);
        return h;
    }

    /**
     * <p>A test state at a documentation nonce, in the family asked for.
     *
     * @param role the role this router holds in the test
     * @param ipv6 true for a test run over an IPv6 address
     * @return the state, never null
     */
    private static PeerTestState state(Role role, boolean ipv6) {
        return new PeerTestState(role, null, ipv6, 2_967_244_901L, 1_700_000_000_000L);
    }

    /**
     * <p>The row measured on a live router is inside the page, and Charlie's hash is on the
     * line the reader can see rather than past its end.
     */
    @Test
    public void theMeasuredRowFitsThePage() {
        String row = PeerTestManager.failedTestRow(SIG_FAIL, state(Role.ALICE, false), CHARLIE);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        for (String line : lines) {
            assertTrue("over " + LINE_LIMIT + " (" + line.length() + "): " + line,
                       line.length() <= LINE_LIMIT);
        }
    }

    /**
     * <p>Nothing is dropped to buy those columns: the finding, the test's own three
     * segments and Charlie are all still there.
     */
    @Test
    public void theRowStillCarriesEveryPart() {
        String row = PeerTestManager.failedTestRow(SIG_FAIL, state(Role.ALICE, false), CHARLIE);
        assertTrue(row, row.startsWith(SIG_FAIL));
        assertTrue(row, row.contains("Peer test: 2967244901"));
        assertTrue(row, row.contains("Family: IPv4"));
        assertTrue(row, row.contains("Role: ALICE"));
        assertTrue(row, row.contains("Charlie: [" + CHARLIE.toShortBase64() + "]"));
    }

    /**
     * <p>Charlie is named by six characters of base64 in brackets, the one form the console
     * linkifier turns into a link, and never by a longer or unbracketed hash.
     */
    @Test
    public void charlieIsNamedInTheFormThatLinks() {
        String row = PeerTestManager.failedTestRow(SIG_FAIL, state(Role.BOB, true), CHARLIE);
        assertEquals("a router hash is six characters", 6, CHARLIE.toShortBase64().length());
        assertTrue(row, row.contains("Charlie: [" + CHARLIE.toShortBase64() + "]"));
    }

    /**
     * <p>The shorter findings of the same family are inside the page too - the packer is
     * what makes that true at any finding length, not a break counted for one case.
     */
    @Test
    public void everyFindingOfTheFamilyFitsThePage() {
        String[] findings = {SIG_FAIL,
                             "Charlie's IntroKey not found -> Failing the test",
                             "Charlie's address not found -> Failing the test"};
        for (String finding : findings) {
            String row = PeerTestManager.failedTestRow(finding, state(Role.CHARLIE, true), CHARLIE);
            for (String line : row.split("\n")) {
                assertTrue(finding + "\nover " + LINE_LIMIT + " (" + line.length() + "): " + line,
                           line.length() <= LINE_LIMIT);
            }
        }
    }

    /**
     * <p>A Charlie address at the form the row names it by - the transport line
     * {@code RouterAddress.toString()} writes, with no options beside it.
     *
     * @return the address, never null
     */
    private static RouterAddress charlieAddress() {
        return new RouterAddress("SSU2", new net.i2p.util.OrderedProperties(), 5);
    }

    /**
     * <p>The three address-naming sites measured 126, 137 and 131 columns hand-joined:
     * the finding is up to 69 characters and the test's own three segments are 50 more,
     * so the Charlie address sat past the page. Packed, every line fits and the address
     * is still on the row.
     */
    @Test
    public void theMeasuredAddressRowsFitThePage() {
        String[] findings = {"Charlie's IP address not found -> Failing the test",
                             "Charlie's IP address not found -> Allowing it as a firewalled Charlie",
                             "Bob picked a Charlie without the B capacity -> Failing the test"};
        for (String finding : findings) {
            String row = PeerTestManager.charlieAddressRow(finding, state(Role.BOB, false),
                                                           charlieAddress());
            for (String line : row.split("\n")) {
                assertTrue(finding + "\nover " + LINE_LIMIT + " (" + line.length() + "): " + line,
                           line.length() <= LINE_LIMIT);
            }
            assertTrue("the address is still on the row: " + row, row.contains("Address: SSU2:"));
            assertTrue("the test is still named: " + row, row.contains("Peer test: 2967244901"));
        }
    }
}
