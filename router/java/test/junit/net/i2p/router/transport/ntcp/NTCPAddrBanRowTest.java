package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row written when the NTCP2 handshake bans an identity over an address its router
 * info does not describe.
 *
 * <p>This family put 300 rows on a live router in 3h19m - one per newly banned peer - and the
 * term was a literal beside a ban written with {@code 4*60*60*1000L} two statements away, so
 * retuning the term would have left the console claiming a duration the ban list had never
 * granted. The term now comes from the value the ban is written with.
 *
 * @since 0.9.72+
 */
public class NTCPAddrBanRowTest {

    /**
     * <p>Runs the row cases; every value under test is passed in, so the instance holds no
     * state.
     */
    public NTCPAddrBanRowTest() {
    }

    /** <p>The longest a rendered log line may run, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>A 6-character base64 hash, the form the console linkifier parses. */
    private static final String HASH = "abc123";

    /**
     * <p>The transport tag leads, the term is in words, the peer is bracketed, and the finding
     * follows the arrow - one line, inside the page.
     */
    @Test
    public void theRowNamesTheTermThePeerAndTheFinding() {
        String row = InboundEstablishState.addrBanRow(HASH);
        assertEquals("[NTCP] Banning for 4h and disconnecting from Router [" + HASH +
                     "] -> Invalid address", row);
        assertTrue("one line: " + row, !row.contains("\n"));
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }

    /**
     * <p>The hash is bracketed. An unbracketed hash is dead text in the log viewer, and a
     * router rendered as 8 base32 characters links to a lease set instead.
     */
    @Test
    public void theHashIsTheBracketedSixCharacterForm() {
        String row = InboundEstablishState.addrBanRow(HASH);
        assertTrue("the hash is bracketed: " + row, row.contains("Router [" + HASH + "]"));
        assertTrue("no base32 form of the router: " + row, !row.contains("[" + HASH + "abcdefgh"));
    }
}
