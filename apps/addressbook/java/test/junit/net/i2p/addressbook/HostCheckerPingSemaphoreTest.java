package net.i2p.addressbook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

/**
 * <p>The limit on how many destination pings the addressbook runs at once. The
 * ping task used to take its permit inside the try whose finally handed one back,
 * so an interrupted wait - which takes nothing - still decremented the count, and
 * every aborted ping let one more in for the rest of the run.
 *
 * @since 0.9.72+
 */
public class HostCheckerPingSemaphoreTest {

    /** <p>Holds no state; each case builds its own semaphore.</p> */
    public HostCheckerPingSemaphoreTest() {}

    /**
     * <p>The limit holds, and a waiting acquirer is woken by a release.
     *
     * @throws InterruptedException if a worker is interrupted while acquiring
     */
    @Test
    public void testLimitIsEnforced() throws InterruptedException {
        final HostChecker.DynamicSemaphore sem = new HostChecker.DynamicSemaphore(2);
        sem.acquire();
        sem.acquire();
        assertEquals(2, sem.held());
        final AtomicBoolean third = new AtomicBoolean(false);
        Thread waiter = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    sem.acquire();
                    third.set(true);
                } catch (InterruptedException ie) {
                    // the case ends before this thread is interrupted
                }
            }
        });
        waiter.start();
        try {
            Thread.sleep(150);
            assertFalse("a third ping got past the limit", third.get());
            sem.release();
            waiter.join(5000);
            assertTrue("the waiting ping was never woken", third.get());
        } finally {
            waiter.interrupt();
        }
        sem.release();
        sem.release();
        assertEquals(0, sem.held());
    }

    /** <p>An interrupted wait takes nothing, so the count is exactly where it was.</p> */
    @Test
    public void testInterruptedAcquireTakesNothing() {
        HostChecker.DynamicSemaphore sem = new HostChecker.DynamicSemaphore(1);
        try {
            sem.acquire();
        } catch (InterruptedException ie) {
            fail("the first acquire should not block: " + ie);
        }
        Thread.currentThread().interrupt();
        try {
            sem.acquire();
            fail("a full semaphore must not admit another ping");
        } catch (InterruptedException expected) {
            // what the call site is expected to handle without releasing
        } finally {
            Thread.interrupted();
        }
        assertEquals("the aborted acquire took a permit it never got", 1, sem.held());
    }

    /**
     * <p>The pairing the ping task now uses - acquire outside the try, release
     * inside its finally. A run of aborted acquires leaves the count where it
     * started; under the old shape each one drove it one lower, and the cap on
     * concurrent pings grew without bound.
     */
    @Test
    public void testAbortedAcquiresDoNotWidenTheCap() {
        HostChecker.DynamicSemaphore sem = new HostChecker.DynamicSemaphore(1);
        try {
            sem.acquire();
        } catch (InterruptedException ie) {
            fail("the first acquire should not block: " + ie);
        }
        for (int i = 0; i < 100; i++) {
            Thread.currentThread().interrupt();
            try {
                sem.acquire();
                try {
                    // the work the permit covers
                } finally {
                    sem.release();
                }
            } catch (InterruptedException expected) {
                // took nothing, so nothing to hand back
            } finally {
                Thread.interrupted();
            }
        }
        assertEquals("aborted acquires changed how many pings are running", 1, sem.held());
        sem.release();
        assertEquals(0, sem.held());
    }

    /**
     * <p>Raising the limit admits a ping that was waiting under the old one.
     *
     * @throws InterruptedException if a worker is interrupted while acquiring
     */
    @Test
    public void testRaisingTheLimitWakesAWaiter() throws InterruptedException {
        final HostChecker.DynamicSemaphore sem = new HostChecker.DynamicSemaphore(1);
        sem.acquire();
        final AtomicBoolean got = new AtomicBoolean(false);
        Thread waiter = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    sem.acquire();
                    got.set(true);
                } catch (InterruptedException ie) {
                    // ignored
                }
            }
        });
        waiter.start();
        try {
            Thread.sleep(150);
            assertFalse("the second ping got in under the old limit", got.get());
            sem.setMaxPermits(2);
            waiter.join(5000);
            assertTrue("raising the limit did not admit the waiting ping", got.get());
        } finally {
            waiter.interrupt();
        }
        sem.release();
        sem.release();
        assertEquals(0, sem.held());
    }
}
