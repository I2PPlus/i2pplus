package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import net.i2p.client.streaming.I2PSocket;

import org.junit.Test;

/**
 * <p>Concurrency pin for the attempt generation an HTTP tunnel runner stamps each
 * time it writes a request.
 *
 * <p>The early-race watchdog captures the generation before it races a pair of
 * sockets and re-checks it before publishing a winner, so a win for an attempt
 * that has since been replaced is dropped rather than adopted - and, worse,
 * rather than left to close the socket of the attempt that is still live. Two
 * threads bump the generation: {@code run()}'s retry loop, and the
 * browser-to-I2P forwarder, which {@code run()} deliberately leaves running
 * through a retry because it may be parked reading the browser's input. A
 * {@code volatile long} with {@code ++} is a read-modify-write and loses bumps
 * there, and a lost bump is a retry the race thread could not see.
 */
public class I2PTunnelRunnerAttemptGenTest {

    private static final int THREADS = 8;
    private static final int BUMPS = 2000;
    private static final long TIMEOUT_MS = 30000;

    /** <p>Runs the contention cases; each builds its own runner. */
    public I2PTunnelRunnerAttemptGenTest() {}

    /**
     * <p>Every concurrent request write advances the generation exactly once, which
     * is what the race thread's staleness check compares against.
     *
     * @throws Exception if a worker never finishes
     */
    @Test
    public void testEveryRequestWriteAdvancesTheGeneration() throws Exception {
        I2PTunnelRunner r = newRunner();
        long before = r.attemptGeneration();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < THREADS; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < BUMPS; n++)
                        r.noteRequestWritten(1L);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }, "RequestWrite" + i).start();
        }
        start.countDown();
        assertTrue("workers did not finish", done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        if (failure.get() != null)
            throw new AssertionError(failure.get());
        assertEquals(before + THREADS * BUMPS, r.attemptGeneration());
    }

    /**
     * <p>One thread's request writes each retire the previous attempt.
     */
    @Test
    public void testGenerationAdvancesOnePerRequest() {
        I2PTunnelRunner r = newRunner();
        long first = r.attemptGeneration();
        for (int n = 1; n <= 25; n++) {
            r.noteRequestWritten(n);
            assertEquals(first + n, r.attemptGeneration());
        }
    }

    /**
     * <p>A never-started base runner, enough to stamp request writes on.
     *
     * @return a runner over throwaway sockets, never started
     */
    private static I2PTunnelRunner newRunner() {
        return new I2PTunnelRunner(new Socket(),
                mock(I2PSocket.class), new Object(),
                null, null, null, null, false, false);
    }
}
