package net.i2p.router.transport.ntcp;

import java.nio.ByteBuffer;

/**
 * <p>Interface for handling NTCP connection establishment state machine.
 * Manages the handshake process for both NTCP 1 and NTCP 2 protocols,
 * including parsing handshake data, preparing outbound connections,
 * and tracking establishment completion status.
 *
 * @since 0.9.16
 */
interface EstablishState {

    /**
     * <p>Parse the contents of the buffer as part of the handshake.
     * <p>
     * All data must be copied out of the buffer as {@link net.i2p.router.transport.ntcp.Reader#processRead}
     * will return it to the pool.
     * <p>
     * If there are additional data in the buffer after the handshake is complete,
     * the EstablishState is responsible for passing it to NTCPConnection.
     *
     * @param src the buffer to parse
     * @throws IllegalStateException on invalid state
     */
    public void receive(ByteBuffer src);

    /**
     * <p>Does nothing. Outbound (Alice) must override.
     * We are establishing an outbound connection, so prepare ourselves by
     * queueing up the write of the first part of the handshake.
     *
     * @throws IllegalStateException on invalid state
     */
    public void prepareOutbound();

    /**
     * <p>Whether the handshake failed.
     *
     * @return whether the handshake failed
     */
    public boolean isCorrupt();

    /**
     * <p>Failure reason, or null if not failed.
     *
     * @return the failure reason, or null if not failed
     */
    public String getFailReason();

    /**
     * <p>If synchronized on this, fails with
     * deadlocks from all over via {@code CSFI.isEstablished()}.
     * Also {@code CSFI.getFramedAveragePeerClockSkew()}.
     *
     * @return is the handshake complete and valid?
     */
    public boolean isComplete();

    /**
     * <p>NTCP version.
     * @return 1, 2, or 0 if unknown
     * @since 0.9.35
     */
    public int getVersion();

    /**
     * <p>Release resources on timeout.
     * @param reason the text logged with the warning and returned by {@link #getFailReason()}
     * @param e may be null
     * @since 0.9.16
     */
    public void close(String reason, Exception e);

}
