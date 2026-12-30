package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

import net.i2p.router.transport.udp.PeerTestState.Role;

/**
 * <p>Unit tests for {@link PeerTestState#toShortString()}, the identifier pasted into
 * every peer-test row.
 * <p>The form used to be {@code PeerTest 2967244901 [IPv4] as ALICE}: an unlabelled run
 * of bare words whose brackets held a family, not a hash, so the console linkifier
 * rendered a broken link, and a call site that pasted it after a label nested one key
 * inside another - {@code * Test: PeerTest 42 [IPv4] as ALICE}.
 */
public class PeerTestShortRowTest {

    /**
     * <p>Runs the cases; the form is a static function of the role, family and nonce
     * the state was built with, so no transport or router is needed.
     */
    public PeerTestShortRowTest() {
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
     * <p>Each part of the identifier carries its key, so the row says what the number
     * is and what the family and role mean without the reader knowing the protocol.
     */
    @Test
    public void everyPartIsLabelled() {
        String row = state(Role.ALICE, false).toShortString();
        assertEquals("Peer test: 2967244901 * Family: IPv4 * Role: ALICE", row);
    }

    /**
     * <p>The family is a labelled value, not a bracketed token. Brackets are reserved
     * for hashes, and an eight-character base32 or six-character base64 token is what
     * the log viewer turns into a link - {@code [IPv4]} is dead text that reads as a
     * broken link.
     */
    @Test
    public void theFamilyIsNotBracketed() {
        String row = state(Role.CHARLIE, true).toShortString();
        assertTrue(row, row.contains(" * Family: IPv6"));
        assertFalse("no brackets on a non-hash: " + row, row.contains("["));
    }

    /**
     * <p>The role is a labelled value and keeps its protocol spelling, which is the
     * greppable name for it.
     */
    @Test
    public void theRoleIsLabelled() {
        for (Role role : Role.values()) {
            String row = state(role, false).toShortString();
            assertTrue(row, row.endsWith(" * Role: " + role.name()));
        }
    }

    /**
     * <p>The form stays on one line: a caller pastes it after an arrow or a
     * {@code " * "}, and a form that wraps turns a single row into a block.
     */
    @Test
    public void theFormIsOneLine() {
        for (boolean ipv6 : new boolean[] {false, true}) {
            String row = state(Role.BOB, ipv6).toShortString();
            assertEquals("one line: " + row, 1, row.split("\n").length);
            assertTrue("under the column limit: " + row, row.length() <= 100);
        }
    }
}
