package net.i2p.sam;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins how a SAM authentication refusal names the account it refused.
 *
 * <p>USER arrives on a line the client writes, up to the 8192-byte SAM line
 * limit, and the refusal rows used to paste it in raw. A probe loop against a
 * router with no SAM accounts configured therefore wrote an attacker-chosen
 * string of any length at WARN, and a value carrying a newline started rows of
 * its own in the ring. The rows are now throttled and the name is bounded, so
 * this pins the bound and the normalization.
 *
 * @since 0.9.72+
 */
public class SAMAuthUserRowTest {

    /** <p>A name of the given length, the shape a client can send. */
    private static String name(int len) {
        StringBuilder buf = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            buf.append((char) ('a' + i % 26));
        }
        return buf.toString();
    }

    /**
     * <p>A name the client controls is cut to the budget-derived bound, so the
     * widest row this path can emit is knowable.
     */
    @Test
    public void aLongNameIsCutToTheBound() {
        String longName = name(8192);
        String out = SAMSecureSession.loggableUser(longName);
        assertEquals(SAMSecureSession.USER_MAX, out.length());
        assertEquals(longName.substring(0, SAMSecureSession.USER_MAX), out);
    }

    /**
     * <p>An embedded newline is not part of a name - it is a row the client
     * wrote itself - so every run of whitespace collapses to one space.
     */
    @Test
    public void whitespaceIsCollapsed() {
        assertEquals("root admin", SAMSecureSession.loggableUser("root\nadmin"));
        assertEquals("root admin", SAMSecureSession.loggableUser("root \t \n admin "));
        // a name holding a newline used to write a row of its own into the ring
        String injected = SAMSecureSession.loggableUser("x\n* Watchdog restart * Peers: 9999");
        assertFalse(injected, injected.contains("\n"));
    }

    /**
     * <p>A name made only of whitespace is no name at all, and a missing one is
     * named in prose rather than as an empty string.
     */
    @Test
    public void nothingToNameSaysSo() {
        assertEquals("no user name", SAMSecureSession.loggableUser(null));
        assertEquals("no user name", SAMSecureSession.loggableUser("   \n "));
    }

    /** <p>An ordinary account name is written as sent - it is the actor.</p> */
    @Test
    public void anOrdinaryNameIsUnchanged() {
        assertEquals("postman", SAMSecureSession.loggableUser("postman"));
        assertEquals("sam.my.account", SAMSecureSession.loggableUser("sam.my.account"));
    }

    /**
     * <p>Both refusal rows fit one line even at the widest name the bound
     * allows, so a probe loop cannot spend the ring on one refusal. The bound is
     * derived from the budget, so this is what proves the derivation still
     * holds after a rewording of either row.
     */
    @Test
    public void bothRefusalRowsFitOneLine() {
        String widest = SAMSecureSession.loggableUser(name(8192));
        for (String row : new String[] {SAMSecureSession.NO_ACCOUNT + widest + '"',
                                        SAMSecureSession.BAD_PASSWORD + widest + '"'}) {
            assertEquals(1, row.split("\n").length);
            assertTrue("row is " + row.length() + " columns: " + row,
                       row.length() <= SAMSecureSession.ROW_BUDGET);
        }
    }

    /**
     * <p>The bound is derived from the row wording, so a rewording that spends
     * more of the row on its own words takes columns away from the name. Pinned
     * here so the derivation is re-checked against the words actually written.
     */
    @Test
    public void theBoundIsWhatTheRowWordsLeave() {
        assertEquals("SAM authentication refused -> No account named \"",
                     SAMSecureSession.NO_ACCOUNT);
        assertEquals("SAM authentication refused -> Wrong password for \"",
                     SAMSecureSession.BAD_PASSWORD);
        assertEquals(SAMSecureSession.ROW_BUDGET - SAMSecureSession.BAD_PASSWORD.length() - 1,
                     SAMSecureSession.USER_MAX);
    }
}
