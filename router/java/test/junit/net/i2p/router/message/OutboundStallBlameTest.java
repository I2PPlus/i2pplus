package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which outbound tunnel a stall verdict condemns.
 *
 * <p>{@code StallRegistry} records that a <b>destination</b> stalled, and the
 * mark stays in effect for the whole 3-minute cooldown. The router used to ask
 * "is this destination marked?" on every send, so the mark also condemned the
 * replacement tunnel the rotation had just chosen: the pair was set aside
 * again, the replacement draw handed back the tunnel blamed a moment earlier,
 * and the pair alternated between the two for the rest of the cooldown - no
 * faster than once per {@code MIN_TUNNEL_USAGE}, which is 5s. Measured on a
 * live router: 33 stall switches for one destination in 19 minutes, with a
 * stalled stream's packets split across both paths.
 *
 * <p>Pins
 * {@link OutboundClientMessageOneShotJob#stallMarkPostdatesSwitch(long, long)}:
 * the verdict applies to the tunnel the pair was riding when the mark was
 * raised, and a mark raised after the switch is a new verdict on the tunnel now
 * in use.
 *
 * @since 0.9.72+
 */
public class OutboundStallBlameTest {

    private static final long COOLDOWN = 3 * 60 * 1000L;
    private static final long MIN_TUNNEL_USAGE = 5 * 1000L;

    /**
     * <p>Builds nothing; the decision under test is static and this class holds no
     * state.
     */
    public OutboundStallBlameTest() {
    }

    /**
     * <p>A mark raised before the pair moved onto this tunnel was acted on by the
     * rotation it caused, so it does not condemn the replacement.
     */
    @Test
    public void testMarkOlderThanSwitchDoesNotBlame() {
        assertFalse("mark raised 65s ago, riding this tunnel for 5s",
                    blames(65_000, 5_000));
        assertFalse("mark 1ms older than the switch",
                    blames(10_001, 10_000));
    }

    /**
     * <p>A mark raised after the pair moved is a fresh verdict: the replacement
     * stopped delivering too, and rotating again is correct.
     */
    @Test
    public void testMarkNewerThanSwitchBlames() {
        assertTrue("mark 1ms newer than the switch",
                   blames(9_999, 10_000));
        assertTrue("mark raised 1min ago, tunnel chosen 2min ago",
                   blames(60_000, 120_000));
    }

    /**
     * <p>The boundary is exclusive: a mark raised in the same instant as the switch
     * cannot have been caused by the tunnel the switch moved us to.
     */
    @Test
    public void testSameInstantDoesNotBlame() {
        assertFalse("mark and switch in the same instant",
                    blames(10_000, 10_000));
    }

    /**
     * <p>No recorded switch time means the pair has ridden this tunnel at least as
     * long as the mark has existed, so the mark blames it.
     */
    @Test
    public void testUnknownSwitchTimeBlames() {
        assertTrue("no switch time recorded",
                   blames(1, Long.MAX_VALUE));
        assertTrue("mark raised this instant",
                   blames(0, Long.MAX_VALUE));
    }

    /**
     * <p>The ping-pong the fix removes: a two-tunnel pool, one mark raised at t=0,
     * the pair rotated onto the other tunnel at t=5s, then one send per second
     * for the rest of the cooldown.
     * <p>Asking only "is this destination marked?" rotates on every send past
     * the 5s hold, the pair alternating between the sick tunnel and its
     * replacement. Asking "does this mark blame the tunnel in use?" rotates once
     * and then holds.
     */
    @Test
    public void testPairHoldsAfterOneRotation() {
        long markTime = 0;
        long switchTime = 5_000;
        int oldRule = 0;
        int newRule = 0;
        for (long now = switchTime + MIN_TUNNEL_USAGE; now <= COOLDOWN; now += 1_000) {
            if (now - markTime < COOLDOWN) {
                oldRule++;
            }
            if (blames(now - markTime, now - switchTime)) {
                newRule++;
            }
        }
        assertTrue("the old rule rotated on every send past the hold", oldRule > 30);
        assertEquals("the mark postdates no switch, so nothing rotates", 0, newRule);
    }

    /**
     * <p>A second stall during the same cooldown must still rotate: the mark is
     * rewritten, postdates the switch, and blames the tunnel now in use. Once
     * that rotation settles, the same mark stops re-rotating the pair.
     */
    @Test
    public void testSecondStallStillRotatesThenHolds() {
        // at t=65s: mark raised at t=60s (5s old), tunnel ridden since t=5s (60s)
        assertTrue("fresh mark blames the tunnel in use",
                   blames(5_000, 60_000));
        // rotated at t=65s; at t=75s the same mark is 15s old, the new tunnel
        // has been ridden for 10s
        assertFalse("the same mark does not condemn the replacement",
                    blames(15_000, 10_000));
    }

    /**
     * <p>Runs the decision under test.
     *
     * @param markAgeMs ms since the destination was marked stalled
     * @param usageAgeMs ms since the pair started riding the tunnel in use
     * @return true when the tunnel in use is the one the stall blames
     */
    private static boolean blames(long markAgeMs, long usageAgeMs) {
        return OutboundClientMessageOneShotJob.stallMarkPostdatesSwitch(markAgeMs, usageAgeMs);
    }
}
