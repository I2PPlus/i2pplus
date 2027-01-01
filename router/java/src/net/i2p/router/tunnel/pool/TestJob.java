package net.i2p.router.tunnel.pool;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionTag;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.JobImpl;
import net.i2p.router.MessageSelector;
import net.i2p.router.OutNetMessage;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.router.Tuner;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.crypto.ratchet.MuxedPQSKM;
import net.i2p.router.crypto.ratchet.MuxedSKM;
import net.i2p.router.crypto.ratchet.RatchetSKM;
import net.i2p.router.crypto.ratchet.RatchetSessionTag;
import net.i2p.router.networkdb.kademlia.MessageWrapper;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Repeatedly tests a single tunnel for its lifetime to ensure it remains functional.
 * Sends a garlic-encrypted DeliveryStatusMessage through the tunnel and validates the reply.
 * Now includes adaptive backoff, avoids over-penalizing peers on transient failures,
 * and limits the number of concurrent tunnel tests to avoid overwhelming the router.
 * <p>
 * First tests are not queued one job at a time: offers go to a bounded
 * first-test buffer ({@link #offerFirstTest}) that a single paced pump job
 * drains in small batches under the in-flight gates, so build bursts cannot
 * flood the job queue.  Retests reuse this instance via {@link #scheduleRetest}.
 */
public class TestJob extends JobImpl {
    /** <p>Logger for tunnel test results. */
    private final Log _log;
    /** <p>The pool whose tunnels are tested. */
    private final TunnelPool _pool;
    /** <p>The pool's tunnel configuration. */
    private final PooledTunnelCreatorConfig _cfg;
    /** <p>The outbound tunnel carrying the test. */
    private TunnelInfo _outTunnel;
    /** <p>The inbound tunnel expected to carry the reply. */
    private TunnelInfo _replyTunnel;
    /**
     * <p>True when the partner for the current round came from the exploratory
     * pool because the paired pool had nothing to offer.  A round routed
     * through a borrowed partner can fail for reasons that have nothing to do
     * with the tunnel under test, so {@link #testFailed(long, boolean)} defers instead
     * of counting it.  Reset at the start of every selection.
     */
    private boolean _partnerFallback;
    /**
     * <p>True once this failure has already been re-tested against a different
     * partner without charging the tunnel. Set on the first ambiguous failure
     * so the following round is a confirmation. Cleared on any success and
     * once the failure is finally charged, so each charge needs a fresh
     * confirmation.
     * @since 0.9.71+
     */
    private boolean _confirmPending;
    /**
     * <p>The partner whose failure triggered the current confirmation. The
     * confirming round must not reuse it, or the retest proves nothing.
     * @since 0.9.71+
     */
    private TunnelInfo _excludedPartner;

    /**
     * <p>The tunnel's test standing as it was before this round claimed it, kept so
     * a round that gives up before sending anything can hand the standing back
     * rather than leave the tunnel mid-test. Null once the round has dispatched or
     * restored it, so the restore happens at most once per round.
     * @since 0.9.72+
     */
    private TunnelTestStatus _standingBeforeRound;
    /** <p>Session tag for the ElGamal test message. */
    private SessionTag _encryptTag;
    /** <p>Session tag for the ratchet test message. */
    private RatchetSessionTag _ratchetEncryptTag;
    /** <p>Counter handing out test ids. */
    private static final AtomicInteger __id = new AtomicInteger();
    /** <p>This test's id, matched against the reply. */
    private int _testId;
    /**
     * <p>Test period for the current round, computed once at send time so the
     * reply is judged against the same window used to set the expiration.
     */
    private int _testPeriod;

    /**
     * <p>Number of times a test can be deferred for lack of a partner tunnel
     * before the paired pool is kicked to rebuild.  Prevents test deadlock
     * where both inbound and outbound pools are degraded and neither can
     * test.  Reaching the cap does NOT fail the tunnel: a pool-wide shortage
     * is not evidence against this tunnel, and on a server pool that would
     * drop a healthy tunnel out of the published LeaseSet.
     * @since 0.9.69+
     */
    static final int MAX_DEFERRED = 3;
    /**
     * <p>Lifetime budget of paired-pool kicks issued by the deferral escape in
     * {@link #runJob}.  A partner shortage is not evidence against this
     * tunnel, so it is never failed for one — but the kick must still be
     * bounded, or a paired pool that cannot recover turns into an unbounded
     * rebuild loop against a tunnel that has no say in the matter.
     * @since 0.9.71+
     */
    static final int MAX_PAIRED_POOL_KICKS = 3;
    /**
     * <p>Maximum consecutive test rounds that can be deferred because the partner
     * tunnel was suspect before the failure is counted regardless.  A tunnel
     * that genuinely fails tests must eventually be marked, even if its partner
     * is also degraded.
     * @since 0.9.71+
     */
    static final int MAX_PARTNER_DEFERRALS = 3;
    /**
     * <p>Fewest tunnels the paired pool must be able to carry traffic with before
     * a suspect-partner round may be charged to the tunnel under test.
     * <p>The deferral budget exists so a genuinely failing tunnel cannot hide
     * behind a bad partner forever. It assumes the paired pool is fit to supply
     * a good partner and the round still failed - which is not true when that
     * pool is itself down to one or two tunnels, the state a client pool sits
     * in while it is rebuilding. Charging there condemns tunnels on reply-path
     * evidence, and each condemnation makes the pool that has to recover
     * smaller: the feedback loop that keeps a pool crippled for an hour.
     * <p>Two, not one: a single tunnel is not a reply path, it is the one
     * tunnel the pool is trying to replace.
     * @since 0.9.72+
     */
    static final int MIN_PAIRED_POOL_TUNNELS = 2;
    /**
     * <p>Maximum number of deferrals allowed after the paired-pool kick budget
     * is exhausted before the tunnel is failed.  A tunnel that cannot be
     * tested because its paired pool is permanently gone must not sit in the
     * pool forever: it inflates {@code untestedCount}, which blocks new
     * builds via the {@code addTunnel()} cap.  This bound gives the paired
     * pool time to recover while still guaranteeing termination.
     * @since 0.9.71+
     */
    static final int MAX_POST_KICK_DEFERRALS = 2 * MAX_DEFERRED;
    /**
     * <p>Consecutive rounds a GOOD tunnel may defer for its own real traffic
     * before the round runs anyway.
     * <p>The defer exists so a busy tunnel does not burn a test slot or risk a
     * load-induced false negative, and it re-polls contention every
     * {@link #EBB_RETRY_FLOOR_MS} to {@link #ACTIVE_GOOD_EBB_RETRY_MS}. With no
     * budget it has no exit: a tunnel on a busy pool is never quiet long
     * enough, so it defers for its whole lifetime and each poll holds a job,
     * an instance slot and a test registration. Measured over 25 minutes:
     * 1,622 deferral rounds against 335 rounds that sent a test. Four polls is
     * 20 s to 2 min of waiting — long enough for a burst to clear, short
     * enough that a permanently-busy GOOD tunnel still gets a fresh latency
     * sample instead of staying unverified.
     * @since 0.9.72+
     */
    static final int MAX_TRAFFIC_DEFERRALS = 4;
    /**
     * <p>Upper bound on remembered reply partners, so a router that churns
     * through many destinations cannot grow this without limit.  Reaching the
     * cap evicts the oldest entries.
     * @since 0.9.71+
     */
    private static final int MAX_REPLY_PARTNER_MEMORY = 512;
    /**
     * <p>Consecutive rounds that may be deferred because the same reply partner
     * was already blamed for a failed round, before the tunnel is charged
     * regardless.  Separate from {@link #MAX_PARTNER_DEFERRALS}, which
     * covers a partner that is <em>known</em> bad: this one covers a partner
     * that merely looks implicated, and it is deliberately smaller, because
     * the evidence is weaker.  Reaching the cap means the reply path is not
     * going to recover by trying another round, and continuing to defer would
     * let a genuinely dead tunnel sit in the pool indefinitely.
     * @since 0.9.71+
     */
    static final int MAX_REPLY_PARTNER_DEFERRALS = 2;
    /**
     * <p>Bytes credited to a tunnel for one completed test round.  Nominal: it
     * feeds the throughput profile, not the traffic proof.
     * @since 0.9.71+
     */
    static final int TEST_ROUND_BYTES = 1024;
    /**
     * <p>Grace period before a tunnel's first test failure can count against it.
     * <p>A tunnel that is condemned before it has had a realistic chance to
     * settle and carry traffic can never prove itself, and a pool in that
     * state cannot reach steady state.  Measured on a live router: outbound
     * pools were condemning a tunnel every ~1.8 min against a 10-12 min
     * configured lifetime, because the fastest retest interval and a
     * four-strike threshold condemn a failing tunnel in ~90s.  Nothing
     * distinguished "this tunnel is dead" from "this tunnel is ninety seconds
     * old".
     * <p>Must exceed the fastest path to condemnation. Four strikes at the
     * 30s minimum retest interval is 120s — or a young tunnel can still
     * reach the threshold inside its own grace and the loop is not broken.
     * Three minutes leaves margin over that 120s while staying well inside a
     * 10-12 minute lifetime, so a genuinely dead tunnel is delayed by at most
     * this much: the grace defers the first charge, it does not excuse the
     * tunnel.
     *
     * @since 0.9.71+
     */
    static final long YOUNG_TUNNEL_GRACE_MS = 3 * 60 * 1000L;

    /**
     * <p>Probe the far endpoint of a tunnel whose test round just failed, and
     * record whether it was still reachable.
     * <p>A round times out, the tunnel is charged, and the pool loses it.  The
     * charge assumes the far endpoint was gone, but nothing records whether
     * that was true.  Two very different faults produce the same verdict: the
     * endpoint having died (the tunnel is genuinely broken, so the charge is
     * correct), and the endpoint being alive with the reply simply never
     * arriving (the tunnel is being condemned for something it does not own).
     * The first is a data-path fault. The second is a fault in the test's own
     * pass criterion, and the remedy is opposite.  One counter cannot tell
     * them apart, so this splits the population.
     * <p>It never gates selection and never changes test timing. It does carry
     * one decision: a tunnel that has recently delivered real traffic is not
     * dropped on an uncorroborated test failure, and an unreachable far
     * endpoint is one of the two things that corroborate it - see
     * {@link #holdDataCarryingDrop(boolean, boolean, boolean)}. It runs only on rounds that have
     * already failed, so the counters describe the failure population only.
     * <p>Two signals are read rather than one, because
     * {@link CommSystemFacade#isEstablished} and
     * {@link CommSystemFacade#wasUnreachable} both default to {@code false}
     * in the interface and only their implementations answer.  A lookup that
     * misses therefore reports "reachable" silently; recording both makes that
     * failure mode visible in the data instead of hiding it.
     * <p>Caveats, so the result is not over-read: "established" means reachable
     * <em>now</em>, not that the peer was reachable when the message was sent
     * and chose not to answer; and it does not separate a send failure from a
     * lost reply, since both look the same from here.  Only failed rounds are
     * probed, so the counters describe the failure population only.
     *
     * @param cfg the tunnel whose round failed
     * @return the verdict event written, e.g. {@code FarEndUnreachable}, or
     *         {@code null} if there was no far endpoint to probe
     * @since 0.9.71+
     */
    private String probeFarEndpoint(TunnelInfo cfg) {
        if (cfg == null) {return null;}
        Hash farEnd;
        try {
            farEnd = cfg.getFarEnd();
        } catch (RuntimeException e) {
            // A peer array not yet sized would throw here; nothing to report.
            return null;
        }
        if (farEnd == null) {return null;}
        boolean inbound = cfg.isInbound();
        StatManager sm = getContext().statManager();
        String event;
        try {
            CommSystemFacade comm = getContext().commSystem();
            event = farEndVerdict(comm.wasUnreachable(farEnd), comm.isEstablished(farEnd));
        } catch (RuntimeException e) {
            event = "FarEndUnknown";
        }
        sm.addRateData(directionStat(inbound, event), 1);
        return event;
    }

    /**
     * <p>Classify a failed round's far endpoint into exactly one bucket.
     * <p>Unreachable outranks established, because a peer that is both
     * currently reachable and recently unreachable is a peer that was gone and
     * has since returned — which is the case where the tunnel's condemnation
     * was correct at the time.  "Unknown" is kept separate rather than folded
     * into either side, so a missed lookup cannot inflate the established
     * share that the whole diagnosis turns on.
     *
     * @param unreachable the far endpoint was recently unreachable
     * @param established the far endpoint has a live transport session
     * @return the event name
     * @since 0.9.71+
     */
    static String farEndVerdict(boolean unreachable, boolean established) {
        if (unreachable) {return "FarEndUnreachable";}
        if (established) {return "FarEndEstablished";}
        return "FarEndUnknown";
    }

    /**
     * <p>Classify the leg a silent round was sent through, from what this router
     * can still see when the round is declared dead.
     * <p>A round trip is a composite of two legs, and until now only the far
     * endpoint of the sending leg was ever probed - measured live on 2026-12-23,
     * 643 failed outbound rounds named that endpoint as established and 0 named
     * it unreachable, which says the failure is somewhere the counters do not
     * look. These two verdicts look at the rest: whether either tunnel outlived
     * the window it was tested in, whether it came from outside the pool at all,
     * whether the hop we physically handed the message to still had a transport
     * session, and whether the reply leg had ever been measured.
     * <p>Nothing here gates the test or changes its timing - a round is charged
     * exactly as before. Expired outranks borrowed outranks no-session because a
     * tunnel that is gone explains the silence by itself, and reporting a session
     * question beside it would double-count one cause.
     *
     * @param expired the sending tunnel's lifetime ended at or before the deadline
     * @param borrowed the sending tunnel was taken from outside the pool, because
     *                 the pool had no fit partner of its own
     * @param noSession no transport session to the hop the round was handed to
     * @return the event name, one of {@code LegDispatchExpired}, {@code
     *         LegDispatchBorrowed}, {@code LegDispatchNoSession} or {@code
     *         LegDispatchSound}
     * @since 0.9.72+
     */
    static String dispatchLegVerdict(boolean expired, boolean borrowed, boolean noSession) {
        if (expired) {return "LegDispatchExpired";}
        if (borrowed) {return "LegDispatchBorrowed";}
        if (noSession) {return "LegDispatchNoSession";}
        return "LegDispatchSound";
    }

    /**
     * <p>Classify the leg a silent round's reply was supposed to come back on.
     * <p>An unmeasured reply leg is its own bucket rather than a variant of
     * "sound": routing a reply through a tunnel that has never completed a round
     * of its own makes a working tunnel under test look broken, and it is a
     * property of the test's own partner choice, not of the tunnel being judged.
     *
     * @param expired the reply tunnel's lifetime ended at or before the deadline
     * @param borrowed the reply tunnel was taken from outside the pool
     * @param untested the reply tunnel has never produced a latency reading
     * @return the event name, one of {@code LegReplyExpired}, {@code
     *         LegReplyBorrowed}, {@code LegReplyUntested} or {@code LegReplySound}
     * @since 0.9.72+
     */
    static String replyLegVerdict(boolean expired, boolean borrowed, boolean untested) {
        if (expired) {return "LegReplyExpired";}
        if (borrowed) {return "LegReplyBorrowed";}
        if (untested) {return "LegReplyUntested";}
        return "LegReplySound";
    }

    /**
     * <p>Probe both legs of a round that got no reply and record one verdict each.
     * <p>The two are counted separately rather than merged into one composite
     * verdict: the whole point is to find out which leg the silent population
     * belongs to, and a single counter cannot answer that after the fact.
     * <p>{@code _partnerFallback} says a partner had to be reached for outside
     * the pool, and which leg that partner filled follows the direction - an
     * inbound round borrows its sending tunnel, an outbound round its reply
     * tunnel - so the flag is read against the direction rather than applied to
     * both legs.
     *
     * @param now the moment the round was declared dead, in ms, in the same clock
     *            domain as the tunnels' expirations ({@link RouterContext#clock()})
     * @return the two verdict names, sending leg then reply leg; an entry is
     *         null when that leg is unknown and nothing was counted for it
     * @since 0.9.72+
     */
    private String[] probeRoundLegs(long now) {
        boolean inbound = _cfg.isInbound();
        StatManager sm = getContext().statManager();
        String[] rv = new String[2];
        TunnelInfo sent = _outTunnel;
        if (sent != null) {
            boolean expired = sent.getExpiration() <= now;
            boolean noSession = false;
            if (!expired) {
                Hash hop = buildRequestHop(sent);
                noSession = hop != null && !getContext().commSystem().isEstablished(hop);
            }
            rv[0] = dispatchLegVerdict(expired, _partnerFallback && inbound, noSession);
            sm.addRateData(directionStat(inbound, rv[0]), 1);
        }
        TunnelInfo reply = _replyTunnel;
        if (reply != null) {
            rv[1] = replyLegVerdict(reply.getExpiration() <= now, _partnerFallback && !inbound,
                                    firstReadingPending(reply));
            sm.addRateData(directionStat(inbound, rv[1]), 1);
        }
        return rv;
    }

    /**
     * <p>The words for the leg a silent round failed on, or null when neither leg
     * explains it and the round should stay a counter rather than a row.
     * <p>The sending leg is read first: a round cannot be answered at all if the
     * tunnel it went into was gone or had nobody to hand it to, and blaming the
     * reply leg beside that would name the second suspect for one fault.
     *
     * @param dispatch the sending leg's verdict from {@link
     *                 #dispatchLegVerdict(boolean, boolean, boolean)}, null when
     *                 the leg is unknown
     * @param reply the reply leg's verdict from {@link
     *              #replyLegVerdict(boolean, boolean, boolean)}, null when the
     *              leg is unknown
     * @return the words for the {@code Reason:} segment, or null when both legs
     *         were sound
     * @since 0.9.72+
     */
    static String legFaultWords(String dispatch, String reply) {
        if ("LegDispatchExpired".equals(dispatch)) {return "The tunnel it was sent through expired first";}
        if ("LegDispatchBorrowed".equals(dispatch)) {return "It was sent through a tunnel borrowed outside the pool";}
        if ("LegDispatchNoSession".equals(dispatch)) {return "No transport session to the hop it was handed to";}
        if ("LegReplyExpired".equals(reply)) {return "The reply tunnel expired before the deadline";}
        if ("LegReplyBorrowed".equals(reply)) {return "The reply leg was borrowed outside the pool";}
        if ("LegReplyUntested".equals(reply)) {return "The reply leg had never been measured";}
        return null;
    }

    /**
     * <p>The hop a round was physically handed to on one of the two legs - the
     * gateway of an inbound tunnel, the second hop of an outbound one, because
     * for an outbound tunnel our own router is the first hop. The same derivation
     * {@link BuildRequestor#getBuildRequestPeer} uses for build expiry, so the
     * test and the build cannot blame different peers.
     *
     * @param tunnel the leg to take the hop from, non-null
     * @return the peer, null for a single-hop outbound tunnel
     * @since 0.9.72+
     */
    static Hash buildRequestHop(TunnelInfo tunnel) {
        if (tunnel.isInbound()) {return tunnel.getPeer(0);}
        return tunnel.getLength() > 1 ? tunnel.getPeer(1) : null;
    }

    /**
     * <p>How much lifetime a leg had left when the round was declared dead, in the
     * words the row uses. "The tunnel it was sent through expired first" is a claim
     * about a number, and without the number the row cannot be told apart from a
     * stale reference to a tunnel that is still live - which is exactly the
     * ambiguity a first reading of the live rows produced on 2026-12-23.
     *
     * @param expiration when the tunnel stops being usable, in ms, in the same
     *                   clock domain as {@code now} ({@link RouterContext#clock()})
     * @param now the moment the round was declared dead, in ms
     * @return "had 9m left" while it lives, "expired 12s ago" once it does not
     * @since 0.9.72+
     */
    static String lifetimeWords(long expiration, long now) {
        long delta = expiration - now;
        return delta <= 0 ? "expired " + DataHelper.formatDuration(-delta) + " ago"
                          : "had " + DataHelper.formatDuration(delta) + " left";
    }

    /**
     * <p>The same reading for one leg of the round, read against the router's own
     * clock - the clock every tunnel expiration in the router is written with.
     *
     * @param tunnel the leg to measure, null when the leg is unknown
     * @return the words for the {@code Lifetime:} segment, or {@code unknown}
     * @since 0.9.72+
     */
    private String legLifetimeWords(TunnelInfo tunnel) {
        return tunnel == null ? "unknown" :
               lifetimeWords(tunnel.getExpiration(), getContext().clock().now());
    }

    /**
     * <p>The short name of one leg of a round, for the row that reports which leg
     * failed. The short form only: the full {@code toString()} writes the whole
     * hop list at INFO, and this row is written once per explained failure.
     *
     * @param tunnel the tunnel, null when the leg is unknown
     * @return the tunnel's direction, class and destination, or {@code None}
     * @since 0.9.72+
     */
    static String tunnelLabel(TunnelInfo tunnel) {
        if (tunnel == null) {return "None";}
        return (tunnel.isInbound() ? "Inbound " : "Outbound ") +
               (tunnel.getDestination() == null ? "Exploratory tunnel" : "Client tunnel") +
               tunnel.toShortName();
    }

    /**
     * <p>Excuse a failed round because the tunnel is still inside its grace
     * period: it has not yet had a realistic chance to settle, join the
     * LeaseSet, or carry the traffic that would prove it, so the round is
     * observed but not charged.  Without this, the fastest retest interval
     * plus a four-strike threshold condemns a new tunnel in about 90s — a
     * sixth of its lifetime — and the pool never settles.
     * <p>Split out of {@link #testFailed}, which is already well past the
     * complexity budget, so this does not add to it.
     *
     * @return true when the round was deferred
     * @since 0.9.71+
     */
    private boolean deferIfTooYoungToJudge() {
        if (!withinYoungTunnelGrace(_cfg.getCreationTime(), System.currentTimeMillis())) {
            return false;
        }
        getContext().statManager().addRateData(directionStat(_cfg.isInbound(), "GraceDeferred"), 1);
        if (_log.shouldDebug()) {
            _log.debug("Tunnel Test failed -> Too young to judge\n* Deferring test of " + _cfg);
        }
        if (!scheduleRetest(false)) {
            cleanupTunnelTracking();
            decrementIfCounted();
        }
        return true;
    }

    /**
     * <p>Whether a failed round should be excused because the tunnel is too new
     * to have been fairly judged.  Static and clock-injected so the boundary
     * is testable, and so "never built" is representable.
     *
     * @param creationTimeMs when the tunnel was built, 0 if unknown
     * @param nowMs current time in ms
     * @return true when the tunnel is still inside its grace period
     * @since 0.9.71+
     */
    static boolean withinYoungTunnelGrace(long creationTimeMs, long nowMs) {
        if (creationTimeMs <= 0) {return false;}
        long age = nowMs - creationTimeMs;
        // A creation time in the future means a clock step; do not excuse it.
        return age >= 0 && age < YOUNG_TUNNEL_GRACE_MS;
    }

    /**
     * <p>Failure rate at or above which a reply partner counts as implicated in
     * the round that just failed.  A rate rather than a repeat flag: a flag
     * tracks how often a partner is re-picked, which measures pool churn
     * instead of partner health.
     * @since 0.9.71+
     */
    static final double IMPLICATED_REPLY_PARTNER_RATE = 0.5d;
    /**
     * <p>Reply partner router hash to the time it was last blamed for a failed
     * round, per direction.  Split by direction because the diagnosis is
     * asymmetric: a reply leg that repeatedly fails for inbound tests is a
     * different finding from one that does so for outbound.
     * @since 0.9.71+
     */
    private static final Map<Hash, long[]> _inboundReplyPartnerTally = new ConcurrentHashMap<>();
    /** <p>Outbound test results tallied per reply partner peer. */
    private static final Map<Hash, long[]> _outboundReplyPartnerTally = new ConcurrentHashMap<>();

    /**
     * <p>The pool manager, reached through this job's own pool rather than
     * {@code RouterContext.tunnelManager()}.  The latter is the public
     * {@link net.i2p.router.TunnelManagerFacade} interface, and adding the
     * ranked-partner methods there would break every out-of-tree implementor
     * for the sake of two test-cycle call sites.
     *
     * @return the pool manager, or null if this job has no pool
     * @since 0.9.71+
     */
    private TunnelPoolManager poolManager() {
        return _pool == null ? null : _pool.getTunnelPoolManager();
    }

    /**
     * <p>Failure rate of a reply partner: failures divided by rounds it carried.
     * A rate is the only figure comparable between partners. A raw "blamed
     * before" flag reads a stable pool as bad and a churning pool as good,
     * because it tracks how often a partner is re-picked rather than how
     * often it fails.  That confound was visible in the field: outbound tests
     * drew partners from the stable inbound pool and showed a 74% repeat
     * share, while inbound tests drew from the churning outbound pool and
     * showed 15%.  Neither number said anything about partner health.
     *
     * @param tally partner to failure/use counts, may be null
     * @param replyPartner the tunnel the reply came back through, may be null
     * @return failures per round carried, 0 when nothing is recorded
     * @since 0.9.71+
     */
    static double replyPartnerFailureRate(Map<Hash, long[]> tally, TunnelInfo replyPartner) {
        if (tally == null || tally.isEmpty() || replyPartner == null) {return 0d;}
        Hash gateway = replyPartner.getGateway();
        if (gateway == null) {return 0d;}
        long[] counts = tally.get(gateway);
        if (counts == null || counts[1] <= 0) {return 0d;}
        return (double) counts[0] / (double) counts[1];
    }

    /**
     * <p>Record one round against its reply partner: the use always, the failure
     * only when the round failed.  Bounded, because this rolls over every
     * destination the router serves.
     *
     * @param tally partner to failure/use counts
     * @param replyPartner the tunnel the reply came back through, may be null
     * @param failed true when the round failed
     * @since 0.9.71+
     */
    static void noteReplyPartnerRound(Map<Hash, long[]> tally, TunnelInfo replyPartner, boolean failed) {
        if (tally == null || replyPartner == null) {return;}
        Hash gateway = replyPartner.getGateway();
        // ConcurrentHashMap rejects a null key, and a partner's peer array is
        // not populated until its build completes -- a 0-hop tunnel is length 1
        // with a null entry until then.
        if (gateway == null) {return;}
        long[] counts = tally.get(gateway);
        if (counts == null) {
            long[] fresh = new long[2];
            counts = tally.putIfAbsent(gateway, fresh);
            if (counts == null) {counts = fresh;}
        }
        counts[1]++;
        if (failed) {counts[0]++;}
        pruneReplyPartnerTally(tally);
    }

    /**
     * <p>Keep the tally bounded.  Drops an arbitrary entry once over the cap:
     * the per-partner rate is a running diagnostic, so evicting the least
     * interesting entry is preferable to the scan that an oldest-first
     * eviction needs on every round.
     *
     * @param tally partner to failure/use counts
     * @since 0.9.71+
     */
    static void pruneReplyPartnerTally(Map<Hash, long[]> tally) {
        while (tally.size() > MAX_REPLY_PARTNER_MEMORY) {
            Hash victim = null;
            for (Hash k : tally.keySet()) {victim = k; break;}
            if (victim == null || tally.remove(victim) == null) {return;}
        }
    }

    /**
     * <p>The per-context tally of reply partners, holding for each one the number
     * of rounds it carried and the time it was last blamed.
     *
     * @param inbound true for the inbound tally, false for the outbound one
     * @return the live tally map, which the caller must synchronize on
     */
    static Map<Hash, long[]> replyPartnerMemory(boolean inbound) {
        return inbound ? _inboundReplyPartnerTally : _outboundReplyPartnerTally;
    }

    /**
     * <p>Tally this round's result against the peer that relayed the reply.
     *
     * @param inbound true for an inbound test
     * @param replyPartner the peer that relayed the reply
     * @param failed true if the round failed
     */
    private void attributeRoundToReplyPartner(boolean inbound, TunnelInfo replyPartner, boolean failed) {
        noteReplyPartnerRound(replyPartnerMemory(inbound), replyPartner, failed);
    }

    /** <p>Context the cached config values were read from. */
    private static volatile RouterContext _cfgCtx;
    /** <p>When the cached config values were last read. */
    private static volatile long _cfgRefreshed;
    /** <p>Cached limit on concurrent tests. */
    private static volatile int _cachedMaxConcurrent;
    /** <p>Cached shortest interval between tests. */
    private static volatile int _cachedMinTestPeriod;
    /** <p>Cached longest interval between tests. */
    private static volatile int _cachedMaxTestPeriod;
    /** <p>Cached shortest delay before a test times out. */
    private static volatile int _cachedMinTestDelay;
    /** <p>Cached longest delay before a test times out. */
    private static volatile int _cachedMaxTestDelay;
    /** <p>Cached pool coverage needed to skip testing. */
    private static volatile double _cachedPoolCoverageThreshold;
    /** <p>Cached test limit for exploratory pools. */
    private static volatile int _cachedMaxExploratoryPerPool;
    /** <p>Cached test limit for client pools. */
    private static volatile int _cachedMaxClientPerPool;
    /** <p>Cached base limit on queued tests. */
    private static volatile int _cachedBaseMaxQueued;
    /** <p>Cached hard limit on queued tests. */
    private static volatile int _cachedHardLimit;
    /** <p>How often the cached config values are refreshed. */
    private static final long CONFIG_REFRESH_MS = 30 * 1000L;

    /**
     * <p>Tuned test-job params, -1 = use router config.
     * Set by the Tuner when autotuning the corresponding testJob params.
     * @since 0.9.71+
     */
    private static volatile int _tunedMinTestPeriod = -1;
    /** <p>Tuner-set longest test interval, -1 when untuned. */
    private static volatile int _tunedMaxTestPeriod = -1;
    /** <p>Tuner-set shortest test timeout, -1 when untuned. */
    private static volatile int _tunedMinTestDelay = -1;
    /** <p>Tuner-set longest test timeout, -1 when untuned. */
    private static volatile int _tunedMaxTestDelay = -1;

    /**
     * <p>Set the min test period (called by Tuner).
     * @param ms the min test period in ms
     * @since 0.9.71+
     */
    public static void setMinTestPeriod(int ms) { _tunedMinTestPeriod = ms; }
    /**
     * <p>Set the max test period (called by Tuner).
     * @param ms the max test period in ms
     * @since 0.9.71+
     */
    public static void setMaxTestPeriod(int ms) { _tunedMaxTestPeriod = ms; }
    /**
     * <p>Set the min test delay (called by Tuner).
     * @param ms the min test delay in ms
     * @since 0.9.71+
     */
    public static void setMinTestDelay(int ms) { _tunedMinTestDelay = ms; }
    /**
     * <p>Set the max test delay (called by Tuner).
     * @param ms the max test delay in ms
     * @since 0.9.71+
     */
    public static void setMaxTestDelay(int ms) { _tunedMaxTestDelay = ms; }
    /**
     * <p>The min test period in effect, tuned value if set else config.
     * @param ctx the router context
     * @return the min test period in ms
     * @since 0.9.71+
     */
    public static int getMinTestPeriod(RouterContext ctx) {
        int t = _tunedMinTestPeriod;
        if (t >= 0) return t;
        refreshTestJobConfig(ctx);
        return _cachedMinTestPeriod;
    }
    /**
     * <p>The max test period in effect, tuned value if set else config.
     * @param ctx the router context
     * @return the max test period in ms
     * @since 0.9.71+
     */
    public static int getMaxTestPeriod(RouterContext ctx) {
        int t = _tunedMaxTestPeriod;
        if (t >= 0) return t;
        refreshTestJobConfig(ctx);
        return _cachedMaxTestPeriod;
    }
    /**
     * <p>The min test delay in effect, tuned value if set else config.
     * @param ctx the router context
     * @return the min test delay in ms
     * @since 0.9.71+
     */
    public static int getMinTestDelay(RouterContext ctx) {
        int t = _tunedMinTestDelay;
        if (t >= 0) return t;
        refreshTestJobConfig(ctx);
        return _cachedMinTestDelay;
    }
    /**
     * <p>Minimum gap between two tests of the <b>same already-tested</b> tunnel.
     * <p>The retest delay is derived from the observed success rate and can
     * bottom out near {@link #getMinTestDelay}, so a pool full of healthy,
     * fast-testing tunnels can re-enter the queue faster than tests complete.
     * That fills the job queue with test work and starves the builds and
     * dispatches that actually move a pool. A floor bounds the retest rate.
     * <p>Applies only to retests. A tunnel's <b>first</b> test is never
     * delayed, so pool population is unaffected.
     * <p>An <b>expedited</b> or <b>suspect</b> test bypasses the floor. Expedited
     * is set when a pool is critical, in deficit, or has zero active tunnels, and
     * those are exactly the states where a long gap would leave a pool empty — the
     * pre-emptive recovery path depends on those tests being prompt. Suspect is
     * this tunnel's own record, see {@link #suspectTunnel}.
     *
     * @since 0.9.71+
     */
    // Raised from 90s: live logs showed a large minority of retest rounds
    // refused by the in-flight gates (see reserveInFlightForToken), so the
    // retry rate was competing with the builds and dispatches it exists to
    // avoid starving. Expedited tests still bypass this floor, so pool
    // recovery when a pool is thin or empty is unaffected.
    private static final long MIN_RETEST_GAP_MS = 120_000;

    /**
     * <p>The max test delay in effect, tuned value if set else config.
     * @param ctx the router context
     * @return the max test delay in ms
     * @since 0.9.71+
     */
    public static int getMaxTestDelay(RouterContext ctx) {
        int t = _tunedMaxTestDelay;
        if (t >= 0) return t;
        refreshTestJobConfig(ctx);
        return _cachedMaxTestDelay;
    }

    /**
     * <p>Refresh the cached test-job configuration from properties at most once
     * per CONFIG_REFRESH_MS, or immediately when the context changes.
     * Benign race: duplicate refreshes are idempotent writes.
     *
     * @param ctx the router context supplying the clock and properties
     */
    private static void refreshTestJobConfig(RouterContext ctx) {
        long now = ctx.clock().now();
        if (_cfgCtx == ctx && now - _cfgRefreshed < CONFIG_REFRESH_MS)
            return;
        _cachedMaxConcurrent = ctx.getProperty("i2p.tunnel.testJob.maxConcurrent",
                                               SystemVersion.isSlow() ? 32 : 64);
        _cachedMinTestPeriod = ctx.getProperty("i2p.tunnel.testJob.minTestPeriod", 3*1000);
        _cachedMaxTestPeriod = ctx.getProperty("i2p.tunnel.testJob.maxTestPeriod", 15*1000);
        _cachedMinTestDelay = ctx.getProperty("i2p.tunnel.testJob.minTestDelay", 30*1000);
        _cachedMaxTestDelay = ctx.getProperty("i2p.tunnel.testJob.maxTestDelay", 90*1000);
        _cachedMaxExploratoryPerPool = ctx.getProperty("i2p.tunnel.testJob.maxExploratoryPerPool", 12);
        _cachedMaxClientPerPool = ctx.getProperty("i2p.tunnel.testJob.maxClientPerPool", 24);
        _cachedBaseMaxQueued = ctx.getProperty("i2p.tunnel.testJob.maxQueued",
                                               SystemVersion.isSlow() ? 64 : 96);
        _cachedHardLimit = ctx.getProperty("i2p.tunnel.testJob.hardLimit",
                                           SystemVersion.isSlow() ? DEFAULT_HARD_LIMIT_SLOW
                                                                  : DEFAULT_HARD_LIMIT_FAST);
        String val = ctx.getProperty("i2p.tunnel.testJob.poolCoverageThreshold");
        if (val != null) {
            try {
                _cachedPoolCoverageThreshold = Double.parseDouble(val);
            } catch (NumberFormatException e) {
                // fall through
                _cachedPoolCoverageThreshold = 0.95;
            }
        } else {
            _cachedPoolCoverageThreshold = 0.95;
        }
        _cfgCtx = ctx;
        _cfgRefreshed = now;
    }

    /**
     * <p>Maximum number of tunnel tests that can run concurrently.
     * Prevents overwhelming the router with too many simultaneous tunnel tests.
     * This value can be adjusted based on system capacity.
     * Tunable via {@code i2p.tunnel.testJob.maxConcurrent} (default: 64 fast / 32 slow).
     *
     * @param ctx the router context whose properties are cached
     * @return the max concurrent tests
     */
    private static int getMaxConcurrentTests(RouterContext ctx) {
        refreshTestJobConfig(ctx);
        return _cachedMaxConcurrent;
    }

    /**
     * <p>The minimum test period from config or default (3s).
     * Tunable via {@code i2p.tunnel.testJob.minTestPeriod} (default: 3000).
     * @return the min test period
     */
    private int getMinTestPeriod() {
        return getMinTestPeriod(getContext());
    }

    /**
     * <p>The maximum test period from config or default (15s).
     * Tunable via {@code i2p.tunnel.testJob.maxTestPeriod} (default: 15000).
     * @return the max test period
     */
    private int getMaxTestPeriod() {
        return getMaxTestPeriod(getContext());
    }

    /** <p>Recent test results kept for the success rate. */
    private static final int SUCCESS_HISTORY_SIZE = 3; // Track last 3 results
    /** <p>Job queue lag in ms above which testing is deferred. */
    private static final int MAX_LAG_FOR_SCHEDULE = 150;
    /**
     * <p>Hard ceiling on consecutive test failures for server pool tunnels.
     * Without this, dead server pool tunnels keep their slot indefinitely
     * because incrementTestFailures() holds them for the LS republish cycle.
     * At 10+ failures the tunnel is clearly dead — mark it conclusively.
     */
    private static final int MAX_SERVER_POOL_TEST_FAILURES = 10;
    /**
     * <p>Returns the pool coverage needed to skip testing.
     *
     * @param ctx the router context
     * @return the coverage fraction
     */
    private static double getPoolCoverageThreshold(RouterContext ctx) {
        refreshTestJobConfig(ctx);
        return _cachedPoolCoverageThreshold;
    }
    /**
     * <p>Returns the test limit for exploratory pools.
     *
     * @param ctx the router context
     * @return the maximum concurrent tests
     */
    private static int getMaxExploratoryPerPool(RouterContext ctx) {
        refreshTestJobConfig(ctx);
        return _cachedMaxExploratoryPerPool;
    }
    /**
     * <p>Returns the test limit for client pools.
     *
     * @param ctx the router context
     * @return the maximum concurrent tests
     */
    private static int getMaxClientPerPool(RouterContext ctx) {
        refreshTestJobConfig(ctx);
        return _cachedMaxClientPerPool;
    }

    /**
     * <p>Per-pool test budget for client pools, bounded by three knobs:
     * the Tuner budget (dynamic), the pool-coverage cap (at most
     * coverageThreshold of a pool's active tunnels under test at once),
     * and the absolute per-pool cap.  With defaults the Tuner budget
     * (effectively unlimited) is superseded by the coverage cap.
     * <p>
     * Takes a pre-fetched active count: callers that already needed it
     * (criticality checks, zero-active bypasses) avoid a second O(tunnels)
     * scan inside this method.
     *
     * @param ctx the router context
     * @param pool the client pool, never null
     * @param activeCount the pool's active tunnel count, fetched by the caller
     * @return maximum concurrent test claims for this pool
     * @since 0.9.71+
     */
    private static int getClientPoolTestBudget(RouterContext ctx, TunnelPool pool, int activeCount) {
        int coverageCap = Math.max(1, (int) Math.ceil(activeCount * getPoolCoverageThreshold(ctx)));
        return Math.min(Math.min(Tuner.getTestClientBudget(), coverageCap), getMaxClientPerPool(ctx));
    }
    /** <p>Success rate assumed for a tunnel with no history. */
    private static final float DEFAULT_SUCCESS_RATE = 0.5f; // 50% for new tunnels

    /**
     * <p>How recently data must have flowed through a tunnel for us to trust
     * it over the test result.  If data was seen within this window, the
     * test failure is treated as a false negative (reply-path issue).
     * <p>The window is one tunnel lifetime: proof older than that describes a
     * tunnel that is gone, and what bounds how often the trust is granted is the
     * exemption budget refilled in {@code TunnelCreatorConfig.recordRealTraffic()},
     * not the age. The 30s this used to be could not be met at all: a GOOD tunnel
     * that carried traffic inside {@link #TRAFFIC_DEFER_MS} has its retest
     * deferred by {@link #shouldDeferActiveGoodTunnel}, so by the time a failure
     * is recorded the freshest proof on a working tunnel is already minutes old.
     * Measured over 42 minutes: 25 drop lines, proof ages 7-12 minutes, none
     * under 30s, and the hold it guards fired 0 times.
     * @since 0.9.69+
     */
    static final long RECENT_TRAFFIC_MS = 10 * 60 * 1000L;

    /**
     * <p>How recently a tunnel must have carried real (non-test) traffic for
     * the pool to clear its FAILING flag and mark it GOOD.  Real traffic is
     * proof the tunnel works — a tunnel receiving or sending data has not
     * failed.  Only FAILING (not FAILED) tunnels are cleared, so a genuinely
     * dead tunnel still accumulates failures during quiet periods and is
     * removed.
     * @since 0.9.71+
     */
    static final long TRAFFIC_PROOF_MS = 2 * 60 * 1000L;

    /**
     * <p>How long after the last real traffic a tunnel test may be held back.
     * Recent traffic makes a retest of a GOOD tunnel low-priority: the traffic
     * already proves the tunnel carries data, and a round under load risks a
     * false negative.  The defer is capacity-aware, not absolute — while a
     * test slot is free the retest runs anyway and refreshes the latency
     * sample the console shows (see {@link #shouldDeferActiveGoodTunnel}).
     * This is the recency window that arms the defer; the wait itself is
     * bounded by {@link #ACTIVE_GOOD_EBB_RETRY_MS}.
     * @since 0.9.71+
     */
    static final long TRAFFIC_DEFER_MS = 3 * 60 * 1000L;

    /**
     * <p>Shortest wait before re-checking an active-GOOD deferral.  Below this
     * the recheck is not worth a queue slot: it would fire almost
     * immediately and re-evaluate the same contention it just saw.
     * @since 0.9.71+
     */
    static final long EBB_RETRY_FLOOR_MS = 5 * 1000L;

    /**
     * <p>Longest a retest may be pushed out while its tunnel is busy.  Waiting
     * the full {@link #TRAFFIC_DEFER_MS} window let the tunnel expire out
     * from under the retest chain (the expiry pre-check compares against
     * delay + 3 test periods, so a long delay makes {@link #scheduleRetest} give up
     * and drop the test entirely); a bounded retry instead brings the job
     * back to re-check contention while the tunnel is still alive.
     * @since 0.9.71+
     */
    static final long ACTIVE_GOOD_EBB_RETRY_MS = 30 * 1000L;

    /**
     * <p>Maximum number of TestJob instances that should be queued before deferring new ones.
     * Prevents job queue saturation from too many waiting tunnel tests.
     * Tunable via {@code i2p.tunnel.testJob.maxQueued} (default: 96 fast / 64 slow).
     * Dynamically overridden by the Tuner at runtime; when it still holds the
     * built-in default, the configured property value is applied on first use.
     */
    private static final int DEFAULT_QUEUED_LIMIT = SystemVersion.isSlow() ? 64 : 96;

    /**
     * <p>The queue ceiling actually in force. Starts at
     * {@link #DEFAULT_QUEUED_LIMIT} and is replaced either by the Tuner or by
     * the {@code i2p.tunnel.testJob.maxQueued} property, so read it rather than
     * assuming either.
     */
    public static volatile int maxQueuedTests = DEFAULT_QUEUED_LIMIT;

    /**
     * <p>Refresh {@link #maxQueuedTests} from the configured property when the
     * Tuner has not overridden the static dynamically.
     *
     * @param ctx the router context holding the configured limit
     */
    private static void applyConfiguredQueuedLimit(RouterContext ctx) {
        int configured = getBaseMaxQueuedTests(ctx);
        if (maxQueuedTests == DEFAULT_QUEUED_LIMIT && maxQueuedTests != configured) {
            maxQueuedTests = configured;
        }
    }

    /**
     * <p>Base max queued tests value, read from PROP or static default.
     * @param ctx the router context whose configuration supplies the limit
     * @return configured base max queued tests
     */
    private static int getBaseMaxQueuedTests(RouterContext ctx) {
        refreshTestJobConfig(ctx);
        return _cachedBaseMaxQueued;
    }

    /**
     * <p>Default instance memory bound on a fast router, used when
     * {@code i2p.tunnel.testJob.hardLimit} is unset. Named so the Tuner's
     * ceiling for {@code tunnel.testJob.maxQueued} can be checked against it —
     * see {@code TunerParamRegistrationTest}.
     *
     * @since 0.9.72+
     */
    static final int DEFAULT_HARD_LIMIT_FAST = 512;

    /**
     * <p>Default instance memory bound on a slow router.
     *
     * @since 0.9.72+
     */
    static final int DEFAULT_HARD_LIMIT_SLOW = 384;

    /**
     * <p>Multiple of the tuned queue cap that the instance memory bound is kept
     * at, so the pump can always admit what the scheduling cap allows.
     *
     * @since 0.9.72+
     */
    static final int HARD_LIMIT_HEADROOM = 2;

    /**
     * <p>The instance memory bound before lag scaling: the configured value, but
     * never below {@link #HARD_LIMIT_HEADROOM} times the tuned queue cap.
     * <p>
     * The Tuner parameter that reacts to {@code tunnel.testBatchDenied} writes
     * {@link #maxQueuedTests}, while the batch pump that emits that stat
     * compares the same instance counter against this bound. With the bound
     * below the cap, the knob could not move the gate that produced its own
     * signal: a live router held {@code maxQueued} at its 256 ceiling while
     * every denial came from a 512 bound. Deriving a floor from the tuned cap
     * keeps the two in step without letting the bound fall below what the
     * operator configured.
     *
     * @param configured the configured bound; values &lt;= 0 pass through
     *                   untouched, as in {@link #scaleHardLimit(int, long)}
     * @param queueCap the tuned {@link #maxQueuedTests}
     * @return the bound to scale by lag
     * @since 0.9.72+
     */
    static int effectiveHardLimit(int configured, int queueCap) {
        if (configured <= 0) {
            return configured;
        }
        return Math.max(configured, Math.max(queueCap, 0) * HARD_LIMIT_HEADROOM);
    }

    /**
     * <p>Hard limit for total TestJob instances (queued + active).
     * Above this threshold, no new tests are scheduled until count decreases.
     * Prevents ever-increasing backlogs that could cause job lag.
     * <p>
     * Scales down under job queue pressure to prevent TestJobs from
     * starving critical router jobs, but never below half the base
     * limit — see {@link #scaleHardLimit(int, long)}.
     * <p>
     * The base is the configured value floored at twice the tuned queue cap —
     * see {@link #effectiveHardLimit(int, int)}.
     * <p>
     * Tunable via {@code i2p.tunnel.testJob.hardLimit} (default: 512 fast / 384 slow).
     * @param ctx the router context
     * @return the pressure-scaled hard limit
     */
    public static int getHardLimit(RouterContext ctx) {
        refreshTestJobConfig(ctx);
        // Scale down under job queue pressure so TestJobs don't starve
        // critical jobs like lease set renewal, tunnel building, and
        // database lookups.
        return scaleHardLimit(effectiveHardLimit(_cachedHardLimit, maxQueuedTests),
                              ctx.jobQueue().getMaxLag());
    }

    /**
     * <p>Scale the TestJob hard limit down when the job queue is lagging, with
     * the scale-down floored at half the base limit.  Quartering under
     * sustained lag starved the tunnel test queue — UNTESTED tunnels piled
     * up while the shrunken limit blocked scheduling, and the pool never
     * recovered enough GOOD tunnels to publish — so extreme lag now gets
     * the same half-limit response as moderate lag.
     *
     * @param base configured hard limit; values &lt;= 0 pass through untouched
     * @param maxLag current job queue max lag (ms)
     * @return base unchanged when lag is at or below 5s (or base is
     *         non-positive), otherwise at least {@code base / 2}
     * @since 0.9.71+
     */
    static int scaleHardLimit(int base, long maxLag) {
        if (base <= 0 || maxLag <= 5_000) {
            return base;
        }
        return Math.max(base / 2, 1);
    }

    /**
     * <p>Runtime state owned by a single router context: the first-test buffer
     * and its pump flag, the instance and in-flight gauges, and the
     * running-test map.  State is keyed by context because RouterContext
     * documents multiple router instances in one JVM — a static buffer would
     * let a pump for context A drain context B's candidates using A's clock,
     * queue, stats, and dispatcher.
     *
     * @since 0.9.71+
     */
    static final class BatchState {

        /**
         * <p>Holds nothing beyond the field initializers below.
         */
        BatchState() {}

        /**
         * <p>TestJob instances (queued + running) in this context; the memory
         * bound checked against {@link #getHardLimit(RouterContext)}.
         */
        final AtomicInteger totalTestJobs = new AtomicInteger();

        /**
         * <p>Which tunnels currently have a test instance registered, so a
         * duplicate cannot be created.  Key: tunnel key, Value: the instance.
         */
        final ConcurrentHashMap<Long, TestJob> runningTests =
                new ConcurrentHashMap<Long, TestJob>();

        /**
         * <p>Outstanding test-instance claims per pool, one per created TestJob
         * (queued or running), released exactly once when the instance
         * terminates.  Feeds the per-pool budget in {@link #shouldSchedule}.
         * Key: pool identifier, Value: outstanding claims in that pool.
         */
        final ConcurrentHashMap<String, AtomicInteger> poolTestCounts =
                new ConcurrentHashMap<String, AtomicInteger>();

        /**
         * <p>Tests dispatched to the network and awaiting a reply or timeout,
         * across all pools.  Unlike runningTests (which also counts delayed
         * retests parked in the queue), this measures pressure actually on
         * the wire and is the capacity gate for the batched first-test pump.
         */
        final AtomicInteger inFlight = new AtomicInteger();

        /**
         * <p>Per-pool dispatched tests awaiting completion, for the client and
         * exploratory per-pool budget gates.
         * Key: pool identifier, Value: in-flight tests in that pool.
         */
        final ConcurrentHashMap<String, AtomicInteger> poolInFlight =
                new ConcurrentHashMap<String, AtomicInteger>();

        /**
         * <p>Rounds that hold their in-flight permits right now, keyed by the id
         * issued when the permits were taken. The two gauges above are
         * counters: a permit taken and never returned, or returned by a round
         * that never took one, moves them off the truth and nothing notices,
         * so a gauge stuck high refuses tests for the rest of the uptime and a
         * gauge stuck low puts more rounds on the wire than the cap allows.
         * This registry is the truth the gauges are checked against — one entry
         * per armed round, added on reserve, removed on release. It stays
         * bounded by the in-flight cap, because a permit that is never returned
         * also blocks the dispatch that would have added another.
         */
        final ConcurrentHashMap<Long, RoundToken> armedRounds =
                new ConcurrentHashMap<Long, RoundToken>();

        /** <p>Issues the {@link #armedRounds} keys. */
        final AtomicLong permitSequence = new AtomicLong();

        /**
         * <p>Bumped by every batch reset, so a round armed before the reset is
         * distinguishable from one armed after. The reset zeroes the in-flight
         * gauges; a late release from the old generation would otherwise take a
         * permit away from a round that is still on the wire.
         */
        final AtomicLong batchGeneration = new AtomicLong();

        /**
         * <p>In-flight gauge error seen on the previous reconcile pass, 0 when the
         * gauges were exact. An error is repaired only when the same value is
         * seen twice in a row, so a reserve or release landing between the
         * gauge read and the registry walk is not mistaken for a leak.
         */
        final AtomicInteger inFlightDrift = new AtomicInteger();

        /** <p>Per-pool in-flight gauge error from the previous reconcile pass. */
        final AtomicInteger poolInFlightDrift = new AtomicInteger();

        /** <p>Last time an in-flight repair was logged (global rate limit). */
        final AtomicLong lastDriftLog = new AtomicLong();

                        /** <p>Guards firstTestBuffer and bufferedKeys. */
        final Object bufferLock = new Object();

                        /** <p>First-test candidates awaiting batched dispatch, oldest first. */
        final Deque<PendingTest> firstTestBuffer = new ArrayDeque<PendingTest>();

                        /** <p>Tunnel keys currently in firstTestBuffer, for offer-time dedupe. */
        final Set<Long> bufferedKeys = new HashSet<Long>();

                        /** <p>Set while a PumpJob is queued or running; cleared when the buffer drains. */
        final AtomicBoolean pumpQueued = new AtomicBoolean();

                        /** <p>Last time a batch-denial INFO line was logged (global rate limit). */
        final AtomicLong lastDenialLog = new AtomicLong();

        /**
         * <p>True while a restart or shutdown is draining the subsystem: offers
         * and dispatch are refused until the reset finishes.
         */
        volatile boolean quiesced;
    }

    /**
     * <p>One {@link BatchState} per router context.  Identity-keyed, since
     * RouterContext does not override equals; production holds exactly one
     * entry and tests hold one per mock context.
     */
    private static final ConcurrentHashMap<RouterContext, BatchState> BATCH_STATES =
            new ConcurrentHashMap<RouterContext, BatchState>();

    /**
     * <p>The runtime state for a router context, created on first use.  Every
     * buffer, gauge, permit, and pump flag lives in the returned state, so
     * two contexts can never observe each other's dispatch state.
     *
     * @param ctx the router context, never null
     * @return that context's batch state, never null
     * @since 0.9.71+
     */
    static BatchState batchState(RouterContext ctx) {
        BatchState state = BATCH_STATES.get(ctx);
        if (state != null) return state;
        BatchState created = new BatchState();
        BatchState prev = BATCH_STATES.putIfAbsent(ctx, created);
        return prev != null ? prev : created;
    }

    /**
     * <p>Register the test-path rate stats this class writes, so
     * {@code addRateData()} records real rates instead of reporting invalid
     * names.  Called once per router context from
     * {@code TunnelPoolManager}'s constructor.
     * <p>Units: every batch rate is an event count (value 1 per event), so a
     * rate of N means N events in the period.  {@code testBufferOffered} and
     * {@code testBufferRejected} count candidates, {@code testBufferDropped}
     * counts candidates evicted or discarded as stale, {@code
     * testBatchDenied} counts drain passes refused by a gate, and {@code
     * testBatchDispatched} counts rounds actually sent.  The three gate
     * gauges are the exception: each carries the current value of one of the
     * numbers {@link #batchDenialReason} compares against a cap, so their
     * rate is that value, not an event count.
     *
     * @param stats the context's stat manager, never null
     * @param periods the rate periods to record on, never null
     * @since 0.9.71+
     */
    static void registerBatchStats(StatManager stats, long[] periods) {
        stats.createRequiredRateStat("tunnel.testFailedLocalHopUnreachable",
                "Tunnel tests failing with no local hop session (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testBufferOffered",
                "First-test candidates accepted into the batch buffer (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testBufferDropped",
                "First-test candidates evicted or discarded (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testBufferRejected",
                "Buffered candidates refused at dispatch (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testBatchDenied",
                "Batch drain passes denied by the in-flight gates (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testBatchDispatched",
                "Test rounds dispatched by the batch pump (count)",
                "Tunnels", periods);
        // Written from every defer path; previously undeclared, so
        // addRateData() dropped it silently and deferrals were invisible.
        stats.createRequiredRateStat("tunnel.testDeferred",
                "Tests deferred (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testPartnerUnavailable",
                "No paired-pool partner (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.pairedPoolKickExhausted",
                "Paired-pool kicks exhausted (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.postKickDeferralExhausted",
                "Deferral budget exhausted (count)", "Tunnels", periods);
        // Both written since the commits that added them and never declared, so
        // addRateData() dropped every sample: neither name reached the stats
        // page, and the lag guard's skips and the traffic-trust exemptions both
        // looked like counters that existed.
        stats.createRequiredRateStat("tunnel.testExploratorySkipped",
                "Exploratory tunnel test skipped under job lag (tunnel length in hops)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testFailedDataTrust",
                "Tunnel test failure exempted on recent real traffic (verified bytes transferred)",
                "Tunnels", periods);
        // Gauges, not event counts: each is one of the three values
        // batchDenialReason() compares against a cap, and none of them was
        // exported, so a saturated gate showed up as a denial count with no
        // way to tell which cap bound. Sampled once per pump pass by
        // recordGateGauges().
        stats.createRequiredRateStat("tunnel.testInstanceCount",
                "TestJob instances holding a slot (gauge)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testInFlightCount",
                "Test rounds on the wire awaiting a reply (gauge)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testRegisteredCount",
                "Tunnels with a registered test instance (gauge)", "Tunnels", periods);
        // The instances that hold a slot but have no round to run — see
        // JobQueue.getParkedTestJobCount(). Without it, instanceCount says how
        // full the bound is and nothing says why.
        stats.createRequiredRateStat("tunnel.testParkedCount",
                "TestJob instances waiting out a retest delay (gauge)", "Tunnels", periods);
        // testBatchDenied split by the gate that tripped — see
        // denialStatName(). Same event, so the three sum to the total. One
        // count per buffered candidate per buffering episode, not per pump
        // scan: the pump re-checks a waiting candidate four times a second, and
        // these counters drive the Tuner's retest backoff.
        stats.createRequiredRateStat("tunnel.testBatchDeniedInFlight",
                "Buffered first tests refused by the in-flight cap (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testBatchDeniedPoolBudget",
                "Buffered first tests refused by a per-pool budget (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testBatchDeniedHardLimit",
                "Buffered first tests refused by the instance limit (count)",
                "Tunnels", periods);
        // The in-flight gauges are counters, so a permit taken without being
        // returned, or returned twice, leaves them wrong for the rest of the
        // uptime. reconcileInFlight() measures them against the armed rounds
        // and repairs; without this the only sign of the leak is the denial
        // counter it causes.
        stats.createRequiredRateStat("tunnel.testInFlightRepaired",
                "In-flight test counters corrected against armed rounds (count)",
                "Tunnels", periods);
        // Rounds that ran on a busy GOOD tunnel because the traffic-defer
        // budget ran out — the bound that makes the defer terminate (see
        // MAX_TRAFFIC_DEFERRALS).
        stats.createRequiredRateStat("tunnel.testTrafficDeferExhausted",
                "Traffic defer budget spent, busy tunnel tested anyway (count)",
                "Tunnels", periods);
    }

    /**
     * <p>Sample the three gauges the batch admission gate reads, once per pump
     * pass.  {@link #batchDenialReason} compares these live values against
     * the caps and returns the first pair that trips, but only in the
     * rate-limited denial INFO line — one line per three minutes, and only
     * for the gate that tripped first. A denial counter pinned in the
     * thousands therefore said nothing about which cap bound, or whether the
     * instance bound was held by rounds on the wire or by retests parked in
     * the job queue.
     * <p>
     * {@code testInstanceCount} is the memory bound checked against
     * {@link #getHardLimit(RouterContext)}, {@code testInFlightCount} the
     * rounds awaiting a reply checked against the concurrency cap, and
     * {@code testRegisteredCount} the tunnels holding a registration.
     * {@code testParkedCount} is the part of the first that is waiting out a
     * retest delay rather than holding a round on the wire — the gap the other
     * three only imply.
     *
     * @param state the context's batch state, sampled as-is
     * @param stats the context's stat manager, never null
     * @param parkedCount instances waiting out a retest delay, from
     *                    {@link net.i2p.router.JobQueue#getParkedTestJobCount()}
     * @since 0.9.72+
     */
    static void recordGateGauges(BatchState state, StatManager stats, int parkedCount) {
        stats.addRateData("tunnel.testInstanceCount", state.totalTestJobs.get());
        stats.addRateData("tunnel.testInFlightCount", state.inFlight.get());
        stats.addRateData("tunnel.testRegisteredCount", state.runningTests.size());
        stats.addRateData("tunnel.testParkedCount", parkedCount);
    }

    /**
     * <p>Check the in-flight gauges against the rounds that actually hold permits
     * and repair an error seen the same way on two passes in a row. Those
     * gauges are the gate for every dispatch, so a permit taken and never
     * returned refuses first tests for the rest of the uptime, and one returned
     * twice puts more rounds on the wire than the configured cap. Neither is
     * visible on its own: the gauge keeps its wrong value and the denial
     * counters only say a gate refused, not that the gate was wrong.
     * <p>
     * A repair waits for the same error twice because a reserve or a release
     * landing between the gauge read and the registry walk moves the two by one
     * for an instant, and correcting that race would be an error of its own.
     * Passes are one pump run apart (250ms when the queue is quiet), so a real
     * leak is repaired within a second of appearing.
     *
     * @param state the context's batch state
     * @return what was corrected, or null when the gauges were exact or the
     *         error has been seen only once
     * @since 0.9.72+
     */
    static String reconcileInFlight(BatchState state) {
        int armed = state.armedRounds.size();
        int armedWithPool = 0;
        for (RoundToken token : state.armedRounds.values()) {
            if (token.poolId != null) {
                armedWithPool++;
            }
        }
        int counted = state.inFlight.get();
        int poolCounted = sumPoolInFlight(state);
        int drift = counted - armed;
        int poolDrift = poolCounted - armedWithPool;
        // Remember this pass's error and repair only if the previous pass saw
        // exactly the same one.
        boolean repair = drift != 0 && state.inFlightDrift.getAndSet(drift) == drift;
        boolean repairPool = poolDrift != 0 && state.poolInFlightDrift.getAndSet(poolDrift) == poolDrift;
        if (drift == 0) {
            state.inFlightDrift.set(0);
        }
        if (poolDrift == 0) {
            state.poolInFlightDrift.set(0);
        }
        if (!repair && !repairPool) {
            return null;
        }
        if (repair) {
            state.inFlight.set(armed);
        }
        if (repairPool) {
            rebuildPoolInFlight(state);
        }
        return "Rounds counted: " + counted + " * Rounds armed: " + armed +
               " * Pool rounds counted: " + poolCounted +
               " * Pool rounds armed: " + armedWithPool;
    }

    /**
     * <p>Permits the per-pool gauges account for, which is the number of armed
     * rounds belonging to a pool.
     *
     * @param state the context's batch state
     * @return permits counted across all pools
     */
    private static int sumPoolInFlight(BatchState state) {
        int total = 0;
        for (AtomicInteger count : state.poolInFlight.values()) {
            total += count.get();
        }
        return total;
    }

    /**
     * <p>Rebuild the per-pool in-flight gauges from the armed rounds. A release
     * landing between the walk and the rebuild is caught by the next pass,
     * which re-checks the same totals.
     *
     * @param state the context's batch state
     */
    private static void rebuildPoolInFlight(BatchState state) {
        Map<String, Integer> truth = new HashMap<String, Integer>(4);
        for (RoundToken token : state.armedRounds.values()) {
            if (token.poolId != null) {
                Integer seen = truth.get(token.poolId);
                truth.put(token.poolId, seen != null ? seen + 1 : 1);
            }
        }
        state.poolInFlight.clear();
        for (Map.Entry<String, Integer> entry : truth.entrySet()) {
            state.poolInFlight.put(entry.getKey(), new AtomicInteger(entry.getValue()));
        }
    }

    /**
     * <p>Report a repaired in-flight gauge. Rare by construction — the repair
     * leaves the gauge exact, so the next pass is clean — and rate-limited in
     * case a leak reappears every pass.
     *
     * @param state the context's batch state
     * @param ctx the router context
     * @param detail what was corrected, from {@link #reconcileInFlight}
     */
    private static void logInFlightRepair(BatchState state, RouterContext ctx, String detail) {
        long now = ctx.clock().now();
        long last = state.lastDriftLog.get();
        if (now - last >= DRIFT_LOG_INTERVAL_MS && state.lastDriftLog.compareAndSet(last, now)) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldWarn()) {
                log.warn("Test in-flight counters drifted -> Repaired from armed rounds" +
                         "\n* " + detail);
            }
        }
    }

    /**
     * <p>Name of a per-direction test outcome stat.
     * <p>
     * A successful test emits no log line at all, so counters are the only way
     * to see test health by direction. Without them "no outbound tests passed"
     * and "passing tests are not logged" are indistinguishable in a log review.
     * Registration and emission both route through this method, so a stat can
     * never be written without being declared: {@code addRateData()} silently
     * drops names it has not seen.
     *
     * @param inbound true for an inbound tunnel, false for outbound
     * @param success true for a test that passed, false for one that failed
     * @return stat name, e.g. {@code tunnel.testOutboundFailed}
     * @since 0.9.71+
     */
    static String directionStat(boolean inbound, boolean success) {
        return directionStat(inbound, success ? "Success" : "Failed");
    }

    /**
     * <p>Name of a per-direction stat for an outcome that is not simply
     * pass/fail — a confirmation result, or condemnation by the pool.  Shares
     * the {@code tunnel.test{Inbound,Outbound}<event>} scheme so every
     * per-direction test stat is spelled from one place.
     *
     * @param inbound true for an inbound tunnel, false for outbound
     * @param event the outcome, e.g. ConfirmPassed, ConfirmFailed, Condemned
     * @return stat name, e.g. {@code tunnel.testOutboundCondemned}
     * @since 0.9.71+
     */
    static String directionStat(boolean inbound, String event) {
        return "tunnel.test" + (inbound ? "Inbound" : "Outbound") + event;
    }


    /**
     * <p>The per-direction event names registered by
     * {@link #registerDirectionStats}, excluding the pass/fail pair which
     * {@link #directionStat(boolean, boolean)} spells itself.  Held in
     * registration order.
     * <p>Declared in one place so a test can assert the registered set.  A
     * stat that is registered but never emitted sits at zero forever and
     * reads as "this never happens" rather than "this is broken", which is
     * how two dead per-direction counters survived a review here.
     *
     * @since 0.9.71+
     */
    static final String[] DIRECTION_EVENTS = {
        "ConfirmPassed", "ConfirmFailed", "GraceDeferred", "Condemned",
        "FarEndEstablished", "FarEndUnreachable", "FarEndUnknown",
        "PartnerSuspect", "PartnerPairedShort", "PartnerCharged", "DataDropHeld",
        "LegDispatchExpired", "LegDispatchBorrowed", "LegDispatchNoSession", "LegDispatchSound",
        "LegReplyExpired", "LegReplyBorrowed", "LegReplyUntested", "LegReplySound"
    };

    /**
     * <p>Register the per-direction test outcome stats written by
     * {@link #testSuccessful(int)} and by the test-failure handler.
     * <p>
     * The failure counters are written before the inbound traffic exemption is
     * evaluated, so they include failures the exemption later suppresses; the
     * size of that gap is how much the exemption is masking.
     *
     * @param stats manager to declare the stats against
     * @param periods rate periods to record them over
     * @since 0.9.71+
     */
    static void registerDirectionStats(StatManager stats, long[] periods) {
        stats.createRequiredRateStat(directionStat(true, true),
                "Inbound tunnel tests passed (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, true),
                "Outbound tunnel tests passed (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, false),
                "Inbound tunnel tests failed (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, false),
                "Outbound tunnel tests failed (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "ConfirmPassed"),
                "Confirmations passed: 1st failure was the partner's (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "ConfirmPassed"),
                "Confirmations passed: 1st failure was the partner's (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "ConfirmFailed"),
                "Confirmations failed: tunnel charged (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "ConfirmFailed"),
                "Confirmations failed: tunnel charged (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "GraceDeferred"),
                "Tests deferred: tunnel too young to judge (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "GraceDeferred"),
                "Tests deferred: tunnel too young to judge (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "FarEndEstablished"),
                "Failed round: far endpoint still established (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "FarEndEstablished"),
                "Failed round: far endpoint still established (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "FarEndUnreachable"),
                "Failed round: far endpoint unreachable (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "FarEndUnreachable"),
                "Failed round: far endpoint unreachable (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "FarEndUnknown"),
                "Failed round: far endpoint reachability unknown (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "FarEndUnknown"),
                "Failed round: far endpoint reachability unknown (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "Condemned"),
                "Tunnels marked FAILED by the test cycle (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "Condemned"),
                "Tunnels marked FAILED by the test cycle (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "PartnerSuspect"),
                "Rounds deferred: partner leg not usable (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "PartnerSuspect"),
                "Rounds deferred: partner leg not usable (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "PartnerPairedShort"),
                "Rounds deferred past budget: paired pool too short to test through (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "PartnerPairedShort"),
                "Rounds deferred past budget: paired pool too short to test through (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "PartnerCharged"),
                "Rounds charged to the tunnel: partner suspect, defer budget spent (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "PartnerCharged"),
                "Rounds charged to the tunnel: partner suspect, defer budget spent (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "DataDropHeld"),
                "Data-carrying tunnels kept past the removal bar: no independent evidence (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "DataDropHeld"),
                "Data-carrying tunnels kept past the removal bar: no independent evidence (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "LegDispatchExpired"),
                "Silent round: the tunnel it was sent through expired first (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "LegDispatchExpired"),
                "Silent round: the tunnel it was sent through expired first (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "LegDispatchBorrowed"),
                "Silent round: sending leg borrowed outside the pool (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "LegDispatchBorrowed"),
                "Silent round: sending leg borrowed outside the pool (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "LegDispatchNoSession"),
                "Silent round: no transport session to the hop it was handed to (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "LegDispatchNoSession"),
                "Silent round: no transport session to the hop it was handed to (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "LegDispatchSound"),
                "Silent round: sending leg alive at the deadline (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "LegDispatchSound"),
                "Silent round: sending leg alive at the deadline (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "LegReplyExpired"),
                "Silent round: the reply tunnel expired before the deadline (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "LegReplyExpired"),
                "Silent round: the reply tunnel expired before the deadline (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "LegReplyBorrowed"),
                "Silent round: reply leg borrowed outside the pool (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "LegReplyBorrowed"),
                "Silent round: reply leg borrowed outside the pool (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "LegReplyUntested"),
                "Silent round: reply leg had never been measured (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "LegReplyUntested"),
                "Silent round: reply leg had never been measured (count)", "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(true, "LegReplySound"),
                "Silent round: reply leg alive and measured at the deadline (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat(directionStat(false, "LegReplySound"),
                "Silent round: reply leg alive and measured at the deadline (count)",
                "Tunnels", periods);
        // Not a per-direction pair: only an outbound round asks a router that is
        // not ours to inject the reply, so only an outbound round can name a
        // reply tunnel that router already reaches.
        stats.createRequiredRateStat(STAT_REPLY_ADJACENT_GATEWAY,
                "Outbound rounds naming a reply tunnel the far end already reaches (count)",
                "Tunnels", periods);
    }

    /**
     * <p>How often an outbound round named a reply tunnel whose gateway the far
     * end of the tunnel under test already reaches. Declared here beside the
     * other test-cycle stats so the write site and the registration cannot drift
     * apart.
     *
     * @since 0.9.72+
     */
    static final String STAT_REPLY_ADJACENT_GATEWAY = "tunnel.testOutboundReplyAdjacent";

    /**
     * <p>Record one per-direction test outcome event.
     * <p>
     * All four stats are declared {@code (count)}, so every emission must pass
     * a unit value.  The emitters already keep the round-trip time in
     * {@code tunnel.testSuccessTime} / {@code tunnel.testFailedTime}; handing
     * that duration to a count stat makes {@code Average} a sum of milliseconds
     * and hides the pass/fail rate entirely.  Centralising the write here is
     * what makes that mistake unrepresentable at the call sites.
     *
     * @param stats manager to record against
     * @param inbound true for an inbound tunnel, false for outbound
     * @param success true for a test that passed, false for one that failed
     * @since 0.9.71+
     */
    static void recordDirectionStat(StatManager stats, boolean inbound, boolean success) {
        stats.addRateData(directionStat(inbound, success), 1);
    }


    /**
     * <p>Arm a confirming round: mark the failure as unconfirmed, remember the
     * partner that must not be reused, and schedule the round ASAP.  The
     * tunnel is not charged for this failure. Only a confirming round that
     * also fails charges it.
     *
     * @param partner the partner whose failure triggered this, may be null
     * @return true if the confirming round was scheduled, false if it could
     *         not be and the caller should charge the tunnel as before
     * @since 0.9.71+
     */
    private boolean beginConfirmationRound(TunnelInfo partner) {
        _confirmPending = true;
        _excludedPartner = partner;
        if (scheduleRetest(true)) {
            if (_log.shouldDebug()) {
                _log.debug("Tunnel Test failed -> Confirming " + _cfg +
                           " against a different partner before charging");
            }
            return true;
        }
        // Could not re-test: fall back to charging, exactly as before.
        _confirmPending = false;
        _excludedPartner = null;
        return false;
    }

    /**
     * <p>The partner the current round was actually routed through.
     *
     * @return the reply tunnel for an inbound test, the outbound for an
     *         outbound test; null when none was selected
     * @since 0.9.71+
     */
    private TunnelInfo currentPartner() {
        return _cfg.isInbound() ? _outTunnel : _replyTunnel;
    }

    /**
     * <p>Whether a candidate partner is usable for this round, i.e. present and
     * not the one a confirming round is meant to avoid.  A confirming round
     * that reused the failed partner would prove nothing, so it must prefer a
     * different one. If none exists the round still proceeds with it, which
     * simply leaves the tunnel to be charged as it was before.
     *
     * @param t candidate partner, may be null
     * @return true when the candidate may be used
     * @since 0.9.71+
     */
    private boolean usablePartner(TunnelInfo t) {
        return usablePartner(t, _excludedPartner);
    }

    /**
     * <p>Whether a candidate partner may carry the confirming round.  Identity
     * based, not status based: the point of the confirming round is that the
     * reply came back through a *different* tunnel, and reusing the one that
     * just failed would prove nothing.  A null candidate is never usable, and
     * with nothing excluded every live candidate is.
     *
     * @param candidate the partner the round would use, may be null
     * @param excluded the partner that must not be reused, may be null
     * @return true when the candidate may be used
     * @since 0.9.71+
     */
    static boolean usablePartner(TunnelInfo candidate, TunnelInfo excluded) {
        return candidate != null && candidate != excluded;
    }

    /**
     * <p>The routers that can hand an outbound round's reply back to us without
     * needing a session they may not already hold.
     * <p>The reply is injected into one of our inbound tunnels by the far end of
     * the tunnel under test, at that tunnel's gateway. If that gateway is the far
     * end itself, or the hop that delivered the request to it a moment ago, the
     * session is already there and the reply has one less hop to be lost on.
     * Anything else is a router the far end may not be peered with at all, which
     * is where outbound rounds die: measured live on 2026-12-23, outbound rounds
     * answered 354 times against 292 failures while inbound rounds, whose reply
     * our own gateway delivers, answered 1,141 against 59.
     *
     * @param underTest the outbound tunnel being tested, may be null
     * @return at most two peer hashes, never null, empty when the tunnel is too
     *         short to name a far end
     * @since 0.9.72+
     */
    static Set<Hash> adjacentHopPeers(TunnelInfo underTest) {
        if (underTest == null) {return Collections.emptySet();}
        int len = underTest.getLength();
        // Hop 0 is our own gateway, which never delivers a third party's reply.
        if (len < 2) {return Collections.emptySet();}
        Set<Hash> peers = new HashSet<Hash>(2);
        Hash far = underTest.getPeer(len - 1);
        Hash prev = underTest.getPeer(len - 2);
        if (far != null) {peers.add(far);}
        if (prev != null) {peers.add(prev);}
        return peers;
    }

    /**
     * <p>Credit a completed test round's bytes to the tunnel that carried it, for
     * the per-peer throughput profile only.
     * <p>{@code realTraffic} is false and must stay false.  A test round is
     * the tunnel under test carrying its own probe, so crediting it as real
     * traffic would stamp {@link TunnelCreatorConfig#getLastTransferred} —
     * and for an outbound test the outgoing tunnel <em>is</em> the tunnel
     * under test.  A tunnel that had never carried a single production byte
     * would then look recently proven and could grant itself the data-verified
     * test trust, which is decided on exactly that clock.  The exemption
     * budget is unaffected, since only
     * {@link TunnelCreatorConfig#recordRealTraffic} refills it.
     * <p>Static and taking the tunnel as an argument, so the call site itself
     * is testable: asserting on {@code TunnelCreatorConfig} directly would
     * pass even if this passed the wrong flag.
     *
     * @param outTunnel the tunnel the round was sent through, may be null
     * @since 0.9.71+
     */
    static void recordTestRoundBytes(TunnelInfo outTunnel) {
        // Typed as TunnelInfo, so this needs the instanceof guard the
        // testJobSuccessful() calls already use.  The two-argument form lives
        // on TunnelCreatorConfig rather than the interface: it has one caller
        // and one implementor, and adding a method to a public interface for
        // that would break any out-of-tree implementor.
        if (outTunnel instanceof TunnelCreatorConfig) {
            ((TunnelCreatorConfig) outTunnel).incrementVerifiedBytesTransferred(
                    TEST_ROUND_BYTES, false);
        }
    }

    /**
     * <p>Whether a tunnel's last real traffic is recent enough to trust over a
     * test failure.  Static and clock-injected so the staleness bound is
     * testable without a running router, and so the direction of the
     * comparison is pinned: a tunnel that never carried production traffic
     * reports {@code lastTransfer == 0}, which is maximally stale and must
     * therefore never qualify.
     *
     * @param lastTransferMs when the tunnel last carried production traffic,
     *                       0 if never
     * @param nowMs current time in ms
     * @return true when the traffic is recent enough to shield a test failure
     * @since 0.9.71+
     */
    static boolean isRecentDataTransfer(long lastTransferMs, long nowMs) {
        if (lastTransferMs <= 0) {return false;}
        long staleMs = nowMs - lastTransferMs;
        // A timestamp in the future means a clock stepped backwards; treat it
        // as stale rather than trusting an age we cannot compute.
        return staleMs >= 0 && staleMs < RECENT_TRAFFIC_MS;
    }

    /**
     * <p>The clock that proves the direction under test works: the newer of the
     * tunnel's own last real traffic and the newest real traffic carried by the
     * opposite direction of the same destination.
     * <p>The pair is the unit that a streaming transfer proves.  An outbound
     * tunnel's own stamp moves only when a guaranteed message is ACKed, so
     * during a bulk download it stays months-old in effect while the inbound
     * half of the same destination delivers megabytes every second — which is
     * how a live, working outbound tunnel was condemned three times in seven
     * minutes while it was mid-transfer.  Bytes arriving on one half cannot
     * exist unless the other half delivered what produced them, so the newer of
     * the two clocks is the honest proof of the pair.
     * <p>Static and taking both clocks as arguments so the pairing itself is
     * testable: a call site that passed only its own tunnel's stamp would look
     * correct and change nothing.
     *
     * @param ownTrafficMs when the tunnel under test last carried real traffic,
     *                     0 if never
     * @param pairTrafficMs when the opposite direction last carried real
     *                      traffic, 0 if never or if there is no opposite pool
     * @return the newer of the two stamps, 0 when neither has one
     * @since 0.9.72+
     */
    static long proofClockMs(long ownTrafficMs, long pairTrafficMs) {
        return Math.max(ownTrafficMs, pairTrafficMs);
    }

    /**
     * <p>Whether the proof shielding this round came from the opposite direction
     * rather than from the tunnel under test.  The log has to say so: the
     * tunnel's own byte counter reports a kilobyte or two while the pair moved
     * megabytes, and a reader comparing the two would otherwise conclude the
     * shield was granted on almost nothing.
     *
     * @param ownTrafficMs when the tunnel under test last carried real traffic
     * @param pairTrafficMs when the opposite direction last carried real traffic
     * @return true when the pair's clock is the newer of the two
     * @since 0.9.72+
     */
    static boolean proofFromPair(long ownTrafficMs, long pairTrafficMs) {
        return pairTrafficMs > ownTrafficMs;
    }

    /**
     * <p>The segment naming which leg the data-trust proof came from, empty when the
     * tunnel under test supplied it itself. It is a segment and not a row of its own -
     * the source of the proof is a separate fact from its age, but the caller hands it
     * to the packer, which decides which line it lands on.
     *
     * @param fromPair true when the newer clock belongs to the opposite direction
     * @return the segment, empty when there is nothing to name, never null
     * @since 0.9.72+
     */
    static String proofSourceSegment(boolean fromPair) {
        return fromPair ? "Proof: Paired leg" : "";
    }

    /**
     * <p>Newest real traffic carried by the opposite-direction client pool of the
     * destination under test, or 0 when there is no such pool to ask.
     * <p>Exploratory rounds have no destination and therefore no pair, and a
     * client destination whose opposite pool was never created has none
     * either — both answer 0, which
     * {@link #proofClockMs(long, long)} ignores.
     *
     * @return the wall-clock ms of the paired pool's newest real traffic, or 0
     * @since 0.9.72+
     */
    private long pairRealTrafficMs() {
        if (_pool == null || !_pool.isAlive()) {return 0;}
        TunnelPoolManager mgr = poolManager();
        if (mgr == null) {return 0;}
        Hash dest = _pool.getSettings().getDestination();
        if (dest == null) {return 0;}
        TunnelPool pair = _pool.getSettings().isInbound()
                          ? mgr.getOutboundPool(dest)
                          : mgr.getInboundPool(dest);
        return pair == null ? 0 : pair.getNewestRealTraffic();
    }

    /**
     * <p>Start a per-context reset of the batch-dispatch subsystem: a router
     * restart, as called from {@code TunnelPoolManager.restart()} before the
     * pools are torn down.  Offers and dispatch are refused while the state is
     * quiesced, every live instance is cancelled (its pending message, its
     * round, and its slots), and the first-test buffer, its key set, the pump
     * flag, and the gauges are cleared — a buffered candidate or an inflated
     * gauge would otherwise outlive the tunnels it describes.
     * <p>Must be paired with {@link #endBatchReset(RouterContext)}; until then
     * the context accepts no new test work.
     *
     * @param ctx the router context
     * @since 0.9.71+
     */
    static void beginBatchReset(RouterContext ctx) {
        BatchState state = batchState(ctx);
        // Quiesce first, so a claim taken while cancelling survives neither
        // this loop nor the gauge normalization below.
        state.quiesced = true;

        // Cancel every reachable instance.  The copy keeps the iteration safe
        // as each cancel unregisters itself from runningTests.
        for (TestJob job : new ArrayList<TestJob>(state.runningTests.values())) {
            job.cancelForReset();
        }

        // Empty the buffer: its candidates reference tunnels and pools the
        // restart is about to replace.
        synchronized (state.bufferLock) {
            state.firstTestBuffer.clear();
            state.bufferedKeys.clear();
        }
        state.pumpQueued.set(false);

        // Normalize the gauges.  The cancel loop already released what those
        // instances held; anything left belongs to an instance that never
        // registered a tunnel key and would otherwise hold its slot across
        // the whole restart.  Releases saturate at zero, so an instance that
        // completes after the reset cannot drive a gauge negative.
        state.runningTests.clear();
        state.totalTestJobs.set(0);
        state.poolTestCounts.clear();
        // New generation before the gauges are zeroed: a round armed before the
        // reset releases under the old one, so its late completion is dropped
        // rather than charged to a round that is still on the wire.
        state.batchGeneration.incrementAndGet();
        state.armedRounds.clear();
        state.inFlight.set(0);
        state.poolInFlight.clear();
        state.inFlightDrift.set(0);
        state.poolInFlightDrift.set(0);
    }

    /**
     * <p>Finish a reset started by {@link #beginBatchReset(RouterContext)}:
     * resume offers and pump dispatch.  The buffer was emptied by the reset,
     * so there is nothing queued to revive — the first new offer restarts the
     * pump.
     *
     * @param ctx the router context
     * @since 0.9.71+
     */
    static void endBatchReset(RouterContext ctx) {
        batchState(ctx).quiesced = false;
    }

    /**
     * <p>The job queue is going away.  Its shutdown clears queued jobs without
     * running {@link #dropped} or their timeout callbacks, so anything the
     * queue held would otherwise leak its slots, keep its pending selector,
     * and leave the pump flag set forever.  Reset the context's batch state
     * so those leaks cannot outlive the queue; there is no matching
     * {@code endBatchReset} because a dead queue never accepts work again
     * (offers are additionally refused by the {@code isAlive()} check).
     *
     * @param ctx the router context
     * @since 0.9.71+
     */
    public static void onJobQueueShutdown(RouterContext ctx) {
        beginBatchReset(ctx);
    }

    /**
     * <p>Generate a unique key for a tunnel to track running tests.
     * The key is the tunnel's gateway (hop 0) ID.
     * @param cfg the tunnel configuration
     * @return unique key for the tunnel, or null if unavailable
     */
    private static Long getTunnelKey(PooledTunnelCreatorConfig cfg) {
        if (cfg == null) return null;
        TunnelId id = gatewayTunnelId(cfg);
        return id == null ? null : Long.valueOf(id.getTunnelId());
    }

    /**
     * <p>Whether a test round currently holds this tunnel.
     * <p>This is the round's own bookkeeping, not a second copy of it: the claim
     * is the same key the scheduler refuses to double-book, so a round counts as
     * outstanding from the moment it claims the tunnel until it cleans up,
     * whether or not it has dispatched its test message yet. Callers that must
     * not act on a tunnel while a verdict is on its way ask here instead of
     * reading {@link TunnelTestStatus#TESTING}, which a round that deferred for
     * want of a partner leaves behind without ever sending anything.
     *
     * @param ctx the router context
     * @param cfg the tunnel to ask about, may be null
     * @return true if a round holds this tunnel now
     * @since 0.9.72+
     */
    static boolean hasRoundOutstanding(RouterContext ctx, PooledTunnelCreatorConfig cfg) {
        if (ctx == null || cfg == null) {return false;}
        Long key = getTunnelKey(cfg);
        return key != null && batchState(ctx).runningTests.containsKey(key);
    }

    /**
     * <p>Generate a stable, collision-free identifier for a tunnel pool, used as
     * the key for the per-pool instance and in-flight gauges.  Distinct pools
     * must never share a key or their budgets merge: client pools are keyed by
     * the full destination hash plus direction (nicknames may be shared and an
     * eight-character base32 prefix is not unique), while exploratory pools
     * have exactly one inbound and one outbound instance per context.
     *
     * @param pool the tunnel pool
     * @return a stable identifier for the pool, never null
     * @since 0.9.71+
     */
    static String getPoolId(TunnelPool pool) {
        if (pool == null) return "unknown";
        String direction = pool.getSettings().isInbound() ? "inbound" : "outbound";
        if (pool.getSettings().isExploratory()) {
            return "exploratory-" + direction;
        }
        Hash destination = pool.getSettings().getDestination();
        if (destination == null) {
            return "client-nodest-" + direction;
        }
        return "client-" + destination.toBase64() + "-" + direction;
    }

            /** <p>Flag to indicate if this job is valid and should be queued. */
    private boolean _valid = true;

    /**
     * <p>The instance slots this job owns: the total counter, the per-pool claim
     * (with the pool id captured when it was taken), and the running-test
     * registration.  Every release goes through here so a claim is dropped at
     * most once and only by the instance that took it, even when the pool id
     * would differ today because pool settings changed mid-flight.
     */
    private volatile InstanceClaims _claims;

    /**
     * <p>The round currently in flight on this instance, or the most recently
     * completed one.  Reply and timeout callbacks capture the token they were
     * created with and only complete it while it is still the active round, so
     * a delayed callback from an earlier retest can never complete, release,
     * or clear state belonging to a newer round.
     */
    private final AtomicReference<RoundToken> _round = new AtomicReference<>();

    /**
     * <p>The last pending message registered for this instance's round, kept so a
     * reset or drop can unregister it even when the round was registered but
     * never armed (permit refusal).  Re-registering overwrites it. The
     * registry's unregister is idempotent, so a stale reference is harmless.
     */
    private volatile OutNetMessage _pendingMessage;

            /** <p>Monotonic generation for round tokens; diagnostics only. */
    private final AtomicLong _roundGen = new AtomicLong();

    /**
     * <p>Set when a restart, shutdown, or queue death cancelled this instance
     * while it was still queued.  A cancelled instance must not start a round
     * or requeue itself when the job queue eventually runs it.
     */
    private volatile boolean _terminated;

    /**
     * <p>Current number of queued + active test jobs across all router contexts,
     * for capacity planning by {@code BuildExecutor}.
     *
     * @return the current test job count
     * @since 0.9.69+
     */
    public static int getCurrentTestJobCount() {
        int total = 0;
        for (BatchState state : BATCH_STATES.values()) {
            total += state.totalTestJobs.get();
        }
        return total;
    }

    /**
     * <p>Maximum number of queued test jobs allowed before deferring.
     * @return the max test jobs
     * @since 0.9.69+
     */
    public static int getMaxTestJobs() {
        return maxQueuedTests;
    }

            /**
             * <p>This job's per-context runtime state.
             *
             * @return the BatchState shared by all TestJobs of this context
             */
    private BatchState state() {
        return batchState(getContext());
    }

    /**
     * <p>Static method to check if a TestJob should be created and scheduled.
     * This prevents creating invalid job objects that would have timing issues.
     * Note: the standard first-test entry points (build complete, stranded
     * sweep, last chance) now route through {@link #offerFirstTest}, which
     * applies the in-flight gates at drain time; this gate remains for
     * direct scheduling.
     * <p>Advisory only: it decides whether an instance is worth creating but
     * claims nothing, so a rejection needs no rollback.  The atomic slot
     * claim happens once, in {@link #claimBatchSlot}, when the instance is
     * actually constructed — a read-only check can only be stale, never leak.
     *
     * @param ctx the router context
     * @param cfg the tunnel config
     * @return true if the job should be created and scheduled, false otherwise
     */
    public static boolean shouldSchedule(RouterContext ctx, PooledTunnelCreatorConfig cfg) {
        // Never schedule while a restart is draining the batch subsystem or
        // the job queue is dead: the job would sit unrunnable while holding
        // its instance slots, or be silently discarded by addJob().
        BatchState state = batchState(ctx);
        if (state.quiesced || !ctx.jobQueue().isAlive()) {
            return false;
        }

        // Skip testing if tunnel doesn't have valid IDs yet (not fully built).
        // Outbound tunnels only have a send tunnel ID at hop 0 (the gateway);
        // inbound tunnels only have a receive tunnel ID at hop 0.
        if (!hasValidTunnelIds(cfg)) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldDebug()) {
                log.debug("Skipping test - tunnel not ready: " + cfg);
            }
            return false;
        }

        // Skip tunnel testing for ping tunnels - they're short-lived and don't need testing
        TunnelPool pool = cfg.getTunnelPool();
        if (isPingTunnel(cfg)) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldDebug()) {
                log.debug("Skipping test scheduling for ping tunnel: " +
                          pool.getSettings().getDestinationNickname());
            }
            return false;
        }

        // Skip testing if tunnel is scheduled for early expiry (already pruned)
        long now = ctx.clock().now();
        if (isEarlyExpiry(cfg, now)) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldDebug()) {
                log.debug("Skipping test - tunnel scheduled for early expiry: " + cfg);
            }
            return false;
        }

        // First-ever test — schedule immediately for critical pools, but
        // respect the adaptive queue cap for non-critical ones.  Without a
        // cap here, newly built untested tunnels keep adding test jobs past
        // the limit, which prevents retests from running and causes tunnels
        // to stay UNTESTED indefinitely (a death spiral: UNTESTED tunnels
        // inflate the addTunnel() total, block new GOOD builds, and the pool
        // can never recover enough active tunnels to become non-critical).
        // Never-measured tunnels take this path regardless of status, so a
        // traffic-promoted GOOD tunnel is queued as a first test instead of
        // waiting behind retests of tunnels that already have a reading.
        boolean isFirstTest = cfg.getTestStatus() == TunnelTestStatus.UNTESTED ||
                              firstReadingPending(cfg);
        if (isFirstTest) {
            int current = state.totalTestJobs.get();
            // Critical pools (0 GOOD) always get through, non-critical ones
            // wait until queue headroom frees up.
            if (current >= maxQueuedTests && !isZeroActivePool(pool)) {
                return false;
            }
            if (pool != null && !pool.getSettings().isExploratory()) {
                int activeCount = pool.getActiveTunnelCount();
                if (activeCount > 0 && !hasPoolTestHeadroom(state, ctx, pool, activeCount)) {
                    return false;
                }
            }
            Long tunnelKey = getTunnelKey(cfg);
            if (tunnelKey != null && state.runningTests.containsKey(tunnelKey)) {
                return false;
            }
            if (state.runningTests.size() >= getMaxConcurrentTests(ctx)) {
                return false;
            }
            return canClaimInstance(state.totalTestJobs.get(), getHardLimit(ctx));
        }

        // Check if job queue is overloaded - skip scheduling if queue is backing up
        int readyCount = ctx.jobQueue().getReadyCount();
        long maxLag = ctx.jobQueue().getMaxLag();
        int activeRunners = ctx.jobQueue().getActiveRunnerCount();
        int numPools;
        if (pool != null) {
            List<TunnelPool> poolList = new ArrayList<>();
            ctx.tunnelManager().listPools(poolList);
            numPools = poolList.size();
        } else {
            numPools = 0;
        }
        int maxTestJobs = computeMaxTestJobs(maxQueuedTests, activeRunners, numPools);
        int currentTestJobs = state.totalTestJobs.get();
        boolean isCritical = false;
        if (pool != null && !pool.getSettings().isExploratory()) {
            int activeCount = pool.getActiveTunnelCount();
            int target = pool.getSettings().getTotalQuantity();
            isCritical = isPoolCritical(activeCount, target);
            // Deficit pools (below target but not yet critical) also run
            // expedited — the pool is under-filled exactly when its UNTESTED
            // backlog is holding publication back, so its tests go first
            // (higher lag tolerance, larger job allowance).  Queue-cap and
            // budget bypass stay reserved for critical pools only.
            if ((isCritical || isPoolDeficit(activeCount, target)) && !cfg.needsExpeditedTest()) {
                cfg.requestExpeditedTest();
            }
        }
        if (!cfg.needsExpeditedTest() && isZeroActivePool(pool)) {
            cfg.requestExpeditedTest();
        }
        boolean isExpedited = cfg.needsExpeditedTest();
        long expeditedLagLimit = isExpedited ? MAX_LAG_FOR_SCHEDULE * 2 : MAX_LAG_FOR_SCHEDULE;
        int expeditedJobLimit = isExpedited ? maxTestJobs + maxTestJobs / 2 : maxTestJobs;
        if (isTestQueueOverloaded(isCritical, readyCount, activeRunners, maxLag, expeditedLagLimit,
                                  currentTestJobs, expeditedJobLimit)) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldInfo()) {
                if (maxLag > expeditedLagLimit) {
                    log.info("High max Job queue lag (" + maxLag + "ms) -> Not scheduling test for " + cfg);
                } else {
                    log.info("Too many test jobs scheduled or running -> Not scheduling test for " + cfg);
                }
            }
            return false;
        }

        int current = state.totalTestJobs.get();
        if (!isCritical && current >= maxQueuedTests) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldInfo()) {
                log.info("Limit (" + maxQueuedTests + ") reached -> Not scheduling test for " + cfg);
            }
            return false;
        }
        if (!canClaimInstance(current, getHardLimit(ctx))) {
            return false;
        }

        Long tunnelKey = getTunnelKey(cfg);
        if (tunnelKey != null && state.runningTests.containsKey(tunnelKey)) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldDebug()) {
                log.debug("Test already running for tunnel key " + tunnelKey + " -> Skipping duplicate test for " + cfg);
            }
            return false;
        }

        if (state.runningTests.size() >= getMaxConcurrentTests(ctx)) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldDebug()) {
                log.debug("Concurrent test limit (" + getMaxConcurrentTests(ctx) + ") reached -> Not scheduling test for " + cfg);
            }
            return false;
        }

        if (pool != null) {
            // Critical client pools (0 active tunnels) bypass the per-pool
            // budget.  UNTESTED tunnels must always get test priority to
            // prevent pool collapse — without tested tunnels, the LeaseSet
            // expires and the destination becomes unreachable.  Exploratory
            // pools use a fixed cap and never pay the O(tunnels) scan.
            boolean exploratory = pool.getSettings().isExploratory();
            int activeCount = exploratory ? 0 : pool.getActiveTunnelCount();
            if ((exploratory || activeCount > 0)
                    && !hasPoolTestHeadroom(state, ctx, pool, activeCount)) {
                Log log = ctx.logManager().getLog(TestJob.class);
                if (log.shouldDebug()) {
                    log.debug("Pool " + getPoolId(pool) + " at per-pool test budget -> Test deferred");
                }
                return false;
            }
        }

        return true;
    }

    /**
     * <p>Whether the per-pool instance budget still has room for one more test
     * in {@code pool}.  Read-only twin of {@link #claimPoolTestSlot}: the
     * caller may be stale by the time it claims, but it can never leak a
     * claim by rejecting.
     *
     * @param state the context's batch state, never null
     * @param ctx the router context (budget configuration)
     * @param pool the pool to check, never null
     * @param activeCount pool.getActiveTunnelCount() already read by the caller
     * @return true when one more test fits under the pool's budget
     * @since 0.9.71+
     */
    static boolean hasPoolTestHeadroom(BatchState state, RouterContext ctx,
                                       TunnelPool pool, int activeCount) {
        int budget = pool.getSettings().isExploratory()
                ? getMaxExploratoryPerPool(ctx)
                : getClientPoolTestBudget(ctx, pool, activeCount);
        AtomicInteger count = state.poolTestCounts.get(getPoolId(pool));
        return count == null || count.get() < budget;
    }

    /**
     * <p>Sole authority for allocating a test instance slot: a slot is available
     * while the current count is strictly below the hard limit.  The bound is
     * the read itself, not a separate pre-check, so a caller can never observe
     * "under the limit", act, and leave the count at limit + 1.
     *
     * @param current the current instance count
     * @param hardLimit the configured maximum instance count
     * @return true when one more instance fits
     * @since 0.9.71+
     */
    static boolean canClaimInstance(int current, int hardLimit) {
        return current < hardLimit;
    }

    /**
     * <p>Claim one per-pool test-instance slot for {@code poolId} in a router
     * context's runtime state.  The claim is done inside the map's compute()
     * so it can never land on a counter that a concurrent
     * {@link #releasePoolTestSlot} just removed (which would silently lose
     * the claim and weaken the pool budget).
     *
     * @param state the context's batch state, never null
     * @param poolId pool key, never null
     * @return the pool's claim count after this claim; exact when no other
     *         claim or release interleaves, otherwise a close reading used
     *         only for the soft budget check
     * @since 0.9.71+
     */
    static int claimPoolTestSlot(BatchState state, String poolId) {
        AtomicInteger count = state.poolTestCounts.compute(poolId, (k, c) -> {
            AtomicInteger a = c;
            if (a == null) a = new AtomicInteger();
            a.incrementAndGet();
            return a;
        });
        return count.get();
    }

    /**
     * <p>Release one per-pool test-instance slot claimed by
     * {@link #claimPoolTestSlot}, removing the counter at zero so the map
     * stays bounded by the number of pools.  Decrement and removal happen in
     * one computeIfPresent() step: a plain decrement-then-remove can unlink a
     * counter a concurrent claim just incremented, losing the claim.
     *
     * @param state the context's batch state, never null
     * @param poolId pool key, never null
     * @since 0.9.71+
     */
    static void releasePoolTestSlot(BatchState state, String poolId) {
        state.poolTestCounts.computeIfPresent(poolId, (k, c) -> c.decrementAndGet() > 0 ? c : null);
    }

    /**
     * <p>Whether the tunnel config has non-zero tunnel IDs at hop 0, i.e. the
     * tunnel is fully built and can carry a test message.  Outbound tunnels
     * only have a send tunnel ID at hop 0 (the gateway), inbound tunnels only
     * a receive tunnel ID.  Any failure reading the IDs (not yet built) is
     * treated as not ready; the caller logs the debug detail.
     *
     * @param cfg the tunnel config, never null
     * @return true if the applicable hop-0 ID is non-zero
     * @since 0.9.71+
     */
    static boolean hasValidTunnelIds(PooledTunnelCreatorConfig cfg) {
        return gatewayTunnelId(cfg) != null;
    }

    /**
     * <p>The tunnel's gateway (hop 0) ID — the same ID its pool indexes it by.
     * Only hop 0's relevant side is ever populated: an inbound tunnel has a
     * receive ID, an outbound tunnel a send ID, and reading the other side
     * yields null, so the read is direction-aware at this one place.
     *
     * @param cfg the tunnel config, never null
     * @return the hop-0 ID, or null when the tunnel was never built or its ID
     *         is zero
     * @since 0.9.72+
     */
    static TunnelId gatewayTunnelId(PooledTunnelCreatorConfig cfg) {
        try {
            TunnelId id = cfg.isInbound() ? cfg.getReceiveTunnelId(0) : cfg.getSendTunnelId(0);
            if (id == null || id.getTunnelId() == 0) {
                return null;
            }
            return id;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * <p>Whether the tunnel this test belongs to is still a member of its pool.
     * <p>Removal never reaches the test: {@code TunnelPool.removeTunnel()}
     * drops the tunnel from the pool's list and leaves the config — its
     * expiration and its hop-0 ID — untouched, and the retest chain only asks
     * the config whether the tunnel still has lifetime left. A tunnel rotated
     * out early therefore keeps re-arming a round every retest period until
     * its config expires, and each parked round holds a TestJob instance slot,
     * a running-test registration and a per-pool claim. Measured over 18
     * minutes on a live router: 49 tunnels appeared in the test log while the
     * instance gauge climbed monotonically from 94 to 477 at about 21 a
     * minute — one instance per tunnel built, none released — against a bound
     * of 512, which is how the batch pump came to report its pool budget as
     * spent. A removed tunnel needs no more tests.
     *
     * @param pool the pool that owns the tunnel, or null
     * @param cfg the tunnel config, never null
     * @return true if the tunnel is still in the pool
     * @since 0.9.72+
     */
    static boolean isTunnelInPool(TunnelPool pool, PooledTunnelCreatorConfig cfg) {
        if (pool == null) {
            return false;
        }
        TunnelId id = gatewayTunnelId(cfg);
        return id != null && pool.getTunnel(id) != null;
    }

    /**
     * <p>Whether the tunnel belongs to a ping pool, which is short-lived and
     * does not need testing.  Ping pools are named "I2Ping" or "Ping*[n]".
     *
     * @param cfg the tunnel config, never null
     * @return true if the pool nickname identifies a ping pool
     * @since 0.9.71+
     */
    static boolean isPingTunnel(PooledTunnelCreatorConfig cfg) {
        TunnelPool pool = cfg.getTunnelPool();
        if (pool == null) return false;
        String nickname = pool.getSettings().getDestinationNickname();
        return nickname != null && (nickname.equals("I2Ping") ||
               (nickname.startsWith("Ping") && nickname.contains("[")));
    }

    /**
     * <p>Whether the tunnel expires so soon it is not worth testing — it has
     * already been pruned for early expiry.
     * <p>A tunnel the pool explicitly admitted for a last-chance test is
     * exempt until that admission's deadline: the sweep keeps stale UNTESTED
     * tunnels with {@link TunnelPool#LAST_CHANCE_MIN_LIFE_MS} (60s) of life
     * precisely so they get one first test, while this gate would otherwise
     * drop anything inside the 120s early-expiry window the moment the test
     * reaches the front of the queue.
     *
     * @param cfg the tunnel config, never null
     * @param now current time in ms
     * @return true if the tunnel expires within the early-expiry window
     *         and no last-chance admission covers it
     * @since 0.9.71+
     */
    static boolean isEarlyExpiry(PooledTunnelCreatorConfig cfg, long now) {
        if (cfg.isLastChanceAdmitted(now)) {
            return false;
        }
        return cfg.getExpiration() < now + TunnelPool.DEFAULT_PRUNE_EARLY_EXPIRY;
    }

    /**
     * <p>Whether a client pool has zero active tunnels, i.e. it is collapsed
     * and its test jobs must bypass the queue cap and per-pool budget.
     * Exploratory pools are never critical — they have no LeaseSet to feed.
     *
     * @param pool the pool, may be null (then not critical)
     * @return true if a non-exploratory pool with no active tunnels
     * @since 0.9.71+
     */
    static boolean isZeroActivePool(TunnelPool pool) {
        return pool != null && !pool.getSettings().isExploratory() &&
               pool.getActiveTunnelCount() == 0;
    }

    /**
     * <p>Whether a pool is critically low on tunnels: no active tunnels at all,
     * or at most 2 active against a larger target.  Critical pools get test
     * priority so replacement tunnels are validated before the pool drains.
     * NOTE: {@link net.i2p.router.tunnel.pool.BuildExecutor#calculatePairedBuilds} carries an identical
     * inline predicate. Dedupe candidate if either side changes again.
     *
     * @param activeCount current active tunnel count
     * @param target configured total quantity
     * @return true if the pool is critical
     * @since 0.9.71+
     */
    static boolean isPoolCritical(int activeCount, int target) {
        return activeCount == 0 || (activeCount < target && activeCount <= 2);
    }

    /**
     * <p>Whether a pool is running below its target active-tunnel count.
     * Deficit pools get expedited test treatment (see the expedited
     * request in {@link #shouldSchedule}) so their UNTESTED backlog drains
     * before the pool drops further behind — but unlike
     * {@link #isPoolCritical(int, int)} they do not bypass queue caps or
     * per-pool budgets, which stay reserved for collapsed pools.
     *
     * @param activeCount current active tunnel count
     * @param target configured total quantity
     * @return true when the pool has fewer active tunnels than its target
     * @since 0.9.71+
     */
    static boolean isPoolDeficit(int activeCount, int target) {
        return activeCount < target;
    }

    /**
     * <p>Test-job capacity derived from the queue state: at least 12 jobs (or
     * 3 per pool), scaled up by active runners, but never above the hard
     * queued limit.
     *
     * @param maxQueuedTests hard cap from {@link #maxQueuedTests}
     * @param activeRunners current job-queue runner count
     * @param numPools number of tunnel pools
     * @return the capacity in test jobs
     * @since 0.9.71+
     */
    static int computeMaxTestJobs(int maxQueuedTests, int activeRunners, int numPools) {
        return Math.min(maxQueuedTests, Math.max(activeRunners, Math.max(numPools * 3, 12)));
    }

    /**
     * <p>Whether the job queue is too backed up to accept another test job.
     * Non-critical pools are deferred when the ready queue outruns the
     * runners, the max lag exceeds the (possibly expedited) limit, or the
     * current test job count meets the (possibly expedited) job limit.
     * Critical pools always get through.
     *
     * @param critical whether the pool is critical (bypasses the gate)
     * @param readyCount jobs waiting in the queue
     * @param activeRunners jobs being processed
     * @param maxLag measured queue lag in ms
     * @param expeditedLagLimit lag threshold (doubled for expedited)
     * @param currentTestJobs running test job count
     * @param expeditedJobLimit job threshold (1.5x for expedited)
     * @return true if scheduling should be deferred
     * @since 0.9.71+
     */
    static boolean isTestQueueOverloaded(boolean critical, int readyCount, int activeRunners,
                                         long maxLag, long expeditedLagLimit,
                                         int currentTestJobs, int expeditedJobLimit) {
        return !critical && (readyCount > activeRunners ||
                             maxLag > expeditedLagLimit ||
                             currentTestJobs >= expeditedJobLimit);
    }

    /**
     * <p>Batched first-test dispatch. First tests, i.e. fresh builds, stranded
     * sweeps and last-chance offers, flow through a bounded buffer drained by
     * a single PumpJob instead of one queue entry per tunnel. The pump claims
     * candidates under the in-flight gates and runs their TestJob directly,
     * so draining a large UNTESTED backlog costs one ready-queue slot per
     * batch - paced by queue health - instead of flooding the queue and
     * having the queued cap drop (and lose) the excess.
     * <p>
     * This is the maximum first-test candidates held in the batch buffer.
     * When full the oldest is evicted, which simply returns that tunnel to the
     * unbuffered state: recovery depends on the pool sweep re-offering it, so
     * the buffer is best-effort, not lossless. An eviction delays a test rather
     * than discarding it, but only for as long as the sweep runs again.
     * @since 0.9.71+
     */
    static final int MAX_BUFFERED_FIRST_TESTS = 128;

    /**
     * <p>Candidates claimed from the buffer per pump run.  Small batches keep
     * a burst from hitting the network at once while still retiring up to
     * this many tunnels per ready-queue slot.
     * @since 0.9.71+
     */
    static final int PUMP_BATCH_SIZE = 4;

    /**
     * <p>Candidates popped from the buffer per drain.
     * Larger than the dispatch batch so a candidate denied only for its own
     * pool can rotate to the tail while the scan continues to the candidates
     * behind it, instead of blocking the whole run at the head.
     * @since 0.9.71+
     */
    static final int DRAIN_SCAN_LIMIT = PUMP_BATCH_SIZE * 2;

    /**
     * <p>Stranded-UNTESTED candidates a pool sweep offers per pass — bounds one
     * ensure cycle's contribution to the buffer.
     * @since 0.9.71+
     */
    static final int MAX_STRANDED_OFFERS_PER_SWEEP = 32;

            /** <p>Pump requeue delay while the job queue is quiet. @since 0.9.71+. */
    static final long PUMP_DELAY_HEALTHY_MS = 250;

            /** <p>Pump requeue delay while the job queue is busy. @since 0.9.71+. */
    static final long PUMP_DELAY_BUSY_MS = 1000;

            /** <p>Pump requeue delay when the job queue is badly lagging. @since 0.9.71+. */
    static final long PUMP_DELAY_LAGGED_MS = 3000;

            /** <p>Job-queue lag above which the pump uses the busy delay (ms). @since 0.9.71+. */
    static final long PUMP_BUSY_LAG_MS = MAX_LAG_FOR_SCHEDULE;

            /** <p>Job-queue lag above which the pump uses the lagged delay (ms). @since 0.9.71+. */
    static final long PUMP_LAGGED_LAG_MS = 3000;

            /** <p>Minimum spacing between batch-denial INFO lines (ms). @since 0.9.71+. */
    static final long DENIAL_LOG_INTERVAL_MS = 3 * 60 * 1000L;

            /** <p>Minimum spacing between in-flight repair WARN lines (ms). @since 0.9.72+. */
    static final long DRIFT_LOG_INTERVAL_MS = 5 * 60 * 1000L;

    /**
     * <p>A first-test candidate waiting in the batch buffer.
     */
    static final class PendingTest {
        /** <p>The tunnel build config this candidate will test. */
        final PooledTunnelCreatorConfig cfg;
        /** <p>The pool that owns the tunnel, captured at offer time. */
        final TunnelPool pool;
        /**
         * <p>Tunnel key captured at offer time.  Held so the buffer can be
         * de-duplicated and evicted consistently even if the config's state
         * changes while it waits (or the key read fails later), which keeps
         * bufferedKeys an exact mirror of the buffer contents.
         */
        final Long key;
        /**
         * <p>Pool identity captured at offer time, so a buffered candidate can
         * be re-verified against its own pool at drain time without trusting
         * a possibly-null cfg.getTunnelPool() read.
         */
        final String poolId;

        /**
         * <p>Whether a gate denial has already been counted for this candidate.
         * The pump re-scans a buffered candidate on every pass — four times a
         * second while the queue is quiet — so counting each scan multiplies
         * the denial counters by the pump rate: 1,094 denials measured over 90
         * seconds stood for 82 candidates. Those counters feed the Tuner's
         * retest backoff, so the multiplication steers the router with a number
         * that is not demand. Written only by the pump thread, which is the one
         * drainer.
         */
        boolean denialCounted;

        /**
         * <p>Capture the config's key and pool identity now, so the buffer can be
         * de-duplicated and re-verified at drain time even if the config changes.
         *
         * @param cfg the tunnel build config to test
         * @param pool the pool that owns the tunnel
         */
        PendingTest(PooledTunnelCreatorConfig cfg, TunnelPool pool) {
            this.cfg = cfg;
            this.pool = pool;
            this.key = getTunnelKey(cfg);
            this.poolId = getPoolId(pool);
        }
    }

    /**
     * <p>Offer a tunnel's first test to the batched dispatch buffer instead of
     * creating a queue entry per tunnel.  All first-test producers (fresh
     * builds, stranded-UNTESTED sweeps, last-chance offers) funnel through
     * here: the buffer absorbs bursts, a single {@code PumpJob} drains it in
     * small batches paced by queue health, and the in-flight gates decide
     * what actually dispatches.  Candidates are validated at admission by
     * {@link #shouldRejectAtOffer}, so a stale, built-but-rejected, or no
     * longer owned config never evicts a valid one from the bounded buffer;
     * duplicate offers of the same tunnel key are dropped as well.  Gates are
     * re-evaluated at drain time, so a denial here is only a later retry.
     * Every call also (re)starts the pump when it is idle, so a pump lost to
     * queue overload is revived by the next offer (the sweeps re-offer at
     * least every minute).
     *
     * @param ctx the router context
     * @param cfg the tunnel config (first test only; retests keep the
     *            existing queue path so delayed retests never sit in the buffer)
     * @param pool the pool owning the tunnel; may be null (read from cfg)
     * @return true if the candidate was newly buffered
     * @since 0.9.71+
     */
    static boolean offerFirstTest(RouterContext ctx, PooledTunnelCreatorConfig cfg, TunnelPool pool) {
        if (ctx == null || cfg == null) return false;
        if (ctx.router().gracefulShutdownInProgress()) return false;
        BatchState state = batchState(ctx);
        // Refuse new work while a restart drains the subsystem or the queue
        // is gone: a buffered candidate would sit unreachable, holding a
        // buffer slot nobody will ever drain.
        if (state.quiesced || !ctx.jobQueue().isAlive()) return false;
        if (pool == null) pool = cfg.getTunnelPool();
        String reason = offerRejectionReason(ctx, cfg, pool);
        boolean rejected = reason != null;
        if (rejected) {
            // The pool already dropped or never took this build; name the gate so
            // a silently refused build is traceable without reading seven gates,
            // and count it so the split is a reading rather than a guess. The row
            // stays at debug: a duplicate offer for a round already in flight is
            // the common case and is not a finding.
            StatManager sm = ctx.statManager();
            sm.addRateData("tunnel.testOfferRejected", 1);
            String stat = offerStatName(reason);
            if (stat != null) {sm.addRateData(stat, 1);}
            Log log = ctx.logManager() != null ? ctx.logManager().getLog(TestJob.class) : null;
            if (log != null && log.shouldDebug()) {
                log.debug("Not buffering first test for " + cfg + " -> " + reason);
            }
        }
        PendingTest pending = new PendingTest(cfg, pool);
        Long key = pending.key;
        boolean newlyBuffered = false;
        if (!rejected && key != null && !state.runningTests.containsKey(key)) {
            List<PendingTest> evicted = Collections.emptyList();
            synchronized (state.bufferLock) {
                if (state.bufferedKeys.add(key)) {
                    evicted = offerBounded(state.firstTestBuffer, pending, MAX_BUFFERED_FIRST_TESTS);
                    for (PendingTest old : evicted) {
                        if (old.key != null) {
                            state.bufferedKeys.remove(old.key);
                        }
                    }
                    newlyBuffered = true;
                }
            }
            // Stats outside the lock: addRateData takes stat-manager locks the
            // buffer must never sit behind.
            for (int i = 0; i < evicted.size(); i++) {
                ctx.statManager().addRateData("tunnel.testBufferDropped", 1);
            }
            if (newlyBuffered) {
                ctx.statManager().addRateData("tunnel.testBufferOffered", 1);
            }
        }
        // Revive the pump on every offer, including deduped ones: a pump
        // dropped under queue overload must not wait for a future successful
        // offer to drain a buffer that is already non-empty.  The buffer
        // add above precedes this CAS so a pump cannot observe an empty
        // buffer and clear the flag after work has landed.
        if (state.pumpQueued.compareAndSet(false, true)) {
            // addJob() silently discards when the queue is dead, which would
            // leave the flag set forever; clear it so a revived queue (or a
            // later offer) can start a pump again.
            if (ctx.jobQueue().isAlive()) {
                ctx.jobQueue().addJob(new PumpJob(ctx));
            } else {
                state.pumpQueued.set(false);
            }
        }
        return newlyBuffered;
    }

    /**
     * <p>Drain up to {@code max} removable elements from the front of
     * {@code buf}.  An element is removed when {@code eligible} returns true
     * (dispatch it, or discard it as stale). The first element that is not
     * eligible stays at the head and ends the claim, so a temporarily denied
     * candidate pauses the batch behind it instead of being skipped and
     * retried out of order, while permanently-stale entries never wedge the
     * head (they test as eligible and are dropped by the caller).
     *
     * @param buf the buffer to claim from, modified in place
     * @param max maximum number of elements to claim
     * @param eligible removal predicate; false leaves the element in place
     * @param <T> the element type held in the buffer and returned in the claimed list
     * @return the claimed elements in buffer order; never null
     * @since 0.9.71+
     */
    static <T> List<T> claimBatch(Deque<T> buf, int max, Predicate<T> eligible) {
        List<T> claimed = new ArrayList<T>();
        while (claimed.size() < max && !buf.isEmpty()) {
            T head = buf.peekFirst();
            if (head == null || !eligible.test(head)) {
                break;
            }
            buf.pollFirst();
            claimed.add(head);
        }
        return claimed;
    }

    /**
     * <p>Pop up to {@code max} elements from the front of {@code buf} with no
     * eligibility gate.  Callers that must not evaluate anything (expensive
     * checks, lock-ordering rules) use this and triage the popped elements
     * themselves, re-buffering the ones that cannot proceed.
     *
     * @param buf the buffer to claim from, modified in place
     * @param max maximum number of elements to claim
     * @param <T> the element type held in the buffer and returned in the claimed list
     * @return the claimed elements in buffer order; never null
     * @since 0.9.71+
     */
    static <T> List<T> claimBatch(Deque<T> buf, int max) {
        List<T> claimed = new ArrayList<T>();
        while (claimed.size() < max && !buf.isEmpty()) {
            T head = buf.pollFirst();
            if (head == null) break;
            claimed.add(head);
        }
        return claimed;
    }

    /**
     * <p>Append {@code elem} to the buffer, evicting from the front while at or
     * above {@code bound} so the buffer can never grow without limit.
     *
     * @param buf the buffer to append to
     * @param elem the element to append
     * @param bound maximum buffer size after the append; non-positive means unbounded
     * @param <T> the element type of the buffer, the appended element and the evicted list
     * @return the evicted elements oldest first; empty when nothing was evicted
     * @since 0.9.71+
     */
    static <T> List<T> offerBounded(Deque<T> buf, T elem, int bound) {
        List<T> evicted = new ArrayList<T>(1);
        while (bound > 0 && buf.size() >= bound) {
            T old = buf.pollFirst();
            if (old == null) break;
            evicted.add(old);
        }
        buf.addLast(elem);
        return evicted;
    }

    /**
     * <p>Pump requeue delay for the current job-queue lag: brisk while quiet,
     * slower when busy, slowest when lagging, so draining a test backlog
     * never competes with router-critical jobs.
     *
     * @param maxLag current job-queue max lag (ms)
     * @return requeue delay in ms
     * @since 0.9.71+
     */
    static long pumpDelayMs(long maxLag) {
        if (maxLag > PUMP_LAGGED_LAG_MS) return PUMP_DELAY_LAGGED_MS;
        if (maxLag > PUMP_BUSY_LAG_MS) return PUMP_DELAY_BUSY_MS;
        return PUMP_DELAY_HEALTHY_MS;
    }

    /**
     * <p>Why a batch candidate cannot dispatch yet, or null when it can.
     * Side-effect free (claims happen in {@link #claimBatchSlot} after the
     * gate passes) and measured on in-flight pressure — tests actually on
     * the wire — so delayed retests holding queue slots no longer starve
     * first tests.
     *
     * @param inFlight dispatched tests awaiting completion (all pools)
     * @param maxConcurrent configured in-flight cap
     * @param poolInFlight dispatched tests for this pool
     * @param poolBudget per-pool in-flight budget, or -1 to skip the pool gate
     * @param total current TestJob instances (memory bound)
     * @param hardLimit instance memory bound
     * @return denial reason, or null when the candidate is admitted
     * @since 0.9.71+
     */
    static String batchDenialReason(int inFlight, int maxConcurrent,
                                    int poolInFlight, int poolBudget,
                                    int total, int hardLimit) {
        if (inFlight >= maxConcurrent) {
            return "in-flight cap (" + inFlight + "/" + maxConcurrent + ")";
        }
        if (poolBudget >= 0 && poolInFlight >= poolBudget) {
            return "pool budget (" + poolInFlight + "/" + poolBudget + ")";
        }
        if (total >= hardLimit) {
            return "hard limit (" + total + "/" + hardLimit + ")";
        }
        return null;
    }

    /**
     * <p>Per-pool in-flight budget for a pool in its current state, or -1 when
     * the pool gate is skipped.  -1 covers a null pool and a collapsed client
     * pool (zero active tunnels): their UNTESTED tunnels must drain or the
     * LeaseSet never republishes, mirroring the critical-pool bypass in
     * {@link #shouldSchedule}.  Exploratory pools use their fixed cap.
     *
     * @param ctx the router context
     * @param pool the owning pool, or null
     * @return the budget, or -1 to skip the pool gate
     * @since 0.9.71+
     */
    static int poolInFlightBudget(RouterContext ctx, TunnelPool pool) {
        if (pool == null) return -1;
        if (pool.getSettings().isExploratory()) return getMaxExploratoryPerPool(ctx);
        // One O(tunnels) scan feeds both the zero-active bypass and the
        // client budget itself.
        int activeCount = pool.getActiveTunnelCount();
        if (activeCount <= 0) return -1;
        return getClientPoolTestBudget(ctx, pool, activeCount);
    }

    /**
     * <p>Live gate evaluation for one buffered candidate: reads the in-flight
     * gauges and configured budgets from the context's runtime state, then
     * defers to the pure overload.
     * <p>
     * The client budget is read from a per-pass cache. Computing it scans the
     * pool's tunnel list under the pool's lock, and one pass re-checks several
     * candidates from the same pool; the budget cannot change during a pass
     * because nothing builds or expires tunnels on the pump thread. The gauges
     * themselves are read fresh for every candidate, since a dispatch earlier
     * in the same pass moves them.
     *
     * @param ctx the router context
     * @param cfg the tunnel config
     * @param pool the owning pool (may be null; read from cfg)
     * @param budgetCache per-pool budgets computed this pass, keyed by pool id
     * @return denial reason, or null when the candidate is admitted
     * @since 0.9.71+
     */
    static String batchDenialReason(RouterContext ctx, PooledTunnelCreatorConfig cfg, TunnelPool pool,
                                    Map<String, Integer> budgetCache) {
        if (cfg == null) return "no config";
        if (pool == null) pool = cfg.getTunnelPool();
        BatchState state = batchState(ctx);
        String poolId = pool != null ? getPoolId(pool) : null;
        Integer cached = poolId != null ? budgetCache.get(poolId) : null;
        int poolBudget = cached != null ? cached : poolInFlightBudget(ctx, pool);
        if (cached == null && poolId != null) {
            budgetCache.put(poolId, poolBudget);
        }
        int poolInFlight = 0;
        if (poolId != null) {
            AtomicInteger infl = state.poolInFlight.get(poolId);
            if (infl != null) poolInFlight = infl.get();
        }
        return batchDenialReason(state.inFlight.get(), getMaxConcurrentTests(ctx),
                                 poolInFlight, poolBudget,
                                 state.totalTestJobs.get(), getHardLimit(ctx));
    }

    /**
     * <p>Whether a buffered candidate should be discarded instead of tested:
     * its pool died, it was never fully built, it is a ping tunnel or was
     * pruned for early expiry, its test already started (registered while
     * buffered), or it is no longer UNTESTED (a prior dispatch tested or
     * traffic-proven it while it waited).
     *
     * @param ctx the router context (clock for the early-expiry check)
     * @param cfg the buffered tunnel config
     * @param pool the owning pool (may be null; read from cfg)
     * @return true when the candidate must be dropped rather than tested
     * @since 0.9.71+
     */
    static boolean shouldDropPending(RouterContext ctx, PooledTunnelCreatorConfig cfg, TunnelPool pool) {
        if (cfg == null) return true;
        if (pool == null) pool = cfg.getTunnelPool();
        if (pool == null || !pool.isAlive()) return true;
        if (!hasValidTunnelIds(cfg)) return true;
        if (isPingTunnel(cfg)) return true;
        if (isEarlyExpiry(cfg, ctx.clock().now())) return true;
        if (cfg.getTestStatus() != TunnelTestStatus.UNTESTED) return true;
        Long key = getTunnelKey(cfg);
        if (key == null || batchState(ctx).runningTests.containsKey(key)) return true;
        // Cheapest non-null check last: testing a tunnel whose pool no longer
        // lists it (trimmed, replaced, or rejected by addTunnel) spends a
        // dispatch the pool will immediately discard.  Aliased pools delegate
        // listTunnels() to their alias, so membership follows the tunnel's
        // real pool either way.
        return !isPoolMember(pool, cfg);
    }

    /**
     * <p>Whether a pool still owns a tunnel config, i.e. the config is one of
     * the pool's live tunnels.  Approximates the pool-ownership half of
     * {@link TunnelPool#addTunnel}, which drops a config it does not own;
     * rejected builds therefore never enter the buffer, and a config trimmed
     * while buffered is dropped before it can dispatch.
     *
     * @param pool the pool to check, never null
     * @param cfg the tunnel config to look for, never null
     * @return true when the pool currently lists the config
     * @since 0.9.71+
     */
    static boolean isPoolMember(TunnelPool pool, PooledTunnelCreatorConfig cfg) {
        if (pool == null || cfg == null) return false;
        List<TunnelInfo> tunnels = pool.listTunnels();
        return tunnels != null && tunnels.contains(cfg);
    }

    /**
     * <p>Whether an offer must be refused outright: no pool owns the tunnel, it
     * was never fully built, it is a ping tunnel, it is already expired
     * (only the drain-time early-expiry window is left to
     * {@link #shouldDropPending}, since last-chance offers arrive inside it
     * on purpose), its test already started, or it is no longer UNTESTED.
     * Keeps invalid candidates out of the buffer so the pump never pays a
     * rejected dispatch for them.
     *
     * @param ctx the router context (clock and running-test registry)
     * @param cfg the offered tunnel config
     * @param pool the owning pool (may be null; read from cfg)
     * @return true when the offer must be refused
     * @since 0.9.71+
     */
    static boolean shouldRejectAtOffer(RouterContext ctx, PooledTunnelCreatorConfig cfg, TunnelPool pool) {
        return offerRejectionReason(ctx, cfg, pool) != null;
    }

    /**
     * <p>Which admission gate refused a first-test offer, or null when the offer
     * is accepted.
     * <p>{@link #shouldRejectAtOffer} answers yes or no, and seven different gates
     * answer yes for seven different reasons. Read live on a router on
     * 2026-12-23 the refusal row was written 940 times in one window with no
     * reason on it, so the row could not say whether the pool had dropped the
     * build, whether the round was already running, or whether the tunnel had
     * simply been measured already - and those are three different problems, only
     * one of which is a failure at all.
     *
     * @param ctx the router context (clock and running-test registry)
     * @param cfg the offered tunnel config
     * @param pool the owning pool (may be null; read from cfg)
     * @return the reason, in the words the row and the counter key use, or null
     *         when the offer is accepted
     * @since 0.9.72+
     */
    static String offerRejectionReason(RouterContext ctx, PooledTunnelCreatorConfig cfg, TunnelPool pool) {
        if (cfg == null) return "no tunnel config";
        if (pool == null) pool = cfg.getTunnelPool();
        if (pool == null || !pool.isAlive()) return "no live pool owns it";
        if (!hasValidTunnelIds(cfg)) return "never fully built";
        if (isPingTunnel(cfg)) return "ping tunnel";
        if (cfg.getExpiration() <= ctx.clock().now()) return "already expired";
        // Accept anything that has never been measured: UNTESTED tunnels and
        // tunnels promoted to GOOD by traffic proof without a test.  Both
        // need a first reading before they count as tested.
        if (cfg.getTestStatus() != TunnelTestStatus.UNTESTED && !firstReadingPending(cfg)) return "already measured";
        Long key = getTunnelKey(cfg);
        if (key == null || batchState(ctx).runningTests.containsKey(key)) return "round already in flight";
        return isPoolMember(pool, cfg) ? null : "not a member of its pool";
    }

    /**
     * <p>Stat name for one first-test refusal, or null when the reason is not one
     * of the gates {@link #offerRejectionReason} writes.
     * <p>Keyed off the reason strings themselves, so a new gate with no counter
     * fails {@code TestJobOfferReasonStatTest} rather than sitting at zero.
     *
     * @param reason the reason from {@link #offerRejectionReason}, may be null
     * @return the stat name, or null when the reason is null or unknown
     * @since 0.9.72+
     */
    static String offerStatName(String reason) {
        if (reason == null) {return null;}
        if (reason.equals("no tunnel config")) return "tunnel.testOfferNoConfig";
        if (reason.equals("no live pool owns it")) return "tunnel.testOfferNoPool";
        if (reason.equals("never fully built")) return "tunnel.testOfferNoIds";
        if (reason.equals("ping tunnel")) return "tunnel.testOfferPing";
        if (reason.equals("already expired")) return "tunnel.testOfferExpired";
        if (reason.equals("already measured")) return "tunnel.testOfferMeasured";
        if (reason.equals("round already in flight")) return "tunnel.testOfferInFlight";
        if (reason.equals("not a member of its pool")) return "tunnel.testOfferNotMember";
        return null;
    }

    /**
     * <p>Register the per-gate first-test refusal counters.
     * <p>{@code tunnel.testOfferRejected} already counts every refusal; these say
     * which gate produced it, which is the difference between a pool that dropped
     * a build, a duplicate offer for a round already running, and a tunnel that
     * has been measured and needs no first test at all.
     *
     * @param stats manager to declare the stats against
     * @param periods rate periods to record them over
     * @since 0.9.72+
     */
    static void registerOfferReasonStats(StatManager stats, long[] periods) {
        stats.createRequiredRateStat("tunnel.testOfferRejected",
                "First tunnel tests refused at the buffer gate (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testOfferNoConfig",
                "Refused: no tunnel config offered (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testOfferNoPool",
                "Refused: no live pool owns the tunnel (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testOfferNoIds",
                "Refused: tunnel was never fully built (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testOfferPing",
                "Refused: ping tunnel, publishes no LeaseSet (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testOfferExpired",
                "Refused: tunnel had already expired (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testOfferMeasured",
                "Refused: tunnel already has a latency reading (count)", "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testOfferInFlight",
                "Refused: a first test for this tunnel is already running (count)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testOfferNotMember",
                "Refused: the pool no longer holds the tunnel (count)", "Tunnels", periods);
    }

    /**
     * <p>Whether a tunnel has never produced a latency reading, i.e. no test
     * has ever completed against it.  True for every UNTESTED tunnel, and
     * for tunnels promoted to GOOD by {@link TunnelPool}-side traffic proof
     * — those are untested in every way that matters: they have no
     * measurement, the console shows no latency, and no retest chain exists
     * for them.  Such tunnels are first-test candidates and must outrank
     * retests of already-measured tunnels.
     *
     * @param cfg the tunnel to inspect, may be null
     * @return true when no latency reading exists yet
     * @since 0.9.71+
     */
    static boolean firstReadingPending(TunnelInfo cfg) {
        return cfg != null && cfg.getLastLatency() < 0;
    }

    /**
     * <p>Decrement a gauge without letting it fall below zero.  {@link
     * #beginBatchReset(RouterContext)} normalizes the gauges while instances
     * are still alive, so an instance releasing after the reset must not drag
     * its counter negative. A negative instance count would admit more than
     * {@link #getHardLimit(RouterContext)} jobs.
     *
     * @param gauge the counter to decrement, never null
     * @since 0.9.71+
     */
    static void saturatingDecrement(AtomicInteger gauge) {
        for (;;) {
            int current = gauge.get();
            if (current <= 0) {
                if (gauge.compareAndSet(current, 0)) return;
            } else if (gauge.compareAndSet(current, current - 1)) {
                return;
            }
        }
    }

    /**
     * <p>The instance slots one TestJob owns: the total counter (memory bound),
     * the per-pool claim, and the running-test registration.  Built when the
     * slots are taken and handed to the instance, so every release goes
     * through one CAS-gated object instead of ad-hoc decrements — a path that
     * runs twice (drop racing completion) becomes a no-op, and the pool id is
     * captured once rather than recomputed from possibly-changed pool
     * settings at release time.
     *
     * @since 0.9.71+
     */
    static final class InstanceClaims {
                        /** <p>Pool identity captured when the claim was taken; null when there is no pool. */
        final String poolId;
                        /** <p>True until the total counter has been released. */
        final AtomicBoolean totalHeld = new AtomicBoolean(true);
                        /** <p>True while the per-pool claim is outstanding. */
        final AtomicBoolean poolHeld;
                        /** <p>True once the running-test registration succeeded. */
        final AtomicBoolean runningHeld = new AtomicBoolean(false);

        /**
         * <p>Claim a pool's slot, which is held only when the job actually has a pool.
         *
         * @param poolId pool identity captured when the claim was taken, or null
         */
        InstanceClaims(String poolId) {
            this.poolId = poolId;
            this.poolHeld = new AtomicBoolean(poolId != null);
        }

        /**
         * <p>Release the total counter once.
         *
         * @param state the context's batch state
         * @since 0.9.71+
         */
        void releaseTotal(BatchState state) {
            if (totalHeld.compareAndSet(true, false)) {
                saturatingDecrement(state.totalTestJobs);
            }
        }

        /**
         * <p>Release the per-pool claim once, under the id captured at claim time.
         *
         * @param state the context's batch state
         * @since 0.9.71+
         */
        void releasePool(BatchState state) {
            if (poolId != null && poolHeld.compareAndSet(true, false)) {
                releasePoolTestSlot(state, poolId);
            }
        }

        /**
         * <p>Release whatever this object still holds: the running-test
         * registration, the pool claim, and the total counter.  Used by the
         * constructor's invalidation paths, where no single one of the three
         * is known to have been taken.
         *
         * @param state the context's batch state
         * @param instance the registered instance, or null when registration never happened
         * @param tunnelKey the running-test key, or null when none exists
         * @since 0.9.71+
         */
        void releaseAll(BatchState state, TestJob instance, Long tunnelKey) {
            if (tunnelKey != null && runningHeld.compareAndSet(true, false)) {
                state.runningTests.remove(tunnelKey, instance);
            }
            releasePool(state);
            releaseTotal(state);
        }
    }

    /**
     * <p>Reserve the instance slots a batched TestJob needs: the total counter
     * (memory bound) and the per-pool claim.  The pool slot is claimed
     * whenever the instance has a pool — exactly the condition under which
     * the constructor's invalidation paths and {@link #cleanupTunnelTracking}
     * release it — so claims and releases can never drift apart as pool state
     * (active count, exploratory) changes between claim and release.
     * Called only after {@link #batchDenialReason(int, int, int, int, int, int)}
     * passed, so a lost CAS race is a rare skip the caller re-buffers.
     *
     * @param ctx the router context
     * @param cfg the tunnel config
     * @param pool the owning pool (may be null; read from cfg)
     * @return the acquired claims, or null when the memory bound is reached
     *         or a concurrent claim won the CAS race
     * @since 0.9.71+
     */
    static InstanceClaims claimBatchSlot(RouterContext ctx, PooledTunnelCreatorConfig cfg, TunnelPool pool) {
        if (pool == null) pool = cfg.getTunnelPool();
        BatchState state = batchState(ctx);
        int current = state.totalTestJobs.get();
        if (!canClaimInstance(current, getHardLimit(ctx))) {
            return null;
        }
        if (!state.totalTestJobs.compareAndSet(current, current + 1)) {
            return null;
        }
        String poolId = pool != null ? getPoolId(pool) : null;
        if (poolId != null) {
            claimPoolTestSlot(state, poolId);
        }
        return new InstanceClaims(poolId);
    }

    /**
     * <p>Insert {@code pending} at the buffer head, preserving their order, and
     * evict from the tail while the buffer is over its bound, returning what
     * was evicted so the caller can drop their keys.  One call does both so a
     * re-buffered batch can never push the buffer past its limit, and the
     * batch just returned to the head can never be the batch immediately
     * evicted from the tail (insert-then-trim is ordered; trim-then-insert is
     * not).
     *
     * @param buf the buffer to insert into, modified in place
     * @param pending candidates in original buffer order, head-most first
     * @param bound maximum buffer size after the insert; non-positive means unbounded
     * @param <T> the element type of the buffer, the pending batch and the evicted list
     * @return the candidates evicted from the tail; never null
     * @since 0.9.71+
     */
    static <T> List<T> rebufferBounded(Deque<T> buf, List<T> pending, int bound) {
        if (pending.isEmpty()) {
            return Collections.emptyList();
        }
        for (int i = pending.size() - 1; i >= 0; i--) {
            buf.addFirst(pending.get(i));
        }
        List<T> evicted = new ArrayList<T>();
        while (bound > 0 && buf.size() > bound) {
            T old = buf.pollLast();
            if (old == null) break;
            evicted.add(old);
        }
        return evicted;
    }

    /**
     * <p>Return candidates to the buffer head, preserving their order, after a
     * gate denial or a lost claim race so the next pump run retries them
     * instead of waiting for a sweep re-offer.  An entry whose tunnel key is
     * already buffered again (a concurrent re-offer while it was popped) is
     * dropped rather than duplicated, and any tail eviction it causes has its
     * keys removed so bufferedKeys stays an exact mirror of the buffer.
     *
     * @param state the context's batch state
     * @param ctx the router context (for the eviction stat)
     * @param pending candidates in original buffer order; empty is a no-op
     * @since 0.9.71+
     */
    static void rebufferAll(BatchState state, RouterContext ctx, List<PendingTest> pending) {
        if (pending.isEmpty()) {
            return;
        }
        List<PendingTest> evicted;
        // The dedupe runs under the same lock as every other bufferedKeys
        // mutation: an unsynchronized HashSet.add here would race the offer
        // and drain paths and could corrupt the set.
        synchronized (state.bufferLock) {
            List<PendingTest> toInsert = new ArrayList<PendingTest>(pending.size());
            for (PendingTest p : pending) {
                if (p == null) continue;
                if (p.key == null || state.bufferedKeys.add(p.key)) {
                    toInsert.add(p);
                }
            }
            if (toInsert.isEmpty()) {
                return;
            }
            evicted = rebufferBounded(state.firstTestBuffer, toInsert, MAX_BUFFERED_FIRST_TESTS);
            for (PendingTest old : evicted) {
                if (old != null && old.key != null) {
                    state.bufferedKeys.remove(old.key);
                }
            }
        }
        // Stats outside the lock: addRateData takes stat-manager locks the
        // buffer must never sit behind.  An evicted candidate returns to the
        // unbuffered state and the sweeps re-offer it.
        for (int i = 0; i < evicted.size(); i++) {
            ctx.statManager().addRateData("tunnel.testBufferDropped", 1);
        }
    }

    /**
     * <p>Put one candidate back at the buffer tail, used to rotate a candidate
     * that is denied only for its own pool behind the rest of the scan so the
     * drain is not blocked at the head by it.  Refused when the buffer is
     * full. The candidate simply returns to the unbuffered state and the
     * sweeps re-offer it, rather than evicting an older candidate to make
     * room for one that was just taken out.
     *
     * @param state the context's batch state
     * @param p the candidate to re-queue
     * @since 0.9.71+
     */
    static void rebufferOne(BatchState state, PendingTest p) {
        if (p == null) return;
        synchronized (state.bufferLock) {
            if (state.firstTestBuffer.size() >= MAX_BUFFERED_FIRST_TESTS) return;
            if (p.key == null || state.bufferedKeys.add(p.key)) {
                state.firstTestBuffer.addLast(p);
            }
        }
    }

    /**
     * <p>Whether a denial reason is scoped to one pool, and therefore can be
     * worked around by trying the candidates behind it, rather than being a
     * global gate that stops the whole scan.
     *
     * @param reason denial reason from {@link #batchDenialReason(int, int, int, int, int, int)}
     * @return true when only the candidate's own pool is over budget
     * @since 0.9.71+
     */
    static boolean isPoolScopedDenial(String reason) {
        return reason != null && reason.startsWith("pool budget");
    }

    /**
     * <p>Stat name for one batch-denial reason, or null when the reason is not
     * one of the gates this class knows.
     * <p>{@code tunnel.testBatchDenied} counts every denial the same way, and
     * the reason itself reaches the log only through a line rate-limited to
     * one per three minutes, so a live router showing tens of thousands of
     * denials could not say which cap produced them. Splitting the count by
     * gate makes the binding cap a reading instead of a guess. The names are
     * keyed off the reason prefixes {@link #batchDenialReason} writes, so a
     * new gate must be added here too — {@code TestJobDenialReasonStatTest}
     * fails if a reason the gate can emit has no counter.
     *
     * @param reason the reason from {@link #batchDenialReason}, may be null
     * @return the stat name, or null when the reason is null or unknown
     * @since 0.9.72+
     */
    static String denialStatName(String reason) {
        if (reason == null) {
            return null;
        }
        if (reason.startsWith("in-flight cap")) {
            return "tunnel.testBatchDeniedInFlight";
        }
        if (reason.startsWith("pool budget")) {
            return "tunnel.testBatchDeniedPoolBudget";
        }
        if (reason.startsWith("hard limit")) {
            return "tunnel.testBatchDeniedHardLimit";
        }
        return null;
    }

    /**
     * <p>Reorder one scan so the candidates that are about to expire go first:
     * last-chance admitted tests sorted by soonest expiration, then everything
     * else in its original buffer order.  Last-chance tunnels exist only
     * because they are within {@link TunnelPool#LAST_CHANCE_MIN_LIFE_MS} of
     * expiry, so letting an ordinary candidate ahead of one in the same scan
     * can burn the only test the dying tunnel will ever get.
     *
     * @param scan the popped candidates, in buffer order
     * @param now the current time
     * @return the prioritized order; never null, same elements
     * @since 0.9.71+
     */
static List<PendingTest> prioritizeBatch(List<PendingTest> scan, long now) {
          return prioritizeBatch(scan, now, null);
      }

      /**
       * <p>Reorder one scan: last-chance candidates first (soonest expiry), then
       * the rest by peer tier.
       *
       * @param scan the popped candidates, in buffer order
       * @param now the current time
       * @param ctx router context used to read peer tiers; may be null, in which
       *            case tier ordering is skipped and buffer order is preserved
       * @return the prioritized order; never null, same elements
       * @since 0.9.71+
       */
      static List<PendingTest> prioritizeBatch(List<PendingTest> scan, long now, RouterContext ctx) {
          List<PendingTest> out = new ArrayList<PendingTest>(scan.size());
          List<PendingTest> lastChance = new ArrayList<PendingTest>();
          List<PendingTest> ordinary = new ArrayList<PendingTest>();
          for (PendingTest p : scan) {
              if (p != null && p.cfg != null && p.cfg.isLastChanceAdmitted(now)) {
                  lastChance.add(p);
              } else if (p != null) {
                  ordinary.add(p);
              }
          }
          if (!lastChance.isEmpty()) {
              Collections.sort(lastChance, new Comparator<PendingTest>() {
                  @Override
                  public int compare(PendingTest a, PendingTest b) {
                      return Long.compare(a.cfg.getExpiration(), b.cfg.getExpiration());
                  }
              });
          }
          // Within the ordinary candidates, dispatch order follows peer tier:
          // fast first, then high-capacity, then everything else. A first test
          // is what promotes a peer into the fast tier, so dispatching by tier
          // is what keeps that tier populated - without it, a peer that has
          // just been promoted waits behind whatever was queued first and the
          // tier is decided by buffer order rather than by merit. Observed as
          // first-test denials running at ~71/min against a dispatch budget far
          // smaller than the backlog, so the order candidates are served in is
          // what decides which ones get tested at all.
          //
          // Stable within each tier: the comparator returns 0 for equals, so
          // FIFO still holds among candidates of equal merit and this ordering
          // alone cannot starve the untiered tail.
          if (ctx != null && ordinary.size() > 1) {
              final RouterContext rctx = ctx;
              Collections.sort(ordinary, new Comparator<PendingTest>() {
                  @Override
                  public int compare(PendingTest a, PendingTest b) {
                      return Integer.compare(tierRank(a, rctx),
                                             tierRank(b, rctx));
                  }
              });
          }
          out.addAll(lastChance);
          out.addAll(ordinary);
          return out;
      }

      /**
       * <p>Tier rank of a candidate's first hop, best first: {@code 0} fast,
       * {@code 1} high-capacity, {@code 2} untiered.
       * <p>Reads the tier live from the profile rather than from a snapshot, so
       * a promotion that lands while a candidate waits is reflected without the
       * buffer having to be rewritten.
       * <p>Only the first hop is consulted: it is the peer the test's probe
       * reaches first, so its quality decides whether the tunnel is worth
       * testing promptly. Deeper hops sit behind peers this router has not yet
       * spoken to on this build.
       * <p>Without a context, or for a candidate whose config has no readable
       * peer array, the candidate ranks untiered rather than being dropped from
       * the batch.
       *
       * @param p the pending test whose first hop determines the rank
       * @param ctx router context, may be null
       * @return the tier rank 0, 1 or 2; 2 when the tier cannot be read
       * @since 0.9.71+
       */
      static int tierRank(PendingTest p, RouterContext ctx) {
          if (p == null || p.cfg == null || ctx == null) {return 2;}
          try {
              if (p.cfg.getLength() < 1) {return 2;}
              Hash first = p.cfg.getPeer(0);
              if (first == null) {return 2;}
              ProfileOrganizer po = ctx.profileOrganizer();
              if (po.isFast(first)) {return 0;}
              if (po.isHighCapacity(first)) {return 1;}
              return 2;
          } catch (RuntimeException e) {
              // An unsized peer array throws here. Treat as untiered rather
              // than dropping the candidate from the batch.
              return 2;
          }
      }

    /**
     * <p>Rate-limited INFO line for a batch denial, so the reason a backlog is
     * not draining stays visible without flooding the log.
     *
     * @param state the context's batch state (denial-log timestamp)
     * @param ctx the router context
     * @param reason the denial reason from the gate
     * @since 0.9.71+
     */
    private static void logBatchDenial(BatchState state, RouterContext ctx, String reason) {
        long now = ctx.clock().now();
        long last = state.lastDenialLog.get();
        if (now - last >= DENIAL_LOG_INTERVAL_MS && state.lastDenialLog.compareAndSet(last, now)) {
            Log log = ctx.logManager().getLog(TestJob.class);
            if (log.shouldInfo()) {
                log.info("Batched first-test denied (" + reason + ") -> Candidates stay buffered");
            }
        }
    }

    /**
     * <p>Drain one batch from the first-test buffer and dispatch admitted
     * candidates directly (no per-tunnel queue entry).
     * <p>
     * The pop runs under the buffer lock with zero evaluation. Gate checks
     * call pool.getActiveTunnelCount(), which takes the pool's tunnel lock,
     * and taking pool locks under the buffer lock both stalls every offer
     * behind an O(tunnels) scan and invites lock-order inversion.  More than
     * one dispatch batch is popped so a candidate that must go to the back can
     * rotate past the ones behind it; stale candidates are discarded, a
     * pool-scoped denial rotates just that candidate to the tail, and a global
     * denial or lost claim race re-buffers the untested remainder in order
     * (FIFO preserved, nothing skipped) and ends the run.
     *
     * @param ctx the router context
     * @return tests dispatched this run
     * @since 0.9.71+
     */
    static int drainBuffer(RouterContext ctx) {
        BatchState state = batchState(ctx);
        if (state.quiesced) {
            return 0;
        }
        // Check the gate counters against the rounds that hold permits before
        // anything is decided on them, then sample them for the stats.
        String repair = reconcileInFlight(state);
        if (repair != null) {
            ctx.statManager().addRateData("tunnel.testInFlightRepaired", 1);
            logInFlightRepair(state, ctx, repair);
        }
        // One sample per pass, so a denial counter is attributable to the cap
        // that produced it instead of standing alone.
        recordGateGauges(state, ctx.statManager(), ctx.jobQueue().getParkedTestJobCount());
        List<PendingTest> scan;
        synchronized (state.bufferLock) {
            scan = claimBatch(state.firstTestBuffer, DRAIN_SCAN_LIMIT);
            for (PendingTest p : scan) {
                if (p.key != null) {
                    state.bufferedKeys.remove(p.key);
                }
            }
        }
        long now = ctx.clock().now();
        List<PendingTest> batch = prioritizeBatch(scan, now, ctx);
        int dispatched = 0;
        // One budget computation per pool per pass, shared by every candidate
        // from that pool. See batchDenialReason().
        Map<String, Integer> budgets = new HashMap<String, Integer>(4);
        for (int i = 0; i < batch.size(); i++) {
            PendingTest p = batch.get(i);
            if (shouldDropPending(ctx, p.cfg, p.pool)
                    || !p.poolId.equals(getPoolId(p.pool))) {
                ctx.statManager().addRateData("tunnel.testBufferRejected", 1);
                continue;
            }
            String reason = batchDenialReason(ctx, p.cfg, p.pool, budgets);
            if (reason != null) {
                // One count per candidate per buffering episode, not per scan:
                // the pump re-checks the same candidate every pass, and these
                // counters drive the Tuner's retest backoff.
                if (!p.denialCounted) {
                    p.denialCounted = true;
                    ctx.statManager().addRateData("tunnel.testBatchDenied", 1);
                    String denialStat = denialStatName(reason);
                    if (denialStat != null) {
                        ctx.statManager().addRateData(denialStat, 1);
                    }
                }
                logBatchDenial(state, ctx, reason);
                if (isPoolScopedDenial(reason)) {
                    // Only this pool is full: let the rest of the scan past it
                    // instead of wedging the head of the buffer.
                    rebufferOne(state, p);
                    continue;
                }
                rebufferAll(state, ctx, batch.subList(i, batch.size()));
                break;
            }
            if (dispatched >= PUMP_BATCH_SIZE) {
                rebufferAll(state, ctx, batch.subList(i, batch.size()));
                break;
            }
            InstanceClaims claims = claimBatchSlot(ctx, p.cfg, p.pool);
            if (claims == null) {
                rebufferAll(state, ctx, batch.subList(i, batch.size()));
                break;
            }
            TestJob job = new TestJob(ctx, p.cfg, p.pool, claims);
            if (!job.isValid()) {
                // The constructor released the claims on its invalid paths.
                ctx.statManager().addRateData("tunnel.testBufferRejected", 1);
                continue;
            }
            dispatched++;
            ctx.statManager().addRateData("tunnel.testBatchDispatched", 1);
            try {
                job.runJob();
            } catch (Throwable t) {
                // Release the instance's claims so a thrown test cannot leak
                // the counters that gate further dispatch.
                job.dropped();
                Log log = ctx.logManager().getLog(TestJob.class);
                if (log.shouldError()) {
                    log.error("Batched test dispatch failed for " + p.cfg, t);
                }
            }
        }
        return dispatched;
    }

    /**
     * <p>Identity of one dispatched test round: the generation it belongs to, the
     * pool it counts against, the deadline it expires at, and the release
     * switches for the permits it reserved.  Reply, timeout, and dispatch
     * failure all hold the token they were built for, so a delayed callback
     * from an earlier round can never complete, release, or clear state that
     * now belongs to a later one. The old flags on the instance had no way to
     * tell which round they referred to.
     *
     * @since 0.9.71+
     */
    static final class RoundToken {
                        /** <p>Monotonic generation, for logs and token identity. */
        final long generation;
                        /** <p>Pool the in-flight permits were taken from; null when the job has no pool. */
        final String poolId;
                        /** <p>When the round stops being eligible for a reply. */
        final long expiration;
                        /** <p>True once one path has claimed this round; later claims are no-ops. */
        final AtomicBoolean completed = new AtomicBoolean(false);
                        /** <p>True while this round holds the global and per-pool in-flight permits. */
        final AtomicBoolean permitsHeld = new AtomicBoolean(false);
                        /** <p>Registry key for the permits this round holds; 0 until it takes them. */
        volatile long permitId;
                        /** <p>Batch generation the permits were taken from, see BatchState.batchGeneration. */
        volatile long batchGeneration;

        /**
         * <p>Name this round, so a callback can be matched against the round it
         * was built for rather than against whatever the instance considers live.
         *
         * @param generation monotonic round generation
         * @param poolId pool identity captured at creation, or null
         * @param expiration reply deadline in ms
         */
        RoundToken(long generation, String poolId, long expiration) {
            this.generation = generation;
            this.poolId = poolId;
            this.expiration = expiration;
        }
    }

    /**
     * <p>First path to claim a round wins: the round must still be the active one
     * and must not have been claimed before.  Pure so the reply-vs-timeout race
     * is testable without a live job. The reply job and the timeout job can
     * both reach it, and exactly one may proceed to completion.
     *
     * @param active the round the instance currently considers live, or null
     * @param token the round the caller is completing
     * @return true when the caller owns the completion
     * @since 0.9.71+
     */
    static boolean claimRoundCompletion(RoundToken active, RoundToken token) {
        return token != null && active == token && token.completed.compareAndSet(false, true);
    }

    /**
     * <p>Claim the round for this completion attempt.
     *
     * @param token the round the callback was built for
     * @return true when the caller owns the completion
     * @since 0.9.71+
     */
    boolean claimRound(RoundToken token) {
        return claimRoundCompletion(_round.get(), token);
    }

    /**
     * <p>Why a round was refused its in-flight permits.  The two gates bind for
     * very different reasons and need different tuning: {@link #GLOBAL_CAP}
     * means the router as a whole is saturated, while {@link #POOL_BUDGET}
     * means one pool is oversubscribed relative to its own coverage budget.
     * Reporting only "refused" (as this code once did) made the two
     * indistinguishable in the log, so the wrong knob would be tuned.
     * @since 0.9.71+
     */
    enum InFlightRefusal {
                        /** <p>Permits were taken; the round may dispatch. */
        NONE,
                        /** <p>The token already holds permits, so it is refused rather than double counted. */
        ALREADY_HELD,
                        /** <p>The global concurrent-test cap is reached. */
        GLOBAL_CAP,
                        /** <p>This pool's own in-flight budget is reached. */
        POOL_BUDGET
    }

    /**
     * <p>Take the global and per-pool in-flight permits for a round, atomically,
     * reporting which gate refused it.  See {@link #tryReserveInFlight} for
     * the reservation rules; this is the same logic with the reason retained.
     *
     * @param state the context's batch state
     * @param maxConcurrent global in-flight cap
     * @param poolId pool identity captured on the token, or null to skip the per-pool gate
     * @param poolBudget per-pool budget; negative means unbounded
     * @param token the round being armed
     * @return the gate that refused the round, or {@link InFlightRefusal#NONE}
     * @since 0.9.71+
     */
    static InFlightRefusal reserveInFlightWithReason(BatchState state, int maxConcurrent,
                                                    String poolId, int poolBudget, RoundToken token) {
        if (token.permitsHeld.get()) {
            return InFlightRefusal.ALREADY_HELD;
        }
        int current;
        do {
            current = state.inFlight.get();
            if (current >= maxConcurrent) {
                return InFlightRefusal.GLOBAL_CAP;
            }
        } while (!state.inFlight.compareAndSet(current, current + 1));

        if (poolId != null) {
            final boolean[] reserved = {false};
            state.poolInFlight.compute(poolId, (k, c) -> {
                int used = c != null ? c.get() : 0;
                if (poolBudget >= 0 && used >= poolBudget) {
                    // At budget: leave the map exactly as it was.
                    reserved[0] = false;
                    return c;
                }
                AtomicInteger a = c != null ? c : new AtomicInteger();
                a.incrementAndGet();
                reserved[0] = true;
                return a;
            });
            if (!reserved[0]) {
                // A refused pool reserve must not leak the global permit.
                state.inFlight.decrementAndGet();
                return InFlightRefusal.POOL_BUDGET;
            }
        }
        // Register the round as armed before its permits are marked held, so
        // the registry never shows fewer armed rounds than the gauges count
        // while a reserve is in progress.
        token.batchGeneration = state.batchGeneration.get();
        token.permitId = state.permitSequence.incrementAndGet();
        state.armedRounds.put(token.permitId, token);
        token.permitsHeld.set(true);
        return InFlightRefusal.NONE;
    }

    /**
     * <p>Take the global and per-pool in-flight permits for a round, atomically.
     * Static over its {@link BatchState} so the reservation rules are testable
     * without a live instance: the global count is taken with a CAS loop so
     * two dispatchers cannot both read "one slot left" and both take it; the
     * pool count is reserved inside the map's compute(), which either
     * increments a counter it checked or leaves the map untouched when the
     * budget is exhausted.  A failed pool reserve releases the global count
     * it just took, so a refusal never leaks a permit; a token that already
     * holds its permits is refused rather than double-counted.
     *
     * @param state the context's batch state
     * @param maxConcurrent global in-flight cap
     * @param poolId pool identity captured on the token, or null to skip the per-pool gate
     * @param poolBudget per-pool budget; negative means unbounded
     * @param token the round being armed
     * @return true when both permits were taken and the token holds them
     * @since 0.9.71+
     */
    static boolean tryReserveInFlight(BatchState state, int maxConcurrent,
                                      String poolId, int poolBudget, RoundToken token) {
        return reserveInFlightWithReason(state, maxConcurrent, poolId, poolBudget, token)
               == InFlightRefusal.NONE;
    }

    /**
     * <p>Reserve the in-flight permits a round needs before it goes on the wire,
     * and arm the round as this instance's active one.  Both gates are taken
     * atomically by {@link #tryReserveInFlight}, and arming happens only on
     * success, so a refused round can never be completed later by a
     * straggler callback.  Retests reserve here too: without this they would
     * bypass the per-pool budget that first tests pay at drain time.
     *
     * @param token the round being armed
     * @return true when both permits were taken and the round may dispatch
     * @since 0.9.71+
     */
    boolean reserveInFlight(RoundToken token) {
        InFlightRefusal refusal = reserveInFlightForToken(token);
        return refusal == InFlightRefusal.NONE;
    }

    /**
     * <p>Arm {@code next} as the active round and return the permits held by the
     * round it supersedes.
     * <p>This closes a permit leak. Every release path — the reply handler,
     * the timeout handler, {@link #abandonRound}, and
     * {@link #cancelForReset} — reaches the permits only after
     * {@link #claimRound}, which requires the token to still be the active
     * round. So a round that is still holding permits when a new round arms
     * becomes unreachable: nothing can ever claim it, and its permits are
     * never returned. The gauge then drifts upward by one per occurrence until
     * it sits at {@code maxConcurrent}, at which point every subsequent test
     * is refused with {@link InFlightRefusal#GLOBAL_CAP} and no test dispatches
     * at all while tunnel builds continue normally.
     * <p>Swapping and releasing together makes the accounting correct by
     * construction rather than by auditing each caller. The release is a no-op
     * when the prior round already returned its own permit (a CAS on the
     * token's held flag guards it), so this is safe on every path, including
     * the common one where the prior round completed normally.
     *
     * @param state the context's batch state
     * @param active the active-round slot for this job
     * @param next the round to arm
     * @since 0.9.71+
     */
    static void armRound(BatchState state, AtomicReference<RoundToken> active, RoundToken next) {
        releaseTokenPermits(state, active.getAndSet(next));
    }

    /**
     * <p>Reserve in-flight permits and arm the round, reporting which gate
     * refused it so the caller can log a specific reason.  Split from
     * {@link #reserveInFlight} because the two gates bind for different
     * reasons: a global cap means router-wide saturation, a pool budget means
     * one pool is oversubscribed.  A single "budget exhausted" line for both
     * made the log useless for deciding which knob to tune.
     *
     * @param token the round being armed
     * @return the gate that refused the round, or {@link InFlightRefusal#NONE}
     * @since 0.9.71+
     */
    InFlightRefusal reserveInFlightForToken(RoundToken token) {
        final RouterContext ctx = getContext();
        final int budget = token.poolId != null ? poolInFlightBudget(ctx, _pool) : -1;
        BatchState state = batchState(ctx);
        InFlightRefusal refusal = reserveInFlightWithReason(state, getMaxConcurrentTests(ctx),
                token.poolId, budget, token);
        if (refusal != InFlightRefusal.NONE) {
            return refusal;
        }
        // Arm only now that the permits are held: a refused round leaves the
        // previous round (or none) active, so its callbacks are inert.
        // The superseded round's permits are returned here, because arming
        // overwrites the only reference the release paths can reach.
        armRound(state, _round, token);
        return InFlightRefusal.NONE;
    }

    /**
     * <p>Release the in-flight permits a round reserved, once.  The CAS makes a
     * second terminal for the same round (reply racing timeout, a drop after
     * completion) a no-op, so the gauges cannot drift negative; the per-pool
     * decrement unlinks its counter at zero atomically, so a concurrent reserve
     * can never increment an unlinked counter.  A round armed before a batch
     * reset is told from one armed after by its generation, and its release is
     * dropped: the reset already zeroed the gauges, so a late release would
     * charge a round that is still on the wire for a permit it never took.
     * Every release also leaves the armed-round registry, which is what the
     * gauges are reconciled against.  Static so the exact-release,
     * double-release and stale-generation rules are testable without a live
     * instance.
     *
     * @param state the context's batch state
     * @param token the round whose permits are being returned, or null
     * @since 0.9.71+
     */
    static void releaseTokenPermits(BatchState state, RoundToken token) {
        if (token == null || !token.permitsHeld.compareAndSet(true, false)) {
            return;
        }
        if (token.permitId != 0) {
            state.armedRounds.remove(token.permitId);
            token.permitId = 0;
        }
        if (token.batchGeneration != state.batchGeneration.get()) {
            // A batch reset zeroed the gauges under this round: its permits are
            // already gone, so decrementing now would take a slot away from a
            // round that is still on the wire.
            token.batchGeneration = 0;
            return;
        }
        saturatingDecrement(state.inFlight);
        if (token.poolId != null) {
            state.poolInFlight.computeIfPresent(token.poolId, (k, c) -> c.decrementAndGet() > 0 ? c : null);
        }
    }

    /**
     * <p>Release the in-flight permits a round reserved, once.
     *
     * @param token the round whose permits are being returned, or null
     * @see #releaseTokenPermits(BatchState, RoundToken)
     * @since 0.9.71+
     */
    void releaseRound(RoundToken token) {
        releaseTokenPermits(state(), token);
    }

    /**
     * <p>Single queue entry that drains the first-test buffer in small batches.
     * Batched tunnels are dispatched directly from this job (no per-tunnel
     * queue entry), so draining a large UNTESTED backlog costs one ready
     * queue slot and a health-paced trickle instead of one slot per tunnel.
     * The next run is queued while the buffer is non-empty and the flag
     * stays set; the flag clears on an empty buffer, on shutdown, or when
     * this job is dropped under overload (the next offer revives it).
     */
    private static class PumpJob extends JobImpl {
        /** <p>The router context, for scheduling. */
        private final RouterContext _ctx;

        /**
         * <p>Prepares to pump test messages through the tunnels.
         *
         * @param ctx the router context
         */
        PumpJob(RouterContext ctx) {
            super(ctx);
            _ctx = ctx;
        }

        @Override
        public String getName() {
            return "Batch Tunnel Test Pump";
        }

        @Override
        public void runJob() {
            BatchState state = batchState(_ctx);
            boolean shuttingDown = _ctx.router().gracefulShutdownInProgress() || state.quiesced;
            if (shuttingDown || !_ctx.jobQueue().isAlive()) {
                state.pumpQueued.set(false);
                return;
            }
            try {
                drainBuffer(_ctx);
            } catch (Throwable t) {
                // Keep the pump alive: a non-empty buffer is requeued below
                // and retried under the usual pacing.
                Log log = _ctx.logManager().getLog(TestJob.class);
                if (log.shouldError()) {
                    log.error("Batched test pump drain failed", t);
                }
            }
            boolean empty;
            synchronized (state.bufferLock) {
                empty = state.firstTestBuffer.isEmpty();
            }
            if (!empty) {
                scheduleNext();
                return;
            }
            state.pumpQueued.set(false);
            synchronized (state.bufferLock) {
                empty = state.firstTestBuffer.isEmpty();
            }
            if (empty) return;
            // Raced with an offer that saw the flag still set: revive here.
            if (state.pumpQueued.compareAndSet(false, true)) {
                scheduleNext();
            }
        }

        @Override
        public void dropped() {
            // Do not reschedule from here — under overload that would spin.
            // The next offerFirstTest() (build or sweep) restarts the pump.
            batchState(_ctx).pumpQueued.set(false);
        }

        /** <p>Schedules the next pump pass. */
        private void scheduleNext() {
            PumpJob next = new PumpJob(_ctx);
            next.getTiming().setStartAfter(_ctx.clock().now() +
                    pumpDelayMs(_ctx.jobQueue().getMaxLag()));
            // addJob() silently drops the job once the queue is dead; clear the
            // flag first in that case so a buffer still holding candidates is
            // not left waiting on a pump that was never queued.
            if (_ctx.jobQueue().isAlive()) {
                _ctx.jobQueue().addJob(next);
            } else {
                batchState(_ctx).pumpQueued.set(false);
            }
        }
    }

    /**
     * <p>Check if this TestJob instance is valid and should be queued.
     * @return true if valid, false if it should not be queued
     */
    public boolean isValid() {
        return _valid;
    }

    /**
     * <p>Release this instance's total-counter slot, once.  Idempotent so a path
     * that runs twice (a completion racing a queue drop) cannot drive the
     * count negative, which would break the scheduling caps permanently.
     *
     * @since 0.9.71+
     */
    private void decrementIfCounted() {
        InstanceClaims claims = _claims;
        if (claims != null) {
            claims.releaseTotal(state());
        }
    }

    /**
     * <p>Clean up this test job from tunnel tracking.
     * Must be called when a test job completes or is cancelled.
     * Idempotent: the pool slot is released only when this call actually
     * removes the instance's running-test registration, so a duplicate
     * cleanup (defer path racing a terminal path) cannot double-release.
     * Note: This does NOT affect the total counter, which
     * {@link #decrementIfCounted} owns.
     */
    private void cleanupTunnelTracking() {
        InstanceClaims claims = _claims;
        if (claims == null) {
            return;
        }
        BatchState state = state();
        Long tunnelKey = getTunnelKey(_cfg);
        if (tunnelKey == null || !claims.runningHeld.compareAndSet(true, false)) {
            return;
        }
        if (state.runningTests.remove(tunnelKey, this)) {
            // Only a registration that really existed owns the pool claim;
            // releasing here keeps claim and release paired exactly once.
            claims.releasePool(state);
        }
    }

    /**
     * <p>TestJob.  Claims the instance slots itself, so a direct construction
     * cannot run without them; returns an invalid instance (nothing claimed)
     * when the memory bound or a concurrent claim refuses.
     *
     * @param ctx the router context
     * @param cfg the tunnel config
     * @param pool the owning pool (may be null; read from cfg)
     */
    public TestJob(RouterContext ctx, PooledTunnelCreatorConfig cfg, TunnelPool pool) {
        this(ctx, cfg, pool, claimBatchSlot(ctx, cfg, pool));
    }

    /**
     * <p>TestJob for a caller that already holds the instance slots, such as the
     * batch pump, which must claim before it constructs so a refused candidate
     * can go back to the buffer instead of being dropped.
     *
     * @param ctx the router context
     * @param cfg the tunnel config
     * @param pool the owning pool (may be null; read from cfg)
     * @param claims the slots already claimed for this instance; null refuses it
     */
    TestJob(RouterContext ctx, PooledTunnelCreatorConfig cfg, TunnelPool pool, InstanceClaims claims) {
        super(ctx);
        applyConfiguredQueuedLimit(ctx);
        _log = ctx.logManager().getLog(TestJob.class);
        _cfg = cfg;
        _pool = (pool != null) ? pool : cfg.getTunnelPool();
        _claims = claims;
        if (claims == null) {
            // The claim failed: there is nothing to release and nothing to
            // register, so refuse before touching any shared state.
            if (_log.shouldDebug()) {
                _log.debug("Instance slots unavailable -> Not scheduling test for " + cfg);
            }
            _valid = false;
            return;
        }
        BatchState state = batchState(ctx);
        if (_pool == null) {
            if (_log.shouldError()) {
                _log.error("Tunnel test configuration invalid -> No pool for the tunnel * Config: " + cfg);
            }
            // No pool means no pool-slot claim was made, but the total slot
            // was — release it or the instance cap leaks one slot every time
            // this fires.
            claims.releaseAll(state, null, null);
            _valid = false;
            return;
        }

        // Register this test as running for the tunnel
        Long tunnelKey = getTunnelKey(cfg);
        if (tunnelKey == null) {
            if (_log.shouldWarn())
                _log.warn("Failed to generate tunnel key -> Invalidating test for " + cfg);
            claims.releaseAll(state, null, null);
            _valid = false;
            return;
        }

        TestJob existing = state.runningTests.putIfAbsent(tunnelKey, this);
        if (existing != null) {
            if (_log.shouldDebug()) {
                _log.debug("Test already registered for tunnel key " + tunnelKey + " -> Invalidating duplicate test for " + cfg);
            }
            claims.releaseAll(state, null, null);
            _valid = false;
            return;
        }
        claims.runningHeld.set(true);
        // Test immediately after tunnel build completes.  The test period
        // (45-90s) already provides generous tolerance for transient latency.
        long startTime = ctx.clock().now();
        getTiming().setStartAfter(startTime);
    }

    /**
     * <p>The name of this job.
     *
     * @return the name this job is listed under in the job queue
     */
    @Override
    public String getName() {
        return "Test Local Tunnel";
    }

    /**
     * <p>Run the tunnel test and report success or failure.
     */
    @Override
    public void runJob() {
        final RouterContext ctx = getContext();
        if (_pool == null || !_pool.isAlive()) {
            cleanupTunnelTracking();
            decrementIfCounted();
            return;
        }

        // A tunnel taken out of its pool mid-life is tested no further.  Its
        // config keeps its expiration, so every lifetime check downstream still
        // says the tunnel is alive, and the round, the instance slot, the
        // running-test registration and the pool claim stay held until the
        // config itself expires.
        if (!isTunnelInPool(_pool, _cfg)) {
            if (_log.shouldDebug()) {
                _log.debug("Dropping test -> Tunnel removed from its pool * " + _cfg);
            }
            cleanupTunnelTracking();
            decrementIfCounted();
            return;
        }

        // Check for graceful shutdown, a restart draining the batch subsystem,
        // and a queue that died while this job sat ready.  All three would
        // leave a dispatched round (or an instance slot) held by a job that
        // can never finish.
        if (ctx.router().gracefulShutdownInProgress() || state().quiesced || _terminated
                || !ctx.jobQueue().isAlive()) {
            cleanupTunnelTracking();
            decrementIfCounted();
            return;
        }

        // Determine if this is an exploratory tunnel early for deprioritization logic
        boolean isExploratory = _pool.getSettings().isExploratory();

        long maxLag = ctx.jobQueue().getMaxLag();
        if (maxLag > 3000) {
            // Skip exploratory tunnels first under pressure
            if (isExploratory) {
                if (_log.shouldInfo()) {
                    _log.info("Skipping exploratory tunnel test due to job lag (" + maxLag + "ms) -> " + _cfg);
                }
                ctx.statManager().addRateData("tunnel.testExploratorySkipped", _cfg.getLength());
                if (!scheduleRetest(_cfg.needsExpeditedTest())) {
                    cleanupTunnelTracking();
                    decrementIfCounted();
                }
                return;
            }

            // Client tunnels: defer under pressure but don't abort.  Release
            // the registration only when the retest cannot be queued — while
            // the job stays queued it must keep holding its running-test
            // entry and counters, or a sweep re-offer can create a duplicate
            // TestJob and the instance cap permanently under-counts.
            if (_log.shouldWarn()) {
                _log.warn(queueLagRow(_cfg.toShortString(),
                                      DataHelper.formatDuration(maxLag)));
            }
            if (!scheduleRetest(_cfg.needsExpeditedTest())) {
                cleanupTunnelTracking();
                decrementIfCounted();
            }
            return;
        }

        // Begin tunnel test logic.  Each round builds its own RoundToken, so
        // there is no shared completion gate to reset for the retest.
        long now = ctx.clock().now();

        // Defer retests of GOOD tunnels that are provably carrying real
        // traffic — the traffic shows they're in active use, and testing
        // them now wastes a job-queue slot and risks a false negative on
        // high-bandwidth tunnels.  The defer holds only while every in-flight
        // test slot is taken (see shouldDeferActiveGoodTunnel); with a slot
        // free the retest runs now, so a continuously-busy GOOD tunnel still
        // gets a fresh latency sample for the console instead of staying
        // unverified forever.  It is also bounded (see MAX_TRAFFIC_DEFERRALS):
        // a pool that never goes quiet otherwise defers for the tunnel's whole
        // lifetime, and each poll holds a job, an instance slot and a test
        // registration — measured at 1,622 deferral rounds against 335 rounds
        // that sent a test.  Deferral is GOOD-only: UNTESTED tunnels
        // must be tested regardless (otherwise active clients receive data
        // on every new tunnel before the test runs, the test is perpetually
        // skipped, the tunnel stays UNTESTED forever, and the pool never
        // accumulates GOOD tunnels → EMERGENCY build storm), and FAILING
        // tunnels are tested promptly — the test is the arbiter for a
        // suspect tunnel, since outbound dispatch alone is not proof of
        // delivery.  Must run before setTestStarted() flips the status to
        // TESTING.
        long lastTraffic = _cfg.getLastRealTraffic();
        int maxConcurrent = getMaxConcurrentTests(ctx);
        int inFlight = state().inFlight.get();
        TrafficDeferDecision decision = trafficDeferDecision(lastTraffic, now, _cfg.getTestStatus(),
                                                             inFlight, maxConcurrent,
                                                             _cfg.getTrafficDeferrals());
        if (decision == TrafficDeferDecision.DEFER) {
            _cfg.bumpTrafficDeferrals();
            if (_log.shouldInfo()) {
                // The reason is capacity, not the traffic: the traffic only
                // makes this round eligible to wait.  The counts say it in the
                // values the branch holds.
                _log.info("Deferring test on " + _cfg + " -> No free test slot (" +
                          inFlight + " / " + maxConcurrent + ')');
            }
            if (!scheduleRetest(false, true)) {
                cleanupTunnelTracking();
                decrementIfCounted();
            }
            return;
        }
        if (decision == TrafficDeferDecision.RUN_BUDGET_SPENT) {
            ctx.statManager().addRateData("tunnel.testTrafficDeferExhausted", _cfg.getLength());
            if (_log.shouldDebug()) {
                _log.debug("Testing a busy tunnel -> Traffic-defer budget spent (" +
                           _cfg.getTrafficDeferrals() + '/' + MAX_TRAFFIC_DEFERRALS + ')');
            }
        }
        // The wait is over, whether a test slot freed or the budget ran out:
        // the next cycle starts with a clean budget.
        _cfg.clearTrafficDeferrals();

        // Set test status to TESTING, keeping what it was so a round that never
        // dispatches a test message can put it back - see undoRoundStart().
        _standingBeforeRound = _cfg.getTestStatus();
        _cfg.setTestStarted();
        _partnerFallback = false;
        // The deferral budgets are deliberately NOT reset here.  They bound
        // *consecutive* rounds, so they have to survive pick-up: resetting on
        // every round caps each counter at 1, which makes the documented caps
        // unreachable and lets a tunnel defer indefinitely.  They are reset
        // only when the tunnel proves itself — a passing round in
        // testSuccessful() — or when a cap is spent, so the next cycle starts
        // clean.  Real production traffic is not a separate reset because the
        // data-trust exemption below already covers that case, with its own
        // budget.

        // Routers that can hand this round's reply back to us without needing a
        // session they may not hold: for an outbound round that is the far end of
        // the tunnel under test and the hop that carried the request to it. An
        // inbound round's reply comes back down the tunnel under test, delivered
        // by our own gateway, so there is no such hop for it to skip.
        Set<Hash> adjacentHops = _cfg.isInbound() ? Collections.<Hash>emptySet()
                                                  : adjacentHopPeers(_cfg);
        if (_cfg.isInbound()) {
            _replyTunnel = _cfg;
            if (isExploratory) {
                _outTunnel = ctx.tunnelManager().selectOutboundTunnel();
            } else {
                _outTunnel = poolManager().selectOutboundTunnelForTest(_pool.getSettings().getDestination());
                if (!usablePartner(_outTunnel)) {
                    _outTunnel = null;
                }
                if (_outTunnel == null) {
                    // No GOOD outbound tunnel — use any non-expired tunnel from
                    // the paired outbound pool.  Untested tunnels are functional
                    // (they just haven't been tested yet) and work fine as test
                    // partners.  This prevents the deadlock where both directions
                    // defer because neither has a tested partner.
                    TunnelPool paired = _pool.getPairedPool();
                    if (paired != null) {
                        for (TunnelInfo t : paired.listTunnels()) {
                            if (t.getExpiration() > now && t.getLength() > 1 && usablePartner(t)) {
                                _outTunnel = t;
                                break;
                            }
                        }
                    }
                    if (_outTunnel == null) {
                        // Fall back to exploratory outbound tunnel so tests can
                        // still proceed when the paired pool is empty (e.g. both
                        // directions cycling through failures).  Without this,
                        // server pools deadlock: inbound tests need outbound
                        // partners and vice versa, and neither can ever pass.
                        _outTunnel = ctx.tunnelManager().selectOutboundTunnel();
                        if (_outTunnel != null) {
                            _partnerFallback = true;
                            if (_log.shouldInfo())
                                _log.info("Test using fallback outbound tunnel: "
                                          + _cfg);
                        }
                    }
                }
                if (_outTunnel == null) {
                    deferForMissingPartner(_pool.getPairedPool(), "outbound");
                    return;
                }
            }
        } else {
            _outTunnel = _cfg;
            // Skip testing outbound tunnels that recently sent data —
            // they're obviously working and testing risks false failures
            // on high-traffic paths.  Tunnel must be tested at least once
            // so every tunnel gets an initial latency reading.  Ordering is
            // unaffected: a tunnel with no reading is still queued first, it
            // simply waits for the traffic like any other busy tunnel.
            if (_cfg.getTestStatus() != TunnelTestStatus.UNTESTED &&
                ctx.clock().now() - _cfg.getLastTransferred() < getMaxTestDelay(ctx)) {
                // A routine skip on a busy tunnel, and busy is the normal state:
                // 3,615 of these in one 62-minute window, one per test round on
                // every tunnel carrying traffic. The row is only useful when
                // chasing why one particular tunnel went untested.
                if (_log.shouldDebug()) {
                    _log.debug("Skipping test on " + _cfg + " -> Data recently received");
                }
                undoRoundStart();
                if (!scheduleRetest(false)) {
                    cleanupTunnelTracking();
                    decrementIfCounted();
                }
                return;
            }
            if (isExploratory) {
                _replyTunnel = ctx.tunnelManager().selectInboundTunnel();
            } else {
                _replyTunnel = poolManager().selectInboundTunnelForTest(_pool.getSettings().getDestination(),
                                                                       adjacentHops);
                if (!usablePartner(_replyTunnel)) {
                    _replyTunnel = null;
                }
                if (_replyTunnel == null) {
                    // No GOOD inbound tunnel — use any non-expired tunnel from
                    // the paired inbound pool.  Same rationale as above: untested
                    // tunnels work fine as reply receivers for outbound tests.
                    TunnelPool paired = _pool.getPairedPool();
                    if (paired != null) {
                        // Same preference as the pool's own scan: take a tunnel
                        // the far end already reaches when one is here, and only
                        // otherwise the first usable one.
                        TunnelInfo usable = null;
                        for (TunnelInfo t : paired.listTunnels()) {
                            if (t.getExpiration() > now && t.getLength() > 1 && usablePartner(t)) {
                                if (adjacentHops.contains(t.getPeer(0))) {
                                    usable = t;
                                    break;
                                }
                                if (usable == null) {usable = t;}
                            }
                        }
                        _replyTunnel = usable;
                    }
                    if (_replyTunnel == null) {
                        // Fall back to exploratory inbound tunnel so tests can
                        // still proceed when the paired pool is empty.
                        _replyTunnel = ctx.tunnelManager().selectInboundTunnel();
                        if (_replyTunnel != null) {
                            _partnerFallback = true;
                            if (_log.shouldInfo())
                                _log.info("Test using fallback inbound tunnel: "
                                          + _cfg);
                        }
                    }
                }
                if (_replyTunnel == null) {
                    deferForMissingPartner(_pool.getPairedPool(), "inbound");
                    return;
                }
            }
        }

        // A confirming round that could not find a different partner proves
        // nothing, so drop the confirmation and let this round be charged
        // normally rather than crediting or blaming it on the partner.
        if (_confirmPending && currentPartner() == _excludedPartner) {
            _confirmPending = false;
            _excludedPartner = null;
        }

        // How often the preference actually lands. Without this the change is a
        // claim: the round-trip rate moves for reasons this router cannot see,
        // and only the count of rounds that skipped the stranger hop says whether
        // the preference is firing at all.
        if (_replyTunnel != null && adjacentHops.contains(_replyTunnel.getPeer(0))) {
            getContext().statManager().addRateData(STAT_REPLY_ADJACENT_GATEWAY, 1);
        }

        if (_replyTunnel == null || _outTunnel == null) {
            if (_log.shouldWarn()) {
                _log.warn("Insufficient tunnels to test " + _cfg + " with: " + _replyTunnel + " / " + _outTunnel);
            }
            ctx.statManager().addRateData("tunnel.testDeferred", _cfg.getLength());
            undoRoundStart();
            if (!scheduleRetest(false)) {
                cleanupTunnelTracking();
                decrementIfCounted();
            }
            return;
        }

        // Compute the test period once for this round and reuse it when judging
        // the reply — recomputing from live stats could shift the window.
        // Re-clamp after the pool's multiplier: the range the configuration
        // states has to hold of the window actually in use, not just of the
        // unadapted base.
        _testPeriod = clampTestPeriod(getAdaptiveTimeout(getTestPeriod()),
                                      getMinTestPeriod(), getMaxTestPeriod());
        ctx.statManager().addRateData("tunnel.testPeriod", _testPeriod);
        long testExpiration = now + _testPeriod;

        DeliveryStatusMessage m = new DeliveryStatusMessage(ctx);
        m.setArrival(now);
        m.setMessageExpiration(testExpiration);
        m.setMessageId(ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE));

        // One RoundToken spans this whole round: the selector, the reply job,
        // and the timeout job all hold it, so a callback from an earlier
        // retest can never complete, release, or clear state belonging to a
        // later round.
        RoundToken token = new RoundToken(_roundGen.incrementAndGet(),
                _pool != null ? getPoolId(_pool) : null, testExpiration);
        ReplySelector sel = new ReplySelector(m.getMessageId(), token);
        OnTestReply onReply = new OnTestReply(token);
        OnTestTimeout onTimeout = new OnTestTimeout(now, token);
        OutNetMessage msg = ctx.messageRegistry().registerPending(sel, onReply, onTimeout);
        _pendingMessage = msg;
        onReply.setSentMessage(msg);
        onTimeout.setSentMessage(msg);

        boolean sendSuccess = sendTest(m, _testPeriod, token);
        if (!sendSuccess) {
            // Nothing went out: release the registration so the callbacks
            // cannot fire for a round that never dispatched, and consume any
            // session tags a wrap or reserve failure already generated — they
            // belong to this round and nothing will ever use them.
            ctx.messageRegistry().unregisterPending(msg);
            clearTestTags();
            undoRoundStart();
            // Try to reschedule - if it fails, clean up tunnel tracking and total counter
            if (!scheduleRetest(_cfg.needsExpeditedTest())) {
                cleanupTunnelTracking();
                decrementIfCounted();
            }
        }
    }

    /**
     * <p>The arrival time to put on a test that goes out in the clear.
     * <p>The arrival field is what the reply is timed against, so it has to stay a
     * real time, but a millisecond-resolution one is a fingerprint: every hop of both
     * tunnels reads it, and it is this router's clock, so a hop that also carried any
     * other message of ours can line the two up by the millisecond. Truncating to whole
     * seconds costs the round-trip measurement at most 999ms against a test period of
     * tens of seconds, and leaves the hops a second they cannot narrow further.
     *
     * @param arrival the wall-clock time in ms, as stamped by the caller
     * @return the same time with its sub-second part removed
     * @since 0.9.72+
     */
    static long clampTestArrival(long arrival) {
        return arrival / 1000 * 1000;
    }

    /**
     * <p>Send the tunnel test message through the selected tunnels.
     * <p>Roughly a quarter of rounds go out unencrypted, as cover for the NetDB
     * replies that share the same tunnels; those carry the arrival field in the clear,
     * which is why the arrival is coarsened for them and not for the rest.
     *
     * @param dsm the delivery status that stands in for this test
     * @param testPeriod time in ms before message expiration
     * @param token the round this dispatch belongs to
     * @return true if message was sent successfully, false otherwise
     */
    private boolean sendTest(DeliveryStatusMessage dsm, int testPeriod, RoundToken token) {
        final RouterContext ctx = getContext();
        I2NPMessage m = dsm;
        _testId = __id.getAndIncrement();

        // Prefer secure paths but still allow unencrypted as cover
        boolean useEncryption = ctx.random().nextInt(4) != 0;

        // During high job lag, prefer unencrypted tests to reduce crypto overhead
        long maxLag = ctx.jobQueue().getMaxLag();
        long avgLag = ctx.jobQueue().getAvgLag();
        if (maxLag > 1000 || avgLag > 10) {
            useEncryption = ctx.random().nextInt(2) != 0; // 50% chance unencrypted
        }

        if (useEncryption) {
            MessageWrapper.OneTimeSession sess;
            if (_cfg.isInbound() && !_pool.getSettings().isExploratory()) {
                sess = MessageWrapper.generateSession(ctx, _pool.getSettings().getDestination(), testPeriod, false);
            } else {
                sess = MessageWrapper.generateSession(ctx, testPeriod);
            }

            if (sess == null) {
                return false;
            }

            if (sess.tag != null) {
                _encryptTag = sess.tag;
                m = MessageWrapper.wrap(ctx, m, sess.key, sess.tag);
            } else {
                _ratchetEncryptTag = sess.rtag;
                m = MessageWrapper.wrap(ctx, m, sess.key, sess.rtag);
            }

            if (m == null) {
                return false;
            }
        } else {
            // The hops carrying an unencrypted test all read the arrival field, and it
            // is this router's wall clock to the millisecond. Whole seconds still times
            // the round trip - the period is tens of seconds - and leaves the hops no
            // millisecond to line this message up against the others we sent.
            dsm.setArrival(clampTestArrival(dsm.getArrival()));
        }

        if (_log.shouldDebug()) {
            _log.debug(Log.packRow("Sending " + (useEncryption ? "" : "unencrypted ") +
                                   "garlic test [#" + _testId + "]" +
                                   " -> Expiring in " +
                                   DataHelper.formatDuration(m.getMessageExpiration() - ctx.clock().now()),
                                   "Test period: " + testPeriod + "ms",
                                   "Sent through: " + _outTunnel, "Reply through: " + _replyTunnel));
        }

        // The round is going on the wire: arm it and take its permits now, so
        // a wrap failure above never reserves anything and the gauges never
        // lead the dispatch.
        InFlightRefusal refusal = reserveInFlightForToken(token);
        if (refusal != InFlightRefusal.NONE) {
            if (_log.shouldDebug()) {
                // Name the gate: the two bind for different reasons and need
                // different tuning (router-wide cap vs this pool's budget).
                _log.debug("In-flight " + refusalReasonText(refusal) +
                           " -> Not dispatching test [#" + _testId + "] for " + _cfg);
            }
            return false;
        }
        boolean dispatched;
        try {
            dispatched = ctx.tunnelDispatcher().dispatchOutbound(
                m,
                _outTunnel.getSendTunnelId(0),
                _replyTunnel.getReceiveTunnelId(0),
                _replyTunnel.getPeer(0)
            );
        } catch (Throwable t) {
            if (_log.shouldError()) {
                _log.error("Test dispatch threw for " + _cfg, t);
            }
            abandonRound(token);
            return false;
        }
        if (!dispatched) {
            abandonRound(token);
            return false;
        }
        return true;
    }

    /**
     * <p>Short log fragment naming which gate refused a round.  Pure so the
     * wording is testable and the two cases cannot drift back together.
     *
     * @param refusal the gate that refused
     * @return a log fragment, never null
     * @since 0.9.71+
     */
    static String refusalReasonText(InFlightRefusal refusal) {
        switch (refusal) {
            case GLOBAL_CAP:    return "global cap reached";
            case POOL_BUDGET:   return "pool budget exhausted";
            case ALREADY_HELD:  return "permits already held";
            default:            return "refused";
        }
    }

    /**
     * <p>Give up a round that was armed but never made it onto the wire: mark it
     * claimed so any straggler callback is a no-op, then return its permits.
     *
     * @param token the round being abandoned
     * @since 0.9.71+
     */
    void abandonRound(RoundToken token) {
        if (claimRound(token)) {
            releaseRound(token);
        }
    }

      /**
       * <p>Update the rolling average test duration and adapt the timeout multiplier.
       * Called after each test completion (success or failure).
       *
       * @param durationMs the test duration in ms
       * @param measured true when the round answered, false when it was timed out
       *                 at the window and its duration is that window
       * @since 0.9.71+
       */
      private void updateTestDuration(long durationMs, boolean measured) {
          _pool.updateAdaptiveTestDuration(durationMs, measured);
      }


      /**
       * <p>Get the current test timeout, adapted to the rolling average duration.
       * <p>The adaptive state lives on the pool, not on this job: a
       * {@code TestJob} is constructed per build-request batch, so per-instance
       * state resets to 1.0 before it can ever accumulate and the adaptation
       * never engages.
       *
       * @param baseTimeout the base timeout in ms
       * @return the adapted timeout in ms
       * @since 0.9.71+
       */
      long getAdaptiveTimeout(long baseTimeout) {
          return _pool.getAdaptiveTestTimeout(baseTimeout);
      }


    /**
     * <p>Called when the tunnel test completes successfully.
     * Updates statistics and schedules the next test.
     * @param ms time in milliseconds the test took to succeed
     */
    public void testSuccessful(int ms) {
        final RouterContext ctx = getContext();
        if (_pool == null || !_pool.isAlive()) {
            cleanupTunnelTracking();
            decrementIfCounted();
            return;
        }

        // Update success history for adaptive testing frequency
        _successWindow.record(true);
        updateTestDuration(ms, true);

        ctx.statManager().addRateData("tunnel.testSuccessLength", _cfg.getLength());
        ctx.statManager().addRateData("tunnel.testSuccessTime", ms);
        recordDirectionStat(ctx.statManager(), _cfg.isInbound(), true);

        recordTestRoundBytes(_outTunnel);
        // Proof of life: the tunnel passed a round, so the consecutive-deferral
        // budgets start again from zero. They live on the tunnel's config, not
        // here: a job is one round and is discarded, so per-job budgets never
        // reach their caps.
        _cfg.clearPartnerDeferrals();
        _cfg.clearReplyPartnerDeferrals();
        noteSuccess(ms, _outTunnel);
        noteSuccess(ms, _replyTunnel);

        // For 0-hop/1-hop tunnels, latency IS the direct RTT to the far-end peer.
        // Demote the peer from fast/high-cap tiers when its test latency is well
        // above the network's current baseline RTT, so the peer selector avoids
        // re-selecting a genuinely slow peer as a first hop. The threshold tracks
        // udp.sendConfirmTime (actual message RTT) rather than a fixed 3s, so a
        // transient network-wide latency spike does not demote every peer at once
        // and starve the fast-peer pool (which would collapse tunnel building).
        // Note: only demotes from tiers (not a full first-hop cooldown) so the peer
        // remains selectable if no fast-tier peers are available.
        if (_cfg.getLength() <= 2) {
            long demoteThreshold = getLatencyDemotionThreshold(ctx);
            if (ms > demoteThreshold) {
                Hash peer = _cfg.getFarEnd();
                if (peer != null) {
                    ctx.profileOrganizer().demoteIfHighLatency(peer);
                    if (_log.shouldInfo()) {
                        _log.info("Demoting [" + peer.toShortBase64() +
                                  "] due to high latency (" + ms + "ms) on " + _cfg);
                    }
                }
            }
        }

        if (_confirmPending) {
            // The confirming round against a different partner came back, so the
            // earlier failure was the partner's doing, not this tunnel's. Credit
            // the partner reset and leave the tunnel uncharged for that round.
            getContext().statManager().addRateData(directionStat(_cfg.isInbound(), "ConfirmPassed"), 1);
            _confirmPending = false;
            _excludedPartner = null;
        }
        // Count the round against its reply partner even though it passed: a
        // failure rate is only meaningful against how often the partner carried
        // a round at all, and counting successes only would make every partner
        // look perfect.
        attributeRoundToReplyPartner(_cfg.isInbound(), _replyTunnel, false);
        _cfg.testJobSuccessful(ms);
        // Share success credit with the paired tunnels — mirrors mainline
        // behavior.  Both inbound and outbound tunnels get their failure
        // counters reset on a successful test round-trip.
        if (_outTunnel instanceof PooledTunnelCreatorConfig) {
            ((PooledTunnelCreatorConfig) _outTunnel).testJobSuccessful(ms);
        }
        if (_replyTunnel instanceof PooledTunnelCreatorConfig) {
            ((PooledTunnelCreatorConfig) _replyTunnel).testJobSuccessful(ms);
        }
        _cfg.clearExpeditedTest();

        if (_log.shouldDebug()) {
            _log.debug(Log.packRow("Tunnel test [#" + _testId + "] succeeded in " + ms + "ms",
                                   _cfg.toShortString(),
                                   "Success rate: " +
                                   String.format(Locale.ROOT, "%.1f%%", getSuccessRate() * 100)));
        }

        // Clean up session tags
        clearTestTags();
        // Use expedited scheduling if tunnel needs faster retesting
        boolean needsExpedited = _cfg.needsExpeditedTest();
        if (!scheduleRetest(needsExpedited)) {
            cleanupTunnelTracking();
            decrementIfCounted(); // Clean up if couldn't reschedule
        }
    }

    /**
     * <p>Whether tunnel build success has fallen below the attack threshold.
     * @return true when build success is below the attack threshold,
     *         indicating the router is struggling to find suitable peers.
     *         In this state, the test cycle should run more slowly and
     *         tolerate more failures to avoid wasting pool build capacity.
     */
    private boolean isDegraded() {
        try {
            return getContext().profileOrganizer().getTunnelBuildSuccess() < ProfileOrganizer.ATTACK_THRESHOLD;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * <p>Apply the minimum retest gap to a computed delay.
     * <p>Pure, so the floor and its exemption are testable without a router.
     * <p>Two kinds of tunnel step over the floor: an <b>expedited</b> one, and a
     * <b>suspect</b> one - see {@link #suspectTunnel}. The floor exists to keep a
     * pool of healthy, fast-testing tunnels from re-entering the queue faster
     * than tests complete, and a tunnel that has already failed is not that
     * pool. Applying it to both flattened the cadence: a failing tunnel's fast
     * base delay was raised to the same two minutes a healthy tunnel waits, so
     * the ordering the scaling exists to create never reached the queue. The
     * floor was not protecting a saturated queue either - measured on a live
     * router, 11 of 64 in-flight permits and 143 of 512 test instances were in
     * use.
     *
     * @param delayMs   the delay the scaling produced
     * @param minGapMs  the floor; non-positive disables it
     * @param bypassFloor true when the tunnel is expedited or suspect and must
     *                    not be held back
     * @return the delay to actually use, in ms
     * @since 0.9.71+
     */
    static int applyMinRetestGap(int delayMs, long minGapMs, boolean bypassFloor) {
        if (bypassFloor || minGapMs <= 0) {return delayMs;}
        return (int) Math.max(delayMs, minGapMs);
    }

    /**
     * <p>Whether this tunnel is the one the pool needs a reading on: it has
     * already failed a test, lost a send, or been marked FAILING/FAILED.
     * <p>Pure decision. The pool-wide success rate says nothing about one
     * tunnel — see {@link #baseRetestDelay} for why that mattered.
     *
     * @param status the tunnel's current test status, may be null
     * @param testFailures consecutive test failures on this tunnel
     * @param softFailures soft send failures on this tunnel
     * @return true when the tunnel itself is suspect
     * @since 0.9.72+
     */
    static boolean suspectTunnel(TunnelTestStatus status, int testFailures, int softFailures) {
        return (status != null && status.isUnusable()) || testFailures > 0 || softFailures > 0;
    }

    /**
     * <p>The retest delay before any queue-pressure scaling, jitter or floor.
     * <p>The tunnel's own record comes first: a tunnel that just lost a send or
     * a test is the one the pool needs a reading on. The old order asked the
     * pool's success rate first, and on a router whose tests pass (measured
     * 621 rounds to 26 failures) every tunnel in the pool got the healthy-tunnel
     * 4x delay — including one condemned a second earlier, which then waited
     * the full two-minute retest floor before the pool could learn whether the
     * condemnation was a false negative. Healthy tunnels keep the slow cadence,
     * which is what keeps the queue from saturating.
     *
     * @param poolSuccessRate the pool's recent test success fraction, [0.0, 1.0]
     * @param suspect true when this tunnel itself is suspect, see {@link #suspectTunnel}
     * @param minDelayMs the configured minimum test delay, in ms
     * @return the base delay in ms
     * @since 0.9.72+
     */
    static int baseRetestDelay(float poolSuccessRate, boolean suspect, int minDelayMs) {
        if (suspect) {return minDelayMs;}
        if (poolSuccessRate >= 1.0f) {return minDelayMs * 4;}
        if (poolSuccessRate > 0.5f) {return minDelayMs * 3 / 2;}
        // The pool is flaky and this tunnel is not: unproven, not unreliable.
        // An unproven tunnel that is handed the fastest retest collects its
        // strikes before it has had a chance to carry traffic.
        return minDelayMs * 2;
    }

    /**
     * <p>Most failure-backoff steps a retest delay can carry.
     * <p>The failure counter saturates at
     * {@link TunnelCreatorConfig#FAILURE_COUNT_CEILING}, so an unbounded
     * {@code failures - 1} term was a constant 31 steps for every tunnel with
     * three or more failures — and the delay cap swallowed all of them, so the
     * branch could not tell three failures from thirty-two and pinned every
     * failing tunnel to the slowest cadence the code allows.
     * @since 0.9.72+
     */
    static final int FAILURE_BACKOFF_MAX_STEPS = 3;

    /**
     * <p>Backoff for a tunnel that keeps failing its <em>tests</em> — the rounds
     * that say the test protocol itself is broken for this tunnel, where
     * retesting fast buys nothing. A tunnel condemned by send failures keeps
     * the fast cadence: the test is the arbiter of whether it is really broken.
     *
     * @param delayMs the base delay from {@link #baseRetestDelay}
     * @param tunnelFailures consecutive test failures, saturated at
     *                       {@link TunnelCreatorConfig#FAILURE_COUNT_CEILING}
     * @param minDelayMs the configured minimum test delay, in ms
     * @return the delay with the bounded backoff applied
     * @since 0.9.72+
     */
    static int applyFailureBackoff(int delayMs, int tunnelFailures, int minDelayMs) {
        if (tunnelFailures < 3) {return delayMs;}
        return delayMs + minDelayMs * Math.min(tunnelFailures - 1, FAILURE_BACKOFF_MAX_STEPS);
    }

    /**
     * <p>Returns the delay before the next test pass.
     *
     * @return the delay in ms
     */
    private int getDelay() {
        int minDelay = getMinTestDelay(getContext());
        boolean suspect = suspectTunnel(_cfg.getTestStatus(), _cfg.getTunnelFailures(),
                                        _cfg.getSoftFailures());
        int scaled = baseRetestDelay(getSuccessRate(), suspect, minDelay);
        scaled = applyFailureBackoff(scaled, _cfg.getTunnelFailures(), minDelay);
        // Degraded mode: multiply delay by 2.  When the router has few
        // connected peers, test messages take longer to round-trip and
        // rapid retesting just saturates the queue.
        if (isDegraded()) {
            scaled *= 2;
        }
        // Tuner retest backoff: when the job queue is under pressure, slow
        // retesting of all tunnels to free test capacity for UNTESTED ones.
        // Applied after degraded mode so the two stack predictably.
        int tunerBackoff = Tuner.getTestRetestBackoff();
        if (tunerBackoff > 100) {
            scaled = scaled * tunerBackoff / 100;
        }
        // Adaptive frequency: a high rolling average duration means tests are
        // slow, so retest less often to keep slow rounds from filling the queue.
        if (_pool.getAdaptiveAvgTestDuration() > 2000) {
            scaled += scaled / 2;
        }
        // Jitter before the cap, so the cap is the maximum. It was added after,
        // which let the "maximum" run a third over itself.
        int jitter = getContext().random().nextInt(Math.max(1, scaled / 3));
        scaled = Math.min(scaled + jitter, getMaxTestDelay(getContext()) * 2);
        long minGap = getContext().getProperty("tunnel.test.minRetestGap", MIN_RETEST_GAP_MS);
        return applyMinRetestGap(scaled, minGap, _cfg.needsExpeditedTest() || suspect);
    }

    /**
     * <p>Returns the recent test success rate for this pool.
     *
     * @return the success fraction
     */
    private float getSuccessRate() {
        return _successWindow.rate();
    }

    /**
     * <p>Clears session tags used in the current test to avoid leaks.
     * Consolidated cleanup logic to reduce code duplication.
     */
    private void clearTestTags() {
        if (_encryptTag != null) {
            SessionKeyManager skm = getSessionKeyManager();
            if (skm != null) {
                skm.consumeTag(_encryptTag);
            }
            _encryptTag = null;
        }
        if (_ratchetEncryptTag != null) {
            RatchetSKM rskm = getRatchetKeyManager();
            if (rskm != null) {
                rskm.consumeTag(_ratchetEncryptTag);
            }
            _ratchetEncryptTag = null;
        }
    }

    /**
     * <p>Records a successful round trip and its time.
     *
     * @param ms the round trip time
     * @param tunnel the tunnel that carried the reply
     */
    private void noteSuccess(long ms, TunnelInfo tunnel) {
        if (tunnel != null) {
            for (int i = 0; i < tunnel.getLength(); i++) {
                getContext().profileManager().tunnelTestSucceeded(tunnel.getPeer(i), ms);
            }
        }
    }


    /**
     * <p>The rolling window of recent test results the success rate is read from.
     * A nested class rather than three fields, because the count is derived
     * state and only stays consistent if the three updates are one step — see
     * {@link SuccessWindow}.
     */
    private final SuccessWindow _successWindow = new SuccessWindow(SUCCESS_HISTORY_SIZE);

    /**
     * <p>The recent test results the pool's success rate is computed from: a ring
     * buffer of the last {@code size} rounds plus the successes among them.
     * <p>
     * The count is derived state — it must always equal the number of
     * {@code true} entries in the buffer — so reading the entry being pushed
     * out, writing the new one and adjusting the count have to happen together.
     * Two different completion jobs reach this from different job-queue
     * threads: the reply job and the timeout job each claim their round and
     * then release the claim <em>before</em> recording, so a late reply to an
     * earlier round records while the next round is already under way. Left
     * unsynchronized, a lost increment or decrement left the count and the
     * buffer disagreeing for the rest of the tunnel's life, and
     * {@link TestJob#getDelay()} retested it on a rate it had never earned.
     *
     * @since 0.9.72+
     */
    static final class SuccessWindow {

        /** <p>The results, oldest at the write index once the buffer is full. */
        private final boolean[] _history;

        /** <p>Position the next result is written to. */
        private int _index;

        /** <p>How many of the buffered results are successes. */
        private int _count;

        /**
         * <p>Start with an empty window.
         *
         * @param size how many results the window keeps
         */
        SuccessWindow(int size) {
            _history = new boolean[size];
        }

        /**
         * <p>Record one round's result, dropping the oldest result the window
         * still holds.
         *
         * @param success true if the round passed
         */
        synchronized void record(boolean success) {
            if (_history[_index]) {_count--;}
            if (success) {_count++;}
            _history[_index] = success;
            _index = (_index + 1) % _history.length;
        }

        /**
         * <p>The fraction of the window that passed, or the neutral rate while
         * nothing has been recorded, so an untested tunnel is neither trusted
         * nor condemned.
         *
         * @return the success fraction, from 0 to 1
         */
        synchronized float rate() {
            if (_count == 0) {return DEFAULT_SUCCESS_RATE;}
            return (float) _count / _history.length;
        }

        /**
         * <p>How many of the buffered results are successes.
         *
         * @return the success count, from 0 to the window size
         */
        synchronized int successes() {
            return _count;
        }
    }

    /**
     * <p>Base removal bar for data-carrying and client/exploratory tunnels.
     * Under degraded mode (low build success), allow more consecutive failures
     * before removal so pool churn does not waste scarce build capacity.
     * @param degraded true while the pool's build success is low, raising the base bar from 3 to 5
     * @return the base max consecutive failures before removal
     * @since 0.9.71+
     */
    static int baseRemovalThreshold(boolean degraded) {
        return degraded ? 5 : 3;
    }

    /**
     * <p>Raise the removal bar when the pool is nearly empty so a burst of
     * concurrent test failures cannot cascade the last tunnels out before
     * replacements finish building.  Thin pools (remaining ≤ 2) get +2
     * extra failures of grace.
     *
     * @param base the base threshold from {@link #baseRemovalThreshold}
     * @param remainingTunnels tunnels still in the pool after this removal
     * @return the effective max consecutive failures before removal
     * @since 0.9.71+
     */
    static int removalThreshold(int base, int remainingTunnels) {
        if (remainingTunnels <= 2) {
            return base + 2;
        }
        return base;
    }

    /**
     * <p>Extra failed rounds a data-carrying tunnel is allowed before it is
     * dropped, when nothing but the test round itself says the tunnel is bad.
     * <p>A test round is a composite of the tunnel under test and the reply leg
     * it was answered through, and one reply partner cannot tell those apart.
     * A tunnel that has delivered real traffic <em>lately</em> has proven its
     * own leg in production, so dropping it at the ordinary bar condemns it on
     * evidence that is about the reply path as likely as about it.
     * <p>Two rounds, not unlimited: the failure count still climbs, so a
     * genuinely dead tunnel is dropped a little later rather than never.
     * @since 0.9.72+
     */
    static final int UNCORROBORATED_DROP_GRACE = 2;

    /**
     * <p>The consecutive-failure count past which a verified-traffic tunnel is
     * dropped. A drop held for the grace gets
     * {@link #UNCORROBORATED_DROP_GRACE} more rounds, because the evidence
     * against the tunnel is indistinguishable from a broken reply path.
     *
     * @param threshold the pool bar from {@link #removalThreshold}
     * @param held true when the uncorroborated grace applies
     * @return the failure count that must be exceeded to drop the tunnel
     * @since 0.9.72+
     */
    static int dataCarryingDropAt(int threshold, boolean held) {
        return held ? threshold + UNCORROBORATED_DROP_GRACE : threshold;
    }

    /**
     * <p>Whether a verified-traffic tunnel's drop is held for the extra rounds.
     * <p>The grace is for the one case where the tunnel's own leg is known
     * good right now: it carried production traffic inside the trust window,
     * and nothing independent says the tunnel is bad. A second partner that
     * also failed rules out one bad reply path; a far endpoint known
     * unreachable is a data-path fault the tunnel owns outright.
     * <p>Stale proof does not earn the grace. In the hour before a stalled
     * download, every one of the 18 tunnels dropped from this branch had last
     * carried traffic 9 to 12 minutes ago, against a 30-second trust window -
     * they were dropped <em>because</em> their proof had gone stale, and a
     * 12-minute-old delivery is not a working tunnel to protect.
     *
     * @param confirmedByOtherPartner true when a round through another partner
     *                                also failed
     * @param farEndUnreachable true when the tunnel's far endpoint is known
     *                          unreachable
     * @param recentTrafficProof true when the tunnel carried production
     *                           traffic inside the trust window
     * @return true to hold the drop for {@link #UNCORROBORATED_DROP_GRACE}
     * @since 0.9.72+
     */
    static boolean holdDataCarryingDrop(boolean confirmedByOtherPartner,
                                        boolean farEndUnreachable,
                                        boolean recentTrafficProof) {
        return recentTrafficProof && !confirmedByOtherPartner && !farEndUnreachable;
    }

    /**
     * <p>The WARN line for a verified-traffic tunnel that passed the pool's
     * removal bar but is held back by the uncorroborated-failure grace.
     * <p>Without this line the hold is invisible: the tunnel stays in the pool,
     * the failures keep climbing, and the only thing in the log is the eventual
     * drop - which reads as though the pool kept a dead tunnel for no reason.
     * Both bars are printed because the difference between them is the whole
     * message: the pool bar was passed, the evidence was not enough.
     *
     * @param tunnel the tunnel being kept, as its short description
     * @param failures consecutive test failures it now has
     * @param threshold the pool's own removal bar, already passed
     * @param dropAt the higher bar the uncorroborated failures are held to
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String dataTrustHeldLine(String tunnel, int failures, int threshold, int dropAt) {
        List<String> segs = new ArrayList<>(4);
        segs.add(tunnel);
        segs.add("Failures: " + failures);
        segs.add("Pool bar: " + threshold);
        segs.add("Drop at: " + dropAt);
        return Log.packRow("Tunnel test failed -> Keeping a verified-traffic tunnel, " +
                           "no independent evidence", segs);
    }

    /**
     * <p>The row for a failed test on a tunnel whose own traffic was weighed as proof,
     * with the traffic measurements beside the decision.
     * <p>Two sites wrote this by hand as the finding plus two hand-broken continuation
     * lines, so each spent three rendered lines and the middle one carried a single
     * tunnel name.
     *
     * @param finding what the router decided, written to follow the arrow, never null
     * @param tunnel the tunnel that failed, as its short description
     * @param verified bytes verified as transferred on this tunnel, in bytes
     * @param transferAge how long since the tunnel last carried anything, already
     *                    formatted with its unit
     * @param proof the segment naming which leg the traffic proof came from, from
     *              {@link #proofSourceSegment(boolean)}; empty when the tunnel supplied it
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String trafficProofRow(String finding, String tunnel, long verified,
                                  String transferAge, String proof) {
        List<String> segs = new ArrayList<>(4);
        segs.add(tunnel);
        segs.add("Verified: " + verified + " bytes");
        segs.add("Last transfer: " + transferAge + " ago");
        if (proof != null && !proof.isEmpty()) {segs.add(proof);}
        return Log.packRow("Tunnel test failed -> " + finding, segs);
    }

    /**
     * <p>The row for a retest put back on the queue because the job queue is behind.
     * <p>The tunnel is a segment rather than part of the sentence: at the 32-character
     * nickname cap the tunnel's own name is 65 characters, so a head that named it
     * inline reached 105 columns before any measurement was added - past the page on
     * its own.
     *
     * @param tunnel the pool whose retest is deferred, as its short description
     * @param lag how far behind the job queue is, already formatted with its unit
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String queueLagRow(String tunnel, String lag) {
        return Log.packRow("Deferring a test -> Job queue lagging", "Lag: " + lag, tunnel);
    }

    /**
     * <p>The row for a retest given up on because the opposite direction has no tunnel
     * to answer it. The tunnel is a segment for the same reason as
     * {@link #queueLagRow(String, String)}.
     *
     * @param direction the direction that has no tunnel, in words
     * @param tunnel the pool whose retest is deferred, as its short description
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String noPartnerDeferralRow(String direction, String tunnel) {
        return Log.packRow("Deferring a test -> No " + direction + " tunnel", tunnel);
    }

    /**
     * <p>Whether an ASAP retest should be deferred because the pool is thin
     * and the tunnel already has failures.  Scheduling ASAP retries for a
     * failing tunnel while the pool has ≤ 2 remaining tunnels competes
     * with replacement builds and risks cascading the last survivors out.
     * <p>A tunnel that is carrying real traffic is exempt. There the ASAP
     * round is the recovery path, not a competitor: a passing test puts a
     * working tunnel back in service, which is cheaper than a build, and the
     * traffic says the tunnel is probably fine and the condemnation came from
     * the send path. Measured on a live router, every condemnation in the
     * window came from sends, not from a test.
     *
     * @param remainingTunnels tunnels still in the pool
     * @param failures consecutive test failures for this tunnel
     * @param carriesTraffic true when the tunnel has carried verified traffic
     *                       inside {@link #RECENT_TRAFFIC_MS}
     * @return true when the retest should use the normal (non-ASAP) delay
     * @since 0.9.71+
     */
    static boolean shouldDeferFailingRetest(int remainingTunnels, int failures, boolean carriesTraffic) {
        return remainingTunnels <= 2 && failures > 0 && !carriesTraffic;
    }

    /**
     * <p>Whether a retest of a GOOD tunnel carrying recent real traffic must
     * wait for a free test slot.  The defer exists so retests of busy tunnels
     * do not queue ahead of first tests of untested ones when the test
     * subsystem is saturated — it is not there to keep a busy tunnel
     * unverified.  A round is what produces the latency sample the console
     * shows on /tunnels, and a GOOD tunnel that never gets a round shows
     * nothing there, so with any in-flight slot spare the round runs.  It
     * waits only when every slot is taken.  Untested and failing tunnels are
     * never subject to this defer and keep their priority either way.
     *
     * @param lastTraffic ms timestamp of the tunnel's last real traffic,
     *                    or &lt;= 0 when it has carried none
     * @param now current time in ms
     * @param status the tunnel's current test status
     * @param inFlight tests currently dispatched to the network (all pools)
     * @param maxConcurrent configured in-flight cap
     * @return true when the retest should wait for a free test slot
     * @since 0.9.71+
     */
    static boolean shouldDeferActiveGoodTunnel(long lastTraffic, long now, TunnelTestStatus status,
                                               int inFlight, int maxConcurrent) {
        if (lastTraffic <= 0 || now - lastTraffic >= TRAFFIC_DEFER_MS) return false;
        if (status != TunnelTestStatus.GOOD) return false;
        return inFlight >= maxConcurrent;
    }

    /**
     * <p>What one traffic-defer check decides, including the case the budget ends.
     *
     * @since 0.9.72+
     */
    enum TrafficDeferDecision {
        /** <p>Every in-flight slot is taken — wait and re-check later. */
        DEFER,
        /** <p>A slot is free, or there is no traffic to wait out — run the round. */
        RUN,
        /** <p>Run the round anyway — the defer budget is spent. */
        RUN_BUDGET_SPENT
    }

    /**
     * <p>Pure decision: the next step of the traffic defer, given how many rounds
     * this tunnel has already waited.
     * <p>
     * The slot test is {@link #shouldDeferActiveGoodTunnel}; this adds
     * the bound that makes it
     * terminate. {@link TrafficDeferDecision#RUN_BUDGET_SPENT} is distinguished
     * from {@link TrafficDeferDecision#RUN}
     * so the rounds that ran despite a busy tunnel can be counted — without it
     * the budget's effect is invisible, and the defer looked like a policy that
     * simply never ended.
     *
     * @param lastTraffic ms timestamp of the tunnel's last real traffic, or
     *                    &lt;= 0 when it has carried none
     * @param now current time in ms
     * @param status the tunnel's current test status
     * @param inFlight tests currently dispatched to the network (all pools)
     * @param maxConcurrent configured in-flight cap
     * @param deferrals traffic-defer rounds already spent on this tunnel
     * @return the decision for this round
     * @since 0.9.72+
     */
    static TrafficDeferDecision trafficDeferDecision(long lastTraffic, long now,
                                                     TunnelTestStatus status,
                                                     int inFlight, int maxConcurrent,
                                                     int deferrals) {
        if (!shouldDeferActiveGoodTunnel(lastTraffic, now, status, inFlight, maxConcurrent)) {
            return TrafficDeferDecision.RUN;
        }
        return deferrals >= MAX_TRAFFIC_DEFERRALS ? TrafficDeferDecision.RUN_BUDGET_SPENT
                                                  : TrafficDeferDecision.DEFER;
    }

    /**
     * <p>Delay for a retest that was held back because its tunnel is busy:
     * the time left in the traffic window, clamped to
     * [{@link #EBB_RETRY_FLOOR_MS}, {@link #ACTIVE_GOOD_EBB_RETRY_MS}], or
     * the normal retest delay when there is nothing left to wait for.
     * <p>Unclamped, the remaining window is up to
     * {@link #TRAFFIC_DEFER_MS}, which is long enough for the tunnel to
     * expire out from under the retest chain — scheduleRetest() refuses a
     * delay it cannot fit before expiration and drops the test entirely.
     * Clamping turns the wait into a short poll: come back while the
     * tunnel is still alive, re-check contention, and run as soon as it
     * has ebbed.
     *
     * @param remainingDeferMs ms left in the traffic window; &lt;= 0 when none
     * @param normalDelayMs the delay to use when nothing is being waited out
     * @return the delay in ms, never negative
     * @since 0.9.71+
     */
    static long activeGoodDeferDelay(long remainingDeferMs, long normalDelayMs) {
        if (remainingDeferMs <= 0) {
            return normalDelayMs;
        }
        return Math.min(Math.max(remainingDeferMs, EBB_RETRY_FLOOR_MS), ACTIVE_GOOD_EBB_RETRY_MS);
    }

    /**
     * <p>Whether a failed round should be deferred instead of charged to the
     * tunnel under test, because the partner tunnel — the one the round was
     * actually routed through — is itself suspect.
     * <p>A test of an inbound tunnel is sent out through an outbound partner
     * and answered back down the tunnel under test. A test of an outbound
     * tunnel is the mirror image.  The round therefore fails for two
     * independent reasons and the failure is charged to only one of them.
     * When the partner is a stub, already marked failing, or borrowed from
     * the exploratory pool because the paired pool had nothing, the round is
     * evidence about the partner pool — counting it here cascades one
     * degraded pool's failures into the other.  The tunnel under test is not
     * left immune: the defer runs through
     * {@link #deferForMissingPartner(TunnelPool, String)}, which kicks the
     * paired pool to rebuild and eventually fails the tunnel if it never
     * recovers, and data-phase send failures still report independently of
     * any test.
     * <p>A null partner defers: with no reply leg at all there was no reply
     * for any reason, so the round is no evidence about the tunnel.
     *
     * @param partner the tunnel the round was routed through, may be null
     * @param partnerFallback true when the partner came from the exploratory
     *                        pool because the paired pool could not supply one
     * @return true to defer the round rather than count the failure
     * @since 0.9.71+
     */
    static boolean shouldDeferForPartner(TunnelInfo partner, boolean partnerFallback) {
        // A missing partner is the strongest possible evidence that the round
        // says nothing about the tunnel under test: the reply leg never
        // existed, so there was no reply for any reason. Charging it here
        // condemned healthy tunnels whenever the paired pool was momentarily
        // empty — and because the partner leg is a stub, a missing partner is
        // strictly worse evidence than a broken one. Defer, and let the bounded
        // MAX_PARTNER_DEFERRALS budget eventually charge the tunnel if the
        // partner never comes back, so this cannot livelock.
        if (partner == null) {return true;}
        if (partner.getLength() <= 1) {return true;}
        if (partner.getTunnelFailed()) {return true;}
        if (partner.getTestStatus().isUnusable()) {return true;}
        return partnerFallback;
    }

    /**
     * <p>How many tunnels the paired pool could still carry traffic with, 0 when
     * there is no paired pool at all.
     * <p>A missing paired pool reads as short: with nothing to route a test
     * through, a failed round says nothing about the tunnel under test, and
     * {@link #deferForMissingPartner(TunnelPool, String)} still bounds the
     * deferral, so this cannot park a dead tunnel forever.
     *
     * @return usable tunnels in the paired pool, never negative
     * @since 0.9.72+
     */
    private int pairedPoolTunnels() {
        TunnelPool paired = _pool.getPairedPool();
        return paired != null ? paired.countUsableTunnels() : 0;
    }

    /**
     * <p>Whether a suspect-partner round is charged to the tunnel under test.
     * <p>Two conditions, because the budget alone is not enough. The budget
     * answers "has this tunnel hidden behind a bad partner long enough" - it
     * presumes the paired pool is fit to supply a good partner and the round
     * failed anyway. When that pool is itself short of tunnels, the round had
     * no fair partner to begin with, and charging shrinks the pool that has to
     * recover. Withholding the charge is still bounded: the deferral runs
     * through {@link #deferForMissingPartner(TunnelPool, String)}, whose
     * paired-pool kick and post-kick budgets fail the tunnel if the paired
     * pool never comes back.
     *
     * @param budgetSpent true when the deferral budget was exhausted by this round
     * @param pairedPoolShort true when the paired pool cannot supply a partner
     * @return true to charge the tunnel with this round
     * @since 0.9.72+
     */
    static boolean chargePartnerRound(boolean budgetSpent, boolean pairedPoolShort) {
        return budgetSpent && !pairedPoolShort;
    }

    /**
     * <p>Which stat event a suspect-partner round produced: {@code PartnerCharged}
     * counted against the tunnel, {@code PartnerSuspect} deferred while the
     * defer budget lasts, or {@code PartnerPairedShort} deferred past the
     * budget because the paired pool was too short to have supplied a fair
     * partner.
     * <p>Kept as a pure classification so the three cannot drift apart and the
     * boundaries are testable without a running pool. The last pair is the
     * measurement that matters: {@code PartnerPairedShort} against
     * {@code PartnerCharged} says whether a pool is losing tunnels to its own
     * broken reply path or to tunnels that are genuinely dead.
     *
     * @param charge true when {@link #chargePartnerRound} charged this round
     * @param pairedPoolShort true when the paired pool cannot supply a partner
     * @return the event name, never null
     * @since 0.9.72+
     */
    static String partnerVerdict(boolean charge, boolean pairedPoolShort) {
        return charge ? "PartnerCharged" :
               (pairedPoolShort ? "PartnerPairedShort" : "PartnerSuspect");
    }

    /**
     * <p>How a partner tunnel is named in the deferral logging: its gateway in
     * brackets, or the word {@code none} when the round had no partner at all.
     * <p>Split out so the two partner lines cannot disagree about what a
     * missing partner looks like, and so the bracketing stays a single
     * greppable form. The hash is the six-character Base64 a router is printed
     * as - the console linkifier reads an eight-character Base32 token as a
     * lease set - and our own gateway, which is the case for every outbound
     * partner, is written as {@code [Us]}.
     *
     * @param partner the tunnel the round was routed through, may be null
     * @param us this router's own hash, may be null
     * @return the tag to print, never null
     * @since 0.9.72+
     */
    static String partnerTag(TunnelInfo partner, Hash us) {
        return partner != null ? PeerLogFormatter.routerHashTag(partner.getGateway(), us) :
                                 PeerLogFormatter.NONE;
    }

    /**
     * <p>The WARN line for a round excused because the partner leg was not usable.
     * <p>Written at WARN, not INFO: the failure it prevents is logged at WARN
     * ("Kept for the LeaseSet cycle"), so at the default level a pool that
     * defers every round shows only the consequences and never the reason, and
     * the two possible diagnoses - dead tunnels, or a dead reply path - look
     * identical. The deferral count carries its budget so a reader can see how
     * close the round is to being charged anyway.
     *
     * @param partnerTag the partner's gateway tag from {@link #partnerTag}
     * @param fromExploratory true when the partner was borrowed from the
     *                        exploratory pool because the paired pool had none
     * @param deferrals deferrals so far, including this one, always below budget
     * @param budget the deferral budget from {@link #MAX_PARTNER_DEFERRALS}
     * @return the log line
     * @since 0.9.72+
     */
    static String partnerSuspectLine(String partnerTag, boolean fromExploratory, int deferrals,
                                     int budget) {
        return "Tunnel test failed -> Partner leg not usable, deferring the round" +
               "\n* Partner gateway: " + partnerTag +
               (fromExploratory ? " * Partner source: Exploratory pool" : "") +
               " * Deferrals: " + deferrals + " of " + budget;
    }

    /**
     * <p>The WARN line for a round that was charged to the tunnel even though its
     * partner leg was not usable, because the deferral budget ran out.
     * <p>This is the only line that says a failure was <em>not</em> excused on
     * partner evidence. Without it, a pool that condemns its own tunnels on
     * reply-path evidence is indistinguishable in the log from one whose
     * tunnels are genuinely dead - which is the difference between rebuilding
     * the paired pool and replacing every tunnel in this one.
     *
     * @param partnerTag the partner's gateway tag from {@link #partnerTag}
     * @param budget the deferral budget that was spent, from
     *               {@link #MAX_PARTNER_DEFERRALS}
     * @return the log line
     * @since 0.9.72+
     */
    static String partnerChargedLine(String partnerTag, int budget) {
        return "Tunnel test failed -> Charging the tunnel after " + budget +
               " rounds through an unusable partner" +
               "\n* Partner gateway: " + partnerTag;
    }

    /**
     * <p>The WARN line for a round whose charge was withheld because the paired
     * pool was too short to have supplied a fair partner, even though the
     * defer budget was already spent.
     * <p>This is the line that names the feedback loop: the pool under test is
     * losing tunnels to failures routed through a paired pool that is itself
     * down to one or two tunnels. Without it a withheld charge is invisible,
     * and the pool looks like it is failing tests for no reason at all.
     *
     * @param partnerTag the partner's gateway tag from {@link #partnerTag}
     * @param usable tunnels the paired pool could carry traffic with
     * @param minimum the usable count from {@link #MIN_PAIRED_POOL_TUNNELS} the
     *                paired pool has to reach before a charge is fair
     * @param deferrals deferrals so far, including this one, past the budget
     * @return the log line
     * @since 0.9.72+
     */
    static String partnerShortLine(String partnerTag, int usable, int minimum, int deferrals) {
        return "Tunnel test failed -> Paired pool too short to test through, withholding the charge" +
               "\n* Partner gateway: " + partnerTag +
               " * Paired pool tunnels: " + usable + " * Minimum: " + minimum +
               " * Rounds deferred: " + deferrals;
    }

    /**
     * <p>Defer a round because the same reply partner was already blamed for a
     * recent failure, and kick the reply pool so the side that is actually
     * degraded is the side that rebuilds.  Bounded by
     * {@link #MAX_REPLY_PARTNER_DEFERRALS}: once spent the caller falls
     * through and charges the tunnel, so a reply path that never recovers
     * cannot shield a dead tunnel indefinitely.
     * <p>Split out of {@link #testFailed}, which is already well past the
     * complexity budget, so this does not add to it.
     *
     * @return true when the round was deferred
     * @since 0.9.71+
     */
    private boolean deferForImplicatedReplyPartner() {
        if (_cfg.getReplyPartnerDeferrals() >= MAX_REPLY_PARTNER_DEFERRALS) {return false;}
        if (replyPartnerFailureRate(replyPartnerMemory(_cfg.isInbound()), _replyTunnel)
            < IMPLICATED_REPLY_PARTNER_RATE) {
            return false;
        }
        int replyDeferrals = _cfg.bumpReplyPartnerDeferrals();
        if (_log.shouldWarn()) {
            _log.warn("Tunnel Test failed -> Reply partner " + _replyTunnel +
                      " already implicated in a recent failure \n* Deferring test of " + _cfg +
                      " (" + replyDeferrals + "/" + MAX_REPLY_PARTNER_DEFERRALS + ")");
        }
        deferForMissingPartner(_pool.getPairedPool(),
                               _cfg.isInbound() ? "Outbound" : "Inbound");
        return true;
    }

    /**
     * <p>Record blame evidence when a tunnel test fails and our own next hop has no session.
     * <p>A tunnel test is an onion: the message traverses every hop and any hop that
     * cannot forward drops it silently, so the round trip reports only "somewhere
     * between us and the far end". The single hop we can name is the peer we send
     * through, and only when we hold no session to it is the fault local rather than
     * beyond us. Anything else stays unattributed -- blaming a peer for a failure we
     * cannot place on it is how a good peer ends up ghosted.
     * <p>Uses {@link BuildRequestor#getBuildRequestPeer} rather than a fixed index:
     * the peer we send through is {@code getPeer(0)} inbound but {@code getPeer(1)}
     * outbound, where {@code getPeer(0)} is the gateway we are trying to reach.
     * Checking the wrong index would blame a peer we never contacted.
     * <p>Records the observation only. It does not fail the tunnel early -- the
     * failure path owns that decision and its threshold -- and it does not penalise
     * the peer, because one missed session is indistinguishable from a peer
     * restarting, and a single such event must not remove a peer that is otherwise
     * serving us.
     *
     * @since 0.9.71+
     */
    private void noteLocalHopAttribution() {
        Hash localHop = BuildRequestor.getBuildRequestPeer(_cfg);
        if (localHop == null) {return;}
        if (getContext().commSystem().isEstablished(localHop)) {return;}
        getContext().statManager().addRateData("tunnel.testFailedLocalHopUnreachable", 1);
        if (_log.shouldDebug())
            _log.debug("Tunnel test failed with no session to local hop [" +
                       localHop.toShortBase64() + "] -> " + _cfg);
    }

    /**
     * <p>Charge the hop we sent the test round through with the round that failed.
     * <p>The test cycle has always credited the hops of a round that came back
     * and charged nobody for one that did not, so a peer's test record is only
     * the rounds that answered: a peer that silently eats our rounds accrues
     * nothing against it while the peers that answer keep lowering their test
     * RTT, and the selection gate reading that RTT cannot see the difference.
     * <p>This is the charge, not the penalty. It counts, and nothing acts on
     * the count yet — the hop we sent through is the only hop a failed round
     * can name, and any deeper hop of the onion may have dropped it instead, so
     * the count is an upper bound on the peer's share. A demotion rule built on
     * it needs the count measured first.
     * <p>Attributed the way a build timeout is, to {@link
     * BuildRequestor#getBuildRequestPeer} — the hop we hand the message to,
     * {@code getPeer(0)} inbound and {@code getPeer(1)} outbound. Using a fixed
     * index would charge a peer we never contacted.
     *
     * @since 0.9.72+
     */
    private void noteHopTestFailure() {
        Hash hop = BuildRequestor.getBuildRequestPeer(_cfg);
        if (hop == null) {return;}
        getContext().profileManager().tunnelTestFailed(hop);
        TunnelPoolManager mgr = poolManager();
        if (mgr != null) {mgr.creditTestFailedHop(hop);}
    }

    /**
     * <p>The tally key for a failed round: the direction of the tunnel under test,
     * then the pool's own name.
     * <p>The direction is part of the key, not a separate tally, because the two
     * directions fail at different rates and a merged count cannot say which side is
     * broken. The pool's {@code toString()} is the operator's nickname for the pool
     * ("Client pool skank.i2p"), so the row carries no hash of ours.
     *
     * @param pool the pool owning the tunnel under test, may be null
     * @param cfg the tunnel under test, may be null
     * @return "in &lt;pool&gt;" or "out &lt;pool&gt;"
     * @since 0.9.72+
     */
    static String testFailurePoolKey(TunnelPool pool, PooledTunnelCreatorConfig cfg) {
        return (cfg != null && cfg.isInbound() ? "in " : "out ") + pool;
    }

    /**
     * <p>The window a timed-out round ran under, from the deadline it was given and
     * the instant it was dispatched.
     * <p>Pure, and deliberately not the wall clock at detection:
     * {@code tunnel.testFailedTime} feeds the rule that sizes the failure window,
     * so a value that also carries how late the timeout job got to run sets the
     * window from the job queue's own delay. A negative gap means the clock
     * stepped backwards, and counts as no window.
     *
     * @param expirationMs when the round stopped being eligible for a reply
     *                     ({@link RoundToken#expiration})
     * @param startedMs when the round was dispatched
     * @return the window that round ran under, in ms, at least 0
     * @since 0.9.72+
     */
    static long testRoundDeadlineMs(long expirationMs, long startedMs) {
        return Math.max(0, expirationMs - startedMs);
    }

    /**
     * <p>How long past its deadline a round's timeout job actually ran.
     * <p>Pure. The registry's expire timer reschedules itself for the earliest
     * pending deadline, and the timeout is an ordinary job queue entry, so the
     * gap is timer plus queue: it says how late this router notices a dead
     * tunnel, and under load it is seconds.
     *
     * @param nowMs when the timeout job ran
     * @param expirationMs the round's reply deadline ({@link RoundToken#expiration})
     * @return the detection lag in ms, 0 when the job ran on time
     * @since 0.9.72+
     */
    static long testDetectionLagMs(long nowMs, long expirationMs) {
        return Math.max(0, nowMs - expirationMs);
    }

    /**
     * <p>Stat counting the test failures excused because the tunnel pair carried
     * the data the failing round said it did not - the shield working, and the
     * only count of how often it is used. Named here so the write site and
     * {@link #registerFailureAttributionStats(StatManager, long[])} cannot drift
     * apart: a write to a name nobody created is dropped without a trace.
     *
     * @since 0.9.72+
     */
    static final String STAT_FAILED_PAIR_TRUST = "tunnel.testFailedPairTrust";

    /**
     * <p>Declare the three stats that separate what a failed round actually measured.
     * <p>{@code tunnel.testFailedTime} holds two populations at once: rounds that
     * never answered, whose duration is the deadline they missed, and rounds
     * answered after the window closed, whose duration is a real round trip. Read
     * live on 2026-11-27 the aggregate averaged 4,820ms against a 3,001ms window
     * in force, and nothing in the aggregate says which population produced the
     * difference. The late-reply sample is the only failure duration carrying a
     * network latency, and the detection lag says how late a dead tunnel is
     * noticed, so each is counted on its own.
     *
     * @param stats the context's stat manager, never null
     * @param periods the rate periods to record on, never null
     * @since 0.9.72+
     */
    static void registerFailureAttributionStats(StatManager stats, long[] periods) {
        stats.createRequiredRateStat("tunnel.testFailedLateReplyTime",
                "Time to answer a tunnel test after the window closed (ms)",
                "Tunnels", periods);
        stats.createRequiredRateStat("tunnel.testTimeoutDetectionLag",
                "Delay between a tunnel test deadline and its timeout job running (ms)",
                "Tunnels", periods);
        stats.createRequiredRateStat(STAT_FAILED_PAIR_TRUST,
                "Tunnel tests excused because the pair carried the data instead",
                "Tunnels", periods);
    }

    /**
     * <p>Handles a test that timed out or failed: record the failure, defer the
     * round or mark the tunnel through the pool, and schedule the next test.
     *
     * @param timeToFail ms spent before the failure was noticed
     * @param replyArrived true when the far end answered late, making the
     *                     duration a measured latency; false when the round was
     *                     timed out, making it the deadline it missed
     */
    private void testFailed(long timeToFail, boolean replyArrived) {
        if (_pool == null || !_pool.isAlive()) {
            cleanupTunnelTracking();
            decrementIfCounted();
            return;
        }
        // Attribution belongs on the failure path, not on every round: a passing
        // test says nothing about the local hop, and counting it there would report
        // an unreachable hop for tunnels that are working.
        noteLocalHopAttribution();
        updateTestDuration(timeToFail, replyArrived);
        // The verdict is kept, not just counted: a far endpoint known
        // unreachable is a fault the tunnel owns, and it is what lets a tunnel
        // that is carrying traffic be dropped on a test failure alone.
        String farEndEvent = probeFarEndpoint(_cfg);
        boolean farEndUnreachable = "FarEndUnreachable".equals(farEndEvent);

        // Which leg a silent round belongs to. The far-end probe above can only
        // say the peer at the end of the sending tunnel was still reachable, and
        // live on 2026-12-23 that is all it said for every one of 643 failed
        // outbound rounds - 0 named the endpoint unreachable. These verdicts
        // cover the rest of the round trip, and a row is written only when one of
        // them actually explains the silence, so the rows stay findings rather
        // than a second copy of the failure rate.
        String[] legs = probeRoundLegs(getContext().clock().now());
        if (_log.shouldInfo()) {
            String why = legFaultWords(legs[0], legs[1]);
            if (why != null) {
                _log.info(_pool + " -> Tunnel test got no reply"
                          + "\n* Reason: " + why + " * Round: #" + _testId
                          + " * Window: " + DataHelper.formatDuration(timeToFail)
                          + "\n* Sent through: " + tunnelLabel(_outTunnel) +
                          " * Lifetime: " + legLifetimeWords(_outTunnel)
                          + "\n* Reply leg: " + tunnelLabel(_replyTunnel) +
                          " * Lifetime: " + legLifetimeWords(_replyTunnel));
            }
        }

        // Reply-path protection: the partner tunnel is the one the round was
        // actually routed through, not the tunnel under test.  A round that
        // fails because the partner is 0-hop, already marked failing, or
        // borrowed from the exploratory pool is evidence about the partner
        // pool, not about this tunnel — charge it here and a degraded paired
        // pool cascades failures into this one.  Routing the defer through
        // deferForMissingPartner() gives it the same bounded budget as a
        // missing partner: kick the paired pool to rebuild, and only fail the
        // tunnel once that budget is spent.
        TunnelInfo partner = _cfg.isInbound() ? _outTunnel : _replyTunnel;
        if (shouldDeferForPartner(partner, _partnerFallback)) {
            int pairedTunnels = pairedPoolTunnels();
            boolean shortPaired = pairedTunnels < MIN_PAIRED_POOL_TUNNELS;
            int partnerDeferrals = _cfg.bumpPartnerDeferrals();
            // Charging needs both the spent budget and a paired pool that was
            // fit to supply a fair partner. The ratio of these counters is the
            // answer to whether the pool is losing its own tunnels or losing
            // the reply path they are tested through.
            boolean charge = chargePartnerRound(partnerDeferrals >= MAX_PARTNER_DEFERRALS,
                                                shortPaired);
            getContext().statManager().addRateData(
                directionStat(_cfg.isInbound(), partnerVerdict(charge, shortPaired)), 1);
            if (charge) {
                _cfg.clearPartnerDeferrals();
                _log.warnThrottled("testPartnerSuspectCharged",
                                   partnerChargedLine(partnerTag(partner, getContext().routerHash()),
                                                      MAX_PARTNER_DEFERRALS));
            } else {
                if (shortPaired) {
                    _log.warnThrottled("testPartnerPairedShort",
                                       partnerShortLine(partnerTag(partner, getContext().routerHash()), pairedTunnels,
                                                        MIN_PAIRED_POOL_TUNNELS, partnerDeferrals));
                } else {
                    _log.warnThrottled("testPartnerSuspect",
                                       partnerSuspectLine(partnerTag(partner, getContext().routerHash()), _partnerFallback,
                                                          partnerDeferrals, MAX_PARTNER_DEFERRALS));
                }
                deferForMissingPartner(_pool.getPairedPool(),
                                       _cfg.isInbound() ? "Outbound" : "Inbound");
                return;
            }
        }

        // Reply-leg attribution.  The partner check above only catches a
        // partner that is known bad.  A partner that is nominally GOOD but has
        // already been blamed for a recent failed round is weaker evidence
        // still, and a round that fails through the same partner twice in a row
        // is more likely to be the reply path than the tunnel under test — the
        // two are indistinguishable from a single test bit.  Defer, and kick the
        // reply pool so the side that is actually degraded is the side that
        // rebuilds.  Bounded, and the tunnel is charged once the budget is
        // spent, so a bad reply path cannot shield a dead tunnel.
        if (deferForImplicatedReplyPartner()) {return;}

        // Confirm-before-charge.  A round has two independent failure sources:
        // the tunnel under test, and the partner leg the reply came back (or
        // failed to come back) through.  The partner checks above only catch a
        // partner that is *known* bad; a partner that is nominally GOOD but
        // whose reply was lost, slow, or dropped still gets charged to the
        // tunnel under test, and the error is one-directional — an inbound test
        // gets an independently selected partner for its outbound leg, while an
        // outbound test uses the tunnel under test itself.  So re-run the round
        // once against a *different* partner before charging anything: if that
        // passes, the first failure was the partner's, and the tunnel is not
        // penalised for it.  Bounded by a single confirmation per charge, and
        // skipped entirely when no different partner can be obtained, so this
        // can neither livelock nor mask a genuinely dead tunnel.
        boolean confirmedByOtherPartner = false;
        if (!_confirmPending) {
            if (beginConfirmationRound(partner)) {
                return;
            }
        } else {
            // The confirming round failed too, and through a different partner:
            // the tunnel itself is at fault, and that is the independent
            // evidence the data-carrying trust below needs before dropping it.
            confirmedByOtherPartner = true;
            getContext().statManager().addRateData(directionStat(_cfg.isInbound(), "ConfirmFailed"), 1);
        }
        _confirmPending = false;
        _excludedPartner = null;

        if (deferIfTooYoungToJudge()) {return;}

        // Record the failed round so getSuccessRate() reflects reality and
        // getDelay() retests a failing tunnel sooner rather than slower.
        _successWindow.record(false);

        // Charge the hop the round was sent through, at the point the round is
        // ours: the partner and reply-leg deferrals above have already returned
        // for rounds we decided belong to another pool, and charging a hop for
        // those is how an innocent peer gets a record it did not earn.
        noteHopTestFailure();
        TunnelPoolManager mgr = poolManager();
        if (mgr != null) {mgr.creditTestFailedPool(testFailurePoolKey(_pool, _cfg));}

        boolean isExploratory = _pool.getSettings().isExploratory();
        getContext().statManager().addRateData(
            isExploratory ? "tunnel.testExploratoryFailedTime" : "tunnel.testFailedTime",
            timeToFail);
        // Counted ahead of the inbound traffic exemption below, so this covers
        // every failure including the ones the exemption suppresses.
        recordDirectionStat(getContext().statManager(), _cfg.isInbound(), false);

        _cfg.clearExpeditedTest();

        // Data-verified trust: a tunnel that has recently carried production
        // traffic has proven its own leg in production.  A round trip is a
        // composite — it exercises the tunnel under test AND the partner leg
        // the reply came back through — so a test failure is only evidence
        // against the tunnel when the leg the tunnel is responsible for is
        // what broke.  Real traffic establishes that the tunnel's own leg
        // works; a failure alongside it therefore indicts the reply leg, which
        // belongs to a different tunnel, and charging the tunnel for it is a
        // misattribution.
        //
        // The argument is symmetric in direction, and was previously written as
        // if it were not.  For an INBOUND tunnel under test the reply comes
        // back down the tunnel under test, so verified inbound bytes prove that
        // leg works and a failure is an outbound reply-path false negative.
        // For an OUTBOUND tunnel under test the outgoing leg IS the tunnel
        // under test, so verified outbound bytes prove that leg works just as
        // well, and a failure is then evidence about the partner's reply leg.
        // The earlier comment claimed outbound verified bytes "prove nothing
        // about the reply path" — true, but the reply path is not the outbound
        // tunnel's responsibility, which is the whole point.  Reading the two
        // cases as asymmetric was what let outbound pools churn, since
        // exempting them was thought to risk shielding a dead tunnel: the
        // exemption only applies to tunnels that have *recently* delivered
        // production traffic, and a dead tunnel cannot do that.
        //
        // This trust is NOT unlimited.  A tunnel that keeps failing tests
        // despite recent traffic has a broken test reply path or is genuinely
        // degraded.  We allow a bounded number of exemptions before counting
        // failures normally, so a tunnel cannot coast indefinitely on stale
        // traffic.  The budget refills in
        // TunnelCreatorConfig.recordRealTraffic(), so it tracks proof rather
        // than draining once per tunnel lifetime, and it is only refilled from
        // the real delivery sites — the test round cannot grant it, since it
        // no longer stamps the last-transferred clock.
        long ownTrafficMs = _cfg.getLastRealTraffic();
        long pairTrafficMs = pairRealTrafficMs();
        long proofMs = proofClockMs(ownTrafficMs, pairTrafficMs);
        if (proofMs > 0) {
            getContext().statManager().addRateData(
                "tunnel.testFailedDataTrust", _cfg.getVerifiedBytesTransferred());
            long nowMs = System.currentTimeMillis();
            long staleMs = nowMs - proofMs;
            boolean recentProof = isRecentDataTransfer(proofMs, nowMs);
            String proofAge = DataHelper.formatDuration(staleMs);
            String proofSource = proofSourceSegment(proofFromPair(ownTrafficMs, pairTrafficMs));
            if (recentProof) {
                // Recently carried data — likely a reply-path false negative.
                // Allow 1 exemption per refill; once spent it counts as a
                // normal failure until the tunnel carries real traffic again,
                // which is what keeps a genuinely broken tunnel from becoming
                // immortal while a busy one stays shielded.
                int recentExemptions = _cfg.getRecentTestExemptions();
                // A busy pair refills the budget the way a busy tunnel does.
                // The outbound tunnel's own stamp cannot see a streaming
                // transfer, so without this the single exemption is spent and
                // the shield is gone for the rest of the tunnel's life even
                // while the pair moves megabytes a second.
                if (recentExemptions >= 1 &&
                    _cfg.refillExemptionsFromPairTraffic(pairTrafficMs)) {
                    recentExemptions = 0;
                    getContext().statManager().addRateData(STAT_FAILED_PAIR_TRUST, 1);
                }
                if (recentExemptions < 1) {
                    _cfg.incrementRecentTestExemptions();
                    // Routine on a busy tunnel — 1,476 of these in one 62-minute
                    // window, one per shielded test failure. What matters is the
                    // budget running out, and that stays an unthrottled WARN
                    // below.
                    if (_log.shouldDebug()) {
                        _log.debug(Log.packRow("Tunnel test failed -> Keeping the data-carrying tunnel",
                                               "Exemption: " + (recentExemptions + 1) + " of 1",
                                               _cfg.toShortString(),
                                               "Verified: " + _cfg.getVerifiedBytesTransferred() + " bytes",
                                               "Last transfer: " + DataHelper.formatDuration(staleMs) + " ago",
                                               proofSource));
                    }
                    if (!scheduleRetest(false)) {
                        cleanupTunnelTracking();
                        decrementIfCounted();
                    }
                    return;
                }
                // Exceeded recent-traffic exemption limit — count as failure
                if (_log.shouldWarn()) {
                    _log.warn(trafficProofRow("Recent traffic exemption exhausted, counting the failure",
                                              _cfg.toShortString(),
                                              _cfg.getVerifiedBytesTransferred(),
                                              proofAge, proofSource));
                }
            }
            // Stale data or exhausted exemptions — count failure toward the
            // mark that drops the tunnel out of selection.
            _cfg.incrementTestFailures();
            _cfg.setTestFailed();
            int currentFailures = _cfg.getTunnelFailures();
            int maxFailures = removalThreshold(baseRemovalThreshold(isDegraded()), _pool.size());
            // A tunnel whose own leg is proven by traffic it carried just now is
            // dropped only on evidence that is not another copy of this round: a
            // second partner that also failed, or a far endpoint known
            // unreachable. Stale proof earns nothing - see holdDataCarryingDrop.
            boolean held = holdDataCarryingDrop(confirmedByOtherPartner, farEndUnreachable,
                                                recentProof);
            int dropAt = dataCarryingDropAt(maxFailures, held);
            if (currentFailures > dropAt) {
                if (_log.shouldWarn()) {
                    _log.warn(trafficProofRow("Marking the tunnel failed after " +
                                              currentFailures + " consecutive failures",
                                              _cfg.toShortString(),
                                              _cfg.getVerifiedBytesTransferred(),
                                              proofAge, proofSource));
                }
                getContext().statManager().addRateData(
                    isExploratory ? "tunnel.testExploratoryFailedCompletelyTime" : "tunnel.testFailedCompletelyTime",
                    timeToFail);
                _cfg.tunnelFailedCompletely();
                _pool.tunnelFailed(_cfg);
                cleanupTunnelTracking();
                decrementIfCounted();
                return;
            }
            if (currentFailures > maxFailures) {
                getContext().statManager().addRateData(
                    directionStat(_cfg.isInbound(), "DataDropHeld"), 1);
                if (_log.shouldWarn()) {
                    _log.warn(dataTrustHeldLine(_cfg.toShortString(), currentFailures,
                                                maxFailures, dropAt));
                }
            }
            if (_log.shouldInfo()) {
                _log.info(keepDataCarryingLine(_cfg.toShortString(),
                                               _cfg.getVerifiedBytesTransferred(),
                                               currentFailures, maxFailures, staleMs, proofSource));
            }
            // Normal delay — don't monopolize the test slot with ASAP retries
            if (!scheduleRetest(false)) {
                cleanupTunnelTracking();
                decrementIfCounted();
            }
            return;
        }

        // Server pools (inbound, non-exploratory) must never lose tunnels
        // mid-lifecycle — they're referenced by the published LeaseSet.
        // Mark them FAILING/FAILED but keep them in the pool until the next
        // LeaseSet republish, when pruneNonGoodTunnels() will clean up
        // (only if enough GOOD tunnels exist to serve the replacement).
        // This prevents the LeaseSet from going empty and ensures smooth
        // tunnel replacement at republish time.
        boolean isServerPool = _pool.getSettings().isInbound() && !isExploratory;

        // Rounds whose partner looks broken were already deferred above, so
        // anything that reaches here is evidence about this tunnel: count it
        // against the tunnel under test.  The 3-strike mark (or the
        // server-pool keep-for-LS-cycle) takes it from there.
        if (isServerPool) {
            // Server pool: mark failed but keep the tunnel in the pool.
            // pruneNonGoodTunnels() handles removal at LS republish.
            // However, route through fail() when failures are high so the
            // zombie ceiling in fail() can trigger — otherwise
            // failures accumulate indefinitely via incrementalTestFailures()
            // without ever being checked, leaving a tunnel that is FAILED
            // but still counted toward the LeaseSet.  At >1 failures the
            // tunnel is clearly broken — route through fail() promptly so
            // the zombie ceiling trips and the tunnel stops being served,
            // and so ensureSufficientTunnelsNow() stages its replacement.
            _cfg.incrementTestFailures();
            _cfg.setTestFailed();
            _pool.notifyServerPoolTestFailed();
            int failures = _cfg.getTunnelFailures();
            if (failures > MAX_SERVER_POOL_TEST_FAILURES) {
                // Hard ceiling: too many consecutive failures — mark the
                // tunnel conclusively dead.  Without this, dead server pool
                // tunnels keep their slot indefinitely because
                // incrementTestFailures() holds them for the LeaseSet
                // republish cycle.  Peer lREgvu had 210 failures in 10
                // seconds and was never excluded from selection.
                if (_log.shouldWarn()) {
                    _log.warn(Log.packRow("Tunnel test failed -> Marking the server pool tunnel failed",
                                          "Consecutive failures: " + failures,
                                          _cfg.toShortString()));
                }
                _cfg.tunnelFailedCompletely();
                _pool.tunnelFailed(_cfg);
                // Dead at the hard ceiling — stop testing it.  Falling through to
                // scheduleRetest() would keep re-queueing tests (and holding the
                // test slot) for a tunnel we just gave up on, until it expires.
                // The mark already excludes it from selection; pruneNonGoodTunnels()
                // drops it from the pool at LS republish.
                cleanupTunnelTracking();
                decrementIfCounted();
                return;
            } else if (failures > 2) {
                // Route through fail() so zombie ceiling can trigger
                _pool.tunnelFailed(_cfg);
            }
            if (_log.shouldWarn()) {
                _log.warn(Log.packRow("Tunnel test failed -> Kept for the LeaseSet cycle",
                                      "Consecutive failures: " + failures,
                                      _cfg.toShortString()));
            }
        } else {
            // Client/exploratory: count failures with adaptive thresholds.
            // Under degraded mode (low build success), allow more consecutive
            // failures before the tunnel is marked dead.  This prevents pool
            // churn from wasting build resources when the router is struggling
            // to find good peers.
            _cfg.incrementTestFailures();
            _cfg.setTestFailed();
            int currentFailures = _cfg.getTunnelFailures();
            int maxFailures = removalThreshold(baseRemovalThreshold(isDegraded()), _pool.size());
            if (currentFailures > maxFailures) {
                getContext().statManager().addRateData(directionStat(_cfg.isInbound(), "Condemned"), 1);
                if (_log.shouldInfo()) {
                    _log.info(Log.packRow("Tunnel test failed -> Marking the tunnel failed" +
                                          (maxFailures > 3 ? " (degraded mode)" : ""),
                                          _cfg.toShortString()));
                }
                getContext().statManager().addRateData(
                    isExploratory ? "tunnel.testExploratoryFailedCompletelyTime" : "tunnel.testFailedCompletelyTime",
                    timeToFail);
                _cfg.tunnelFailedCompletely();
                _pool.tunnelFailed(_cfg);
                cleanupTunnelTracking();
                decrementIfCounted();
                return;
            }
        }
        // Schedule retest with failure-based delay
        if (!scheduleRetest(true)) {
            cleanupTunnelTracking();
            decrementIfCounted();
        }
    }

    /**
     * <p>Share of rounds that must have failed, over the last minute, before the
     * rounds that passed stop being a usable sample to size the window from.
     * The same bar the Tuner uses to call the test cycle failing.
     * @since 0.9.72+
     */
    static final double UNREPRESENTATIVE_FAILURE_RATIO = 0.25d;

    /**
     * <p>Rounds needed in the last minute before the pass/fail ratio means
     * anything. Below this a single failure out of two rounds is read as a
     * 50% failure rate and widens the window on noise.
     * @since 0.9.72+
     */
    static final int MIN_RATIO_SAMPLES = 20;

    /**
     * <p>Compute the tunnel test failure window: how long a test may take before
     * the tunnel is declared failed.
     * <p>
     * When a recent successful-test measurement exists and most rounds are
     * passing, the window is 2x that average. A test answered in ~2.3s is
     * almost certainly dead if it needs more than ~4.6s.  Before any
     * measurements exist, fall back to mainline's formula
     * (3x transport send processing + 2.5s per hop), which assumes a slow
     * network so early tests don't false-fail.
     * <p>
     * The success average is a survivor-biased sample: it only holds rounds
     * that finished <em>inside</em> the window this function sets, so it can
     * never grow the window that excluded everything else. Once most rounds
     * fail it describes the fast tail only, and sizing from it converges on the
     * smallest window consistent with the rounds that already fit — measured
     * live at 84 outbound failures per minute against 29 passes, with the
     * window pinned at 1.4s and every failure recorded at the deadline. When
     * the ratio passes {@link #UNREPRESENTATIVE_FAILURE_RATIO}, size from the
     * rounds that missed the window instead: a failed round is timed out at the
     * deadline, so its recorded duration is the deadline it missed, and 2x that
     * is the room the failing population needs.
     * <p>
     * That reasoning only holds while the failures are slower than the window.
     * A round that never gets an answer is recorded <em>at</em> the window, so
     * its duration is the window, and 2x the window is 2x the value being set:
     * the window walks to maxTestPeriod and stays there, because the only input
     * that could bring it back down is the window quoting itself. Measured live
     * on 2026-11-25 with the window at its 15s ceiling: 19.3s average failure
     * duration against a 2.0s average success, 31 outbound rounds failing a
     * minute to 14 passing, 479 TestJob instances waiting in the job queue and
     * 682 drain passes a minute refused by the in-flight gates. Every doomed
     * round then holds an in-flight slot for the whole ceiling, new tunnels
     * queue behind them untested, and client outbound pools sit at 2-5 tunnels
     * of the 8 configured. {@link #timeoutArtifact} recognises that quote and
     * keeps the passing rounds in charge, which puts the window back at 2x the
     * measured 2.0s round.
     * <p>
     * Always clamped to [minPeriod, maxPeriod], with min &lt;= max enforced by
     * construction so a crossed config can't widen the window unintentionally.
     * The pending-message expiration (and thus the reply selector) is tied to
     * the period itself, so a short window never strands a selector.
     *
     * @param successTimeAvgMs average {@code tunnel.testSuccessTime} over the last minute,
     *                         NaN if never measured
     * @param failedTimeAvgMs average {@code tunnel.testFailedTime} over the last minute,
     *                        NaN if never measured
     * @param windowInForceMs average {@code tunnel.testPeriod} over the last minute - the
     *                        window these samples were taken under - NaN if never measured
     * @param failureRatio share of last-minute rounds that failed, NaN if too few
     *                     rounds to judge, see {@link #testFailureRatio}
     * @param sendProcessingMs average {@code transport.sendProcessingTime}, NaN if unknown
     * @param outLen outbound tunnel length, &lt;= 0 if no outbound tunnel
     * @param replyLen reply tunnel length, &lt;= 0 if no reply tunnel
     * @param minPeriod the configured minTestPeriod, the lower clamp in ms
     * @param maxPeriod the configured maxTestPeriod, the upper clamp in ms
     * @return the failure window in ms
     * @since 0.9.72+
     */
    static int computeTestPeriod(double successTimeAvgMs, double failedTimeAvgMs,
                                 double windowInForceMs, double failureRatio,
                                 double sendProcessingMs, int outLen, int replyLen,
                                 int minPeriod, int maxPeriod) {
        int period;
        if (outLen <= 0 || replyLen <= 0) {
            period = 15*1000;
        } else if (representativeSample(successTimeAvgMs, failureRatio)) {
            period = (int) Math.round(2 * successTimeAvgMs);
        } else if (timeoutArtifact(failedTimeAvgMs, windowInForceMs) &&
                   !Double.isNaN(successTimeAvgMs) && successTimeAvgMs > 0) {
            // The failures are the window talking, not the network.
            period = (int) Math.round(2 * successTimeAvgMs);
        } else if (worseLatency(successTimeAvgMs, failedTimeAvgMs) > 0) {
            // Most rounds are failing (or the success sample is unusable but the
            // failure sample is not): fit the window to the population that
            // missed it, not to the tail that fitted inside it.
            period = (int) Math.round(2 * worseLatency(successTimeAvgMs, failedTimeAvgMs));
        } else {
            int base = (!Double.isNaN(sendProcessingMs) && sendProcessingMs > 0) ?
                       (int) (3 * sendProcessingMs) : 15*1000;
            period = base + (2500 * (outLen + replyLen));
        }
        return clampTestPeriod(period, minPeriod, maxPeriod);
    }

    /**
     * <p>Whether the passing rounds describe the whole test population.
     * <p>Pure, so the survivor-bias rule is testable on its own. A sample with
     * no measurements is not "unrepresentative", it is simply absent, and the
     * caller falls back to the hop-based formula for that case.
     *
     * @param successTimeAvgMs average successful-test duration, NaN if never measured
     * @param failureRatio share of rounds that failed, NaN if too few rounds
     * @return true when a measured success average may be trusted to size the window
     * @since 0.9.72+
     */
    static boolean representativeSample(double successTimeAvgMs, double failureRatio) {
        if (Double.isNaN(successTimeAvgMs) || successTimeAvgMs <= 0) return false;
        return Double.isNaN(failureRatio) || failureRatio <= UNREPRESENTATIVE_FAILURE_RATIO;
    }

    /**
     * <p>Whether the failure average is the window quoting itself rather than a
     * measured network latency.
     * <p>Pure. A round that gets no answer is timed out at the window, so its
     * recorded duration is at least the window that was in force when it ran;
     * such a sample says only "no answer arrived", and using it to widen the
     * window sets the window from itself. A failure average <em>below</em> the
     * window in force is the opposite case: those rounds were judged failed
     * before the deadline, so their duration is a real measurement and the
     * failing population is entitled to a wider window.
     *
     * @param failedTimeAvgMs average failed-round duration, NaN or &lt;= 0 if never measured
     * @param windowInForceMs the window those rounds ran under, NaN or &lt;= 0 if unknown
     * @return true when the failure average carries no latency information
     * @since 0.9.72+
     */
    static boolean timeoutArtifact(double failedTimeAvgMs, double windowInForceMs) {
        return failedTimeAvgMs > 0 && windowInForceMs > 0 && failedTimeAvgMs >= windowInForceMs;
    }

    /**
     * <p>The slower of the two measured round-trip averages, 0 if neither is usable.
     * <p>Pure. Taking the worse of the two is what keeps a healthy router fast:
     * while rounds are mostly passing the success average is the larger of the
     * pair anyway, so the window stays at 2x the measured RTT and only widens
     * once the failing population is the one that needs the room.
     *
     * @param successTimeAvgMs average successful-test duration, NaN if never measured
     * @param failedTimeAvgMs average failed-test duration, NaN if never measured
     * @return the larger usable average in ms, 0 when neither is usable
     * @since 0.9.72+
     */
    static double worseLatency(double successTimeAvgMs, double failedTimeAvgMs) {
        double s = (!Double.isNaN(successTimeAvgMs) && successTimeAvgMs > 0) ? successTimeAvgMs : 0;
        double f = (!Double.isNaN(failedTimeAvgMs) && failedTimeAvgMs > 0) ? failedTimeAvgMs : 0;
        return Math.max(s, f);
    }

    /**
     * <p>Share of test rounds that failed over the sampled period.
     *
     * @param successes rounds that passed
     * @param failures rounds that failed
     * @return failures as a share of all rounds, NaN when fewer than
     *         {@link #MIN_RATIO_SAMPLES} rounds were run
     * @since 0.9.72+
     */
    static double testFailureRatio(double successes, double failures) {
        double total = successes + failures;
        if (total < MIN_RATIO_SAMPLES) return Double.NaN;
        return failures / total;
    }

    /**
     * <p>Fold the two test-failure statistics into the one population the success
     * count is compared against.
     * <p>A passing round is recorded under a single statistic whatever pool ran
     * it, while a failing round is filed under one of two:
     * {@code tunnel.testFailedTime} for client pools and
     * {@code tunnel.testExploratoryFailedTime} for exploratory ones. Reading
     * only the first compares every pool's passes against one pool's failures,
     * which understates the share that failed by exactly the exploratory rounds
     * — and the window sizing depends on that share crossing
     * {@link #UNREPRESENTATIVE_FAILURE_RATIO}. Measured on this router the
     * exploratory side is small (1.3 failures a minute against 21), so this is
     * a correctness fix rather than a retune here; on a router whose rounds are
     * mostly exploratory it is the difference between a representative sample
     * and one the sizing refuses to trust.
     * <p>The mean is folded by event count, not by averaging the two means: 90
     * rounds at 6s beside 2 rounds at 1s is a 5.9s population, not a 3.5s one.
     *
     * @param clientRounds rounds failed by client pools in the sampled period
     * @param clientAvgMs their mean duration in ms, NaN when there were none
     * @param exploratoryRounds rounds failed by exploratory pools
     * @param exploratoryAvgMs their mean duration in ms, NaN when there were none
     * @return the mean duration over both populations in ms, NaN when neither failed
     * @since 0.9.72+
     */
    static double combineTestFailureAverage(double clientRounds, double clientAvgMs,
                                            double exploratoryRounds, double exploratoryAvgMs) {
        double total = 0;
        double counted = 0;
        if (clientRounds > 0 && !Double.isNaN(clientAvgMs)) {
            total += clientAvgMs * clientRounds;
            counted += clientRounds;
        }
        if (exploratoryRounds > 0 && !Double.isNaN(exploratoryAvgMs)) {
            total += exploratoryAvgMs * exploratoryRounds;
            counted += exploratoryRounds;
        }
        if (counted <= 0) return Double.NaN;
        return total / counted;
    }

    /**
     * <p>Hold a test window inside the configured range.
     * <p>The pool's adaptive multiplier is applied <em>after</em>
     * {@link #computeTestPeriod} clamps its own result, so without this second
     * clamp the window leaves the range the configuration states — at the 2.0
     * multiplier ceiling, twice the maxTestPeriod. min &lt;= max is enforced by
     * construction, as in {@link #computeTestPeriod}.
     *
     * @param adapted the adapted window in ms
     * @param minPeriod the configured minTestPeriod, the lower clamp in ms
     * @param maxPeriod the configured maxTestPeriod, the upper clamp in ms
     * @return the window in ms, inside [minPeriod, maxPeriod]
     * @since 0.9.72+
     */
    static int clampTestPeriod(long adapted, int minPeriod, int maxPeriod) {
        int lo = Math.min(minPeriod, maxPeriod);
        int hi = Math.max(minPeriod, maxPeriod);
        return (int) Math.max(lo, Math.min(hi, adapted));
    }

    /**
     * <p>Returns the interval before the next test of this pool.
     *
     * @return the interval in ms
     */
    private int getTestPeriod() {
        final RouterContext ctx = getContext();
        double successTime = Double.NaN;
        double failedTime = Double.NaN;
        double failureRatio = Double.NaN;
        double sendProcessing = Double.NaN;
        double windowInForce = Double.NaN;
        int outLen = 0;
        int replyLen = 0;
        if (_outTunnel != null && _replyTunnel != null) {
            outLen = _outTunnel.getLength();
            replyLen = _replyTunnel.getLength();
            double successRounds = 0;
            double failedRounds = 0;
            RateStat st = ctx.statManager().getRate("tunnel.testSuccessTime");
            if (st != null) {
                Rate r = st.getRate(60*1000L);
                if (r != null && r.getLastEventCount() > 0) {
                    successTime = r.getAverageValue();
                    successRounds = r.getLastEventCount();
                }
            }
            RateStat ft = ctx.statManager().getRate("tunnel.testFailedTime");
            double clientRounds = 0;
            double clientAvgMs = Double.NaN;
            if (ft != null) {
                Rate r = ft.getRate(60*1000L);
                if (r != null && r.getLastEventCount() > 0) {
                    clientAvgMs = r.getAverageValue();
                    clientRounds = r.getLastEventCount();
                }
            }
            // Exploratory rounds are recorded under their own statistic while the
            // success count above carries every pool's, so both sides of the ratio
            // need both populations.
            RateStat eft = ctx.statManager().getRate("tunnel.testExploratoryFailedTime");
            double exploratoryRounds = 0;
            double exploratoryAvgMs = Double.NaN;
            if (eft != null) {
                Rate r = eft.getRate(60*1000L);
                if (r != null && r.getLastEventCount() > 0) {
                    exploratoryAvgMs = r.getAverageValue();
                    exploratoryRounds = r.getLastEventCount();
                }
            }
            failedRounds = clientRounds + exploratoryRounds;
            failedTime = combineTestFailureAverage(clientRounds, clientAvgMs,
                                                   exploratoryRounds, exploratoryAvgMs);
            failureRatio = testFailureRatio(successRounds, failedRounds);
            // The window these rounds ran under, so a failure recorded at the
            // deadline can be recognised as the deadline and not mistaken for a
            // slow reply. See timeoutArtifact().
            RateStat pt = ctx.statManager().getRate("tunnel.testPeriod");
            if (pt != null) {
                Rate r = pt.getRate(60*1000L);
                if (r != null && r.getLastEventCount() > 0)
                    windowInForce = r.getAverageValue();
            }
            RateStat tspt = ctx.statManager().getRate("transport.sendProcessingTime");
            if (tspt != null) {
                Rate r = tspt.getRate(60*1000L);
                if (r != null && r.getLastEventCount() > 0)
                    sendProcessing = r.getAverageValue();
            }
        }
        return computeTestPeriod(successTime, failedTime, windowInForce, failureRatio,
                                 sendProcessing, outLen, replyLen,
                                 getMinTestPeriod(), getMaxTestPeriod());
    }

    /**
     * <p>Adaptive latency threshold for demoting a peer as "high latency" after a
     * tunnel test. Uses the network's current baseline RTT ({@code udp.sendConfirmTime},
     * the time to send a message and receive its ACK) so that a network-wide
     * latency spike does not demote every peer and starve the fast-peer pool.
     * Floored at a fixed minimum so a genuinely slow peer is still demoted on a
     * fast network.
     *
     * @param ctx the router context whose configuration supplies the limit
     * @return demotion threshold in ms
     * @since 0.9.70+
     */
    private static long getLatencyDemotionThreshold(RouterContext ctx) {
        // Floor: a peer slower than this is demoted even on a fast network.
        long floor = 3000;
        RateStat rtt = ctx.statManager().getRate("udp.sendConfirmTime");
        if (rtt != null) {
            Rate r = rtt.getRate(60*1000L);
            if (r != null && r.getLastEventCount() > 0) {
                // Demote only when a peer's test RTT is ~3x the network baseline.
                long baseline = (long) (3 * r.getAverageValue());
                if (baseline > floor) return baseline;
            }
        }
        return floor;
    }

    /**
     * <p>Schedules another test of the same tunnels.
     *
     * @param asap true to test as soon as possible
     * @return true if the retest was scheduled
     */
    private boolean scheduleRetest(boolean asap) {return scheduleRetest(asap, false);}

    /**
     * <p>Hand the tunnel's test standing back when this round never sent anything.
     * <p>{@link TunnelCreatorConfig#setTestStarted()} flips the standing to
     * TESTING before the partner legs are chosen, and nothing resets it on the
     * paths that then give the round up, so the tunnel is left mid-test having
     * proven nothing. The pool reads TESTING as a round in progress - it protects
     * the tunnel from replacement and the traffic sweep leaves it alone - so the
     * phantom round holds the standing for the tunnel's whole life. Measured on a
     * live router over 21 minutes: 9 rounds deferred for want of a usable partner
     * leg and 9 more with no partner at all, with 3-7 tunnels per pool parked in
     * TESTING and none of them ever verified.
     * <p>Restoring the earlier standing records no verdict, it records the absence
     * of one, which is what the tunnel was before this round claimed it. The
     * failure counters are untouched, and the retest the caller schedules re-arms
     * the round, which stamps TESTING again when it actually dispatches.
     *
     * @since 0.9.72+
     */
    private void undoRoundStart() {
        TunnelTestStatus prior = _standingBeforeRound;
        if (prior == null) {return;}
        _standingBeforeRound = null;
        _cfg.restoreTestStanding(prior);
    }

    /**
     * <p>Handle a test round whose paired pool had no tunnel to pair with.
     * <p>
     * A partner shortage is a property of the pools, not of this tunnel, so
     * the round defers instead of failing: on a server pool a failed test
     * would drop a healthy inbound tunnel out of the published LeaseSet.
     * Recovery is requested by kicking the paired pool to rebuild, but the
     * kick is bounded by {@link #MAX_PAIRED_POOL_KICKS} for the life of this
     * job — a paired pool that cannot recover must not be rebuilt once per
     * deferral window against a tunnel that has no say in the matter.  Once
     * the kick budget is spent the round keeps deferring at the normal
     * retest cadence, but only for {@link #MAX_POST_KICK_DEFERRALS} more
     * rounds: a tunnel whose paired pool is permanently gone must not sit in
     * the pool forever inflating {@code untestedCount} and blocking new
     * builds via the {@code addTunnel()} cap, so the post-kick deferral
     * budget is the termination condition and the tunnel is failed when it
     * is exhausted.
     *
     * @param paired pool that could not supply a partner, may be null
     * @param direction "inbound" or "outbound", for the log line
     * @since 0.9.71+
     */
    private void deferForMissingPartner(TunnelPool paired, String direction) {
        int deferrals = _cfg.bumpTestDeferrals();
        RouterContext ctx = getContext();
        // The counters live on the tunnel, not here: a job is one round and its
        // retest is only re-queued while the tunnel has lifetime left, so
        // per-job counters restart on the next round and none of these caps can
        // be reached. Measured over 42 minutes: 34 deferrals, every one printing
        // a count of 1, and a paired pool at 0-1 usable tunnels was never
        // rebuilt.
        DeferralAction action = deferralAction(deferrals, _cfg.getPairedPoolKicks(),
                                               _cfg.getPostKickDeferrals() + 1);
        if (action == DeferralAction.FAIL_TUNNEL) {
            _cfg.bumpPostKickDeferrals();
            ctx.statManager().addRateData("tunnel.testPartnerUnavailable", _cfg.getLength());
            ctx.statManager().addRateData("tunnel.pairedPoolKickExhausted", _cfg.getLength());
            ctx.statManager().addRateData("tunnel.postKickDeferralExhausted", _cfg.getLength());
            if (_log.shouldWarn()) {
                _log.warn("Test deadlock after " + deferrals + " deferrals" +
                          " -> Failing the tunnel, no " + direction + " partner" +
                          "\n* Kick and post-kick budgets spent * Length: " + _cfg.getLength() + " hops" +
                          " * Gateway: " + PeerLogFormatter.routerHashTag(_cfg.getGateway(), getContext().routerHash()));
            }
            _cfg.incrementTestFailures();
            _cfg.setTestFailed();
            cleanupTunnelTracking();
            decrementIfCounted();
            return;
        }
        if (action == DeferralAction.KICK_PAIRED_POOL) {
            ctx.statManager().addRateData("tunnel.testPartnerUnavailable", _cfg.getLength());
            _cfg.bumpPairedPoolKicks();
            if (_log.shouldWarn()) {
                _log.warn("Test deadlock after " + deferrals + " deferrals, no " + direction +
                          " partner -> Rebuilding the paired pool and retrying" +
                          "\n* Length: " + _cfg.getLength() + " hops" +
                          " * Gateway: " + PeerLogFormatter.routerHashTag(_cfg.getGateway(), getContext().routerHash()));
            }
            if (paired != null) {paired.ensureSufficientTunnels();}
            // Restart the window so the paired pool is kicked once per
            // MAX_DEFERRED rounds, not on every retry.
            _cfg.clearTestDeferrals();
            _cfg.clearPostKickDeferrals();
        } else if (deferrals >= MAX_DEFERRED) {
            // Kick budget spent: keep deferring at the normal retest cadence,
            // with the post-kick budget as the termination condition.
            ctx.statManager().addRateData("tunnel.testPartnerUnavailable", _cfg.getLength());
            ctx.statManager().addRateData("tunnel.pairedPoolKickExhausted", _cfg.getLength());
            _cfg.bumpPostKickDeferrals();
            if (deferrals == MAX_DEFERRED && _log.shouldWarn()) {
                _log.warn("Test deadlock after " + deferrals + " deferrals, no " + direction +
                          " partner -> Paired-pool kick budget spent, deferring" +
                          "\n* Length: " + _cfg.getLength() + " hops" +
                          " * Gateway: " + PeerLogFormatter.routerHashTag(_cfg.getGateway(), getContext().routerHash()));
            }
        } else {
            ctx.statManager().addRateData("tunnel.testDeferred", _cfg.getLength());
            if (_log.shouldInfo()) {
                // toShortString(), not toString(): at INFO the full form adds the
                // whole hop list, and this row is written once per retest round
                // for every pool short a partner. The deferral count is left to
                // the two rows that act on it - the count does not merit a second
                // line, and "(1/3, pool may be recovering)" reads as the
                // collapsed-repeats tally the log writes as "(1/N shown)".
                _log.info(noPartnerDeferralRow(direction, _cfg.toShortString()));
            }
        }
        // The round gave up before sending anything, so the TESTING standing it
        // claimed is not describing a round in progress.
        undoRoundStart();
        if (!scheduleRetest(false)) {
            cleanupTunnelTracking();
            decrementIfCounted();
        }
    }

    /**
     * <p>What one deferral round of {@link #deferForMissingPartner} does next.
     *
     * @since 0.9.72+
     */
    enum DeferralAction {
        /** <p>Wait for another round at the normal retest cadence. */
        DEFER,
        /** <p>Rebuild the paired pool, which is the thing that is missing. */
        KICK_PAIRED_POOL,
        /** <p>Give up: neither pool can test this tunnel any more. */
        FAIL_TUNNEL
    }

    /**
     * <p>Pure decision: the next step of the deferral escape, given how many
     * rounds this tunnel has already waited.
     * <p>A partner shortage is not evidence against the tunnel, so it defers;
     * the paired pool is kicked once per {@link #MAX_DEFERRED} rounds, up to
     * {@link #MAX_PAIRED_POOL_KICKS} times; and once that budget is spent the
     * post-kick budget is the termination condition, because a tunnel that can
     * never be tested inflates the untested count and blocks new builds.
     *
     * @param deferrals deferral rounds counted for this tunnel, this one included
     * @param kicks paired-pool rebuilds this tunnel has already caused
     * @param postKickDeferrals what the post-kick count would be if this round
     *                        defers rather than kicks
     * @return the step to take
     * @since 0.9.72+
     */
    static DeferralAction deferralAction(int deferrals, int kicks, int postKickDeferrals) {
        if (deferrals < MAX_DEFERRED) {return DeferralAction.DEFER;}
        if (kicks < MAX_PAIRED_POOL_KICKS) {return DeferralAction.KICK_PAIRED_POOL;}
        return postKickDeferrals >= MAX_POST_KICK_DEFERRALS ? DeferralAction.FAIL_TUNNEL
                                                            : DeferralAction.DEFER;
    }

    /**
     * <p>Schedule a retest of this tunnel.
     *
     * @param asap expedite the retest (failing tunnels)
     * @param deferWhileActive when true, replace the delay with the bounded
     *                         ebb retry from {@link #activeGoodDeferDelay}, so the job comes
     *                         back to re-check contention shortly instead of vanishing for
     *                         the full traffic window — a long push here is what used to let
     *                         the tunnel expire out from under the retest chain
     * @return true if the retest was scheduled
     * @since 0.9.71+
     */
    boolean scheduleRetest(boolean asap, boolean deferWhileActive) {
        if (_pool == null || !_pool.isAlive()) return false;
        // Never requeue a job into a queue that cannot run it: addJob()
        // silently discards when the queue is dead, so the caller would take
        // the "scheduled" branch while the instance slots stay held forever.
        if (_terminated || state().quiesced || !getContext().jobQueue().isAlive()) {
            return false;
        }

        // Skip retest if the tunnel doesn't have a valid gateway ID anymore
        // (it may have been rebuilt/replaced mid-test).  Only hop 0's relevant
        // ID is populated: inbound tunnels have a receive ID, outbound tunnels
        // have a send ID.  Checking the wrong side yields null, so mirror the
        // direction-aware check used in shouldSchedule().
        if (gatewayTunnelId(_cfg) == null) {
            if (_log.shouldDebug()) {
                _log.debug("Skipping retest - tunnel gateway ID no longer valid: " + _cfg);
            }
            return false;
        }
        // A tunnel removed from its pool needs no further tests.  The config
        // outlives the tunnel, so the lifetime check below cannot see the
        // removal, and the round, the instance slot, the registration and the
        // pool claim all stay held until the config expires.
        if (!isTunnelInPool(_pool, _cfg)) {
            if (_log.shouldDebug()) {
                _log.debug("Skipping retest -> Tunnel removed from its pool * " + _cfg);
            }
            return false;
        }

        final RouterContext ctx = getContext();
        int delay = getDelay();
        // One clock read for the whole scheduling decision - the comparisons
        // below must agree with each other, and this runs on every test round.
        long now = ctx.clock().now();

        if (deferWhileActive) {
            // Wait for a free test slot, but only for a bounded window:
            // long enough to be worth waiting (floor), short enough that the
            // job comes back while the tunnel is still alive (cap).
            // The paired direction's clock counts too: an outbound tunnel
            // mid-transfer has a stale stamp of its own, and holding its
            // retest while the pair is busy is what keeps the pool at strength.
            long lastTraffic = proofClockMs(_cfg.getLastRealTraffic(), pairRealTrafficMs());
            long remaining = lastTraffic > 0 ? TRAFFIC_DEFER_MS - (now - lastTraffic) : 0;
            delay = (int) activeGoodDeferDelay(remaining, delay);
        }

        if (asap) {
            // Thin-pool guard: a failing tunnel must not monopolize ASAP
            // retest slots while the pool has ≤ 2 remaining tunnels —
            // defer to the normal delay so replacement builds win the race.
            // A tunnel that is carrying real traffic is exempt: there the ASAP
            // round is how the pool gets a working tunnel back, and a passing
            // test is cheaper than the build it would otherwise wait behind.
            boolean carriesTraffic = isRecentDataTransfer(
                    proofClockMs(_cfg.getLastRealTraffic(), pairRealTrafficMs()), now);
            if (shouldDeferFailingRetest(_pool.size(), _cfg.getTunnelFailures(), carriesTraffic)) {
                if (_log.shouldDebug()) {
                    _log.debug(thinPoolRetestLine(_pool.size(), _cfg.getTunnelFailures()));
                }
                if (_cfg.getExpiration() > now + delay + ((long) 3 * getTestPeriod())) {
                    getTiming().setStartAfter(now + delay);
                    ctx.jobQueue().addJob(this);
                    return true;
                }
                return false;
            }
            // As soon as possible: only skip if tunnel is about to expire
            if (_cfg.getExpiration() > now + (60 * 1000L)) {
                getTiming().setStartAfter(now + delay / 4);
                ctx.jobQueue().addJob(this);
                return true;
            }
        } else {
            // Normal retest: ensure tunnel will live long enough for the test
            if (_cfg.getExpiration() > now + delay + ((long) 3 * getTestPeriod())) {
                getTiming().setStartAfter(now + delay);
                ctx.jobQueue().addJob(this);
                return true;
            }
        }
        return false;
    }

    /** <p>Matches the reply for one test message. */
    private class ReplySelector implements MessageSelector {
        /** <p>The test id the reply must carry. */
        private final long _id;
        /** <p>The round this reply belongs to. */
        private final RoundToken _token;

        /**
         * <p>Remembers which message id and round this selector is waiting on.
         * @param id the message id being waited on
         * @param token the round this selector belongs to
         */
        public ReplySelector(long id, RoundToken token) {
            _id = id;
            _token = token;
        }

        @Override public boolean continueMatching() {
            // Stop as soon as this round is done or superseded: a selector for
            // an earlier retest must not keep the registry holding a message
            // the instance has already moved past.
            return !_token.completed.get() && _token == _round.get()
                    && getContext().clock().now() < _token.expiration;
        }

        @Override public long getExpiration() { return _token.expiration; }

        @Override public boolean isMatch(I2NPMessage m) {
            return m.getType() == DeliveryStatusMessage.MESSAGE_TYPE &&
                   ((DeliveryStatusMessage) m).getMessageId() == _id;
        }
    }

    /** <p>Handles the reply to one test message. */
    private class OnTestReply extends JobImpl implements ReplyJob {
        /** <p>When the reply arrived, zero until it does. */
        private long _successTime;
        /** <p>The outbound message awaiting its reply. */
        private OutNetMessage _sentMessage;
        /** <p>The round this reply belongs to. */
        private final RoundToken _token;

        /**
         * <p>Handle the test reply and report the result.
         * @param token the round this callback was created for
         */
        public OnTestReply(RoundToken token) {
            super(TestJob.this.getContext());
            _token = token;
        }

        /**
         * <p>Store the outbound message sent to the gateway for cleanup.
         */
        @Override public String getName() { return "Verify Tunnel Test"; }
        /**
         * <p>Remembers the message so its reply can release it.
         *
         * @param m the message awaiting a reply
         */
        public void setSentMessage(OutNetMessage m) { _sentMessage = m; }

        /**
         * <p>Complete the test, reporting success or failure.
         */
        @Override
        public void runJob() {
            OutNetMessage sent = _sentMessage;
            if (sent != null) {
                getContext().messageRegistry().unregisterPending(sent);
            }
            // Claim first — the timeout job may fire concurrently, and a
            // callback from an earlier round must not touch this one's state.
            if (!claimRound(_token)) {return;}
            releaseRound(_token);
            if (_successTime < _testPeriod) {
                testSuccessful((int) _successTime);
            } else {
                // The far end did answer, after the window closed. That duration
                // is a latency the pool can learn from, unlike a silent round, and
                // it is the only failure duration that measures the network at all,
                // so it is counted beside the aggregate that also holds the
                // silent rounds' deadlines.
                getContext().statManager().addRateData("tunnel.testFailedLateReplyTime", _successTime);
                testFailed(_successTime, true);
            }
        }

        /**
         * <p>Record the arrival time of the reply message.
         */
        @Override
        public void setMessage(I2NPMessage message) {
            _successTime = getContext().clock().now() - ((DeliveryStatusMessage) message).getArrival();
        }
    }

    /** <p>Times out one test message. */
    private class OnTestTimeout extends JobImpl {
        /** <p>When the test was sent. */
        private final long _started;
        /** <p>The round being timed out. */
        private final RoundToken _token;
        /** <p>The outbound message awaiting its reply. */
        private OutNetMessage _sentMessage;

        /**
         * <p>Handle a test timeout, reporting failure.
         * @param now the time the round was dispatched
         * @param token the round this callback was created for
         */
        public OnTestTimeout(long now, RoundToken token) {
            super(TestJob.this.getContext());
            _started = now;
            _token = token;
        }

        /**
         * <p>Job name for the test-timeout event.
         *
         * @return the name this job is listed under in the job queue
         */
        @Override public String getName() { return "Timeout Tunnel Test"; }

        /**
         * <p>Store the outbound message sent to the gateway for cleanup.
         *
         * @param m the build or test message awaiting a reply
         */
        public void setSentMessage(OutNetMessage m) { _sentMessage = m; }

        @Override
        public void runJob() {
            OutNetMessage sent = _sentMessage;
            if (sent != null) {
                getContext().messageRegistry().unregisterPending(sent);
            }
            // Claim before touching shared state: a stale timeout from an
            // earlier round must not clear the tags of a round already in
            // flight, or that round's reply can no longer be decrypted.
            if (!claimRound(_token)) {return;}
            clearTestTags();
            releaseRound(_token);
            // Nothing ever answered. What the round missed is its own deadline,
            // not the instant the timer got round to noticing it: the wall clock
            // here is that deadline plus the registry's expire scan and the job
            // queue's own delay - 479 TestJob instances waiting in the queue was
            // measured on this router - and a duration carrying that widens the
            // very window the deadline governs. The gap is worth knowing on its
            // own, since it is how late a dead tunnel is noticed.
            long now = getContext().clock().now();
            long lag = testDetectionLagMs(now, _token.expiration);
            if (lag > 0) {
                getContext().statManager().addRateData("tunnel.testTimeoutDetectionLag", lag);
            }
            testFailed(testRoundDeadlineMs(_token.expiration, _started), false);
        }
    }

    /**
     * <p>Returns the session key manager for test tags.
     *
     * @return the key manager
     */
    private SessionKeyManager getSessionKeyManager() {
        final RouterContext ctx = getContext();
        if (_cfg.isInbound() && !_pool.getSettings().isExploratory()) {
            return ctx.clientManager() != null ?
                ctx.clientManager().getClientSessionKeyManager(_pool.getSettings().getDestination()) :
                null;
        } else {
            return ctx.sessionKeyManager();
        }
    }

    /**
     * <p>Returns the ratchet session key manager for test tags.
     *
     * @return the ratchet key manager
     */
    private RatchetSKM getRatchetKeyManager() {
        SessionKeyManager skm = getSessionKeyManager();
        if (skm == null) return null;
        if (skm instanceof RatchetSKM) return (RatchetSKM) skm;
        if (skm instanceof MuxedSKM) return ((MuxedSKM) skm).getECSKM();
        if (skm instanceof MuxedPQSKM) return ((MuxedPQSKM) skm).getECSKM();
        return null;
    }

    /**
     * <p>Called when the job is dropped due to router overload, when the batch
     * pump's catch sees a dispatch throw, or when a reset cancels it.
     * Equivalent to {@link #cancelForReset}.
     */
    @Override
    public void dropped() {
        cancelForReset();
    }

    /**
     * <p>Cancel this instance for a restart, a queue shutdown, or an overload
     * drop: unregister its pending message so no callback can arrive for a
     * round nobody is waiting on, claim the active round (so a reply or
     * timeout that races in cannot complete it), return that round's permits,
     * and release this instance's slots.  Every step is idempotent, so a
     * cancel racing a normal completion is safe.
     *
     * @since 0.9.71+
     */
    void cancelForReset() {
        _terminated = true;
        OutNetMessage sent = _pendingMessage;
        if (sent != null) {
            _pendingMessage = null;
            getContext().messageRegistry().unregisterPending(sent);
        }
        RoundToken token = _round.get();
        if (claimRound(token)) {
            // No callback will run for this round now, so drop its tags here
            // instead of waiting for a timeout that will be a no-op.
            clearTestTags();
            releaseRound(token);
        }
        cleanupTunnelTracking();
        decrementIfCounted();
    }

    /**
     * <p>The row for a failed test on a tunnel that is still carrying data, kept
     * because failing it would drop live traffic. The measurements are segments and the
     * packer decides where the line breaks - the row used to hand-break them into two
     * continuation lines whatever the values held.
     * <p>The tunnel is named by its own rendering, with no label in front of it -
     * that rendering already says Tunnel.
     *
     * @param tunnel the tunnel as described by its own toString()
     * @param verified bytes verified as transferred on this tunnel, in bytes
     * @param failures the consecutive test failures so far
     * @param maxFailures the failures tolerated before the tunnel is failed
     * @param staleMs ms since the last verified transfer
     * @param proof the segment naming which leg the traffic proof came from, from
     *              {@link #proofSourceSegment(boolean)}; empty when the tunnel supplied it
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String keepDataCarryingLine(String tunnel, long verified, int failures,
                                       int maxFailures, long staleMs, String proof) {
        List<String> segs = new ArrayList<>(5);
        segs.add(tunnel);
        segs.add("Verified: " + verified + " bytes");
        segs.add("Failures: " + failures + " of " + maxFailures);
        segs.add("Last transfer: " + DataHelper.formatDuration(staleMs) + " ago");
        if (proof != null && !proof.isEmpty()) {segs.add(proof);}
        return Log.packRow("Tunnel test failed -> Keeping a verified-traffic tunnel", segs);
    }

    /**
     * <p>The line for an ASAP retest deferred because the pool is too thin to
     * afford losing another tunnel to a test right now.
     *
     * @param poolSize tunnels left in the pool
     * @param failures the tunnel's consecutive failures
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String thinPoolRetestLine(int poolSize, int failures) {
        return "Deferring the ASAP retest -> Pool is thin" +
               " * Tunnels: " + poolSize + " * Failures: " + failures;
    }

}
