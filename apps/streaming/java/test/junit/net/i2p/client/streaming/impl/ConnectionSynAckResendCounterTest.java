package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.util.SimpleTimer2;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/**
 * <p>Concurrency pin for the SYN-ACK re-send counter held on a hosted connection.
 *
 * <p>That count is the cap, not a statistic: {@link Connection#shouldResendSynAck(long)}
 * and {@link Connection#handshakeAbandoned(long)} compare it against
 * {@link Connection#computeSynAckResendCap(long, long)}, and the second one closes
 * the connection when it is spent. The bump comes from the duplicate-SYN path in
 * {@code ConnectionHandler}, which runs on whichever accept worker took the SYN off
 * the one shared queue - four workers by default, up to sixteen - and nothing
 * serialises that path per connection, so two workers holding retransmitted SYNs
 * for the same connection bump it at the same time. A {@code volatile int} with
 * {@code ++} is a read-modify-write and loses updates there, which leaves a stalled
 * handshake answering one more SYN than its budget allowed before being reaped.
 */
public class ConnectionSynAckResendCounterTest {

    private static final int THREADS = 8;
    private static final int BUMPS = 2000;
    private static final long TIMEOUT_MS = 30000;

    /** <p>Injects the mocks the connection constructor takes. */
    @Rule public MockitoRule rule = MockitoJUnit.rule();

    /** <p>Stands in for the manager that owns the connection. */
    @Mock private ConnectionManager manager;
    /** <p>Stands in for the session the connection belongs to. */
    @Mock private I2PSession session;
    /** <p>Stands in for the peer chooser, unused by these cases. */
    @Mock private SchedulerChooser chooser;
    /** <p>Stands in for the timer, so no case arms a real one. */
    @Mock private SimpleTimer2 timer;
    /** <p>Stands in for the outbound packet queue. */
    @Mock private PacketQueue queue;
    /** <p>Stands in for the packet handler, unused by these cases. */
    @Mock private ConnectionPacketHandler handler;
    /** <p>Supplies the window and message sizes the streams are built with. */
    @Mock private ConnectionOptions opts;

    /** <p>The hosted connection whose re-send budget the cases hammer. */
    private Connection con;

    /** <p>Builds one connection per case. */
    @Before
    public void setUp() {
        con = new Connection(I2PAppContext.getGlobalContext(), manager, session, chooser,
                             timer, queue, handler, opts, true);
    }

    /** <p>Runs the contention cases; the connection they hammer is built per case. */
    public ConnectionSynAckResendCounterTest() {}

    /**
     * <p>Every concurrent re-send is counted, so the cap the reaper enforces is the
     * number of SYN-ACKs actually sent.
     *
     * @throws Exception if a worker never finishes
     */
    @Test
    public void testEveryResendIsCountedUnderContention() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < THREADS; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < BUMPS; n++)
                        con.recordSynAckResend(1L);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }, "SynAckResend" + i).start();
        }
        start.countDown();
        assertTrue("workers did not finish", done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        if (failure.get() != null)
            throw new AssertionError(failure.get());
        assertEquals(THREADS * BUMPS, con.synAckResendCount());
    }

    /**
     * <p>One thread's re-sends are all visible to the decision that reads the cap.
     */
    @Test
    public void testResendsAreCountedOnOneThread() {
        for (int n = 1; n <= 25; n++) {
            con.recordSynAckResend(n);
            assertEquals(n, con.synAckResendCount());
        }
    }
}
