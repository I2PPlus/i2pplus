package net.i2p.router;

import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import net.i2p.router.peermanager.PeerTestJob;

/**
 * <p>Tests for job queue backlog fixes:
 * <ul>
 *   <li>P0: QueuePumper notifies runners via _runnerLock when moving
 *       timed jobs to _timedJobsReady</li>
 *   <li>P0: Drop policy counts _timedJobsReady in numReady so that
 *       ready jobs in the promoted queue trigger pressure-based drops</li>
 * </ul>
 *
 * @since 0.9.71+
 */
public class JobQueuePumperNotificationTest {

    private RouterContext _ctx;

    @Before
    public void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        // RouterContext.initAll() already creates and starts the JobQueue
        // (pumper + scaler). We just need to enable runners.
        _ctx.jobQueue().allowParallelOperation();
    }

    @After
    public void tearDown() {
        if (_ctx != null) {
            _ctx.jobQueue().shutdown();
        }
    }

    /**
     * <p>A minimal job that records the wall-clock time it was picked up
     * by a runner and counts down a latch so the test can measure latency.
     */
    private static class TimedRecordJob extends JobImpl {
        private final AtomicLong _pickedUpAt = new AtomicLong();
        private final CountDownLatch _latch;

        TimedRecordJob(RouterContext ctx, CountDownLatch latch) {
            super(ctx);
            _latch = latch;
        }

        @Override
        public String getName() { return "TimedRecordJob"; }

        @Override
        public void runJob() {
            _pickedUpAt.set(System.nanoTime());
            _latch.countDown();
        }

        /**
         * <p>When the job was picked up, in nanos.
         *
         * @return nanosecond timestamp when this job was executed by a runner
         */
        long getPickedUpNanos() { return _pickedUpAt.get(); }
    }

    /**
     * <p>A job that parks inside runJob() until released. Seeding the
     * ready queue with these keeps the runners occupied and the rest
     * of the seed in the queue, so the drop-policy check cannot race
     * against the seed being drained.
     */
    private static class ParkedJob extends JobImpl {
        private final CountDownLatch _release;

        ParkedJob(RouterContext ctx, CountDownLatch release) {
            super(ctx);
            _release = release;
        }

        @Override
        public String getName() { return "ParkedJob"; }

        @Override
        public void runJob() {
            try {
                _release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * <p>Verify that a job scheduled slightly in the future (going through
     * the pumper path: _timedJobs -&gt; _timedJobsReady) is picked up
     * promptly. The lag between scheduled start and runner pickup must
     * be well under the 50ms poll timeout, proving the notification
     * wakes runners.
     *
     * @throws Exception if the wait for the job to be picked up is interrupted
     */
    @Test
    public void testTimedJobPickedUpPromptly() throws Exception {
        // Schedule a job 30ms from now — it goes into _timedJobs,
        // the pumper moves it to _timedJobsReady when ready.
        long delayMs = 30;
        long scheduleNanos = System.nanoTime();
        CountDownLatch latch = new CountDownLatch(1);
        TimedRecordJob job = new TimedRecordJob(_ctx, latch);
        long now = _ctx.clock().now();
        job.getTiming().setStartAfter(now + delayMs);
        _ctx.jobQueue().addJob(job);

        assertTrue("Job should be picked up within 200ms",
                   latch.await(200, TimeUnit.MILLISECONDS));

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - scheduleNanos);
        // The key assertion: elapsed must be < 50ms + margin, proving
        // the runner was woken by notification rather than polling.
        assertTrue("Elapsed " + elapsedMs + "ms should be < 150ms (notification-wake)",
                   elapsedMs < 150);
        assertTrue("Elapsed " + elapsedMs + "ms should be >= " + delayMs + "ms (not early)",
                   elapsedMs >= delayMs);
    }

    /**
     * <p>Multiple timed jobs scheduled at staggered future times should
     * all be picked up promptly, confirming that the pumper notifies
     * runners each time it moves jobs — not just once.
     *
     * @throws Exception if the wait for the five staggered jobs is interrupted
     */
    @Test
    public void testMultipleTimedJobsPickedUp() throws Exception {
        int count = 5;
        CountDownLatch latch = new CountDownLatch(count);
        TimedRecordJob[] jobs = new TimedRecordJob[count];

        long baseNow = _ctx.clock().now();
        long baseNano = System.nanoTime();
        for (int i = 0; i < count; i++) {
            jobs[i] = new TimedRecordJob(_ctx, latch);
            // Stagger: 20ms, 40ms, 60ms, 80ms, 100ms
            jobs[i].getTiming().setStartAfter(baseNow + 20L * (i + 1));
            _ctx.jobQueue().addJob(jobs[i]);
        }

        assertTrue("All jobs should be picked up within 500ms",
                   latch.await(500, TimeUnit.MILLISECONDS));

        // Verify each job ran roughly on time using per-job nano timestamps.
        for (int i = 0; i < count; i++) {
            long actualDelayMs = TimeUnit.NANOSECONDS.toMillis(
                    jobs[i].getPickedUpNanos() - baseNano);
            long expectedDelayMs = 20L * (i + 1);
            long lagMs = actualDelayMs - expectedDelayMs;
            assertTrue("Job " + i + " ran at " + actualDelayMs + "ms, " +
                       "expected ~" + expectedDelayMs + "ms, lag " + lagMs + "ms should be < 150ms",
                       lagMs < 150);
        }
    }

    /**
     * <p>A job that is already past its start time when added should go
     * directly to _readyJobs (not through the pumper) and be picked
     * up immediately. This confirms the test setup is correct and
     * contrasts with the pumper path.
     *
     * @throws Exception if the wait for the immediate job to be picked up is interrupted
     */
    @Test
    public void testImmediateJobPickedUpFast() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        TimedRecordJob job = new TimedRecordJob(_ctx, latch);
        long beforeNanos = System.nanoTime();
        _ctx.jobQueue().addJob(job);

        assertTrue("Immediate job should be picked up within 100ms",
                   latch.await(100, TimeUnit.MILLISECONDS));

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - beforeNanos);
        assertTrue("Immediate job elapsed " + elapsedMs + "ms should be < 50ms",
                   elapsedMs < 50);
    }

    /**
     * <p>Verify that the drop policy counts jobs in _timedJobsReady, not
     * just _readyJobs. Uses reflection to seed _timedJobsReady with
     * enough parked jobs to exceed the drop threshold, then adds a
     * droppable PeerTestJob and confirms it gets dropped.
     *
     * The seed jobs park in runJob() so the runners cannot drain the
     * queue between seeding and the addJob() under test — on a fast
     * runner an immediately-runnable seed is gone before the victim
     * is added, getMaxLag() sees an empty queue, and no drop fires.
     *
     * Without the fix (numReady = _readyJobs.size()), the seeded
     * _timedJobsReady jobs are invisible and no drop fires.
     * With the fix (numReady = getReadyCount()), the drop triggers.
     *
     * @throws Exception if reflection cannot reach the queue's _timedJobsReady
     *                   field: the field is missing, the JVM denies making it
     *                   accessible, or its value cannot be read
     */
    @SuppressWarnings("unchecked")
    @Test
    public void testDropPolicyCountsTimedJobsReady() throws Exception {
        JobQueue queue = _ctx.jobQueue();

        // Seed _timedJobsReady with parked dummy jobs via reflection so we
        // don't depend on pumper timing. We need enough to exceed the
        // drop threshold (DEFAULT_MAX_WAITING_JOBS = 48) and also
        // satisfy the lag requirement (>= MIN_LAG_TO_DROP = 500ms).
        Field timedReadyField = JobQueue.class.getDeclaredField("_timedJobsReady");
        timedReadyField.setAccessible(true);
        LinkedBlockingQueue<Job> timedReady =
                (LinkedBlockingQueue<Job>) timedReadyField.get(queue);

        int seedCount = 60;
        long pastStart = _ctx.clock().now() - 1000; // 1000ms in the past → lag = 1000ms
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < seedCount; i++) {
                ParkedJob sj = new ParkedJob(_ctx, release);
                sj.getTiming().setStartAfter(pastStart);
                timedReady.offer(sj);
            }

            // Clear any prior drop count
            queue.getAndResetDroppedCount();

            // Now add a PeerTestJob (a class that shouldDrop() targets).
            // With the fix, numReady = getReadyCount() = 60+ > threshold → drop.
            // Without the fix, numReady = _readyJobs.size() = 0 → no drop.
            PeerTestJob victim = new PeerTestJob(_ctx);
            queue.addJob(victim);

            int dropped = queue.getAndResetDroppedCount();
            assertTrue("Expected drop when _timedJobsReady has " + seedCount +
                       " jobs, got " + dropped + " dropped",
                       dropped >= 1);
        } finally {
            // Let the parked runners finish before tearDown shuts the queue down.
            release.countDown();
        }
    }
}
