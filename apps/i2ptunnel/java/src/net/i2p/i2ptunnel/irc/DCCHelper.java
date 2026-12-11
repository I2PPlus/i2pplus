package net.i2p.i2ptunnel.irc;

/**
 * <p>Hooks to create and maintain DCC client and server tunnels.
 *
 * @since 0.8.9
 */
public interface DCCHelper {

    /**
     * <p>Is the DCC helper enabled?
     *
     * @return true if enabled
     */
    public boolean isEnabled();

    /**
     * <p>String to put in the outgoing DCC.
     *
     * @return the b32 hostname string
     */
    public String getB32Hostname();

    /**
     * <p>Our IP address (taken from the socket), must be IPv4.
     *
     * @return the local IP address bytes
     */
    public byte[] getLocalAddress();

    /**
     * <p>An outgoing DCC request.
     *
     * @param ip local irc client IP
     * @param port local irc client port
     * @param type string
     * @return local DCC server i2p port or -1 on error
     */
    public int newOutgoing(byte[] ip, int port, String type);

    /**
     * <p>An incoming DCC request.
     *
     * @param b32 remote dcc server b32 address
     * @param port remote dcc server I2P port
     * @param type string
     * @return local DCC client tunnel port or -1 on error
     */
    public int newIncoming(String b32, int port, String type);

    /**
     * <p>An outgoing RESUME request.
     *
     * @param port local DCC client tunnel port
     * @return remote DCC server i2p port or -1 on error
     */
    public int resumeOutgoing(int port);

    /**
     * <p>An incoming RESUME request.
     *
     * @param port local dcc server I2P port
     * @return local IRC client DCC port or -1 on error
     */
    public int resumeIncoming(int port);

    /**
     * <p>An outgoing ACCEPT response.
     *
     * @param port local irc client DCC port
     * @return local DCC server i2p port or -1 on error
     */
    public int acceptOutgoing(int port);

    /**
     * <p>An incoming ACCEPT response.
     *
     * @param port remote dcc server I2P port
     * @return local DCC client tunnel port or -1 on error
     */
    public int acceptIncoming(int port);

}
