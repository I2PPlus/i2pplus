package net.i2p.router.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;

import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

import org.junit.Test;

/**
 * <p>Unloading a plugin that still has client apps queued to start. Each queued
 * client removes itself from its plugin's queue when it is cancelled or fires, and
 * the unload used to drop that queue from the map before cancelling anything - so
 * every cancel dereferenced a null queue, one warning with a stack trace per queued
 * client, and a client that fired in the same window reported itself as a crashed
 * timer task while starting against a class loader that had just been dropped.
 *
 * @since 0.9.72+
 */
public class PluginStarterPendingClientsTest {

    /** <p>Logger handed to the cancel pass; nothing here asserts on its output. */
    private static final Log _log = new Log("net.i2p.router.web.PluginStarter");

    /** <p>Runs the cases; the queue under test is the class's own static state. */
    public PluginStarterPendingClientsTest() {}

    /**
     * <p>A queued client that records what it was asked to do and what the plugin's
     * queue looked like at that moment, deregistering the way the real tracked
     * client does.
     */
    private static class FakeClient extends SimpleTimer2.TimedEvent {

        /** <p>Plugin this client is queued under. */
        private final String _plugin;
        /** <p>Cancels seen, in order. */
        private final AtomicInteger _cancels = new AtomicInteger();
        /** <p>Whether the queue was still there for the most recent cancel. */
        private volatile boolean _queuePresentAtCancel;

        /**
         * <p>Queues the client under a plugin without a timer pool, so it never fires.
         *
         * @param plugin plugin directory name to queue under
         */
        FakeClient(String plugin) {
            super();
            _plugin = plugin;
            PluginStarter.registerPendingClient(plugin, this);
        }

        /**
         * <p>Records the cancel and deregisters through the plugin's queue, as
         * {@code TrackedDelayedClient} does.
         *
         * @return whatever the superclass reports
         */
        @Override
        public boolean cancel() {
            _cancels.incrementAndGet();
            _queuePresentAtCancel = PluginStarter.pendingClients(_plugin) != null;
            PluginStarter.deregisterPendingClient(_plugin, this);
            return super.cancel();
        }

        /** <p>Nothing to do - these fixtures are never scheduled.</p> */
        @Override
        public void timeReached() {}
    }

    /** <p>A plugin name of its own per case, so the static map stays unambiguous. */
    private static String plugin(String what) {
        return what + "-" + System.nanoTime();
    }

    /**
     * <p>Every queued client is cancelled, and each one still has its plugin's queue
     * to deregister through while it is being cancelled. Afterwards the queue is
     * gone.
     */
    @Test
    public void testCancelRunsWhileTheQueueIsStillThere() {
        String name = plugin("queued");
        FakeClient one = new FakeClient(name);
        FakeClient two = new FakeClient(name);
        FakeClient three = new FakeClient(name);
        Collection<SimpleTimer2.TimedEvent> queue = PluginStarter.pendingClients(name);
        assertNotNull("the queue was not created", queue);
        assertEquals("clients queued", 3, queue.size());

        PluginStarter.cancelPendingClients(name, _log);

        assertEquals("first client cancels", 1, one._cancels.get());
        assertEquals("second client cancels", 1, two._cancels.get());
        assertEquals("third client cancels", 1, three._cancels.get());
        assertTrue("the first client cancelled with no queue to deregister through",
                   one._queuePresentAtCancel);
        assertTrue("the second client cancelled with no queue to deregister through",
                   two._queuePresentAtCancel);
        assertTrue("the third client cancelled with no queue to deregister through",
                   three._queuePresentAtCancel);
        assertNull("the queue outlived the unload", PluginStarter.pendingClients(name));
    }

    /**
     * <p>A client deregistering after its plugin was unloaded finds no queue and
     * says so by return value - the real tracked client does this from its
     * {@code cancel()} and its {@code timeReached()}, both of which used to
     * dereference the missing queue.
     */
    @Test
    public void testDeregisterAfterUnloadIsQuiet() {
        String name = plugin("gone");
        FakeClient client = new FakeClient(name);
        PluginStarter.cancelPendingClients(name, _log);
        assertFalse("a missing queue reported a live client",
                    PluginStarter.deregisterPendingClient(name, client));
    }

    /**
     * <p>A client queued while its plugin's queue is being torn down gets a queue
     * rather than a null dereference in its constructor.
     */
    @Test
    public void testRegisterAfterUnloadRecreatesTheQueue() {
        String name = plugin("late");
        FakeClient client = new FakeClient(name);
        PluginStarter.cancelPendingClients(name, _log);
        assertNull(PluginStarter.pendingClients(name));
        FakeClient late = new FakeClient(name);
        Collection<SimpleTimer2.TimedEvent> queue = PluginStarter.pendingClients(name);
        assertNotNull("a late client left the plugin with no queue", queue);
        assertTrue("the late client is not tracked", queue.contains(late));
        assertTrue("the cancelled client came back", !queue.contains(client));
        PluginStarter.cancelPendingClients(name, _log);
    }

    /** <p>An unload with nothing queued cancels nothing and throws nothing.</p> */
    @Test
    public void testUnloadWithNothingQueued() {
        String name = plugin("empty");
        assertNull(PluginStarter.pendingClients(name));
        PluginStarter.cancelPendingClients(name, _log);
        assertNull(PluginStarter.pendingClients(name));
    }
}
