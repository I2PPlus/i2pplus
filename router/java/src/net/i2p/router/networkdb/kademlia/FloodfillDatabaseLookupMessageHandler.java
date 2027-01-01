package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.util.Set;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.HandlerJobBuilder;
import net.i2p.router.Job;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.HandleDatabaseLookupMessageJob;
import net.i2p.router.BanLogger;
import net.i2p.util.Log;
import net.i2p.util.RandomSource;

/**
 * <p>Handler for DatabaseLookupMessage received on floodfills.
 * <p>This class verifies incoming lookup messages, applies throttling and banning policies,
 * and builds appropriate jobs for accepted lookups. Unacceptable lookups are logged and dropped.</p>
 * <p>It tracks lookup statistics such as received, dropped, handled, and matched lookups via the statManager.</p>
 * <p>Supports floodfill and non-floodfill router modes, with special handling for floodfill peers and
 * exploratory lookups.</p>
 */
public class FloodfillDatabaseLookupMessageHandler implements HandlerJobBuilder {
    /** <p>The router answering lookups. */
    private RouterContext _context;
    /** <p>The facade holding the keys being looked up. */
    private FloodfillNetworkDatabaseFacade _facade;
    /** <p>Logger for this class. */
    private Log _log;
    /** <p>Records peers that send bad lookups. */
    private BanLogger _banLogger;
    /** <p>Xor mask for this router's lookup message ids. */
    private final long _msgIDBloomXor = RandomSource.getInstance().nextLong(I2NPMessage.MAX_ID_VALUE);
    /** <p>Rate windows kept for the lookup statistics. */
    private static final long[] RATES = RateConstants.BASIC_RATES;
    /** <p>How long a peer that exceeds the lookup rate is banlisted for. */
    private static final long LOOKUP_BAN_MS = 30 * 60 * 1000L;
    /** <p>A peer is not banned for excessive lookups until the router has been up this long. */
    private static final long BAN_AFTER_UPTIME_MS = 5 * 60 * 1000L;

    /**
     * <p>Handler for floodfill DatabaseLookupMessages.
     *
     * @param context the router context providing system state and utilities
     * @param facade the network database facade used for lookup management and throttling
     */
    public FloodfillDatabaseLookupMessageHandler(RouterContext context, FloodfillNetworkDatabaseFacade facade) {
        _context = context;
        _facade = facade;
        _log = context.logManager().getLog(FloodfillDatabaseLookupMessageHandler.class);
        _banLogger = BanLogger.get(context);
        registerLookupStats(_context.statManager());
    }

    /**
     * <p>Registers the lookup statistics - the ones this handler reports and the ones
     * the lookup jobs it creates report. The handled, matched and encrypted-reply
     * counts are required so they render as a zero rather than as a missing graph
     * before the router has answered anything.
     *
     * @param stats the stat manager to register the lookup stats with
     * @since 0.9.72+
     */
    static void registerLookupStats(StatManager stats) {
        stats.createRateStat("netDb.lookupsReceived", "NetDb lookups we have received", "NetworkDatabase", RATES);
        stats.createRateStat("netDb.lookupsDropped", "NetDb lookups we dropped (throttled)", "NetworkDatabase", RATES);
        // following are for ../HDLMJ
        stats.createRequiredRateStat("netDb.lookupsHandled", "NetDb lookups we have handled", "NetworkDatabase", RATES);
        stats.createRequiredRateStat("netDb.lookupsMatched", "Successful NetDb lookups", "NetworkDatabase", RATES);
        stats.createRequiredRateStat("netDb.lookupsMatchedLeaseSet", "Successful NetDb LeaseSet lookups", "NetworkDatabase", RATES);
        stats.createRequiredRateStat(HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED,
                                     "NetDb lookup replies we encrypted with the requester's reply tag",
                                     "NetworkDatabase", RATES);
        stats.createRateStat("netDb.lookupsMatchedReceivedPublished", "Successful NetDb lookups (published to us)", "NetworkDatabase", RATES);
        // Removed: netDb.lookupsMatchedLocalClosest (no emission; sendClosest delegates to super and the caller does not distinguish). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here was measured.
        // Removed: netDb.lookupsMatchedLocalNotClosest (same). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here was measured.
        // Removed: netDb.lookupsMatchedRemoteNotClosest (same). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here was measured.
    }

    /**
     * <p>
     * Creates a job to handle an incoming DatabaseLookupMessage, or returns null if the lookup should be dropped.
     * <p>This method performs several checks, including: floodfill participation, sender identity,
     * whether the lookup is for this router, throttling, banning, and lookup type compatibility.
     * Logs details about accepted or dropped lookups and updates statistics.</p>
     *
     * @param receivedMessage the incoming message, expected to be a DatabaseLookupMessage
     * @param from the identity of the sender router
     * @param fromHash the hash of the sender router
     * @return a Job to handle the lookup if accepted, or null if dropped
     * @throws ClassCastException if receivedMessage is not a DatabaseLookupMessage
     */
    @Override
    public Job createJob(I2NPMessage receivedMessage, RouterIdentity from, Hash fromHash) {
        _context.statManager().addRateData("netDb.lookupsReceived", 1);

        DatabaseLookupMessage dlm = (DatabaseLookupMessage) receivedMessage;
        final Hash ourRouter = _context.routerHash();
        final boolean isSenderUs = ourRouter != null && ourRouter.equals(dlm.getFrom());
        final boolean shouldLog = _log.shouldWarn() || _log.shouldInfo();
        final String fromBase64 = shouldLog ? dlm.getFrom().toBase64() : "";
        final String searchKeyBase64 = shouldLog && dlm.getSearchKey() != null ? dlm.getSearchKey().toBase64() : "";
        final DatabaseLookupMessage.Type type = dlm.getSearchType();

        final boolean floodfillMode = _context.netDb().floodfillEnabled() || _context.getBooleanProperty("router.floodfillParticipant");
        final boolean ourRI = dlm.getSearchKey() != null && dlm.getSearchKey().equals(ourRouter);
        final String searchType = typeToString(type);
        final boolean isRISearch = type == DatabaseLookupMessage.Type.RI;
        final int keyLength = isRISearch ? 6 : 8;
        final boolean isDirect = dlm.getReplyTunnel() == null;
        final boolean isBanned = dlm.getFrom() != null &&
            (_context.banlist().isBanlisted(dlm.getFrom()) ||
             _context.banlist().isBanlistedHostile(dlm.getFrom()) ||
             _context.banlist().isBanlistedForever(dlm.getFrom()));

        RouterInfo info = (RouterInfo) _context.netDb().lookupLocally(dlm.getFrom());
        final String caps = info != null ? info.getCapabilities() : "";
        final boolean isFF = info != null && caps != null && caps.indexOf(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL) >= 0;
        final boolean shouldThrottle = !isSenderUs && _facade.shouldThrottleLookup(dlm.getFrom(), dlm.getReplyTunnel());
        final boolean shouldBan = !isBanned && _facade.shouldBanLookup(dlm.getFrom(), dlm.getReplyTunnel());
        if (shouldThrottle && _log.shouldDebug()) {
            _log.debug("Throttling lookup from [" + dlm.getFrom().toShortBase64() + "]");
        }
        final boolean shouldAccept = shouldAcceptLookup(isSenderUs, shouldThrottle, shouldBan, ourRI, floodfillMode, isFF, type);
        final long uptime = _context.router().getUptime();
        final long bantime = _context.clock().now() + LOOKUP_BAN_MS;
        DatabaseLookupMessage processedDLM = preProcessDatabaseLookup(dlm, fromHash);
        if (processedDLM == null) {return null;}

        /**
         * <p>The `from` field of a lookup is whatever the sender wrote in it and is
         * authenticated by nothing, so it may name any router on the network.
         * Ban the peer the message actually arrived on instead, and ban nobody
         * when the lookup came in through a reply tunnel and gives us no such
         * peer to prove.
         */
        final Hash banTarget = lookupBanTarget(fromHash);
        if (shouldBan && uptime > BAN_AFTER_UPTIME_MS && banTarget != null) {
            String ipPort = TransportImpl.getRouterIPPort(
                                        _context.netDb().lookupRouterInfoLocally(banTarget));
            _context.banlist().banlistRouter(banTarget, "Excessive lookups" + (isFF ? " (Floodfill)" : ""),
                                             null, null, bantime);
            _banLogger.logBan(banTarget, ipPort, "Excessive lookups" + (isFF ? " (Floodfill)" : ""), bantime);
            _context.commSystem().mayDisconnect(banTarget);

            if (_log.shouldWarn() && dlm.getFrom() != null) {
                StringBuilder message = new StringBuilder(128);
                message.append("Dropping ").append(isDirect ? "direct " : "").append(searchType).append(" lookup from ")
                       .append(isFF ? "floodfill " : "").append("[").append(fromBase64.substring(0,6)).append("]");

                message.append(" and banning for ").append(DataHelper.formatDuration(LOOKUP_BAN_MS)).
                       append(" -> Over the lookup rate").
                       append("\n* Max lookups: ").append(LookupBanHammer.getMaxLookups()).
                       append(" in ").append(DataHelper.formatDuration(LookupBanHammer.getCountWindowMs())).
                       append(" * Max burst: ").append(LookupBanHammer.getBurstThreshold()).
                       append(" in ").append(DataHelper.formatDuration(LookupBanHammer.getBurstWindowMs()));
                // The tunnel the lookup arrived on, named whatever the log level:
                // the clause used to be gated on info inside a warn-guarded
                // block, so at warn level the ban line lost the tunnel it was
                // banning, and the brackets it used are reserved for hashes.
                if (!isDirect) {
                    message.append(" * Reply tunnel: ").append(dlm.getReplyTunnel().getTunnelId());
                }
                // One row per peer, not one per lookup. A peer over the limit
                // sends several lookups and they land on different packet
                // handler threads in the same millisecond, so each sees an
                // unbanned peer and writes its own row. The ban is per peer and
                // the rate limits are global, so the repeat adds only the type
                // word: 20 ban rows in 27 minutes, 6 of them same-peer repeats.
                _log.warnThrottled(lookupBanLogKey(fromBase64), message.toString());
            }

            _context.statManager().addRateData("netDb.lookupsDropped", 1);
            return null;
        } else if (shouldBan) {
            if (_log.shouldDebug() && banTarget == null && dlm.getFrom() != null) {
                _log.debug("Dropping " + (isDirect ? "direct " : "") + searchType + " lookup -> " +
                           "Over the lookup limit but no provable peer to ban");
            }
            _context.statManager().addRateData("netDb.lookupsDropped", 1);
            return null;
        }

        if (!shouldAccept) {
            if (_log.shouldInfo()) {
                logDroppedLookup(searchType, fromBase64, searchKeyBase64, keyLength, isFF, floodfillMode, isDirect, isBanned,
                                 _facade.lookupThrottler(), type);
            }
            _context.statManager().addRateData("netDb.lookupsDropped", 1);
            return null;
        }

        if (_log.shouldInfo()) {
            _log.info(acceptedLookupLine(searchType, fromBase64, searchKeyBase64, keyLength,
                                         dlm.getReplyTunnel()));
        }
        return new HandleFloodfillDatabaseLookupMessageJob(_context, dlm, from, fromHash, _msgIDBloomXor);
    }

    /**
     * <p>The key the ban row collapses repeats under: the peer alone, not the peer
     * and the lookup type. A peer over the lookup limit sends several lookups at
     * once, they are handled on different packet-handler threads within the same
     * millisecond, and each one writes a row. The ban is per peer and the rate
     * limits the row prints are global, so a second row adds only the type word
     * - 20 ban rows in 27 minutes, 6 of them same-peer repeats.
     *
     * @param fromBase64 the claimed sender's identity in Base 64, at least six
     *                   characters, the same six the row itself shows
     * @return the throttle key for this peer's ban rows
     * @since 0.9.72+
     */
    static String lookupBanLogKey(String fromBase64) {
        return "netdb-lookup-ban-" + fromBase64.substring(0, 6);
    }

    /**
     * <p>The line for a floodfill lookup we accepted: who asked, what for, and the
     * tunnel the reply goes back on when there is one.
     * <p>
     * The two hashes stay bracketed and truncated to the lengths the console log
     * viewer links - six characters for a router, eight for a lease set - while
     * the tunnel id does not: brackets are reserved for hashes, and the old
     * <code>[TunnelId 1234567890]</code> squatted on the one form the log viewer
     * parses. The count of accepted lookups is the rate stat
     * {@code netDb.lookupsReceived}, so this line names the peers, not the rate.
     *
     * @param searchType the search type in words, e.g. LeaseSet
     * @param fromBase64 the sender's router hash in Base 64, at least six characters
     * @param searchKeyBase64 the search key in Base 64, at least keyLength characters
     * @param keyLength how many characters of the search key to show, 6 for a
     *                  RouterInfo search and 8 otherwise, so the bracketed form links
     * @param replyTunnel the tunnel the reply goes back on, null for a direct lookup
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String acceptedLookupLine(String searchType, String fromBase64, String searchKeyBase64,
                                     int keyLength, TunnelId replyTunnel) {
        String head = replyTunnel != null ?
                      "Accepted " + searchType + " lookup -> Replying back on the tunnel it arrived on" :
                      "Accepted direct " + searchType + " lookup -> Replying straight to the peer";
        return head +
               "\n* From: [" + fromBase64.substring(0, 6) + "] * Search key: [" +
               searchKeyBase64.substring(0, keyLength) + ']' +
               (replyTunnel != null ? " * Reply tunnel: " + replyTunnel.getTunnelId() : "");
    }

    /**
     * <p>The row for a direct lookup whose reply key names this router, from a peer we can
     * identify - the pre-0.9.67 loopback bug, answered by rewriting the reply key to the peer the
     * lookup really came from.
     * <p>The old row read "from us, actually from [x]", which states the bug as a contradiction
     * instead of the correction being made, and it was written once per lookup with no throttle -
     * 2,013 rows in a 6h41m live window.
     *
     * @param searchType what is being searched for, as {@code typeToString} names it
     * @param peerKey the peer the lookup came from, as its six-character prefix
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String loopbackFixedRow(String searchType, String peerKey) {
        return "Fixing a direct " + searchType + " lookup -> Its reply key named us," +
               " rewriting it to [" + peerKey + ']';
    }

    /**
     * <p>The row for the same loopback lookup when nothing identifies the peer it came from, so
     * there is no reply key to write and the lookup cannot be answered at all.
     *
     * @param searchType what is being searched for, as {@code typeToString} names it
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String loopbackDroppedRow(String searchType) {
        return "Dropping a direct " + searchType + " lookup -> Its reply key is ours" +
               " and no peer was identified";
    }


    /**
     * <p>Handle special cases:
     * - Fix loopback DLM bug (pre-0.9.67) where from was set to self
     * - Reject direct floodfill-to-floodfill lookups of type EXPL or ANY.
     *
     * @param dlm the received lookup message, never modified - corrections return a copy
     * @param fromHash the peer the message actually arrived from, or null if unknown
     * @return the corrected DLM, or null to drop the message
     */
    private DatabaseLookupMessage preProcessDatabaseLookup(DatabaseLookupMessage dlm, Hash fromHash) {
        final DatabaseLookupMessage.Type type = dlm.getSearchType();
        final String searchType = typeToString(type);

        if (dlm.getReplyTunnel() == null) {
            // Fix loopback bug (pre-0.9.67)
            if (dlm.getFrom().equals(_context.routerHash())) {
                if (fromHash != null) {
                    _log.warnThrottled("netDb-dlm-loopback-fixed",
                                       loopbackFixedRow(searchType, fromHash.toShortBase64()));
                    DatabaseLookupMessage newdlm = new DatabaseLookupMessage(_context);
                    newdlm.setFrom(fromHash);
                    newdlm.setSearchType(dlm.getSearchType());
                    newdlm.setSearchKey(dlm.getSearchKey());
                    Set<Hash> dont = dlm.getDontIncludePeers();
                    if (dont != null) {newdlm.setDontIncludePeers(dont);}
                    return newdlm;
                } else {
                    _log.warnThrottled("netDb-dlm-own-router", loopbackDroppedRow(searchType));
                    _context.statManager().addRateData("netDb.lookupsDropped", 1);
                    return null;
                }
            }

            // Block direct EXPL/ANY lookups from floodfills
            if (dlm.getSearchType() == DatabaseLookupMessage.Type.EXPL ||
                dlm.getSearchType() == DatabaseLookupMessage.Type.ANY) {
                RouterInfo to = _facade.lookupRouterInfoLocally(dlm.getFrom());
                if (to != null && to.getCapabilities().indexOf(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL) >= 0) {
                    // INFO, not WARN: another floodfill asking us for an EXPL or ANY
                    // lookup is how the floodfill mesh talks, and we answer it with a
                    // drop every time. The netDb.lookupsDropped stat carries the count.
                    if (_log.shouldInfo()) {
                        _log.info("Dropping direct " + searchType + " lookup from floodfill [" +
                                  dlm.getFrom().toShortBase64() + "]");
                    }
                    _context.statManager().addRateData("netDb.lookupsDropped", 1);
                    return null;
                }
            }
        }

        return dlm;
    }

    /**
     * <p>
     * Logs warning messages when a lookup is dropped due to throttling, banning, or mode restrictions.
     * Does nothing if warning logs are disabled or the sender is already banned.
     *
     * @param searchType the type string of the lookup (e.g. "Exploratory", "RouterInfo")
     * @param fromBase64 the base64 representation of the sender router hash (truncated to 6 chars)
     * @param searchKeyBase64 the base64 representation of the lookup search key (truncated)
     * @param keyLength the length of key substring to log (6 if RouterInfo or 8 chars otherwise)
     * @param isFF true if the sender router is a floodfill
     * @param floodfillMode true if the local router is participating as floodfill
     * @param isDirect true if the lookup is being sent directly (no tunnel)
     * @param isBanned true if the sender router is banned
     * @param throttler the throttler the lookup was measured against, null if there is none
     * @param type the lookup type, used to name a direct exploratory search
     */
    private void logDroppedLookup(String searchType, String fromBase64, String searchKeyBase64, int keyLength, boolean isFF,
                                  boolean floodfillMode, boolean isDirect, boolean isBanned,
                                  LookupThrottler throttler, DatabaseLookupMessage.Type type) {
        if (!_log.shouldInfo() || isBanned) {return;}
        StringBuilder msg = new StringBuilder(128);
        msg.append("Dropping ").append(isDirect ? "direct " : "").append(searchType)
           .append(" lookup from ").append(isFF? "floodfill " : "").append("[").append(fromBase64.substring(0,6)).append("]")
           .append(" for [").append(searchKeyBase64, 0, keyLength).append("]");
        if (!floodfillMode) {msg.append(" -> We are not a floodfill");}
        else if (!isFF || !isDirect) {msg.append(rateReason(throttler));}
        else if (type == DatabaseLookupMessage.Type.EXPL || type == DatabaseLookupMessage.Type.ANY) {
            msg.append(" -> Direct search for Exploratory or Any from floodfill");
        }
        if (_log.shouldInfo())
            _log.info(msg.toString());
    }

    /**
     * <p>The reason a throttled lookup is dropped, naming the caps the lookup was actually
     * measured against rather than a copy of them.
     * <p>The finding is the event and the two caps are its breakdown, on a continuation line - the
     * longest head this row writes is 70 characters, and the caps written beside it carry the row
     * past the log page.
     * <p>Two {@link DataHelper#formatDuration} calls and six concatenations used to sit in a local
     * built for every floodfill lookup that reached this method, at every log level, on a
     * packet-handler thread, and only the dropped-lookup row ever read the result.
     *
     * @param throttler the throttler the lookup was measured against, null if there is none
     * @return the words to append after the finding, opening with the arrow and wrapping the
     *         caps onto one continuation line, never null
     * @since 0.9.72+
     */
    static String rateReason(LookupThrottler throttler) {
        if (throttler == null) {return " -> Over the lookup rate";}
        return " -> Over the lookup rate" +
               "\n* Limit: " + throttler.getMaxLookups() + " lookups in " +
               DataHelper.formatDuration(throttler.getCleanTimeMs()) +
               " * Burst: " + LookupThrottler.getBurstThreshold() + " in " +
               DataHelper.formatDuration(LookupThrottler.getBurstWindowMs());
    }

    /**
     * <p>Determines whether a lookup request should be accepted based on sender identity,
     * throttling and banning status, router participation mode, and type of lookup.
     *
     * @param isSenderUs true if the sender is the local router itself (loopback)
     * @param shouldThrottle true if the lookup request should be throttled (rate limited)
     * @param shouldBan true if the lookup request should be banned (blocked)
     * @param ourRI true if the lookup is for this router's identity
     * @param floodfillMode true if the local router participates as floodfill
     * @param isFF true if the sender router is a floodfill
     * @param type the lookup message type, where exploratory and any lookups are rejected
     * @return true if the lookup is accepted, false if dropped
     *
     * @since 0.9.67+
     */
    private boolean shouldAcceptLookup(boolean isSenderUs, boolean shouldThrottle, boolean shouldBan,
                                       boolean ourRI, boolean floodfillMode, boolean isFF,
                                       DatabaseLookupMessage.Type type) {
        return isSenderUs || (!shouldThrottle && !shouldBan && (ourRI || (floodfillMode && !isFF) ||
               (floodfillMode && isFF && type != DatabaseLookupMessage.Type.EXPL && type != DatabaseLookupMessage.Type.ANY)));
    }

    /**
     * <p>Which router an excessive-lookup ban may name. The <code>from</code> field
     * of a DatabaseLookupMessage is written by whoever sent it and is
     * authenticated by nothing, so it may name any router on the network, and a
     * ban against it punishes a router that never exceeded anything. Only the
     * peer the message actually arrived on can be named; a lookup delivered
     * through a reply tunnel gives us no such peer, so nothing is banned and the
     * lookup is simply dropped.
     *
     * @param fromHash the peer the lookup arrived from, null when it came in through a reply tunnel
     * @return the hash to banlist, or null when nothing in the message proves a peer to ban
     * @since 0.9.72+
     */
    static Hash lookupBanTarget(Hash fromHash) {
        return fromHash;
    }

    /**
     * <p>Converts a DatabaseLookupMessage.Type enum to a human-readable string.
     *
     * @param type the lookup message type
     * @return a descriptive string representation of the type
     *
     * @since 0.9.67+
     */
    private static String typeToString(DatabaseLookupMessage.Type type) {
        switch (type) {
            case EXPL: return "Exploratory";
            case RI:   return "RouterInfo";
            case LS:   return "LeaseSet";
            case ANY:  return "Any";
            default:   return "";
        }
    }

}
