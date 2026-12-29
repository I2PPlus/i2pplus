package net.i2p.router;

import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * <p>Which counter a Tuner brake's holds are recorded under.
 *
 * <p>The Tuner writes a row for a brake only while {@code Tuner} is at DEBUG, and it
 * deduplicates a hold whose ask and value have not changed, so the rows cannot say how
 * much of a tuning cycle ends in a brake - the question the dead band, the spent stat
 * window and the reversal gate are there to answer. Each one counts its cycles into a
 * stat instead, and a single shared counter would say which brake is busiest while
 * hiding what to do about it: a band to widen, a ladder to slow, or a pair to move are
 * three different fixes.
 *
 * @since 0.9.72+
 */
public class TunerHoldStatTest {

    /**
     * <p>Runs the cases. The mapping is a static with no state, so no Tuner,
     * parameter or stat manager is needed.
     */
    public TunerHoldStatTest() {
    }

    /**
     * <p>Every brake that can hold a target names its own counter, under the same
     * prefix, so a reader of the metrics dump can pull the four beside each other.
     */
    @Test
    public void eachBrakeNamesItsOwnCounter() {
        for (int kind : new int[] {Tuner.HOLD_PAIR_CLAMP, Tuner.HOLD_DEADBAND,
                                   Tuner.HOLD_STALE_WINDOW}) {
            String stat = Tuner.holdStat(kind);
            assertNotNull("no counter for brake " + kind, stat);
            assertTrue(stat + " is not under the tuner prefix: " + stat,
                       stat.startsWith("tuner."));
        }
        assertEquals(Tuner.PARAM_HELD_PAIR_STAT, Tuner.holdStat(Tuner.HOLD_PAIR_CLAMP));
        assertEquals(Tuner.PARAM_HELD_DEADBAND_STAT, Tuner.holdStat(Tuner.HOLD_DEADBAND));
        assertEquals(Tuner.PARAM_HELD_STALE_STAT, Tuner.holdStat(Tuner.HOLD_STALE_WINDOW));
    }

    /**
     * <p>Four distinct names, and none of them a name the Tuner already counts under -
     * a collision would fold two findings into one series and read as a clean tree.
     */
    @Test
    public void theCountersDoNotCollide() {
        Set<String> names = new HashSet<>();
        names.add(Tuner.holdStat(Tuner.HOLD_PAIR_CLAMP));
        names.add(Tuner.holdStat(Tuner.HOLD_DEADBAND));
        names.add(Tuner.holdStat(Tuner.HOLD_STALE_WINDOW));
        names.add(Tuner.PARAM_HELD_REVERSAL_STAT);
        names.add(Tuner.PARAM_APPLIED_STAT);
        names.add(Tuner.PARAM_UNANSWERED_STAT);
        assertEquals("one name per finding: " + names, 6, names.size());
        for (String name : names) {
            assertTrue(name + " is already a Tuner stat: " + name,
                       !name.equals(Tuner.PARAM_PINNED_STAT) &&
                       !name.equals(Tuner.PARAM_BLIND_STAT) &&
                       !name.equals(Tuner.PARAM_WINDOW_REUSE_STAT));
        }
    }

    /**
     * <p>A kind that names no brake has no counter. {@link Tuner#NO_HOLD_REPORTED} is
     * the "no hold yet" marker, not a brake, and counting it would put a series on the
     * metrics page that is always zero.
     */
    @Test
    public void noBrakeNamesNoCounter() {
        assertNull(Tuner.holdStat(Tuner.NO_HOLD_REPORTED));
        assertNull(Tuner.holdStat(-1));
        assertNull(Tuner.holdStat(99));
    }
}
