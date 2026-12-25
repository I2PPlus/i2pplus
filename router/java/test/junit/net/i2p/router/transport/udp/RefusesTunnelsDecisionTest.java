package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Checks the capability combination that drops an inbound SSU2 session and
 * bans the identity: a floodfill advertising unlimited bandwidth that takes no
 * new tunnels, on the one release that shipped that combination. Dropping the
 * session is right; banning on any other release would cut off a peer whose
 * caps are merely unusual.
 */
public class RefusesTunnelsDecisionTest {

    /**
     * <p>Holds the capability cases - JUnit builds one instance per test method,
     * and the cases read no state from it.
     */
    public RefusesTunnelsDecisionTest() {
    }

    /**
     * <p>G, X and f together on 0.9.67 is the floodfill that answers stores and
     * handshakes and relays nothing, in any cap order and among other caps.
     */
    @Test
    public void testFloodfillRefusingTunnelsAtTheBadVersion() {
        assertTrue(InboundEstablishState2.refusesTunnels("XfG", "0.9.67"));
        assertTrue(InboundEstablishState2.refusesTunnels("GfX", "0.9.67"));
        assertTrue(InboundEstablishState2.refusesTunnels("PRfXG", "0.9.67"));
    }

    /**
     * <p>Any one of the three caps missing is a peer we can use: no G means it
     * builds tunnels, no X means it is bandwidth-capped, no f means it is not a
     * floodfill and its refusal costs us nothing.
     */
    @Test
    public void testAnyCapMissingIsAccepted() {
        assertFalse(InboundEstablishState2.refusesTunnels("Xf", "0.9.67"));
        assertFalse(InboundEstablishState2.refusesTunnels("XG", "0.9.67"));
        assertFalse(InboundEstablishState2.refusesTunnels("fG", "0.9.67"));
        // a lower-case g is not the G capability
        assertFalse(InboundEstablishState2.refusesTunnels("Xfg", "0.9.67"));
    }

    /**
     * <p>The combination is pinned to the release that shipped it. A peer on the
     * next release with the same caps is a deliberate configuration, not the bug,
     * and banning it would cut off a working floodfill.
     */
    @Test
    public void testOtherVersionsAreAccepted() {
        assertFalse(InboundEstablishState2.refusesTunnels("XfG", "0.9.66"));
        assertFalse(InboundEstablishState2.refusesTunnels("XfG", "0.9.68"));
        assertFalse(InboundEstablishState2.refusesTunnels("XfG", "0.9.71"));
    }

    /**
     * <p>A router info with no capability string at all is not a floodfill
     * refusing tunnels - the caps are optional on the wire and must not throw.
     */
    @Test
    public void testNoCapabilitiesIsAccepted() {
        assertFalse(InboundEstablishState2.refusesTunnels(null, "0.9.67"));
        assertFalse(InboundEstablishState2.refusesTunnels("", "0.9.67"));
    }
}
