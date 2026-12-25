package net.i2p.router.transport.ntcp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

import net.i2p.util.RandomSource;

/**
 * <p>
 * Unit tests for {@link EventPumper#evaluateInboundFlood(long, int, int, long, int, int, RandomSource)},
 * the pure decision half of the inbound flood throttle. Pins the exact arithmetic so
 * the reasoning that underlies it (accept-rate spike over baseline, warmed-up period,
 * two-thirds connection ceiling) cannot be broken accidentally, and pins the ramp: a
 * spike just past the gate is dropped once in a while, the verdict reports the chance
 * of getting through, and only a spike well past the gate is a certain drop that skips
 * the random draw.
 *
 * @since 0.9.71+
 */
public class InboundFloodDecisionTest {

    /**
     * <p>Holds the throttle cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public InboundFloodDecisionTest() {
    }

    /** <p>60s into a rate period: currentTime == lastPeriod, rates are easy to reason about. */
    private static final long NOW = 60 * 1000L;

    private static final int MAX_CONNECTIONS = 100;
    private static final int TWO_THIRDS = MAX_CONNECTIONS * 2 / 3;

    /**
     * <p>A random source that always returns a fixed value from {@code nextInt(int)}
     * and counts invocations, so tests can assert whether the probabilistic
     * branch was ever reached.
     */
    private static final class ScriptedRandom extends RandomSource {
        private final int _result;
        private int _calls;
        ScriptedRandom(int result) {
            super(net.i2p.I2PAppContext.getGlobalContext());
            _result = result;
        }
        @Override public int nextInt(int n) { _calls++; return _result; }
        int calls() { return _calls; }
    }

    /**
     * <p>No current-period activity means the "current - last" subtraction allows
     * everything, regardless of the stale-event totals.
     */
    @Test
    public void testNoCurrentActivityAllowed() {
        EventPumper.InboundFloodDecision d = EventPumper.evaluateInboundFlood(NOW, 0, 100, 0,
                                                                  MAX_CONNECTIONS, 50, new ScriptedRandom(0));
        assertFalse(d.isDrop());
        assertSame(EventPumper.InboundFloodDecision.ALLOW, d);
    }

    /**
     * <p>The accept rate is meaningless in the first seconds after a period rollover,
     * so the throttle is always disengaged during warmup.
     */
    @Test
    public void testWarmupPeriodAllowed() {
        EventPumper.InboundFloodDecision d = EventPumper.evaluateInboundFlood(1000, 5000, 100, 0,
                                                                  MAX_CONNECTIONS, 100, new ScriptedRandom(0));
        assertFalse(d.isDrop());
    }

    /**
     * <p>Current rate at or near the baseline never trips the flood gate, even when
     * the router is at its connection ceiling.
     */
    @Test
    public void testBaselineRateAllowed() {
        // currentRate = 90/60s = 1.5/s vs gate of 5/3 * 1.05 * (100/60s) = 2.9/s
        EventPumper.InboundFloodDecision d = EventPumper.evaluateInboundFlood(NOW, 90, 100, 0,
                                                                  MAX_CONNECTIONS, 100, new ScriptedRandom(0));
        assertFalse(d.isDrop());
    }

    /**
     * <p>A huge accept-rate spike is still allowed while the router is below
     * two-thirds of its connection ceiling - load is the second gate.
     */
    @Test
    public void testBelowConnectionCeilingAllowed() {
        EventPumper.InboundFloodDecision d = EventPumper.evaluateInboundFlood(NOW, 10000, 100, 0,
                                                                  MAX_CONNECTIONS, TWO_THIRDS, new ScriptedRandom(0));
        assertFalse(d.isDrop());
    }

    /**
     * <p>Once the gate opens on a spike well past it, rejection is certain: the drop
     * weight saturates far above the 128 ceiling, so the random draw is never
     * consumed and the verdict reports a 0% chance of getting through, along with the
     * numbers used in the log row.
     */
    @Test
    public void testFloodDropDeterministic() {
        ScriptedRandom never = new ScriptedRandom(0);
        EventPumper.InboundFloodDecision d = EventPumper.evaluateInboundFlood(NOW, 10000, 100, 0,
                                                                  MAX_CONNECTIONS, MAX_CONNECTIONS, never);
        assertTrue(d.isDrop());
        assertEquals(0, d.getPercent());
        assertEquals(100, d.getLastConnections());
        assertEquals(10000, d.getCurrentConnectionsPerMinute());
        assertEquals("nextInt() must not be consulted once the drop weight saturates", 0, never.calls());

        // A different random draw must not change the outcome.
        ScriptedRandom always = new ScriptedRandom(999);
        EventPumper.InboundFloodDecision d2 = EventPumper.evaluateInboundFlood(NOW, 10000, 100, 0,
                                                                   MAX_CONNECTIONS, MAX_CONNECTIONS, always);
        assertTrue(d2.isDrop());
        assertEquals(0, always.calls());
    }

    /**
     * <p>The previous-period baseline is floored at 15 events; a drop must report
     * the floored value (used in the warn log), never the raw sub-floor count.
     */
    @Test
    public void testLastEventFloorApplied() {
        // rawLast = 10 -> floored to 15; current = 10000 + 10 - 15 = 9995
        EventPumper.InboundFloodDecision d = EventPumper.evaluateInboundFlood(NOW, 10000, 10, 0,
                                                                  MAX_CONNECTIONS, MAX_CONNECTIONS, new ScriptedRandom(0));
        assertTrue(d.isDrop());
        assertEquals(15, d.getLastConnections());
        assertEquals(9995, d.getCurrentConnectionsPerMinute());
    }

    /**
     * <p>The floor is symmetric: a sub-floor last period makes "current" shrink by
     * the deficit, so small totals can legitimately read as zero activity.
     * rawCurrent=5, rawLast=10 -&gt; last=15, current=0 -&gt; allowed.
     */
    @Test
    public void testLastEventFloorSubtractionShrinksCurrent() {
        EventPumper.InboundFloodDecision d = EventPumper.evaluateInboundFlood(NOW, 5, 10, 0,
                                                                  MAX_CONNECTIONS, MAX_CONNECTIONS, new ScriptedRandom(0));
        assertFalse(d.isDrop());
        assertSame(EventPumper.InboundFloodDecision.ALLOW, d);
    }

    /**
     * <p>The connection count no longer scales the flood gate. Leaving room for
     * outbound is decided once, by the accept gate refusing above
     * {@code INBOUND_CAPACITY_PCT}, so a spike is judged on the same arithmetic
     * whether the transport is at two-thirds of its ceiling or at the ceiling.
     */
    @Test
    public void testSpikeAtTheCeilingIsDroppedLikeAnySpike() {
        // currentRate = 2/s, gate = 5/3 * 1.05 * (100/60s) = 2.78/s -> below the gate
        // on rate alone, so being at the ceiling must not drop it by itself
        EventPumper.InboundFloodDecision low = EventPumper.evaluateInboundFlood(NOW, 120, 100, 0,
                                                                    MAX_CONNECTIONS, MAX_CONNECTIONS, new ScriptedRandom(0));
        assertFalse(low.isDrop());
        // ...but a real spike is rejected identically to the spare-capacity case.
        EventPumper.InboundFloodDecision high = EventPumper.evaluateInboundFlood(NOW, 10000, 100, 0,
                                                                     MAX_CONNECTIONS, MAX_CONNECTIONS, new ScriptedRandom(0));
        assertTrue(high.isDrop());
        assertEquals(0, high.getPercent());
    }

    /**
     * <p>A spike that only just clears the gate sits inside the ramp, where the draw
     * decides and the verdict reports the chance of getting through. The gate is
     * 175 connections per minute and this spike is 197, an eighth past it, so the drop
     * weight is 64 of 128: a draw below it drops, a draw at or above it keeps, and the
     * log reports a 50% chance rather than the 0% of a saturated drop.
     */
    @Test
    public void testRampJustPastTheGateIsProbabilistic() {
        EventPumper.InboundFloodDecision keep = EventPumper.evaluateInboundFlood(NOW, 197, 100, 0,
                                                                    MAX_CONNECTIONS, MAX_CONNECTIONS,
                                                                    new ScriptedRandom(64));
        assertFalse(keep.isDrop());
        assertSame(EventPumper.InboundFloodDecision.ALLOW, keep);

        EventPumper.InboundFloodDecision drop = EventPumper.evaluateInboundFlood(NOW, 197, 100, 0,
                                                                    MAX_CONNECTIONS, MAX_CONNECTIONS,
                                                                    new ScriptedRandom(63));
        assertTrue(drop.isDrop());
        assertEquals(50, drop.getPercent());
    }

    /**
     * <p>The ramp tops out a quarter past the gate: at 219 per minute against a gate
     * of 175 every connection is refused, the draw is not consulted, and the verdict
     * says so with a 0% chance instead of rounding a small one down to it.
     */
    @Test
    public void testRampTopsOutAtATotalDrop() {
        ScriptedRandom draw = new ScriptedRandom(0);
        EventPumper.InboundFloodDecision d = EventPumper.evaluateInboundFlood(NOW, 219, 100, 0,
                                                                  MAX_CONNECTIONS, MAX_CONNECTIONS, draw);
        assertTrue(d.isDrop());
        assertEquals(0, d.getPercent());
        assertEquals("a total drop must not spend a random number", 0, draw.calls());
    }
}
