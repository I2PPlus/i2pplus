package net.i2p.router.transport;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests for the refill loop's decision about when the bandwidth status dump is
 * worth writing - the loop runs at the replenish frequency while the rates it
 * reports change only on a config re-read.
 */
public class FIFOBandwidthRefillerStatusTest {

    /**
     * <p>Writes the status cases - there is nothing to hold, since the helper
     * under test is static.
     */
    public FIFOBandwidthRefillerStatusTest() {
    }

    /** <p>The rates as one router held them, in the form the dump builds them. */
    private static final String RATES =
            "Rate in: 117137KB/s * Rate out: 11669KB/s * Burst rate in: 117187KB/s * Burst rate out: 11719KB/s";
    /** <p>The same, with the outbound rate raised. */
    private static final String OTHER_RATES =
            "Rate in: 117137KB/s * Rate out: 23338KB/s * Burst rate in: 117187KB/s * Burst rate out: 23438KB/s";

    /** <p>The first pass has no previous dump to compare against, so it is written. */
    @Test
    public void testFirstPassIsWritten() {
        assertTrue(FIFOBandwidthRefiller.statusChanged(RATES, null, false, false));
    }

    /**
     * <p>The steady state this replaces: the same rates and the same backlog state
     * on every pass, 273,572 times in a 24-minute DEBUG window.
     */
    @Test
    public void testUnchangedStatusIsNotRewritten() {
        assertFalse(FIFOBandwidthRefiller.statusChanged(RATES, RATES, false, false));
    }

    /** <p>A backlog that stays a backlog is one event, not one line per pass. */
    @Test
    public void testSteadyBacklogIsNotRewritten() {
        assertFalse(FIFOBandwidthRefiller.statusChanged(RATES, RATES, true, true));
    }

    /** <p>A re-read config that moved a rate is worth writing. */
    @Test
    public void testChangedRatesAreWritten() {
        assertTrue(FIFOBandwidthRefiller.statusChanged(OTHER_RATES, RATES, false, false));
    }

    /** <p>The allowance falling behind its rate queues senders against it. */
    @Test
    public void testBacklogAppearingIsWritten() {
        assertTrue(FIFOBandwidthRefiller.statusChanged(RATES, RATES, true, false));
    }

    /** <p>The allowance coming back in front of its rate releases them again. */
    @Test
    public void testBacklogClearingIsWritten() {
        assertTrue(FIFOBandwidthRefiller.statusChanged(RATES, RATES, false, true));
    }
}
