package net.i2p.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The recurring sweep that expires the byte caches must be queued on a timer
 * pool, not merely constructed.
 *
 * <p>A {@link SimpleTimer2.TimedEvent} with no pool is never scheduled: schedule()
 * warns and returns without queueing anything, so the caches keep every buffer they
 * allocated for the life of the JVM. A live router logged "Task not scheduled -&gt;
 * No timer pool set" for both tasks at startup, naming them "Global ByteCache
 * Cleanup" and "Global SimpleByteCache Cleanup".
 */
public class ByteCacheCleanupTaskTest {

    /**
     * <p>One instance per test method, as JUnit builds a new one for each.
     *
     * @since 0.9.72+
     */
    public ByteCacheCleanupTaskTest() {}

    /**
     * <p>The ByteArray cache sweep is queued on the global timer.
     */
    @Test
    public void byteCacheCleanupIsScheduled() {
        assertTrue("the ByteCache cleanup task has no timer pool, so no cache is ever swept",
                   ByteCache.cleanupTaskScheduled());
    }

    /**
     * <p>The raw array cache sweep is queued on the global timer.
     */
    @Test
    public void simpleByteCacheCleanupIsScheduled() {
        assertTrue("the SimpleByteCache cleanup task has no timer pool, so no cache is ever swept",
                   SimpleByteCache.cleanupTaskScheduled());
    }

    /**
     * <p>Why the two checks above matter: a task constructed without a pool is
     * dropped by schedule() rather than queued, so a cache sweep built that way
     * never runs and nothing but the log says so.
     */
    @Test
    public void aTaskWithoutAPoolIsNeverScheduled() {
        SimpleTimer2.TimedEvent task = new SimpleTimer2.TimedEvent() {
            @Override
            public void timeReached() {}
        };
        task.schedule(1000);
        assertFalse("schedule() queued a task that has no pool", task.isScheduled());
    }
}
