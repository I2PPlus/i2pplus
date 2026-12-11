package net.i2p.i2ptunnel.udp;

/**
 * <p>Source interface for streaming data sources.
 *
 * @since 0.9.53
 */
public interface Source {
    /**
     * <p>Sets the sink for received data.
     *
     * @param sink the sink to receive data
     */
    public void setSink(Sink sink);
    /**
     * <p>Starts the source.
     */
    public void start();
}
