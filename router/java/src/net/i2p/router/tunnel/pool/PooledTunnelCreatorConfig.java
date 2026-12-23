package net.i2p.router.tunnel.pool;

import java.util.Properties;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.tunnel.TunnelCreatorConfig;

/**
 * <p>Data about a tunnel we created.
 */
public class PooledTunnelCreatorConfig extends TunnelCreatorConfig {
    /** <p>The pool this config belongs to. */
    private final TunnelPool _pool;
    /**
     * <p>The gateway tunnel paired with this one, by id only - storing the
     * config itself leads to OOM.
     */
    private TunnelId _pairedGW;
    /** <p>When the tunnel last carried a message. */
    private volatile long _lastActivity;
    /** <p>True to use the tunnel only when nothing better is available. */
    private volatile boolean _lastResort;
    /** <p>True to send through the tunnel without waiting for pacing. */
    private volatile boolean _bypassPacing;
    /**
     * <p>I2NP message ID of the most recent build request sent for this config.
     * <p>This is the join key between the send side ({@code BuildRequestor}
     * logs it as {@code (MsgID ...)}, on both the direct and exploratory send
     * paths) and the expiry side ({@code
     * BuildExecutor.logExpiredBuildWarn} logs it as {@code Request MsgID: ...}), so
     * a build that expires unanswered can be attributed to a specific send.
     * Without it, "established, silent" is indistinguishable between a hop that
     * never answered and a reply that was lost, which is why no amount of
     * deadline tuning could be shown to help.
     * <p>0 means not yet sent, or not a {@code PooledTunnelCreatorConfig}.
     * Written on the build executor thread and read on the expiry path, hence
     * volatile; a stale read costs only a missing correlation ID, never
     * correctness.
     *
     * @since 0.9.71+
     */
    private volatile long _lastRequestMsgId;
    /**
     * <p>How the build request for this tunnel left the router, one of the
     * {@code REQUEST_PATH_*} constants, or 0 before any request was sent.
     * <p>An unanswered build has two unrelated causes - the session that carried the
     * request died on the way, or the peer sat on a live session and answered nothing
     * - and after the deadline they look identical, because the session state has
     * moved by then. Recording how the request left, at the moment it left, is what
     * lets the expiry sweep tell them apart: 1,207 builds expired unanswered on a live
     * router in 19 minutes, every one sent to a named peer, and none of them could be
     * attributed to a cause.
     * <p>Written on the build requestor thread, read on the expiry sweep, hence
     * volatile; a stale read costs one mis-attributed sample, never correctness.
     *
     * @since 0.9.72+
     */
    private volatile int _requestPath;
    /**
     * <p>The request went direct, over a session already established with the first
     * hop, so a reply had a path back and the hop is what failed to use it.
     *
     * @since 0.9.72+
     */
    static final int REQUEST_PATH_SESSION = 1;
    /**
     * <p>The request went direct while the session to the first hop was still being
     * established, so the handshake, not the hop's silence, is the likely cause.
     *
     * @since 0.9.72+
     */
    static final int REQUEST_PATH_HANDSHAKE = 2;
    /**
     * <p>The request was routed through an exploratory outbound tunnel, so no direct
     * session carried it and the tunnel endpoint is on the path.
     *
     * @since 0.9.72+
     */
    static final int REQUEST_PATH_TUNNEL = 3;
    /**
     * <p>The tunnel that carried the most recent build request for this config, when
     * the request left through one of our own tunnels rather than a session
     * ({@link #REQUEST_PATH_TUNNEL}).
     * <p>The carrier's own lifetime is what the deadline has to ask about: a request
     * riding a tunnel that reaches its end inside the reply window cannot be answered
     * however healthy the hop at the far end is. On a live router on 2026-12-23, 402
     * of 646 unanswered builds left through one of our tunnels, and nothing in the log
     * said whether that tunnel was still there when the reply was due - which is the
     * difference between a carrier to re-pick and a hop to penalise.
     * <p>Written on the build requestor thread, read on the expiry sweep, hence
     * volatile; a stale read costs one mis-attributed sample, never correctness.
     *
     * @since 0.9.72+
     */
    private volatile TunnelInfo _requestCarrier;
    /** <p>Quiet time past which the tunnel counts as inactive: 30 seconds. */
    private static final long ACTIVITY_TIMEOUT = 30*1000L;

    /**
     * <p>Creates a new instance of PooledTunnelCreatorConfig.
     *
     * @param ctx the router context supplying the transport and profile lookups
     * @param length the tunnel length in hops, 1 minimum (a 0-hop tunnel is length 1)
     * @param isInbound true for a client inbound tunnel, false for an outbound one
     * @param destination may be null
     * @param pool the owning pool, never null
     */
    public PooledTunnelCreatorConfig(RouterContext ctx, int length, boolean isInbound, Hash destination, TunnelPool pool) {
        super(ctx, length, isInbound, destination);
        _pool = pool;
        _lastActivity = System.currentTimeMillis();
        String nickname = pool.getSettings().getDestinationNickname();
        if (nickname != null) {
            setDestinationNickname(nickname);
        }
    }

    /**
     * <p>Record that a test of this tunnel succeeded, as TestJob does after a round trip.
     * @param ms the round-trip time of the successful tunnel test, in milliseconds
     */
    public void testJobSuccessful(int ms) {testSuccessful(ms);}

    /**
     * <p>The tunnel failed a test, so (maybe) stop using it.
     */
    @Override
    public boolean tunnelFailed() {
        boolean rv = super.tunnelFailed();
        if (!rv) {
            // remove us from the pool (but not the dispatcher) so that we aren't
            // selected again.  _expireJob is left to do its thing, in case there
            // are any straggling messages coming down the tunnel
            // Todo: Maybe delay or prevent failing if we are near tunnel build capacity,
            // to prevent collapse (loss of all tunnels)
            _pool.tunnelFailed(this);
        }
        return rv;
    }

    /**
     * <p>We failed to contact the first hop for an outbound tunnel,
     * so immediately stop using it.
     * For outbound non-zero-hop tunnels only.
     * <p>
     * Does not blame any peer: first-hop send failures are local congestion,
     * not a dead peer.  Proportional blame still accumulated ~50 points per
     * failure per hop — 8 consecutive failures banlisted the first hop and
     * collapsed the pool.
     *
     * @since 0.9.53
     */
    @Override
    public void tunnelFailedFirstHop() {
        if (isInbound() || getLength() <= 1) {return;}
        super.tunnelFailedFirstHop();
        _pool.tunnelFailedWithoutBlame(this);
    }

    /**
     * <p>Re-warm the session to the first hop of an outbound tunnel whose send
     * failures are approaching the fatal threshold.  A direct transport send
     * forces the connection up again, so the next tunnel message is not
     * queued behind a stale session.
     * <p>
     * Gated by {@link #shouldPreConnect(int)}, so the DatabaseLookupMessage
     * round-trip only ever reaches a hop the router has not yet given up on.
     *
     * @param streak the current first-hop failure streak
     * @since 0.9.71+
     */
    @Override
    public void firstHopSendFailureStreak(int streak) {
        if (isInbound() || getLength() <= 1) {return;}
        if (!shouldPreConnect(streak)) {return;}
        TunnelPeerSelector.preConnectTo(_context, getPeer(1));
    }

    /**
     * <p>Whether a first-hop send-failure streak warrants a pre-connect re-warm.
     * <p>
     * Fires only on the strike immediately below
     * {@link #FIRST_HOP_FAILURE_THRESHOLD} — the last point at which the
     * tunnel is still alive to benefit.  Earlier strikes have not yet
     * committed to blaming the peer, so a round-trip would only add load to a
     * path that may merely be congested; the threshold strike itself retires
     * the tunnel as soon as the hook returns, so re-warming there would send
     * a lookup to a hop the router has already decided to blame.
     *
     * @param streak the current first-hop failure streak
     * @return true if the first-hop session should be re-warmed
     * @since 0.9.71+
     */
    static boolean shouldPreConnect(int streak) {
        return streak == FIRST_HOP_FAILURE_THRESHOLD - 1;
    }

    /**
     * <p>Get the extra options configured on the owning pool.
     *
     * @return the pool's unknown options, never null
     */
    @Override
    public Properties getOptions() {return _pool.getSettings().getUnknownOptions();}

    /**
     * <p>Get the pool this tunnel belongs to.
     *
     * @return the owning pool, never null
     */
    public TunnelPool getTunnelPool() {return _pool;}

    /**
     * <p>Test whether this tunnel was built because the pool had nothing else.
     *
     * @return true if this tunnel was built as a last-resort fallback
     * @since 0.9.69+
     */
    public boolean isLastResort() {return _lastResort;}

    /**
     * <p>Mark this tunnel as a last-resort fallback.
     * @since 0.9.69+
     */
    public void setLastResort() {_lastResort = true;}

    /**
     * <p>Test whether this build may ignore the per-peer in-flight guard.
     *
     * @return true if this build bypasses the per-peer in-flight guard in
     * @since 0.9.71+
     */
    public boolean isBypassPacing() {return _bypassPacing;}

    /**
     * <p>Mark this build as emergency recovery: it must be sent even if the
     * first-hop peer already has a build in flight.  Set by the pool when
     * it has zero usable tunnels and cannot wait for the guard to clear.
     * @since 0.9.71+
     */
    public void setBypassPacing() {_bypassPacing = true;}

    /**
     * <p>Record activity on this tunnel (message processed).
     * @since 0.9.69+
     */
    public void recordActivity() {_lastActivity = System.currentTimeMillis();}

    /**
     * <p>Get the time this tunnel last processed a message.
     *
     * @return timestamp of last activity, or 0 if never used
     * @since 0.9.69+
     */
    public long getLastActivity() {return _lastActivity;}

    /**
     * <p>Test whether this tunnel has been used recently enough to count as live.
     *
     * @return true if this tunnel has been recently active (within ACTIVITY_TIMEOUT)
     * @since 0.9.69+
     */
    public boolean isRecentlyActive() {
        return System.currentTimeMillis() - _lastActivity < ACTIVITY_TIMEOUT;
    }

    /**
     * <p>The ID of the gateway of the paired tunnel used to send/receive the build request.
     *
     * @param gw for paired inbound, the GW rcv tunnel ID; for paired outbound, the GW send tunnel ID.
     * @since 0.9.53
     */
    public void setPairedGW(TunnelId gw) {_pairedGW = gw;}

    /**
     * <p>The ID of the gateway of the paired tunnel used to send/receive the build request.
     *
     * @return for paired inbound, the GW rcv tunnel ID; for paired outbound, the GW send tunnel ID.
     * null if not previously set
     * @since 0.9.53
     */
    public TunnelId getPairedGW() {return _pairedGW;}

    /**
     * <p>Record the I2NP message ID of a build request just sent for this config.
     * <p>A config may be retried, so this holds the most recent attempt rather
     * than the first; the expiry report wants the send that actually went out.
     *
     * @param msgId the {@code getUniqueId()} of the {@code TunnelBuildMessage}
     *              handed to the transport or dispatcher
     * @since 0.9.71+
     */
    public void setLastRequestMsgId(long msgId) {if (msgId != 0) {_lastRequestMsgId = msgId;}}

    /**
     * <p>The I2NP message ID of the most recent build request sent for this config.
     *
     * @return the message ID, or 0 if no request has been sent yet
     * @since 0.9.71+
     */
    public long getLastRequestMsgId() {return _lastRequestMsgId;}

    /**
     * <p>Record how a build request for this config left the router.
     *
     * @param path one of {@link #REQUEST_PATH_SESSION}, {@link #REQUEST_PATH_HANDSHAKE}
     *             or {@link #REQUEST_PATH_TUNNEL}
     * @since 0.9.72+
     */
    void setRequestPath(int path) {_requestPath = path;}

    /**
     * <p>How the most recent build request for this config left the router.
     *
     * @return the {@code REQUEST_PATH_*} constant, or 0 if no request was sent
     * @since 0.9.72+
     */
    int getRequestPath() {return _requestPath;}

    /**
     * <p>Record the tunnel a build request was dispatched into, when it left through
     * one of our own tunnels rather than a session.
     * <p>A config may be retried, so this holds the most recent attempt, matching
     * {@link #setRequestPath(int)}.
     *
     * @param carrier the outbound tunnel the request was dispatched into; null clears
     *                it, for a send that did not ride a tunnel
     * @since 0.9.72+
     */
    void setRequestCarrier(TunnelInfo carrier) {_requestCarrier = carrier;}

    /**
     * <p>The tunnel that carried the most recent build request for this config.
     *
     * @return the carrier tunnel, or null when the request left over a session or no
     *         send was recorded
     * @since 0.9.72+
     */
    TunnelInfo getRequestCarrier() {return _requestCarrier;}

}
