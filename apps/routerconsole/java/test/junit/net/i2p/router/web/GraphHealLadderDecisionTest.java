package net.i2p.router.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.router.web.GraphGenerator.DriftCause;
import net.i2p.router.web.GraphGenerator.HealAction;
import net.i2p.router.web.GraphGenerator.ReportThrottle;
import org.junit.Test;

/**
 * <p>Tests for the graph heal ladder and the watchdog report that drives it.
 *
 * <p>The incident these pin down froze 25 of 25 graph listeners at the same instant
 * with no warning of any kind, and the console could not say which of three
 * mechanisms did it: the coalesce path stopped, the delivery consumer wedged, or the
 * early return started swallowing every call. They look identical from the listener
 * side, so the ladder's cost ordering and the mechanism classifier are both pure
 * functions that have to be pinned here, away from a router, an RRD file and a clock.
 *
 * @since 0.9.71+
 */
public class GraphHealLadderDecisionTest {

    /**
     * <p>Holds the cases that pin the heal ladder's rung ordering and the watchdog
     * report that names why the ladder is running. Both are static calculations, so
     * the harness needs no router, RRD file or graphing thread.
     */
    public GraphHealLadderDecisionTest() {
    }


    /** <p>Report throttle constants mirroring the generator's. */
    private static final long REPEAT_MS = 120_000L;

    ///////////// chooseHeal

    /**
     * <p>A listener that is mapped, attached, registered and writable with nothing
     * missing needs no action at all. Every other rung is more expensive and none of
     * them is warranted.
     */
    @Test
    public void testHealthyListenerNeedsNothing() {
        assertEquals(HealAction.NONE, GraphGenerator.chooseHeal(true, false, true, true, false));
    }

    /**
     * <p>The cost ordering, cheapest rung last in the list but tried first: a dead
     * listener is rebuilt, a dead handle is merely reopened, and lost steps that the
     * rate still remembers are backfilled rather than rebuilt over.
     */
    @Test
    public void testCheapestApplicableRungWins() {
        // dead handle only
        assertEquals(HealAction.REOPEN, GraphGenerator.chooseHeal(true, false, true, false, false));
        // lost steps only
        assertEquals(HealAction.BACKFILL, GraphGenerator.chooseHeal(true, false, true, true, true));
        // both a dead handle and lost steps: reopening is cheaper and loses nothing,
        // the steps are backfillable again as soon as there is a handle to write them to
        assertEquals(HealAction.REOPEN, GraphGenerator.chooseHeal(true, false, true, false, true));
    }

    /**
     * <p>A listener the map has lost, one whose RRD is closed, and one the Rate no longer
     * points at are all beyond repair in place: only a fresh listener from the same
     * file recovers them, and it preserves the recorded history.
     */
    @Test
    public void testUnusableStatesAllRebuild() {
        // map lost the listener entirely
        assertEquals(HealAction.REBUILD, GraphGenerator.chooseHeal(false, false, false, false, false));
        assertEquals(HealAction.REBUILD, GraphGenerator.chooseHeal(false, true, true, false, false));
        // RRD closed
        assertEquals(HealAction.REBUILD, GraphGenerator.chooseHeal(true, true, true, false, false));
        // attached but orphaned by a newer listener
        assertEquals(HealAction.REBUILD, GraphGenerator.chooseHeal(true, false, false, true, false));
    }

    /**
     * <p>Spec-churn guard. A changed {@code stat.summaries} string re-reads every rate
     * each sync tick, and it must not be able to close and reopen a healthy RRD: a
     * mapped, attached, registered listener can only ever be NONE or BACKFILL, however
     * often the spec string is re-parsed.
     */
    @Test
    public void testSpecChurnCannotRebuildHealthyListener() {
        for (boolean drift : new boolean[] {false, true}) {
            HealAction action = GraphGenerator.chooseHeal(true, false, true, true, drift);
            assertTrue("spec churn must not rebuild a healthy listener, got " + action,
                       action == HealAction.NONE || action == HealAction.BACKFILL);
        }
    }

    /**
     * <p>{@link HealAction#REARM} is in the ladder's shape but is deliberately never
     * returned: a lost registration is repaired by REBUILD, because re-pointing the
     * Rate at a listener another instance may have claimed would start two listeners
     * fighting over one registration. Pinning the absence keeps it from creeping in.
     */
    @Test
    public void testRearmIsNeverChosen() {
        boolean[] flags = {false, true};
        for (boolean mapped : flags) {
            for (boolean detached : flags) {
                for (boolean registered : flags) {
                    for (boolean writable : flags) {
                        for (boolean backfillable : flags) {
                            assertFalse("REARM must never be chosen",
                                        GraphGenerator.chooseHeal(mapped, detached, registered,
                                                                  writable, backfillable)
                                        == HealAction.REARM);
                        }
                    }
                }
            }
        }
    }

    /**
     * <p>{@link GraphGenerator#needsRevive} stays the coarser test it already was, and
     * agrees with the ladder's first rung on every state where a listener exists at
     * all: anything it would rebuild is also something the ladder would rebuild.
     */
    @Test
    public void testNeedsReviveAgreesWithTheLadderFirstRung() {
        assertFalse(GraphGenerator.needsRevive(true, false, true));
        assertEquals(HealAction.NONE, GraphGenerator.chooseHeal(true, false, true, true, false));
        assertTrue(GraphGenerator.needsRevive(true, false, false));
        assertEquals(HealAction.REBUILD, GraphGenerator.chooseHeal(true, false, false, true, false));
    }

    ///////////// backfillWindow

    /**
     * <p>The request is bounded by the drift, so a listener one step behind does not
     * copy a whole ring of samples every tick to find one of them.
     */
    @Test
    public void testBackfillWindowIsBoundedByDrift() {
        assertEquals(1, GraphGenerator.backfillWindow(1));
        assertEquals(2, GraphGenerator.backfillWindow(2));
        assertEquals(8, GraphGenerator.backfillWindow(8));
    }

    /**
     * <p>A listener thousands of steps behind does not ask for a list thousands long.
     * The excess is exactly the part that is permanently gone, so asking for it is
     * pure waste.
     */
    @Test
    public void testBackfillWindowIsCapped() {
        assertEquals(GraphGenerator.MAX_BACKFILL_STEPS, GraphGenerator.backfillWindow(9));
        assertEquals(GraphGenerator.MAX_BACKFILL_STEPS, GraphGenerator.backfillWindow(100_000L));
        assertEquals(8, GraphGenerator.MAX_BACKFILL_STEPS);
    }

    /** <p>Zero drift still yields a valid request rather than an empty window. */
    @Test
    public void testBackfillWindowIsNeverBelowOne() {
        assertEquals(1, GraphGenerator.backfillWindow(0));
        assertEquals(1, GraphGenerator.backfillWindow(-5));
    }

    ///////////// classifyDrift

    /**
     * <p>Samples queuing with the oldest one older than a watchdog tick means the
     * consumer stopped draining. This is the one mechanism that the coalesce counters
     * look completely normal for, which is why it has to be named from the queue's
     * own state rather than inferred.
     */
    @Test
    public void testBackedUpQueueNamesTheConsumer() {
        assertEquals(DriftCause.DELIVERY_BACKED_UP,
                     GraphGenerator.classifyDrift(4, 45_000L, 0, true));
    }

    /**
     * <p>The queue boundary is exclusive at one watchdog period: anything younger than
     * that is ordinary in-flight delivery, since the watchdog reads the counters at an
     * arbitrary point in the period.
     */
    @Test
    public void testQueueLagBoundaryIsExclusive() {
        assertEquals(DriftCause.WRITE_PATH,
                     GraphGenerator.classifyDrift(1, 10_000L, 0, true));
        assertEquals(DriftCause.DELIVERY_BACKED_UP,
                     GraphGenerator.classifyDrift(1, 10_001L, 0, true));
        // an empty queue cannot be backed up however old the last sample was
        assertEquals(DriftCause.WRITE_PATH,
                     GraphGenerator.classifyDrift(0, 600_000L, 0, true));
    }

    /**
     * <p>An overrun means samples were evicted outright, which is the one delivery
     * fault that is unambiguously loss, so it outranks the queue-depth reading.
     */
    @Test
    public void testOverrunOutranksQueueDepth() {
        assertEquals(DriftCause.DELIVERY_OVERRUN,
                     GraphGenerator.classifyDrift(4, 45_000L, 17, true));
    }

    /**
     * <p>No rate coalesced at all: the loss cannot be in delivery or in the write path,
     * because nothing was produced to deliver. This is the mechanism the stalled-graph
     * report could never distinguish from the other two.
     */
    @Test
    public void testStalledCoalesceIsNamed() {
        assertEquals(DriftCause.COALESCING_STOPPED,
                     GraphGenerator.classifyDrift(0, 0, 0, false));
    }

    /**
     * <p>Coalesces are happening, the queue is draining, and steps are still missing: the
     * write path. Named explicitly rather than left to default, because it is the one
     * case where the six counters all look healthy and only the ledger knows.
     */
    @Test
    public void testEverythingHealthyMeansTheWritePath() {
        assertEquals(DriftCause.WRITE_PATH,
                     GraphGenerator.classifyDrift(0, 0, 0, true));
    }

    /** <p>Each mechanism gets its own wording, so the line cannot read as a generic "lost steps". */
    @Test
    public void testEveryMechanismIsNamedDistinctly() {
        String previous = null;
        for (DriftCause cause : DriftCause.values()) {
            String desc = cause.describe();
            assertTrue("mechanism must name itself: " + cause, desc != null && desc.length() > 8);
            assertFalse("a specific mechanism must not reuse the write-path wording: " + cause,
                        cause != DriftCause.WRITE_PATH && desc.equals(DriftCause.WRITE_PATH.describe()));
            assertFalse("mechanism wording must be unique: " + cause, desc.equals(previous));
            previous = desc;
        }
    }

    ///////////// formatLedgerDrift

    /**
     * <p>The whole point of the report: all six StatManager counters are present with
     * words a reader can parse. Without them the next occurrence is another open
     * question, because the console cannot tell a wedged consumer from a rate that
     * stopped coalescing from the coalesce early return.
     */
    @Test
    public void testReportCarriesEveryDiagnosticCounter() {
        String msg = driftLine(7, 12_000L);
        assertTrue(msg, msg.startsWith("RRD ledger drift -> "));
        assertTrue(msg, msg.contains("* Samples evicted: 3"));
        assertTrue(msg, msg.contains("* Samples superseded: 41"));
        assertTrue(msg, msg.contains("* Samples queued: 7"));
        assertTrue(msg, msg.contains("* Oldest queued: 12s"));
        assertTrue(msg, msg.contains("* Backlog collapses: 5"));
        assertTrue(msg, msg.contains("* Coalesce skips: 180"));
    }

    /** <p>The ledger figures are all in the report too, so the loss is quantified. */
    @Test
    public void testReportCarriesTheLedgerFigures() {
        String msg = driftLine(7, 12_000L);
        assertTrue(msg, msg.contains("3 of 25 listeners"));
        assertTrue(msg, msg.contains("* Largest gap: 4 steps"));
        assertTrue(msg, msg.contains("* Steps lost: 2"));
        assertTrue(msg, msg.contains("* Steps backfilled: 1"));
        assertTrue(msg, msg.contains("* Listeners rebuilt: 0"));
        assertTrue(msg, msg.contains("* Listeners reopened: 1"));
        assertTrue(msg, msg.contains("* Steps coalesced: 1800"));
        assertTrue(msg, msg.contains("* Cause: " + DriftCause.DELIVERY_BACKED_UP.describe()));
    }

    /**
     * <p>An empty delivery queue says so. The accessor reports zero for it and a duration
     * formatter renders that as a sample of zero age - the same words a queue that drains
     * instantly writes, and telling those apart is the point of these counters.
     */
    @Test
    public void testAnIdleQueueSaysNone() {
        String msg = GraphGenerator.formatLedgerDrift(37, 1, 1, 98, 0, 0, 0, 3614,
                                                      DriftCause.WRITE_PATH, 0, 0, 0, 0L, 0, 0);
        assertTrue(msg, msg.contains("* Oldest queued: none"));
        assertFalse(msg, msg.contains("0ms"));
    }

    /**
     * <p>Every rendered line sits inside the column, and the report spends no line the
     * segments could not have fitted onto the one above. The fifteen values were one
     * 362-column line on a live router - three and a half pages wide, so the counters
     * past the first screenful could not be read at all, which is the only reason they
     * are in the report.
     */
    @Test
    public void testReportStaysInsideTheColumn() {
        assertPackedInside(driftLine(7, 12_000L), 5);
    }

    /**
     * <p>The same at the widest inputs these counters reach - five-digit listener
     * counts, nine-digit step counts and a three-day-old queued sample. A break counted
     * by hand for the measured figures runs over at these.
     */
    @Test
    public void testWidestReportStaysInsideTheColumn() {
        assertPackedInside(GraphGenerator.formatLedgerDrift(99999, 99999, 999999, 999999, 999999,
                                                            99999, 99999, 999999999,
                                                            DriftCause.DELIVERY_OVERRUN,
                                                            999999, 999999, 99999, THREE_DAYS_MS,
                                                            999999, 999999), 6);
    }

    /** <p>The column an emitted log message may run to, as the logging rules give it. */
    private static final int LINE_LIMIT = 100;

    /** <p>Three days, the oldest queued sample worth pricing - the formatter says `3d`. */
    private static final long THREE_DAYS_MS = 3L * 24 * 60 * 60 * 1000;

    /**
     * <p>Asserts the row holds {@code lines} rendered lines and not one of them runs
     * past the column.
     *
     * @param row the report as written
     * @param lines the rendered lines it must fit in
     */
    private static void assertPackedInside(String row, int lines) {
        String[] rendered = row.split("\n");
        assertEquals(row, lines, rendered.length);
        for (String line : rendered) {
            assertTrue(line + "\nruns " + line.length() + " chars", line.length() <= LINE_LIMIT);
        }
    }

    private static String driftLine(int pending, long oldestPendingMs) {
        return GraphGenerator.formatLedgerDrift(25, 3, 4, 2, 1, 0, 1, 1800,
                                                DriftCause.DELIVERY_BACKED_UP,
                                                3, 41, pending, oldestPendingMs, 5, 180);
    }

    ///////////// ReportThrottle

    /**
     * <p>The first occurrence is never throttled. This is what makes the promise the
     * watchdog exists to keep - the next stall is named within one period - true even
     * though the same report is produced by both the watchdog and the sync task.
     */
    @Test
    public void testFirstReportIsNeverThrottled() {
        ReportThrottle throttle = new ReportThrottle();
        assertTrue(throttle.allow(0, 5, REPEAT_MS));
    }

    /** <p>An unchanged report repeats on the timer rather than every ten seconds. */
    @Test
    public void testUnchangedReportRepeatsOnTheTimer() {
        ReportThrottle throttle = new ReportThrottle();
        assertTrue(throttle.allow(1000, 5, REPEAT_MS));
        assertFalse(throttle.allow(2000, 5, REPEAT_MS));
        assertFalse(throttle.allow(REPEAT_MS + 999, 5, REPEAT_MS));
        assertTrue(throttle.allow(REPEAT_MS + 1000, 5, REPEAT_MS));
    }

    /**
     * <p>A changed report is never delayed, which is the case that matters: a growing
     * backlog or a rising permanent-loss count has to reach the log while it is
     * happening, not up to two minutes after.
     */
    @Test
    public void testChangedReportIsNeverDelayed() {
        ReportThrottle throttle = new ReportThrottle();
        assertTrue(throttle.allow(1000, 5, REPEAT_MS));
        assertTrue(throttle.allow(2000, 6, REPEAT_MS));
        assertFalse(throttle.allow(3000, 6, REPEAT_MS));
        assertTrue(throttle.allow(4000, 7, REPEAT_MS));
    }

    /** <p>Two reports are independent, so a stall and a drift can each be logged once. */
    @Test
    public void testThrottlesAreIndependent() {
        ReportThrottle stall = new ReportThrottle();
        ReportThrottle drift = new ReportThrottle();
        assertTrue(stall.allow(1000, 1, REPEAT_MS));
        assertTrue(drift.allow(1000, 1, REPEAT_MS));
        assertFalse(stall.allow(1001, 1, REPEAT_MS));
        assertFalse(drift.allow(1001, 1, REPEAT_MS));
    }
}
