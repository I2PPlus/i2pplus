/* I2PSOCKSTunnel is released under the terms of the GNU GPL,
 * with an additional exception.  For further details, see the
 * licensing terms in I2PTunnel.java.
 *
 * Copyright (c) 2004 by human
 */
package net.i2p.socks;

/**
 * <p>Constants for SOCKS4 protocol.
 *
 * @since 0.9.33 Moved out of net.i2p.i2ptunnel.socks.SOCKS4aServer
 */
public class SOCKS4Constants {

    /** <p>Utility class, not intended for instantiation. */
    private SOCKS4Constants() {}

    /**
     * <p>SOCKS_VERSION_4.
     */
    public static final int SOCKS_VERSION_4 = 0x04;

    /*
     * Some namespaces to enclose SOCKS protocol codes
     */
    /**
     * <p>SOCKS4 command codes.
     *
     * @since 0.9.33
     */
    public static class Command {
        /**
         * <p>The command codes are static, so an instance carries nothing.
         */
        public Command() {}

        /**
         * <p>Command code asking the proxy to open a TCP connection.
         */
        public static final int CONNECT = 0x01;
        /**
         * <p>Command code asking the proxy to listen for an inbound connection.
         */
        public static final int BIND = 0x02;
    }

    /**
     * <p>SOCKS4 reply codes.
     *
     * @since 0.9.33
     */
    public static class Reply {
        /**
         * <p>The reply codes are static, so an instance carries nothing.
         */
        public Reply() {}

        /**
         * <p>Reply code reporting the request was granted.
         */
        public static final int SUCCEEDED = 0x5a;
        /**
         * <p>Reply code reporting the target connection was refused or failed.
         */
        public static final int CONNECTION_REFUSED = 0x5b;
    }
}
