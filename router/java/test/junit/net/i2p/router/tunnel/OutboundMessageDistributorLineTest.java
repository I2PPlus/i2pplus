package net.i2p.router.tunnel;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>What the outbound message distributor says after it looks up the endpoint a
 * reply came back on.
 *
 * <p>Both outcomes named the tunnel as {@code [TunnelID 123]} - brackets are the
 * one form the console linkifier reads as a hash, so the value rendered as a
 * broken link - and the outcome itself was a bare "Lookup succeeded" with no
 * arrow and no words for what the router did next. The tunnel was also printed
 * on some paths and not others, with no way for the reader to tell an unknown
 * tunnel from a zero id.
 *
 * @since 0.9.72+
 */
public class OutboundMessageDistributorLineTest {

    /**
     * <p>Runs the cases. The helper under test is static and holds nothing, so no
     * distributor, job or message is needed.
     */
    public OutboundMessageDistributorLineTest() {
    }

    /**
     * <p>A failed lookup is the finding, so it goes after the arrow, and the
     * endpoint stays a bracketed hash.
     */
    @Test
    public void aFailedLookupSaysWhatIsMissing() {
        assertEquals("Outbound distributor lookup failed -> No RouterInfo for [ab12cd34]",
                     OutboundMessageDistributor.distributeLookupLine(false, "ab12cd34", -1));
    }

    /**
     * <p>A successful lookup says what it found and what the distributor does with
     * it, so the two outcomes cannot be read as the same event.
     */
    @Test
    public void aSuccessfulLookupSaysWhatItFound() {
        assertEquals("Outbound distributor lookup succeeded -> Distributing to [ab12cd34]",
                     OutboundMessageDistributor.distributeLookupLine(true, "ab12cd34", -1));
    }

    /**
     * <p>The tunnel id is a segment, not a bracketed value: brackets are reserved
     * for hashes, and a bracketed id reads as a broken link in the log viewer.
     */
    @Test
    public void theTunnelIsASegmentNotABracketedValue() {
        String line = OutboundMessageDistributor.distributeLookupLine(false, "ab12cd34", 1234L);
        assertTrue(line, line.endsWith(" * TunnelID: 1234"));
        assertFalse("only the hash may be bracketed: " + line, line.contains("[Tunnel"));
    }

    /**
     * <p>An unknown tunnel is left out entirely rather than shown as a sentinel a
     * reader would take for a real id.
     */
    @Test
    public void anUnknownTunnelIsOmitted() {
        assertFalse(OutboundMessageDistributor.distributeLookupLine(true, "ab12cd34", -1).contains("TunnelID"));
    }

    /** <p>Both outcomes are emitted as-is, so each has to fit the house limit. */
    @Test
    public void bothOutcomesStayWithinTheLineLimit() {
        // A real truncated router hash is 6 base64 characters; 8 is the longer
        // lease-set form and still leaves room for the id.
        for (boolean found : new boolean[] {true, false}) {
            String line = OutboundMessageDistributor.distributeLookupLine(found, "abcdefgh", Long.MAX_VALUE);
            assertTrue("line over 100 chars (" + line.length() + "): " + line, line.length() <= 100);
        }
    }
}
