package net.i2p.router.tunnel.pool;

import static net.i2p.router.tunnel.pool.BuildExecutor.Result.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.EmptyProperties;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.ShortTunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildMessageBase;
import net.i2p.data.i2np.VariableTunnelBuildMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.crypto.ratchet.MuxedPQSKM;
import net.i2p.router.crypto.ratchet.MuxedSKM;
import net.i2p.router.crypto.ratchet.RatchetSKM;
import net.i2p.router.networkdb.kademlia.MessageWrapper;
import net.i2p.router.networkdb.kademlia.MessageWrapper.OneTimeSession;
import net.i2p.router.tunnel.HopConfig;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import net.i2p.util.Log;
import net.i2p.util.VersionComparator;

/**
 * <p>Utility class for creating and dispatching tunnel build request messages.
 * <p>This class handles:
 * <ul>
 * <li>Preparation of tunnel hop IDs</li>
 * <li>Selection of paired or exploratory tunnels for replies</li>
 * <li>Construction of {@link TunnelBuildMessage}, including legacy and
 * new-style (Short/Variable) formats</li>
 * <li>Garlic encryption for inbound builds</li>
 * <li>Timeout and failure handling</li>
 * </ul>
 * <p>Paired tunnels are always used (as of 0.9.50+) to improve client
 * isolation and prevent correlation across tunnel pools.
 */
public abstract class BuildRequestor {

    /** <p>Prevents instantiating the utility class. */
    private BuildRequestor() {}

    /** <p>Oldest version with the new tunnel build messages. */
    private static final String MIN_NEWTBM_VERSION = "0.9.51";
    /** <p>Developer switch for the variable build records. */
    private static final boolean SEND_VARIABLE = true;
    /** <p>Build records sent by the short variant. */
    private static final int SHORT_RECORDS = 4;
    /** <p>5 records (~2600 bytes) fit well within 3 tunnel messages. */
    private static final int MEDIUM_RECORDS = 5;
    /** <p>Property to enable/disable pre-connect fallback on build failure. */
    static final String PROP_PRECONNECT_ENABLED = "i2p.tunnel.preConnect.enabled";
    /** <p>Default: true. */
    private static final boolean PROP_PRECONNECT_ENABLED_DEFAULT = true;
    /**
     * <p>Pre-connect retries one tunnel may spend per window. The fallback
     * re-dispatches the whole build, so more than one retry per window buys
     * nothing when the first hop is simply dead.
     */
    static final int MAX_PRECONNECT_RETRIES = 1;
    /**
     * <p>How long a spent pre-connect retry is remembered. Longer than two request
     * timeouts, so a runaway first-hop loop hits the cap, while isolated
     * failures minutes apart still get their retry.
     */
    static final long PRECONNECT_RETRY_WINDOW_MS = 2 * 60 * 1000L;

    /** <p>Context the cached config values came from. */
    private static volatile RouterContext _cfgCtx;
    /** <p>When the config values were last read. */
    private static volatile long _cfgRefreshed;
    /** <p>Cached build reply timeout, in ms. */
    private static volatile int _cachedRequestTimeout;
    /** <p>Cached first hop reply timeout, in ms. */
    private static volatile int _cachedFirstHopTimeout;
    /** <p>Time the cached config values stay valid. */
    private static final long CONFIG_REFRESH_MS = 30 * 1000L;

    /**
     * <p>Tuned build timeouts, -1 = use router config.
     * Set by the Tuner when autotuning the corresponding build params.
     * @since 0.9.71+
     */
    private static volatile int _tunedRequestTimeout = -1;
    /** <p>Tuner override for the first hop timeout. */
    private static volatile int _tunedFirstHopTimeout = -1;

    /**
     * <p>The band the Tuner may move the first-hop timeout across, and the band
     * the build executor keeps the timeout it dispatches with inside.
     * <p>Those two used to declare their bounds separately - the Tuner tuned 5s
     * to 20s while the executor clamped to 8s to 15s - so the tuner spent its
     * whole range inside a band it could not reach, and the value it persisted
     * read as a setting that was never in force. An explicit
     * {@code i2p.tunnel.build.firstHopTimeout} in router.config is still used as
     * written; the band constrains what the tuner and the adaptive step choose,
     * not what the operator ordered.
     *
     * @since 0.9.72+
     */
    public static final int MIN_FIRST_HOP_TIMEOUT_MS = 8 * 1000;

    /** <p>Upper bound of the first-hop timeout band, see {@link #MIN_FIRST_HOP_TIMEOUT_MS}. @since 0.9.72+ */
    public static final int MAX_FIRST_HOP_TIMEOUT_MS = 15 * 1000;

    /**
     * <p>Bring a requested first-hop timeout into the enforced band.
     * <p>A negative value is the "nothing tuned yet" sentinel and is passed
     * through unchanged, so clearing the override still works.
     *
     * @param ms the timeout asked for, in milliseconds, or negative for none
     * @return the timeout inside {@link #MIN_FIRST_HOP_TIMEOUT_MS} and
     *         {@link #MAX_FIRST_HOP_TIMEOUT_MS}, or the negative input
     * @since 0.9.72+
     */
    static int clampFirstHopTimeout(int ms) {
        return ms < 0 ? ms : Math.max(MIN_FIRST_HOP_TIMEOUT_MS, Math.min(MAX_FIRST_HOP_TIMEOUT_MS, ms));
    }

    /**
     * <p>Set the build request timeout (called by Tuner).
     * @param ms the build request timeout in ms
     * @since 0.9.71+
     */
    public static void setRequestTimeout(int ms) { _tunedRequestTimeout = ms; }
    /**
     * <p>Set the first-hop timeout (called by Tuner). Clamped to the band the
     * executor enforces, so a Tuner range wider than that band cannot ask for a
     * timeout no build will ever use.
     *
     * @param ms the first-hop timeout in ms
     * @since 0.9.71+
     */
    public static void setFirstHopTimeout(int ms) { _tunedFirstHopTimeout = clampFirstHopTimeout(ms); }

    /**
     * <p>Refresh the cached build configuration from properties at most once
     * per CONFIG_REFRESH_MS, or immediately when the context changes.
     * Benign race: duplicate refreshes are idempotent writes.
     *
     * @param ctx the context supplying the clock and the timeout properties
     */
    private static void refreshBuildConfig(RouterContext ctx) {
        long now = ctx.clock().now();
        if (_cfgCtx == ctx && now - _cfgRefreshed < CONFIG_REFRESH_MS)
            return;
        _cachedRequestTimeout = ctx.getProperty("i2p.tunnel.build.requestTimeout", 15*1000);
        _cachedFirstHopTimeout = ctx.getProperty("i2p.tunnel.build.firstHopTimeout", 10*1000);
        _cfgCtx = ctx;
        _cfgRefreshed = now;
    }

    /** <p>Record order for a full length build. */
    private static final List<Integer> ORDER;
    /** <p>Record order for the short build variant. */
    private static final List<Integer> SHORT_ORDER;
    /** <p>Record order for the medium build variant. */
    private static final List<Integer> MEDIUM_ORDER;

    static {
        // Now SAFE to reference SHORT_RECORDS and MEDIUM_RECORDS
        List<Integer> order = new ArrayList<>(TunnelBuildMessageBase.MAX_RECORD_COUNT);
        for (int i = 0; i < TunnelBuildMessageBase.MAX_RECORD_COUNT; i++) {
            order.add(i);
        }
        ORDER = Collections.unmodifiableList(order);

        List<Integer> shortOrder = new ArrayList<>(SHORT_RECORDS);
        for (int i = 0; i < SHORT_RECORDS; i++) {
            shortOrder.add(i);
        }
        SHORT_ORDER = Collections.unmodifiableList(shortOrder);

        List<Integer> mediumOrder = new ArrayList<>(MEDIUM_RECORDS);
        for (int i = 0; i < MEDIUM_RECORDS; i++) {
            mediumOrder.add(i);
        }
        MEDIUM_ORDER = Collections.unmodifiableList(mediumOrder);
    }

    /** <p>Send priority of our own build messages. */
    private static final int PRIORITY = OutNetMessage.PRIORITY_MY_BUILD_REQUEST;

    /**
     * <p>How long we wait for a reply before trying a different pool/peers.
     * Adaptive mechanism in {@link BuildExecutor} adjusts this upward when
     * success rates are low or timeout rates are high.
     * Default: 13s (normal), 18s (slow systems).
     *
     * @param ctx the router context
     * @return request timeout in ms
     */
    public static int getRequestTimeout(RouterContext ctx) {
        int t = _tunedRequestTimeout;
        if (t >= 0) return t;
        refreshBuildConfig(ctx);
        return _cachedRequestTimeout;
    }

    /**
     * <p>How long the OutNetMessage for the first hop gets before
     * TunnelBuildFirstHopFailJob fires. Shorter than request timeout
     * so first-hop failure is detected before the full build timeout.
     * <p>A Tuner override is inside {@link #MIN_FIRST_HOP_TIMEOUT_MS} and
     * {@link #MAX_FIRST_HOP_TIMEOUT_MS} because it is clamped when it is set. A
     * router.config value is returned as written - an operator setting is not
     * second-guessed here - and the build executor's adaptive step keeps the
     * timeout it actually dispatches with inside the band.
     *
     * @param ctx the router context
     * @return first hop timeout in ms
     */
    public static int getFirstHopTimeout(RouterContext ctx) {
        int t = _tunedFirstHopTimeout;
        if (t >= 0) return t;
        refreshBuildConfig(ctx);
        return _cachedFirstHopTimeout;
    }

      /**
       * <p>The peer that will receive the tunnel build request (TBM): the
       * gateway (peer 0) for inbound tunnels, or the next hop (peer 1) for
       * outbound tunnels.  BuildExecutor's per-peer pacing guard must target
       * the same peer the dispatch code sends the request to, so both use
       * this single derivation.
       * <p>Returns null for a config too short to have a hop 1. Exploratory
       * pools build length-1 tunnels whose peer array holds only the gateway,
       * so asking for hop 1 would throw and abandon the build outright — which
       * stops every exploratory pool from populating.
       *
       * @param cfg non-null; may be a short config
       * @return the dispatch target peer, or null if the config has no hop 1
       * @since 0.9.71+
       */
      public static Hash getBuildRequestPeer(PooledTunnelCreatorConfig cfg) {
          return getBuildRequestPeer((TunnelCreatorConfig) cfg);
      }

      /**
       * <p>The same derivation for a config that belongs to no pool, so expiry
       * attribution and the dispatch code cannot disagree about which hop was
       * asked.
       *
       * @param cfg non-null; may be a short config
       * @return the dispatch target peer, or null if the config has no hop 1
       * @since 0.9.72+
       */
      public static Hash getBuildRequestPeer(TunnelCreatorConfig cfg) {
          if (cfg.isInbound()) {return cfg.getPeer(0);}
          return cfg.getLength() > 1 ? cfg.getPeer(1) : null;
      }


    /**
     * <p>Base expiration for the TunnelBuildMessage itself.
     * Randomized per-message by +/- 20s jitter to obscure tunnel length.
     */
    private static final int BUILD_MSG_TIMEOUT = 60*1000;

    /** <p>Proposal 168 minimum bandwidth property key. */
    static final String PROP_MIN_BW = "m";
    /** <p>Proposal 168 required bandwidth property key. */
    static final String PROP_REQ_BW = "r";
    /** <p>Proposal 168 maximum bandwidth property key. */
    static final String PROP_MAX_BW = "l";
    /** <p>Proposal 168 available bandwidth property key. */
    static final String PROP_AVAIL_BW = "b";

    /**
     * <p>Paired tunnels are always used for client tunnels to prevent correlation
     * between different clients or tunnel pools.
     * <p>Historically this was configurable via {@code router.usePairedTunnels},
     * but it is now permanently enabled for security reasons.
     *
     * @return {@code true} always
     */
    private static boolean usePairedTunnels() {
        return true;
    }

    /**
     * <p>Assigns tunnel IDs to each hop in the configuration.
     * For zero-hop tunnels, dummy IDs are assigned to maintain consistency.
     *
     * @param ctx the router context supplying the new tunnel IDs
     * @param cfg tunnel configuration to prepare
     */
    private static void prepare(RouterContext ctx, PooledTunnelCreatorConfig cfg) {
        int len = cfg.getLength();
        boolean isIB = cfg.isInbound();
        for (int i = 0; i < len; i++) {
            HopConfig hop = cfg.getConfig(i);
            if (!isIB && i == 0) {
                // Outbound gateway (us) doesn't receive on a tunnel ID
                if (len <= 1) {
                    TunnelId id = ctx.tunnelDispatcher().getNewOBGWID();
                    hop.setSendTunnelId(id);
                }
            } else {
                TunnelId id;
                if (isIB && len == 1) {
                    id = ctx.tunnelDispatcher().getNewIBZeroHopID();
                } else if (isIB && i == len - 1) {
                    id = ctx.tunnelDispatcher().getNewIBEPID();
                } else {
                    id = new TunnelId(1 + ctx.random().nextLong(TunnelId.MAX_ID_VALUE));
                }
                hop.setReceiveTunnelId(id);
            }
            if (i > 0) {
                cfg.getConfig(i - 1).setSendTunnelId(hop.getReceiveTunnelId());
            }
        }
    }

    /**
     * <p>Initiates a tunnel build request.
     *
     * @param ctx   the router context issuing the build
     * @param cfg   tunnel configuration (must have ReplyMessageId set)
     * @param exec  executor to notify on completion
     * @param firstHopTimeout  adaptive first-hop timeout ms (from BuildExecutor stats)
     * @return {@code true} if request was successfully dispatched
     */
    public static boolean request(RouterContext ctx, PooledTunnelCreatorConfig cfg,
                                  BuildExecutor exec, long firstHopTimeout) {
        prepare(ctx, cfg);

        if (cfg.getLength() <= 1) {
            buildZeroHop(ctx, cfg, exec);
            return true;
        }

        Log log = ctx.logManager().getLog(BuildRequestor.class);
        TunnelPool pool = cfg.getTunnelPool();
        TunnelPoolSettings settings = pool.getSettings();
        boolean isInbound = settings.isInbound();

        TunnelInfo pairedTunnel = selectPairedTunnel(ctx, pool, cfg, exec, log);
        if (pairedTunnel == null) {
            if (log.shouldInfo())
                log.info("Tunnel build failed -> No paired or exploratory tunnel available for " + cfg.toShortString());
            // No blocking sleep here: the BuildExecutor thread serves ALL pools,
            // so sleeping on it stalls every pool's building.  Retries are
            // paced by the executor loop (build-pass spacing) plus the per-pool
            // consecutive-failure backoff.  NO_TUNNELS is not a peer failure,
            // so it is excluded from both the pool backoff counter and the
            // adaptive timeout stats.
            exec.buildComplete(cfg, NO_TUNNELS, "No paired tunnel");
            return false;
        }

        I2NPMessage msg = createTunnelBuildMessage(ctx, pool, cfg, pairedTunnel, exec);
        if (msg == null) {
            if (log.shouldInfo())
                log.info("Tunnel build failed -> Hop RouterInfo unavailable for " + cfg.toShortString());
            // Local netdb miss, not a peer failure: excluded from pool backoff
            exec.buildComplete(cfg, NO_NETDB, "Hop RouterInfo unavailable");
            return false;
        }

        // Store paired gateway ID for profiling
        if (pairedTunnel.getLength() > 1) {
            TunnelId gw = pairedTunnel.isInbound()
                ? pairedTunnel.getReceiveTunnelId(0)
                : pairedTunnel.getSendTunnelId(0);
            cfg.setPairedGW(gw);
        }

        if (isInbound) {
            return handleInboundBuild(ctx, cfg, pairedTunnel, msg, exec, log);
        }
        handleOutboundBuild(ctx, cfg, pairedTunnel, msg, exec, log, firstHopTimeout);
        return true;
    }

    /**
     * <p>Selects an appropriate tunnel for sending the build reply.
     * Exploratory pools use exploratory tunnels. Client pools pair strictly
     * within their own pool: borrowing another pool's tunnel for build
     * traffic would correlate otherwise-isolated clients. If the pool has no
     * tunnel yet (cold start), an exploratory tunnel bootstraps the first
     * builds until the pool can pair with its own.
     * <p>
     * On failure, the hops of a timed-out or refused build are cooled down
     * out of selection (see BuildExecutor.penalizeTimeout / cooldownFailedPeers),
     * so retries reselect peers rather than retrying the same failing set.
     *
     * @param ctx the context supplying the tunnel manager
     * @param pool the pool being built for, deciding exploratory vs strict client pairing
     * @param cfg the new tunnel's config, whose far end the reply tunnel must reach
     * @param exec the build executor, currently unused
     * @param log the logger for the no-tunnel info messages
     * @return the tunnel to carry the build reply, or null if none is available
     */
    private static TunnelInfo selectPairedTunnel(RouterContext ctx, TunnelPool pool,
                                                  PooledTunnelCreatorConfig cfg,
                                                  BuildExecutor exec, Log log) {
        TunnelPoolSettings settings = pool.getSettings();
        boolean isInbound = settings.isInbound();
        Hash farEnd = cfg.getFarEnd();
        TunnelManagerFacade mgr = ctx.tunnelManager();

        if (settings.isExploratory() || !usePairedTunnels()) {
            // Exploratory pools: use exploratory tunnels for replies.
            // Client pools with usePairedTunnels=false (never): ditto.
            TunnelInfo expl = isInbound
                ? mgr.selectOutboundExploratoryTunnel(farEnd)
                : mgr.selectInboundExploratoryTunnel(farEnd);

            if (expl == null && log.shouldInfo()) {
                log.info("No existing exploratory tunnels for " + cfg.toShortString()
                         + " -> Allowing zero-hop build");
            }
            return expl; // null => zero-hop fallback
        }

        // Client tunnel: pair within the pool only. Timeouts cool the failed
        // config's hops down (penalizeTimeout), so a pool recovering from
        // failures rebuilds with fresh peers instead of borrowing elsewhere
        // or masking the problem on the exploratory path.
        Hash from = settings.getDestination();
        TunnelInfo paired = isInbound
            ? mgr.selectOutboundTunnel(from, farEnd)
            : mgr.selectInboundTunnel(from, farEnd);

        if (paired != null) {
            SessionKeyManager skm = ctx.clientManager().getClientSessionKeyManager(from);
            if (skm != null || cfg.getGarlicReplyKeys() == null) {
                return paired;
            }
            if (log.shouldInfo()) {
                log.info("Build failed" + cfg.toShortName() + " -> Client SessionKeyManager unavailable");
            }
            return null;
        }

        // Cold start only: no own-pool tunnel exists yet. Exploratory bootstrap
        // lets the first client builds complete; once the pool has tunnels this
        // path is unreachable.
        TunnelInfo expl = isInbound
            ? mgr.selectOutboundExploratoryTunnel(farEnd)
            : mgr.selectInboundExploratoryTunnel(farEnd);
        if (expl != null) {
            if (log.shouldInfo()) {
                log.info("Reply via exploratory tunnel" + cfg.toShortName() +
                         " -> Pool has no tunnel yet");
            }
            return expl;
        }

        return null;
    }

    /**
     * <p>Stat name for an inbound build request dispatched through a paired tunnel
     * whose own endpoint <em>is</em> the gateway being asked, so the carrier can answer
     * the request itself.
     * <p>The denominator for {@link BuildExecutor#STAT_UNANSWERED_CARRIER_ENDPOINT}.
     * An inbound build request rides one of our outbound tunnels, and 412 of 416
     * unanswered ones on a live router on 2026-12-23 rode a carrier that was still
     * inside its own lifetime at the deadline - so the carrier was not the fault, and
     * the only fork left is whether the carrier hands the request to its own endpoint
     * or must pass it on to a peer that is not in the tunnel at all. Those two need
     * opposite fixes: prefer a paired tunnel whose endpoint is the gateway, or fix the
     * forward leg.
     *
     * @since 0.9.72+
     */
    static final String STAT_INBOUND_DISPATCH_ENDPOINT = "tunnel.buildInboundDispatchEndpoint";

    /**
     * <p>Stat name for an inbound build request the carrier tunnel has to forward on to
     * a peer outside it - the companion of {@link #STAT_INBOUND_DISPATCH_ENDPOINT}.
     *
     * @since 0.9.72+
     */
    static final String STAT_INBOUND_DISPATCH_FORWARD = "tunnel.buildInboundDispatchForward";

    /**
     * <p>Pure decision: whether the tunnel carrying an inbound build request can
     * deliver it itself, or must hand it to a peer outside the tunnel.
     * <p>The garlic wrap the dispatch applies when the two differ is what hides the
     * gateway's identity from our outbound endpoint - and it is also the step at which
     * the request can be dropped without anyone on the path being asked twice.
     *
     * @param ibgw the gateway the request is addressed to, may be null
     * @param carrier the outbound tunnel the request is dispatched into, may be null
     * @return true when the carrier's endpoint is the gateway itself; false when they
     *         differ or either side is unknown, which is the forward case
     * @since 0.9.72+
     */
    static boolean carrierAnswersDirectly(Hash ibgw, TunnelInfo carrier) {
        return ibgw != null && carrier != null && ibgw.equals(carrier.getEndpoint());
    }

    /**
     * <p>Dispatch an inbound build request through the paired tunnel, garlic-wrapping
     * the ShortTBM when the IBGW differs from the paired tunnel's endpoint so the
     * IBGW identity stays hidden.
     *
     * @param ctx the context supplying the key manager and garlic layer
     * @param cfg the inbound tunnel config, whose first hop receives the request
     * @param pairedTunnel the tunnel carrying the request toward the IBGW
     * @param msgIn the inbound TunnelBuildMessage, wrapped if the IBGW must stay hidden
     * @param exec completes the build as failed when there is no first hop or sending fails
     * @param log the logger for the warning and error messages
     * @return true if the request was dispatched
     */
    private static boolean handleInboundBuild(RouterContext ctx, PooledTunnelCreatorConfig cfg,
                                              TunnelInfo pairedTunnel, I2NPMessage msgIn,
                                              BuildExecutor exec, Log log) {
        I2NPMessage msg = msgIn;
        Hash ibgw = getBuildRequestPeer(cfg);
        if (ibgw == null) {
            // Length-0 inbound config: there is no first hop to address the
            // ShortTBM to, so the request can never be routed. Fail the build
            // instead of dereferencing null.
            if (log.shouldWarn()) {
                log.warn("No first hop to send an inbound TunnelBuildMessage for " + cfg.toShortString());
            }
            exec.buildComplete(cfg, OTHER_FAILURE, "No first hop for inbound build");
            return false;
        }
        // Wrap in garlic if IBGW != OBEP (to hide IBGW from OBEP)
        if (msg.getType() == ShortTunnelBuildMessage.MESSAGE_TYPE && !ibgw.equals(pairedTunnel.getEndpoint())) {
            // Unvalidated first: this hop came out of peer selection and passed
            // store-time validation on the way in, so running the full validate()
            // (address walk, banlist, country, version and slow-router checks)
            // per hop per build meant the unvalidated path never actually ran.
            RouterInfo peer = (RouterInfo) ctx.netDb().lookupLocallyWithoutValidation(ibgw);
            if (peer == null) {
                // Nothing in the store at all: the validating lookup is kept as
                // the fallback so an entry that lands between the two probes
                // still resolves, and so one the store rejects is evicted
                // rather than silently used.
                peer = ctx.netDb().lookupRouterInfoLocally(ibgw);
            }
            I2NPMessage enc = peer != null ? MessageWrapper.wrap(ctx, msg, peer) : null;
            if (enc != null) {
                msg = enc;
            } else {
                // Sending the raw ShortTBM would expose the IBGW identity to
                // the paired tunnel's endpoint; fail instead of leaking.
                if (log.shouldWarn()) {
                    log.warn("Cannot garlic-wrap inbound TunnelBuildMessage to [" +
                             ibgw.toShortBase64() + "] for " + cfg.toShortString());
                }
                exec.buildComplete(cfg, peer != null ? OTHER_FAILURE : NO_NETDB, "Cannot wrap inbound TBM");
                return false;
            }
        }

        // Recorded before dispatch so an expiry can be joined back to this send.
        // The outbound paths already do this; without it an inbound expiry logs
        // "Build expired unanswered: inbound pool client 2 * Hops: 4" with no
        // MsgID, and the one row that says where the request went cannot be
        // matched to it.
        cfg.setLastRequestMsgId(msg.getUniqueId());
        // Carried by the paired outbound tunnel, not by a session, so an expiry here
        // says nothing about a session to the IBGW.
        cfg.setRequestPath(PooledTunnelCreatorConfig.REQUEST_PATH_TUNNEL);
        cfg.setRequestCarrier(pairedTunnel);
        // Which of the two delivery shapes this request took. The expiry sweep counts
        // the failures; this is the denominator that makes the failure split mean
        // something rather than a count of one side.
        ctx.statManager().addRateData(carrierAnswersDirectly(ibgw, pairedTunnel)
                                     ? STAT_INBOUND_DISPATCH_ENDPOINT
                                     : STAT_INBOUND_DISPATCH_FORWARD, 1);
        if (log.shouldInfo()) {
            log.info("Sending build request -> Awaiting the reply" +
                     "\n* Request MsgID: " + msg.getUniqueId() +
                     " * Reply MsgID: " + cfg.getReplyMessageId() +
                     "\n* Tunnel: " + cfg.toShortString() + " * First hop: [" + ibgw.toShortBase64() + "]");
        }
        ctx.tunnelDispatcher().dispatchOutbound(msg, pairedTunnel.getSendTunnelId(0), ibgw);
        return true;
    }

    /**
     * <p>Builds and sends the records for one outbound tunnel.
     *
     * @param ctx the router context
     * @param cfg the tunnel being built
     * @param pairedTunnel the inbound tunnel it is paired with, null if none
     * @param msg the build message being replaced, null for a new build
     * @param exec the executor to run the build on
     * @param log the logger for the build
     * @param firstHopTimeout the reply timeout for the first hop, in ms
     */
    private static void handleOutboundBuild(RouterContext ctx, PooledTunnelCreatorConfig cfg,
                                             TunnelInfo pairedTunnel, I2NPMessage msg,
                                             BuildExecutor exec, Log log, long firstHopTimeout) {
        Hash nextHop = getBuildRequestPeer(cfg);
        if (nextHop == null) {
            // Length-1 outbound config: getBuildRequestPeer() has no hop to
            // return, so there is nothing to address the request to. Fail the
            // build rather than dereferencing null below.
            if (log.shouldInfo())
                log.info("No next hop for outbound build: " + cfg.toShortString());
            exec.buildComplete(cfg, OTHER_FAILURE, "No next hop for outbound build");
            return;
        }

        // Add fuzz to expiration to obscure tunnel structure
        msg.setMessageExpiration(ctx.clock().now() + BUILD_MSG_TIMEOUT + ctx.random().nextLong(20*1000L));

        RouterInfo peer = (RouterInfo) ctx.netDb().lookupLocallyWithoutValidation(nextHop);
        if (peer == null) {
            // Same unvalidated-first ordering as the inbound garlic wrap: the
            // validating lookup stays as the fallback for an entry that is
            // absent or that the store rejects.
            peer = ctx.netDb().lookupRouterInfoLocally(nextHop);
        }
        if (peer == null) {
            if (log.shouldInfo())
                log.info("Next hop RouterInfo not found for outbound build: " + cfg.toShortString());
            // Local netdb miss, not a peer failure: excluded from pool backoff
            exec.buildComplete(cfg, NO_NETDB, "Next hop not in netdb");
            return;
        }

        // Register one-time reply tags (needed for both direct and tunnel routing)
        OneTimeSession ots = cfg.getGarlicReplyKeys();
        if (ots != null) {
            SessionKeyManager replySKM = ctx.clientManager().getClientSessionKeyManager(cfg.getTunnelPool().getSettings().getDestination());
            if (replySKM == null) {
                replySKM = ctx.sessionKeyManager();
            }
            if (replySKM == null) {
                if (log.shouldWarn())
                    log.warn("No SessionKeyManager available for garlic reply to: " + cfg.toShortString());
                exec.buildComplete(cfg, OTHER_FAILURE, "No session key manager");
                return;
            }
            if (replySKM instanceof RatchetSKM) {
                ((RatchetSKM) replySKM).tagsReceived(ots.key, ots.rtag, 2L * BUILD_MSG_TIMEOUT);
            } else if (replySKM instanceof MuxedSKM) {
                ((MuxedSKM) replySKM).tagsReceived(ots.key, ots.rtag, 2L * BUILD_MSG_TIMEOUT);
            } else if (replySKM instanceof MuxedPQSKM) {
                ((MuxedPQSKM) replySKM).tagsReceived(ots.key, ots.rtag, 2L * BUILD_MSG_TIMEOUT);
            }
            cfg.setGarlicReplyKeys(null);
        }

        // When the first hop isn't directly connected, try routing the TBM through
        // an exploratory outbound tunnel to avoid transport establishment delays.
        // The tunnel endpoint unwraps the garlic and forwards the raw TBM to nextHop.
        // (Not used for exploratory outbound builds — that would be circular.)
        boolean connected = ctx.commSystem().isEstablished(nextHop);
        if (!connected && !cfg.getTunnelPool().getSettings().isExploratory()) {
            TunnelInfo outTunnel = ctx.tunnelManager().selectOutboundExploratoryTunnel(nextHop);
            if (outTunnel != null) {
                // Garlic-wrap to hide TBM content from tunnel endpoint
                if (msg.getType() == ShortTunnelBuildMessage.MESSAGE_TYPE && !nextHop.equals(outTunnel.getEndpoint())) {
                    I2NPMessage enc = MessageWrapper.wrap(ctx, msg, peer);
                    if (enc != null) {
                        msg = enc;
                    }
                }
                // Recorded before dispatch so an expiry can be joined back to this send.
                cfg.setLastRequestMsgId(msg.getUniqueId());
                cfg.setRequestPath(PooledTunnelCreatorConfig.REQUEST_PATH_TUNNEL);
                if (log.shouldInfo()) {
                    log.info("Sending build request via an exploratory tunnel to [" +
                             nextHop.toShortBase64() + "] -> Reply via " + replyHops(pairedTunnel) +
                             "\n* Tunnel: " + cfg.toShortString() +
                             " * MsgID: " + msg.getUniqueId());
                }
                ctx.tunnelDispatcher().dispatchOutbound(msg, outTunnel.getSendTunnelId(0), nextHop);
                return;
            }
        }

        // Fall back to direct transport send
        long effectiveTimeout = firstHopTimeout;
        if (!connected) {
            // preConnectTo() was called in configureNewTunnel(), which starts
            // transport establishment (~8.5s SSU2 handshake).  Use the full
            // request timeout so the message survives handshake + propagation
            // + reply.  Using firstHopTimeout here caused "First hop connection
            // still in progress" failures because the handshake consumes most
            // of the timeout before the message can even be sent.
            effectiveTimeout = getRequestTimeout(ctx);
        }

        cfg.setLastRequestMsgId(msg.getUniqueId());
        cfg.setRequestPath(connected ? PooledTunnelCreatorConfig.REQUEST_PATH_SESSION
                                     : PooledTunnelCreatorConfig.REQUEST_PATH_HANDSHAKE);
        // A retry may take a different path than the attempt before it, so the carrier
        // from an earlier tunnel-routed attempt must not survive a direct send.
        cfg.setRequestCarrier(null);
        if (!connected) {
            ctx.statManager().addRateData("tunnel.buildDispatchNoSession", 1);
        }
        if (log.shouldInfo()) {
            // The session state is the fact P-9 needs and the row is the only
            // place it is still true: by the time the build expires, the
            // handshake has either finished or been dropped.
            log.info("Sending build request direct to [" + nextHop.toShortBase64() +
                     "] -> Reply via " + replyHops(pairedTunnel) +
                     " * MsgID: " + msg.getUniqueId() +
                     " * Session: " + (connected ? "Connected" : "None"));
        }

        OutNetMessage outMsg = new OutNetMessage(ctx, msg, ctx.clock().now() + effectiveTimeout, PRIORITY, peer);
        outMsg.setOnFailedSendJob(new TunnelBuildFirstHopFailJob(ctx, cfg, exec));

        try {
            ctx.outNetMessagePool().add(outMsg);
        } catch (RuntimeException e) {
            log.error("Failed to send TunnelBuildMessage", e);
            exec.buildComplete(cfg, OTHER_FAILURE, "Send failed");
        }
    }

    /**
     * <p>The paired inbound tunnel's length as the reply-path segment of a build
     * row, with the plural matching the number.
     * <p>A build row is one of the most common rows in the log, and "Reply via
     * 1 hops" is read as a defect in the router rather than in the sentence.
     * Both the exploratory-tunnel and the direct-send rows use this so they
     * cannot drift apart.
     *
     * @param pairedTunnel the inbound tunnel the reply returns over, null for none
     * @return "1 hop", "N hops", or "None" when there is no paired tunnel
     * @since 0.9.72+
     */
    static String replyHops(TunnelInfo pairedTunnel) {
        if (pairedTunnel == null) {return "None";}
        int len = pairedTunnel.getLength();
        return len == 1 ? "1 hop" : len + " hops";
    }

    /**
     * <p>Creates a tunnel build message using the most efficient format supported
     * by all hops and the local router.
     *
     * @param ctx the context supplying the key manager and router identity
     * @param pool the pool being built for; client pools check their destination for ECIES support
     * @param cfg the new tunnel's config, supplying the hop session keys
     * @param pairedTunnel the tunnel carrying the reply, its first hop being the reply router
     * @param exec the build executor, currently unused
     * @return the message, or {@code null} on error
     */
    private static TunnelBuildMessage createTunnelBuildMessage(RouterContext ctx, TunnelPool pool,
                                                               PooledTunnelCreatorConfig cfg,
                                                               TunnelInfo pairedTunnel, BuildExecutor exec) {
        Log log = ctx.logManager().getLog(BuildRequestor.class);
        boolean isInbound = cfg.isInbound();
        Hash replyRouter = isInbound ? ctx.routerHash() : pairedTunnel.getPeer(0);
        long replyTunnel = isInbound ? 0 : pairedTunnel.getReceiveTunnelId(0).getTunnelId();

        boolean useVariable = SEND_VARIABLE && cfg.getLength() <= MEDIUM_RECORDS;
        boolean useShortTBM = ctx.keyManager().getPublicKey().getType() == EncType.ECIES_X25519;

        // For client outbound tunnels, ensure destination supports ECIES
        if (useShortTBM && !isInbound && !pool.getSettings().isExploratory()) {
            LeaseSetKeys lsk = ctx.keyManager().getKeys(pool.getSettings().getDestination());
            if (lsk == null || !lsk.isSupported(EncType.ECIES_X25519)) {
                useShortTBM = false;
            }
        }

        // Pre-fetch RouterInfos once for all hops, reused by ShortTBM check and record population
        RouterInfo[] hopRIs = new RouterInfo[cfg.getLength()];
        for (int i = 0; i < cfg.getLength(); i++) {
            Hash peer = cfg.getPeer(i);
            // Accept an unvalidated cached entry rather than failing the
            // build: the entry passed store-time validation and selection,
            // so a background revalidation race must not turn healthy
            // builds into instant failures. Tried first, because a
            // per-hop validate() (address walk, banlist, country and
            // version checks) on every build request meant the fallback
            // below was the only path that ever ran.
            RouterInfo ri = (RouterInfo) ctx.netDb().lookupLocallyWithoutValidation(peer);
            if (ri == null) {
                ri = ctx.netDb().lookupRouterInfoLocally(peer);
            }
            hopRIs[i] = ri;
        }

        // Validate all hops support ShortTBM if we plan to use it
        if (useShortTBM) {
            int start = isInbound ? 0 : 1;
            int end = cfg.getLength();
            for (int i = start; i < end; i++) {
                RouterInfo ri = hopRIs[i];
                if (ri == null || ri.getIdentity().getPublicKey().getType() != EncType.ECIES_X25519 ||
                    VersionComparator.comp(ri.getVersion(), MIN_NEWTBM_VERSION) < 0) {
                    useShortTBM = false;
                    break;
                }
            }
        }

        // Create message of appropriate type
        TunnelBuildMessage msg;
        List<Integer> order;
        int recordCount;

        if (useShortTBM) {
            if (cfg.getLength() <= SHORT_RECORDS) {
                recordCount = SHORT_RECORDS;
                order = new ArrayList<>(SHORT_ORDER);
            } else if (cfg.getLength() <= MEDIUM_RECORDS) {
                recordCount = MEDIUM_RECORDS;
                order = new ArrayList<>(MEDIUM_ORDER);
            } else {
                recordCount = TunnelBuildMessageBase.MAX_RECORD_COUNT;
                order = new ArrayList<>(ORDER);
            }
            msg = new ShortTunnelBuildMessage(ctx, recordCount);
        } else if (useVariable) {
            recordCount = cfg.getLength() <= SHORT_RECORDS ? SHORT_RECORDS : MEDIUM_RECORDS;
            msg = new VariableTunnelBuildMessage(ctx, recordCount);
            order = new ArrayList<>(recordCount <= SHORT_RECORDS ? SHORT_ORDER : MEDIUM_ORDER);
        } else {
            msg = new TunnelBuildMessage(ctx);
            order = new ArrayList<>(ORDER);
        }

        // Initialize hop keys if not using ShortTBM (keys are derived in ShortTBM)
        if (!useShortTBM) {
            for (int i = 0; i < cfg.getLength(); i++) {
                HopConfig hop = cfg.getConfig(i);
                hop.setIVKey(ctx.keyGenerator().generateSessionKey());
                hop.setLayerKey(ctx.keyGenerator().generateSessionKey());
                byte[] iv = new byte[TunnelCreatorConfig.REPLY_IV_LENGTH];
                ctx.random().nextBytes(iv);
                cfg.setAESReplyKeys(i, ctx.keyGenerator().generateSessionKey(), iv);
            }
        }

        Collections.shuffle(order, ctx.random());
        cfg.setReplyOrder(order);

        if (log.shouldDebug()) {
            log.debug("Build record order: " + order + " for " + cfg);
        }

        // Prepare bandwidth properties (only for ShortTBM non-exploratory)
        Properties baseProps;
        int bw = 0;
        int variance = 0;
        if (useShortTBM && !pool.getSettings().isExploratory()) {
            bw = pool.getAvgBWPerTunnel();
            if (bw > 7000) {
                baseProps = new Properties();
                variance = 4 * bw / 10;
            } else {
                baseProps = EmptyProperties.INSTANCE;
            }
        } else {
            baseProps = EmptyProperties.INSTANCE;
        }

        // Populate records
        for (int i = 0; i < msg.getRecordCount(); i++) {
            int hopIndex = order.get(i);
            PublicKey key = null;

            if (!BuildMessageGenerator.isBlank(cfg, hopIndex)) {
                RouterInfo peerInfo = hopRIs[hopIndex];
                if (peerInfo == null) {
                    if (log.shouldWarn())
                        log.warn("Peer not found for hop " + hopIndex + ": [" + cfg.getPeer(hopIndex).toShortBase64() + "] in " + cfg);
                    return null;
                }
                key = peerInfo.getIdentity().getPublicKey();
            }

            Properties props = key != null ? baseProps : EmptyProperties.INSTANCE;
            if (key != null && variance > 0) {
                // Clone to avoid mutating shared instance
                props = new Properties(baseProps);
                int min = Math.max(0, bw - ctx.random().nextInt(variance));
                int req = bw + variance + ctx.random().nextInt(variance);
                props.setProperty(PROP_MIN_BW, Integer.toString(min / 1000));
                props.setProperty(PROP_REQ_BW, Integer.toString(req / 1000));
                if (log.shouldDebug()) {
                    log.debug("BW props for hop " + hopIndex + " -> Min: " + min + " * Requested: " + req);
                }
            }

            BuildMessageGenerator.createRecord(i, hopIndex, msg, cfg, replyRouter, replyTunnel, ctx, key, props);
        }

        BuildMessageGenerator.layeredEncrypt(ctx, msg, cfg, order);
        return msg;
    }

    /**
     * <p>Sends the records for a zero hop tunnel.
     *
     * @param ctx the router context
     * @param cfg the tunnel being built
     * @param exec the executor to run the build on
     */
    private static void buildZeroHop(RouterContext ctx, PooledTunnelCreatorConfig cfg, BuildExecutor exec) {
        Log log = ctx.logManager().getLog(BuildRequestor.class);
        if (log.shouldDebug()) {
            log.debug("Building zero-hop tunnel: " + cfg);
        }
        boolean ok = cfg.isInbound()
            ? ctx.tunnelDispatcher().joinInbound(cfg)
            : ctx.tunnelDispatcher().joinOutbound(cfg);
        exec.buildComplete(cfg, ok ? SUCCESS : DUP_ID);
    }

    /**
     * <p>Job executed when the first hop of an outbound tunnel build fails to receive the request.
     * Notifies the executor and updates peer profile.
     */
    private static class TunnelBuildFirstHopFailJob extends JobImpl {
        /** <p>The tunnel whose build failed. */
        private final PooledTunnelCreatorConfig _cfg;
        /** <p>The executor running the build. */
        private final BuildExecutor _exec;

        /**
         * <p>Records a failed first hop reply.
         *
         * @param ctx the router context
         * @param cfg the tunnel being built
         * @param exec the executor running the build
         */
        TunnelBuildFirstHopFailJob(RouterContext ctx, PooledTunnelCreatorConfig cfg, BuildExecutor exec) {
            super(ctx);
            _cfg = cfg;
            _exec = exec;
        }

        @Override
        public String getName() {
            return "Timeout OB Tunnel Build First Hop";
        }

        @Override
        public void runJob() {
            Hash hopPeer = _cfg.getPeer(1);
            // Keep the failed first hop out of the immediate retry selection
            // regardless of which branch below applies.
            TunnelPeerSelector._peerCooldowns.put(hopPeer, getContext().clock().now());
            RouterContext ctx = getContext();
            boolean connected = ctx.commSystem().isEstablished(hopPeer);
            boolean connecting = ctx.commSystem().isConnecting(hopPeer);
            boolean backlogged = ctx.commSystem().isBacklogged(hopPeer);
            if (connected) {
                // Peer accepted the build message but never replied.
                // Don't nuke the profile — the peer is connected, so the
                // failure is likely transient (congestion, build queue overflow).
                Log log = ctx.logManager().getLog(BuildRequestor.class);
                if (log.shouldInfo()) {
                    int estCount = ctx.commSystem().getEstablished() != null ?
                        ctx.commSystem().getEstablished().size() : 0;
                    log.info("First hop [" + hopPeer.toShortBase64() +
                             "] connected but no reply -> Attempts: " + estCount +
                             " * Fast: " + ctx.profileOrganizer().isFast(hopPeer)
                             + "\n* High capacity: " + ctx.profileOrganizer().isHighCapacity(hopPeer));
                }
                _exec.buildComplete(_cfg, OTHER_FAILURE, "No reply from first hop");
                ctx.profileManager().tunnelTimedOut(hopPeer);
                ctx.statManager().addRateData("tunnel.buildFailFirstHop", 1);
            } else if (connecting) {
                // Transport has accepted the message and is still establishing
                // the handshake — the connection just needs more time.
                // Fail the build but don't penalize the peer profile or demote it.
                if (ctx.logManager().getLog(BuildRequestor.class).shouldInfo())
                    ctx.logManager().getLog(BuildRequestor.class)
                        .info("Build failed -> First hop connection still in progress for " + _cfg);
                _exec.buildComplete(_cfg, OTHER_FAILURE, "First hop connection still in progress");
                ctx.statManager().addRateData("tunnel.buildFailFirstHop", 1);
            } else {
                // No connection: the peer isn't established and the build
                // message couldn't be delivered.
                // Approach 2 (fire-and-forget + retry): attempt to
                // establish the transport session and retry the build
                // once before giving up.  This avoids the ~8.5s delay
                // of preConnectTo() during selectFirstHop() when the
                // adaptive timeout is sufficient for the handshake.
                Log log = ctx.logManager().getLog(BuildRequestor.class);
                if (log.shouldInfo()) {
                    int estCount = ctx.commSystem().getEstablished() != null ?
                        ctx.commSystem().getEstablished().size() : 0;
                    StringBuilder sb = new StringBuilder(256);
                    sb.append("First hop ").append(backlogged ? "backlogged" : "unreachable")
                      .append(" for ").append(_cfg)
                      .append("\n* Peer [").append(hopPeer.toShortBase64()).append("]")
                      .append(" * inEst: ")
                      .append(ctx.commSystem().getEstablished().contains(hopPeer))
                      .append(" * estCount: ").append(estCount);
                    // Presence-only check: this is for logging only, unvalidated lookup is sufficient
                    DatabaseEntry de = ctx.netDb().lookupLocallyWithoutValidation(hopPeer);
                    sb.append("\n* ri: ")
                      .append(de != null && de.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO)
                      .append(" * connecting: ").append(connecting)
                      .append(" * backlog: ").append(backlogged)
                      .append(" * fast: ").append(ctx.profileOrganizer().isFast(hopPeer))
                      .append(" * hc: ").append(ctx.profileOrganizer().isHighCapacity(hopPeer));
                    log.info(sb.toString());
                }
                if (preConnectFallback(ctx, hopPeer, _cfg, _exec)) {
                    // Retry succeeded; buildComplete will be called
                    // by the retried attempt.
                    return;
                }
                _exec.buildComplete(_cfg, OTHER_FAILURE, backlogged ? "First hop unreachable (backlogged)" : "First hop unreachable (no connection)");
                ctx.statManager().addRateData("tunnel.buildFailFirstHop", 1);
            }
        }
    }

    /**
     * <p>Approach 2: Fire-and-forget fallback — attempt to establish
     * the transport session and retry the build once.  Called from
     * {@code TunnelBuildFirstHopFailJob} when the first hop has no
     * established or connecting transport session.
     * <p>
     * Calls {@link TunnelPeerSelector#preConnectTo} to force the
     * session handshake, then re-dispatches the tunnel build
     * message.  Returns true if the retry was initiated.
     * <p>
     * A tunnel may spend at most {@link #MAX_PRECONNECT_RETRIES} retries per
     * {@link #PRECONNECT_RETRY_WINDOW_MS}; once the budget is spent the build is
     * abandoned rather than re-dispatched again.
     *
     * @param ctx the router context
     * @param peer the first-hop peer that failed
     * @param cfg the tunnel configuration
     * @param exec the build executor to notify on completion
     * @return true if the retry was initiated, false if pre-connect
     *         failed and the build should be abandoned
     * @since 0.9.71+
     */
    static boolean preConnectFallback(RouterContext ctx, Hash peer,
                                       PooledTunnelCreatorConfig cfg, BuildExecutor exec) {
        if (!Boolean.parseBoolean(ctx.getProperty(PROP_PRECONNECT_ENABLED, Boolean.toString(PROP_PRECONNECT_ENABLED_DEFAULT)))) return false;
        TunnelPeerSelector.preConnectTo(ctx, peer);
        // Re-send the build message now that the session is being
        // established.  Use the full request timeout so it survives
        // the handshake.
        Log log = ctx.logManager().getLog(BuildRequestor.class);
        // Bound the re-dispatch. Without a per-tunnel budget a dead first hop
        // retried forever, each pass costing a full request timeout and keeping
        // the tunnel pinned in the pool's in-progress set.
        if (cfg != null && !cfg.claimPreConnectRetry(ctx.clock().now(), MAX_PRECONNECT_RETRIES,
                                                     PRECONNECT_RETRY_WINDOW_MS)) {
            if (log.shouldWarn())
                log.warn("Pre-connect retry budget spent for " + cfg + " -> Abandoning build");
            return false;
        }
        if (log.shouldInfo()) {
            log.info("Pre-connect fallback: retrying build to [" +
                     peer.toShortBase64() + "] after pre-connect");
        }
        if (cfg == null || exec == null) {
            return true;
        }
        try {
            request(ctx, cfg, exec, getRequestTimeout(ctx));
            return true;
        } catch (Exception e) {
            if (log.shouldWarn()) {
                log.warn("Retrying pre-connect build failed -> Trying again on next pass" +
                         " * Peer: [" + peer.toShortBase64() + "]" + Log.errorWords(e));
            }
            return false;
        }
    }
}
