package net.i2p.router.networkdb.kademlia;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.i2p.crypto.EncType;
import net.i2p.data.Certificate;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.MessageSelector;
import net.i2p.router.ProfileManager;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.router.BanLogger;
import net.i2p.router.TunnelInfo;
import net.i2p.router.util.MaskedIPSet;
import net.i2p.util.Log;
import net.i2p.util.LogSuppressor;

/**
 * <p>Two-phase floodfill store verification.
 * <p>
 * Phase 1 queries the peer we stored to, confirming it still holds a fresh
 * entry (store acceptance that outlives the DSM reply). Phase 2 waits longer,
 * then queries the other floodfill this store published to - a peer that was
 * actually offered the entry, so its answer is about our publish - falling back
 * to a floodfill nearest the routing key when the entry went to only one peer. A missing
 * or stale reply in phase 2 is retried once against the same peer before
 * blaming the store and flooding again — a single under-aged sample must not
 * condemn a flood that is merely in flight.
 */
class FloodfillVerifyStoreJob extends JobImpl {
    /** <p>Logger for the verification job. */
    private final Log _log;
    /** <p>Records why routers were banned. */
    private final BanLogger _banLogger;
    /** <p>The key being verified. */
    private final Hash _key;
    /** <p>The client that published the data. */
    private final Hash _client;
    /** <p>The floodfill currently holding the data. */
    private volatile Hash _target;
    /** <p>The floodfill the query was sent to. */
    private final Hash _sentTo;
    /** <p>The floodfill netdb we serve. */
    private final FloodfillNetworkDatabaseFacade _facade;
    /** <p>When the verified data expires. */
    private long _expiration;
    /** <p>When the current query was sent. */
    private long _sendTime;
    /** <p>Floodfills queried so far. */
    private int _attempted;
    /** <p>When the client published the data. */
    private final long _published;
    /** <p>The message type used for the query. */
    private final int _type;
    /** <p>True if verifying a router info. */
    private final boolean _isRouterInfo;
    /** <p>True if verifying an LS2 lease set. */
    private final boolean _isLS2;
    /** <p>The reply being verified. */
    private MessageWrapper.WrappedMessage _wrappedMessage;
    /** <p>Floodfills not to query again. */
    private final Set<Hash> _ignore;

    /**
     * <p>The peers this store job was asked to write the entry to, captured before
     * {@link #_ignore} starts growing. The flood check deliberately asks a
     * different floodfill, and whether that one was ever offered the entry is what
     * decides whether its answer says anything about it.
     *
     * @since 0.9.72+
     */
    private final Set<Hash> _storeAttempted;
    /**
     * <p>The peers this store offered the entry to, other than the one that accepted
     * it, in the order the flood check should ask them. Empty when the entry went
     * to a single floodfill, which is the case the outsider query is for.
     *
     * @since 0.9.72+
     */
    private final List<Hash> _offeredPeers;
    /**
     * <p>Peers the flood check has already queried, so a timeout or a retry moves on
     * to the next candidate instead of asking the same peer twice. Kept apart from
     * {@link #_ignore}, which already holds every peer in
     * {@link #_storeAttempted} and so cannot answer "have I asked this one".
     *
     * @since 0.9.72+
     */
    private final Set<Hash> _floodAsked;
    /**
     * <p>Phase-2 queries this job gave up on before sending anything, bounded so a key
     * whose reply crypto no candidate can answer cannot spin through the candidate
     * list forever.
     *
     * @since 0.9.72+
     */
    private int _abandoned;
    /** <p>Masked IPs of floodfills already tried. */
    private final MaskedIPSet _ipSet;

    /** <p>Phase 1: confirm the store peer still has the entry. */
    private static final int PHASE_STORE_CHECK = 0;
    /** <p>Phase 2: confirm a different floodfill received the flood. */
    private static final int PHASE_FLOOD_CHECK = 1;

    /** <p>Current phase of the verification. */
    private int _phase;
    /** <p>One same-peer flood-check retry already spent. */
    private boolean _floodRetried;
    /** <p>Keep the current phase-2 target instead of picking a new one. */
    private boolean _requerySame;
    /** <p>When this verify job was created (store success time). */
    private final long _created;
    /** <p>Delay before the first verification phase. */
    private final long _phase1DelayMs;
    /** <p>Delay before the second verification phase. */
    private final long _phase2DelayMs;
    /** <p>Delay before retrying a query. */
    private final long _retryDelayMs;

    /** <p>Config key for the first phase delay. */
    private static final String PROP_PHASE1_DELAY = "router.netDb.verifyPhase1Delay";
    /** <p>Config key for the lease set phase 2 delay. */
    private static final String PROP_PHASE2_DELAY_LS = "router.netDb.verifyPhase2Delay";
    /** <p>Config key for the router info phase 2 delay. */
    private static final String PROP_PHASE2_DELAY_RI = "router.netDb.verifyPhase2RiDelay";
    /** <p>Config key for the query retry delay. */
    private static final String PROP_RETRY_DELAY = "router.netDb.verifyRetryDelay";

    /** <p>Default delay before the first phase. */
    private static final int DEFAULT_PHASE1_DELAY = 5 * 1000;
    /** <p>Default phase 2 delay for lease sets. */
    private static final int DEFAULT_PHASE2_DELAY_LS = 20 * 1000;
    /** <p>Default phase 2 delay for router infos. */
    private static final int DEFAULT_PHASE2_DELAY_RI = 5 * 1000;
    /** <p>Default delay before a retry. */
    private static final int DEFAULT_RETRY_DELAY = 5 * 1000;

    /** <p>Total time allowed for one verification. */
    private static final int VERIFY_TIMEOUT = 30 * 1000;
    /** <p>Floodfills queried for one verification. */
    private static final int MAX_PEERS_TO_TRY = 8;
    /** <p>Leading address bytes that count as a close IP. */
    private static final int IP_CLOSE_BYTES = 3;
    /** <p>Rate stat periods for the verification statistics. */
    private static final long[] RATES = RateConstants.TUNNEL_VERIFY_RATES;
    /**
     * <p>Stat name for how long a verification waits before its flood check starts,
     * in ms - the time from the store being accepted to phase 2 running, which is
     * the only part of a verification the store peer is not involved in.
     */
    static final String STAT_PHASE2_DELAY = "netDb.floodfillVerifyPhase2";

    /**
     * <p>Result of querying the store peer (phase 1).
     */
    enum StoreCheckResult {
        /** <p>Peer returned a fresh entry — proceed to the flood check. */
        FRESH,
        /** <p>Peer no longer has the key — the store did not stick. */
        MISSING,
        /** <p>Peer returned an older entry than we published. */
        STALE,
        /** <p>Timeout or setup failure — do not blame; still flood-check. */
        INDETERMINATE
    }

    /**
     * <p>Result of querying a second floodfill (phase 2).
     */
    enum FloodCheckResult {
        /** <p>Different floodfill has a fresh entry — full success. */
        FRESH,
        /** <p>Peer has no copy — flood may still be in flight or failed. */
        MISSING,
        /** <p>Peer has an older copy — flood may still be in flight or failed. */
        STALE
    }

    /**
     * <p>Classify a phase-1 reply from the store peer.
     *
     * @param isStoreMsg true if the reply was a DatabaseStoreMessage, false for a search reply
     * @param entryFresh true if the entry's date/published is at least what we stored
     * @return the store-check result
     * @since 0.9.71+
     */
    static StoreCheckResult classifyStoreCheck(boolean isStoreMsg, boolean entryFresh) {
        if (!isStoreMsg) {return StoreCheckResult.MISSING;}
        if (!entryFresh) {return StoreCheckResult.STALE;}
        return StoreCheckResult.FRESH;
    }

    /**
     * <p>Whether phase 1 proved the store failed (missing or stale at the peer we stored to).
     * An indeterminate result must not blame the store peer.
     *
     * @param result phase-1 classification
     * @return true if verify should fail immediately and resend
     * @since 0.9.71+
     */
    static boolean storeCheckFailed(StoreCheckResult result) {
        return result == StoreCheckResult.MISSING || result == StoreCheckResult.STALE;
    }

    /**
     * <p>Classify a phase-2 reply from the alternate floodfill.
     *
     * @param isStoreMsg true if the reply was a DatabaseStoreMessage, false for a search reply
     * @param entryFresh true if the entry's date/published is at least what we stored
     * @return the flood-check result
     * @since 0.9.71+
     */
    static FloodCheckResult classifyFloodCheck(boolean isStoreMsg, boolean entryFresh) {
        if (!isStoreMsg) {return FloodCheckResult.MISSING;}
        if (!entryFresh) {return FloodCheckResult.STALE;}
        return FloodCheckResult.FRESH;
    }

    /**
     * <p>Whether to re-query the same phase-2 peer once before blaming.
     * Missing and stale are the only retryable outcomes, and only on the first miss.
     *
     * @param result phase-2 classification
     * @param alreadyRetried true if a same-peer retry was already performed
     * @return true to schedule a retry against the same target
     * @since 0.9.71+
     */
    static boolean shouldRetryFloodCheck(FloodCheckResult result, boolean alreadyRetried) {
        if (alreadyRetried) {return false;}
        return result == FloodCheckResult.MISSING || result == FloodCheckResult.STALE;
    }

    /**
     * <p>The flood-check candidates among the peers this store was asked to write the
     * entry to, excluding the peer that accepted it.
     * <p>
     * A lease set is published to two floodfills, and only the second of them can
     * answer a question about our own publish. The flood check used to ask a
     * floodfill that had never been offered the entry, and on a live router 201 of
     * the 229 flood-check answers in 79 minutes came back "no key" from exactly
     * such a peer while 24 confirmed anything, so the lookup cost a tunnel round
     * trip and reported nothing. Asking the peer we did offer the entry to turns
     * the same lookup into a check that the second copy is still there.
     * RouterInfos and stores that reached a single floodfill leave this list empty,
     * and the nearest-to-key query stays for them: a direct RouterInfo store really
     * is re-flooded by the floodfill, so an unrelated peer's answer there does say
     * something about the flood.
     *
     * @param storeAttempted the peers this store offered the entry to, may be null
     * @param sentTo the peer the store succeeded on, may be null
     * @return the candidates in the order to ask them, never null and possibly empty
     * @since 0.9.72+
     */
    static List<Hash> offeredVerifyPeers(Set<Hash> storeAttempted, Hash sentTo) {
        if (storeAttempted == null || storeAttempted.isEmpty()) {return Collections.emptyList();}
        List<Hash> rv = new ArrayList<>(storeAttempted.size());
        for (Hash h : storeAttempted) {
            if (h != null && !h.equals(sentTo)) {rv.add(h);}
        }
        return Collections.unmodifiableList(rv);
    }

    /**
     * <p>Whether a peer we were offered the entry to can still be asked about it.
     * <p>
     * The same storeability gates {@link #pickTarget()} applies to its own
     * candidates: a peer we would no longer store to is not worth a lookup, and
     * runJob() gives up on the whole verify if it is handed a target whose
     * RouterInfo it cannot resolve locally.
     *
     * @param ri the candidate's RouterInfo as we hold it, null if we have none
     * @param type the database entry type being verified
     * @return true if the candidate may be queried
     * @since 0.9.72+
     */
    static boolean verifyOfferedPeer(RouterInfo ri, int type) {
        if (ri == null || !StoreJob.shouldStoreTo(ri)) {return false;}
        return type != DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2 || StoreJob.shouldStoreEncLS2To(ri);
    }

    /**
     * <p>Whether a flood check may move on to another candidate after a query that was
     * never sent.
     * <p>
     * The bound is the one the send attempts already use, so a key whose reply crypto
     * no candidate can answer gives up after the same number of peers it would have
     * spent round trips on, rather than walking the candidate list forever.
     *
     * @param abandoned candidates already given up on, never negative
     * @param maxCandidates the bound, in peers, for one verification
     * @return true to pick another candidate, false to finish the verification
     * @since 0.9.72+
     */
    static boolean shouldTryNextCandidate(int abandoned, int maxCandidates) {
        return abandoned < maxCandidates;
    }

    /**
     * <p>Absolute time phase 2 may start, relative to verify-job creation.
     *
     * @param createdMs when the verify job was created
     * @param phase2DelayMs configured flood-check delay
     * @return epoch ms at which the flood check may begin
     * @since 0.9.71+
     */
    static long phase2StartTime(long createdMs, long phase2DelayMs) {
        return createdMs + phase2DelayMs;
    }

    /**
     * <p>Delay, then confirm the store peer still holds the entry;
     * after a longer delay, confirm a different floodfill got the flood.
     *
     * @param ctx the router context
     * @param key the hash of the store entry being verified
     * @param client generally the same as key, unless encrypted LS2; non-null
     * @param published getDate() for RI or LS1, getPublished() for LS2
     * @param type the database entry type
     * @param sentTo who to give the credit or blame to, can be null
     * @param toSkip don't query any of these peers, may be null
     * @param facade the floodfill network database facade
     * @since 0.9.53 added toSkip param
     */
    public FloodfillVerifyStoreJob(RouterContext ctx, Hash key, Hash client, long published, int type,
                                   Hash sentTo, Set<Hash> toSkip, FloodfillNetworkDatabaseFacade facade) {
        super(ctx);
        facade.verifyStarted(key);
        _key = key;
        _client = client;
        _published = published;
        _isRouterInfo = type == DatabaseEntry.KEY_TYPE_ROUTERINFO;
        _isLS2 = !_isRouterInfo && type != DatabaseEntry.KEY_TYPE_LEASESET;
        _type = type;
        _log = ctx.logManager().getLog(getClass());
        _banLogger = BanLogger.get(ctx);
        _sentTo = sentTo;
        _facade = facade;
        _ignore = Collections.synchronizedSet(new HashSet<>(8));
        if (toSkip != null) {
            synchronized(toSkip) {_ignore.addAll(toSkip);}
        }
        // Copied, not kept by reference: the caller's skip set is the same object
        // the store jobs keep adding to, and the flood check needs the set as it
        // was when this store finished.
        _storeAttempted = toSkip != null ? new HashSet<Hash>(toSkip) : Collections.<Hash>emptySet();
        _offeredPeers = offeredVerifyPeers(_storeAttempted, sentTo);
        _floodAsked = new HashSet<>(4);
        if (sentTo != null) {
            _ipSet = new MaskedIPSet(ctx, sentTo, IP_CLOSE_BYTES);
            _ignore.add(_sentTo);
        } else {_ipSet = new MaskedIPSet(16);}
        _created = ctx.clock().now();
        _phase1DelayMs = clampDelay(ctx.getProperty(PROP_PHASE1_DELAY, (long) DEFAULT_PHASE1_DELAY),
                                    DEFAULT_PHASE1_DELAY);
        if (_isRouterInfo) {
            _phase2DelayMs = clampDelay(ctx.getProperty(PROP_PHASE2_DELAY_RI, (long) DEFAULT_PHASE2_DELAY_RI),
                                        DEFAULT_PHASE2_DELAY_RI);
        } else {
            _phase2DelayMs = clampDelay(ctx.getProperty(PROP_PHASE2_DELAY_LS, (long) DEFAULT_PHASE2_DELAY_LS),
                                        DEFAULT_PHASE2_DELAY_LS);
        }
        _retryDelayMs = clampDelay(ctx.getProperty(PROP_RETRY_DELAY, (long) DEFAULT_RETRY_DELAY),
                                   DEFAULT_RETRY_DELAY);
        if (sentTo != null) {
            _phase = PHASE_STORE_CHECK;
            getTiming().setStartAfter(_created + _phase1DelayMs);
        } else {
            _phase = PHASE_FLOOD_CHECK;
            getTiming().setStartAfter(phase2StartTime(_created, _phase2DelayMs));
        }
        registerStats(getContext().statManager());
    }

    /**
     * <p>Create the counters the verification job writes.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so a counter written
     * without its registration reports nothing while looking like a working one.
     * The phase-2 wait was in that state: every verification recorded how long
     * it sat before the flood check started, and the sample was thrown away, so
     * the one part of a verification the store peer is not involved in was the
     * part nobody could see. The name is a constant shared by the write site and
     * the registration so the two cannot drift apart.
     * <p>
     * The outcome pair and the phase-2 wait are declared as required; the
     * per-reason breakdown stays plain, as it has always been, so a stock router
     * keeps reporting what it reported before.
     *
     * @param stats the context's stat manager, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        stats.createRequiredRateStat("netDb.floodfillVerifyOK", "Time for successful Floodfill verify (ms)", "NetworkDatabase", RATES);
        stats.createRequiredRateStat("netDb.floodfillVerifyFail", "Time for failed Floodfill verify (ms)", "NetworkDatabase", RATES);
        stats.createRequiredRateStat(STAT_PHASE2_DELAY, "Time before the flood check starts (ms)", "NetworkDatabase", RATES);
        stats.createRateStat("netDb.floodfillVerifyTimeout", "Floodfill verify timeout (ms)", "NetworkDatabase", RATES);
        stats.createRateStat("netDb.floodfillVerifyPhase1OK", "Time to confirm store peer still has entry (ms)", "NetworkDatabase", RATES);
        stats.createRateStat("netDb.floodfillVerifyPhase1Fail", "Time until store peer missing or stale (ms)", "NetworkDatabase", RATES);
        stats.createRateStat("netDb.floodfillVerifyPhase1Timeout", "Store-peer check timeout (ms)", "NetworkDatabase", RATES);
        stats.createRateStat("netDb.floodfillVerifyFailNoKey", "Flood check missing key after retry (ms)", "NetworkDatabase", RATES);
        stats.createRateStat("netDb.floodfillVerifyFailStale", "Flood check stale key after retry (ms)", "NetworkDatabase", RATES);
        stats.createRateStat("netDb.floodfillVerifyRetry", "Flood check same-peer retries", "NetworkDatabase", RATES);
    }

    /**
     * <p>Reject nonsensical delay properties so a bad config cannot busy-loop.
     *
     * @param configured value from the router config
     * @param fallback default to use when configured is out of range
     * @return a delay between 0 and 2 minutes
     */
    private static long clampDelay(long configured, int fallback) {
        if (configured < 0 || configured > 120 * 1000L) {return fallback;}
        return configured;
    }

    public String getName() { return "Verify NetDb Store"; }

    /**
     * <p>Run the current phase: first ask the peer we stored to, then a
     * different floodfill after the flood-check delay has elapsed.
     * <p>
     * Phase 1 failure (missing/stale at the store peer) resends immediately.
     * Phase 2 missing/stale retries the same peer once, then resends.
     */
    public void runJob() {
        if (_phase == PHASE_STORE_CHECK) {
            if (_sentTo == null) {
                enterFloodCheck();
                return;
            }
            _target = _sentTo;
        } else if (_requerySame) {
            _requerySame = false;
            // keep _target
        } else {
            _target = pickTarget();
        }
        if (_target == null) {
            if (_phase == PHASE_STORE_CHECK) {
                enterFloodCheck();
            } else {
                _facade.verifyFinished(_key);
            }
            return;
        }

        // Tracked here, not where the target was chosen: the store-check phase and
        // the same-peer retry both land in runJob(), and only a phase-2 query is a
        // flood-check attempt.
        if (_phase == PHASE_FLOOD_CHECK) {_floodAsked.add(_target);}

        final RouterContext ctx = getContext();
        boolean isInboundExploratory;
        TunnelInfo replyTunnelInfo;
        if (_isRouterInfo || ctx.keyRing().get(_key) != null || _type == DatabaseEntry.KEY_TYPE_META_LS2) {
            replyTunnelInfo = ctx.tunnelManager().selectInboundExploratoryTunnel(_target);
            isInboundExploratory = true;
        } else {
            replyTunnelInfo = ctx.tunnelManager().selectInboundTunnel(_client, _target);
            isInboundExploratory = false;
        }
        if (replyTunnelInfo == null) {
            if (_log.shouldWarn()) {_log.warn("No inbound tunnels to get a reply from -> Trying the next floodfill");}
            abandonTarget();
            return;
        }
        DatabaseLookupMessage lookup = buildLookup(replyTunnelInfo);

        // If we are verifying a leaseset, use the destination's own tunnels,
        // to avoid association by the exploratory tunnel OBEP.
        // Unless it is an encrypted leaseset.
        TunnelInfo outTunnel;
        if (_isRouterInfo || ctx.keyRing().get(_key) != null || _type == DatabaseEntry.KEY_TYPE_META_LS2) {
            outTunnel = ctx.tunnelManager().selectOutboundExploratoryTunnel(_target);
        } else {outTunnel = ctx.tunnelManager().selectOutboundTunnel(_client, _target);}
        if (outTunnel == null) {
            if (_log.shouldWarn()) {_log.warn("No outbound tunnels to verify the store -> Trying the next floodfill");}
            abandonTarget();
            return;
        }

        // garlic encrypt to hide contents from the OBEP
        RouterInfo peer = ctx.netDb().lookupRouterInfoLocally(_target);
        if (peer == null) {
            if (_log.shouldWarn()) {
                _log.warn("No RouterInfo in the local NetDb for the target -> Trying the next floodfill" +
                          "\n* Target: [" + _target.toShortBase64() + "]");
            }
            abandonTarget();
            return;
        }
        EncType type = peer.getIdentity().getPublicKey().getType();
        boolean supportsElGamal = true;
        boolean supportsRatchet = false;
        if (DatabaseLookupMessage.supportsEncryptedReplies(peer)) {
            // register the session with the right SKM
            MessageWrapper.OneTimeSession sess;
            if (isInboundExploratory) {
                EncType ourType = ctx.keyManager().getPublicKey().getType();
                supportsElGamal = ourType == EncType.ELGAMAL_2048 && type == EncType.ELGAMAL_2048;
                supportsRatchet = ourType == EncType.ECIES_X25519 && type == EncType.ECIES_X25519;
                if (supportsElGamal || supportsRatchet) {
                    sess = MessageWrapper.generateSession(ctx, ctx.sessionKeyManager(), VERIFY_TIMEOUT, !supportsRatchet);
                } else {
                    // We don't have a compatible way to get a reply, skip it for now.
                    if (_log.shouldInfo()) {
                        _log.info("Skipping the store verify -> No shared reply encryption with our exploratory keys" +
                                  "\n* Target: [" + _target.toShortBase64() + "]");
                    }
                    abandonTarget();
                    return;
                }
            } else {
                LeaseSetKeys lsk = ctx.keyManager().getKeys(_client);
                // an ElG router supports ratchet replies
                supportsRatchet = lsk != null && lsk.isSupported(EncType.ECIES_X25519) && DatabaseLookupMessage.supportsRatchetReplies(peer);
                // but an ECIES router does not supports ElGamal requests
                supportsElGamal = lsk != null && lsk.isSupported(EncType.ELGAMAL_2048) && type == EncType.ELGAMAL_2048;
                if (supportsElGamal || supportsRatchet) {
                    sess = MessageWrapper.generateSession(ctx, _client, VERIFY_TIMEOUT, !supportsRatchet); // garlic encrypt
                    if (sess == null) {
                        if (_log.shouldWarn()) {_log.warn("No session key manager for the client -> Skipping the store verify" +
                                                          "\n* Target: [" + _target.toShortBase64() + "]");}
                        abandonTarget();
                        return;
                    }
                } else {
                    // We don't have a compatible way to get a reply, skip it for now.
                    if (_log.shouldInfo()) {
                        _log.info("Skipping the store verify -> No shared reply encryption with our client's keys" +
                                  "\n* Target: [" + _target.toShortBase64() + "]");
                    }
                    abandonTarget();
                    return;
                }
            }
            if (sess.tag != null) {
                if (_log.shouldDebug()) {
                _log.debug("Requesting AES reply from [" + _target.toShortBase64() +
                           "]\n* Session key: " + sess.key + "\n* Tag: " + sess.tag.fingerprint());
                }
                lookup.setReplySession(sess.key, sess.tag);
            } else {
                if (_log.shouldDebug()) {
                _log.debug("Requesting AEAD reply from [" + _target.toShortBase64() +
                           "]\n* Session key: " + sess.key + "\n* Tag: " + sess.rtag.fingerprint());
                }
                lookup.setReplySession(sess.key, sess.rtag);
            }
        }
        Hash fromKey;
        I2NPMessage sent;
        if (supportsElGamal) {
            if (_isRouterInfo) {fromKey = null;}
            else {fromKey = _client;}
            _wrappedMessage = MessageWrapper.wrap(ctx, lookup, fromKey, peer);
            if (_wrappedMessage == null) {
                if (_log.shouldWarn()) {_log.warn("Garlic encrypting the lookup failed -> Trying the next floodfill" +
                                                  "\n* Target: [" + _target.toShortBase64() + "]");}
                abandonTarget();
                return;
            }
            sent = _wrappedMessage.getMessage();
        } else {
            // force full ElG for ECIES fromkey or forces ECIES for ECIES peer
            sent = MessageWrapper.wrap(ctx, lookup, peer);
            if (sent == null) {
                if (_log.shouldWarn()) {_log.warn("Encrypting the lookup for the floodfill failed -> Trying the next floodfill" +
                                                  "\n* Target: [" + _target.toShortBase64() + "]");}
                abandonTarget();
                return;
            }
        }

        if (_log.shouldInfo()) {
            LeaseSet ls = _facade.lookupLeaseSetLocally(_key);
            String tunnelName = ls != null ? _facade.getTunnelName(ls.getDestination()) : "";
            String name = !tunnelName.isEmpty() ? " of \'" + tunnelName + "\'" : " of key";
            String phase = _phase == PHASE_STORE_CHECK ? "Store check" : "Flood check";
            _log.info(phase + name + " -> Querying the floodfill" +
                      "\n* Entry: [" + keyTag() + "]" +
                      " * Sent to: [" + (_sentTo != null ? _sentTo.toShortBase64() : "unknown") + "]" +
                      " * Now asking: [" + _target.toShortBase64() + "]");
        }
        _sendTime = ctx.clock().now();
        _expiration = _sendTime + VERIFY_TIMEOUT;
        ctx.messageRegistry().registerPending(new VerifyReplySelector(),
                                              new VerifyReplyJob(getContext()),
                                              new VerifyTimeoutJob(getContext()));
        ctx.tunnelDispatcher().dispatchOutbound(sent, outTunnel.getSendTunnelId(0), _target);
        _attempted++;
    }

    /**
     * <p>Leave the store-peer check and schedule the flood check at
     * created + phase2 delay (immediately if that time already passed).
     * Does not release the verify-in-progress slot.
     */
    private void enterFloodCheck() {
        if (_phase == PHASE_FLOOD_CHECK) {return;}
        _phase = PHASE_FLOOD_CHECK;
        _floodRetried = false;
        _requerySame = false;
        _target = null;
        _attempted = 0;
        final long readyAt = phase2StartTime(_created, _phase2DelayMs);
        final long now = getContext().clock().now();
        getContext().statManager().addRateData(STAT_PHASE2_DELAY, now - _created);
        if (now >= readyAt) {
            runJob();
            return;
        }
        Job cont = new JobImpl(getContext()) {
            public String getName() { return "Flood Verify Phase 2"; }
            public void runJob() { FloodfillVerifyStoreJob.this.runJob(); }
        };
        cont.getTiming().setStartAfter(readyAt);
        getContext().jobQueue().addJob(cont);
    }

    /**
     * <p>The query to the current target could not be set up - no tunnel to reply on,
     * no RouterInfo to encrypt to, no shared reply encryption, no session key
     * manager. None of those is an answer about the entry, so drop this peer and ask
     * the next candidate, the way a timeout already does. The store-check phase moves
     * on to the flood check exactly as it always has.
     * <p>
     * Ending the verify here used to be the common outcome: on a live router 117 of
     * the 396 flood checks that started finished with no answer at all, and 226 log
     * rows named the reply-crypto mismatch as the reason - a fact about the pair of
     * routers, not about whether the entry was stored. Asking the next candidate
     * costs a tunnel selection and a local lookup, not a round trip, because the
     * failing candidate was never sent anything.
     */
    private void abandonTarget() {
        if (_phase == PHASE_STORE_CHECK) {
            enterFloodCheck();
            return;
        }
        if (_target != null) {
            _ignore.add(_target);
            _floodAsked.add(_target);
        }
        if (!shouldTryNextCandidate(_abandoned, MAX_PEERS_TO_TRY)) {
            finishVerify();
            return;
        }
        _abandoned++;
        FloodfillVerifyStoreJob.this.runJob();
    }

    /**
     * <p>Re-query the same phase-2 peer after the retry delay (one shot).
     * Does not release the verify-in-progress slot.
     */
    private void scheduleFloodRetry() {
        _floodRetried = true;
        _requerySame = true;
        getContext().statManager().addRateData("netDb.floodfillVerifyRetry", 1);
        final long readyAt = getContext().clock().now() + _retryDelayMs;
        if (_log.shouldInfo()) {
            _log.info("Flood check retry for [" + keyTag() + "] -> " +
                      (_target != null ? "Requerying [" + _target.toShortBase64() + "]" : "Selecting a new peer") +
                      " * Delay: " + _retryDelayMs + "ms");
        }
        Job cont = new JobImpl(getContext()) {
            public String getName() { return "Flood Verify Retry"; }
            public void runJob() { FloodfillVerifyStoreJob.this.runJob(); }
        };
        cont.getTiming().setStartAfter(readyAt);
        getContext().jobQueue().addJob(cont);
    }

    /**
     * <p>The next peer this store offered the entry to that has not been asked yet and
     * can still be reached, or null when there is none left.
     *
     * @return the flood-check target, or null to fall back to the nearest-to-key selection
     */
    private Hash pickOfferedPeer() {
        for (Hash peer : _offeredPeers) {
            if (_floodAsked.contains(peer)) {continue;}
            RouterInfo ri = getContext().netDb().lookupRouterInfoLocally(peer);
            if (!verifyOfferedPeer(ri, _type)) {
                if (_log.shouldDebug()) {
                    _log.debug("Skipping Floodfill Verify for offered Router [" + peer.toShortBase64() +
                               "] -> We would not store to it now");
                }
                continue;
            }
            return peer;
        }
        return null;
    }

    /**
     * <p>Pick a floodfill to ask about the entry: first a peer this store offered it
     * to, then a responsive floodfill close to the key, but not the one we sent to.
     *
     * @return the floodfill to verify against; falls back to the floodfill we
     *         already stored to when no other peer is available
     */
    private Hash pickTarget() {
        Hash offered = pickOfferedPeer();
        if (offered != null) {return offered;}
        Hash rkey = getContext().routingKeyGenerator().getRoutingKey(_key);
        FloodfillPeerSelector sel = (FloodfillPeerSelector)_facade.getPeerSelector();
        Certificate keyCert = null;
        if (!_isRouterInfo) {
            Destination dest = _facade.lookupDestinationLocally(_key);
            if (dest != null) {
                Certificate cert = dest.getCertificate();
                if (cert.getCertificateType() == Certificate.CERTIFICATE_TYPE_KEY) {keyCert = cert;}
            }
        }
        // How far the search got before it fell back: the floodfills it examined and
        // refused. The row below carries the count, and "no candidates" and "every
        // candidate refused" are different findings.
        int rejected = 0;
        if (keyCert != null) {
            int limit = 0;
            while (limit++ < 100) {
                List<Hash> peers = sel.selectFloodfillParticipants(rkey, 1, _ignore, _facade.getKBuckets());
                if (peers.isEmpty()) {break;}
                Hash peer = peers.get(0);
                RouterInfo ri = getContext().netDb().lookupRouterInfoLocally(peer);
                if (ri != null && StoreJob.shouldStoreTo(ri) && (_type != DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2 || StoreJob.shouldStoreEncLS2To(ri))) {
                    Set<String> peerIPs = new MaskedIPSet(getContext(), ri, IP_CLOSE_BYTES);
                    if (!_ipSet.containsAny(peerIPs)) {
                        _ipSet.addAll(peerIPs);
                        return peer;
                    } else {
                        rejected++;
                        if (_log.shouldDebug()) {
                            _log.debug("Skipping Floodfill Verify for Router [" + peer.toShortBase64() + "] -> Too close to the store");
                        }
                    }
                } else {
                    rejected++;
                    if (_log.shouldDebug()) {
                        _log.debug("Skipping Floodfill Verify for Router [" + peer.toShortBase64() + "] -> Router is too old");
                    }
                }
                _ignore.add(peer);
            }
        } else {
            List<Hash> peers = sel.selectFloodfillParticipants(rkey, 256, _ignore, _facade.getKBuckets());
            if (!peers.isEmpty()) {
                Collections.shuffle(peers);
                return peers.get(0);
            }
        }

        if (_log.shouldWarn()) {
            _log.warnThrottled(NO_VERIFIER_ROW_SUPPRESSOR,
                               noVerifierKey(_key, _isRouterInfo),
                               noVerifierRow(_key, _isRouterInfo, _sentTo, rejected));
        }
        return _sentTo;
    }

    /**
     * <p>This job's entry key, in the bracketed form the console log viewer links for its
     * type - six characters of base64 for a RouterInfo, eight of base32 for a LeaseSet.
     * The job verifies either kind, so every row it writes has to pick the form from
     * {@link #_isRouterInfo} rather than defaulting to one. See
     * {@link KademliaNetworkDatabaseFacade#entryTag(Hash, boolean)} for why the wrong form
     * is a link to an entry that does not exist.
     *
     * @return the tag without brackets, never null
     * @since 0.9.72+
     */
    private String keyTag() {
        return KademliaNetworkDatabaseFacade.entryTag(_key, _isRouterInfo);
    }

    /**
     * <p>The row for a verification whose peer never answered, naming the peer to skip on the
     * next attempt.
     * <p>The ignored peer used to go on a continuation line whatever the head held, so a row
     * that fits the column spent two lines - the one a live router wrote on 2026-12-30,
     * {@code Floodfill Verify of 'skank.i2p' [qiii4iqr] timed out -> Trying another
     * floodfill} plus {@code Ignored: [CCWPn4]}, is 100 columns and does not need the break.
     * The packer takes the decision instead, so a longer tunnel name still wraps and a short
     * one does not.
     *
     * @param what the entry under verification, in the bracketed form for its type, with the
     *             tunnel name in front of it when the entry belongs to a named tunnel
     * @param ignoredTag the unanswered peer's 6-character base64 hash, without brackets
     * @return the row, packed to the column
     * @since 0.9.72+
     */
    static String verifyTimeoutRow(String what, String ignoredTag) {
        return Log.packRow("Floodfill Verify of " + what + " timed out -> Trying another floodfill",
                           "Ignored: [" + ignoredTag + "]");
    }

    /**
     * <p>The row for a store check that timed out, which blames nobody and goes on to the
     * flood check.
     * <p>The same hand-written break as {@link #verifyTimeoutRow}, and the same reason to let
     * the packer own it. The peer is named by {@code Ignored:} in both rows so the two read as
     * one event with one outcome; the store row used to call the same value {@code Router:},
     * beside a head that already carries a bracketed tag for a different object entirely.
     *
     * @param keyTag the entry under verification, without brackets, from {@link #keyTag()}
     * @param ignoredTag the unanswered peer in brackets, or the words saying none was picked
     * @return the row, packed to the column
     * @since 0.9.72+
     */
    static String storeCheckTimeoutRow(String keyTag, String ignoredTag) {
        return Log.packRow("Floodfill store check timed out for [" + keyTag +
                           "] -> Proceeding to the flood check without blaming",
                           "Ignored: " + ignoredTag);
    }

    /**
     * <p>Fallback rows for one entry allowed through before suppressing.
     * <p>Sits above how many verifies of one entry finish inside the window below, so the
     * window is what paces the row and a genuine burst of stores is still reported at
     * once. See {@link #NO_VERIFIER_ROW_SUPPRESSOR}.
     */
    static final int NO_VERIFIER_ROW_BURST = 100;

    /** <p>How long one entry's fallback rows stay hidden, in ms. */
    static final long NO_VERIFIER_ROW_WINDOW_MS = 30 * 60 * 1000L;

    /**
     * <p>Collapses the fallback rows of one entry into a tally.
     * <p>The log's own suppressor paces this row a minute apart, which for a condition
     * that never stops is the whole log window. Its shape is 1,000 repeats inside 60
     * seconds, and this condition repeats every 41 seconds on average: the window expires
     * before the burst is reached, so the window is what writes the row and it writes one
     * every minute. Replaying a live router's 1,504 fallback rows from 2026-12-30 - 592
     * minutes, six entries, 781 of them one entry, some 1ms apart - the default shape
     * writes 353 of them and a half-hour window writes 45, each standing for the verifies
     * it hid. A fresh failure still reports on its first verify, and the entry's state has
     * not changed in half an hour.
     *
     * @since 0.9.72+
     */
    static final LogSuppressor NO_VERIFIER_ROW_SUPPRESSOR =
            new LogSuppressor(NO_VERIFIER_ROW_BURST, NO_VERIFIER_ROW_WINDOW_MS);

    /**
     * <p>The row for a store whose verification found no peer but the one it was stored to.
     * <p>The row used to name nothing at all - no entry, no peer, no reason - so a router
     * that could not verify independently wrote the same sentence over and over: 52 rows in
     * 26 minutes on a live router, eight of them inside five milliseconds, and no reader
     * could tell one store from another, or whether the search had run out of candidates or
     * never had any. The entry says which store is going unverified, the peer says who is
     * being asked the same question twice, and the count says how far the search got before
     * it fell back.
     * <p>The outcome is one clause, never two. The row used to write "Asking the peer we
     * stored it to [x] * Stored to: [y]", saying "stored" twice over one value, and putting
     * the peer in the sentence instead only moved the repetition: "Verifying the store for
     * [x] -> Asking the peer we stored it to [y]" still spent the word twice on one line.
     * The head has already named the store, so the outcome says what is missing and what
     * the job does next.
     * <p>On a live router 1,504 of these rows in 592 minutes named six entries - our own
     * tunnels' leasesets, re-published every minute - so the row is a steady condition, not
     * an event. It is throttled per entry by {@link #noVerifierKey(Hash, boolean)} through
     * {@link #NO_VERIFIER_ROW_SUPPRESSOR}, which is what puts a tally on it.
     * <p>With no peer to fall back to the outcome is different, and the row says so: the
     * verification ends rather than asking the same peer again.
     *
     * @param key the entry being verified, never null
     * @param isRouterInfo true when the entry is a RouterInfo, whose log form is the
     *                     six-character base64 rather than a lease set's
     *                     eight-character base32
     * @param sentTo the peer the store went to, null when there was none
     * @param rejected floodfills examined and refused as too close to the store or too old
     * @return the row, its segments broken between lines to fit the page
     * @since 0.9.72+
     */
    static String noVerifierRow(Hash key, boolean isRouterInfo, Hash sentTo, int rejected) {
        String tag = KademliaNetworkDatabaseFacade.entryTag(key, isRouterInfo);
        String outcome = sentTo != null ? "No second peer, re-asking [" +
                                          sentTo.toShortBase64() + ']' :
                                          "No peer left to ask, ending the check";
        List<String> segs = new ArrayList<>(1);
        if (rejected > 0) {
            segs.add("Candidates rejected: " + rejected);
        }
        return Log.packRow("Verifying the store for [" + tag + "] -> " + outcome,
                           segs.toArray(new String[0]));
    }

    /**
     * <p>The throttle key for {@link #noVerifierRow(Hash, boolean, Hash, int)} - one entry
     * falling back to the same peer is one condition, however many stores of it run.
     * <p>A live router wrote 377 of these rows in 159 minutes over four entries, 14 of them
     * inside one second, because every publish of a lease set starts a verify job and each
     * job reports its own fallback. Keyed by the entry, not the peer: the peer is on the
     * row, and a fallback that changed peer is still the same finding about the same entry.
     *
     * @param key the entry being verified, never null
     * @param isRouterInfo true when the entry is a RouterInfo, so a RouterInfo and a
     *                     LeaseSet of the same hash are not one condition
     * @return the key for {@link net.i2p.util.Log#warnThrottled}, stable per entry
     * @since 0.9.72+
     */
    static String noVerifierKey(Hash key, boolean isRouterInfo) {
        return "no-verifier:" + (isRouterInfo ? "ri:" : "ls:") + key.toBase64();
    }

    /**
     * <p>Builds the database lookup message for verification.
     *
     * @param replyTunnelInfo the tunnel to receive the reply on, source of the
     *                        reply tunnel id and the From field
     * @return non-null
     */
    private DatabaseLookupMessage buildLookup(TunnelInfo replyTunnelInfo) {
        // If we are verifying a leaseset, use the destination's own tunnels,
        // to avoid association by the exploratory tunnel OBEP.
        // Unless it is an encrypted leaseset.
        DatabaseLookupMessage m = new DatabaseLookupMessage(getContext(), true);
        m.setMessageExpiration(getContext().clock().now() + VERIFY_TIMEOUT);
        m.setReplyTunnel(replyTunnelInfo.getReceiveTunnelId(0));
        m.setFrom(replyTunnelInfo.getPeer(0));
        m.setSearchKey(_key);
        m.setSearchType(_isRouterInfo ? DatabaseLookupMessage.Type.RI : DatabaseLookupMessage.Type.LS);
        return m;
    }

    /**
     * <p>Is the entry at least as new as what we published?
     *
     * @param entry entry the floodfill returned, compared against what we published
     * @return true if fresh enough to count as success
     */
    private boolean isFresh(DatabaseEntry entry) {
        if (_isLS2 &&
            entry.getType() != DatabaseEntry.KEY_TYPE_ROUTERINFO &&
            entry.getType() != DatabaseEntry.KEY_TYPE_LEASESET) {
            LeaseSet2 ls2 = (LeaseSet2) entry;
            return ls2.getPublished() >= _published;
        }
        return entry.getDate() >= _published;
    }

    /**
     * <p>Release the verify-in-progress slot for this key.
     */
    private void finishVerify() {
        _facade.verifyFinished(_key);
    }

    /**
     * <p>Ban a peer that returned an entry with a bad signature, then fail.
     *
     * @param delayMs reply latency for stats
     */
    private void banBadEntry(long delayMs) {
        if (_log.shouldWarn()) {
            _log.warn("Banning the router for the rest of the session -> It sent us bad data, probably spoofed" +
                      "\n* Router: [" + _target.toShortBase64() + "]");
        }
        ProfileManager pm = getContext().profileManager();
        pm.dbLookupFailed(_target);
        getContext().banlist().banlistRouterForever(_target, "Sent bad NetDb data");
        _banLogger.logBanForever(_target, getContext(), "Sent bad NetDb data");
        getContext().statManager().addRateData("netDb.floodfillVerifyFail", delayMs);
        finishVerify();
        resend();
    }

    /**
     * <p>Store-peer said the entry is missing or stale — the store itself failed.
     * Blame only the store peer, then resend. No alternate peer was queried yet.
     *
     * @param result never FRESH or INDETERMINATE
     * @param delayMs reply latency for stats
     */
    private void failStoreCheck(StoreCheckResult result, long delayMs) {
        if (_log.shouldInfo()) {
            _log.info("Floodfill store check failed for [" + keyTag() +
                      "] -> Store peer [" + _target.toShortBase64() + "] " +
                      (result == StoreCheckResult.MISSING ? "doesn't have the key"
                                                          : "returned a stale entry"));
        }
        if (_sentTo != null) {getContext().profileManager().dbStoreFailed(_sentTo);}
        getContext().statManager().addRateData("netDb.floodfillVerifyPhase1Fail", delayMs);
        getContext().statManager().addRateData("netDb.floodfillVerifyFail", delayMs);
        finishVerify();
        resend();
    }

    /**
     * <p>Full success: a different floodfill holds a fresh copy — the flood worked.
     *
     * @param delayMs reply latency for stats
     */
    private void succeedFloodCheck(long delayMs) {
        ProfileManager pm = getContext().profileManager();
        pm.dbLookupSuccessful(_target, delayMs);
        if (_sentTo != null) {pm.dbStoreSuccessful(_sentTo);}
        getContext().statManager().addRateData("netDb.floodfillVerifyOK", delayMs);
        if (_log.shouldInfo()) {
            LeaseSet ls = _facade.lookupLeaseSetLocally(_key);
            String tunnelName = ls != null ? _facade.getTunnelName(ls.getDestination()) : "";
            String name = !tunnelName.isEmpty() ? " for \'" + tunnelName + "\'" : " for key";
            _log.info("Floodfill Verify succeeded" + name + " [" + keyTag() + "]");
        }
        if (_isRouterInfo) {_facade.routerInfoPublishSuccessful();}
        finishVerify();
    }

    /**
     * <p>Whether the floodfill that answered the flood check is charged with the
     * missing entry.
     * <p>
     * A lease set is published to two floodfills, and the flood check used to ask a
     * different one of the floodfills nearest the routing key. On a live
     * router 453 checks an hour came back "no key" from a peer that had never been
     * offered the entry, and charging each of them a failed db lookup pushed
     * innocent floodfills down the {@link FloodfillPeerSelector} ordering and, for
     * one that is also a peer of ours, into the BAD floodfill classification that
     * takes it out of tunnel selection - a penalty for a store it was never asked
     * to make. Only a peer we did offer the entry to has an answer worth recording.
     * The flood check now prefers such a peer, so what reaches this predicate is
     * the nearest-to-key selection, which by construction excludes every peer this
     * store wrote to.
     *
     * @param target the floodfill that answered the flood check, may be null
     * @param sentTo the peer the store succeeded on, may be null
     * @param storeAttempted the peers this store job offered the entry to, may be null
     * @return true if a "no key" answer is a finding about this peer
     * @since 0.9.72+
     */
    static boolean blameVerifyPeerForMissing(Hash target, Hash sentTo, Set<Hash> storeAttempted) {
        if (target == null) {return false;}
        // The store peer is charged through dbStoreFailed() instead, and charging
        // it twice would count one failure as two.
        if (target.equals(sentTo)) {return false;}
        return storeAttempted != null && storeAttempted.contains(target);
    }

    /**
     * <p>Whether a failed flood check publishes the entry again.
     * <p>
     * The same reasoning as {@link #blameVerifyPeerForMissing(Hash, Hash, Set)}
     * applies to the re-publish: the flood check asks a floodfill other than the
     * ones we stored to, so "no key" from that peer is the answer we should
     * expect, and on a live router it was 1,193 of 1,211 flood-check failures.
     * Each of those started a new store, and every store starts a flood check
     * that answers the same way 20 seconds later - a loop with no exit, cycling
     * about every 45 seconds per entry. Only an answer from a peer that was
     * offered the entry says the publish did not stick.
     *
     * @param result the flood check's answer
     * @param target the floodfill that answered, may be null
     * @param sentTo the peer the store succeeded on, may be null
     * @param storeAttempted the peers this store job offered the entry to, may be null
     * @return true if the entry should be published again
     * @since 0.9.72+
     */
    static boolean shouldResendAfterFloodCheck(FloodCheckResult result, Hash target, Hash sentTo,
                                               Set<Hash> storeAttempted) {
        if (result == FloodCheckResult.FRESH) {return false;}
        // An older copy is a finding about the store peer whatever peer reported it.
        if (result == FloodCheckResult.STALE) {return true;}
        // Nothing answered: the store is unverified, so try it again.
        if (target == null) {return true;}
        // The store peer itself has lost an entry we published through it.
        if (target.equals(sentTo)) {return true;}
        // With no offer list we cannot tell an outsider from a peer we asked, so
        // the answer is taken at face value.
        if (storeAttempted == null) {return true;}
        // A peer we did offer the entry to also has nothing to say about it.
        return storeAttempted.contains(target);
    }

    /**
     * <p>Phase 2 still missing or stale after any retry — blame the store peer for
     * not flooding, and the verify peer as well when it was offered the entry and
     * still has no answer for us. Re-publish when the answer says the entry did
     * not stick; see {@link #shouldResendAfterFloodCheck(FloodCheckResult, Hash, Hash, Set)}
     * for when it does not.
     *
     * @param result FRESH is not a failure
     * @param delayMs reply latency for stats
     */
    private void failFloodCheck(FloodCheckResult result, long delayMs) {
        ProfileManager pm = getContext().profileManager();
        boolean blameVerify = result != FloodCheckResult.MISSING ||
                              blameVerifyPeerForMissing(_target, _sentTo, _storeAttempted);
        boolean republish = shouldResendAfterFloodCheck(result, _target, _sentTo, _storeAttempted);
        if (result == FloodCheckResult.MISSING) {
            getContext().statManager().addRateData("netDb.floodfillVerifyFailNoKey", delayMs);
            if (_log.shouldInfo()) {
                if (republish) {
                    _log.info("Floodfill verify of [" + keyTag() + "] -> Peer [" +
                              _target.toShortBase64() + "] does not hold the key" +
                              " * Charged: " + (blameVerify ? "yes" : "no"));
                } else {
                    _log.info("Floodfill verify of [" + keyTag() + "] -> Peer [" +
                              _target.toShortBase64() + "] was never offered the key, not re-publishing");
                }
            }
        } else {
            getContext().statManager().addRateData("netDb.floodfillVerifyFailStale", delayMs);
            if (_log.shouldInfo()) {
                _log.info("Floodfill verify failed for [" + keyTag() +
                          "] -> Peer still has an older copy");
            }
        }
        // blame the sent-to peer, but not if we never had one
        if (_sentTo != null) {pm.dbStoreFailed(_sentTo);}
        // Blame the verify peer also, when the answer says something about it.
        // We must use dbLookupFailed() or dbStoreFailed(), neither of which is exactly correct,
        // but we have to use one of them to affect the FloodfillPeerSelector ordering.
        // If we don't do this we get stuck using the same verify peer every time even
        // though it is the real problem - and an unresponsive one is still charged on
        // the timeout path, which is the case that comment was written for.
        if (blameVerify && !_target.equals(_sentTo)) {pm.dbLookupFailed(_target);}
        getContext().statManager().addRateData("netDb.floodfillVerifyFail", delayMs);
        finishVerify();
        if (republish) {resend();}
    }

    /**
     * <p>Handle a search reply (peer does not have the key) for the current phase.
     *
     * @param dsrm the search reply
     * @param delayMs reply latency for stats
     */
    private void handleSearchReply(DatabaseSearchReplyMessage dsrm, long delayMs) {
        ProfileManager pm = getContext().profileManager();
        // assume 0 old, all new, 0 invalid, 0 dup
        pm.dbLookupReply(_target, 0, dsrm.getNumReplies(), 0, 0, delayMs);
        if (_phase == PHASE_STORE_CHECK) {
            failStoreCheck(StoreCheckResult.MISSING, delayMs);
            return;
        }
        if (shouldRetryFloodCheck(FloodCheckResult.MISSING, _floodRetried)) {
            scheduleFloodRetry();
            return;
        }
        // final miss after any retry
        // only for RI... LS too dangerous?
        if (_isRouterInfo) {
            if (_facade.isClientDb() && _log.shouldWarn()) {
                _log.warn("No floodfill holds the client's RouterInfo -> Starting a fresh lookup of it");
            }
            getContext().jobQueue().addJob(new SingleLookupJob(getContext(), dsrm));
        }
        failFloodCheck(FloodCheckResult.MISSING, delayMs);
    }

    /**
     * <p>Handle a store message (entry present) for the current phase.
     *
     * @param entry the entry from the reply
     * @param delayMs reply latency for stats
     */
    private void handleStoreMessage(DatabaseEntry entry, long delayMs) {
        if (!entry.verifySignature()) {
            banBadEntry(delayMs);
            return;
        }
        boolean fresh = isFresh(entry);
        if (_phase == PHASE_STORE_CHECK) {
            StoreCheckResult result = classifyStoreCheck(true, fresh);
            if (storeCheckFailed(result)) {
                failStoreCheck(result, delayMs);
                return;
            }
            getContext().statManager().addRateData("netDb.floodfillVerifyPhase1OK", delayMs);
            if (_log.shouldInfo()) {
                _log.info("Floodfill store check OK for [" + keyTag() +
                          "] -> Store peer still holds the entry");
            }
            enterFloodCheck();
            return;
        }
        FloodCheckResult result = classifyFloodCheck(true, fresh);
        if (result == FloodCheckResult.FRESH) {
            succeedFloodCheck(delayMs);
            return;
        }
        if (shouldRetryFloodCheck(result, _floodRetried)) {
            scheduleFloodRetry();
            return;
        }
        failFloodCheck(result, delayMs);
    }

    /** <p>Matches the reply to one verification query. */
    private class VerifyReplySelector implements MessageSelector {
        /** <p>Matches the reply to a store verification. */
        private VerifyReplySelector() {}
        public boolean continueMatching() {return false;} // only want one match
        public long getExpiration() { return _expiration; }
        public boolean isMatch(I2NPMessage message) {
            int type = message.getType();
            if (type == DatabaseStoreMessage.MESSAGE_TYPE) {
                DatabaseStoreMessage dsm = (DatabaseStoreMessage)message;
                return _key.equals(dsm.getKey());
            } else if (type == DatabaseSearchReplyMessage.MESSAGE_TYPE) {
                DatabaseSearchReplyMessage dsrm = (DatabaseSearchReplyMessage)message;
                return _key.equals(dsrm.getSearchKey());
            }
            return false;
        }
    }

    /** <p>Handles a verification reply. */
    private class VerifyReplyJob extends JobImpl implements ReplyJob {
        /** <p>The reply message being handled. */
        private I2NPMessage _message;
        /**
         * <p>Schedules handling of a verification reply.
         *
         * @param ctx the router context
         */
        public VerifyReplyJob(RouterContext ctx) {super(ctx);}
        public String getName() { return "Handle Floodfill Verification Reply"; }

        public void runJob() {
            long delay = getContext().clock().now() - _sendTime;
            if (_wrappedMessage != null) {_wrappedMessage.acked();}
            final int type = _message.getType();
            if (type == DatabaseStoreMessage.MESSAGE_TYPE) {
                DatabaseStoreMessage dsm = (DatabaseStoreMessage)_message;
                handleStoreMessage(dsm.getEntry(), delay);
            } else if (type == DatabaseSearchReplyMessage.MESSAGE_TYPE) {
                handleSearchReply((DatabaseSearchReplyMessage) _message, delay);
            }
        }

        public void setMessage(I2NPMessage message) {_message = message;}
    }

    /**
     * <p>The netDb store failed to verify, so resend it to a random floodfill peer
     * Fixme - since we now store closest-to-the-key, this is likely to store to the
     * very same ff as last time, until the stats get bad enough to switch.
     * Therefore, pass the failed ff through as a don't-store-to.
     * Let's also add the one we just tried to verify with, as they could be a pair of no-flooders.
     * So at least we'll try THREE ffs round-robin if things continue to fail...
     */
    private void resend() {
        DatabaseEntry ds = _facade.lookupLocally(_key);
        if (ds != null) {
            // By the time we get here, a minute or more after the store started,
            // we may have already started a new store
            // (probably, for LS, and we don't verify by default for RI)
            long newDate;
            LeaseSet ls = _facade.lookupLeaseSetLocally(_key);
            String tunnelName = ls != null ? _facade.getTunnelName(ls.getDestination()) : "";
            String name = !tunnelName.isEmpty() ? " for \'" + tunnelName + "\'" : " for key";

            if (_isLS2 &&
                ds.getType() != DatabaseEntry.KEY_TYPE_ROUTERINFO &&
                ds.getType() != DatabaseEntry.KEY_TYPE_LEASESET) {
                LeaseSet2 ls2 = (LeaseSet2) ds;
                newDate = ls2.getPublished();
            } else {newDate = ds.getDate();}
            if (newDate > _published) {
                if (_log.shouldInfo()) {
                    _log.info("Floodfill verify failed" + name + " -> A newer store already succeeded" +
                              "\n* Entry: [" + keyTag() + "]");
                }
                return;
            }
            Set<Hash> toSkip = new HashSet<>(8);
            if (_sentTo != null) {toSkip.add(_sentTo);}
            if (_target != null) {toSkip.add(_target);}
            // pass over all the ignores for the next attempt
            // unless we've had a crazy number of attempts, then start over
            if (_ignore.size() < 50) {toSkip.addAll(_ignore);}
            if (_log.shouldInfo()) {
                _log.info("Floodfill Verify failed" + name +
                          " [" + keyTag() + "]" +
                          " -> Starting new NetDbStore");
            }
            _facade.sendStore(_key, ds, null, null, FloodfillNetworkDatabaseFacade.PUBLISH_TIMEOUT, toSkip);
        }
    }

    /** <p>Handles a verification reply timeout. */
    private class VerifyTimeoutJob extends JobImpl {
        /**
         * <p>Schedules handling of a verification timeout.
         *
         * @param ctx the router context
         */
        public VerifyTimeoutJob(RouterContext ctx) {super(ctx);}
        public String getName() { return "Timeout Floodfill Verification"; }
        public void runJob() {
            if (_wrappedMessage != null) {_wrappedMessage.fail();}
            long elapsed = getContext().clock().now() - _sendTime;
            if (_phase == PHASE_STORE_CHECK) {
                // Indeterminate: tunnel or peer unreachability is not proof the
                // store peer lost the entry — do not blame; still flood-check.
                getContext().statManager().addRateData("netDb.floodfillVerifyPhase1Timeout", elapsed);
                if (_log.shouldInfo()) {
                    _log.info(storeCheckTimeoutRow(keyTag(),
                                                   _target != null ? "[" + _target.toShortBase64() + "]"
                                                                   : "No peer selected yet"));
                }
                enterFloodCheck();
                return;
            }
            getContext().profileManager().dbLookupFailed(_target); // Only blame the verify peer
            getContext().statManager().addRateData("netDb.floodfillVerifyTimeout", elapsed);
            if (_log.shouldWarn()) {
                LeaseSet ls = _facade.lookupLeaseSetLocally(_key);
                String tunnelName = ls != null ? _facade.getTunnelName(ls.getDestination()) : "";
                // The lease set hash is what this store was for and the only part of the
                // line the console links; the tunnel name is a convenience beside it, when known.
                String what = tunnelName.isEmpty() ? '[' + keyTag() + ']'
                                                   : '\'' + tunnelName + "' [" + keyTag() + ']';
                _log.warn(verifyTimeoutRow(what, _target.toShortBase64()));
            }
            if (_attempted < MAX_PEERS_TO_TRY) {
                // Don't resend, simply rerun FVSJ.this inline and chose somebody besides _target for verification
                _ignore.add(_target);
                FloodfillVerifyStoreJob.this.runJob();
            } else {
                finishVerify();
                resend();
            }
        }
    }
}
