package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.Hash;
import net.i2p.data.TunnelId;

/**
 * <p>Defines the information associated with a tunnel.
 */
public interface TunnelInfo {
    /**
     * <p>The tunnel's own name for log output - the nickname and short destination
     * in brackets, with no role or class prefix, for a sentence that already
     * says what kind of tunnel it is.
     *
     * @return " [nick / hash]" or " [hash]", or "" for an exploratory tunnel,
     *         which has no destination to name
     * @since 0.9.72+
     */
    public String toShortName();

    /**
     * <p>The nickname the operator gave the destination this tunnel belongs to, if
     * any. A log line names a tunnel by this rather than by its destination when
     * the destination is our own - a reply going back out the tunnel it arrived
     * on belongs to us, and our own hash in a shared log is a permanent
     * identifier that names nothing to the reader.
     *
     * @return the nickname, or null if the tunnel's destination has none
     * @since 0.9.72+
     */
    public String getDestinationNickname();

    /**
     * <p>How many peers are there in the tunnel (including the creator)?
     *
     * @return the number of hops, counting ourselves if we are the gateway
     */
    public int getLength();

    /**
     * <p>The tunnelId that the given hop receives messages on.
     * The gateway is hop 0.
     *
     * @param hop zero-based position in the tunnel, 0 being the gateway
     * @return the receive tunnel id
     */
    public TunnelId getReceiveTunnelId(int hop);
    /**
     * <p>The tunnelId that the given hop sends messages on.
     * The gateway is hop 0.
     *
     * @param hop zero-based position in the tunnel, 0 being the gateway
     * @return the send tunnel id
     */
    public TunnelId getSendTunnelId(int hop);

    /**
     * <p>The peer at the given hop. The gateway is hop 0.
     *
     * @param hop zero-based position in the tunnel, 0 being the gateway
     * @return the router hash at that position
     */
    public Hash getPeer(int hop);

    /**
     * <p>For convenience.
     *
     * @return getPeer(0)
     * @since 0.8.9
     */
    public Hash getGateway();

    /**
     * <p>For convenience.
     *
     * @return getPeer({@link #getLength()} - 1)
     * @since 0.8.9
     */
    public Hash getEndpoint();

    /**
     * <p>For convenience.
     *
     * @return {@link #isInbound()} ? getGateway() : getEndpoint()
     * @since 0.8.9
     */
    public Hash getFarEnd();

    /**
     * <p>Is this an inbound tunnel?
     *
     * @return true if peers at the far end send to us through this tunnel
     */
    public boolean isInbound();

    /**
     * <p>If this is a client tunnel, what destination is it for?
     *
     * @return the destination hash this tunnel serves, or null for a router tunnel
     */
    public Hash getDestination();

    /**
     * <p>The tunnel's expiration time.
     *
     * @return expiration time in milliseconds since epoch
     */
    public long getExpiration();

    /**
     * <p>Record that the tunnel successfully processed a test with the given response time.
     *
     * @param responseTime the response time in milliseconds
     */
    public void testSuccessful(int responseTime);

    /**
     * <p>The count of messages that have been processed through this tunnel.
     *
     * @return the number of processed messages
     */
    public int getProcessedMessagesCount();

    /**
     * <p>Number of bytes known to have travelled through the tunnel in its lifetime.
     *
     * @return the verified byte total accumulated over the tunnel's lifetime
     */
    public long getVerifiedBytesTransferred();

    /**
     * <p>Increment the verified byte count for data successfully sent through the tunnel.
     *
     * @param numBytes the number of bytes to add to the verified total
     */
    public void incrementVerifiedBytesTransferred(int numBytes);

    /**
     * <p>The bytes taken off this tunnel by us in its lifetime.
     * <p>This is the traffic counter, recorded by whichever hop of the tunnel we
     * hold. The verified total above is a different figure: it is credited only at
     * the sites that prove a tunnel has carried real traffic, so it is not a
     * measure of what the tunnel carried.
     *
     * @return the received bytes, never negative
     * @since 0.9.72+
     */
    public long getProcessedBytesIn();

    /**
     * <p>The bytes we put onto this tunnel in its lifetime.
     *
     * @return the sent bytes, never negative
     * @since 0.9.72+
     */
    public long getProcessedBytesOut();

    /**
     * <p>Record that the tunnel carried real (non-test) traffic.  Updated only
     * at the real traffic delivery sites. Inbound data arrival
     * (InboundEndpointProcessor) and outbound message dispatch
     * (OutboundClientMessageOneShotJob) — never by TestJob, so test traffic
     * cannot pollute the proof that the tunnel works.
     * @since 0.9.71+
     */
    public void recordRealTraffic();

    /**
     * <p>When the tunnel last carried real traffic.
     * @return the timestamp, or 0 if it never carried real traffic
     * @since 0.9.71+
     */
    public long getLastRealTraffic();

    /**
     * <p>Did we reuse this tunnel?
     *
     * @return true if the tunnel came from an existing pool rather than a fresh build
     * @since 0.8.11
     */
    public boolean wasReused();

    /**
     * <p>Note that we reused this tunnel.
     *
     * @since 0.8.11
     */
    public void setReused();

    /**
     * <p>Has the tunnel failed completely?
     *
     * @return the tunnel failed
     * @since 0.9.53 copied from TunnelCreatorConfig
     */
    public boolean getTunnelFailed();

    /**
     * <p>The current test status of this tunnel for UI display.
     *
     * @return the current test status (UNTESTED, TESTING, GOOD, FAILING, or FAILED)
     * @since 0.9.68+
     */
    public TunnelTestStatus getTestStatus();

    /**
     * <p>The test status when a test is started.
     * Called by TestJob when beginning a tunnel test.
     *
     * @since 0.9.68+
     */
    public void setTestStarted();

    /**
     * <p>The test status when a test fails.
     * Called by TestJob when a tunnel test fails.
     *
     * @since 0.9.68+
     */
    public void setTestFailed();

    /**
     * <p>Mark this tunnel FAILING without consulting the hard-failure counter.
     * Used when a tunnel is retained in the pool on a basis that does not
     * increment {@link #getConsecutiveFailures} — soft send timeouts, for
     * example — so {@link #setTestFailed} would still report GOOD. Without
     * this the retained tunnel stays selectable and keeps being handed work.
     *
     * @since 0.9.71+
     */
    public void setTestFailing();

    /**
     * <p>The number of consecutive test failures.
     *
     * @return the count of consecutive failures
     * @since 0.9.68+
     */
    public int getConsecutiveFailures();

    /**
     * <p>Increment the failure count without triggering pool removal or reuse flag.
     * Used when a previously GOOD tunnel fails a retest or a data-phase send —
     * we want to track the failure for selection deprioritization but keep the
     * tunnel alive for further testing and data delivery.
     *
     * @since 0.9.71+
     */
    public void incrementTestFailures();

    /**
     * <p>Increment the soft (best-effort timeout) failure count only.
     * Soft status-3 timeouts must not touch the hard/test counter that
     * drives {@link #getTunnelFailed} and selection gates.
     *
     * @since 0.9.71+
     */
    public void incrementSoftFailures();

    /**
     * <p>Soft best-effort timeout count (status 3). Independent of
     * {@link #getConsecutiveFailures}.
     *
     * @return the soft failure count
     * @since 0.9.71+
     */
    public int getSoftFailures();

    /**
     * <p>The latency of the last tunnel test.
     *
     * @return latency in milliseconds, or -1 if not available
     * @since 0.9.68+
     */
    public int getLastLatency();

    /**
     * <p>The tunnel's expiration time.
     * Allows proactive tunnel cleanup by marking tunnels for expiry.
     *
     * @param when expiration time in milliseconds since epoch
     * @since 0.9.69+
     */
    public void setExpiration(long when);

    /**
     * <p>Whether this tunnel held a transport session to its local hop when it was
     * built, recorded once when the tunnel entered the pool.
     * <p>A tunnel cannot complete a build without a session to the peer it sends
     * through, so a true here means the session has since gone away rather than
     * never having existed. That distinction is what lets the pool tell a zombie
     * tunnel from one whose session is still coming up: reading the current
     * session state alone cannot separate the two, and a pool excluding a fifth of
     * its live slots on its own reconnects would be worse than missing a zombie.
     * <p>False when the fact was never recorded, in which case the pool declines to
     * attribute a loss rather than risk excluding a live tunnel.
     *
     * @return true when a local-hop session was established at build time
     * @since 0.9.71+
     */
    public boolean hadLocalHopSession();

    /**
     * <p>When this tunnel's local transport session was first seen missing, or 0 when
     * it is present or was never observed missing.
     *
     * <p>A zombie tunnel — one whose local session is gone but which is still in the
     * pool — occupies a slot that carries nothing until the normal pruning walk
     * removes it, and every health count has to exclude it on the way past. The
     * timestamp is what lets the pool tell a transient loss, which recovers on its
     * own, from a sustained one that is only costing a slot. Dropping on the first
     * observation would trade the wasted slot for rebuild churn, since a peer whose
     * session is re-establishing is not a peer to build away from.
     *
     * <p>Recorded by the pool's health walk and cleared when the session returns, so
     * a value here survives across passes and measures duration rather than being
     * reset on each lookup. Zero means never observed missing.
     *
     * @return the time in ms the session was first seen missing, or 0
     * @since 0.9.71+
     */
    public long getLocalHopMissingSince();

    /**
     * <p>Record or clear when this tunnel's local transport session was first seen
     * missing.
     *
     * @param when the time in ms the session was first seen missing, or 0 to mark
     *             the session present
     * @since 0.9.71+
     */
    public void setLocalHopMissingSince(long when);

    /**
     * <p>Record whether this tunnel held a transport session to its local hop at build
     * time. Called once, by the pool, as the tunnel is added.
     *
     * @param established the session state observed when the tunnel entered the pool
     * @since 0.9.71+
     */
    public void setLocalHopSessionEstablished(boolean established);
}
