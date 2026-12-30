package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows written when the SSU2 handshake bans an identity over a bad router info.
 *
 * <p>These three families put 507 rows on a live router in 3h19m - one per newly banned peer -
 * and each named its term as a literal beside a ban written with the matching number of
 * milliseconds two statements away. Retuning the term would have left the console claiming a
 * duration the ban list had never granted, so the term now comes from the value the ban is
 * written with, and these tests pin what the reader sees.
 *
 * @since 0.9.72+
 */
public class SSU2BanRowTest {

    /**
     * <p>Runs the row cases; every value under test is passed in, so the instance holds no
     * state.
     */
    public SSU2BanRowTest() {
    }

    /** <p>The longest a rendered log line may run, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>A 6-character base64 hash, the form the console linkifier parses. */
    private static final String HASH = "abc123";

    /**
     * <p>An address the router info does not describe bans for four hours, in words, and the
     * finding follows the arrow. The row used to carry the same term as text with nothing
     * tying it to the ban.
     */
    @Test
    public void theAddressBanRowNamesTheTermInWords() {
        assertEquals("Banning for 4h and disconnecting from Router [" + HASH +
                     "] -> Invalid SSU address", InboundEstablishState2.addrBanRow(HASH));
    }

    /**
     * <p>An unusable publication date bans for a full day, an order of magnitude longer than
     * the address rules, so the two rows must not share a term.
     */
    @Test
    public void thePublicationDateBanRowNamesItsOwnTerm() {
        assertEquals("Banning for 24h and disconnecting from Router [" + HASH +
                     "] -> Invalid publication date", InboundEstablishState2.pubDateBanRow(HASH));
    }

    /**
     * <p>The introducer row names the limit rather than a check's name, so the reader learns
     * what the peer advertised too many of.
     */
    @Test
    public void theIntroducerBanRowNamesTheLimit() {
        String row = InboundEstablishState2.introducerBanRow(HASH);
        assertTrue("the limit is spelled out: " + row,
                   row.endsWith("] -> More than 5 introducers"));
        assertTrue("the term is there: " + row, row.startsWith("Banning for 4h and disconnecting"));
    }

    /**
     * <p>With the ban toggle off the peer is only dropped, and a row that still said
     * "Banning" would report a ban the ban list never got.
     */
    @Test
    public void theDropRowClaimsNoBan() {
        String row = InboundEstablishState2.pubDateDropRow(HASH);
        assertFalse("no ban claimed: " + row, row.contains("Banning"));
        assertEquals("Disconnecting from Router [" + HASH + "] -> Invalid publication date", row);
    }

    /**
     * <p>Every row brackets its hash - the console linkifier only turns the bracketed
     * 6-character form into a link - and stays inside the page, since the finding and the
     * term are both short and nothing on the row is indivisible.
     */
    @Test
    public void everyRowBracketsItsHashAndStaysInsideThePage() {
        String[] rows = {InboundEstablishState2.addrBanRow(HASH),
                         InboundEstablishState2.introducerBanRow(HASH),
                         InboundEstablishState2.pubDateBanRow(HASH),
                         InboundEstablishState2.pubDateDropRow(HASH)};
        for (String row : rows) {
            assertTrue("the hash is bracketed: " + row, row.contains("Router [" + HASH + "]"));
            assertTrue("one line: " + row, !row.contains("\n"));
            assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
        }
    }
}
