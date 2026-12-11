package net.i2p.client.naming;

import java.util.Properties;

/**
 * <p>Interface for updating naming services.
 *
 * @since 0.8.7
 */
public interface NamingServiceUpdater {

    /**
     * <p>Should not block.
     *
     * @param options Updater-specific, may be null
     */
    public void update(Properties options);
}
