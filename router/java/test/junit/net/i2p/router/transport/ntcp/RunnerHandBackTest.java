package net.i2p.router.transport.ntcp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.Set;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Test;

/**
 * <p>Checks that a runner which stops while it still owns a connection hands that
 * connection back, instead of leaving it marked live with no runner to serve it.
 */
public class RunnerHandBackTest {

    /**
     * <p>Holds the hand-back cases - JUnit builds one instance per test method,
     * and the cases read no state from it.
     */
    public RunnerHandBackTest() {
    }

    /**
     * <p>A writer stopped by a thread-count change leaves its loop holding the
     * connection it was writing. That connection is out of the pending queue and
     * in the live set, so handing it back is what puts it where another runner
     * will pick it up.
     */
    @Test
    public void testWriterHandsBackWhatItsRunnerStopsOwning() throws Exception {
        RouterContext ctx = RouterTestHelper.getContext();
        Writer writer = new Writer(ctx);
        NTCPConnection con = mock(NTCPConnection.class);
        Set<Object> pending = field(writer, "_pendingConnections");
        Set<Object> live = field(writer, "_liveWrites");
        Set<Object> afterLive = field(writer, "_writeAfterLive");
        // how the runner looks as it leaves the loop mid-connection
        synchronized (pending) {
            live.add(con);
        }
        writer.handBack(con);
        synchronized (pending) {
            assertFalse(live.contains(con));
            assertTrue(pending.contains(con));
        }
        // and a later request for it is queued, not parked behind a runner that
        // no longer exists
        writer.wantsWrite(con, "test");
        synchronized (pending) {
            assertTrue(pending.contains(con));
            assertFalse(afterLive.contains(con));
        }
    }

    /**
     * <p>The reader pool has the same shape: a stopped runner holds its connection
     * in the live-reads set, and handing it back is what lets another runner read
     * it again.
     */
    @Test
    public void testReaderHandsBackWhatItsRunnerStopsOwning() throws Exception {
        RouterContext ctx = RouterTestHelper.getContext();
        Reader reader = new Reader(ctx);
        NTCPConnection con = mock(NTCPConnection.class);
        Set<Object> pending = field(reader, "_pendingConnections");
        Set<Object> live = field(reader, "_liveReads");
        Set<Object> afterLive = field(reader, "_readAfterLive");
        synchronized (pending) {
            live.add(con);
        }
        reader.handBack(con);
        synchronized (pending) {
            assertFalse(live.contains(con));
            assertTrue(pending.contains(con));
        }
        reader.wantsRead(con);
        synchronized (pending) {
            assertTrue(pending.contains(con));
            assertFalse(afterLive.contains(con));
        }
    }

    /**
     * <p>Handing back a connection nobody owns is not an error - the runner exits
     * with a null connection when it was parked, and the caller does not have to
     * know which.
     */
    @Test
    public void testHandBackOfAnUnownedConnection() throws Exception {
        RouterContext ctx = RouterTestHelper.getContext();
        Writer writer = new Writer(ctx);
        Reader reader = new Reader(ctx);
        NTCPConnection con = mock(NTCPConnection.class);
        writer.handBack(con);
        reader.handBack(con);
        Set<Object> pending = field(writer, "_pendingConnections");
        Set<Object> live = field(writer, "_liveWrites");
        synchronized (pending) {
            assertTrue(pending.contains(con));
            assertFalse(live.contains(con));
        }
    }

    /**
     * <p>Reads one of the pool's connection queues, which the pool keeps to itself.
     *
     * @param pool the writer or reader whose queue is wanted
     * @param name the field holding the queue
     * @return the queue, whose monitor is the pool's lock
     * @throws Exception if the pool has no field of that name
     */
    @SuppressWarnings("unchecked")
    private static Set<Object> field(Object pool, String name) throws Exception {
        Field f = pool.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (Set<Object>) f.get(pool);
    }
}
