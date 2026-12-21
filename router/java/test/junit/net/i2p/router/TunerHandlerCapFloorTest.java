package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How far a handler-thread cap may be reclaimed, and which branch says why it moved.
 * <p>
 * Both handler-thread parameters are memory caps: the ceiling on threads the max heap
 * can host. A live router had driven the summed cap to 4 and the per-tunnel cap to 4
 * against shipped defaults of 96 and 384, because every quiet pass asked for a reclaim
 * and nothing bounded it. That is not free, either way round: an idle handler pool holds
 * no threads at all (its core threads expire on the 30s keepalive), so a cap above what
 * the tunnels use costs nothing, while a cap below it resizes the live pools downward
 * and removes threads from the tunnels that are running. The measured result was the
 * cap oscillating 2 to 14 to 13 and 33 to 29 while a burst queued behind four handler
 * threads and the growth branch walked the cap back up one pass per 15s.
 * <p>
 * The floor is what the live pools are already sized at - the point below which a
 * reclaim stops being a number change and becomes a thread removal.
 *
 * @since 0.9.72+
 */
public class TunerHandlerCapFloorTest {

    private static final int MIN = 2;
    private static final int HEAP = 2048;

    /** <p>Runs the cases; the helpers under test are static and hold nothing.</p> */
    public TunerHandlerCapFloorTest() {
    }

    /**
     * <p>A quiet queue cannot take the cap below the capacity the live pools already
     * hold: that is the value at which lowering it starts resizing pools downward.
     */
    @Test
    public void theFloorIsWhatTheLivePoolsHold() {
        assertEquals(16, Tuner.handlerCapFloor(MIN, HEAP, 16));
        assertEquals(384, Tuner.handlerCapFloor(MIN, HEAP, 384));
    }

    /**
     * <p>The floor cannot exceed the heap ceiling, and an unreadable pool state
     * (the reflector's -1 when i2ptunnel is not installed) leaves the parameter's own
     * floor alone rather than inventing one.
     */
    @Test
    public void theFloorStaysInsideTheBand() {
        assertEquals(HEAP, Tuner.handlerCapFloor(MIN, HEAP, 4096));
        assertEquals(MIN, Tuner.handlerCapFloor(MIN, HEAP, 0));
        assertEquals(MIN, Tuner.handlerCapFloor(MIN, HEAP, -1));
    }

    /**
     * <p>The measured walk: the summed cap at 33 with four pools holding 16 threads in
     * total, an empty queue and no blocked handler. The reclaim branch still fires, but
     * the value stops at 16 instead of walking to 2.
     */
    @Test
    public void aQuietRouterStopsReclaimingAtTheLiveCapacity() {
        int floor = Tuner.handlerCapFloor(MIN, HEAP, 16);
        int value = 33;
        for (int pass = 0; pass < 40; pass++) {
            Tuner.HandlerCap d = Tuner.handlerCapDecision(value, floor, HEAP,
                                                          0,     // queue empty
                                                          0,     // nothing busy
                                                          0,     // no handler blocked
                                                          20,    // no CPU pressure
                                                          Double.NaN);
            value = Tuner.handlerCapTarget(d.target, HEAP, floor);
        }
        assertEquals("held at the live capacity, not the parameter floor", 16, value);
    }

    /**
     * <p>A reclaim is still allowed while the cap sits above what the pools hold - the
     * cap is inert up there, and a heap budget that has fallen must be able to pull it
     * down.
     */
    @Test
    public void anInertCapIsStillReclaimable() {
        int floor = Tuner.handlerCapFloor(MIN, HEAP, 16);
        Tuner.HandlerCap d = Tuner.handlerCapDecision(1024, floor, HEAP, 0, 0, 0, 20, Double.NaN);
        assertEquals("Reclaiming an idle pool", d.branch);
        assertEquals(896, Tuner.handlerCapTarget(d.target, HEAP, floor));
    }

    /**
     * <p>The heap ceiling wins over the load policy: a cap the max heap cannot host is
     * applied at the heap figure however badly the queue wants more.
     */
    @Test
    public void theHeapCeilingBoundsEveryMove() {
        assertEquals(HEAP, Tuner.handlerCapTarget(50_000, HEAP, 16));
        assertEquals(512, Tuner.handlerCapTarget(50_000, 512, 16));
    }

    /**
     * <p>A floor that has risen past the running value
     * (the pools grew while the cap was held low) lifts the cap back to the floor
     * instead of leaving it under the pools it is supposed to bound.
     */
    @Test
    public void aFloorAboveTheValueLiftsTheValue() {
        assertEquals(64, Tuner.handlerCapTarget(4, 2048, 64));
    }

    /**
     * <p>Each branch of the policy is named, so the change row can say which one fired
     * instead of leaving the reader to re-derive it from the readings.
     */
    @Test
    public void everyBranchNamesItself() {
        assertEquals("Connect 10s+ backlog",
                     Tuner.handlerCapDecision(100, MIN, HEAP, 60, 0, 11_000, 20,
                                              Double.NaN).branch);
        assertEquals("Handlers saturated",
                     Tuner.handlerCapDecision(100, MIN, HEAP, 60, 95, 100, 20, Double.NaN).branch);
        assertEquals("Handlers saturated",
                     Tuner.handlerCapDecision(100, MIN, HEAP, 60, 95, 100, 20, 80).branch);
        assertEquals("Queue outruns the cap",
                     Tuner.handlerCapDecision(100, MIN, HEAP, 150, 0, 0, 20, Double.NaN).branch);
        assertEquals("Slow connect backlog",
                     Tuner.handlerCapDecision(100, MIN, HEAP, 60, 0, 3_000, 20, Double.NaN).branch);
        assertEquals("Backlog above the floor",
                     Tuner.handlerCapDecision(100, MIN, HEAP, 60, 0, 0, 20, Double.NaN).branch);
        assertEquals("Reclaiming an idle pool",
                     Tuner.handlerCapDecision(100, MIN, HEAP, 1, 0, 0, 20, Double.NaN).branch);
        assertEquals("No load signal",
                     Tuner.handlerCapDecision(100, MIN, HEAP, 6, 0, 0, 20, Double.NaN).branch);
    }

    /**
     * <p>Nothing waits for a thread, so the cap is not what is holding the service:
     * a connect that takes eleven seconds, or a connection that simply ran long, does
     * not buy threads on its own. This is the live case - the summed cap grew 13 times
     * in 46 minutes on a handler-time reading with a queue depth of 0 and 3 handlers
     * busy, because that stat is one sample per connection taken when the connection
     * finishes and so reports whatever a keep-alive client happened to be doing.
     */
    @Test
    public void aStuckConnectWithNothingWaitingDoesNotGrowTheCap() {
        Tuner.HandlerCap held = Tuner.handlerCapDecision(100, MIN, HEAP, 0, 3, 11_000,
                                                         20, Double.NaN);
        assertEquals("No load signal", held.branch);
        assertEquals(100, held.target);
    }

    /**
     * <p>The same stuck connect, with connections actually waiting behind it, is a
     * cap problem, and the decisive step is the right answer for it.
     */
    @Test
    public void aStuckConnectBehindABacklogDoesGrowTheCap() {
        Tuner.HandlerCap grown = Tuner.handlerCapDecision(100, MIN, HEAP, 60, 3, 11_000,
                                                          20, Double.NaN);
        assertEquals("Connect 10s+ backlog", grown.branch);
        assertEquals(150, grown.target);
    }

    /**
     * <p>The branch label rides on the change row after the arrow, beside a prefix this
     * parameter writes at 76 characters for its longest value pair, so no label may be
     * long enough to push the emitted line past the house limit.
     */
    @Test
    public void everyBranchLabelFitsTheChangeRow() {
        String[] labels = {"Connect 10s+ backlog", "Handlers saturated",
                           "Queue outruns the cap", "Slow connect backlog",
                           "Backlog above the floor",
                           "Reclaiming an idle pool", "No load signal"};
        String prefix = "Changing i2ptunnel.serverHandler.threads from 2048 to 1798 " +
                        "(default: 128) -> ";
        for (String label : labels) {
            assertTrue(label + " with prefix is " + (prefix + label).length(),
                       (prefix + label).length() <= 100);
        }
    }

    /**
     * <p>The value the policy returns and the branch it reports come from one decision,
     * so a row cannot name a branch that did not produce the number beside it.
     */
    @Test
    public void theReportedBranchProducesTheReportedValue() {
        Tuner.HandlerCap grow = Tuner.handlerCapDecision(100, MIN, HEAP, 150, 0, 0, 20, Double.NaN);
        assertEquals("Queue outruns the cap", grow.branch);
        assertEquals(150, grow.target);
        assertEquals(grow.target,
                     Tuner.computeServerHandlerThreads(100, MIN, HEAP, 150, 0, 0, 20, Double.NaN));
    }

    /**
     * <p>A saturated pool is never reclaimed, whatever the floor says, so a burst that
     * filled the pool cannot be answered by taking threads away from it.
     */
    @Test
    public void aSaturatedPoolIsNeverReclaimed() {
        int floor = Tuner.handlerCapFloor(MIN, HEAP, 16);
        Tuner.HandlerCap d = Tuner.handlerCapDecision(100, floor, HEAP,
                                                      60, 95, 100, 20, Double.NaN);
        assertTrue("grew from 100 to " + d.target, d.target > 100);
    }
}
