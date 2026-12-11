package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

import net.i2p.data.TunnelId;

/**
 * <p>How the tunnel participants name themselves and the tunnels they hold.
 *
 * <p>A tunnel id is a ten-digit number, and the router wrapped it in square
 * brackets in four places - the endpoint and gateway dumps, the refused-message
 * line, and the line for a message with no matching gateway. Brackets are the one
 * form the console log viewer parses as a hash, so those values read as broken
 * links, and the gateway dump named itself IBGW, an abbreviation a reader with no
 * source open cannot expand.
 *
 * @since 0.9.72+
 */
public class TunnelRoleLabelTest {

    /**
     * <p>Runs the cases. The helpers under test are static and take the id and the
     * counts directly, so no tunnel, gateway or dispatcher is needed.
     */
    public TunnelRoleLabelTest() {
    }

    /** <p>A tunnel id at the top of the range, so the width is the real one. */
    private static final long TUNNEL = TunnelId.MAX_ID_VALUE;

    /**
     * <p>The outbound endpoint names its role in words and its tunnel as a value,
     * with no brackets and no camel-cased single word.
     */
    @Test
    public void theEndpointLabelNamesTheRoleInWords() {
        String s = OutboundTunnelEndpoint.endpointLabel(TUNNEL);
        assertEquals("Outbound Endpoint Tunnel: " + TUNNEL, s);
        assertFalse(s, s.contains("OutboundEndpoint"));
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
    }

    /**
     * <p>The inbound gateway spells out the role instead of writing IBGW.
     */
    @Test
    public void theGatewayLabelSpellsOutTheAbbreviation() {
        String s = ThrottledPumpedTunnelGateway.gatewayLabel(TUNNEL);
        assertEquals("Inbound Gateway Tunnel: " + TUNNEL, s);
        assertFalse(s, s.contains("IBGW"));
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
    }

    /**
     * <p>The refusal reason sits after the arrow, where the reader looks for the
     * finding, and the tunnel id is a segment rather than a bracketed value.
     */
    @Test
    public void theRefusalLinePointsAtTheReason() {
        String s = TunnelDispatcher.gatewayRejectedLine(TUNNEL);
        assertTrue(s, s.contains(" -> Queue full or throttled * Tunnel: " + TUNNEL));
        assertEquals(s, 1, s.split("->", -1).length - 1);
        assertFalse(s, s.endsWith("->"));
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
        assertTrue("line is " + s.length() + " chars", s.length() <= 100);
    }

    /**
     * <p>The no-matching-gateway line names the tunnel, the gateway count, and at
     * debug the ids that are registered - the comparison that tells a reader
     * whether the tunnel expired or never existed.
     */
    @Test
    public void theNoGatewayLineCarriesTheCounts() {
        String s = TunnelDispatcher.noMatchingGatewayLine(7L, 3,
                                                          Arrays.asList(new TunnelId(1L), new TunnelId(2L)));
        String[] parts = s.split("\n");
        assertEquals(s, 3, parts.length);
        assertTrue(parts[0], parts[0].startsWith("No matching outbound tunnel -> Dropping the message"));
        assertTrue(parts[1], parts[1].startsWith("* Tunnel: 7 * Gateways: 3"));
        assertTrue(parts[2], parts[2].equals("* Registered: 1 2"));
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
    }

    /**
     * <p>Without the debug ids the line is two lines and carries no empty segment
     * and no trailing separator.
     */
    @Test
    public void theNoGatewayLineOmitsTheIdsWhenNotAsked() {
        String s = TunnelDispatcher.noMatchingGatewayLine(7L, 0, null);
        assertEquals(s, 2, s.split("\n").length);
        assertTrue(s, s.contains("* Gateways: 0"));
        assertFalse(s, s.contains("Registered"));
        assertFalse("trailing space: " + s, s.endsWith(" "));
    }

    /**
     * <p>Every emitted line of the new forms fits the log budget, and none of them
     * leaves an arrow dangling at the end of a line.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String[] lines = {TunnelDispatcher.gatewayRejectedLine(TUNNEL),
                          TunnelDispatcher.noMatchingGatewayLine(TUNNEL, 12,
                                                                 Arrays.asList(new TunnelId(TUNNEL),
                                                                               new TunnelId(TUNNEL - 1)))};
        for (String line : lines) {
            for (String part : line.split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse(part, part.endsWith("->"));
            }
        }
    }
}
