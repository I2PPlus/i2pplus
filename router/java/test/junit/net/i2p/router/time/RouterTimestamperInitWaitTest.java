package net.i2p.router.time;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Who may leave the wait for the first time sync. The wait was a single
 * conditional call - if the clock was unsynced, wait once - so any wakeup that was
 * not the sync itself, a spurious one or the {@code notifyAll()} another path
 * through the class makes, released router startup with the date still wrong, and
 * the router signed and verified with that date.
 *
 * @since 0.9.72+
 */
public class RouterTimestamperInitWaitTest {

    /** <p>Context the timestamper is built on. */
    private static RouterContext _ctx;

    /** <p>Builds the context, skipping the class when none can be created. */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /** <p>Runs the cases; each builds its own timestamper. */
    public RouterTimestamperInitWaitTest() {}

    /**
     * <p>A timestamper that has not synchronized yet. The context's NTP is disabled,
     * so the constructor starts no thread and reads no zone data; the flag is then
     * cleared to stand in for a router whose first query has not come back.
     *
     * @return the timestamper, with the initialization flag clear
     * @throws ReflectiveOperationException if the flag could not be cleared
     */
    private static RouterTimestamper unsynced() throws ReflectiveOperationException {
        RouterTimestamper ts = new RouterTimestamper(_ctx);
        Field f = RouterTimestamper.class.getDeclaredField("_initialized");
        f.setAccessible(true);
        f.set(ts, Boolean.FALSE);
        return ts;
    }

    /**
     * <p>Reads the initialization flag directly, so a case can tell a wakeup from a
     * completed sync.
     *
     * @param ts the timestamper to read
     * @return whether it considers itself synchronized
     * @throws ReflectiveOperationException if the field could not be reached
     */
    private static boolean initialized(RouterTimestamper ts) throws ReflectiveOperationException {
        Field f = RouterTimestamper.class.getDeclaredField("_initialized");
        f.setAccessible(true);
        return ((Boolean) f.get(ts)).booleanValue();
    }

    /**
     * <p>Marks the clock synchronized without running a query, then wakes whoever is
     * waiting.
     *
     * @param ts the timestamper to mark
     * @throws ReflectiveOperationException if the field could not be set
     */
    private static void markSynced(RouterTimestamper ts) throws ReflectiveOperationException {
        Field f = RouterTimestamper.class.getDeclaredField("_initialized");
        f.setAccessible(true);
        f.set(ts, Boolean.TRUE);
        synchronized (ts) {
            ts.notifyAll();
        }
    }

    /**
     * <p>A wakeup that is not the sync does not release the caller: three notifies
     * with the flag still clear leave it waiting, and it returns once the flag is
     * set. The old shape returned on the first of those notifies.
     *
     * @throws InterruptedException if the waiter cannot be joined
     * @throws ReflectiveOperationException if the initialization flag cannot be read
     */
    @Test
    public void testSpuriousWakeupKeepsTheCallerWaiting()
            throws InterruptedException, ReflectiveOperationException {
        final RouterTimestamper ts = unsynced();
        assertFalse("the fixture started out synchronized", initialized(ts));
        Thread waiter = new Thread(new Runnable() {
            @Override
            public void run() {
                ts.waitForInitialization();
            }
        }, "init-wait-test");
        waiter.setDaemon(true);
        waiter.start();
        try {
            Thread.sleep(200);
            assertTrue("the waiter returned before anything synchronized", waiter.isAlive());
            for (int i = 0; i < 3; i++) {
                synchronized (ts) {
                    ts.notifyAll();
                }
                Thread.sleep(50);
                assertTrue("a notify that was not the sync released the waiter", waiter.isAlive());
            }
            assertFalse("the clock is still unsynchronized", initialized(ts));
            markSynced(ts);
            waiter.join(5000);
            assertFalse("the waiter stayed after the sync it was waiting for", waiter.isAlive());
        } finally {
            waiter.interrupt();
        }
    }

    /**
     * <p>An already synchronized timestamper does not wait at all - router startup
     * with NTP disabled takes this path.
     */
    @Test
    public void testSyncedCallerDoesNotWait() {
        // NTP is disabled on the test context, so this timestamper is born synchronized
        RouterTimestamper ts = new RouterTimestamper(_ctx);
        long start = System.currentTimeMillis();
        ts.waitForInitialization();
        assertTrue("the call blocked on a synchronized clock", System.currentTimeMillis() - start < 1000);
    }

    /**
     * <p>The wait budget is spent from a monotonic start, so a wall-clock jump by
     * the sync itself cannot extend or cancel it: a full budget is left at the
     * start, and none is left once the interval has passed.
     */
    @Test
    public void testWaitBudgetRunsOut() {
        long startedOn = 1000L;
        assertTrue("no budget at the start",
                   RouterTimestamper.initializationWaitNanos(startedOn, startedOn) > 0);
        long spent = RouterTimestamper.initializationWaitNanos(startedOn, startedOn + 45L * 1000L * 1000L * 1000L);
        assertTrue("budget still left after the whole interval", spent <= 0);
        long half = RouterTimestamper.initializationWaitNanos(startedOn, startedOn + 22L * 1000L * 1000L * 1000L);
        assertTrue("half the interval still had half the budget", half > 0);
    }
}
