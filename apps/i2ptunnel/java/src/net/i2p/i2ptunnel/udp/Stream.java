package net.i2p.i2ptunnel.udp;

/**
 * <p>Stream interface for managing streaming data flow.
 *
 * @since 0.9.53
 */
public interface Stream {
    /**
     * <p>Starts the stream.
     */
    public void start();
    /**
     * <p>Stops the stream.
     */
    public void stop();
}
