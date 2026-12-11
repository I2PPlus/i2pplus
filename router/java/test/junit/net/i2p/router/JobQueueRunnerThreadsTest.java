package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>The runner-thread gauge: how many runner threads are actually running,
 * against how many slots the queue's registry holds.
 *
 * <p>The registry's size is what the scaler sizes the pool from, and it said
 * nothing about the threads behind it. A runner that lost its registry slot
 * keeps taking jobs, is never retired again because it never goes idle from the
 * registry's point of view, and sits outside every limit the scaler enforces -
 * invisible except in the thread dump. The count is taken inside the runner's
 * own loop and released in a finally covering the whole method, so no exit path
 * - idle retirement, the queue closing, or an Error escaping a job - can leave
 * it high and report an orphan that does not exist.
 *
 * @since 0.9.72+
 */
public class JobQueueRunnerThreadsTest {

    /** <p>A throwaway router context, or null when one cannot be built. */
    private RouterContext _ctx;

    /** <p>The queue whose registry and thread count the cases read. */
    private JobQueue _queue;

    /**
     * <p>How long the gauge case waits for the two gauges to agree, ms. It is a
     * ceiling on a thread start, not on a timer: the pair normally agrees on the
     * first reading and the wait is never entered.
     */
    private static final int GAUGE_SETTLE_MS = 5000;

    /**
     * <p>The gauge's cases. Each drives a real job queue, because what is pinned
     * is the count a set of started and retired runner threads leaves behind.
     */
    public JobQueueRunnerThreadsTest() {
    }

    /**
     * <p>A context with its runners started, and enough of them that retiring a
     * few leaves runners standing.
     */
    @Before
    public void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        _queue = _ctx.jobQueue();
        _queue.allowParallelOperation();
        assertTrue("runners did not start", _queue.getActiveRunnerCount() >= 6);
    }

    /**
     * <p>Stops the queue and its runners, so a case that retired a runner does not
     * leave its thread running for the next one.
     */
    @After
    public void tearDown() {
        if (_queue != null) {_queue.shutdown();}
    }

    /**
     * <p>Started, looping runners are counted, and never more than the runners
     * that exist. The one-way test is deliberate: a runner is registered before
     * its thread starts, so the registry can legitimately be one ahead of the
     * gauge, while a gauge ahead of the registry is a thread nothing owns.
     *
     * <p>Both gauges are read together and re-read until they agree, rather than
     * once each a whole test setup apart. The context's pool is still starting
     * its threads when the case begins and the scaler retires idle runners on its
     * own schedule, so either gauge moves between one reading and the next - a
     * 32-slot pool measured 30 live two assertions later on a loaded CI host,
     * with nothing wrong but the reading.
     *
     * @throws InterruptedException from the wait between readings
     */
    @Test
    public void startedRunnersAreCounted() throws InterruptedException {
        int registered = _queue.getActiveRunnerCount();
        int live = _queue.getLiveRunnerThreadCount();
        long deadline = System.currentTimeMillis() + GAUGE_SETTLE_MS;
        boolean apart = live > registered || live < registered - 1;
        while (apart && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            registered = _queue.getActiveRunnerCount();
            live = _queue.getLiveRunnerThreadCount();
            apart = live > registered || live < registered - 1;
        }
        assertTrue("live threads " + live + " above registered " + registered, live <= registered);
        assertTrue("live threads " + live + " below registered " + registered +
                   " after " + GAUGE_SETTLE_MS + "ms -> a started runner is not counted",
                   live >= registered - 1);
    }

    /**
     * <p>Retiring idle runners and then closing the queue releases every counted
     * thread. Retirement - the loop condition failing, then the runner dropping
     * its own slot - is the path a scale-down takes, and it leaves the runner
     * blocked on its next job until the queue closes; a count left behind on
     * that path would report an orphan for the rest of the run.
     *
     * @throws InterruptedException from the wait for the retired threads to end
     */
    @Test
    public void retiringRunnersReleasesTheirCount() throws InterruptedException {
        int retired = _queue.removeIdleRunners(3);
        assertTrue("no runners retired", retired >= 1);

        _queue.shutdown();

        assertEquals(0, _queue.getActiveRunnerCount());
        assertEquals(0, awaitLiveCount(0));
    }

    /**
     * <p>Closing the queue releases every counted thread: the queue going away, an
     * idle exit and a poison job all leave through the same finally, so the
     * gauge is back at zero rather than carrying a stale count forward.
     *
     * @throws InterruptedException from the wait for the threads to end
     */
    @Test
    public void closingTheQueueLeaksNoCountedThreads() throws InterruptedException {
        _queue.shutdown();
        assertEquals(0, awaitLiveCount(0));
    }

    /**
     * <p>Waits for the live runner-thread count to fall to a value, and returns
     * what it reached. A retired runner ends on its own schedule - it leaves the
     * job it was blocked on - so the count is not readable the instant the
     * retirement returns.
     *
     * @param want the count to wait for
     * @return the live count when it reached want, or what it settled at after
     *         five seconds
     * @throws InterruptedException from the wait between readings
     */
    private int awaitLiveCount(int want) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        int live = _queue.getLiveRunnerThreadCount();
        while (live > want && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            live = _queue.getLiveRunnerThreadCount();
        }
        return live;
    }
}
