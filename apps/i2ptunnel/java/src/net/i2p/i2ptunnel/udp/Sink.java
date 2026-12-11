package net.i2p.i2ptunnel.udp;

import net.i2p.data.Destination;

/**
 * <p>Sink interface for streaming data destinations.
 */
public interface Sink {
    /**
     * <p>Sends a datagram to the given destination.
     *
     * @param src some implementations may ignore, may be null in some implementations
     * @param fromPort I2CP source port, 0-65535
     * @param toPort I2CP destination port, 0-65535
     * @param data the datagram payload to deliver to the destination
     * @throws RuntimeException in some implementations
     * @since 0.9.53 added fromPort and toPort parameters, breaking change, sorry
     */
    public void send(Destination src, int fromPort, int toPort, byte[] data);
}
