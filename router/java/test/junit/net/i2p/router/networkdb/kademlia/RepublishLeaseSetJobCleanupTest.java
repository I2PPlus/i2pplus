package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>Which per-destination maps the lease-set republisher cleans up. The class
 * holds a dozen static maps keyed by local destination and runs one cleanup pass
 * over them; the short-expiry warning map was the one the pass did not cover, so an
 * entry for a destination that stopped being published for stayed forever, and the
 * rate-limit it exists for outlived the destination.
 *
 * @since 0.9.72+
 */
public class RepublishLeaseSetJobCleanupTest {

    /** <p>Runs the cases; the maps under test are the class's own statics. */
    public RepublishLeaseSetJobCleanupTest() {}

    /**
     * <p>A static map field of the job, by name.
     *
     * @param name the field to read
     * @return the map the field holds
     * @throws ReflectiveOperationException if the field could not be reached
     */
    private static ConcurrentHashMap<Hash, Long> staticMap(String name) throws ReflectiveOperationException {
        Field f = RepublishLeaseSetJob.class.getDeclaredField(name);
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<Hash, Long> map = (ConcurrentHashMap<Hash, Long>) f.get(null);
        return map;
    }

    /**
     * <p>Runs one cleanup pass, regardless of when the last one ran.
     *
     * @throws ReflectiveOperationException if the pass could not be reached
     */
    private static void runCleanup() throws ReflectiveOperationException {
        Field when = RepublishLeaseSetJob.class.getDeclaredField("_lastCleanupTime");
        when.setAccessible(true);
        when.setLong(null, 0L);
        Method m = RepublishLeaseSetJob.class.getDeclaredMethod("cleanupStaleEntries");
        m.setAccessible(true);
        m.invoke(null);
    }

    /**
     * <p>A destination hash whose first byte is {@code n}.
     *
     * @param n the distinguishing byte
     * @return a 32-byte hash
     */
    private static Hash hash(int n) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) n;
        return Hash.create(data);
    }

    /**
     * <p>The short-expiry map is pruned by the cleanup pass: an entry older than the
     * cleanup threshold goes, a recent one stays.
     *
     * @throws ReflectiveOperationException if the map or the pass could not be reached
     */
    @Test
    public void testShortExpiryMapIsPruned() throws ReflectiveOperationException {
        ConcurrentHashMap<Hash, Long> map = staticMap("_lastShortExpiryLog");
        try {
            long now = System.currentTimeMillis();
            Hash stale = hash(1);
            Hash fresh = hash(2);
            // 20 minutes, past the 15-minute cleanup threshold
            map.put(stale, Long.valueOf(now - 20L * 60 * 1000));
            map.put(fresh, Long.valueOf(now));
            runCleanup();
            assertFalse("a stale short-expiry entry survived the cleanup pass", map.containsKey(stale));
            assertTrue("a current short-expiry entry was dropped", map.containsKey(fresh));
        } finally {
            map.clear();
        }
    }

    /**
     * <p>The other rate-limit maps the pass already covered stay covered, so a fix
     * that adds one map to the list cannot quietly drop another.
     *
     * @throws ReflectiveOperationException if the map or the pass could not be reached
     */
    @Test
    public void testPublishLogMapIsStillPruned() throws ReflectiveOperationException {
        ConcurrentHashMap<Hash, Long> publish = staticMap("_lastPublishLogTime");
        ConcurrentHashMap<Hash, Long> missing = staticMap("_lastMissingLogTime");
        try {
            long now = System.currentTimeMillis();
            Hash stale = hash(3);
            publish.put(stale, Long.valueOf(now - 20L * 60 * 1000));
            missing.put(stale, Long.valueOf(now - 20L * 60 * 1000));
            runCleanup();
            assertFalse("the publish log stopped being pruned", publish.containsKey(stale));
            assertFalse("the missing-lease-set log stopped being pruned", missing.containsKey(stale));
        } finally {
            publish.clear();
            missing.clear();
        }
    }
}
