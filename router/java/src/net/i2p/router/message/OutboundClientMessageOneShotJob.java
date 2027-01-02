package net.i2p.router.message;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.i2p.client.SendMessageOptions;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.crypto.TagSetHandle;
import net.i2p.data.Certificate;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.Payload;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.i2cp.MessageId;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.data.i2np.DataMessage;
import net.i2p.data.i2np.DeliveryInstructions;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.ClientMessage;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.JobImpl;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.MessageSelector;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.ReplyJob;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.crypto.ratchet.ReplyCallback;
import net.i2p.router.networkdb.kademlia.IterativeSearchJob;
import net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.router.tunnel.pool.TunnelPoolManager;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.StallRegistry;

/**
 * <p>Send a client message out an outbound tunnel and into an inbound
 * tunnel on the target leaseSet.  This also (sometimes) bundles the sender's leaseSet and
 * a DeliveryStatusMessage (for ACKing any sessionTags used in the garlic).
 * <p>
 * This class is where we make several important decisions about
 * what to send and what path to send it over. These decisions
 * will dramatically affect:
 * <ul>
 * <li>Local performance and outbound bandwidth usage
 * <li>Streaming performance and reliability
 * <li>Overall network performance and connection congestion
 * </ul>
 * <p>
 * For the outbound message, we build and encrypt a garlic message,
 * after making the following decisions:
 * <ul>
 * <li>Whether to bundle our leaseset
 * <li>Whether to bundle session tags, and if so, how many
 * <li>Whether to bundle an encrypted DeliveryStatusMessage to be returned
 * to us as an acknowledgement
 * </ul>
 * <p>
 * Also, we make the following path selection decisions:
 * <ul>
 * <li>What outbound client tunnel of ours to use send the message out
 * <li>What inbound client tunnel of his (i.e. lease, chosen from his leaseset)
 * to use to send the message in
 * <li>If a DeliveryStatusMessage is bundled, What inbound client tunnel of ours
 * do we specify to receive it
 * </ul>
 * <p>
 * Note that the 4th tunnel in the DeliveryStatusMessage's round trip (his outbound tunnel)
 * is not selected by us, it is chosen by the recipient.
 * <p>
 * If a DeliveryStatusMessage is sent, a listener is registered to wait for its reply.
 * When a reply is received, or the timeout is reached, this is noted
 * and will influence subsequent bundling and path selection decisions.
 * <p>
 * Path selection decisions are cached and reused if still valid and if
 * previous deliveries were apparently successful. This significantly
 * reduces out-of-order delivery and network connection congestion.
 * Caching is based on the local/remote destination pair.
 * <p>
 * Bundling decisions, and both messaging and reply expiration times, are generally
 * set here but may be overridden by the client on a per-message basis.
 * Within clients, there may be overall settings or per-message settings.
 * The streaming lib also overrides defaults for some messages.
 * A datagram-based DHT application may need significantly different
 * settings than a streaming application. For an application such as
 * a bittorrent client that sends both types of traffic on the same tunnels,
 * it is important to tune the settings for efficiency and performance.
 * The per-session and per-message overrides are set via I2CP.
 */
public class OutboundClientMessageOneShotJob extends JobImpl {
    /** <p>Logger for this send attempt. */
    private final Log _log;
    /** <p>Cache consulted for the target's lease set. */
    private final OutboundCache _cache;
    /** <p>When this send attempt gives up entirely. */
    private final long _overallExpiration;
    /** <p>The message being sent. */
    private final ClientMessage _clientMessage;
    /** <p>Id of the message being sent. */
    private final MessageId _clientMessageId;
    /** <p>Size of the message in bytes. */
    private final int _clientMessageSize;
    /** <p>The sending client's destination. */
    private final Destination _from;
    /** <p>The target destination. */
    private final Destination _to;
    /** <p>Base32 prefix of the target, for the logs. */
    private final String _toString;
    /** <p>The target's lease set, if known. */
    private LeaseSet _leaseSet;
    /** <p>The actual lease the message is being routed through. */
    private Lease _lease;
    /**
     * <p>The cached lease this send deliberately left behind because the client
     * asked for a fresh path, so the replacement pick cannot land straight back
     * on it. Null unless a rotation was requested.
     */
    private Lease _leaseDropped;
    /**
     * <p>True when {@link #getNextLease()} found the lease in the per-pair cache
     * instead of picking one, so this send is reusing a leg an earlier send
     * chose. Only such a send can put a deadline on that leg.
     */
    private boolean _leaseWasCached;
    /** <p>Actual target encryption key from the LS being used. */
    private PublicKey _encryptionKey;
    /** <p>When the job started. */
    private final long _start;
    /**
     * <p>Outcome of one send attempt.
     * We can succeed after failure, but not vice versa.
     */
    private enum Result {
        /** <p>Nothing has happened yet. */
        NONE,
        /** <p>The send or the reply failed. */
        FAIL,
        /** <p>The reply arrived. */
        SUCCESS
    }
    /** <p>The result reported when the job finishes. */
    private Result _finished = Result.NONE;
    /** <p>When the lease set lookup started. */
    private long _leaseSetLookupBegin;
    /**
     * <p>How many times this send has waited for the reason it could not search for
     * the target's LeaseSet to lapse. The budget is the window in front of the send,
     * from {@link #leaseSetHoldLimit(long, long, int)} - never a fixed count.
     */
    private int _lsHolds;
    /**
     * <p>Which gate ended the LeaseSet lookup, one of the {@code LOOKUP_*} codes,
     * captured before the lookup is started: the negative cache that explains a
     * fast failure is itself filled by a search that fails, so reading the gates
     * back after the failure callback would blame the cache for every timeout.
     */
    private int _leaseSetFastFail = KademliaNetworkDatabaseFacade.LOOKUP_SEARCH_STARTED;
    /**
     * <p>How many times this send has waited for a locally hosted destination's own
     * LeaseSet to be republished. Bounded by {@link #MINT_GAP_RETRIES} and by the
     * message's own expiry.
     */
    private int _mintGapRetries;
    /** <p>The outbound tunnel the message was sent on. */
    private TunnelInfo _outTunnel;
    /** <p>The inbound tunnel the reply arrived on. */
    private TunnelInfo _inTunnel;
    /** <p>Whether the client asked for an ack. */
    private boolean _wantACK;

    /** <p>Key used to cache things with, based on source + dest. */
    private final OutboundCache.HashPair _hashPair;

    /**
     * <p>Final timeout (in milliseconds) that the outbound message will fail in.
     * This can be overridden in the {@code router.config} or the client's session config
     * (the client's session config takes precedence).
     */
    public static final String OVERALL_TIMEOUT_MS_PARAM = "clientMessageTimeout";
    /** <p>Default overall send timeout, one minute. */
    private static final long OVERALL_TIMEOUT_MS_DEFAULT = 60*1000L;
    /** <p>Shortest overall send timeout allowed. */
    private static final long OVERALL_TIMEOUT_MS_MIN = 8*1000L;
    /** <p>Longest overall send timeout allowed. */
    private static final long OVERALL_TIMEOUT_MS_MAX = 90*1000L;
    /**
     * <p>Grace added to the search's own deadline before this job gives up on it,
     * in ms. Deliberately the same slack {@link OutboundCache#LOOKUP_WINDOW_SLACK_MS}
     * uses to decide whether a failed search ran its window, so the two ends of one
     * lookup agree on what that window was.
     *
     * @since 0.9.72+
     */
    private static final long LS_LOOKUP_GRACE_MS = OutboundCache.LOOKUP_WINDOW_SLACK_MS;

    /**
     * <p>Floor for {@link #leaseSetLookupTimeoutMs(int)}, in ms, so a Tuner value at
     * its minimum still leaves the lookup long enough to be worth running.
     *
     * @since 0.9.72+
     */
    private static final long LS_LOOKUP_TIMEOUT_MIN_MS = 5*1000L;

    /**
     * <p>Longest a send waits before re-checking for a LeaseSet a search is already
     * fetching, in ms. Short enough that a search finishing early is noticed on
     * the next pass, long enough that the wait costs no extra network work.
     *
     * @since 0.9.72+
     */
    private static final long LS_HOLD_POLL_MS = 1500;

    /**
     * <p>Longest single wait when the instant a window lapses is already known - the
     * LeaseSet fail cooldown - in ms. Long enough that one wait usually reaches the
     * lapse and the re-probe runs, short enough that a send whose caller has a
     * tighter deadline is failed on that deadline rather than parked here.
     *
     * @since 0.9.72+
     */
    private static final long LS_HOLD_MAX_WAIT_MS = 10*1000L;

    /**
     * <p>Shortest wait, in ms, so a window lapsing in this same millisecond cannot
     * spin the job queue.
     *
     * @since 0.9.72+
     */
    private static final long LS_HOLD_MIN_MS = 250;

    /**
     * <p>Floor for the number of times one send may wait, however short the window it
     * is waiting out. The real budget comes from {@link #leaseSetHoldLimit(long, long, int)}
     * - this only stops a tiny window from getting no chance at all.
     *
     * @since 0.9.72+
     */
    private static final int LS_HOLD_LIMIT_MIN = 4;

    /**
     * <p>How many waits one send may spend to cover a window of {@code windowMs}, at
     * the cadence {@code cadenceMs}.
     * <p>The budget has to be sized from the window being waited out, not from the
     * cadence. The fixed 8 this replaced was justified in its own comment by "a search
     * is given about 16s" while 8 polls of 1.5s is 12s, so a send parked behind a
     * LeaseSet search ran out of its own hold budget some 4s before the search it was
     * waiting for could answer, and then died exactly as it did before the hold
     * existed. Measured on a live router: 6,315 sends were dropped as in-flight
     * duplicates and 3,428 as cooldown refusals while the same hold succeeded 70,628
     * times, and the log pairs the drop with the answer - "Skipping send to [x] -&gt;
     * LeaseSet lookup in flight, 17s remaining" beside "Send FAIL to [x] after
     * 18099ms -&gt; No remote LeaseSet". Each of those was a streaming SYN the caller
     * retransmitted for seconds afterwards.
     *
     * @param windowMs how long the reason for waiting lasts, in ms; a window that has
     *                 already lapsed still gets one hold, to re-run the send
     * @param cadenceMs the longest one wait may run, in ms - a poll of a running
     *                  search, or the known lapse step of a cooldown
     * @param minHolds the floor, so a tiny window still gets a real chance
     * @return how many waits a send may spend on this window
     * @since 0.9.72+
     */
    static int leaseSetHoldLimit(long windowMs, long cadenceMs, int minHolds) {
        if (cadenceMs <= 0) {return minHolds;}
        long waits = (windowMs + cadenceMs - 1) / cadenceMs;
        return (int) Math.max(minHolds, waits + 1);
    }

    /**
     * <p>Time that must still be left for the send itself, in ms, once a wait ends - a
     * message with no room left to be sent is not worth holding.
     *
     * @since 0.9.72+
     */
    private static final long LS_HOLD_SEND_MARGIN_MS = 1000;

    /**
     * <p>How long a send waits for our own hosted destination's LeaseSet to be
     * mirrored back into the NetDb, in ms, per pass.
     * <p>The mirror is written by {@code publish()} when the pool mints its next
     * LeaseSet, which is a seconds-scale event, and a network search cannot supply a
     * copy of our own key - so waiting is the only action that can succeed, and it is
     * cheaper than the SYN retransmit the caller would otherwise run for the same
     * purpose. Bounded per pass so a pool that has stopped publishing at all still
     * ends the send with the accurate reason rather than holding it forever.
     *
     * @since 0.9.72+
     */
    private static final long HOSTED_LS_MINT_GAP_HOLD_MS = 5 * 1000L;

    /**
     * <p>Timeout for the lease set lookup, in ms, for a search capped at
     * {@code searchCapMs}.
     * <p>Tracks the deadline the search actually runs under instead of a fixed
     * number. The old 25s constant was never reachable: the Tuner's
     * {@code MAX_LS_LOOKUP_TIME} caps the search at 15s, so the network work was
     * over ten seconds before this job noticed. That extra time did real damage —
     * it stretched the in-flight marker in {@link OutboundCache#lsLookupInFlight},
     * which is what suppresses the next send to the destination, it pushed the
     * minimum overall send timeout up to 33s, and it made
     * {@link OutboundCache#failCooldownMs}'s "ran the whole window" branch
     * unreachable, so every real failure took the short cooldown and the next SYN
     * was instant-failed without a search at all.
     *
     * @param searchCapMs the live LeaseSet search deadline, from
     *                    {@link IterativeSearchJob#getMaxLeaseSetLookupTime()}
     * @return how long this job waits for the lookup, in ms
     * @since 0.9.72+
     */
    static long leaseSetLookupTimeoutMs(int searchCapMs) {
        return Math.max(LS_LOOKUP_TIMEOUT_MIN_MS, searchCapMs + LS_LOOKUP_GRACE_MS);
    }

    /**
     * <p>Pure decision: how long should a send wait before it may try again for the
     * destination's LeaseSet, or should it fail now instead?
     * <p>The gates that ask this used to throw the send away: a search already
     * running deduplicated the send, the message died with NO_LEASESET, and the
     * caller resent it into the same running search. Waiting costs no network work
     * - the search is already paid for, or already paced - and the send goes out
     * the moment the LeaseSet lands.
     *
     * @param retryAt when the reason for waiting lapses and a search may run again,
     *                ms since the epoch
     * @param now the current clock time, in ms since the epoch
     * @param overallExpiration when this send gives up entirely, ms since the epoch
     * @param maxWaitMs longest single wait - one poll while a search runs, longer
     *                  when a known window's lapse is what is being waited for
     * @param minMs shortest wait, so a window lapsing in this same millisecond
     *              cannot spin the job queue
     * @param sendMarginMs time that must remain for the send itself once the wait ends
     * @return the wait in ms, or -1 if this send cannot afford to wait
     * @since 0.9.72+
     */
    static long leaseSetRetryHoldMs(long retryAt, long now, long overallExpiration,
                                    long maxWaitMs, long minMs, long sendMarginMs) {
        long wait = Math.min(Math.max(retryAt - now, minMs), maxWaitMs);
        return overallExpiration - (now + wait) >= sendMarginMs ? wait : -1;
    }

    /**
     * <p>Pure decision: is the LeaseSet we hold about to expire, so it is worth
     * starting a background search for a fresh copy now?
     * <p>A remote LeaseSet search takes seconds, so asking after the leases die is
     * too late: measured on a live router, every one of the 422 stale-LeaseSet
     * sends across nine log rotations used a lease that had expired 7-29s earlier,
     * and the previous trigger (expired more than 90s ago) never fired for any of
     * them. Starting the search one search-time ahead of expiry lands the fresh
     * copy while the current one still carries the message.
     *
     * @param latestExpiry ms since the epoch when the newest lease in the
     *                     LeaseSet ends, from {@link LeaseSet#getLatestLeaseDate()}
     * @param now the current clock time, in ms since the epoch
     * @param leadMs how long the search may take - the lookup timeout, so the
     *               fresh LeaseSet arrives before this one expires
     * @return true if the LeaseSet expires within the lead time or has already
     *         expired
     * @since 0.9.72+
     */
    static boolean leaseSetRefreshNeeded(long latestExpiry, long now, long leadMs) {
        return latestExpiry - now <= leadMs;
    }

    /**
     * <p>Whether a remote search can bring back anything usable for this LeaseSet.
     * <p>A v2 LeaseSet that is unpublished and not blinded-when-published has no
     * public copy in the network to find, so a search for it only pays for the
     * round trip.
     *
     * @param ls the LeaseSet we hold, not null
     * @return true if a remote lookup is worth starting
     * @since 0.9.72+
     */
    static boolean fetchableLeaseSet(LeaseSet ls) {
        if (ls.getType() != DatabaseEntry.KEY_TYPE_LEASESET) {
            LeaseSet2 ls2 = (LeaseSet2) ls;
            return !ls2.isUnpublished() || ls2.isBlindedWhenPublished();
        }
        return true;
    }

    /**
     * <p>Timeout for the lease set lookup, read live from the Tuner's search cap.
     *
     * @return the lookup timeout in ms
     * @since 0.9.72+
     */
    private long getLeaseSetLookupTimeout() {
        return leaseSetLookupTimeoutMs(IterativeSearchJob.getMaxLeaseSetLookupTime());
    }

    /**
     * <p>Minimum overall send timeout when the LeaseSet has to be looked up first,
     * in ms: the shortest send plus the lookup's own deadline.
     *
     * @return the minimum overall timeout in ms
     * @since 0.9.72+
     */
    private long getNoLeaseSetMinTimeoutMs() {
        return OVERALL_TIMEOUT_MS_MIN + getLeaseSetLookupTimeout();
    }

    /**
     * <p>Wait for the reason this send cannot search for the target's LeaseSet to
     * lapse, then re-run the send, instead of failing the message now.
     * <p>Two reasons ask for this: a search already running, which the send was
     * being deduplicated away into, and a search that failed recently, whose
     * cooldown is meant to pace the next search and not to refuse the message that
     * is asking for it. Each wait is bounded by {@link #leaseSetRetryHoldMs(long, long, long, long, long, long)},
     * so a window that lapses early is noticed on the next pass, and a search that
     * fails still ends the send with NO_LEASESET through the same gates as before.
     *
     * @param retryAt when the reason for waiting lapses and a search may run again,
     *                ms since the epoch
     * @param now the current clock time, in ms since the epoch
     * @param maxWaitMs longest single wait - one poll of a running search, longer for
     *                  a cooldown window whose lapse is already known
     * @param why what is being waited for, for the log
     * @return true if this send is being held and must not be failed now
     * @since 0.9.72+
     */
    private boolean holdForLeaseSetRetry(long retryAt, long now, long maxWaitMs, String why) {
        // Sized from the window in front of this send, so a search that needs 17s is
        // waited out for 17s rather than for a fixed count that happens to be shorter.
        if (_lsHolds >= leaseSetHoldLimit(retryAt - now, maxWaitMs, LS_HOLD_LIMIT_MIN)) {
            return false;
        }
        long waitMs = leaseSetRetryHoldMs(retryAt, now, _overallExpiration,
                                          maxWaitMs, LS_HOLD_MIN_MS, LS_HOLD_SEND_MARGIN_MS);
        if (waitMs < 0) {
            return false;
        }
        _lsHolds++;
        getContext().statManager().addRateData("client.leaseSetHoldRetry", 1);
        if (_log.shouldInfo()) {
            _log.infoThrottled(debugKey(_toString, "leaseset-hold"),
                               leaseSetHoldRow(_toString, why,
                                               DataHelper.formatDuration(waitMs), _lsHolds));
        }
        LeaseSetRetryHoldEvent hold = new LeaseSetRetryHoldEvent();
        hold.schedule(waitMs);
        return true;
    }

    /**
     * <p>The row for a send held while the client's LeaseSet is searched for again.
     * <p>The packer lays the row out, not the call site: the subject here is a lease-set
     * hash tag of a fixed 10 columns, so the reason, the wait and the count all fit on
     * the subject's own line and a hand-joined continuation spent a line the row never
     * needed.
     *
     * @param subject the destination whose send is held, as its lease-set hash tag
     * @param why what the send is waiting on, in words
     * @param retryIn how long before the retry, already formatted with its unit
     * @param waits how many times this message has been held, including this one
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String leaseSetHoldRow(String subject, String why, String retryIn, int waits) {
        return Log.packRow(subject + " -> Holding the send",
                           "Reason: " + why,
                           "Retry in: " + retryIn,
                           "Waits: " + waits);
    }

    /** <p>Minimum time left for the reply after sending. */
    private static final long REPLY_TIMEOUT_MS_MIN = OVERALL_TIMEOUT_MS_DEFAULT - 5*1000L;
    /**
     * <p>Least time left for the ratchet reply callback, longer than
     * the send timeout so a success after a failure still counts.
     */
    private static final long RATCHET_REPLY_TIMEOUT_MS_MIN = 30*1000L;

    /**
     * <p>NOTE: Changed as of 0.9.2.
     * <p>
     * Defaults to true.
     * <p>
     * If the client's config specifies shouldBundleReplyInfo=true, messages sent from
     * that client to any peers will periodically include the sending destination's
     * current LeaseSet, allowing the recipient to reply without a full netDb lookup.
     * This should improve performance during the initial negotiations.
     * <p>
     * For clients that do not publish their LeaseSet, this option must be true
     * for any reply to be possible.
     * <p>
     * Setting to "false" may save significant outbound bandwidth, especially if
     * the client is configured with a large number of inbound tunnels (Leases).
     * If replies are still required, this may shift the bandwidth burden to
     * the far-end client and the floodfill.
     * <p>
     * There are several cases where "false" is may be appropriate:
     * <ul><li>
     * Unidirectional communication, no reply required
     * <li>
     * LeaseSet is published and higher reply latency is acceptable
     * <li>
     * LeaseSet is published, client is a "server", all connections are inbound
     * so the connecting far-end destination obviously has the leaseset already.
     * Connections are either short, or it is acceptable for latency on a long-lived
     * connection to temporarily increase while the other end re-fetches the LeaseSet
     * after expiration.
     * HTTP servers may fit these requirements.
     * </li></ul>
     */
    public static final String BUNDLE_REPLY_LEASESET = "shouldBundleReplyInfo";

    /** <p>Interval between cached reply requests. */
    private static final int REPLY_REQUEST_INTERVAL = 60*1000;

    /**
     * <p>Minimum interval, in ms, between two bundles of our own LeaseSet to the
     * same destination, while the copy it already holds can still carry a reply.
     * <p>The ACK path is what normally records that a destination holds our
     * LeaseSet, so a destination that never ACKs looks like it holds nothing and
     * gets a fresh copy with every message: 7,606 of them across 1,115
     * destinations in one live router's 133-minute window, 2,142 for one
     * destination at 16 a minute. One resend a minute still re-offers the
     * LeaseSet often enough that a lost first send is repaired inside a minute.
     *
     * @since 0.9.72+
     */
    static final int REPLY_LEASESET_RESEND_MS = 60*1000;

    /**
     * <p>How many times a send to a destination this router hosts waits for its own
     * LeaseSet to appear in the NetDb before the send is failed.
     * <p>publish() mirrors a locally hosted LeaseSet into the main NetDb, so a
     * send that lands between the old copy expiring and the republished one being
     * stored finds nothing anywhere, and no search on earth can answer a key we
     * hold. Dying there costs the peer a streaming retransmit cycle (2-3.25 s)
     * and the client a failure status, for a gap the republish job closes by
     * itself.
     * <p>The count is deliberately above what a single wait can spend: {@link
     * #mintGapRetryPending} stops the loop as soon as a further wait would land
     * past the send's expiry, so the expiry, not this number, is the outer bound.
     * A budget of 3 (6 s) gave up before the peer's own SYN retransmit ladder ran
     * its course - 157 of these retries in 51 min on a live router, and the
     * destination's LeaseSet typically stayed absent for 20-60 s after a client
     * resumed - so a longer wait buys the peer's next attempt a send that works.
     * <p>Eight was still too few: the ladder reached the cap, not the expiry, so
     * the count ended the wait rather than the send's own lifetime. A destination
     * whose pool lost every inbound tunnel needs one rebuild and republish first,
     * 60 s measured from the drop to the republished LeaseSet, and 30 waits
     * covers that. Closing a gap longer than that is {@link #MINT_GAP_NUDGE_MS}'s
     * job, not this one's.
     *
     * @since 0.9.72+
     */
    static final int MINT_GAP_RETRIES = 30;

    /**
     * <p>How often one send asks our own client to re-sign a missing LeaseSet, per
     * destination. The republish job asks on its own cycle; this nudge is for the
     * case where that cycle has not run yet, and it only has to be sent once per
     * gap to do its job.
     *
     * @since 0.9.72+
     */
    static final long MINT_GAP_NUDGE_MS = 10L * 1000;

    /**
     * <p>When each destination was last asked to re-sign a LeaseSet a send found
     * missing, so a burst of sends to one destination asks once per gap. Keyed
     * only by destinations this router hosts, of which there are a handful.
     *
     * @since 0.9.72+
     */
    private static final ConcurrentHashMap<Hash, Long> _mintGapNudges = new ConcurrentHashMap<>();

    /**
     * <p>How long each of those waits lasts, in ms. Two seconds is one streaming
     * retransmit, so a retry that finds the LeaseSet published delivers the
     * message no later than the retransmit the failure would have caused.
     *
     * @since 0.9.72+
     */
    static final int MINT_GAP_RETRY_MS = 2000;

    /**
     * <p>Minimum time in ms to keep using the same outbound tunnel for a given
     * source-destination pair, to prevent rapid tunnel switching that causes
     * out-of-order delivery and unnecessary NACKs in the streaming layer.
     */
    private static final long MIN_TUNNEL_USAGE = 5*1000L;

    /**
     * <p>How many pool picks to sample when gathering rotation candidates for a
     * fresh connection.  With the default client pool of two tunnels a single
     * extra pick almost always yields the alternative. A small bound keeps the
     * hot path cheap.
     */
    private static final int MAX_ROTATION_CANDIDATES = 6;

    /**
     * <p>How often one source-destination pair may warn about a saturated tunnel
     * rotation. Evicting the cached tunnel is the response, and it stands until
     * the pool rebuilds, so a client reconnecting in a loop warns on every fresh
     * connection - eight in one millisecond was measured.
     *
     * @since 0.9.72+
     */
    private static final long ROTATION_WARN_MS = 10 * 60 * 1000L;

    /**
     * <p>Rate stat periods for the send statistics. The one-hour period is not
     * cosmetic: {@code Tuner.getAdditionalStatHourly()} reads
     * {@code client.leaseSetFailedRemoteTime} at {@link RateConstants#ONE_HOUR}
     * to keep a send timeout raised after the failing lookup has left the
     * 60-second window. A stat registered without that period has no rate for
     * it, the lookup returns null, and the tuner reads NaN for that signal
     * forever.
     *
     * @since 0.9.72+
     */
    private static final long[] RATES = new long[] { RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR };

    /**
     * <p>Send it.
     *
     * @param ctx router context supplying the clock, log, and client netdb
     * @param cache outbound cache holding the LeaseSet cooldown and last-valid state
     * @param msg may have a null payload for ratchet-layer acks
     */
    public OutboundClientMessageOneShotJob(RouterContext ctx, OutboundCache cache, ClientMessage msg) {
        super(ctx);
        _start = ctx.clock().now();
        _cache = cache;
        _log = ctx.logManager().getLog(OutboundClientMessageOneShotJob.class);

        long timeoutMs = OVERALL_TIMEOUT_MS_DEFAULT;
        _clientMessage = msg;
        _clientMessageId = msg.getMessageId();
        Payload payload = msg.getPayload();
        _clientMessageSize = (payload != null) ? payload.getSize() : 0;
        _from = msg.getFromDestination();
        _to = msg.getDestination();
        Hash toHash = _to.calculateHash();
        _hashPair = new OutboundCache.HashPair(_from.calculateHash(), toHash);
        _toString = "[" + toHash.toShortBase32() + "]";
        // we look up here rather than runJob() so we may adjust the timeout
        _leaseSet = ctx.clientNetDb(_from.calculateHash()).lookupLeaseSetLocally(toHash);
        if (_leaseSet != null) {
            ctx.clientNetDb(_from.calculateHash()).accessLeaseSet(toHash);
            // LS is available — clear any prior fail cooldown
            _cache.lsFailCooldown.remove(toHash);
            _cache.lsLookupInFlight.remove(toHash);
            _cache.lsLastValid.put(toHash, _start);
        }

        // use expiration requested by client if available, otherwise session config,
        // otherwise router config, otherwise default
        long overallExpiration = msg.getExpiration();
        if (overallExpiration > 0) {
            if (overallExpiration < 24*60*60*1000L) {
                if (_log.shouldWarn()) {
                    _log.warn("Client bug - interval instead of timestamp " + overallExpiration);
                }
                overallExpiration += _start;
            }
            // Unless it's already expired, set a min and max expiration
            if (overallExpiration > _start) {
                // extend the minimum timeout if we must lookup LS
                long minTimeout = _leaseSet != null ? OVERALL_TIMEOUT_MS_MIN : getNoLeaseSetMinTimeoutMs();
                overallExpiration = Math.max(overallExpiration, _start + minTimeout);
                overallExpiration = Math.min(overallExpiration, _start + OVERALL_TIMEOUT_MS_MAX);
                // Per-message routine state, not an event: one line per destination per
                // burst, with the collapsed count on it, instead of one per message.
                if (_log.shouldDebug()) {
                    _log.debugThrottled(debugKey(_toString, "window"),
                                        "Client message window -> Computed " +
                                        DataHelper.formatDuration(overallExpiration - _start) +
                                        " * To: " + _toString);
                }
            } else if (_log.shouldInfo()) {
                _log.info("Message expired before it could be processed"); // runJob() will call dieFatal()
            }
        } else {
            // undocumented until 0.9.14, unused
            String param = msg.getSenderConfig().getOptions().getProperty(OVERALL_TIMEOUT_MS_PARAM);
            if (param == null)
                param = ctx.router().getConfigSetting(OVERALL_TIMEOUT_MS_PARAM);
            if (param != null) {
                try {timeoutMs = Long.parseLong(param);}
                catch (NumberFormatException nfe) {
                    if (_log.shouldWarn()) {
                        _log.warn("Parsing configured client message timeout failed -> Using default" +
                                  "\n* Value: " + param + " * Default: " + OVERALL_TIMEOUT_MS_DEFAULT +
                                  Log.errorWords(nfe));
                    }
                    timeoutMs = OVERALL_TIMEOUT_MS_DEFAULT;
                }
            }
            overallExpiration = timeoutMs + _start;
            if (_log.shouldDebug()) {
                _log.debugThrottled(debugKey(_toString, "window"),
                                    "Client message window -> Default " +
                                    DataHelper.formatDuration(timeoutMs) + " * To: " + _toString);
            }
        }
        _overallExpiration = overallExpiration;
    }

    /**
     * <p>Stat counting a reply LeaseSet re-sent because the peer never acknowledged
     * the copy already sent - the retry working, and the only count of how often
     * it has to work. Named here so the write site and {@link #init(RouterContext)}
     * cannot drift apart: a write to a name nobody created is dropped without a
     * trace, which is how this counter reported nothing while the log line beside
     * it said the count was visible in it.
     *
     * @since 0.9.72+
     */
    static final String STAT_REPLY_LEASESET_RESEND = "client.replyLeaseSetResend";

    /**
     * <p>Counts the stall marks this job ignored because our own advertised LeaseSet
     * was materially short: a destination is marked stalled, and moving its sends to
     * another outbound tunnel would reorder a stream whose reply path back to us is
     * the part that is broken.
     * <p>Named here so the write site and {@link #registerRateStats(StatManager)}
     * cannot drift apart, and required rather than plain because the plain form
     * registers nothing unless {@code stat.full} is set. The gate logs nothing and
     * returns a no-mark, so this is the only record that it fired at all - without
     * it the gate's cost, and any change to it, is unmeasurable.
     *
     * @since 0.9.72+
     */
    static final String STAT_SEND_STALL_ROTATE_HELD = "client.sendStallRotateHeld";

    /**
     * <p>Counts the sends whose lease was taken out of the per-pair cache because
     * the receipt this job was waiting for had not arrived by the deadline the
     * client set for its own message - the path being judged while the message
     * keeps waiting.
     * <p>Named here so the write site and {@link #registerRateStats(StatManager)}
     * cannot drift apart, and required rather than plain because the plain form
     * registers nothing unless {@code stat.full} is set. This is the only count of
     * how often a reused lease goes quiet: the lease cache itself is visible only
     * as a throttled debug line, and the failure it prevents is a row 47 seconds
     * later.
     *
     * @since 0.9.72+
     */
    static final String STAT_LEASE_PATH_VERDICT = "client.leasePathVerdict";

    /**
     * <p>Counts the sends whose awaited receipt never came back, with how long the
     * job waited for it - the largest failure class in a live router's log and the
     * one with no counter at all, so its cost could only be read off throttled
     * debug rows. It is also the number the lease path verdict is judged against:
     * if the verdict works, sends stop piling up at the reply floor.
     *
     * @since 0.9.72+
     */
    static final String STAT_REPLY_TIMEOUT = "client.replyTimeout";

    /**
     * <p>Counts the leases held out of a send's draw because the transport holds no
     * session to the gateway they name - the value is how many leases one send lost,
     * so the rate reads as how much of the LeaseSet was unusable rather than only how
     * often a narrowing happened. It is the only measurement of the choice: the row
     * beside it is throttled debug, and a send that rides a dead gateway reports
     * itself only as a reply timeout tens of seconds later.
     *
     * @since 0.9.72+
     */
    static final String STAT_LEASE_GATEWAY_HELD_BACK = "client.leaseGatewayHeldBack";

    /**
     * <p>Counts the sends that had no usable lease at all - every live lease in the
     * destination's LeaseSet named a gateway this router holds no session to, or a
     * tunnel this pool no longer holds - so the send rode a lease known to be dead.
     * <p>
     * Kept apart from {@link #STAT_LEASE_GATEWAY_HELD_BACK}, which counts leases held
     * out of a draw that still had something better to draw: a narrowing costs one
     * send a few options, this costs the connect. It is the count that separates a
     * destination that is slow from one this router cannot reach through its own
     * advertised leases.
     *
     * @since 0.9.72+
     */
    static final String STAT_LEASE_NOTHING_CARRIES = "client.leaseNothingCarries";

    /**
     * <p>Called once at router startup.
     *
     * @param ctx router context whose stat manager receives the statistics
     */
    public static void init(RouterContext ctx) {
        ctx.statManager().createFrequencyStat("client.sendMessageFailFrequency", "How often client fails to send a message", "ClientMessages", RATES);
        registerRateStats(ctx.statManager());
    }

    /**
     * <p>Register the send-path rate statistics. Separated from
     * {@link #init(RouterContext)} so a test can register against a fresh stat
     * manager without a router context.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    static void registerRateStats(StatManager sm) {
        sm.createRateStat("client.dispatchNoACK", "Messages sent without requesting an acknowledgement", "ClientMessages", RATES);
        sm.createRateStat("client.dispatchNoTunnels", "How long after startup we run out of local tunnels to send/receive with", "ClientMessages", RATES);
        sm.createRequiredRateStat("client.dispatchSendTime", "Time taken by the Dispatch job", "ClientMessages", RATES);
        sm.createRequiredRateStat("client.dispatchTime", "Time to dispatch the message (since we started)", "ClientMessages", RATES);
        sm.createRequiredRateStat("client.leaseSetFailedRemoteTime", "Time to look for a remote LeaseSet (when we failed)", "ClientMessages", RATES);
        sm.createRequiredRateStat("client.leaseSetFoundRemoteTime", "Time to look for a remote LeaseSet (when we succeeded)", "ClientMessages", RATES);
        sm.createRateStat("client.leaseSetSkipNegCache", "Send skipped (LS negatively cached; no real search)", "ClientMessages", RATES);
        sm.createRateStat("client.leaseSetSkipStoreReject", "Send skipped (LS just failed store validation; no re-probe)", "ClientMessages", RATES);
        sm.createRateStat("client.leaseSetSkipCooldown", "Send skipped (LS fail cooldown active)", "ClientMessages", RATES);
        sm.createRateStat("client.leaseSetSkipInFlight", "Send skipped (LS lookup already running for this dest)", "ClientMessages", RATES);
        sm.createRateStat("client.leaseSetHoldRetry", "Send held for the LeaseSet lookup already running for this dest", "ClientMessages", RATES);
        sm.createRateStat("client.leaseSetStaleReject", "Send failed (the LeaseSet held no live lease), how far past expiry",
                                         "ClientMessages", RATES);
        // Required, not createRateStat(): the plain form is a no-op unless
        // stat.full is set, and this is the only count of the unacknowledged
        // reply LeaseSet retries once the log line beside it drops to debug.
        sm.createRequiredRateStat(STAT_REPLY_LEASESET_RESEND,
                "Reply LeaseSet re-sent, the peer never acknowledged the last one",
                "ClientMessages", RATES);
        sm.createRequiredRateStat("client.sendAckTime", "Message round trip time (ms)", "ClientMessages", RATES);
        // Required, not createRateStat(): the plain form registers nothing unless
        // stat.full is set, so on a stock router the two rotation counters were
        // absent and the family below could not be read as one measurement.
        sm.createRequiredRateStat("client.sendStallRotate", "Send moved to another outbound tunnel after a stream stalled (count)", "ClientMessages", RATES);
        sm.createRequiredRateStat("client.sendStallRotateNone", "Stall rotation found no alternative outbound tunnel (count)", "ClientMessages", RATES);
        // Required, not createRateStat(): the plain form is a no-op unless
        // stat.full is set, and this is the only record of the rotations the
        // short-LeaseSet gate withholds - the gate logs nothing and returns a
        // no-mark, so without a counter its cost cannot be measured at all.
        sm.createRequiredRateStat(STAT_SEND_STALL_ROTATE_HELD,
                "Stall mark ignored because our own advertised LeaseSet was short (count)",
                "ClientMessages", RATES);
        sm.createRequiredRateStat(STAT_LEASE_PATH_VERDICT,
                "Lease re-picked, no receipt in the client's window (count)",
                "ClientMessages", RATES);
        sm.createRequiredRateStat(STAT_REPLY_TIMEOUT,
                "No receipt for a send, ms waited",
                "ClientMessages", RATES);
        sm.createRequiredRateStat(STAT_LEASE_GATEWAY_HELD_BACK,
                "Leases held out of a send, the gateway holds no session (count)",
                "ClientMessages", RATES);
        // Required, not createRateStat(): the plain form registers nothing unless
        // stat.full is set, and this is the only count of the sends that had no
        // carrying lease at all - the row beside it is throttled per destination, so
        // on a churning pool it cannot be summed back into a rate.
        sm.createRequiredRateStat(STAT_LEASE_NOTHING_CARRIES,
                "Sends that rode a lease known not to carry, none was usable (count)",
                "ClientMessages", RATES);
    }

    public String getName() {return "Outbound client message";}

    public void runJob() {
        if (_to.getEncType() != EncType.ELGAMAL_2048) {
            // Enc type in key cert, proposal 145, unsupported
            dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION);
            return;
        }
        long now = getContext().clock().now();
        if (now >= _overallExpiration) {
            dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED);
            return;
        }
        if (_leaseSet != null && _leaseSet.getType() == DatabaseEntry.KEY_TYPE_META_LS2) {
            // can't send to a meta LS
            dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_META_LEASESET);
            return;
        }

        SendJob success = new SendJob(getContext());
        KademliaNetworkDatabaseFacade kndf = (KademliaNetworkDatabaseFacade) getContext().clientNetDb(_from.calculateHash());
        // set in constructor
        if (_leaseSet != null) {
            // A ReceivedAsPublished copy (e.g. heard via flood on our own
            // floodfill) must be converted to ReceivedAsReply by an explicit
            // remote search before we can send - getNextLease() rejects RAP
            // entries regardless of freshness. Do NOT shortcut fresh RAP
            // leases here: doing so sent every flood-heard destination into
            // getNextLease()'s unconditional RAP rejection.
            if (!kndf.isClientDb() && !_leaseSet.getReceivedAsReply()) {
                if (fetchableLeaseSet(_leaseSet)) {
                    if (_log.shouldInfo()) {
                        _log.info("Stale published LeaseSet, initiating search: [" + _leaseSet.getHash().toShortBase32() + "]");
                    }
                    LookupLeaseSetFailedJob failed = new LookupLeaseSetFailedJob(getContext());
                    kndf.lookupLeaseSetRemotely(_leaseSet.getHash(), success, failed,
                                                getLeaseSetLookupTimeout(), _from.calculateHash());
                } else {dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET);}
                return;
            }
            if (_log.shouldDebug()) {
                _log.debugThrottled(debugKey(_toString, "leaseset-local"),
                                    "LeaseSet for " + _toString + " found locally");
            }
            // Refresh an expiring LeaseSet in the background so the next send to
            // this destination finds a fresh one, and send this message on the
            // leases we already hold.
            //
            // The old trigger was isCurrent(90s) - "expired more than 90s ago" -
            // so it fired only long after the leases were dead. Measured on a live
            // router: all 422 stale-LeaseSet sends across nine log rotations were
            // 7-29s past expiry and none reached 90s, so the refresh never ran and
            // every send to the destination used a dead lease. Starting the search
            // one search-time ahead of expiry is what the comment here has always
            // claimed the check does.
            //
            // This is background cache work, not part of this send: no onFindJob,
            // because re-running the send when the search lands delivered the same
            // payload twice, and no failure job, because a refresh that fails must
            // not fail a message that is already on the wire. A negative-cached key
            // is not searched at all, and the marker below caps the work at one
            // search per lead window per destination.
            long refreshLead = getLeaseSetLookupTimeout();
            if (leaseSetRefreshNeeded(_leaseSet.getLatestLeaseDate(), now, refreshLead) &&
                fetchableLeaseSet(_leaseSet)) {
                Hash toHash = _to.calculateHash();
                Long stamp = _cache.lsRefreshInFlight.get(toHash);
                if (OutboundCache.leaseSetRefreshInFlight(stamp, now)) {
                    if (_log.shouldDebug()) {
                        _log.debug("LeaseSet for " + _toString + " expiring -> Refresh already running, " +
                                   DataHelper.formatDuration(stamp.longValue() - now) + " remaining");
                    }
                } else {
                    _cache.lsRefreshInFlight.put(toHash, Long.valueOf(now + refreshLead));
                    if (_log.shouldInfo()) {
                        long until = _leaseSet.getLatestLeaseDate() - now;
                        _log.info("LeaseSet for " + _toString +
                                  (until >= 0 ? " expires in " + DataHelper.formatDuration(until)
                                              : " expired " + DataHelper.formatDuration(-until) + " ago") +
                                  " -> Refreshing in the background");
                    }
                    // Use lookupLeaseSetRemotely to force a remote lookup (lookupLeaseSet would
                    // find the same expiring LS locally and call success immediately).
                    kndf.lookupLeaseSetRemotely(_leaseSet.getHash(), null, null,
                                                refreshLead, _from.calculateHash());
                }
            }
            success.runJob();
        } else {
            // Skip redundant lookups to destinations that recently failed LS lookup.
            // Multiple concurrent sends to the same dest (e.g. tracker announces from
            // many torrents) would all fail instantly against the negative cache,
            // producing a flood of redundant lines. BUT: for a destination whose
            // LS was valid recently, a missing local copy is usually a transient
            // gap (LS lapsed for a second, then re-stored). Treating that like a
            // confirmed-dead destination produced guaranteed-fail storms: the
            // negative cache made every lookup abort in ~2ms, and the cooldown
            // suppressed all re-searches. So the cooldown only fast-fails dests
            // with no recent validity; a recently-valid dest gets one real
            // (negative-cache-clearing) probe per probe interval.
            Hash toHash = _to.calculateHash();
            // Local destinations never take the cooldown/neg-cache gates:
            // their LeaseSet is mirrored into the main NetDb, a miss is
            // usually a transient mint gap, and holding a 30s fail cooldown
            // here only makes the next send die before the main copy lands.
            boolean isLocalDest = getContext().clientManager().isLocal(toHash);
            Long cooldownEnd = _cache.lsFailCooldown.get(toHash);
            Long inFlightEnd = _cache.lsLookupInFlight.get(toHash);
            Long lastValid = _cache.lsLastValid.get(toHash);
            boolean recentlyValid = lastValid != null && now - lastValid <= OutboundCache.TRANSIENT_GAP_GRACE_MS;
            OutboundCache.LsSkip skip = OutboundCache.leaseSetSendSkip(cooldownEnd, inFlightEnd, now);
            if (!isLocalDest && skip != OutboundCache.LsSkip.NONE) {
                boolean cooling = skip == OutboundCache.LsSkip.COOLDOWN;
                // A search for this destination is already running, so the message
                // waits for it instead of being thrown away. Measured on a live
                // router: 1,766 sends in 62 minutes died here with NO_LEASESET while
                // the search that would have resolved the destination was still
                // running, and every one of them was a streaming SYN the caller then
                // retransmitted for 8-61s before reporting "SYN not acknowledged".
                if (!cooling &&
                    holdForLeaseSetRetry(inFlightEnd.longValue(), now, LS_HOLD_POLL_MS,
                                         "LeaseSet search already running")) {
                    return;
                }
                // The cooldown says that a search recently failed. That is a pace on
                // SEARCHES, not a verdict on this MESSAGE: the send asking now is the
                // re-probe the window exists to pace, so it waits the window out and
                // searches again rather than dying. This used to be limited to
                // destinations whose LeaseSet had been valid inside the transient-gap
                // grace, which left every other destination to the drop below - and a
                // destination we host, or one a browser is loading a page from, is
                // exactly the one whose sends cannot afford to be dropped. 1,828 sends
                // in 62 minutes were refused this way, and 784 of the 959 destinations
                // whose search failed had a LeaseSet again inside the window the
                // cooldown was holding them off.
                if (cooling &&
                    holdForLeaseSetRetry(cooldownEnd.longValue(), now, LS_HOLD_MAX_WAIT_MS,
                                         "Last LeaseSet search failed, re-probing")) {
                    return;
                }
                // Counted apart: a lookup in flight is deduplication of work we are
                // already doing, a cooldown is a destination we decided we cannot
                // reach. Only the second is worth alerting on.
                getContext().statManager().addRateData(cooling ? "client.leaseSetSkipCooldown"
                                                               : "client.leaseSetSkipInFlight", 1);
                if (_log.shouldInfo()) {
                    // Throttled per destination: one destination that cannot be
                    // resolved writes this once per message aimed at it, and the
                    // live log held 209,764 of these lines for a single
                    // destination - 133,338 cooldown and 76,426 in-flight -
                    // while the router was doing nothing else interesting.
                    String why = cooling
                        ? "LeaseSet fail cooldown active, "
                          + DataHelper.formatDuration(cooldownEnd - now)
                        : "LeaseSet lookup in flight, "
                          + DataHelper.formatDuration(inFlightEnd - now);
                    _log.infoThrottled("ls-skip " + toHash.toShortBase32(),
                                       "Skipping send to " + _toString + " -> " + why + " remaining");
                }
                dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET);
                return;
            }
            // Pure neg-cache abort (no real search): do not stack a send cooldown on
            // top of the NetDb negative-cache entry - the cache is already the gate,
            // and a second timer thrashes against the probe windows. recentlyValid
            // clears the cache below and does a real search, so only the non-probe
            // path takes this shortcut.
            if (!isLocalDest && !recentlyValid && kndf.peekNegativeCached(toHash)) {
                getContext().statManager().addRateData("client.leaseSetSkipNegCache", 1);
                // No row here - the failed-lookup job reports this refusal below,
                // worded from the fast-fail code, and the pair wrote 5,616 rows
                // in 92 minutes, 10% of everything the router logged.
                // Fail job sees _leaseSetLookupBegin == 0 and will not record
                // leaseSetFailedRemoteTime; permanent negatives still map to
                // UNSUPPORTED_ENCRYPTION inside the fail job.
                _leaseSetFastFail = KademliaNetworkDatabaseFacade.LOOKUP_FAILED_NEGATIVE_CACHE;
                LookupLeaseSetFailedJob failed = new LookupLeaseSetFailedJob(getContext());
                getContext().jobQueue().addJob(failed);
                return;
            }
            // A LeaseSet that failed store validation under this key is refused by
            // the same check the next time too, so a re-probe buys another copy of
            // the entry that was just rejected. This gate runs before the
            // "recently valid" re-probe below, which clears the negative cache and
            // would otherwise start a fresh search every probe interval - 1,639 of
            // them for one destination in 133 minutes.
            if (!isLocalDest && storeRejectedOnAnyNetDb(kndf, getContext().netDb(), toHash)) {
                getContext().statManager().addRateData("client.leaseSetSkipStoreReject", 1);
                // No row here either - the failed-lookup job below names this
                // gate from the same fast-fail code, once per destination.
                _leaseSetFastFail = KademliaNetworkDatabaseFacade.LOOKUP_FAILED_STORE_REJECTED;
                LookupLeaseSetFailedJob failed = new LookupLeaseSetFailedJob(getContext());
                getContext().jobQueue().addJob(failed);
                return;
            }
            // Mark the lookup in flight before starting it, so the parallel sends
            // this destination is already receiving deduplicate against one search
            // instead of each starting their own. Cleared when the lookup completes,
            // in success and in failure alike, so suppression ends with the search -
            // the stamped end is only a safety net for a completion callback that
            // never runs. The fail cooldown belongs to the failure path, which is
            // the only one that knows what the lookup learned.
            // Not marked on the pure neg-cache path above, or for local dests.
            if (!isLocalDest) {
                _cache.lsLookupInFlight.put(toHash, now + getLeaseSetLookupTimeout());
            }
            if (leaseSetReprobeWanted(recentlyValid, isLocalDest)) {
                // Sweep any transient negative-cache abort so this probe actually
                // searches the network instead of failing in ~2ms. Debug, throttled
                // per destination: 163 rows in 28 minutes, one a minute for each
                // destination whose LeaseSet just aged out, and the search's outcome
                // is already counted by client.leaseSetFoundRemoteTime and
                // client.leaseSetFailedRemoteTime.
                kndf.clearNegativeCache(toHash);
                _log.debugThrottled(debugKey(_toString, "leaseset-reprobe"),
                                    "LeaseSet " + _toString + " missing but recently valid" +
                                    " -> Re-probing with the negative cache cleared");
            } else if (holdForHostedLeaseSetMint(recentlyValid, isLocalDest)) {
                // A destination we host is resolved out of our own store: publish()
                // mirrors the LeaseSet into the main NetDb, and a network search
                // cannot fetch a copy of our own key. So there is nothing to clear
                // and no probe to start - the lookup below queues its own failure in
                // the same millisecond it is called. Measured: 18 of these in one
                // window, every one for a destination this router hosts, each one
                // claiming a re-probe that never ran while the send died.
                // The gap is short and its end is not a mystery - the mirror lands
                // when the pool publishes - so the send waits for it like any other
                // transient reason, instead of being the one case that still drops.
                if (holdForLeaseSetRetry(now + HOSTED_LS_MINT_GAP_HOLD_MS, now,
                                         HOSTED_LS_MINT_GAP_HOLD_MS,
                                         "Our own LeaseSet is not in the NetDb yet")) {
                    return;
                }
                if (_log.shouldInfo()) {
                    _log.infoThrottled(debugKey(_toString, "leaseset-local-mint-gap"),
                                       "LeaseSet for " + _toString +
                                       " missing from our own store -> No remote search possible");
                }
            }
            // Asked before the lookup runs, because these are the very gates the
            // facade is about to test, and a search that fails fills the negative
            // cache the failure line would otherwise blame for its own timeout.
            _leaseSetFastFail = kndf.leaseSetLookupFastFail(toHash);
            _leaseSetLookupBegin = getContext().clock().now();
            if (_log.shouldDebug()) {
                // Our own destination by nickname, never by hash: the hash is a
                // permanent identifier of this router, and the console linkifier reads
                // it as a lease set and links the row to our own destination rather
                // than to the peer the lookup is about.
                String ours = localNickname();
                _log.debug("Starting a LeaseSet lookup for an outbound client message" +
                           " -> To: " + _toString +
                           " * From: " + (ours != null ? '\'' + ours + '\'' : "a local destination"));
            }
            LookupLeaseSetFailedJob failed = new LookupLeaseSetFailedJob(getContext());
            Hash key = _to.calculateHash();
            kndf.lookupLeaseSet(key, success, failed, getLeaseSetLookupTimeout(), _from.calculateHash());
        }
    }

    /**
     * <p>Resolve a human-readable nickname for a destination, if available.
     *
     * @param dest the destination hash to look up
     * @return nickname or null
     */
    private String getDestNickname(Hash dest) {
        return nicknameOf(getContext().tunnelManager().getInboundSettings(dest));
    }

    /**
     * <p>Whether our own LeaseSet still has to travel with a message to this peer.
     * <p>
     * Every outbound client message offers our LeaseSet to the peer as a reply, and the
     * offer is declined whenever we have already delivered a copy at least as new as the
     * one we hold now. Declining is the ordinary outcome, not an exception, and it is
     * reached once per message: one 49 MB download through this router declined the offer
     * 30,315 times in three minutes, which is why the caller reports it at DEBUG through
     * the throttler rather than at INFO.
     *
     * @param delivered the LeaseSet we last delivered to this peer and he acknowledged, or
     *                  null when no reply has been acknowledged for this pair yet
     * @param current our own LeaseSet as the client NetDB holds it now, not null
     * @return true when a copy still has to be sent, because none was acknowledged or ours
     *         is newer than the acknowledged one
     * @since 0.9.72+
     */
    static boolean replyLeaseSetPending(LeaseSet delivered, LeaseSet current) {
        return delivered == null || delivered.getDate() < current.getDate();
    }

    /**
     * <p>The suppressor key for one of this job's recurring per-message lines:
     * one key per destination per condition, so a destination that sends a thousand
     * messages reports the condition once a burst instead of once a message, and a
     * second destination is never hidden behind the first one's counter.
     * <p>Measured on a live router with this class at DEBUG: 38,941 of these lines in
     * 7m 37s - 14,233 lease-set cache hits across 335 destinations, 14,020 lease cache
     * hits across 298, and 10,688 window lines that named no destination at all. Four
     * conditions over 335 destinations is 1,340 keys, under the 4,096-key cap the
     * suppressor holds per logger, and a key evicted at the cap simply starts
     * reporting again.
     *
     * @param dest the target as this job renders it, in brackets
     * @param condition a fixed name for the recurring fact, never a per-message value
     * @return the key to hand to the {@code *Throttled} log methods
     * @since 0.9.72+
     */
    static String debugKey(String dest, String condition) {
        return "outbound-client-msg-" + dest + '-' + condition;
    }

    /**
     * <p>The row for a send refused after the LeaseSet checks, for every reason
     * {@link #getNextLease()} returns a code for - no LeaseSet at all, one held only as
     * published, an expired or malformed one, no encryption type in common.
     * <p>This is the only row for a refused send, so it carries the nickname the
     * operator gave the destination, the part of the row they can act on, and it names
     * both sides of an encryption mismatch. The two type lists are printed only for the
     * refusal they explain: with no LeaseSet held there is nothing to compare our own
     * types against, and 85 rows in one 78-minute window carried our types beside "No
     * LeaseSet" as though they were the reason. A peer's types are left off for the same
     * reason - printing "none" beside "No LeaseSet" reads as a contradiction, when the
     * truth is that we know nothing of the peer at all.
     * <p>The code rides the head in a parenthetical beside the words that name it, the way
     * every mapped status is written. That leaves the segments to the diagnosis, and the
     * common refusal fits one line of the log page instead of two.
     * <p>Our own side is named by its nickname, never by its hash. A destination hash is
     * a permanent identifier of the local destination, and it travels with every log
     * pasted or shipped for help: 47 of these rows in a 30-minute live window all
     * carried the same one, and it links in the console to our own destination, not to
     * the peer the row is about.
     *
     * @param dest the target as this job renders it, in brackets
     * @param nick the destination's nickname from the address book, null when it has
     *             none
     * @param rc the failure code from {@link #getNextLease()}, never 0
     * @param peerTypes the types the peer's LeaseSet offers, or null when we hold no
     *                  LeaseSet and so know nothing about them
     * @param ourTypes the types our own destination can decrypt, as
     *                 {@link #encryptionTypes(Set)} renders them
     * @param ourNick the nickname this router's operator gave our own destination, as
     *                {@link #localNickname()} renders it, null when it has none
     * @return the row - the refusal with its code, then the encryption sides of a
     *         mismatch, laid out by the shared packer so no emitted line runs past the
     *         log page
     * @since 0.9.72+
     */
    static String cannotSendRow(String dest, String nick, int rc, String peerTypes,
                                String ourTypes, String ourNick) {
        List<String> segs = new ArrayList<String>(3);
        // The two type lists explain an encryption refusal and nothing else: for every
        // other code they name a capability that played no part in the send failing.
        if (rc == MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION) {
            if (peerTypes != null) {
                segs.add("Peer encryption: " + peerTypes);
            }
            if (ourTypes != null) {
                segs.add("Our encryption: " + ourTypes);
            }
        }
        if (ourNick != null) {
            segs.add("Our destination: '" + ourNick + '\'');
        }
        return Log.packRow("Cannot send to " + dest +
                           (nick != null ? " ('" + nick + "')" : "") +
                           " -> " + sendFailureName(rc) + " (Status: " + rc + ')',
                           segs.toArray(new String[segs.size()]));
    }

    /**
     * <p>The row for a send refused because the only LeaseSet we hold was received as
     * published, which cannot be sent to.
     * <p>The row used to stop at the condition and name no outcome, so nothing on the
     * line said the send was refused. It stays beside the caller's refusal row because
     * the caller sees only the failure code, and that code reads "No LeaseSet" - true of
     * a destination we hold nothing for, false of one whose LeaseSet we hold as
     * published.
     *
     * @param dest the target as this job renders it, in brackets
     * @param nick the destination's nickname from the address book, null when it has
     *             none
     * @return the row, on one line
     * @since 0.9.72+
     */
    static String publishedOnlyRow(String dest, String nick) {
        return "Only a LeaseSet received as published for " + dest +
               (nick != null ? " ('" + nick + "')" : "") + " -> Failing the send";
    }

    /**
     * <p>The row for a rotation that found nothing better to rotate to - the pool offered
     * only the cached outbound tunnel, so it is evicted and the retry selects again.
     * <p>The tunnel is a segment, not part of the sentence. A nickname and a bracketed hash
     * run to 24 characters on their own and one live router wrote 121 characters of row to
     * say it; the packer moves the whole segment down when the sentence has filled the line.
     *
     * @param dest the target as this job renders it, in brackets
     * @param tunnel the evicted tunnel as {@link TunnelInfo#toShortName()} renders it,
     *               including its leading space, never empty
     * @return the row, every emitted line inside the log page
     * @since 0.9.72+
     */
    static String rotationSaturatedRow(String dest, String tunnel) {
        return Log.packRow("Rotation saturated for " + dest +
                           " -> Evicted the cached outbound tunnel so the retry re-selects",
                           "Tunnel:" + tunnel);
    }


    /**
     * <p>The tunnel this job is routing a message through, named by its role and the
     * nickname of the session it belongs to, with no destination and no brackets.
     * <p>No destination: a reply that goes back out the tunnel the message arrived
     * on belongs to us, so the tunnel's destination is our own, and our own hash
     * in a log line is a permanent identifier that travels with every pasted log
     * and names nothing to the reader. The peer the message is going to is already
     * on the line. No brackets: the console log viewer reads a bracketed token as
     * a hash and links it into the netdb, and a nickname is not a hash.
     *
     * @param tunnel the tunnel being used, never null
     * @return the role and nickname, e.g. "Outbound tunnel ZzzOT", or the
     *         role alone for an exploratory or unnicknamed tunnel
     * @since 0.9.72+
     */
    static String tunnelLabel(TunnelInfo tunnel) {
        StringBuilder buf = new StringBuilder(32);
        buf.append(tunnel.isInbound() ? "Inbound" : "Outbound");
        if (tunnel.getDestination() == null) {
            buf.append(" exploratory tunnel");
        } else {
            // Not "client tunnel": every tunnel this job routes through is a
            // client tunnel unless the branch above says exploratory, and the
            // row needs the 7 characters back to carry its tally on the same line.
            buf.append(" tunnel");
            String nick = tunnel.getDestinationNickname();
            if (nick != null && !nick.isEmpty())
                buf.append(' ').append(nick);
        }
        return buf.toString();
    }

    /**
     * <p>The line for taking back a tunnel this job had set aside because the peer
     * was backlogging it, now that the backlog is gone.
     * <p>Throttled per destination by the caller: one router logged 56 of these in
     * 68 seconds while a pool flapped. The line used to interpolate the tunnel's
     * own {@code toString()}, which named our own destination inside a second
     * pair of brackets nested in a first.
     *
     * @param tunnel the tunnel being reused, never null
     * @param dest the peer the message is going to, as this job renders it, in
     *             brackets
     * @return the message, with no nested brackets and no hash of our own
     *         destination
     * @since 0.9.72+
     */
    static String switchBackMessage(TunnelInfo tunnel, String dest) {
        return "Reusing a tunnel set aside as backlogged -> " + tunnelLabel(tunnel) +
               " * To: " + dest;
    }

    /**
     * <p>The line for moving one destination's sends off the outbound tunnel they
     * were riding. The verb is the one the router already uses for this - the
     * rotation is what {@code router.tunnel.stallRotation} switches on and what
     * {@link net.i2p.util.StallRegistry} marks - and "switching off a tunnel" read
     * as the tunnel being turned off.
     * <p>The destination leads and the arrow points at what was left, because the
     * row used to aim the arrow at the destination itself - {@code Switching away
     * from stalled tunnel -> [dest] * Left: ...} - which is the subject, not the
     * outcome, and the row named no measurement at all. The stall age is the
     * measurement that matters here: it says whether this rotation is the first
     * move after the stream went quiet or a late one, which is what tells a reader
     * whether the rotation is keeping up.
     * <p>Throttled per destination and reason by the caller: 787 rows in one
     * 10-minute window on a router whose one client pool kept stalling, all of
     * them the same pair of names, and 11,361 rows in a 264-minute ring. The tunnel
     * is labelled by role and nickname rather than by its own {@code toString()},
     * which wrapped a nickname and a hash in a second pair of brackets the console
     * linkifier reads as one destination.
     *
     * @param stalled true when a stalled stream moved the sends, false when a
     *                backlog did
     * @param dest the peer the messages are going to, as this job renders it, in
     *             brackets
     * @param tunnel the tunnel being left, never null
     * @param markAgeMs how long ago the destination was marked stalled, or a
     *                  negative value when no mark is in effect - a backlog needs
     *                  no age because a backlog is re-checked on every send
     * @return the message, with no nested brackets and no hash of our own
     *         destination
     * @since 0.9.72+
     */
    static String switchAwayMessage(boolean stalled, String dest, TunnelInfo tunnel, long markAgeMs) {
        return "Rotating " + dest + " off a " + (stalled ? "stalled" : "backlogged") +
               " tunnel -> Left " + tunnelLabel(tunnel) +
               (stalled && markAgeMs >= 0
                ? " * Stalled: " + DataHelper.formatDuration(markAgeMs) + " ago"
                : "");
    }

    /**
     * <p>The row for a guaranteed send's reply arriving, whether it came before the
     * timeout or after it.
     * <p>The elapsed time is an age - the send happened that long ago - so it is
     * written as one. The old key, {@code Send time: 90s}, read as a budget or a
     * duration of the send itself, and a reader comparing it against the reply
     * timeout could not tell which side of the timeout the 90s sat on.
     * <p>The destination is named because a late reply is a per-destination finding:
     * 654 of these rows in 73 minutes on a live router carried no destination at all,
     * so nothing could be said about which peer answers a guaranteed send a minute
     * late. A message with no ID prints no ID segment - {@code -1} is that absence,
     * not a value a reader can use.
     *
     * @param afterTimeout true if the reply came in after the send had already been
     *                     written off as failed, false for the ordinary success
     * @param peer the destination this job sent to, in the bracketed form this job's
     *             own label uses
     * @param messageId the message the reply acknowledges, as the ID this job sent,
     *                  or a negative value when the message has none
     * @param sendAgeMs how long ago the send went out, in ms
     * @param timeoutMs how long the send was allowed to wait for its reply before the
     *                  timeout job gave up on it, from {@link #replyWaitMs(long, long)},
     *                  or a negative value when the send had no timeout to name
     * @return the row on two lines - the finding with the destination it acknowledges,
     *         then the ID (when there is one), the age, and beside it the deadline a
     *         late reply missed and by how much it missed it
     * @since 0.9.72+
     */
    static String replyAckedMessage(boolean afterTimeout, String peer, long messageId,
                                    long sendAgeMs, long timeoutMs) {
        String finding = afterTimeout ? "Reply arrived after the timeout" : "Reply received";
        // The message type spelled out: "DbStoreMsg" is a source abbreviation, and a
        // reader at 3am has the log, not the source.
        return finding + " -> Acknowledged by a DatabaseStoreMessage for " + peer +
               "\n* " + (messageId >= 0 ? "Message ID: " + messageId + " * " : "") +
               "Sent: " + DataHelper.formatDuration(sendAgeMs) + " ago" +
               // The deadline the reply missed and the margin past it. The two ages
               // side by side are the margin: "Sent: 62s ago" alone cannot say whether
               // that is 2s late or 40s, and the margin is the number that says whether
               // the timeout needs tuning or the peer is simply slow. Measured over
               // 11h28m, 2,329 of these rows landed 55s to 65s after the send, crowded
               // around one timeout, and none of them named it. The margin is written
               // out rather than left to be subtracted, because it is also what decides
               // the level - see lateReplyIsWarn().
               (afterTimeout && timeoutMs >= 0
                ? " * Timeout: " + DataHelper.formatDuration(timeoutMs) +
                  " * Late by: " + DataHelper.formatDuration(Math.max(0, sendAgeMs - timeoutMs))
                : "");
    }

    /**
     * <p>How far past its deadline a late reply has to be to be worth a WARN.
     * <p>A reply that lands a second past the deadline says the budget is tight, not
     * that a peer failed, and the deadline is a timeout the router chose itself.
     */
    static final long LATE_WARN_MARGIN_MS = 5 * 1000L;

    /**
     * <p>Whether a reply that arrived after its send was written off as failed is a
     * WARN or a trace-level detail.
     * <p>The live router wrote 19 of these in a single millisecond, for one
     * destination, at WARN, differing only in the message ID: every one of them 0s to
     * 15s past a 55s budget the router had set itself. A reply a hair past that budget
     * is the budget being tight, and the reader has no action in it, so it belongs at
     * DEBUG beside the ordinary success of the same send. A reply well past it says
     * this peer does not answer inside the window, which is a finding.
     *
     * @param sendAgeMs how long ago the send went out, in ms
     * @param timeoutMs the deadline that send was given, or a negative value when it
     *                  had none - the unmeasurable case stays at WARN
     * @return true when the margin past the deadline is worth a WARN
     * @since 0.9.72+
     */
    static boolean lateReplyIsWarn(long sendAgeMs, long timeoutMs) {
        return timeoutMs < 0 || sendAgeMs - timeoutMs >= LATE_WARN_MARGIN_MS;
    }

    /**
     * <p>How long a guaranteed send was allowed to wait for its reply, read from the
     * deadline its timeout job was scheduled for.
     * <p>The job carries no duration of its own - it is scheduled at an absolute time -
     * so the wait is that deadline less the moment the send started. A deadline at or
     * before the start, or a send with no timeout job, yields a negative value: there
     * is no budget to print, and a 0 would read as a send that gave up at once.
     *
     * @param runAtMs when the timeout job was set to fire, 0 when there was no job
     * @param startMs when the send started, in ms
     * @return the wait in ms, or -1 when no deadline can be named
     * @since 0.9.72+
     */
    static long replyWaitMs(long runAtMs, long startMs) {
        return runAtMs > startMs ? runAtMs - startMs : -1;
    }

    /**
     * <p>Reply lease set, checking the cache first.
     *
     * @param force to force including a reply lease set
     * @return lease set or null if we should not send the lease set
     */
    private LeaseSet getReplyLeaseSet(boolean force) {
        LeaseSet newLS = getContext().clientNetDb(_from.calculateHash()).lookupLeaseSetLocally(_from.calculateHash());
        if (newLS == null) {return null;} // punt

        // Don't re-bundle a copy he can still reply on. The ACK path records what
        // he acknowledged in SendSuccessJob; this class records only that a copy
        // went out, so neither a destination that has acknowledged nothing nor
        // one holding an acknowledged copy of ours is re-sent at every message.

        if (!force) {
            LeaseSet ls = _cache.leaseSetCache.get(_hashPair);
            if (!replyLeaseSetPending(ls, newLS)) {
                // The ordinary outcome of every outbound message, so it stays off INFO and
                // is collapsed per peer by the throttler.
                _log.debugThrottled(debugKey(_toString, "leaseset-current"),
                                    "Reply LeaseSet skipped -> Already delivered to " + _toString +
                                    " and still current");
                return null;
            }
            Long sentOn = _cache.replyLeaseSetSentOn.get(_hashPair);
            long now = getContext().clock().now();
            if (replyLeaseSetHoldOff(ls, sentOn, now, REPLY_LEASESET_RESEND_MS)) {
                _log.debugThrottled(debugKey(_toString, "leaseset-sent-recently"),
                                    "Reply LeaseSet skipped -> Bundled a copy to " + _toString +
                                    " " + DataHelper.formatDuration(now - sentOn.longValue()) + " ago");
                return null;
            }
            if (ls != null) {
                if (_log.shouldInfo()) {
                    // Throttled per destination: a reply whose LeaseSet the peer
                    // never acknowledges re-mints a newer copy on every message,
                    // 888 rows in 92 minutes for a handful of destinations.
                    _log.infoThrottled(debugKey(_toString, "leaseset-newer"),
                                       "Reply LeaseSet newer than the copy acknowledged -> " +
                                       "Sending ours to " + _toString);
                }
            } else {
                // Debug, throttled per destination: 520 rows in 28 minutes, one
                // a minute for each of ~20 destinations whose reply LeaseSet is
                // never acknowledged. The count stays visible in the stat; the
                // resend itself is not a finding, it is the retry working.
                getContext().statManager().addRateData(STAT_REPLY_LEASESET_RESEND, 1);
                _log.debugThrottled(debugKey(_toString, "leaseset-unacked-resend"),
                                    "Reply LeaseSet unacknowledged -> Sending again to " + _toString);
            }
        }
        _cache.replyLeaseSetSentOn.put(_hashPair, Long.valueOf(getContext().clock().now()));
        return newLS;
    }

    /**
     * <p>Whether this message may go without a bundle of our own LeaseSet, because
     * one went out recently and the destination can still reply on what it holds.
     * <p>Both halves are needed. The interval alone would hold off a destination
     * whose acknowledged copy has just lost its last live lease; the lease test
     * alone would re-send on every message to a destination that is slow to
     * acknowledge.
     *
     * @param acked the LeaseSet this destination acknowledged, or null when it
     *              has acknowledged nothing
     * @param sentOn when the last copy went out, in ms since the epoch, or null
     *               when nothing has been sent to this pair yet
     * @param now the current time from the router clock, in ms since the epoch
     * @param intervalMs how long one copy is held to be enough
     * @return true to skip this copy, false to bundle one
     * @since 0.9.72+
     */
    static boolean replyLeaseSetHoldOff(LeaseSet acked, Long sentOn, long now,
                                        long intervalMs) {
        return replyLeaseSetRecentlySent(sentOn, now, intervalMs) &&
               ackedCopyCarriesReply(acked, now);
    }

    /**
     * <p>Whether we bundled our own LeaseSet to this destination recently enough to
     * hold off a second copy.
     * <p>A first contact must get the LeaseSet, so the entry is written when the
     * first copy goes out, not when it is acknowledged, and the next
     * {@code intervalMs} of messages ride without it. The caller pairs this with
     * {@link #ackedCopyCarriesReply(LeaseSet, long)}, because holding off is only
     * safe while the destination still has a copy it can reply with.
     *
     * @param sentOn when the last copy went out, in ms since the epoch, or null
     *               when nothing has been sent to this pair yet
     * @param now the current time from the router clock, in ms since the epoch
     * @param intervalMs how long one copy is held to be enough
     * @return true to skip this copy, false to send one
     * @since 0.9.72+
     */
    static boolean replyLeaseSetRecentlySent(Long sentOn, long now,
                                             long intervalMs) {
        return sentOn != null && now - sentOn.longValue() < intervalMs;
    }

    /**
     * <p>Whether the destination can still answer us on a LeaseSet we have already
     * given it, so a second copy may wait for the resend interval.
     * <p>The hold-off used to be gated on the acknowledged cache being empty, so
     * a destination that had acknowledged an older copy of ours - every pair,
     * once our LeaseSet was republished - was bundled a fresh copy with every
     * outbound message: 4,443 of those sends in one live router's log, each
     * labelled "cache expired" on the branch where the cache entry was present.
     * <p>The copy is usable while <em>any</em> lease in it is still in the future, so
     * this reads {@link LeaseSet#getLatestLeaseDate()}. Testing the earliest lease
     * instead - as this method did - declared a destination unable to reply the moment
     * one lease of four lapsed, while it still held three it could route a reply
     * through, and the dispatcher keeps a retired tunnel usable for ten minutes past
     * its lease on top of that. Measured on a live router: 48.9 re-bundled LeaseSets a
     * minute, 159 {@code Reply LeaseSet newer than the copy acknowledged} rows in 15
     * minutes, against a destination whose advertised set turns over every couple of
     * minutes - the resend was keeping pace with our own churn rather than with a peer
     * that had lost the copy.
     *
     * @param acked the LeaseSet this destination acknowledged, or null when it
     *              has acknowledged nothing, in which case the copy already on
     *              the wire is the only one it has and holding off is the whole
     *              point of the resend interval
     * @param now the current time from the router clock, in ms since the epoch
     * @return true when a second copy can wait
     * @since 0.9.72+
     */
    static boolean ackedCopyCarriesReply(LeaseSet acked, long now) {
        return acked == null || acked.getLatestLeaseDate() > now;
    }

    /**
     * <p>Whether a failed LeaseSet lookup should be waited out instead of failed:
     * the key is a destination this router hosts, its LeaseSet is in neither
     * NetDb yet, retries remain, and the message still has a future to be sent
     * into - a retry that lands after the expiry is only a delay.
     *
     * @param fastFail the {@code LOOKUP_*} code captured when the lookup started
     * @param retries how many waits this send has already made
     * @param now the current time from the router clock, in ms since the epoch
     * @param expiration when this message expires, in ms since the epoch
     * @return true to wait and retry instead of reporting a failure
     * @since 0.9.72+
     */
    static boolean mintGapRetryPending(int fastFail, int retries, long now,
                                       long expiration) {
        return (fastFail ==
                KademliaNetworkDatabaseFacade.LOOKUP_FAILED_LOCAL_NOT_STORED ||
                fastFail ==
                KademliaNetworkDatabaseFacade.LOOKUP_FAILED_HOSTED_NOT_PUBLISHED) &&
               retries < MINT_GAP_RETRIES &&
               now + MINT_GAP_RETRY_MS < expiration;
    }

    /**
     * <p>Whether this send should also ask our own client to re-sign the LeaseSet it
     * is waiting for.
     * <p>The republish job nudges on its own cycle, but a destination that has
     * just been resumed has no reason to run that cycle early, and its pool holds
     * tunnels that nothing has asked it to sign. Measured on a live router: the
     * proxy's destination came back at 12:23:07, its LeaseSet was still absent
     * 8 s later, the SYN it had sent was rotated and given up on at 12:23:15, and
     * the client got "could not establish a connection". One request per gap,
     * rate-limited, turns that into a send that finds a LeaseSet.
     *
     * @param lastNudge when this destination was last asked, null if never
     * @param now the current time from the router clock, in ms since the epoch
     * @param intervalMs the minimum time between asks for one destination
     * @return true to send the request
     * @since 0.9.72+
     */
    static boolean mintGapNudgeDue(Long lastNudge, long now, long intervalMs) {
        return lastNudge == null || now - lastNudge.longValue() >= intervalMs;
    }

    /**
     * <p>Names what a send was waiting for, for the line reporting that its reply
     * timeout fired.
     * <p>This job's send timeout only exists when a reply was asked for - it is
     * constructed under {@code wantACK} for the two encryption types, and nowhere
     * else - so the event is never "the send timed out", it is "the reply did not
     * come back". Which reply that is follows from the cipher: a ratchet peer
     * answers with a ratchet reply, and an ElGamal2 peer either answers with proof
     * that the session tags arrived, when tags were sent, or with a plain receipt.
     * Naming it is what makes a timeout storm attributable - one peer accounted for
     * 2,074 of 5,217 reply timeouts in 52 min on a live router, and the old line
     * said only that something had timed out.
     *
     * @param ratchet true when the message was encrypted with ECIES_X25519
     * @param tagsSent true when ElGamal2 session tags were registered for the send
     * @return the phrase naming the awaited reply, lower case for mid-sentence use
     * @since 0.9.72+
     */
    static String replyWaitSubject(boolean ratchet, boolean tagsSent) {
        if (ratchet) {return "ratchet reply";}
        if (tagsSent) {return "tag delivery";}
        return "delivery receipt";
    }

    /**
     * <p>Send a message to a lease.
     * Note: This is generally run inline by {@link #runJob()} above.
     * It is only run on the job queue after a LS lookup.
     */
    private class SendJob extends JobImpl {
        /**
         * <p>Schedules the actual send pass.
         *
         * @param enclosingContext the router context
         */
        public SendJob(RouterContext enclosingContext) {super(enclosingContext);}

        public String getName() {return "Delay OB Client Message Send";}

        public void runJob() {
            if (_leaseSetLookupBegin > 0) {
                long lookupTime = getContext().clock().now() - _leaseSetLookupBegin;
                getContext().statManager().addRateData("client.leaseSetFoundRemoteTime", lookupTime);
            }
            _wantACK = false;
            int rc = getNextLease();
            if (rc == 0) {
                // Clear any LS fail cooldown — destination is reachable again
                Hash toHash = _to.calculateHash();
                _cache.lsFailCooldown.remove(toHash);
                _cache.lsLookupInFlight.remove(toHash);
                _cache.lsLastValid.put(toHash, getContext().clock().now());
                send();
            }
            else {
                // The send was refused and the reason is a number, so name it in words
                // and print both sides of an encryption mismatch. The old line asked
                // "Unsupported encryption?" with a question mark and a bare status:
                // neither type appeared, so the reader could not tell whether the peer
                // publishes no ElGamal key or our own destination is the ElGamal-only
                // one, and those need opposite fixes. This is the row for every code
                // getNextLease() refuses a send for, including a missing LeaseSet. A
                // LeaseSet held only as published writes its own row there too, because
                // the code cannot tell "no LeaseSet" from "one we may not use".
                if (_log.shouldWarn()) {
                    // Throttled per destination and reason: the mismatch is a
                    // property of the destination, not of the message, and an
                    // application that keeps sending at it writes one line per
                    // message. Measured 239 of these lines over 133 minutes from
                    // 10 destinations, 103 of them for one destination inside 11
                    // minutes of app activity - collapsed to one per destination
                    // per window, with the count on the line.
                    _log.warnThrottled(debugKey(_toString, "unbuildable-" + rc),
                                       cannotSendRow(_toString,
                                                     getDestNickname(_to.calculateHash()),
                                                     rc,
                                                     _leaseSet != null ?
                                                     encryptionTypes(_leaseSet) : null,
                                                     encryptionTypes(localSupportedTypes()),
                                                     localNickname()));
                }
                dieFatal(rc);
            }
        }
    }

    /**
     * <p>The encryption types our own destination can decrypt, i.e. the set a peer's
     * lease set must carry a key of for a send to it be possible at all.
     * <p>Falls back to ElGamal only when the session's keys are not in the local
     * key manager. A client session whose destination was created before X25519
     * publishes only an ElGamal key here, so it cannot reach a peer that publishes
     * no ElGamal key in its lease set — a reachability wall, not a transient
     * failure, and the send is torn down rather than retried.
     *
     * @return the accepted encryption types, never null
     * @since 0.9.72+
     */
    private Set<EncType> localSupportedTypes() {
        LeaseSetKeys ourKeys = getContext().keyManager().getKeys(_from);
        return ourKeys != null ? ourKeys.getSupportedEncryption() : LeaseSetKeys.SET_ELG;
    }

    /**
     * <p>Our own destination, named by the nickname this router's operator gave it, or
     * null when it has none.
     * <p>An encryption mismatch has two sides, and only one of them is the peer named on
     * the first line: a session whose destination publishes no ElGamal key cannot reach a
     * peer that publishes nothing else. Without our side named, the reader cannot tell
     * which of the router's destinations is walled out, and the two mismatches need
     * opposite remedies. The nickname answers that without a hash - our own destination
     * hash is a permanent identifier of this router, and the console log viewer would
     * link it to our own destination rather than to the peer the row is about.
     * <p>Both pools are asked: a destination that receives is named by its inbound pool,
     * one that only sends by its outbound pool, and a destination with no pool on this
     * router has no name to give.
     *
     * @return the nickname, or null when our destination has none or is not running a
     *         tunnel on this router
     * @since 0.9.72+
     */
    String localNickname() {
        if (_from == null) {return null;}
        Hash h = _from.calculateHash();
        if (h == null) {return null;}
        TunnelManagerFacade tm = getContext().tunnelManager();
        String nick = nicknameOf(tm.getInboundSettings(h));
        if (nick != null) {return nick;}
        return nicknameOf(tm.getOutboundSettings(h));
    }

    /**
     * <p>The nickname a tunnel pool carries for its destination, or null when there is
     * no pool or it has no name for it.
     *
     * @param settings the pool settings, null tolerated
     * @return the nickname, or null
     * @since 0.9.72+
     */
    private static String nicknameOf(TunnelPoolSettings settings) {
        if (settings == null) {return null;}
        String nick = settings.getDestinationNickname();
        return nick != null && !nick.isEmpty() ? nick : null;
    }

    /**
     * <p>How many outbound tunnels this session's pool can dispatch through right now.
     * <p>Both tunnel failures reported the failure without the pool state, so the
     * reader could not tell an empty pool from a pool whose tunnels were all too
     * lagged to select — the first is a build problem and the second a quality
     * problem, and the router responds to them differently.
     *
     * @return the usable count, or -1 if the tunnel manager is not available
     * @since 0.9.72+
     */
    int outboundTunnelCount() {
        TunnelManagerFacade tm = getContext().tunnelManager();
        return tm != null ? tm.getOutboundClientTunnelCount(_from.calculateHash()) : -1;
    }

    /**
     * <p>The encryption types a lease set offers, as a short readable list.
     * <p>Printed beside the "unsupported encryption" failure so a reader can tell
     * which side of the mismatch is the legacy one — the two cases need opposite
     * fixes, and the failure code alone names neither type.
     *
     * @param ls the lease set to read the keys of, non-null
     * @return the type names separated by {@code /}, or {@code none} when the
     *         lease set carries no encryption key at all
     * @since 0.9.72+
     */
    static String encryptionTypes(LeaseSet ls) {
        List<PublicKey> keys = ls instanceof LeaseSet2 ? ((LeaseSet2) ls).getEncryptionKeys() : null;
        if (keys == null || keys.isEmpty()) {
            PublicKey pk = ls.getEncryptionKey();
            return pk != null ? pk.getType().name() : "none";
        }
        StringBuilder buf = new StringBuilder(keys.size() * 16);
        for (PublicKey pk : keys) {
            if (buf.length() > 0) {buf.append('/');}
            buf.append(pk.getType().name());
        }
        return buf.toString();
    }

    /**
     * <p>The encryption types in a set, as a short readable list, for the same log
     * line as {@link #encryptionTypes(LeaseSet)}.
     *
     * @param types the types to name, non-null
     * @return the type names separated by {@code /}, or {@code none} for an empty
     *         set
     * @since 0.9.72+
     */
    static String encryptionTypes(Set<EncType> types) {
        StringBuilder buf = new StringBuilder(32);
        for (EncType t : types) {
            if (buf.length() > 0) {buf.append('/');}
            buf.append(t.name());
        }
        return buf.length() > 0 ? buf.toString() : "none";
    }

    /**
     * <p>The words for a {@link #getNextLease()} failure code.
     * <p>A bare status integer is not a finding: the reader has no source open at
     * 3am, and the words for these codes are already in the tree.
     *
     * @param rc a {@link MessageStatusMessage} send-failure code
     * @return a short capitalised reason phrase, never null
     * @since 0.9.72+
     */
    static String sendFailureName(int rc) {
        switch (rc) {
            case MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION:
                return "No encryption type in common";
            case MessageStatusMessage.STATUS_SEND_FAILURE_META_LEASESET:
                return "Meta LeaseSet cannot receive messages";
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_LEASESET:
                return "Malformed LeaseSet";
            case MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED_LEASESET:
                return "Expired LeaseSet";
            case MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET:
                return "No LeaseSet";
            case MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS:
                return "No outbound tunnel";
            default:
                return "Send rejected";
        }
    }

    /**
     * <p>Pure decision: which send-failure code a LeaseSet we already hold deserves
     * when it cannot carry the message.
     * <p>The two conditions used to share one code. A LeaseSet that arrived and
     * parsed but whose leases are all past their end date is an <b>expired</b>
     * destination — status 20, what that code was defined for — while an entry
     * that is not a LeaseSet we could send to at all is a <b>malformed</b> one,
     * status 19. The distinction is not cosmetic: the client library keeps its own
     * copy of each string, so the stale case reached the user as "Local router
     * failure" and the log as "Malformed LeaseSet", sending the reader off to
     * check a destination that was simply not publishing.
     *
     * @param lsType the entry's key type, a {@link DatabaseEntry} key type
     * @return {@link MessageStatusMessage#STATUS_SEND_FAILURE_EXPIRED_LEASESET} for
     *         a LeaseSet or LS2 entry, otherwise
     *         {@link MessageStatusMessage#STATUS_SEND_FAILURE_BAD_LEASESET}
     * @since 0.9.72+
     */
    static int noLiveLeaseFailureCode(int lsType) {
        if (lsType == DatabaseEntry.KEY_TYPE_LEASESET || lsType == DatabaseEntry.KEY_TYPE_LS2) {
            return MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED_LEASESET;
        }
        return MessageStatusMessage.STATUS_SEND_FAILURE_BAD_LEASESET;
    }

    /**
     * <p>Choose a lease from his leaseset to send the message to.
     * <p>
     * Side effects:
     * Sets _lease.
     * Sets _wantACK if it's new or changed.
     * Sets _encryptionKey.
     * <p>
     * Does several checks to see if we can actually send to this leaseset,
     * and returns nonzero failure code if unable to.
     *
     * @return 0 on success, or a MessageStatusMessage failure code
     */
    private int getNextLease() {
        // set in runJob if found locally
        KademliaNetworkDatabaseFacade kndf = (KademliaNetworkDatabaseFacade) getContext().clientNetDb(_from.calculateHash());
        if (_leaseSet == null || (!kndf.isClientDb() && _leaseSet.getReceivedAsPublished())) {
            if (_leaseSet == null) {
                // shouldn't happen
                _leaseSet = kndf.lookupLeaseSetLocally(_to.calculateHash());
                if (_leaseSet == null) {
                    // No row here. The caller writes one for every nonzero code this
                    // method returns, throttled per destination and status, and it
                    // already says "No LeaseSet" with the status beside it. This event
                    // was being written twice: 61 rows here and 40 there in 21 minutes
                    // on a live router, and for one send both rows carried the same
                    // millisecond and the same thread.
                    return MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET;
                }
            }
            if (!kndf.isClientDb() && _leaseSet.getReceivedAsPublished()) {
                if (_log.shouldWarn()) {
                    String nick = getDestNickname(_to.calculateHash());
                    _log.warn(publishedOnlyRow(_toString, nick));
                }
                return MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET;
            }
        }

        int lsType = _leaseSet.getType();
        // Can't send to a meta LS.
        // TODO Encrypted LS2 must have been previously decrypted.
        if (lsType != DatabaseEntry.KEY_TYPE_LEASESET &&
            lsType != DatabaseEntry.KEY_TYPE_LS2) {
            if (lsType == DatabaseEntry.KEY_TYPE_META_LS2) {
                return MessageStatusMessage.STATUS_SEND_FAILURE_META_LEASESET; // can't send to a meta LS
            }
            return MessageStatusMessage.STATUS_SEND_FAILURE_BAD_LEASESET;
        }

        // select an encryption key from the leaseset
        Set<EncType> supported = localSupportedTypes();
        _encryptionKey = _leaseSet.getEncryptionKey(supported);
        if (_encryptionKey == null) {
            if (_leaseSet.getEncryptionKey() != null) {
                return MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION;
            }
            return MessageStatusMessage.STATUS_SEND_FAILURE_BAD_LEASESET; // no keys at all?
        }

        // Use the same lease if it's still good
        // Even if _leaseSet changed, _leaseSet.getEncryptionKey() didn't...
        Lease cached = _cache.leaseCache.get(_hashPair);
        // The leg that decides whether the message reaches the destination is the
        // lease - the dispatch hands the message to our outbound gateway tagged
        // with the lease's tunnel id and gateway. Every path-rotation signal the
        // client raises (a stalled stream, a SYN re-sent past
        // Connection.SYN_RESEND_ROTATION_SENDS) moves only the outbound tunnel,
        // so the leg that broke is never changed. Measured on a live router:
        // 72,776 lease-cache hits for one destination in four minutes against two
        // lease changes, while the pool underneath it pruned, rejected and topped
        // up its tunnels continuously. Honour the marker on this leg too.
        if (cached != null && SendMessageOptions.getFreshConnection(_clientMessage.getFlags())) {
            _cache.leaseCache.remove(_hashPair, cached);
            _log.debugThrottled(debugKey(_toString, "lease-rotate-fresh"),
                                "Leaving the cached lease for " + _toString +
                                " -> The client asked for a fresh path");
            _leaseDropped = cached;
            cached = null;
        }
        _lease = cached;
        if (_lease != null) {
            // if outbound tunnel length == 0 && lease.firsthop.isBacklogged() don't use it ??
            if (!_lease.isExpired(Router.LEASE_FUDGE_FACTOR / 4)) {
                // see if the current leaseSet contains the old lease, so that if the dest removes
                // it (due to failure for example) we won't continue to use it.
                for (int i = 0; i < _leaseSet.getLeaseCount(); i++) {
                    Lease lease = _leaseSet.getLease(i);
                    // Don't use Lease.equals(), as that compares expiration time too,
                    // and that time may change in subsequent publication
                    if (sameLease(_lease, lease)) {
                        if (_log.shouldDebug()) {
                            _log.debugThrottled(debugKey(_toString, "lease-cache-hit"),
                                                "Lease for " + _toString + " found in cache");
                        }
                        // This send is riding a lease an earlier send picked, so a
                        // receipt that does not come back says something about that
                        // leg - which is what the path verdict in DispatchJob needs
                        // to know.
                        _leaseWasCached = true;
                        return 0;
                    }
                }
            }
            // remove only if still equal to _lease (concurrent)
            _cache.leaseCache.remove(_hashPair, _lease);
            // Routine cache bookkeeping - 139 rows in one 10-minute window, and
            // the send it belongs to is reported by the rows that follow it.
            _log.debugThrottled(debugKey(_toString, "lease-cache-expired"),
                                "Lease for " + _toString + " expired from cache");
        }

        // A lease whose tunnel has ended cannot carry the message: the peer's
        // router has dropped that tunnel, so the send goes nowhere and comes back
        // as a delivery timeout. The second pass here used to widen the clock-skew
        // fudge from a quarter of LEASE_FUDGE_FACTOR to the whole 30s and send
        // anyway. On a live router that was 301 sends in 79 minutes to two
        // destinations, followed by 3,226 streaming resends and never one
        // acknowledged SYN-ACK - the stale send bought nothing and hid the fact
        // that the destination was unreachable until the message itself expired.
        long now = getContext().clock().now();
        List<Lease> leases = liveLeases(_leaseSet, now, LEASE_LIVE_FUDGE_MS);
        // A rotation that lands back on the lease it just left has changed
        // nothing, so take that one out of the draw when the LeaseSet offers a
        // second live lease.
        leases = leasesExcluding(leases, _leaseDropped);

        if (leases.isEmpty()) {
            long staleFor = staleLeaseAgeMs(_leaseSet, now);
            getContext().statManager().addRateData("client.leaseSetStaleReject", staleFor);
            // Throttled per condition, not per destination: a destination with a
            // dead LeaseSet is retried by the client for as long as it is alive,
            // and the row above is the whole finding.
            if (_log.shouldWarn()) {
                _log.warnThrottled("clientjob-stale-leaseset",
                                   "Stale LeaseSet for " + _toString +
                                   " -> Failing the message, no live lease" +
                                   " * Expired: " + DataHelper.formatDuration(staleFor) +
                                   " * Leases: " + _leaseSet.getLeaseCount());
            }
            if (_log.shouldDebug()) {
                String nick = getDestNickname(_to.calculateHash());
                _log.debug("No live lease in the LeaseSet for " + _toString +
                           (nick != null ? " ('" + nick + "')" : ""));
            }
            // EXPIRED, not BAD: the entry arrived and parsed, and what failed is
            // that every lease in it is past its end date and no replacement
            // landed. See noLiveLeaseFailureCode() for why the two codes are not
            // interchangeable.
            return noLiveLeaseFailureCode(_leaseSet.getType());
        }

        // randomize the ordering (so leases with equal # of failures per next sort are randomly ordered)
        if (leases.size() > 1) {Collections.shuffle(leases, getContext().random());}

        // Drop the leases that cannot carry this message before the draw below, which
        // is a draw among what is left. A lease naming one of our own tunnels is an
        // instruction to reach us through that tunnel's gateway, and if the transport
        // holds no session to that gateway the message cannot arrive: it dies in
        // transit and comes back as a reply timeout. Measured on a live router on
        // 2026-12-22 over 35 minutes, 51 published leases named a gateway this router
        // held no session to, and the sends that rode them are the 16s SYN floor of
        // the self-connect failures - the pool had already lost those sessions and the
        // LeaseSet everyone was holding still named them.
        //
        // A gateway that is not one of our hops is left in the draw: we hold no
        // evidence either way about a peer we never talk to, and the anonymity
        // concern noted below is a real one for a destination that is not ours.
        CommSystemFacade comm = getContext().commSystem();
        // The hop set lives on the pool manager, and the context hands out the tunnel
        // manager as its interface, so resolve it once per send. Without it we have no
        // evidence about any gateway and the draw is left alone.
        TunnelManagerFacade tunnels = getContext().tunnelManager();
        final TunnelPoolManager pools = tunnels instanceof TunnelPoolManager
                                        ? (TunnelPoolManager) tunnels : null;
        // A destination this router hosts answers on its own inbound tunnels, so a lease
        // naming a tunnel the pool has already replaced loses the handshake - the SYN
        // leaves over a healthy outbound leg and the reply has nowhere to land.
        final boolean hosted = isLocallyHostedDestination(_to);
        // One pass, two questions per lease, and the answers kept: the draw below and
        // the row for the case where nothing is left both need them, and re-asking the
        // pool manager and the transport a second time would double a per-send scan of
        // every inbound pool on this router.
        int[] gates = leaseGateFlags(leases,
                                     l -> gatewayCarriesBytes(pools != null &&
                                                              pools.isOurTunnelHop(l.getGateway()),
                                                              comm.isEstablished(l.getGateway())),
                                     l -> leaseStillReturnsToUs(l, hosted, pools, now));
        List<Lease> carrying = new ArrayList<>(leases.size());
        int noSession = 0;
        int tunnelGone = 0;
        for (int i = 0; i < leases.size(); i++) {
            if ((gates[i] & (GATEWAY_REACHABLE | TUNNEL_HELD)) == (GATEWAY_REACHABLE | TUNNEL_HELD)) {
                carrying.add(leases.get(i));
            } else if ((gates[i] & TUNNEL_HELD) == 0) {
                tunnelGone++;
            } else {
                noSession++;
            }
        }
        if (carrying.size() < leases.size()) {
            int held = leases.size() - carrying.size();
            getContext().statManager().addRateData(STAT_LEASE_GATEWAY_HELD_BACK, held);
            if (carrying.isEmpty()) {
                // Nothing is left to draw, so the send rides a lease this router already
                // knows cannot deliver. That is the whole finding of a self-connect that
                // spends its connect floor and never gets a SYN-ACK, and until now it
                // wrote no row at all: the partial case above is throttled debug, and the
                // send itself reports only as a reply timeout some 16s later.
                getContext().statManager().addRateData(STAT_LEASE_NOTHING_CARRIES, held);
                if (_log.shouldInfo()) {
                    _log.infoThrottled(debugKey(_toString, "lease-nothing-carries"),
                                       nothingCarriesLine(_toString, leases.size(), noSession,
                                                          tunnelGone));
                }
            } else if (_log.shouldDebug()) {
                _log.debugThrottled(debugKey(_toString, "lease-gateway-dead"),
                                    "Holding leases for " + _toString +
                                    " -> Gateways of ours with no session: " + held +
                                    " * Leases kept: " + carrying.size());
            }
            // Only a narrowing. When nothing carries, the draw keeps the full list: the
            // send still has to ride some lease, and failing the message because our own
            // evidence is pessimistic would be worse than a send that may still land.
            if (!carrying.isEmpty()) {leases = carrying;}
        }

        // Avoid a lease on a gateway we think is unreachable, if possible
        int skipped = 0;
        for (int i = 0; i < leases.size(); i++) {
            Lease l = leases.get(i);
            /*
             * Anonymity concerns with this, as the dest could act unreachable just to us, then look at our lease selection.
             * Let's just look at whether the gw thinks it is unreachable instead - unfortunately the "U" is rarely seen.
             * if (!getContext().commSystem().wasUnreachable(l.getGateway())) {
             */
            RouterInfo ri = getContext().netDb().lookupRouterInfoLocally(l.getGateway());
            if (ri == null || ri.getCapabilities().indexOf(Router.CAPABILITY_UNREACHABLE) < 0) {
                _lease = l;
                break;
            }
            if (_log.shouldWarn()) {
                skipped++;
                _log.warnThrottled("clientjob-skip-unreachable-gateway",
                                   skipGatewayRow(l.getGateway().toShortBase64(), _toString,
                                                  skipped, leases.size()));
            }
        }
        if (_lease == null) {
            _lease = leases.get(0);
            // Every lease failed the reachability check, so the row says what the
            // job does next rather than shouting at the adjective. Throttled per
            // destination: 1,695 of these rows in 11h28m came from 67 destinations,
            // and two of them wrote 1,177 - a destination whose leases are all
            // unreachable warns on every send to it, and the next send is not news.
            if (_log.shouldWarn()) {
                _log.warnThrottled(debugKey(_toString, "no-reachable-lease"),
                                   "No reachable lease for " + _toString +
                                   " -> Sending on the first lease");
            }
        }
        if (cacheChosenLease(_lease, carrying)) {
            _cache.leaseCache.put(_hashPair, _lease);
            // Routine cache bookkeeping - 812 rows in one 10-minute window, one per
            // send that had to pick a lease. The send's outcome is its own row.
            _log.debugThrottled(debugKey(_toString, "lease-cache-add"),
                                "Lease for " + _toString + " added to cache");
        } else {
            // Every live lease failed a carrying question, so the one this send rides is
            // known not to deliver, and caching it would pin that choice to the
            // (from, to) pair for the life of the connection: the next send reads the
            // cache before it re-draws, so a pool that republishes a working set a second
            // later buys nothing. Dropping any stale entry is part of it - if a lease was
            // cached before, it is one of the leases just held back.
            _cache.leaseCache.remove(_hashPair);
        }
        _wantACK = true;
        return 0;
    }

    /**
     * <p>The row for a lease passed over because its gateway is one this router believes
     * is unreachable.
     * <p>The old row named two identifiers and nothing else - "Skipping an unreachable
     * gateway [TjEG4t] for [e5s66ncj]" - so the reader could not tell how many of the
     * destination's leases were being passed over, whether any lease was left to send on,
     * or that the gateway was skipped on this router's evidence alone. The count is what
     * separates a single bad lease from a destination whose whole lease set is
     * unreachable, which is the case the next row then reports.
     *
     * @param gateway the skipped gateway's 6-character base64 tag, without brackets
     * @param dest the target destination as this job renders it, already bracketed
     * @param skipped how many of the destination's leases have been passed over so far,
     *                including this one, at least 1
     * @param total how many live leases the destination has, at least {@code skipped}
     * @return the row, never null
     * @since 0.9.72+
     */
    static String skipGatewayRow(String gateway, String dest, int skipped, int total) {
        return "Skipping an unreachable gateway -> " + dest +
               " * Gateway: [" + gateway + ']' +
               " * Leases skipped: " + skipped + " of " + total;
    }

    /**
     * <p>Pure decision: may the lease this send chose go into the per-pair lease cache?
     * <p>Only a lease that passed the carrying questions may. The cache is read before
     * the draw on every later send of the same pair, so a cached lease is not just this
     * send's choice - it is the choice for every send until the pair's LeaseSet changes.
     * Measured on a live router on 2026-12-23: a hosted destination's published leases
     * named gateways this router held no session to, every send held them all back, and
     * the send still cached one - 31 of 33 connects to that destination then gave up with
     * an unanswered SYN, each later send re-riding the lease the first one had already
     * proved dead, while the pool underneath republished on its own cadence.
     * <p>Not caching costs a re-draw per send, which is a shuffle over at most a handful
     * of leases and the same lookups the send already paid for.
     *
     * @param chosen the lease this send settled on, may be null
     * @param carrying the live leases that can carry the message, empty when none of
     *                 them can - the draw then keeps the full list and the chosen lease
     *                 is one known not to deliver
     * @return true to cache it for the pair, false to leave the pair uncached so the
     *         next send asks again
     * @since 0.9.72+
     */
    static boolean cacheChosenLease(Lease chosen, List<Lease> carrying) {
        return chosen != null && carrying.contains(chosen);
    }

    /**
     * <p>Clock-skew allowance for a lease's end date, a quarter of
     * {@link Router#LEASE_FUDGE_FACTOR}.
     * <p>Small on purpose. The allowance exists because our clock and the
     * destination's clock disagree by some seconds; it is not a licence to use a
     * dead tunnel, which is what the full 30 seconds became.
     *
     * @since 0.9.72+
     */
    static final long LEASE_LIVE_FUDGE_MS = Router.LEASE_FUDGE_FACTOR / 4;

    /**
     * <p>The leases of a LeaseSet that can still carry a message - those whose end
     * date, plus the clock-skew allowance, has not passed.
     * <p>
     * Pure decision: the clock is a parameter, so the boundary is unit-testable.
     *
     * @param leaseSet the LeaseSet we hold for the destination
     * @param now current router time in ms
     * @param fudgeMs clock-skew allowance in ms
     * @return the live leases, in the order the LeaseSet lists them, empty if
     *         every lease has ended
     * @since 0.9.72+
     */
    static List<Lease> liveLeases(LeaseSet leaseSet, long now, long fudgeMs) {
        List<Lease> rv = new ArrayList<>(leaseSet.getLeaseCount());
        for (int i = 0; i < leaseSet.getLeaseCount(); i++) {
            Lease lease = leaseSet.getLease(i);
            if (lease.getEndTime() + fudgeMs >= now) {rv.add(lease);}
        }
        return rv;
    }

    /**
     * <p>Pure decision: can this lease's gateway still carry a message toward us?
     * <p>Evidence, not a guess. A gateway that carries one of our tunnels is a peer we
     * are meant to hold a transport session to, so the transport's answer about that
     * session is a fact about the lease: with no session, bytes handed to that gateway
     * never reach the tunnel it names. A gateway that is not one of our hops is a peer
     * we never talk to directly - the message reaches it through the destination's own
     * path - so we know nothing about it and the lease stays in the draw. Biasing the
     * choice among peers we have no evidence on would also tell a destination which of
     * its gateways we are connected to.
     *
     * @param ourTunnelHop the lease's gateway carries one of this router's tunnels
     * @param gatewayEstablished this router currently holds a transport session to the
     *                           lease's gateway
     * @return true unless the lease is known to be unable to deliver
     * @since 0.9.72+
     */
    static boolean gatewayCarriesBytes(boolean ourTunnelHop, boolean gatewayEstablished) {
        return !ourTunnelHop || gatewayEstablished;
    }

    /**
     * <p>Pure decision: does this lease's tunnel still lead back to us?
     * <p>Only asked for a destination this router hosts. A hosted destination's reply -
     * a SYN-ACK, an ACK, a body byte - arrives over one of our own inbound tunnels, and
     * the lease is what names it. The LeaseSet a sender works from is a copy, so a lease
     * can name a tunnel the pool replaced seconds ago, and then the reply has nowhere to
     * land: measured on a live router on 2026-12-22, a self-connect re-sent its SYN ten
     * times across eight legs and never completed the handshake while that destination's
     * inbound tunnels timed out 45 builds in 19 minutes.
     * <p>For any other destination the question is unanswerable and unasked - we do not
     * hold the far side's inbound tunnels, and holding back a lease we cannot verify
     * would bias the draw on nothing.
     *
     * @param locallyHosted the destination is one this router hosts itself
     * @param weHoldTheTunnel a live inbound tunnel here is the one the lease names
     * @return true unless the lease is known to name a tunnel we no longer have
     * @since 0.9.72+
     */
    static boolean leaseReturnsToUs(boolean locallyHosted, boolean weHoldTheTunnel) {
        return !locallyHosted || weHoldTheTunnel;
    }

    /**
     * <p>Asks the router the question {@link #leaseReturnsToUs(boolean, boolean)} answers,
     * for one lease, and asks it only where it can be answered.
     * <p>The pool scan is deliberately behind the hosted test: a send to a foreign
     * destination would otherwise walk every inbound pool on this router, for every
     * lease, on every message, to learn nothing.
     *
     * @param lease the lease being considered, its gateway and tunnel id name the tunnel
     * @param locallyHosted the destination is one this router hosts itself
     * @param pools the pool manager, null if the context does not expose one
     * @param now current time in ms, to exclude a tunnel already past its end
     * @return true unless the lease is known to name a tunnel we no longer hold
     * @since 0.9.72+
     */
    private boolean leaseStillReturnsToUs(Lease lease, boolean locallyHosted,
                                          TunnelPoolManager pools, long now) {
        if (!locallyHosted) {return true;}
        return leaseReturnsToUs(true, pools != null &&
                                     pools.holdsAdvertisedTunnel(lease.getGateway(),
                                                                 lease.getTunnelId(), now));
    }

    /**
     * <p>{@link #leaseGateFlags} bit for a lease whose gateway can still take
     * bytes from us - see {@link #gatewayCarriesBytes(boolean, boolean)}.
     *
     * @since 0.9.72+
     */
    static final int GATEWAY_REACHABLE = 1;

    /**
     * <p>{@link #leaseGateFlags} bit for a lease whose tunnel still leads back
     * to us - see {@link #leaseReturnsToUs(boolean, boolean)}.
     *
     * @since 0.9.72+
     */
    static final int TUNNEL_HELD = 2;

    /**
     * <p>Asks both carrying questions of every live lease, once each, and returns the
     * answers as one bit set per lease.
     * <p>
     * One pass rather than a filter and then a recount: the two questions are a
     * transport session lookup and, for a destination we host, a scan of this router's
     * inbound pools, and this runs on every client message. The caller needs the
     * per-lease answers anyway - the draw wants the leases that passed both, and the
     * row for the case where none did has to say <em>why</em> none did.
     *
     * @param leases live leases, already shuffled by the caller
     * @param gatewayReachable whether one lease's gateway can still take bytes from us
     * @param tunnelHeld whether one lease's tunnel still leads back to us
     * @return one bit set per lease, in the caller's order, {@link #GATEWAY_REACHABLE}
     *         and {@link #TUNNEL_HELD} as each question is answered yes
     * @since 0.9.72+
     */
    static int[] leaseGateFlags(List<Lease> leases, Predicate<Lease> gatewayReachable,
                                Predicate<Lease> tunnelHeld) {
        int[] rv = new int[leases.size()];
        for (int i = 0; i < leases.size(); i++) {
            Lease lease = leases.get(i);
            int flags = 0;
            if (gatewayReachable.test(lease)) {flags |= GATEWAY_REACHABLE;}
            if (tunnelHeld.test(lease)) {flags |= TUNNEL_HELD;}
            rv[i] = flags;
        }
        return rv;
    }

    /**
     * <p>The row for a send that had to ride a lease this router already knows cannot
     * deliver: every live lease in the destination's LeaseSet failed one of the two
     * carrying questions.
     * <p>
     * This is the finding a failed self-connect leaves nowhere else. The send itself
     * reports only as a reply timeout some 16s later, and the streaming side that gives
     * up on the SYN cannot see leases at all - so without this row, a destination whose
     * advertised leases all name a gateway we hold no session to, or a tunnel the pool
     * replaced, is indistinguishable from one that is simply slow. Measured on a live
     * router on 2026-12-23: 31 of 33 connects to a destination this router hosts gave up
     * with an unanswered SYN while its published LeaseSet named gateways the router held
     * no session to, and nothing in the log said so.
     *
     * @param dest the destination as its bracketed base32 hash
     * @param leaseCount live leases the send had to choose among
     * @param noSession how many of them name one of our hops the transport holds no
     *                  session to
     * @param tunnelGone how many name a tunnel this pool no longer holds
     * @return the log entry, never null, wrapped onto one continuation line
     * @since 0.9.72+
     */
    static String nothingCarriesLine(String dest, int leaseCount, int noSession, int tunnelGone) {
        return "No live lease for " + dest + " can carry this send -> Riding one we know is dead" +
               "\n* Leases: " + leaseCount + " * No session to gateway: " + noSession +
               " * Tunnel no longer ours: " + tunnelGone;
    }

    /**
     * <p>Whether two entries name the same tunnel at the same gateway.
     * <p>{@link Lease#equals} also compares the end date, which a destination
     * changes when it re-publishes the same tunnel, so it cannot recognise a
     * lease across publishes - the cache-hit test in {@link #getNextLease()} and
     * the rotation in {@link #leasesExcluding} both need the identity without
     * the clock.
     *
     * @param a one lease, may be null
     * @param b the other lease, may be null
     * @return true only if both name the same tunnel id at the same gateway
     * @since 0.9.72+
     */
    static boolean sameLease(Lease a, Lease b) {
        return a != null && b != null &&
               a.getTunnelId().equals(b.getTunnelId()) &&
               a.getGateway().equals(b.getGateway());
    }

    /**
     * <p>The leases to draw from after one has just been left behind.
     * <p>A rotation that draws the same lease back has changed nothing about the
     * path, and the client that asked for a fresh path would be answered with
     * the leg it was trying to escape. A destination publishes several leases,
     * so excluding one normally leaves a real choice; when it does not - the
     * LeaseSet holds one live lease, or every other lease has ended - the
     * original list is returned, because riding the only leg available beats
     * failing the send.
     *
     * @param leases the live leases, in any order, never null
     * @param avoid the lease just left behind, null when no rotation was asked for
     * @return the leases to draw from, never null and never empty if the input
     *         was not empty
     * @since 0.9.72+
     */
    static List<Lease> leasesExcluding(List<Lease> leases, Lease avoid) {
        if (avoid == null || leases.size() < 2) {return leases;}
        List<Lease> rv = new ArrayList<>(leases.size());
        for (Lease l : leases) {
            if (!sameLease(l, avoid)) {rv.add(l);}
        }
        return rv.isEmpty() ? leases : rv;
    }

    /**
     * <p>How long ago the newest lease in a LeaseSet ended, 0 if it is still live.
     * This is how stale the LeaseSet is: the only lease that could still be
     * usable is the last one to end.
     *
     * @param leaseSet the LeaseSet we hold for the destination
     * @param now current router time in ms
     * @return the age past the last lease's end, in ms, never negative
     * @since 0.9.72+
     */
    static long staleLeaseAgeMs(LeaseSet leaseSet, long now) {
        return Math.max(0, now - leaseSet.getLatestLeaseDate());
    }

    /**
     * <p>We couldn't even find the leaseSet, so die.
     */
    private class LookupLeaseSetFailedJob extends JobImpl {
        /**
         * <p>Schedules handling of a failed lease set lookup.
         *
         * @param enclosingContext the router context
         */
        public LookupLeaseSetFailedJob(RouterContext enclosingContext) {super(enclosingContext);}
        public String getName() {return "Timeout OB Client Message Lease Lookup";}
        public void runJob() {
            long lookupTime = _leaseSetLookupBegin > 0 ?
                              getContext().clock().now() - _leaseSetLookupBegin : 0;
            if (lookupTime > 0) {
                getContext().statManager().addRateData("client.leaseSetFailedRemoteTime", lookupTime);
            }

            long failNow = getContext().clock().now();
            if (mintGapRetryPending(_leaseSetFastFail, _mintGapRetries,
                                    failNow, _overallExpiration)) {
                _mintGapRetries++;
                Hash localKey = _to.calculateHash();
                boolean nudged = mintGapNudgeDue(_mintGapNudges.get(localKey), failNow,
                                                 MINT_GAP_NUDGE_MS);
                if (nudged) {
                    _mintGapNudges.put(localKey, failNow);
                    // The republish cycle may not run for another interval and the
                    // pool has no reason to sign anything until asked, so the send
                    // that found the gap is the one that closes it.
                    getContext().clientManager().requestLeaseSet(localKey, null);
                }
                if (_log.shouldInfo()) {
                    _log.info("LeaseSet lookup failed for " + _toString +
                              " -> Retrying, our own LeaseSet is not published yet" +
                              "\n* Attempt: " + _mintGapRetries + " of " + MINT_GAP_RETRIES +
                              " * Wait: " + DataHelper.formatDuration(MINT_GAP_RETRY_MS) +
                              (nudged ? " * Re-sign: requested" : ""));
                }
                // The send itself, re-queued behind the wait, not this job. Only
                // the lookup has run so far, so the retry cannot duplicate a
                // payload, and the expiry check at the top of runJob() ends the
                // loop if the republish does not land.
                OutboundClientMessageOneShotJob.this.requeue(MINT_GAP_RETRY_MS);
                return;
            }

            int cause;
            boolean provedUnusable =
                getContext().clientNetDb(_from.calculateHash()).isNegativeCachedForever(_to.calculateHash());
            if (provedUnusable) {
                if (_log.shouldWarn()) {
                    _log.warn("Cannot send to " + _toString + " -> Unsupported Signature type");
                }
                cause = MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION;
            } else {
                if (_log.shouldInfo()) {
                    // One row per destination per minute: a destination held in
                    // the negative cache writes this once per message aimed at
                    // it, and 2,808 rows in 92 minutes came from a handful of
                    // them. The gate is named from the fast-fail code, so the
                    // reason cannot drift from the branch that refused the send.
                    if (_leaseSetLookupBegin > 0) {
                        _log.infoThrottled(debugKey(_toString, "leaseset-lookup-failed"),
                                           "LeaseSet lookup failed for " + _toString +
                                           " -> " + fastFailText() +
                                           " * Elapsed: " + DataHelper.formatDuration(lookupTime));
                    } else {
                        // No search ran at all, so a duration would be nonsense.
                        _log.infoThrottled(debugKey(_toString, "leaseset-lookup-failed"),
                                           "LeaseSet lookup skipped for " + _toString +
                                           " -> " + fastFailText());
                    }
                }
                cause = MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET;
            }
            // The search is over, so stop deduplicating against it. Only a search
            // that ran earns a cooldown: the pure neg-cache shortcut leaves that to
            // the NetDb negative cache, which is already the gate. The length is
            // decided by what the search learned, so a lookup that never reached
            // the network no longer blackholes a destination we browsed minutes ago.
            Hash toHash = _to.calculateHash();
            _cache.lsLookupInFlight.remove(toHash);
            if (_leaseSetLookupBegin > 0) {
                // The window the search actually ran under. Because the grace is
                // the same slack failCooldownMs() subtracts, the "ran its whole
                // window" test lands exactly on the search's own deadline, so a
                // lookup that was truncated by the Tuner cap reads as a verdict
                // instead of an early abort.
                long cooldown = OutboundCache.failCooldownMs(provedUnusable, lookupTime,
                                                             getLeaseSetLookupTimeout());
                _cache.lsFailCooldown.put(toHash, getContext().clock().now() + cooldown);
            }
            dieFatal(cause);
        }

        /**
         * <p>Words for the gate that ended this send's LeaseSet lookup, captured
         * when the lookup was started. A reader skimming the log has no source
         * open, so the numeric code is never printed on its own.
         *
         * @return a phrase naming the gate, never null
         * @since 0.9.72+
         */
        private String fastFailText() {
            return KademliaNetworkDatabaseFacade.lookupFastFailText(_leaseSetFastFail);
        }
    }

    /**
     * <p>Send the message to the specified tunnel by creating a new garlic message containing
     * the (already created) payload clove as well as a new delivery status message.  This garlic
     * message is sent out one of our tunnels, destined for the lease (tunnel+router) specified, and the delivery
     * status message is targeting one of our free inbound tunnels as well.  We use a new
     * reply selector to keep an eye out for that delivery status message's token.
     */
    private void send() {
        synchronized(this) {
            if (_finished != Result.NONE) {
                if (_log.shouldWarn()) {
                    _log.warn("Sending the message again -> Already " + _finished + " for " + _toString);
                }
                return;
            }
        }
        long now = getContext().clock().now();
        if (now >= _overallExpiration) {
            dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED);
            return;
        }

        // No stale-LeaseSet warning here: getNextLease() has already refused a
        // LeaseSet with no live lease, and a live lease means the set is current
        // within LEASE_LIVE_FUDGE_MS. A warning here could only fire on a race,
        // and it used to fire on 301 sends in 79 minutes that we then made anyway.
        _outTunnel = selectOutboundTunnel(_to);
        if (_outTunnel == null) {
            // A real health condition, but one line per client message is 45k
            // lines per outage - the pool transition is logged elsewhere, so
            // throttle. Not "this might take a while": dieFatal() below fails the
            // message, it does not queue it. The delay is trended by the rate
            // stat added next.
            _log.warnThrottled("no-out-tunnels",
                               "No outbound tunnels to send payload through -> Failing the message" +
                               " * Outbound tunnels: " + outboundTunnelCount());
            getContext().statManager().addRateData("client.dispatchNoTunnels", now - _start);
            dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS);
            return;
        }

        // boolean wantACK = _wantACK || existingTags <= 30 || getContext().random().nextInt(100) < 5;
        // what's the point of 5% random? possible improvements or replacements:
        // DONE (getNextLease() is called before this): wantACK if we changed their inbound lease (getNextLease() sets _wantACK)
        // DONE (selectOutboundTunnel() moved above here): wantACK if we changed our outbound tunnel (selectOutboundTunnel() sets _wantACK)
        // DONE (added new cache): wantACK if we haven't in last 1m (requires a new static cache probably)

        Long lastReplyRequestSent = _cache.lastReplyRequestCache.get(_hashPair);
        boolean shouldRequestReply = lastReplyRequestSent == null ||
                                     lastReplyRequestSent.longValue() < now - REPLY_REQUEST_INTERVAL;

        int sendFlags = _clientMessage.getFlags();
        // Per-message flag > 0 overrides per-session option
        int tagsRequired = SendMessageOptions.getTagThreshold(sendFlags);
        boolean wantACK = _wantACK || shouldRequestReply ||
                          GarlicMessageBuilder.needsTags(getContext(), _encryptionKey, _from.calculateHash(), tagsRequired);

        LeaseSet replyLeaseSet;
        // Per-message flag == false overrides session option which is default true
        String allow = _clientMessage.getSenderConfig().getOptions().getProperty(BUNDLE_REPLY_LEASESET);
        boolean allowLeaseBundle = SendMessageOptions.getSendLeaseSet(sendFlags) &&
                                   (allow == null || Boolean.parseBoolean(allow));
        if (allowLeaseBundle) {
            // If we want an ack, bundle a leaseSet...
            //replyLeaseSet = getReplyLeaseSet(wantACK);
            // Only when necessary. We don't need to force.
            // ACKs find their own way back, they don't need a leaseset.
            replyLeaseSet = getReplyLeaseSet(false);
            // ... and vice versa  (so we know he got it)
            if (replyLeaseSet != null) {wantACK = true;}
        } else {replyLeaseSet = null;}

        long token;
        if (wantACK) {
            _cache.lastReplyRequestCache.put(_hashPair, Long.valueOf(now));
            token = getContext().random().nextLong(I2NPMessage.MAX_ID_VALUE);
            // 0.9.38 change to DESTINATION reply delivery
            // NOPE! Rejected in InboundMessageDistributor
            _inTunnel = selectInboundTunnel();
        } else {token = -1;}

        PayloadGarlicConfig clove;
        if (_clientMessageSize > 0) {
            clove = buildClove();
            if (clove == null) {
                dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION);
                return;
            }
        } else {clove = null;} // ratchet-layer acks

        SessionKey sessKey;
        Set<SessionTag> tags;
        if (_encryptionKey.getType() == EncType.ECIES_X25519) {
            sessKey = null;
            tags = null;
        } else {
            sessKey = new SessionKey();
            tags = new HashSet<>();
        }

        // Per-message flag > 0 overrides per-session option
        int tagsToSend = SendMessageOptions.getTagsToSend(sendFlags);
        ReplyCallback callback;
        SendTimeoutJob eciesTimeout;
        if (wantACK && _encryptionKey.getType() == EncType.ECIES_X25519) {
            eciesTimeout = new SendTimeoutJob(null, null);
            callback = new ECIESReplyCallback(replyLeaseSet, eciesTimeout);
        } else {
            eciesTimeout = null;
            callback = null;
        }
        GarlicMessage msg = OutboundClientMessageJobHelper.createGarlicMessage(getContext(), token,
                                                                               _overallExpiration, _encryptionKey,
                                                                               clove, _from.calculateHash(),
                                                                               _to, _inTunnel, tagsToSend,
                                                                               tagsRequired, sessKey, tags,
                                                                               wantACK, replyLeaseSet, callback);
        if (msg == null) {
            // Set to null if there are no tunnels to ack the reply back through (should we always fail for this?
            // or should we send it anyway, even if we don't receive the reply? hmm...)
            if (_log.shouldWarn()) {
                _log.warn("Unable to create garlic message -> No tunnels available or too lagged" +
                          "\n* To: " + _toString + " * Outbound tunnels: " + outboundTunnelCount());
            }
            getContext().statManager().addRateData("client.dispatchNoTunnels", now - _start);
            dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS);
            return;
        }

        SendSuccessJob onReply;
        SendTimeoutJob onFail;
        ReplySelector selector;

        if (wantACK && _encryptionKey.getType() == EncType.ELGAMAL_2048) {
            TagSetHandle tsh = null;
            if (tags != null && !tags.isEmpty()) {
                SessionKeyManager skm = getContext().clientManager().getClientSessionKeyManager(_from.calculateHash());
                if (skm != null) {
                    tsh = skm.tagsDelivered(_encryptionKey, sessKey, tags);
                }
            }
            onFail = new SendTimeoutJob(sessKey, tsh);
            onReply = new SendSuccessJob(sessKey, tsh, replyLeaseSet, onFail);
            long expiration = Math.max(_overallExpiration, _start + REPLY_TIMEOUT_MS_MIN);
            selector = new ReplySelector(token, expiration);
        } else if (wantACK && _encryptionKey.getType() == EncType.ECIES_X25519) {
            // Timeout only. ECIESReplyCallback handles the reply (and will cancel the timeout)
            onReply = null;
            onFail = eciesTimeout;
            selector = null;
        } else {
            onReply = null;
            onFail = null;
            selector = null;
        }

        if (_log.shouldDebug()) {
            // One line, not three: the send tunnel, the lease tunnel, the gateway and the
            // garlic message that carries them are the facts the dispatch trace used to
            // split across two sites, one of them gluing the payload onto the destination.
            _log.debug("Dispatching a client message to " + _toString +
                       " -> Sent on tunnel " + _outTunnel.getSendTunnelId(0) +
                       "\n* Garlic message: " + msg.getUniqueId() + " (" + msg.getMessageSize() + " bytes)" +
                       " * Lease tunnel: " + _lease.getTunnelId() +
                       " * Gateway: [" + _lease.getGateway().toShortBase64() + "]");
        }

        DispatchJob dispatchJob = new DispatchJob(msg, selector, onReply, onFail);
        dispatchJob.runJob();
        if (!wantACK) {getContext().statManager().addRateData("client.dispatchNoACK", 1);}
    }

    /**
     * <p>Note: This is run inline by {@link #send()}, not on the job queue.
    */
    private class DispatchJob extends JobImpl {
        /** <p>The message being sent. */
        private final GarlicMessage _msg;
        /** <p>Selector matching the reply. */
        private final ReplySelector _selector;
        /** <p>Job run when the reply arrives. */
        private final SendSuccessJob _replyFound;
        /** <p>Job run when the reply times out. */
        private final SendTimeoutJob _replyTimeout;

        /**
         * <p>Create a dispatch job.
         *
         * @param msg the garlic message to dispatch to the reply selector
         * @param sel may be null
         * @param success non-null if sel non-null
         * @param timeout non-null if sel non-null
         */
        public DispatchJob(GarlicMessage msg, ReplySelector sel,
                           SendSuccessJob success, SendTimeoutJob timeout) {
            super(OutboundClientMessageOneShotJob.this.getContext());
            _msg = msg;
            _selector = sel;
            _replyFound = success;
            _replyTimeout = timeout;
        }

        public String getName() {return "Outbound client message dispatch";}

        public void runJob() {
            if (_selector != null) {
                if (_overallExpiration >= _selector.getExpiration()) {
                    // We use the Message Registry to call our timeout when the selector expires
                    // Either the success or timeout job will fire, never both.
                    getContext().messageRegistry().registerPending(_selector, _replyFound, _replyTimeout);
                    if (_log.shouldInfo()) {
                        _log.info("Reply selector expires " +
                                  DataHelper.formatDuration(_overallExpiration - _selector.getExpiration()) +
                                  " before the window -> Waiting on the selector only * To: " + _toString);
                    }
                } else {
                    // We put our own timeout on the job queue before the selector expires,
                    // so we can keep waiting for the reply and restore the tags (success-after-failure)
                    // We cancel the timeout job in the success job
                    getContext().messageRegistry().registerPending(_selector, _replyFound, null);
                    if (_replyTimeout != null) {
                        _replyTimeout.getTiming().setStartAfter(_overallExpiration);
                        getContext().jobQueue().addJob(_replyTimeout);
                    }
                    if (_log.shouldInfo()) {
                        _log.info("Reply selector expires " +
                                  DataHelper.formatDuration(_selector.getExpiration() - _overallExpiration) +
                                  " after the window -> Queueing a separate timeout job * To: " + _toString);
                    }
                }
            } else if (_replyTimeout != null) {
                // ECIES
                long expiration = Math.max(_overallExpiration, _start + REPLY_TIMEOUT_MS_MIN);
                _replyTimeout.getTiming().setStartAfter(expiration);
                getContext().jobQueue().addJob(_replyTimeout);
            }
            long before = getContext().clock().now();

            // Note we do not have a first hop fail job, or a success job, here, as we do in e.g. build handler.
            // Nor do we ever send a STATUS_SEND_BEST_EFFORT_SUCCESS (when no selector)
            boolean dispatched = getContext().tunnelDispatcher().dispatchOutbound(_msg, _outTunnel.getSendTunnelId(0), _lease.getTunnelId(), _lease.getGateway());

            // Explicit tunnel failover: if the gateway was missing or dropped the message,
            // try selecting a different outbound tunnel once before giving up.
            if (!dispatched) {
                if (_log.shouldWarn()) {
                    _log.warn("Dispatch failed -> Gateway missing or expired, trying another outbound tunnel * To: " + _toString);
                }
                if (_log.shouldDebug()) {
                    // The lease's expiry is the usual reason a dispatch fails, so it
                    // is on the row beside the ids it belongs to.
                    _log.debug(Log.packRow("Dispatch failed -> Reporting what was chosen",
                                           "To: " + _toString,
                                           "Outbound tunnel ID: " +
                                               (_outTunnel != null ? _outTunnel.getSendTunnelId(0) : "none"),
                                           "Lease tunnel ID: " +
                                               (_lease != null ? _lease.getTunnelId() : "none"),
                                           "Lease gateway: " +
                                               (_lease != null ? "[" + _lease.getGateway().toShortBase64() + ']'
                                                : "none"),
                                           _lease != null ?
                                               "Lease expires: " + DataHelper.formatTime(_lease.getEndTime()) : null,
                                           "Message size: " +
                                               (_msg != null ? _msg.getMessageSize() : 0) + " bytes"));
                }
                TunnelInfo failover = selectOutboundTunnel(_to);
                if (failover != null && !failover.equals(_outTunnel)) {
                    _outTunnel = failover;
                    _wantACK = true;
                    dispatched = getContext().tunnelDispatcher().dispatchOutbound(_msg, _outTunnel.getSendTunnelId(0), _lease.getTunnelId(), _lease.getGateway());
                    if (dispatched && _log.shouldInfo()) {
                        _log.info("Failover dispatch succeeded -> Sent on another tunnel * To: " + _toString +
                                  " * Send tunnel ID: " + _outTunnel.getSendTunnelId(0));
                    }
                }
            }

            if (!dispatched) {
                dieFatal(MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL);
            } else if (pathVerdictWanted(_wantACK, _leaseWasCached, _overallExpiration,
                                         Math.max(_overallExpiration, _start + REPLY_TIMEOUT_MS_MIN))) {
                // The reply wait is stretched to REPLY_TIMEOUT_MS_MIN even when the
                // client asked for a far shorter window, so a lease that has stopped
                // carrying anything is kept for that whole stretch - and the lease,
                // not the outbound tunnel, is the leg this dispatch hands the message
                // to. Measured on a live router: a message window of 8s followed by
                // "Send FAIL … after 55008ms -> Best effort send failed", 300-870
                // times a minute, with the same lease reused for every one. Verdict
                // the path at the client's own deadline; the message keeps its full
                // guarantee and only the next send re-picks.
                PathVerdictJob verdict = new PathVerdictJob(getContext(), _lease);
                verdict.getTiming().setStartAfter(_overallExpiration);
                getContext().jobQueue().addJob(verdict);
            }

            long dispatchSendTime = getContext().clock().now() - before;
            // avg. 6 ms on a 2005-era PC
            getContext().statManager().addRateData("client.dispatchTime", getContext().clock().now() - _start);
            // avg. 1 ms on a 2005-era PC
            getContext().statManager().addRateData("client.dispatchSendTime", dispatchSendTime);
        }
    }

    /**
     * <p>Called on failure to give us a better chance of success next time.
     * Of course this is probably 60s too late.
     * And we could pick the bad ones at random again.
     * Or remove entries that were sent and succeeded after this was sent but before this failed.
     * But it's a start.
     */
    private void clearCaches() {_cache.clearCaches(_hashPair, _lease, _inTunnel, _outTunnel);}

    /**
     * <p>Choose our outbound tunnel to send the message through.
     * Sets _wantACK if it's new or changed.
     *
     * @param _to the destination we are sending to
     * @return the tunnel or null on failure
     */
    private TunnelInfo selectOutboundTunnel(Destination _to) {
        TunnelInfo tunnel;
        synchronized (_cache.tunnelCache) {
            /**
             * <p>First message of a new connection: prefer a different outbound
             * tunnel than the one the previous connection used, when an
             * alternative exists, so a retry does not ride the same - possibly
             * sick - tunnel that stalled the prior connection.  Best-effort:
             * when no alternative or no cached tunnel exists, fall through to
             * the normal logic which reuses the cached tunnel.
             */
            if (SendMessageOptions.getFreshConnection(_clientMessage.getFlags())) {
                TunnelInfo rotated = selectFreshConnectionTunnel();
                if (rotated != null)
                    return rotated;
            }
            /**
             * <p>If old tunnel is valid and no longer backlogged, use it.
             * This prevents an active anonymity attack, where a peer could tell
             * if you were the originator by backlogging the tunnel, then removing the
             * backlog and seeing if traffic came back or not.
             */
            tunnel = _cache.backloggedTunnelCache.get(_hashPair);
            if (tunnel != null) {
                if (getContext().tunnelManager().isValidTunnel(_from.calculateHash(), tunnel)) {
                    if (!getContext().commSystem().isBacklogged(tunnel.getPeer(1))) {
                        _log.warnThrottled(debugKey(_toString, "switch-back"),
                                           switchBackMessage(tunnel, _toString));
                        _cache.backloggedTunnelCache.remove(_hashPair);
                        _cache.tunnelCache.put(_hashPair, tunnel);
                        _wantACK = true;
                        return tunnel;
                    }  // else still backlogged
                } else {_cache.backloggedTunnelCache.remove(_hashPair);} // no longer valid
            }
            // Use the same tunnel unless backlogged
            tunnel = _cache.tunnelCache.get(_hashPair);
            if (tunnel != null) {
                if (getContext().tunnelManager().isValidTunnel(_from.calculateHash(), tunnel)) {
                    boolean backlogged = tunnel.getLength() > 1 &&
                        getContext().commSystem().isBacklogged(tunnel.getPeer(1));
                    boolean stalled = backlogged ? false : stallBlamesCachedTunnel();
                    if (!backlogged && !stalled) {
                        // Reusing it, and the stall mark that set it aside has
                        // expired or blamed a tunnel this pair no longer rides,
                        // so stop holding this tunnel apart from the pool.
                        _cache.stalledTunnelCache.remove(_hashPair, tunnel);
                        return tunnel;
                    }
                    // backlogged or stalled
                    // Keep using the same tunnel if we just started, to prevent
                    // out-of-order delivery that causes unnecessary NACK storms.
                    Long startTime = _cache.tunnelStartTime.get(_hashPair);
                    if (startTime != null &&
                        getContext().clock().now() - startTime.longValue() < MIN_TUNNEL_USAGE) {
                        return tunnel;
                    }
                    _log.infoThrottled(debugKey(_toString,
                                                stalled ? "switch-stalled" : "switch-backlogged"),
                                       switchAwayMessage(stalled, _toString, tunnel,
                                                         stalled ? stallMarkAge() : -1L));
                    if (stalled) {
                        _cache.stalledTunnelCache.put(_hashPair, tunnel);
                    } else {
                        _cache.backloggedTunnelCache.put(_hashPair, tunnel);
                    }
                } // else no longer valid
                _cache.tunnelCache.remove(_hashPair);
            }
            // Pick a new tunnel. A tunnel set aside for a stall is skipped when
            // the pool offers another: a backlog is re-checked on every send, a
            // stall is a timer, so a plain draw can land straight back on the
            // path that just stopped delivering and ride it for another while.
            TunnelInfo setAside = _cache.stalledTunnelCache.get(_hashPair);
            if (setAside != null && !isStalledForRotation()) {
                // The mark has expired since it was written; holding the tunnel
                // apart any longer would exclude a healthy path on old evidence.
                _cache.stalledTunnelCache.remove(_hashPair, setAside);
                setAside = null;
            }
            tunnel = setAside != null ? selectStallReplacement(setAside) : selectOutboundTunnel();
            if (tunnel != null) {
                _cache.tunnelCache.put(_hashPair, tunnel);
                _cache.tunnelStartTime.put(_hashPair, Long.valueOf(getContext().clock().now()));
            }
            _wantACK = true;
        }
        return tunnel;
    }

    /**
     * <p>Pick an arbitrary outbound tunnel to send the message through, or null if
     * there aren't any around
     * <p>
     * Rather than pick one at random, pick the "closest" to the lease,
     * to minimize network OBEP - IBGW connections?
     * This would also eliminate a connection when OBEP == IBGW.
     * Anonymity issues?
     *
     * @return an outbound tunnel, or null if none are available
     */
    private TunnelInfo selectOutboundTunnel() {
        // hurts reliability? let's try picking at random again
        //Hash gw = _lease.getGateway();
        return getContext().tunnelManager().selectOutboundTunnel(_from.calculateHash());
    }

    /**
     * <p>Draw candidate outbound tunnels and return one that is not the tunnel
     * this pair was last using.
     * <p>Drawing more than one and choosing among the distinct ones matters: a
     * single draw from a pool of N returns the tunnel being replaced with
     * probability 1/N, which for a small client pool is most of the time.
     *
     * @param avoid the tunnel to skip, never null here
     * @param drawer supplies pool tunnels one at a time; a null ends the draws
     * @param rnd source of the choice among the distinct candidates
     * @return a different tunnel when the pool offers one, otherwise
     *         {@code avoid} itself
     * @since 0.9.72+
     */
    static TunnelInfo selectDistinctOutboundTunnel(TunnelInfo avoid, Supplier<TunnelInfo> drawer,
                                                   Random rnd) {
        List<TunnelInfo> candidates = new ArrayList<>(MAX_ROTATION_CANDIDATES);
        for (int i = 0; i < MAX_ROTATION_CANDIDATES; i++) {
            TunnelInfo t = drawer.get();
            if (t == null) {break;}
            if (!candidates.contains(t)) {candidates.add(t);}
        }
        return OutboundCache.pickDistinctTunnel(avoid, candidates, rnd);
    }

    /**
     * <p>Choose the outbound tunnel for a pair whose cached tunnel was set aside
     * because the stream to this destination stalled.
     * <p>The set-aside tunnel is skipped whenever the pool offers another. It is
     * used when the pool offers none: the send still has to go out, and a
     * destination whose only outbound path is the stalled one is better served
     * by a slow send than by no send at all.
     *
     * @param setAside the tunnel held apart for this pair, never null
     * @return the tunnel to send through, never null
     * @since 0.9.72+
     */
    private TunnelInfo selectStallReplacement(TunnelInfo setAside) {
        TunnelInfo alt = selectDistinctOutboundTunnel(setAside, this::selectOutboundTunnel,
                                                      getContext().random());
        boolean rotated = alt != setAside;
        getContext().statManager().addRateData(rotated ? "client.sendStallRotate"
                                                      : "client.sendStallRotateNone", 1);
        if (_log.shouldDebug()) {
            _log.debug("Stall rotation for " + _toString + " -> " +
                       (rotated ? "Moved to another outbound tunnel"
                                : "Pool holds no other outbound tunnel") +
                       "\n* " + alt);
        }
        return alt;
    }

    /**
     * <p>Minimum outbound tunnels a client pool must hold for an outbound-tunnel
     * rotation to be worth attempting.
     *
     * @since 0.9.72+
     */
    static final int ROTATION_MIN_POOL_TUNNELS = 2;

    /**
     * <p>Pure decision: is this client's outbound pool too small for a rotation to
     * have anywhere to go?
     * <p>Rotation exists so a retry does not ride the tunnel that stalled the
     * previous connection. With one tunnel in the pool the draw can only return
     * that tunnel, the caller reads the failure as saturation and evicts the
     * cached entry, and normal selection immediately re-picks and re-caches the
     * same tunnel — so every fresh connection repeats the cycle and nothing
     * changes. Skipping the attempt is what makes the eviction mean what it says.
     *
     * @param poolTunnels how many outbound tunnels the client's dedicated pool
     *                    holds, or -1 when the client has no dedicated pool and
     *                    draws on the exploratory pool instead
     * @return true when rotation can only re-pick the tunnel it already has
     * @since 0.9.72+
     */
    static boolean rotationPoolTooSmall(int poolTunnels) {
        return poolTunnels >= 0 && poolTunnels < ROTATION_MIN_POOL_TUNNELS;
    }

    /**
     * <p>How many outbound tunnels this client's dedicated pool currently holds.
     *
     * @return the tunnel count, or -1 when the client has no dedicated pool and
     *         selects from the exploratory outbound pool, which always holds
     *         several tunnels
     */
    private int outboundPoolTunnelCount() {
        TunnelPool pool = getContext().tunnelManager().getOutboundPool(_from.calculateHash());
        return pool != null ? pool.listTunnels().size() : -1;
    }

    /**
     * <p>Try to pick a different outbound tunnel than the one the previous
     * connection to this destination used.  Only called for the first message
     * of a new connection (fresh streaming SYN), so nothing is in flight on
     * that connection yet and the swap is transparent.  The chosen tunnel is
     * recorded as the cached tunnel with a fresh start time, so all subsequent
     * messages of the stream stay on it (no per-packet flapping).
     * <p>Called with {@code _cache.tunnelCache} locked.
     *
     * @return the rotated tunnel, or null when there is no cached tunnel or it
     *         is no longer valid, or when the client's outbound pool is too small
     *         for a rotation to have anywhere to go - the caller then falls
     *         through to normal selection logic.  When rotation is saturated,
     *         meaning the pool offered no tunnel distinguishable from the one
     *         already used, the cached entry is evicted before returning null, so
     *         the fall-through re-selects fresh instead of riding the tunnel that
     *         stalled the previous connection.
     */
    private TunnelInfo selectFreshConnectionTunnel() {
        TunnelInfo cached = _cache.tunnelCache.get(_hashPair);
        if (cached == null)
            return null;
        if (!getContext().tunnelManager().isValidTunnel(_from.calculateHash(), cached)) {
            _cache.tunnelCache.remove(_hashPair);
            return null;
        }
        if (rotationPoolTooSmall(outboundPoolTunnelCount())) {
            // A dedicated client pool with a single outbound tunnel: the draw
            // below cannot produce anything but the cached tunnel, the caller
            // would read that as saturation and evict it, and normal selection
            // would immediately re-pick and re-cache the same tunnel. Measured at
            // 19 evictions of one tunnel in 17 minutes for a one-tunnel client
            // session, with the eviction changing nothing. Fall through to normal
            // selection, which keeps the cached tunnel and still handles a
            // backlogged one.
            if (_log.shouldDebug())
                _log.debug("Skipping outbound tunnel rotation for " + _toString
                           + " -> Client pool holds one outbound tunnel");
            return null;
        }
        TunnelInfo rotated = selectDistinctOutboundTunnel(cached, this::selectOutboundTunnel,
                                                          getContext().random());
         if (rotated == null || rotated == cached) {
             // Rotation saturated: the pool currently offers only the tunnel the
             // previous connection used.  Do NOT ride it to the same timeout -
             // evict it so the fall-through normal selection re-draws, and the
             // next retry after a rebuild picks the freshly built tunnel.
             _cache.tunnelCache.remove(_hashPair);
             _cache.tunnelStartTime.remove(_hashPair);
             // The eviction is the response, and it stays the response until the
             // pool rebuilds, so a client reconnecting in a loop warns on every
             // fresh connection - eight in one millisecond was measured. Warn
             // once per interval per pair, debug in between. One line: name the
             // tunnel where it is described, and use the name without the role
             // prefix, which the sentence already states. The nickname in the
             // brackets is always a local one, so it cannot be mistaken for the
             // peer hash at the front of the line.
             long now = getContext().clock().now();
             Long lastWarn = _cache.rotationWarnTime.get(_hashPair);
             boolean warn = lastWarn == null || now - lastWarn.longValue() > ROTATION_WARN_MS;
             if (warn)
                _cache.rotationWarnTime.put(_hashPair, Long.valueOf(now));
             if (warn && _log.shouldWarn()) {
                _log.warn(rotationSaturatedRow(_toString, cached.toShortName()));
             } else if (_log.shouldDebug()) {
                _log.debug(rotationSaturatedRow(_toString, cached.toShortName()));
             }
             return null;
         }
        _cache.tunnelCache.put(_hashPair, rotated);
        _cache.tunnelStartTime.put(_hashPair, Long.valueOf(getContext().clock().now()));
        _wantACK = true;
        if (_log.shouldDebug()) {
            _log.debug("New connection - rotating outbound tunnel: " + _toString
                       + "\n* " + rotated);
        }
        return rotated;
    }

    /**
     * <p>Pick an arbitrary inbound tunnel for any deliveryStatusMessage to come back in.
     *
     * @return an inbound tunnel, or null if none are available
     */
    private TunnelInfo selectInboundTunnel() {
        // Use tunnel EP closest to his hash, as a simple cache to minimize connections
        return getContext().tunnelManager().selectInboundTunnel(_from.calculateHash(), _to.calculateHash());
    }

    /**
     * <p>Give up the ghost, this message just aint going through. tell the client.
     * This is safe to call multiple times (only tells the client once). We may still succeed later.
     *
     * @param status the MessageStatusMessage.STATUS_SEND_FAILURE_* code to report to the client
     */
    private void dieFatal(int status) {
        // never fail twice or fail after success
        synchronized(this) {
            if (_finished != Result.NONE) {
                if (_log.shouldWarn()) {
                    _log.warn("Failing the message again -> Already " + _finished + " for " + _toString);
                }
                return;
            }
            _finished = Result.FAIL;
        }

        long sendTime = getContext().clock().now() - _start;
        String statusToString = "";
        switch (status) {
            case 3: statusToString = "Best effort send failed";
                break;
            case 5: statusToString = "Guaranteed send failed";
                break;
            case 7: statusToString = "Local send failed";
                break;
            case 8: statusToString = "Local router not ready";
                break;
            case 9: statusToString = "Net connection down";
                break;
            case 10: statusToString = "Bad session";
                break;
            case 11: statusToString = "Bad message";
                break;
            case 12: statusToString = "Bad message options";
                break;
            case 13: statusToString = "Queue or buffer full";
                break;
            case 14: statusToString = "Message expired";
                break;
            case 15: statusToString = "Bad local LeaseSet";
                break;
            case 16: statusToString = "No tunnels available";
                break;
            case 17: statusToString = "Unsupported encryption";
                break;
            case 18: statusToString = "Bad remote destination";
                break;
            case 19: statusToString = "Bad remote LeaseSet";
                break;
            case 20: statusToString = "Remote LeaseSet expired";
                break;
            case 21: statusToString = "No remote LeaseSet";
                break;
            case 22: statusToString = "Cannot send to Meta-LeaseSet";
                break;
            default: statusToString = "Unknown status"; // handle unknown status
        }
        if (_log.shouldDebug()) {
            String lsInfo = _leaseSet != null ?
                ("LeaseSet: [" + _leaseSet.getHash().toShortBase32() + "]" +
                 " * Leases: " + _leaseSet.getLeaseCount() +
                 " * Current: " + _leaseSet.isCurrent(Router.LEASE_FUDGE_FACTOR)) :
                null;
            if (!statusToString.isEmpty() && !statusToString.equals("Unknown status")) {
                // LS-not-found is routine (cooldown, negative cache) — demote to info;
                // LookupLeaseSetFailedJob or the cooldown skip already logged at info.
                // Other send failures are routine churn - the client
                // gets the status message.
                int level = (status == MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET)
                    ? Log.INFO : Log.DEBUG;
                _log.log(level, Log.packRow("Send FAIL to " + _toString + " after " +
                                            sendTime + "ms -> " + statusToString,
                                            lsInfo));
            } else {
                _log.debug("Send FAIL to " + _toString + " after " + sendTime +
                           "ms (status " + status + ")");
            }
        }

        clearCaches();
        // Report data-phase failures to the tunnel pool so it can
        // rotate away from failing tunnels faster than TestJob alone.
        // Hard dispatch statuses and soft send timeouts (3) are reported;
        // remote-destination failures (bad LS, bad encryption) are not the
        // tunnel's fault.  Soft timeouts use a higher removal bar inside
        // reportSendFailure so congestion cannot mass-remove healthy tunnels,
        // and the destination travels with the report so one peer that times
        // out for every tunnel cannot spend the whole pool.
        if (_outTunnel != null &&
            shouldBlameOutboundTunnel(status, isLocallyHostedDestination(_to))) {
            getContext().tunnelManager().reportSendFailure(
                    _outTunnel, status, _to != null ? _to.calculateHash() : null);
        }
        // Pool-empty liveness signal: 14 (expired while queued) and 16 (no
        // tunnels) mean OUR pools were starving when the data phase needed
        // them — nudge them now instead of waiting for the next build-timer
        // interval.  Keyed by the local client (source) hash: the pool maps
        // are keyed that way, so nudging the remote destination finds no
        // pool and silently does nothing.  Each pool's ensure throttle still
        // applies, so a message-flood of failures cannot build-storm.
        if (isPoolStarvationFailure(status)) {
            Hash nudgeKey = starvationNudgeKey(
                    _from != null ? _from.calculateHash() : null,
                    _to != null ? _to.calculateHash() : null);
            if (nudgeKey != null) {
                int nudged = getContext().tunnelManager().ensurePoolsFor(nudgeKey);
                if (nudged == 0 && _log.shouldDebug()) {
                    _log.debug(Log.packRow("Starvation nudge found no local pools" +
                                           " -> Leaving the pools as they are",
                                           "Failure: " + statusToString,
                                           "Client: [" + nudgeKey.toShortBase32() + ']'));
                }
            }
        }
        //getContext().messageHistory().sendPayloadMessage(_clientMessageId.getMessageId(), false, sendTime);
        long nonce = _clientMessage.getMessageNonce();
        if (nonce > 0) {
            getContext().clientManager().messageDeliveryStatusUpdate(_from, _clientMessageId, nonce, status);
        }
        getContext().statManager().updateFrequency("client.sendMessageFailFrequency");
    }

    /**
     * <p>Whether the I2CP failure status indicates the outbound tunnel itself
     * rejected the message during dispatch, as opposed to a timeout,
     * destination problem, or reply-path issue.
     * <p>
     * Hard dispatch failures are reported to the pool at the normal
     * removal bar.  Statuses 14 (expired) and 16 (no tunnels) are local
     * queue / pool-empty conditions, not a fault of this specific tunnel.
     *
     * @param status the I2CP MessageStatusMessage failure code
     * @return true only for hard outbound-dispatch failures
     * @since 0.9.71+
     */
    static boolean isTunnelRelatedFailure(int status) {
        switch (status) {
            case MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL:    // 7
            case MessageStatusMessage.STATUS_SEND_FAILURE_ROUTER:   // 8
            case MessageStatusMessage.STATUS_SEND_FAILURE_NETWORK:  // 9
            case MessageStatusMessage.STATUS_SEND_FAILURE_OVERFLOW: // 13
                return true;
            default:
                return false;
        }
    }

    /**
     * <p>Whether the failure status means the destination's pools were empty or
     * starved when the send needed them: 14, expired while queued with nothing
     * carrying it before the deadline, and 16, no tunnels available.  These do
     * not blame the outbound tunnel, see {@link #isTunnelRelatedFailure}, and
     * trigger a pool-level ensure nudge instead, see dieFatal.
     *
     * @param status the I2CP MessageStatusMessage failure code
     * @return true for pool-starvation statuses only
     * @since 0.9.71+
     */
    static boolean isPoolStarvationFailure(int status) {
        return status == MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED ||
               status == MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS;
    }

    /**
     * <p>Default cooldown a stall mark stays in effect: how long the router
     * prefers another outbound tunnel for a destination that stopped
     * delivering. Long enough to ride out a bad path, short enough that a
     * briefly-bad tunnel is not withheld from a small pool for long.
     *
     * @since 0.9.71+
     */
    private static final long STALL_ROTATION_COOLDOWN_MS = 3 * 60 * 1000L;

    /**
     * <p>Whether the current (source, destination) pair is inside a stall
     * cooldown, and rotation is enabled.
     * <p>Always a hint. When true the caller prefers another tunnel but must
     * still return one. A destination whose every tunnel is inside a
     * cooldown has to keep using one of them, or the send fails outright and
     * a slow path becomes a dead one.
     * <p>Suppressed while our own advertised LeaseSet is materially short - see
     * {@link #ourReplyPathShort()}. That suppression is counted, because the gate
     * logs nothing and every other signal of a stall keeps firing: without the
     * counter a reader cannot tell a path the router refused to rotate on from one
     * it never considered.
     *
     * @return true if a different tunnel should be preferred
     * @since 0.9.71+
     */
    private boolean isStalledForRotation() {
        long cooldown = getContext().getProperty("router.tunnel.stallRotation", STALL_ROTATION_COOLDOWN_MS);
        if (cooldown <= 0) {return false;}
        Hash local = _from != null ? _from.calculateHash() : null;
        if (!StallRegistry.recentlyStalled(local, _to.calculateHash(),
                                           getContext().clock().now(), cooldown)) {
            return false;
        }
        // A mark is in effect, so the lookup below is the one case that can cost a
        // rotation, and the only place that can report the cost.
        boolean shortReplyPath = ourReplyPathShort();
        if (shortReplyPath) {
            getContext().statManager().addRateData(STAT_SEND_STALL_ROTATE_HELD, 1);
        }
        return !shortReplyPath;
    }

    /**
     * <p>Whether the stall mark blames the outbound tunnel this pair is riding now,
     * rather than one it was moved off earlier in the same cooldown.
     * <p>The registry records that a <b>destination</b> stalled, and the mark
     * stays in effect for the whole cooldown. Applied to whatever tunnel is
     * cached, it condemns the replacement chosen by the rotation that mark
     * caused: the pair is set aside again, the replacement draw hands back the
     * tunnel just blamed, and the pair alternates between the two for the rest
     * of the cooldown - no faster than once per {@link #MIN_TUNNEL_USAGE}, which
     * is 5s. Measured on a live router: 33 stall switches for one destination in
     * 19 minutes, with a stalled stream's packets split across both paths - the
     * out-of-order delivery the {@link #MIN_TUNNEL_USAGE} hold exists to prevent.
     * <p>The switch time is the discriminator: a mark raised before this pair
     * moved was acted on, and a mark raised after it is a new verdict on the
     * tunnel now in use.
     *
     * @return true if the cached tunnel is the one the stall blames
     * @since 0.9.72+
     */
    private boolean stallBlamesCachedTunnel() {
        long markAge = stallMarkAge();
        if (markAge < 0) {return false;}
        Long since = _cache.tunnelStartTime.get(_hashPair);
        // No recorded switch time: the pair has been on this tunnel at least as
        // long as the mark has existed, so treat the mark as blaming it.
        long usageAge = since == null ? Long.MAX_VALUE : getContext().clock().now() - since.longValue();
        return stallMarkPostdatesSwitch(markAge, usageAge);
    }

    /**
     * <p>How long ago this destination was marked stalled, for the rotation that
     * sets a tunnel aside and for the row that reports it.
     * <p>Read as no mark at all while our own advertised LeaseSet is materially
     * short, so neither the set-aside nor the row that reports it fires on a path
     * the rotation cannot repair.
     *
     * @return ms since the mark was written, or -1 when no mark is in effect - the
     *         rotation is disabled, our reply path is the likelier fault, or the
     *         mark has aged past its cooldown
     * @since 0.9.72+
     */
    private long stallMarkAge() {
        long cooldown = getContext().getProperty("router.tunnel.stallRotation", STALL_ROTATION_COOLDOWN_MS);
        if (cooldown <= 0) {return -1;}
        long now = getContext().clock().now();
        Hash local = _from != null ? _from.calculateHash() : null;
        long markAge = StallRegistry.stallAge(local, _to.calculateHash(), now, cooldown);
        if (markAge >= cooldown) {return -1;}
        // The pool lookup only runs when a mark is in effect - that is the rare
        // case, and every other send keeps its old cost.
        return ourReplyPathShort() ? -1 : markAge;
    }

    /**
     * <p>Whether the destination sending this message cannot currently be reached,
     * so a stream that stopped making progress has a second candidate cause besides
     * the outbound tunnel the rotation would blame.
     * <p>A request leaves on an outbound tunnel of this pool and its reply comes
     * back on an inbound tunnel another peer picked from the LeaseSet <b>we</b>
     * published. When that set carries fewer than half the leases it wanted, the
     * peer's SYN-ACK, ACK or payload has a coin-flip or worse chance of a route to
     * us, and moving the stream to a different outbound tunnel changes nothing on
     * the way back while reordering a stream that may already be receiving data.
     * <p>Measured on a live router over 20 minutes: 304 egress marks a minute from
     * connects giving up on an unacknowledged SYN, against 10 marks in the same ring
     * from a retransmit stall that had 90s of no progress behind it. Of the SYN
     * give-ups, 405 went to destinations this router serves itself - including 209
     * to its own eepsite - while the sending pools reported {@code Have 3 of 8,
     * need 4} and {@code No session to the local hop}.
     *
     * @return true if the sending destination's inbound pool published a materially
     *         short LeaseSet, or false when the sending destination is unknown, has
     *         no pool, or its set is full enough to be picked from
     * @since 0.9.72+
     */
    private boolean ourReplyPathShort() {
        TunnelManagerFacade manager = getContext().tunnelManager();
        boolean held = replyPathShort(manager, _from != null ? _from.calculateHash() : null);
        // Loopback: the destination is a service this router hosts, so its pools are
        // ours as well, and a short set there strands the reply one hop further along
        // the same path. Measured: 406 of 1,200 SYN give-ups in a 20 minute ring went
        // to destinations this router serves itself.
        if (!held && isLocallyHostedDestination(_to)) {
            held = replyPathShort(manager, _to.calculateHash());
        }
        if (held) {
            getContext().statManager().addRateData("client.stallRotationReplyPathShort", 1);
        }
        return held;
    }

    /**
     * <p>Pure decision: does this local destination's inbound pool report a
     * materially short LeaseSet? Split out so the pool lookup and the null cases
     * are pinned by tests without a running router.
     *
     * @param manager the tunnel manager, null when the router has none
     * @param local the sending destination's hash, null when unknown
     * @return true only when a pool exists for the local destination and says its
     *         published LeaseSet is materially short
     * @since 0.9.72+
     */
    static boolean replyPathShort(TunnelManagerFacade manager, Hash local) {
        if (manager == null || local == null) {return false;}
        TunnelPool pool = manager.getInboundPool(local);
        return pool != null && pool.isReplyPathShort();
    }

    /**
     * <p>Pure decision: does the stall verdict postdate the switch onto the tunnel
     * in use?
     *
     * @param markAgeMs ms since the destination was marked stalled, less than the
     *                  cooldown (a mark in effect)
     * @param usageAgeMs ms since this pair started riding the tunnel in use,
     *                   {@code Long.MAX_VALUE} when the switch time is unknown
     * @return true when the tunnel in use is the one the stall blames
     * @since 0.9.72+
     */
    static boolean stallMarkPostdatesSwitch(long markAgeMs, long usageAgeMs) {
        return markAgeMs < usageAgeMs;
    }

    /**
     * <p>Which hash a pool-starvation nudge must be addressed to.  The tunnel
     * pool maps are keyed by the <b>local client (source)</b> destination
     * hash — {@link net.i2p.router.tunnel.pool.TunnelPoolManager} registers
     * pools under {@code client.calculateHash()} for local destinations —
     * so the nudge always goes to the source hash.  Passing the remote
     * destination (the pre-fix behavior) finds no pool for every non-local
     * target and the starvation signal silently evaporates.
     *
     * @param sourceHash the local sending destination's hash, or null when unknown
     * @param destHash the remote destination's hash, unused and kept so the
     *                 source-vs-dest choice is pinned by tests rather than implicit
     * @return the pool-map key to nudge, or null when the source is unknown
     * @since 0.9.71+
     */
    static Hash starvationNudgeKey(Hash sourceHash, Hash destHash) {
        return sourceHash;
    }

    /**
     * <p>Whether the status is a best-effort send timeout (3) after a
     * successful dispatch.  Reported to the pool at a higher removal bar
     * so a congested destination or slow reply path cannot cascade-kill
     * healthy tunnels, while a tunnel that times out repeatedly still
     * rotates out before peers accumulate dozens of unreported failures.
     *
     * @param status the I2CP MessageStatusMessage failure code
     * @return true for soft send timeouts only
     * @since 0.9.71+
     */
    static boolean isSoftSendFailure(int status) {
        return status == MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE;
    }

    /**
     * <p>Whether a failed send should be charged to the outbound tunnel.
     * <p>Pure, so the blame rule is testable without a router.
     * <p>A destination this router hosts produces its own reply, so a missing
     * one is our own fault — a saturated handler pool, an aborted body, a slow
     * upstream — and says nothing about the tunnel that delivered the request.
     * Charging those failures to the tunnel makes the pool condemn its own
     * healthy egress. The resulting starvation guarantees the next request
     * fails too, so the service can never recover.
     *
     * @param status        the I2CP MessageStatusMessage failure code
     * @param locallyHosted true if this router hosts the destination
     * @return true if the outbound tunnel should be reported as failing
     * @since 0.9.71+
     */
    static boolean shouldBlameOutboundTunnel(int status, boolean locallyHosted) {
        if (locallyHosted) {return false;}
        return isTunnelRelatedFailure(status) || isSoftSendFailure(status);
    }

    /**
     * <p>Whether a LeaseSet missing from the local store earns a network re-probe.
     * <p>A destination this router hosts is resolved out of the router's own
     * store: {@code publish()} mirrors its LeaseSet into the main NetDb, and a
     * remote search would query floodfills for a key the router already holds.
     * The facade fails that lookup synchronously, so clearing the negative cache
     * and announcing a re-probe was false on every occurrence - 18 in one
     * window, all of them for locally hosted destinations, each one followed in
     * the same millisecond by a failed send that had never searched.
     *
     * @param recentlyValid true if the LeaseSet was valid until recently, which
     *                      is what makes a remote miss look like a transient gap
     * @param isLocalDest true if this router hosts the destination
     * @return true to clear the negative cache and search the network
     * @since 0.9.72+
     */
    static boolean leaseSetReprobeWanted(boolean recentlyValid, boolean isLocalDest) {
        return recentlyValid && !isLocalDest;
    }

    /**
     * <p>Whether a send to a destination this router hosts waits for its own
     * LeaseSet to be mirrored back into the NetDb.
     * <p>The general rule is that a send is never dropped over LeaseSet bookkeeping -
     * it waits for the reason to lapse and is re-run. A locally hosted destination
     * was the one exception: its lookup fails in the millisecond it is called,
     * because a network search cannot fetch a copy of our own key, and the send died
     * with it. 18 in one window, every one for a destination this router hosts, and
     * every one a browser request or a hosted site's own reply. The mirror is written
     * by {@code publish()}, so the wait has a real end to aim at.
     *
     * @param recentlyValid true if the LeaseSet was valid until recently, so the miss
     *                      is a mint gap rather than a destination that was never up
     * @param isLocalDest true if this router hosts the destination
     * @return true to hold the send for the next publish instead of failing it
     * @since 0.9.72+
     */
    static boolean holdForHostedLeaseSetMint(boolean recentlyValid, boolean isLocalDest) {
        return recentlyValid && isLocalDest;
    }

    /**
     * <p>Whether any NetDb on this router still holds this key rejected from a
     * LeaseSet that failed store validation.
     * <p>The rejection is a fact about the key, but the window is recorded on
     * whichever facade ran the store: a LeaseSet that arrives from a search lands
     * in the main NetDb, while a floodfill store aimed at a client destination
     * lands in that client's sub-NetDb. Checking only the sender's own sub-NetDb
     * let 102 rejected LeaseSets be re-fetched after being refused - one
     * destination re-probed 14 seconds after its own rejection, another 1.7
     * seconds after a rejection recorded on the other facade, both well inside
     * the 30 minute window.
     *
     * @param subDb the sender's client sub-NetDb, may be null
     * @param mainDb the router's main NetDb, may be null
     * @param key the destination hash, may be null
     * @return true while either facade holds the key rejected
     * @since 0.9.72+
     */
    static boolean storeRejectedOnAnyNetDb(KademliaNetworkDatabaseFacade subDb,
                                           NetworkDatabaseFacade mainDb, Hash key) {
        if (key == null) {return false;}
        if (subDb != null && subDb.storeRejectedRecently(key)) {return true;}
        return mainDb instanceof KademliaNetworkDatabaseFacade &&
               ((KademliaNetworkDatabaseFacade) mainDb).storeRejectedRecently(key);
    }

    /**
     * <p>Whether this router hosts the given destination.
     * <p>The registry lookup is not pure, so it is kept out of
     * {@link #shouldBlameOutboundTunnel(int, boolean)} and pinned by tests at
     * the decision level instead.
     *
     * @param to destination the message was sent to; may be null
     * @return true if the destination is a local service
     * @since 0.9.71+
     */
    private boolean isLocallyHostedDestination(Destination to) {
        if (to == null) {return false;}
        Hash h = to.getHash();
        return h != null && getContext().clientManager() != null
               && getContext().clientManager().isLocal(h);
    }

    /**
     * <p>Build the payload clove that will be used for all of the messages,
     * placing the clove in the status structure.
     *
     * @return null on failure
     */
    private PayloadGarlicConfig buildClove() {
        DeliveryInstructions instructions = new DeliveryInstructions();
        instructions.setDeliveryMode(DeliveryInstructions.DELIVERY_MODE_DESTINATION);
        instructions.setDestination(_to.calculateHash());

        // defaults

        DataMessage msg = new DataMessage(getContext());
        Payload p = _clientMessage.getPayload();
        if (p == null) {return null;}
        byte[] d = p.getEncryptedData();
        if (d == null) {return null;}
        msg.setData(d);
        long expires = OVERALL_TIMEOUT_MS_DEFAULT + getContext().clock().now();
        msg.setMessageExpiration(expires);
        // need random CloveSet ID as it's checked in receiver GMR.isValid() MessageValidator pre-0.9.44
        // See GarlicMessageReceiver
        // defaults
        //clove.setRecipientPublicKey(null);
        //clove.setRequestAck(false);
        return new PayloadGarlicConfig(Certificate.NULL_CERT,
                                                            getContext().random().nextLong(I2NPMessage.MAX_ID_VALUE),
                                                            expires,
                                                            instructions, msg);
    }

    /**
     * <p>Keep an eye out for any of the delivery status message tokens that have been
     * sent down the various tunnels to deliver this message.
     */
    private static class ReplySelector implements MessageSelector {
        /** <p>Token the reply must carry. */
        private final long _pendingToken;
        /** <p>When the selector stops matching. */
        private final long _expiration;

        /**
         * <p>Matches the reply for one pending send.
         *
         * @param token the token the reply must carry
         * @param expiration when the selector stops matching
         */
        public ReplySelector(long token, long expiration) {
            _pendingToken = token;
            _expiration = expiration;
        }

        public boolean continueMatching() {return false;}

        public long getExpiration() {return _expiration;}

        public boolean isMatch(I2NPMessage inMsg) {
            if (inMsg.getType() == DeliveryStatusMessage.MESSAGE_TYPE) {
                return _pendingToken == ((DeliveryStatusMessage)inMsg).getMessageId();
            } else {return false;}
        }

        @Override
        public String toString() {
            return "OCMOSJ.RS waiting for token " + _pendingToken + " until " + new Date(_expiration);
        }
    }

    /**
     * <p>Called after we get a confirmation that the message was delivered safely.
     * This may be run after failure.
     */
    private class SendSuccessJob extends JobImpl implements ReplyJob {
        /** <p>Key for decrypting the reply. */
        private final SessionKey _key;
        /** <p>Tags the reply was encrypted with. */
        private final TagSetHandle _tags;
        /** <p>Lease set the message was delivered to. */
        private final LeaseSet _deliveredLS;
        /** <p>Job to cancel when the reply arrives. */
        private final SendTimeoutJob _replyTimeout;

        /**
         * <p>Create a new success job that will be fired when the message encrypted with
         * the given session key and bearing the specified tags are confirmed delivered.
         * This is only instantiated if we are expecting a reply.
         *
         * @param key may be null
         * @param tags may be null
         * @param ls the delivered leaseset or null
         * @param timeout will be cancelled when this is run, may be null
         */
        public SendSuccessJob(SessionKey key,
                              TagSetHandle tags, LeaseSet ls, SendTimeoutJob timeout) {
            super(OutboundClientMessageOneShotJob.this.getContext());
            _key = key;
            _tags = tags;
            _deliveredLS = ls;
            _replyTimeout = timeout;
        }

        public String getName() {return "Verify OB Client Message Send";}

        /**
         * <p>May be run after SendTimeoutJob, will re-add the tags.
         */
        public void runJob() {
            if (_deliveredLS != null) {
                // note that the delivered LS was acked
                // The copy landed, so the resend timer that holds off a second
                // one is no longer needed - the ACKed cache takes over.
                _cache.replyLeaseSetSentOn.remove(_hashPair);
                LeaseSet oldls = _cache.leaseSetCache.putIfAbsent(_hashPair, _deliveredLS);
                // Both branches end the same way - the delivered copy is the one
                // we hold - so the tally is written once, at DEBUG: 123 rows in
                // one 10-minute window of routine cache bookkeeping.
                boolean cached = oldls == null;
                if (oldls != null) {
                    if (_deliveredLS.getDate() > oldls.getDate()) {
                        _cache.leaseSetCache.put(_hashPair, _deliveredLS);
                        cached = true;
                    }
                }
                if (cached) {
                    _log.debugThrottled(debugKey(_toString, "leaseset-cache-add"),
                                        "Reply LeaseSet from " + _toString + " added to cache");
                }
            }
            // do we leak tags here?
            Result old;
            // never succeed twice but we can succeed after fail
            synchronized(OutboundClientMessageOneShotJob.this) {
                old = _finished;
                if (old == Result.SUCCESS) {
                    if (_log.shouldWarn()) {
                        _log.warn("Reply arrived twice -> Already ACKed for " + _toString);
                    }
                    return;
                }
                _finished = Result.SUCCESS;
                // in sync block so we don't race with SendTimeoutJob
                if (_key != null && _tags != null && _leaseSet != null) {
                    SessionKeyManager skm = getContext().clientManager().getClientSessionKeyManager(_from.calculateHash());
                    if (skm != null) {skm.tagsAcked(_encryptionKey, _key, _tags);}
                }
            }
            if (_replyTimeout != null) {getContext().jobQueue().removeJob(_replyTimeout);}

            long sendTime = getContext().clock().now() - _start;
            // The budget this send's own timeout job was set to, when one was ever
            // scheduled - the number that turns "Sent: 62s ago" into "2s late".
            long waitMs = replyWaitMs(_replyTimeout != null ?
                                      _replyTimeout.getTiming().getStartAfter() : 0, _start);
            if (old == Result.FAIL) {
                // A reply that lands a hair past the deadline is the router's own
                // budget being tight, not a peer failing to answer, and the burst
                // shape is what makes it noise: 19 rows in one millisecond for one
                // destination, every one 0s to 15s past a 55s budget. Only a real
                // margin is a finding. Both forms are throttled per destination, so a
                // burst writes one row standing in for the rest.
                if (lateReplyIsWarn(sendTime, waitMs)) {
                    if (_log.shouldWarn()) {
                        _log.warnThrottled(debugKey(_toString, "late-reply-ack"),
                                           replyAckedMessage(true, _toString,
                                                             _clientMessageId.getMessageId(),
                                                             sendTime, waitMs));
                    }
                } else {
                    _log.debugThrottled(debugKey(_toString, "reply-late"),
                                        replyAckedMessage(true, _toString,
                                                          _clientMessageId.getMessageId(),
                                                          sendTime, waitMs));
                }
            } else {
                // The ordinary success of every guaranteed send - 792 rows in one
                // 10-minute window. The round trip is already a stat
                // (client.sendAckTime) and the delivery a history entry, so this
                // row only matters while tracing one message.
                _log.debugThrottled(debugKey(_toString, "reply-acked"),
                                    replyAckedMessage(false, _toString,
                                                      _clientMessageId.getMessageId(),
                                                      sendTime, waitMs));
            }

            getContext().messageHistory().sendPayloadMessage(_clientMessageId.getMessageId(), true, sendTime);
            long nonce = _clientMessage.getMessageNonce();
            if (nonce > 0) {
                getContext().clientManager().messageDeliveryStatusUpdate(_from, _clientMessageId, nonce,
                                                                         MessageStatusMessage.STATUS_SEND_GUARANTEED_SUCCESS);
            }

            int size = _clientMessageSize;

            getContext().statManager().addRateData("client.sendAckTime", sendTime);
            if (_outTunnel != null) {
                if (_outTunnel.getLength() > 0) {size = (int) (((size + 1023) / 1024) * 1024L);} // messages are in ~1KB blocks

                // skip ourselves at first hop
                for (int i = 1; i < _outTunnel.getLength(); i++) {
                    getContext().profileManager().tunnelTestSucceeded(_outTunnel.getPeer(i), sendTime);
                    getContext().profileManager().tunnelDataPushed(_outTunnel.getPeer(i), sendTime, size);
                }
                _outTunnel.incrementVerifiedBytesTransferred(size);
                _outTunnel.recordRealTraffic();
            }
            if (_inTunnel != null) {
                // skip ourselves at last hop
                for (int i = 0; i < _inTunnel.getLength() - 1; i++) {
                    getContext().profileManager().tunnelTestSucceeded(_inTunnel.getPeer(i), sendTime);
                }
            }
        }

        public void setMessage(I2NPMessage msg) { /* No-op - already have the reply */ }
    }

    /**
     * <p>For ECIES only.
     *
     * @since 0.9.46
     */
    private class ECIESReplyCallback extends SendSuccessJob implements ReplyCallback {
        /**
         * <p>Handles an ECIES reply with no ratchet keys.
         *
         * @param ls the lease set to receive the reply through
         * @param timeout the send timeout job to cancel on a reply
         */
        public ECIESReplyCallback(LeaseSet ls, SendTimeoutJob timeout) {super(null, null, ls, timeout);}

        public long getExpiration() {
            // longer timeout so we can have success-after-failure via ratchet
            return Math.max(_overallExpiration, _start + RATCHET_REPLY_TIMEOUT_MS_MIN);
        }

        public void onReply() {super.runJob();}
    }

    /**
     * <p>Whether this send should put a deadline on the lease it reused.
     * <p>Three conditions, all of them needed:
     * <ul>
     *   <li>the send asked for a receipt, because "no receipt" is the only
     *       evidence this layer has about the leg - a send that asked for none
     *       has nothing to be late;</li>
     *   <li>the lease was reused, not just picked: a leg chosen moments ago has
     *       not had a chance to answer, and rotating on its first silence would
     *       move a healthy stream off a working tunnel every round trip;</li>
     *   <li>the client's own window ends before the reply wait does. When the
     *       two coincide the reply timeout already re-picks the path through
     *       {@code dieFatal()}, and a second verdict on the same instant buys
     *       nothing.</li>
     * </ul>
     *
     * @param wantACK true when a receipt was asked for for this send
     * @param leaseWasCached true when {@link #getNextLease()} reused the cached
     *                       lease rather than picking one
     * @param messageExpiration when the client's own window for this message ends
     *                          (ms, router clock)
     * @param replyExpiration when the awaited receipt is given up on, the same
     *                        value the reply timeout is set to (ms, router clock)
     * @return true if the lease should be re-picked at the client's deadline
     * @since 0.9.72+
     */
    static boolean pathVerdictWanted(boolean wantACK, boolean leaseWasCached,
                                     long messageExpiration, long replyExpiration) {
        return wantACK && leaseWasCached && messageExpiration < replyExpiration;
    }

    /**
     * <p>Fired at the deadline the client set for its own message, to decide about
     * the path rather than about the message.
     * <p>The receipt wait runs to {@link #REPLY_TIMEOUT_MS_MIN} so a late receipt
     * can still be honoured, and that is also how long a lease that has stopped
     * carrying anything stays in the per-pair cache - a live router held one lease
     * for 72,776 sends in four minutes while its pool pruned, rejected and topped
     * up tunnels continuously. This job takes the lease out of the cache at the
     * client's deadline; the message itself keeps its full wait, and only the next
     * send picks a different leg.
     *
     * @since 0.9.72+
     */
    private class PathVerdictJob extends JobImpl {
        /** <p>The lease this send rode, so a lease picked since is left alone. */
        private final Lease _verdictLease;

        /**
         * <p>Create the verdict job.
         *
         * @param ctx the router context, supplying the clock, log and outbound cache
         * @param lease the lease the send was dispatched on, may be null
         */
        public PathVerdictJob(RouterContext ctx, Lease lease) {
            super(ctx);
            _verdictLease = lease;
        }

        public String getName() {return "Lease Path Verdict";}

        /**
         * <p>Drops the lease unless this send has already been answered or given
         * up on, or another send has replaced the cached lease in the meantime.
         */
        public void runJob() {
            synchronized (OutboundClientMessageOneShotJob.this) {
                if (_finished != Result.NONE) {return;}
            }
            if (_verdictLease == null || !_cache.leaseCache.remove(_hashPair, _verdictLease)) {
                return;
            }
            getContext().statManager().addRateData(STAT_LEASE_PATH_VERDICT, 1);
            if (_log.shouldInfo()) {
                _log.infoThrottled(debugKey(_toString, "lease-path-verdict"),
                                   "Re-picking the lease for " + _toString +
                                   " -> No receipt by the message deadline" +
                                   " * Window: " + DataHelper.formatDuration(_overallExpiration - _start));
            }
        }
    }

    /**
     * <p>Fired after the basic timeout for sending through the given tunnel has been reached.
     * We'll accept successes later, but won't expect them.
     */
    private class SendTimeoutJob extends JobImpl {
        /** <p>Key for decrypting the reply. */
        private final SessionKey _key;
        /** <p>Tags the reply was encrypted with. */
        private final TagSetHandle _tags;

        /**
         * <p>Create a new timeout job that will be fired when the reply is not received.
         * This is only instantiated if we are expecting a reply.
         *
         * @param key may be null
         * @param tags may be null
         */
        public SendTimeoutJob(SessionKey key, TagSetHandle tags) {
            super(OutboundClientMessageOneShotJob.this.getContext());
            _key = key;
            _tags = tags;
        }

        public String getName() {return "Timeout OB Client Message Send";}

        /**
         * <p>May be run after SendSuccessJob, will have no effect.
         */
        public void runJob() {
            Result old;
            // never fail after success
            synchronized(OutboundClientMessageOneShotJob.this) {
                old = _finished;
                if (old == Result.SUCCESS) {
                    if (_log.shouldInfo()) {
                        _log.info("Reply timeout fired -> Already ACKed for " + _toString);
                    }
                    return;
                }
                // in sync block so we don't fail after success
                if (_key != null && _tags != null && _leaseSet != null) {
                    SessionKeyManager skm = getContext().clientManager().getClientSessionKeyManager(_from.calculateHash());
                    if (skm != null) {skm.failTags(_encryptionKey, _key, _tags);}
                }
            }
            if (old == Result.NONE) {
                // Counted before the row: the row is debug and throttled per
                // destination, so on a stock router this class of failure writes
                // nothing at all, and it is the largest one in the log.
                getContext().statManager().addRateData(STAT_REPLY_TIMEOUT,
                                                       getContext().clock().now() - _start);
                // Debug, throttled per destination: 2,763 of these in one
                // 10-minute window, nearly all of them the same handful of
                // destinations timing out on every send. Nothing is lost by
                // demoting it - the client is handed STATUS_SEND_BEST_EFFORT_-
                // FAILURE and the send-fail row in dieFatal() says the same
                // thing at debug.
                Payload p = _clientMessage.getPayload();
                _log.debugThrottled(debugKey(_toString, "no-reply"),
                                    "No " + replyWaitSubject(_encryptionKey.getType() == EncType.ECIES_X25519,
                                                             _tags != null) +
                                    " from " + _toString +
                                    " -> Reporting best-effort failure" +
                                    " * Sent: " + (p != null ? p.getSize() : 0) + " bytes");
                dieFatal(MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE);
            }
        }
    }

    /**
     * <p>Re-queues this send once the LeaseSet search it was waiting for has had its
     * turn, picking up a LeaseSet that search may have stored in the meantime.
     * A search still running lands the send back on the same gates that decided to
     * hold it, so a search that fails ends the send exactly as it did before the
     * wait existed.
     *
     * @since 0.9.72+
     */
    private class LeaseSetRetryHoldEvent extends SimpleTimer2.TimedEvent {
        /**
         * <p>Waits on this router's shared timer, then re-queues the send it holds.
         */
        LeaseSetRetryHoldEvent() {
            super(getContext().simpleTimer2());
        }

        /**
         * <p>Re-read the target's LeaseSet, so a search that landed while we waited is
         * used by the send being re-queued, and clear the gates that kept this send
         * from seeing it.
         */
        public void timeReached() {
            Hash toHash = _to.calculateHash();
            LeaseSet ls = getContext().clientNetDb(_from.calculateHash()).lookupLeaseSetLocally(toHash);
            if (ls != null) {
                _leaseSet = ls;
                _cache.lsFailCooldown.remove(toHash);
                _cache.lsLookupInFlight.remove(toHash);
                _cache.lsLastValid.put(toHash, getContext().clock().now());
            }
            getContext().jobQueue().addJob(OutboundClientMessageOneShotJob.this);
        }
    }

}
