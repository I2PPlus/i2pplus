package net.i2p.client.streaming;

import net.i2p.data.Destination;

/**
 * <p>Something that filters incoming streaming connections.
 * @since 0.9.40
 */
public interface IncomingConnectionFilter {

    /**
     * <p>Check if the destination should be allowed to establish an incoming connection.
     *
     * @param d the destination that wants to establish an
     *          incoming connection
     * @return true if the connection should be allowed.
     */
    public boolean allowDestination(Destination d);

    /**
     * <p>Utility implementation that allows all incoming connections.
     */
    public static final IncomingConnectionFilter ALLOW =
        new IncomingConnectionFilter() {
            public boolean allowDestination(Destination d) {
                return true;
            }
        };

    /**
     * <p>Utility implementation that denies all incoming connections.
     */
    public static final IncomingConnectionFilter DENY =
        new IncomingConnectionFilter() {
            public boolean allowDestination(Destination d) {
                return false;
            }
        };
}
