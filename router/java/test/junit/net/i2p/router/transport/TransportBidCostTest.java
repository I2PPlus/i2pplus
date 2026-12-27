package net.i2p.router.transport;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins how {@link TransportManager} words a transport's bid cost for the
 * log, in the row that compares the transports bidding for one message.
 *
 * <p>The bid object has no {@code toString()}, so the row used to print
 * {@code TransportBid@6d06d52c} twice and a bare {@code 999999} where the
 * transport had said it could not deliver at all. A reader comparing two
 * transports cannot act on either, so the sentinel costs are named instead:
 * {@link TransportBid#TRANSIENT_FAIL} is "not available" and a negative cost,
 * which the no-cost constructor leaves behind, is "none".
 *
 * @since 0.9.72+
 */
public class TransportBidCostTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the helper is pure, so nothing is set up.
     */
    public TransportBidCostTest() {}

    /**
     * <p>A real cost carries its unit, because a bare number in a log row is
     * not a measurement.
     */
    @Test
    public void testRealCostCarriesItsUnit() {
        assertEquals("0ms", TransportManager.bidCost(0));
        assertEquals("120ms", TransportManager.bidCost(120));
    }

    /**
     * <p>The sentinel a transport bids when it cannot deliver the message now
     * is named, not printed as 999999, which reads as a very slow transport
     * rather than an unavailable one.
     */
    @Test
    public void testTransientFailIsNamed() {
        assertEquals("not available", TransportManager.bidCost(TransportBid.TRANSIENT_FAIL));
    }

    /**
     * <p>A negative cost is the "no cost yet" value the default constructor
     * leaves behind, so it reads as "none" rather than a negative duration.
     */
    @Test
    public void testNegativeCostIsNone() {
        assertEquals("none", TransportManager.bidCost(-1));
        assertEquals("none", TransportManager.bidCost(Integer.MIN_VALUE));
    }
}
