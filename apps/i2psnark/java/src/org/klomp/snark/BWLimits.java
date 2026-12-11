/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */
package org.klomp.snark;

import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSimpleClient;

/**
 * <p>
 * Retrieves bandwidth limits from an I2P router via I2CP. Caches results and updates at most once
 * every 10 minutes.
 *
 * <p>This method is blocking and returns cached results if called again within the update interval.
 * Returns null on failure.
 *
 * <p>Uses a 5-second timeout internally but typically completes faster. Thread-safe via method
 * synchronization.
 */
public class BWLimits {
    /**
     * <p>Constructor. The cached limits and their timestamp are static, so an
     * instance carries no state of its own; only the static accessor is used.
     */
    public BWLimits() {}

    /** <p>The limits last read, reused until the next update. */
    private static int[] cachedResult = null;
    /** <p>When the limits were last read, in ms */
    private static long lastUpdateTime = 0L; // store time in milliseconds
    /** <p>Milliseconds between reads of the router's limits */
    private static final long UPDATE_INTERVAL = 10 * (long) 60 * 1000;

    /**
     * <p>Retrieves the bandwidth limits from the I2P router at the given host and port.
     *
     * @param host the I2CP host to connect to
     * @param port the I2CP port to connect to
     * @return an int array of bandwidth limits, or null on failure
     */
    public static synchronized int[] getBWLimits(String host, int port) {
        long now = System.currentTimeMillis();
        if (cachedResult != null && (now - lastUpdateTime) < UPDATE_INTERVAL) {
            // Return cached result if last update was less than 10 minutes ago
            return cachedResult;
        }
        try {
            I2PClient client = new I2PSimpleClient();
            Properties opts = new Properties();
            opts.put(I2PClient.PROP_TCP_HOST, host);
            opts.put(I2PClient.PROP_TCP_PORT, "" + port);
            I2PSession session = client.createSession(null, opts);
            session.connect();
            cachedResult = session.bandwidthLimits();
            session.destroySession();
            lastUpdateTime = System.currentTimeMillis();
        } catch (I2PSessionException ise) {
            I2PAppContext.getGlobalContext()
                    .logManager()
                    .getLog(BWLimits.class)
                    .warn("[Snark] Bandwidth Limiter failed", ise);
        }
        return cachedResult;
    }
}
