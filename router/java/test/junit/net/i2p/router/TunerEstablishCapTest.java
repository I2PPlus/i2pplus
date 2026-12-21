package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether the concurrent-handshake cap is the constraint, and what happens when
 * it never was.
 *
 * <p>The rule that tunes {@code i2np.udp.maxConcurrentEstablish} raised the cap on
 * three signals: a refusal at the cap, a queue behind a pending handshake, and any
 * send failure. The third is true on essentially every busy router, and a fourth
 * branch grew the cap "for spikes" whenever nothing else applied. On a measured
 * router the value sat at the band ceiling of 1,024 - up from a default of 32 - while
 * {@code udp.establishRejected} and {@code udp.establishOverflow} had both recorded
 * zero events since boot: nothing had ever been refused, so the cap had never been
 * the constraint and the number described nothing.
 *
 * <p>A raise now needs a refusal, and a run of windows without one walks the cap back
 * to the shipped default. Both helpers are pure, so no router is required.
 *
 * @since 0.9.72+
 */
public class TunerEstablishCapTest {

    /** <p>Runs the cap cases; it holds no state. */
    public TunerEstablishCapTest() {}

    /** <p>The shipped default this parameter is tuned from, handshakes. */
    private static final int DEFAULT_CAP = 32;

    /** <p>The band ceiling a measured router was parked at, handshakes. */
    private static final int LIVE_CAP = 1024;

    /** <p>One tuning step for this parameter, handshakes. */
    private static final int STEP = 32;

    /**
     * <p>Only a refusal or a queue says the cap stopped something. Both counters
     * being zero is the state this router has been in since boot, and it is not
     * evidence for a bigger cap.
     */
    @Test
    public void onlyARefusalOrAQueueSaysTheCapBinds() {
        assertTrue(Tuner.establishCapBinds(1, 0));
        assertTrue(Tuner.establishCapBinds(0, 1));
        assertTrue(Tuner.establishCapBinds(3, 7));
        assertFalse(Tuner.establishCapBinds(0, 0));
    }

    /**
     * <p>An unmeasured side is not a refusal. A minute with no events reads NaN, and
     * treating NaN as "not binding" is what lets the decay run on a quiet router;
     * treating it as binding would freeze the cap wherever it stands forever, which
     * is the state this change removes.
     */
    @Test
    public void anUnmeasuredCounterIsNotARefusal() {
        assertFalse(Tuner.establishCapBinds(Double.NaN, Double.NaN));
        assertFalse(Tuner.establishCapBinds(Double.NaN, 0));
        assertFalse(Tuner.establishCapBinds(0, Double.NaN));
        // one measured refusal is enough, whatever the other side says
        assertTrue(Tuner.establishCapBinds(Double.NaN, 2));
        assertTrue(Tuner.establishCapBinds(2, Double.NaN));
    }

    /**
     * <p>The decay is bounded by the shipped default, not by the parameter minimum:
     * below the default the router runs fewer concurrent handshakes than the
     * operator configured, and only a refusal earns a change from that.
     */
    @Test
    public void theDecayStopsAtTheDefault() {
        assertEquals(992, Tuner.establishCapDecay(LIVE_CAP, DEFAULT_CAP, STEP));
        // one step below the default is the last step
        assertEquals(DEFAULT_CAP, Tuner.establishCapDecay(48, DEFAULT_CAP, STEP));
        assertEquals(DEFAULT_CAP, Tuner.establishCapDecay(DEFAULT_CAP, DEFAULT_CAP, STEP));
        // already under the default: nothing to give back
        assertEquals(16, Tuner.establishCapDecay(16, DEFAULT_CAP, STEP));
    }

    /**
     * <p>A zero or negative step cannot stall the decay into an endless loop, and
     * cannot push the cap up either.
     */
    @Test
    public void aStepThatIsNotPositiveChangesNothing() {
        assertEquals(LIVE_CAP, Tuner.establishCapDecay(LIVE_CAP, DEFAULT_CAP, 0));
        assertEquals(LIVE_CAP, Tuner.establishCapDecay(LIVE_CAP, DEFAULT_CAP, -32));
    }

    /**
     * <p>The live unwind, as arithmetic: from the band ceiling the cap walks back to
     * the default in (1,024 - 32) / 32 = 31 decay steps, and the confirmation window
     * holds it for the first six windows so one quiet minute cannot start it. The
     * whole climb that produced 1,024 was speculative; the unwind is bounded and
     * stops at the configured value.
     */
    @Test
    public void theUnwindIsBoundedAndHoldsForTheConfirmationWindows() {
        assertTrue(Tuner.ESTABLISH_UNREACHED_CONFIRM_WINDOWS > 1);
        int cap = LIVE_CAP;
        int steps = 0;
        while (cap > DEFAULT_CAP) {
            int next = Tuner.establishCapDecay(cap, DEFAULT_CAP, STEP);
            assertTrue("the decay must make progress from " + cap, next < cap);
            cap = next;
            steps++;
        }
        assertEquals(31, steps);
        assertEquals(DEFAULT_CAP, cap);
    }
}
