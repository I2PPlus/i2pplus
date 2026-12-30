package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.transport.udp.PeerTestState.Role;

/**
 * <p>The rows for an Alice that reports our external address wrongly, and the key their
 * repeats are collapsed under.
 *
 * <p>Both rows used to end with "on " plus the whole test state. {@code toString()} on
 * that state is a multi-line dump of every participant's address and port, the test's
 * wall-clock start time and the entire Bob peer state, so a one-line finding arrived with
 * 120 characters of continuation attached, and the address we actually advertise - the
 * other half of the comparison - was nowhere in the row. The live log shows the row
 * ending at "on " with nothing after it at all, four times in ten minutes, all four
 * naming the same address.
 *
 * <p>The rows are statics that take their inputs as arguments, so no transport, context
 * or live peer test is needed to run these cases.
 *
 * @since 0.9.72+
 */
public class PeerTestAliceAddressRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Runs the cases.
     */
    public PeerTestAliceAddressRowTest() {
    }

    /**
     * <p>An address from its last octet, so two calls that mean the same address build
     * the same key.
     *
     * @param last the last octet
     * @return the 4-byte address, never null
     */
    private static byte[] ip(int last) {
        return new byte[] {(byte) 203, (byte) 0, (byte) 113, (byte) last};
    }

    /**
     * <p>A peer test named only by its nonce, address family and role - the values that
     * identify which test the claim arrived on, without the participants' addresses, the
     * start time or Bob's peer state.
     *
     * @param role our role in the test
     * @param isIPv6 the family to build the state for
     * @param nonce the test's nonce
     * @return the state, never null
     */
    private static PeerTestState state(Role role, boolean isIPv6, long nonce) {
        return new PeerTestState(role, null, isIPv6, nonce, 0);
    }

    /**
     * <p>The key is one per claimed address and stable, so the suppressor folds repeats
     * of the same claim together, and a different address or port gets its own bucket.
     */
    @Test
    public void theKeyIsOnePerClaimedAddress() {
        assertEquals("the same claim must land in the same bucket",
                     PeerTestManager.aliceAddressKey(ip(1), 12345),
                     PeerTestManager.aliceAddressKey(ip(1), 12345));
        assertFalse("two claimed addresses must not share a bucket",
                    PeerTestManager.aliceAddressKey(ip(1), 12345)
                    .equals(PeerTestManager.aliceAddressKey(ip(2), 12345)));
        assertFalse("two claimed ports must not share a bucket",
                    PeerTestManager.aliceAddressKey(ip(1), 12345)
                    .equals(PeerTestManager.aliceAddressKey(ip(1), 12346)));
    }

    /**
     * <p>The key carries nothing that varies per test: the nonce identifies one test and
     * a key built from it would give every repeat its own bucket and collapse nothing.
     */
    @Test
    public void theKeyCarriesNothingThatVariesPerTest() {
        String key = PeerTestManager.aliceAddressKey(ip(3), 54453);
        assertFalse("a nonce in the key defeats the collapse: " + key, key.contains("nonce"));
        assertTrue(key, key.contains("203.0.113.3"));
        assertTrue(key, key.contains("54453"));
    }

    /**
     * <p>The mismatch row names both sides of the comparison. The old row named only the
     * claim and then dumped the state, so the reader could not see what we actually
     * advertise and could not tell a real mismatch from a stale RouterAddress.
     */
    @Test
    public void theMismatchRowNamesBothAddresses() {
        String row = PeerTestManager.aliceAddressRow("203.0.113.9:54453", "203.0.113.4:28021",
                                                     state(Role.ALICE, false, 777L));
        assertTrue(row, row.contains("Alice claims: 203.0.113.9:54453"));
        assertTrue(row, row.contains("We advertise: 203.0.113.4:28021"));
        assertTrue(row, row.startsWith("Alice reported our address differently -> "));
    }

    /**
     * <p>The test is named by nonce, family and role, and the row never carries the
     * state's own multi-line dump: no wall-clock start time, no Bob peer state, and no
     * "on " left dangling at the end of the line.
     */
    @Test
    public void theTestIsNamedBriefly() {
        PeerTestState st = state(Role.CHARLIE, true, 987654321L);
        String row = PeerTestManager.aliceAddressRow("203.0.113.9:54453", "203.0.113.4:28021", st);
        assertTrue(row, row.contains("Peer test: 987654321 * Family: IPv6 * Role: CHARLIE"));
        assertFalse("the state dump must not be appended: " + row, row.contains("started"));
        assertFalse("the row must not end on a dangling preposition: " + row,
                    row.contains(" on "));
        assertFalse("no wall-clock time on the row: " + row, row.contains("Bob:"));
    }

    /**
     * <p>An unusable claim is a different finding from a mismatched one - one says Alice
     * sees us somewhere else, the other says what it saw cannot be an external address -
     * so the outcome says which, and the row does not claim we advertise anything.
     */
    @Test
    public void anUnusableClaimSaysSo() {
        String row = PeerTestManager.invalidAliceAddressRow("0.0.0.0:99999",
                                                            state(Role.ALICE, false, 42L));
        assertTrue(row, row.startsWith("Alice reported our address differently -> Not a usable address"));
        assertTrue(row, row.contains("Alice claims: 0.0.0.0:99999"));
        assertTrue(row, row.contains("Peer test: 42 * Family: IPv4 * Role: ALICE"));
        assertFalse("nothing is advertised in this case: " + row, row.contains("We advertise"));
    }

    /**
     * <p>Every rendered line stays inside the column, including with the longest values
     * the row can carry - an IPv6 claim and a long nonce.
     */
    @Test
    public void everyLineFitsTheColumn() {
        String row = PeerTestManager.aliceAddressRow("[2001:db8::1]:65535", "[2001:db8::2]:65535",
                                                     state(Role.ALICE, true, 4294967295L));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }
}
