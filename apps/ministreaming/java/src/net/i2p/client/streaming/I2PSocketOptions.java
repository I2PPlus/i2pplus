package net.i2p.client.streaming;

/**
 * Define the configuration for streaming and verifying data on the socket.
 * Use {@link net.i2p.client.streaming.I2PSocketManager#buildOptions} to get one of these.
 */
public interface I2PSocketOptions {
    /** How much data will we accept that hasn't been written out yet. */
    public static final String PROP_BUFFER_SIZE = "i2p.streaming.bufferSize";
    /**
     * Base time to wait for the ACK from a SYN, in milliseconds, before any
     * adaptive scaling is applied.  Default 30 seconds; a value &lt;= 0 turns
     * the connect timeout off, so the handshake is not given up on a timer.
     * The effective connect window adds the connect delay on the delayed-SYN
     * path, is scaled by the router's connect timeout multiplier, and is capped
     * by {@link #PROP_MAX_CONNECT_TIMEOUT}.
     */
    public static final String PROP_CONNECT_TIMEOUT = "i2p.streaming.connectTimeout";
    /**
     * Absolute cap on the time an outbound connect will wait for a SYN ACK,
     * in milliseconds.  When set per-connection, overrides the router-wide
     * {@code i2p.streaming.maxConnectTimeout} default; when absent, the global
     * value applies.
     * @since 0.9.71+
     */
    public static final String PROP_MAX_CONNECT_TIMEOUT = "i2p.streaming.maxConnectTimeout";
    /**
     * Boolean, default false. When true, this connect ignores the escalating
     * per-destination connect cooldown and reaches the fabric anyway.
     * <p>A failed connect records a strike against the destination and the next
     * connect to it inside the window is refused before a SYN is queued. That is
     * right for a caller about to retry over the same path, and wrong for a
     * caller part-way through a tunnel-failover walk: the walk reaches this one
     * destination over a different outbound tunnel, and a strike earned by the
     * first leg would refuse the rest of it.
     *
     * @since 0.9.72+
     */
    public static final String PROP_SKIP_CONNECT_COOLDOWN =
        "i2p.streaming.skipConnectCooldown";
    /** How long to block on read. */
    public static final String PROP_READ_TIMEOUT = "i2p.streaming.readTimeout";
    /** How long to block on write/flush. */
    public static final String PROP_WRITE_TIMEOUT = "i2p.streaming.writeTimeout";
    /**
     * If set, the profile used to prioritize packets on the network.
     * One of the PROFILE_ constants below.
     * @since 0.9.66 promoted from ConnectionOptions
     */
    public static final String PROP_PROFILE = "i2p.streaming.profile";
    /**
     * Profile for bulk transfers (normal downloads/uploads).
     * @since 0.9.66 promoted from ConnectionOptions
     */
    public static final int PROFILE_BULK = 1;
    /**
     * Profile for interactive traffic (latency-sensitive, e.g. SSH).
     * @since 0.9.66 promoted from ConnectionOptions
     */
    public static final int PROFILE_INTERACTIVE = 2;
    /**
     * Base time to wait for the ACK from a SYN, in milliseconds.
     *
     * This is the configured value only.  The effective connect window adds the
     * connect delay on the delayed-SYN path, is scaled by the router's connect
     * timeout multiplier, and is capped at {@link #PROP_MAX_CONNECT_TIMEOUT}
     * (75 seconds by default), so a configured value above that cap waits no
     * longer than the cap.
     *
     * Default 30 seconds.
     *
     * @return milliseconds to wait, or a non-positive value for no connect
     *         timeout, i.e. the handshake is not given up on a timer
     */
    public long getConnectTimeout();

    /**
     * Define how long we will wait for the ACK from a SYN, in milliseconds.
     *
     * The value is the base window only; see {@link #getConnectTimeout} for
     * how the effective window is derived.
     *
     * Default 30 seconds.
     *
     * @param ms timeout in ms, &lt;= 0 for no connect timeout
     */
    public void setConnectTimeout(long ms);

    /**
     * The absolute cap on how long an outbound connect waits for the ACK of its
     * SYN, in milliseconds. The effective window is the connect timeout scaled
     * by the router's connect-timeout multiplier, then held down by this cap —
     * so a caller that must not wait longer than its own budget sets both, and
     * the scaling cannot walk past the cap.
     *
     * <p>0 (the default) is not a cap: the router-wide
     * {@link #PROP_MAX_CONNECT_TIMEOUT} value applies instead.
     *
     * @return cap in ms, or 0 to use the router-wide default
     * @since 0.9.72+
     */
    public long getMaxConnectTimeout();

    /**
     * Set the absolute cap on how long an outbound connect waits for the ACK of
     * its SYN. Overrides the router-wide {@link #PROP_MAX_CONNECT_TIMEOUT}
     * value for this socket.
     *
     * @param ms cap in ms, or &lt;= 0 to use the router-wide default
     * @since 0.9.72+
     */
    public void setMaxConnectTimeout(long ms);

    /**
     * What is the longest we'll block on the input stream while waiting
     * for more data.  If this value is exceeded, the read() throws
     * SocketTimeoutException.
     *
     * WARNING: Default -1 (unlimited), which is probably not what you want.
     *
     * @return timeout in ms, 0 for nonblocking, -1 for forever
     */
    public long getReadTimeout();

    /**
     * What is the longest we'll block on the input stream while waiting
     * for more data.  If this value is exceeded, the read() throws
     * SocketTimeoutException.
     *
     * WARNING: Default -1 (unlimited), which is probably not what you want.
     *
     * @param ms timeout in ms, 0 for nonblocking, -1 for forever
     */
    public void setReadTimeout(long ms);

    /**
     * How much data will we accept that hasn't been written out yet.  After
     * this amount has been exceeded, subsequent .write calls will block until
     * either some data is removed or the connection is closed.  If this is
     * less than or equal to zero, there is no limit (warning: can eat ram).
     *
     * Default is platform-dependent: 512 KB on a slow system or one with less
     * than 512 MB of memory, otherwise 1 MB.
     *
     * @return buffer size limit, in bytes
     */
    public int getMaxBufferSize();

    /**
     * How much data will we accept that hasn't been written out yet.  After
     * this amount has been exceeded, subsequent .write calls will block until
     * either some data is removed or the connection is closed.  If this is
     * less than or equal to zero, there is no limit (warning: can eat ram).
     *
     * Default is platform-dependent: 512 KB on a slow system or one with less
     * than 512 MB of memory, otherwise 1 MB.
     *
     * @param numBytes How much data will we accept that hasn't been written out yet.
     */
    public void setMaxBufferSize(int numBytes);

    /**
     * What is the longest we'll block on the output stream while waiting
     * for the data to flush.  If this value is exceeded, the write() throws
     * InterruptedIOException.  If this is less than or equal to zero, there
     * is no timeout.
     *
     * Default -1 (unlimited)
     *
     * @return wait time to block on the output stream while waiting for the data to flush.
     */
    public long getWriteTimeout();

    /**
     * What is the longest we'll block on the output stream while waiting
     * for the data to flush.  If this value is exceeded, the write() throws
     * InterruptedIOException.  If this is less than or equal to zero, there
     * is no timeout.
     *
     * Default -1 (unlimited)
     *
     * @param ms wait time to block on the output stream while waiting for the data to flush.
     */
    public void setWriteTimeout(long ms);

    /**
     * The remote port.
     * @return Default I2PSession.PORT_UNSPECIFIED (0) or PORT_ANY (0)
     * @since 0.8.9
     */
    public int getPort();

    /**
     * The remote port.
     * @param port 0 - 65535
     * @since 0.8.9
     */
    public void setPort(int port);

    /**
     * The local port.
     * @return Default I2PSession.PORT_UNSPECIFIED (0) or PORT_ANY (0)
     * @since 0.8.9
     */
    public int getLocalPort();

    /**
     * The local port.
     * Zero (default) means you will receive traffic on all ports.
     * Nonzero means you will get traffic ONLY for that port, use with care,
     * as most applications do not specify a remote port.
     * @param port 0 - 65535
     * @since 0.8.9
     */
    public void setLocalPort(int port);

    /**
     * Is this connect exempt from the escalating per-destination connect
     * cooldown?
     * <p>See {@link #PROP_SKIP_CONNECT_COOLDOWN}. A refusal is what stops a
     * caller from hammering a destination it just failed to reach; a
     * tunnel-failover walk is not that caller, and refusing its later legs is
     * what leaves the walk's other outbound tunnels untried. Measured on a live
     * router on 2026-12-06: 138 walks stopped at leg 1 of 4 and 15 reached leg 2.
     *
     * @return true when this connect ignores a running cooldown
     * @since 0.9.72+
     */
    public boolean getSkipConnectCooldown();

    /**
     * Exempt this connect from the escalating per-destination connect cooldown.
     *
     * @param skip true to connect while the destination is cooling down
     * @since 0.9.72+
     */
    public void setSkipConnectCooldown(boolean skip);
}
