package net.i2p.router;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The one row that replaces the per-parameter rows for the brakes that refuse a
 * move outright - the dead band and the spent stat window.
 * <p>A live router wrote 749 of those rows in 24 minutes, 21 % of everything it
 * logged, for 64 parameters, and every one of them said the same two things: which
 * brake refused, and that a value did not move. The row here says them once per
 * window, tallies the brakes, and names the parameters a reader would open.
 *
 * @since 0.9.72+
 */
public class TunerHeldChangesRowTest {

    /** <p>A dead band hold, as the Tuner numbers it. */
    private static final int DEAD = Tuner.HOLD_DEADBAND;

    /** <p>A hold on a stat window already acted on, as the Tuner numbers it. */
    private static final int STALE = Tuner.HOLD_STALE_WINDOW;

    /** <p>An order-partner clamp, tallied nowhere in this row. */
    private static final int PAIR = Tuner.HOLD_PAIR_CLAMP;

    /**
     * <p>Runs the cases. The row builder is a static taking the tally as arguments, so
     * no Tuner, parameter or context is needed.
     */
    public TunerHeldChangesRowTest() {
    }

    /** <p>A tally array with the given counts set, all others zero. */
    private static int[] causes(int deadband, int stale) {
        int[] rv = new int[5];
        rv[DEAD] = deadband;
        rv[STALE] = stale;
        return rv;
    }

    /** <p>A per-parameter tally with the given counts set, all others zero. */
    private static int[] holds(int deadband, int stale) {
        return causes(deadband, stale);
    }

    /**
     * <p>The head carries the total over both brakes and the arrow carries what the
     * brakes did; the segments carry the split, so the busiest brake is readable
     * without opening anything.
     */
    @Test
    public void theRowTalliesBothBrakes() {
        String row = Tuner.heldChangesRow(causes(12, 20), new HashMap<String, int[]>(), 3);
        assertTrue(row, row.startsWith("Tuner held 32 parameter changes -> " +
                                      "Brakes kept the values where they were"));
        assertTrue(row, row.contains("Dead band: 12"));
        assertTrue(row, row.contains("Stat window already acted on: 20"));
    }

    /**
     * <p>The order-partner clamp is not in this row - it moves the target rather than
     * refusing to, and it has its own row naming the partner's value - so a tally that
     * counts only clamps writes no row at all.
     */
    @Test
    public void anOrderPartnerClampIsNotCounted() {
        int[] tally = causes(0, 0);
        tally[PAIR] = 9;
        assertEquals(0, Tuner.heldCycles(tally));
    }

    /**
     * <p>The row names the parameters held most, in that order, each with how many
     * cycles held it and which brake did it - the brake is the finding, because the fix
     * differs by brake.
     */
    @Test
    public void theRowNamesTheMostHeldParametersWithTheirBrake() {
        Map<String, int[]> holds = new HashMap<>();
        holds.put("udp.peer.maxRTO", holds(0, 9));
        holds.put("i2ptunnel.server.threads", holds(6, 0));
        holds.put("netdb.searchLimit", holds(1, 1));
        holds.put("streaming.cwin", holds(3, 0));
        String row = Tuner.heldChangesRow(causes(9, 9), holds, 3);
        int first = row.indexOf("udp.peer.maxRTO: held 9 times by a spent stat window");
        int second = row.indexOf("i2ptunnel.server.threads: held 6 times by the dead band");
        int third = row.indexOf("streaming.cwin: held 3 times by the dead band");
        assertTrue("most held first: " + row, first >= 0 && second > first && third > second);
        assertFalse("past the limit the names stop: " + row, row.contains("netdb.searchLimit"));
    }

    /**
     * <p>A tie is broken by name, so the same window writes the same row twice instead
     * of shuffling the names between two otherwise identical rows.
     */
    @Test
    public void aTieIsBrokenByName() {
        Map<String, int[]> holds = new HashMap<>();
        holds.put("zzz.param", holds(4, 0));
        holds.put("aaa.param", holds(4, 0));
        String row = Tuner.heldChangesRow(causes(8, 0), holds, 2);
        assertTrue(row, row.indexOf("aaa.param") < row.indexOf("zzz.param"));
    }

    /**
     * <p>A parameter held by both brakes is reported under the busier one: the row
     * gives one action per name, and two brakes for one parameter turns a finding into
     * a tally.
     */
    @Test
    public void aParameterHeldTwoWaysNamesItsBusiestBrake() {
        assertEquals(DEAD, Tuner.dominantBrake(holds(5, 2)));
        assertEquals(STALE, Tuner.dominantBrake(holds(2, 7)));
        assertEquals(DEAD, Tuner.dominantBrake(holds(3, 3)));
        assertEquals(Tuner.NO_HOLD_REPORTED, Tuner.dominantBrake(holds(0, 0)));
    }

    /**
     * <p>Every line stays inside the log page whatever the parameter names are - the
     * segments break between values, never inside one.
     */
    @Test
    public void everyLineFitsThePage() {
        Map<String, int[]> holds = new HashMap<>();
        holds.put("i2p.tunnel.requestThrottle.sustainedModerateLoadMs", holds(9, 0));
        holds.put("i2p.tunnel.capped.maxOutboundConnectLengthBytes", holds(8, 0));
        holds.put("i2p.router.transport.udp.replyThreshold", holds(7, 0));
        String row = Tuner.heldChangesRow(causes(9, 15), holds, 3);
        String[] lines = row.split("\n");
        assertTrue("the values move down: " + row, lines.length > 1);
        for (String line : lines) {
            assertTrue(line.length() + " chars: " + line, line.length() <= 100);
        }
        assertTrue("the names survive the break: " + row,
                   row.contains("sustainedModerateLoadMs: held 9 times"));
    }

    /**
     * <p>The first window is always due, and after that the interval decides - a
     * reader who turns the Tuner on should see what its brakes are doing without
     * waiting out a whole interval for the first row.
     */
    @Test
    public void theFirstWindowIsAlwaysDue() {
        long interval = 60000L;
        assertTrue(Tuner.holdReportDue(1000L, 0L, interval));
        assertFalse(Tuner.holdReportDue(59000L, 1000L, interval));
        assertTrue(Tuner.holdReportDue(61000L, 1000L, interval));
    }

    /**
     * <p>A window with nothing held writes no row: the brakes are not a heartbeat, and
     * a row that reports zero of everything is clutter.
     */
    @Test
    public void anEmptyTallyHoldsNothing() {
        assertEquals(0, Tuner.heldCycles(causes(0, 0)));
    }
}
