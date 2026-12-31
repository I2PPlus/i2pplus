package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.TunnelId;

/**
 * <p>The row written when a peer test cannot start because the NetDB has no RouterInfo
 * for the gateway of our inbound tunnel.
 *
 * <p>The row used to read {@code Gateway to our Inbound tunnel not found -> Probably a
 * dead tunnel}: a hedge instead of a finding, naming neither the tunnel nor its gateway.
 * 36 of these rows in 73 minutes on a live router could not be lined up with the tunnel
 * that had just died, and the two causes it covered - a gateway whose RouterInfo expired,
 * and one the NetDB never held - read identically.
 *
 * @since 0.9.72+
 */
public class PeerTestGatewayRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A gateway identity, in the form the NetDB keys RouterInfos by. */
    private static final Hash GATEWAY = new Hash("01234567890123456789012345678901".getBytes());

    /** <p>An inbound tunnel's receive ID. */
    private static final TunnelId TUNNEL = new TunnelId(1234567890L);

    /**
     * <p>Builds nothing - the row is a static that takes its inputs as arguments.
     */
    public PeerTestGatewayRowTest() {
    }

    /**
     * <p>The gateway is named, in the six-character base64 form a router info is always
     * rendered in: an eight-character base32 string is parsed as a lease set, so a router
     * written that way links to the wrong object.
     */
    @Test
    public void theRowNamesTheGatewayItCouldNotFind() {
        String row = PeerTestJob.noGatewayRow(GATEWAY, TUNNEL);
        String tag = '[' + GATEWAY.toBase64().substring(0, 6) + ']';
        assertTrue("the gateway is on the row: " + row, row.contains("inbound gateway " + tag));
        assertTrue("a router info is never the eight-character base32 form: " + row,
                   !row.contains(GATEWAY.toBase32().substring(0, 8)));
    }

    /**
     * <p>The finding is the missing RouterInfo, not a guess about why it is missing, and
     * the tunnel it belongs to is on the row so the two can be lined up with the tunnel
     * rows.
     */
    @Test
    public void theFindingIsTheMissingLookupNotAGuess() {
        String row = PeerTestJob.noGatewayRow(GATEWAY, TUNNEL);
        assertTrue(row, row.startsWith("Cannot start a peer test -> " +
                                       "No RouterInfo for our inbound gateway"));
        assertTrue("no hedge: " + row, !row.contains("Probably"));
        assertTrue("the tunnel is named: " + row, row.contains("* Tunnel ID: 1234567890"));
    }

    /**
     * <p>One rendered line, one arrow, inside the log page. The row used to spend a
     * second line on the gateway and the tunnel ID, and 36 of them in 73 minutes
     * spent 36 lines of the viewport on a break.
     */
    @Test
    public void theRowFitsTheLogPage() {
        String row = PeerTestJob.noGatewayRow(GATEWAY, TUNNEL);
        assertEquals("one arrow on the row: " + row, row.indexOf("->"), row.lastIndexOf("->"));
        String[] lines = row.split("\n");
        assertEquals(row, 1, lines.length);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}
