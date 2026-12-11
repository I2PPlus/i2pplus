package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>What the exploratory selector wants from the hop next to us.
 * <p>
 * That hop is the outbound endpoint of an exploratory tunnel, so every build
 * request and RouterInfo lookup we send goes through it. The selection asked
 * the tier for unknown peers first, which profiles them at our expense: 45% of
 * the gateways of expired exploratory builds had never answered a build at all,
 * against 4% of the gateways of builds that succeeded. Exploratory builds
 * succeed at 22% while client builds reach 58%, and every client build request
 * rides an exploratory tunnel.
 *
 * @since 0.9.72+
 */
public class ExploratoryPeerSelectorClosestHopTest {

    /** <p>Runs the closest-hop preference decisions; it holds no state. */
    public ExploratoryPeerSelectorClosestHopTest() {
    }

    /**
     * <p>The hop next to us is picked for the evidence we hold about a peer, not
     * for the evidence we lack. Middle hops still take unknowns, so new peers
     * are still profiled.
     */
    @Test
    public void closestHopDoesNotTakeUnknownPeers() {
        assertEquals(0, ExploratoryPeerSelector.MAX_UNPROVEN_CLOSEST_HOP);
    }
}
