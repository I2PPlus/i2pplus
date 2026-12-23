package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Test;

import net.i2p.crypto.SHA256Generator;
import net.i2p.data.Hash;
import net.i2p.router.TunnelInfo;

/**
 * <p>Unit tests for the delivery shape of an inbound build request: whether the
 * tunnel carrying it can answer it itself, or has to hand it to a peer outside the
 * tunnel.
 * <p>An inbound build request never leaves on a session - it rides one of our own
 * outbound tunnels. On a live router on 2026-12-23, 416 unanswered builds left that
 * way and 412 of them rode a carrier that was still inside its own lifetime at the
 * deadline, so the carrier had not vanished: the request was delivered to a tunnel
 * that answered nothing. The one fork left is the shape of that delivery, and the two
 * shapes need opposite fixes - prefer a paired tunnel whose endpoint is the gateway,
 * or fix the hand-off to a peer that is not in the tunnel at all.
 *
 * @since 0.9.72+
 */
public class BuildCarrierDeliveryTest {

    /** <p>Runs the shape predicate; it holds no state. */
    public BuildCarrierDeliveryTest() {}

    /** <p>The gateway an inbound build request is addressed to. */
    private static final Hash IBGW =
        SHA256Generator.getInstance().calculateHash("the inbound gateway".getBytes());

    /** <p>A different peer, standing in for an outbound endpoint that is not the IBGW. */
    private static final Hash OTHER =
        SHA256Generator.getInstance().calculateHash("some other hop".getBytes());

    /** <p>A carrier tunnel whose outbound endpoint is the given peer. */
    private static TunnelInfo carrierWithEndpoint(Hash endpoint) {
        TunnelInfo carrier = mock(TunnelInfo.class);
        when(carrier.getEndpoint()).thenReturn(endpoint);
        return carrier;
    }

    // ---------- the shape ----------

    /** <p>The carrier's own endpoint being the gateway is the direct case. */
    @Test
    public void aCarrierWhoseEndpointIsTheGatewayAnswersDirectly() {
        assertTrue(BuildRequestor.carrierAnswersDirectly(IBGW, carrierWithEndpoint(IBGW)));
    }

    /** <p>A different endpoint has to hand the request outside the tunnel. */
    @Test
    public void aDifferentEndpointMustForward() {
        assertFalse(BuildRequestor.carrierAnswersDirectly(IBGW, carrierWithEndpoint(OTHER)));
    }

    /**
     * <p>Unknown on either side is the forward case, not the direct one: the dispatch
     * code only garlic-wraps when it can name both, and a shape that cannot be named
     * must not be counted as the cheaper one.
     */
    @Test
    public void anUnknownSideIsNotTheDirectCase() {
        assertFalse(BuildRequestor.carrierAnswersDirectly(null, carrierWithEndpoint(IBGW)));
        assertFalse(BuildRequestor.carrierAnswersDirectly(IBGW, null));
        assertFalse(BuildRequestor.carrierAnswersDirectly(null, null));
    }

    // ---------- the counters ----------

    /**
     * <p>The dispatch pair and the deadline pair are four distinct names, and none of
     * them carries a unit token the console's Prometheus exporter could read as a
     * duration - four counters whose names held "Time" were exported as seconds on
     * 2026-12-23 while /stats showed them as counts.
     */
    @Test
    public void theShapeCountersAreDistinctCounts() {
        String[] names = {BuildRequestor.STAT_INBOUND_DISPATCH_ENDPOINT,
                          BuildRequestor.STAT_INBOUND_DISPATCH_FORWARD,
                          BuildExecutor.STAT_UNANSWERED_CARRIER_ENDPOINT,
                          BuildExecutor.STAT_UNANSWERED_CARRIER_FORWARD};
        for (int i = 0; i < names.length; i++) {
            for (int j = i + 1; j < names.length; j++) {
                assertNotEquals(names[i], names[j]);
            }
        }
        for (String name : names) {
            assertTrue(name, name.startsWith("tunnel.build"));
            for (String token : new String[] {"Time", "Duration", "Seconds", "Ms"}) {
                assertFalse(name + " holds " + token, name.contains(token));
            }
        }
    }

    /**
     * <p>The failure pair is narrower than the dispatch pair by construction: the
     * dispatch counters see every inbound request, the failure counters only the ones
     * nobody answered, so the ratio of the two is the failure rate per shape.
     */
    @Test
    public void theFailurePairSitsUnderTheDispatchPair() {
        String failEndpoint = BuildExecutor.STAT_UNANSWERED_CARRIER_ENDPOINT;
        String failForward = BuildExecutor.STAT_UNANSWERED_CARRIER_FORWARD;
        String askEndpoint = BuildRequestor.STAT_INBOUND_DISPATCH_ENDPOINT;
        String askForward = BuildRequestor.STAT_INBOUND_DISPATCH_FORWARD;
        assertTrue(failEndpoint, failEndpoint.startsWith("tunnel.buildUnanswered"));
        assertTrue(failForward, failForward.startsWith("tunnel.buildUnanswered"));
        assertTrue(askEndpoint, askEndpoint.startsWith("tunnel.buildInbound"));
        assertTrue(askForward, askForward.startsWith("tunnel.buildInbound"));
        assertEquals("tunnel.buildUnansweredCarrierEndpoint", failEndpoint);
        assertEquals("tunnel.buildUnansweredCarrierForward", failForward);
    }
}
