package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.data.router.RouterKeyGenerator;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.BanLogger;
import net.i2p.router.Banlist;
import net.i2p.router.TunnelInfo;
import net.i2p.router.message.SendMessageDirectJob;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;

/**
 * <p>Processes and stores DatabaseStoreMessage data in the floodfill network database.
 * <p>
 * Handles incoming database store operations for both RouterInfo and LeaseSet
 * entries with comprehensive validation, filtering, and storage logic. Implements
 * sophisticated acceptance criteria including version checks, capability validation,
 * reachability assessment, and distance-based routing for floodfill operations.
 * <p>
 * Provides DOS protection through throttling, banlist enforcement, and probabilistic
 * dropping based on database load and peer characteristics. Supports both floodfill
 * and client database contexts with role-specific handling for each entry type.
 * <p>
 * Manages acknowledgment responses, data flooding to other floodfills, and
 * maintains detailed statistics for store operation performance and security.
 */
class HandleFloodfillDatabaseStoreMessageJob extends JobImpl {
    /** <p>Logger for the floodfill store job. */
    private final Log _log;
    /** <p>Logs the misbehaving routers. */
    private final BanLogger _banLogger;
    /** <p>The store message being handled. */
    private final DatabaseStoreMessage _message;
    /** <p>The sender's router identity. */
    private final RouterIdentity _from;
    /** <p>The sender's hash, computed when needed. */
    private Hash _fromHash;
    /** <p>The floodfill network database. */
    private final FloodfillNetworkDatabaseFacade _facade;
    /**
     * <p>Stat name for a peer storing our own client's LeaseSet into the client
     * subDB that owns it - the store is refused without blaming the peer, and
     * this counter is the only record that it happened.
     */
    static final String STAT_LOCAL_LS_TO_LOCAL_CLIENT = "netDb.storeLocalLeaseSetToLocalClient";
    /** <p>Time allowed for the sender's reply. */
    private static final int REPLY_TIMEOUT = (int) (60L * 1000);
    /** <p>Send priority of the store replies. */
    private static final int MESSAGE_PRIORITY = OutNetMessage.PRIORITY_NETDB_REPLY;
    /**
     * <p>Most routers the entry is sent to, lower than the explorers'
     * limit since exploration registers no reply job.
     */
    static final int LIMIT_ROUTERS = SystemVersion.isSlow() ? 1000 : 4000;
    /**
     * <p>Multiple of LIMIT_ROUTERS at which the fast-router admission stops
     * exempting a new entry from the fill-level drop probability. The bandwidth
     * tier that makes a router "fast" is written into its own RouterInfo by its
     * signer, so minted identities all claim it; with no ceiling they are stored
     * by every router that sees them, past the limit, with no admission check at
     * all.
     */
    private static final int FAST_ADMISSION_CEILING = 2;
    /** <p>The bloom filter XOR of the message ids. */
    private final long _msgIDBloomXor;
    /** <p>Delay before a reply is resent. */
    private static final int RESEND_DELAY = 500;

    /**
     * <p>Handle an incoming floodfill DatabaseStoreMessage.
     *
     * @param ctx router context supplying the log manager and base job services
     * @param receivedMessage must never have reply token set if it came down a tunnel
     * @param from identity of the sending router, may be null if the hash is known
     * @param fromHash hash of the sending router, used to decide unsolicited stores
     * @param facade floodfill database the message is stored in
     * @param msgIDBloomXor XOR of the requester's bloom filter, replayed on any reply
     */
    public HandleFloodfillDatabaseStoreMessageJob(RouterContext ctx, DatabaseStoreMessage receivedMessage,
                                                  RouterIdentity from, Hash fromHash,
                                                  FloodfillNetworkDatabaseFacade facade, long msgIDBloomXor) {
        super(ctx);
        _log = ctx.logManager().getLog(getClass());
        _banLogger = BanLogger.get(ctx);
        _message = receivedMessage;
        _from = from;
        _fromHash = fromHash;
        _facade = facade;
        _msgIDBloomXor = msgIDBloomXor;
    }

    public void runJob() {
        long recvBegin = System.currentTimeMillis();

        String invalidMessage = null;
        boolean dontBlamePeer = false; // set if invalid store but not his fault
        boolean wasNew = false;
        RouterInfo prevNetDb = null;
        Hash key = _message.getKey();
        DatabaseEntry entry = _message.getEntry();
        int type = entry.getType();
        long now = getContext().clock().now();
        boolean isBanned = getContext().banlist().isBanlistedForever(key) ||
                           getContext().banlist().isBanlisted(key) ||
                           getContext().banlist().isBanlistedHostile(key);
        if (DatabaseEntry.isLeaseSet(type)) {
            getContext().statManager().addRateData("netDb.storeLeaseSetHandled", 1);
            if (_log.shouldDebug()) {
                // DEBUG, and collapsed per destination, like the RouterInfo receipt below.
                // This row used to append the whole message, whose own rendering is several
                // lines, and a lease-set store runs at ~100/s here, so DEBUG on this class
                // rotated a 30 MB log file in minutes and cost the history the floodfill
                // diagnosis needs. One line, and the same verb pair as the refusal row:
                // this one says we are storing it, the facade's says why it will not.
                _log.debugThrottled("ls-store-recv " + _facade + ' ' + key.toShortBase32() +
                                    (_message.getReplyToken() > 0 ? " publish" : " flood"),
                                    leaseSetStoreRow(_facade.toString(), key, senderHash(),
                                                     _message.getReplyToken() > 0,
                                                     KademliaNetworkDatabaseFacade.comparedDate((LeaseSet) entry),
                                                     now));
            }

            try {
                /**
                 * <p>With the introduction of segmented netDb, the handling of
                 * local LeaseSets has changed substantially, based on the role
                 * being assumed.
                 * Role #1) The 'floodfill' netDb when the router is a FloodFill
                 * The LS will be checked to make sure it arrived directly,
                 * and handled as a normal LS.
                 * Role #2) The 'floodfill' netDb when the router is *NOT* an I2P
                 * network Floodfill.
                 * In this case, the 'floodfill' netDb primarily stores RouterInfos.
                 * However, there are a number of normal cases where it might contain
                 * one or more LeaseSets:
                 * 1. We used to be a floodfill but aren't anymore
                 * 2. We performed a lookup without an active session locally(It won't be RAP)
                 * Role #3) Client netDb will only receive LeaseSets from their client
                 * tunnels, and clients will only publish their LeaseSet out
                 * their client tunnel.
                 * In this role, the only LeaseSet store that should be rejected
                 * is the subDb's client's own LeaseSet.
                 * <p>
                 * Currently, the 'floodfill' netDb will be excluded
                 * from directly receiving a client LeaseSet, due to the
                 * way the selection of FloodFill routers are selected
                 * when flooding a LS.
                 * But even if the host router does not directly receive the
                 * LeaseSets of the clients it hosts, those LeaseSets will
                 * usually be flooded back to it.
                 */
                LeaseSet ls = (LeaseSet) entry;
                /**
                 * <p>If this was received as a response to a query,
                 * FloodOnlyLookupMatchJob called setReceivedAsReply(),
                 * and we are seeing this only as a duplicate,
                 * so we don't set the receivedAsPublished() flag.
                 * Otherwise, mark it as something we received unsolicited, so we'll answer queries
                 * for it.  This flag must NOT get set on entries that we
                 * receive in response to our own lookups.
                 * See ../HDLMJ for more info.
                 */
                if (!_facade.isClientDb()) {
                    if (!ls.getReceivedAsReply()) {ls.setReceivedAsPublished();}
                } else {
                    /**
                     * <p>A client subDB whose owner tries to store its own
                     * LeaseSet is rejected: resolve the LeaseSet hash in the
                     * netDbSegmentor and compare it to the owning _facade.  If
                     * they are equal, reject the store without blaming the peer.
                     */
                    if (getContext().netDbSegmentor().clientNetDB(ls.getHash()).equals(_facade)) {
                        getContext().statManager().addRateData(STAT_LOCAL_LS_TO_LOCAL_CLIENT, 1, 0);
                        dontBlamePeer = true;
                        throw new IllegalArgumentException("Peer attempted to store LOCAL LeaseSet [" +
                                                           key.toShortBase32() + "]" +
                                                           "(DbId: " + _facade + ")");
                    }
                }

                LeaseSet match = _facade.store(key, ls, false);
                if (match == null || KademliaNetworkDatabaseFacade.isNewer(ls, match)) {wasNew = true;}
                /**
                 * <p>The FloodOnlyLookupSelector goes away after the first good reply
                 * So on the second reply, FloodOnlyMatchJob is not called to set ReceivedAsReply.
                 * So then we think it's an unsolicited store.
                 * So we should skip this.
                 * If the 2nd reply is newer than the first, ReceivedAsPublished will be set incorrectly,
                 * that will hopefully be rare.
                 * A more elaborate solution would be a List of recent ReceivedAsReply LeaseSets, with receive time ?
                 * A real unsolicited store is likely to be new - hopefully...
                 */
                else {wasNew = false;}
                if (!wasNew) {
                    Hash from = senderHash();
                    // Not an echo but a peer that is behind: hand it the copy we hold, so it
                    // stops answering later searches with the stale one. Equal dates get
                    // nothing - that is the duplicate-flood case, 93.7% of the dated rows
                    // measured on 2026-12-16. The refusal itself is one row, written by the
                    // facade that decided it, and the sender label passed to the store call
                    // above is what names the deliverer on it.
                    if (match != null && KademliaNetworkDatabaseFacade.isNewer(match, ls)) {
                        _facade.pushNewerLeaseSet(key, match, ls, from);
                    }
                }
            } catch (UnsupportedCryptoException uce) {
                if (_log.shouldError()) {_log.error("Unsupported Encryption: " + DataHelper.messageOf(uce));}
                invalidMessage = uce.getMessage();
                dontBlamePeer = true;
            } catch (IllegalArgumentException iae) {invalidMessage = iae.getMessage();}
        } else if (type == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
            RouterInfo ri = (RouterInfo) entry;
            // Extract first routable IP:port for ban logging
            String _riIP = "";
            for (RouterAddress ra : ri.getAddresses()) {
                if (ra != null && ra.getHost() != null && ra.getPort() > 0) {
                    String host = ra.getHost();
                    StringBuilder ipBuf = new StringBuilder(64);
                    if (host.contains(":") && !host.startsWith("["))
                        _riIP = ipBuf.append('[').append(host).append("]:").append(ra.getPort()).toString();
                    else
                        _riIP = ipBuf.append(host).append(':').append(ra.getPort()).toString();
                    break;
                }
            }
            String cap = ri.getCapabilities();
            boolean isFF = cap.contains("f");
            getContext().statManager().addRateData("netDb.storeRouterInfoHandled", 1);
            if (_fromHash == null && _from != null) {_fromHash = _from.getHash();}

            boolean isUs = getContext().routerHash().equals(key);
            if (!key.equals(_fromHash) && !isUs) {
                if (_message.getReceivedAsReply()) {
                    ri.setReceivedAsReply();
                    if (_message.getReplyToken() > 0) {ri.setReceivedAsPublished();}
                } else {ri.setReceivedAsPublished();}
            }
            if (_log.shouldDebug()) {
                // DEBUG, and collapsed per key and edge, like the LeaseSet row above. At INFO
                // this was the largest single family in the log: 11,919 rows in 8.6 minutes,
                // 34.2% of the ring, one per RouterInfo store, on a router that receives
                // ~1,400 of them an hour. The outcome of the store - stored, refused as a
                // duplicate, refused as stale, rejected as invalid - is reported on its own
                // row, so what is left here is a receipt, and a receipt is DEBUG.
                _log.debugThrottled("ri-store-recv " + key.toShortBase64() + ' ' +
                                    (_message.getReplyToken() > 0 ? "reply" : "push"),
                                    routerInfoStoreRow(_facade.toString(), key, _fromHash,
                                                       _message.getReplyToken() > 0, ri.getPublished(), now));
            }
            try {
                /**
                 * <p>Never store our RouterInfo received from somebody else.
                 * This generally happens from a FloodfillVerifyStoreJob.
                 * If it is valid, it shouldn't be newer than what we have - unless
                 * somebody has our keys...
                 */
                if (isUs) {
                    /**
                     * <p>This is initiated by PeerTestJob from another peer
                     * throw rather than return, so that we send the ack below (prevent easy attack).
                     */
                    dontBlamePeer = true;
                    throw new IllegalArgumentException("Router [" + key.toShortBase64() + "] attempted to store our RouterInfo");
                }
                /**
                 * <p>The key is chosen by whoever sent the message and is not
                 * covered by the entry's signature, so a RouterInfo whose
                 * identity hash differs from it says nothing about the router
                 * the key names. Every ban below names the key, so check the
                 * pairing first: storing any other router's newer RouterInfo
                 * under a victim's hash would get the victim banlisted.
                 */
                if (!keyMatchesIdentity(key, ri)) {
                    Hash id = ri.getIdentity() != null ? ri.getIdentity().getHash() : null;
                    String idStr = id != null ? id.toShortBase64() : "none";
                    if (_log.shouldWarn()) {
                        _log.warn("Dropping NetDbStore -> Store key does not match the RouterInfo identity" +
                                  "\n* Store key: [" + key.toShortBase64() + ']' +
                                  "\n* Identity: [" + idStr + ']');
                    }
                    throw new IllegalArgumentException("Store key [" + key.toShortBase64() +
                                                       "] does not match the RouterInfo identity [" + idStr + ']');
                }
                /**
                 * <p>
                 * If we're in the client netDb context, log a warning since this is not expected.
                 * This is probably impossible but log it if we ever see it so it can be investigated.
                 */
                if (_facade.isClientDb() && _log.shouldWarn()) {
                    _log.warn("Handling RouterInfo [" + key.toShortBase64() + "] store request in client NetDb context of router");
                }
                boolean shouldStore = true;
                if (ri.getReceivedAsPublished()) {
                    // these are often just dup stores from concurrent lookups
                    DatabaseEntry dbe = _facade.lookupLocallyWithoutValidation(key);
                    if (dbe != null) {
                        if (dbe.getType() != DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                            // hash collision
                            // prevent ClassCastException here
                            throw new IllegalArgumentException("Attempt to replace LeaseSet with " + ri);
                        }
                        prevNetDb = (RouterInfo) dbe;
                    }
                    boolean isUnreachable = cap.indexOf(Router.CAPABILITY_REACHABLE) < 0;
                    boolean isSlow = cap.contains("K") || cap.contains("L") || cap.contains("M") || cap.contains("N");
                    boolean isFast = cap.contains("P") || cap.contains("Q") || cap.contains("X");
                    // G takes no new tunnels, so under store pressure it is the
                    // least useful RouterInfo to keep
                    boolean isNoTunnels = cap.indexOf(Router.CAPABILITY_NO_TUNNELS) >= 0;
                    String MIN_VERSION = "0.9.64";
                    String v = ri.getVersion();
                    boolean isOld = VersionComparator.comp(v, MIN_VERSION) < 0;
                    boolean isInvalidVersion = Banlist.isInvalidVersion(v);
                    boolean notFrom = !key.equals(_fromHash);
                    boolean logged = false;

                    if (isBanned) {
                        shouldStore = false;
                        wasNew = false;
                        if (_log.shouldDebug()) {
                            _log.debug("Dropping unsolicited store of banned " + cap +
                                      (isFF ? " Floodfill" : " Router") + " [" +
                                      key.toShortBase64() + "]");
                        }
                    } else if (isInvalidVersion) {
                        shouldStore = false;
                        wasNew = false;
                        // The RouterInfo is dropped either way; whether the
                        // identity is also banlisted is the operator's call -
                        // see the version toggle on /configban.
                        boolean ban = getContext().banlist().isInvalidVersionBanEnabled();
                        if (ban) {
                            getContext().banlist().banlistRouter(key, "Invalid Router version (" + v + ")", null, null, now + 24L * 60 * 60 * 1000);
                            _banLogger.logBan(key, _riIP, "Invalid Router version (" + v + ")", 24L * 60 * 60 * 1000, ri);
                        }
                        if (ban && _log.shouldWarn()) {
                            _log.warn("Dropping unsolicited NetDbStore of " + cap + (isFF ? " Floodfill" : " Router") +
                                      " [" + key.toShortBase64() + "]" +
                                      " and banning for 24h" +
                                      "\n* Invalid Router version: " + v);
                        } else if (!ban && _log.shouldInfo()) {
                            _log.info("Dropping unsolicited NetDbStore of " + cap + (isFF ? " Floodfill" : " Router") +
                                      " [" + key.toShortBase64() + "]" +
                                      "\n* Invalid Router version: " + v);
                        }
                    } else if (prevNetDb == null && bypassesStoreThrottle(isFast, isOld, _facade.getDataStore().size())) {
                        shouldStore = true;
                    } else if (prevNetDb == null) { // actually new
                        if (isUnreachable && isOld) {
                            shouldStore = false;
                            wasNew = false;
                            if (_log.shouldDebug()) {
                                logged = true;
                                _log.debug("Dropping unsolicited store of new " + cap +
                                          (isFF ? " Floodfill" : " Router") + " [" +
                                          key.toShortBase64() +
                                          "] -> " + v);
                            }
                        } else if (isUnreachable && isSlow) {
                            shouldStore = false;
                            wasNew = false;
                            if (_log.shouldDebug()) {
                                logged = true;
                                _log.debug("Dropping unsolicited store of new " + cap +
                                          (isFF ? " Floodfill" : " Router") + " [" +
                                          key.toShortBase64() +
                                          "] -> Unreachable and slow");
                            }
                        } else if (isUnreachable) {
                            shouldStore = false;
                            wasNew = false;
                            if (_log.shouldDebug()) {
                                logged = true;
                                _log.debug("Dropping unsolicited store of new " + cap +
                                          (isFF ? " Floodfill" : " Router") + " [" +
                                          key.toShortBase64() + "] -> Unreachable");
                            }
                        } else if (isOld && isSlow) {
                            shouldStore = false;
                            wasNew = false;
                            if (_log.shouldDebug()) {
                                logged = true;
                                _log.debug("Dropping unsolicited store of new " + cap +
                                          (isFF ? " Floodfill" : " Router") + " [" +
                                          key.toShortBase64() +
                                          "] -> Slow (" + v + ")");
                            }
                        }

                        int count = _facade.getDataStore().size();
                        if (count > LIMIT_ROUTERS) {
                            if (_facade.floodfillEnabled()) {
                                // determine if they're "close enough"
                                // we will still ack and flood by setting wasNew = true even if we don't store locally
                                // so even just-reseeded new routers will get stored to the right place
                                RouterKeyGenerator gen = getContext().routerKeyGenerator();
                                byte[] rkey = gen.getRoutingKey(key).getData();
                                byte[] ourRKey = getContext().routerHash().getData();
                                int distance = (((rkey[0] ^ ourRKey[0]) & 0xff) << 8) |
                                                ((rkey[1] ^ ourRKey[1]) & 0xff);
                                // they have to be within 1/256 of the keyspace
                                if (distance >= 256) {
                                    long until = gen.getTimeTillMidnight();
                                    if (until > FloodfillNetworkDatabaseFacade.NEXT_RKEY_RI_ADVANCE_TIME) {
                                        // appx. 90% max drop rate so even just-reseeded new routers will make it eventually
                                        int pdrop = Math.min(110, (128 * count / LIMIT_ROUTERS) - 128);
                                        if (isUnreachable || isOld || isNoTunnels) {pdrop *= 5;}
                                        else if (notFrom) {pdrop *= 10;}
                                        if (pdrop > 0 && (pdrop >= 128 || getContext().random().nextInt(128) < pdrop)) {
                                            if (_log.shouldDebug() && !logged) {
                                                int percentage = Math.min(pdrop * 100 / 128, 100);
                                                _log.debug("Dropping unsolicited store of new " +
                                                          cap + (isFF ? " Floodfill" : " Router") +
                                                          " [" +
                                                          key.toShortBase64() + "]" +
                                                          " with distance " + distance +
                                                          "\n* Drop probability: " +
                                                          percentage + "%");
                                            }
                                            shouldStore = false;
                                            if (_message.getReplyToken() > 0) {wasNew = true;} // still flood if requested
                                        }
                                    } else {
                                        // almost midnight, recheck with tomorrow's keys
                                        rkey = gen.getNextRoutingKey(key).getData();
                                        ourRKey = gen.getNextRoutingKey(getContext().routerHash()).getData();
                                        distance = (((rkey[0] ^ ourRKey[0]) & 0xff) << 8) |
                                                    ((rkey[1] ^ ourRKey[1]) & 0xff);
                                        if (distance >= 256) {
                                            int pdrop = Math.min(110, (128 * count / LIMIT_ROUTERS) - 128);
                                            if (isUnreachable || isOld || isNoTunnels) {pdrop *= 5;}
                                            else if (notFrom) {pdrop *= 10;}
                                            if (pdrop > 0 && (pdrop >= 128 || getContext().random().nextInt(128) < pdrop)) {
                                                if (_log.shouldDebug() && !logged) {
                                                    _log.debug("Dropping unsolicited store of " +
                                                               "new " + cap +
                                                               (isFF ? " Floodfill" : " Router") +
                                                               " [" +
                                                               key.toShortBase64() +
                                                               "]" +
                                                               " with distance " + distance);
                                                }
                                                shouldStore = false;
                                                if (_message.getReplyToken() > 0) {wasNew = true;} // still flood if requested
                                            }
                                        }
                                    }
                                }
                                if (shouldStore && _log.shouldDebug()) {
                                    _log.debug("[" + _facade + "] -> Allowing an unsolicited store of a new " + cap +
                                               (isFF ? " floodfill" : " router") + " [" +
                                               key.toShortBase64() + "]" +
                                               " with distance " + distance);
                                }
                            } else {
                                if (isFF && isUnreachable) {
                                    shouldStore = false;
                                    if (_log.shouldDebug() && !logged) {
                                        logged = true;
                                        _log.debug("Dropping unsolicited store of new " + cap +
                                                  " Floodfill [" + key.toShortBase64() +
                                                  "] -> Unreachable");
                                        }
                                } else if (isUnreachable && isOld && !logged) {
                                    shouldStore = false;
                                    if (_log.shouldDebug()) {
                                        logged = true;
                                        _log.debug("Dropping unsolicited store of new " + cap +
                                                  (isFF ? " Floodfill" : " Router") +
                                                  " [" + key.toShortBase64() + "] -> Unreachable (" + v + ")");
                                    }
                                }
                                // non-ff - up to 100% drop rate
                                int pdrop = (128 * count / LIMIT_ROUTERS) - 128;
                                if (isUnreachable || isOld || isNoTunnels) {pdrop *= 5;}
                                else if (notFrom) {pdrop *= 10;}
                                if (pdrop > 0 && (pdrop >= 128 || getContext().random().nextInt(128) < pdrop)) {
                                    if (_log.shouldDebug() && !logged) {
                                        int percentage = Math.min(pdrop * 100 / 128, 100);
                                        _log.debug("Dropping unsolicited store of new " + cap +
                                                  (isFF ? " Floodfill" : " Router") +
                                                  " [" + key.toShortBase64() + "] -> Drop probability: " + percentage + "%");
                                    }
                                    shouldStore = false;
                                    // don't bother checking ban/blocklists.
                                }
                            }
                        }
                        if (shouldStore && _log.shouldInfo()) {
                            _log.info("Handling unsolicited NetDbStore of new " + cap + (isFF ? " Floodfill" : " Router") +
                                      " [" + key.toShortBase64() + "]");
                        }
                    } else if (prevNetDb.getPublished() >= ri.getPublished()) {shouldStore = false;}
                    else {
                        if (_log.shouldInfo()) {
                            // Ages, not wall-clock times, and one line: the row used to
                            // print two absolute publish dates on a continuation line under
                            // a [MainNetDb] prefix the console reads as a router hash.
                            _log.info(_facade + " -> Found a newer RouterInfo [" + key.toShortBase64() +
                                      "] * Published: " +
                                      KademliaNetworkDatabaseFacade.leaseDate(ri.getPublished(), now) +
                                      " * Ours: " + KademliaNetworkDatabaseFacade.leaseDate(prevNetDb.getPublished(), now));
                        }
                        if (!ri.getIdentity().getPublicKey().equals(prevNetDb.getIdentity().getPublicKey())) {
                            if (_log.shouldWarn()) {
                                _log.warn("Dropping unsolicited NetDbStore of " + cap + (isFF ? " Floodfill" : " Router") +
                                          " [" + key.toShortBase64() + "]" +
                                          " and banning for 8h" +
                                          "\n* Inconsistent public keys");
                            }
                            getContext().banlist().banlistRouter(key, "Inconsistent public keys", null, null, now + 8L * 60 * 60 * 1000);
                            _banLogger.logBan(key, _riIP, "Inconsistent public keys", 8L * 60 * 60 * 1000, ri);
                            shouldStore = false;
                        } else if (!ri.getIdentity().getSigningPublicKey().equals(prevNetDb.getIdentity().getSigningPublicKey())) {
                            if (_log.shouldWarn()) {
                                _log.warn("Dropping unsolicited NetDbStore of " + cap + (isFF ? " Floodfill" : " Router") +
                                          " [" + key.toShortBase64() + "]" +
                                          " and banning for 8h" +
                                          "\n* Inconsistent signing keys");
                            }
                            getContext().banlist().banlistRouter(key, "Inconsistent signing keys", null, null, now + 8L * 60 * 60 * 1000);
                            _banLogger.logBan(key, _riIP, "Inconsistent signing keys", 8L * 60 * 60 * 1000, ri);
                            shouldStore = false;
                        }
                    }
                }
                if (shouldStore) {
                    if (_facade.isClientDb() && _log.shouldWarn()) {
                        _log.warn("Storing a RouterInfo in the client NetDb -> Router: [" +
                                  key.toShortBase32() + "]" +
                                  "\n* Rare, and should have been handled by the inbound message dispatcher");
                    }
                    // No push-back here, unlike the lease-set branch above. A router
                    // publishes its own RouterInfo on its own schedule, so a floodfill
                    // left holding an older one is corrected by that router at its next
                    // publish; a LeaseSet is published by a client through its gateway,
                    // and nothing else closes the gap. The traffic is not free either -
                    // 41,533 refusals over 5,699 routers in the 2026-12-16 ring, and a
                    // RouterInfo is orders of magnitude larger than the LeaseSet we do
                    // push. A stale RouterInfo is usually still usable besides, while a
                    // stale LeaseSet points at dead tunnels.
                    //
                    // The refusal is one row, at the store that decides it, and the sender
                    // label is the half only this job knows: 41,533 refusals could not say
                    // whether the router published its own stale copy or a neighbour
                    // flooded one at us.
                    prevNetDb = _facade.store(key, ri, true, senderLabel(key, senderHash()));
                    wasNew = ((null == prevNetDb) || (prevNetDb.getPublished() < ri.getPublished()));
                }
                // Check new routerinfo address against blocklist
                if (wasNew) {
                    // TODO should we not flood temporarily banned routers either?
                    boolean forever = getContext().banlist().isBanlistedForever(key);
                    if (forever || isBanned) {
                        wasNew = false; // don't flood
                        shouldStore = false; // don't call heardAbout()
                    }
                    if (prevNetDb == null) {
                        if (!forever && getContext().blocklist().isBlocklisted(ri)) {
                            if (_log.shouldWarn()) {
                                _log.warn(blocklistedPeerRow(true, blocklistPeerTag(key),
                                              getContext().blocklist().blocklistedAddress(ri), -1, -1));
                            }
                            wasNew = false; // don't flood
                            shouldStore = false; // don't call heardAbout()
                        }
                    } else if (!forever) {
                        Collection<RouterAddress> oldAddr = prevNetDb.getAddresses();
                        Collection<RouterAddress> newAddr = ri.getAddresses();
                        if ((!newAddr.equals(oldAddr)) && getContext().blocklist().isBlocklisted(ri)) {
                            if (_log.shouldWarn()) {
                                _log.warn(blocklistedPeerRow(false, blocklistPeerTag(key),
                                              getContext().blocklist().blocklistedAddress(ri),
                                              newAddr.size(), oldAddr.size()));
                            }
                            wasNew = false; // don't flood
                            shouldStore = false; // don't call heardAbout()
                        }
                    }
                }
                if (shouldStore && ri.getCapabilities().indexOf(Router.CAPABILITY_REACHABLE) >= 0) {
                    getContext().profileManager().heardAbout(key);
                }
            } catch (UnsupportedCryptoException uce) {
                invalidMessage = uce.getMessage();
                dontBlamePeer = true;
            } catch (IllegalArgumentException iae) {invalidMessage = iae.getMessage();}
        } else {
            if (_log.shouldError()) {
                // Was a bare type int with the whole message dumped after it. The
                // message's own rendering opens with a continuation line, so the "\n* "
                // in front of it rendered as a blank "* " row, and the number named
                // nothing.
                _log.error("Not storing an entry of unknown type -> Not a RouterInfo or a LeaseSet" +
                           " * Type: " + typeName(entry.getType()));
            }
            return; // don't ack or flood
        }

        long recvEnd = System.currentTimeMillis();
        getContext().statManager().addRateData("netDb.storeRecvTime", recvEnd-recvBegin);

        // ack even if invalid
        // in particular, ack our own RI (from PeerTestJob)
        // TODO any cases where we shouldn't?
        if (_message.getReplyToken() > 0) {sendAck(key);}
        long ackEnd = System.currentTimeMillis();

        if (_from != null) {_fromHash = _from.getHash();}
        if (_fromHash != null) {
            if (invalidMessage == null || dontBlamePeer) {
                getContext().profileManager().dbStoreReceived(_fromHash, wasNew);
                getContext().statManager().addRateData("netDb.storeHandled", ackEnd-recvEnd);
            } else if (!KademliaNetworkDatabaseFacade.isStaleRouterInfo(invalidMessage)) {
                // A RouterInfo older than the one we hold is left out of this branch on
                // purpose: the facade already refused it and wrote the one row for that
                // refusal, naming the sender and the deciding date, and this delivery is
                // the same event - 4,630 second rows in 64 minutes. It also does not
                // count against the peer.
                //
                // The data was unusable and it was his fault: count it against
                // the peer's bad-reply rate, the counter a bad lookup reply
                // already feeds, so a peer that keeps serving us entries that
                // do not belong under their key stops being used for db work.
                getContext().profileManager().dbStoreInvalid(_fromHash);
                if (_log.shouldDebug()) {
                    // The key is named because it is the half the reason does
                    // not carry: the row says the LeaseSet belongs to [x],
                    // while the fact worth having is which key it was written
                    // under. Collapsed per key and payload pair - the pairing
                    // belongs to the sender, and every floodfill closest to
                    // the key forwards the same broken copy.
                    _log.debugThrottled(invalidStoreRowKey(key, entry),
                                        "Invalid store for [" +
                                        storeKeyLabel(key, entry) + "] from [" +
                                        _fromHash.toShortBase64() + "] -> " +
                                        KademliaNetworkDatabaseFacade
                                        .stripStoreWrapper(invalidMessage));
                }
            }
        } else if (invalidMessage != null && !dontBlamePeer &&
                   !KademliaNetworkDatabaseFacade.isStaleRouterInfo(invalidMessage)) {
            // Delivered with no sender to blame - a store relayed to us over a path
            // that does not name one. The stale case is left to the facade's row.
            _log.debugThrottled(invalidStoreRowKey(key, entry),
                                "Invalid store for [" +
                                storeKeyLabel(key, entry) + "] -> " +
                                KademliaNetworkDatabaseFacade
                                .stripStoreWrapper(invalidMessage) +
                                " * No sender to blame");
        }

        // flood it
        if (invalidMessage == null && _facade.floodfillEnabled() && _message.getReplyToken() > 0) {
            if (wasNew) {
                // DOS prevention
                // Note this does not throttle the ack above
                if (_facade.shouldThrottleFlood(key)) {
                    if (_log.shouldWarn()) {
                        // Throttled per entry: one entry re-stored past its allowance
                        // writes this row on every copy - a live router refused the same
                        // entry 106 times in 159 minutes, one row every 90 seconds, and
                        // every one of them said the same thing.
                        _log.warnThrottled(floodRefusalRowKey(key),
                                           floodThrottledRow(storeKeyLabel(key, entry),
                                                             FloodThrottler.MAX_FLOODS));
                    }
                    getContext().statManager().addRateData("netDb.floodThrottled", 1);
                    return;
                }
                // One of the in-flight slots, or the entry is not flooded. The
                // per-key throttle above cannot bound this: a sender working
                // through distinct keys stays under it and gets a thread each.
                if (!_facade.tryFloodSlot()) {
                    if (_log.shouldWarn()) {
                        // One key for the whole condition: every slot is busy for every
                        // entry at once, so collapsing per entry would hide how many
                        // floods were refused while naming a different entry each time.
                        _log.warnThrottled(FLOOD_SLOT_REFUSAL_ROW_KEY,
                                           floodSlotRow(storeKeyLabel(key, entry),
                                                        FloodThrottler.MAX_CONCURRENT_FLOODS));
                    }
                    getContext().statManager().addRateData("netDb.floodThrottled", 1);
                    return;
                }
                // Flood in separate thread to avoid blocking main thread
                Runnable floodTask = () -> {
                    long floodBegin = System.currentTimeMillis();
                    try {
                        // Skip the peer we got this from - it holds the entry already.
                        _facade.flood(entry, senderHash());
                        long floodEnd = System.currentTimeMillis();
                        getContext().statManager().addRateData("netDb.storeFloodNew", floodEnd-floodBegin, 60L * 1000);
                    } finally {
                        _facade.releaseFloodSlot();
                    }
                };
                I2PThread worker = new I2PThread(floodTask, "FloodWorker", true);
                try {
                    worker.start();
                } catch (RuntimeException | Error e) {
                    // The worker never ran, so nothing else will hand the slot back.
                    _facade.releaseFloodSlot();
                    throw e;
                }
            } else {
                // don't flood it *again*
                getContext().statManager().addRateData("netDb.storeFloodOld", 1);
            }
        }
    }

    /**
     * <p>The router that sent this store message, or null when no sender came with it.
     * <p>A direct send names itself - SSU hands us the peer hash, NTCP the peer's
     * identity - but a publish delivered through a tunnel carries no router hash at
     * all, and that is the one case the log has to say so rather than guess.
     *
     * @return the sender's hash, or null
     * @since 0.9.72+
     */
    private Hash senderHash() {
        if (_fromHash == null && _from != null) {_fromHash = _from.getHash();}
        return _fromHash;
    }

    /**
     * <p>The label {@link #senderLabel} returns when the router that delivered the store is
     * the router the entry names. A row builder that treats that case as the expected one
     * compares against this instead of retyping the words.
     *
     * @since 0.9.72+
     */
    static final String SELF_SENDER = "that router";

    /**
     * <p>How to name the router that delivered a store, or nothing when the delivery
     * carries no router to name.
     * <p>An RI is the one entry whose key and sender are usually the same router - a
     * router publishes its own, and floodfills carry it onward - so when they match the
     * row says so in words rather than printing one hash twice and leaving the reader to
     * notice. A store that arrived through a tunnel, or a flood, carries no sender at
     * all, and the caller leaves the sender off its row rather than printing a word no
     * router answers to: 77,384 of 78,700 flooded LeaseSet receipts in a 183-minute ring
     * read {@code From [unknown]}, a segment that named nothing on 98% of the rows.
     *
     * @param key the router the entry names
     * @param from the router that sent it, or null for a tunnel-delivered or flooded store
     * @return {@link #SELF_SENDER} or a six-character bracketed base64 hash, or null
     *         when there is no sender to name
     * @since 0.9.72+
     */
    static String senderLabel(Hash key, Hash from) {
        if (from == null) {return null;}
        return from.equals(key) ? SELF_SENDER : "[" + from.toShortBase64() + "]";
    }

    /**
     * <p>The peer of a refused store, in the form a log row carries a router.
     *
     * @param key the peer's hash
     * @return the bracketed six-character hash, or {@code [Us]} for this router
     */
    private String blocklistPeerTag(Hash key) {
        return PeerLogFormatter.routerHashTag(key, getContext().routerHash());
    }

    /**
     * <p>The row for a RouterInfo refused because an address in it is on the blocklist.
     * <p>The address is the finding. The old row read {@code Blocklisting new peer
     * [vvnfV7]} - 27 of them in a 24-minute window, each naming a peer and nothing else:
     * not which address matched, so an operator could not tell which entry in the
     * blocklist file had fired, and not what the router did about it, which is to refuse
     * the store and flood nothing. The DEBUG form appended the whole RouterInfo, a
     * multi-line block that buried the row's own subject twenty lines down.
     * <p>The peer hash is a router, so it is the six-character Base64 form - the second
     * row used to print eight characters of Base32, which the console linkifier reads as
     * a lease set and links to a destination that does not exist.
     * <p>The address rides the finding and the peer rides the subject, so the measured row
     * is one line: {@code Refusing a new peer's RouterInfo [lBSaCC] -> 47.164.9.104 is
     * blocklisted}. The form before it labelled both and spent a second rendered line on
     * the address alone - 91 characters of text across two lines of the log page - because
     * a {@code Router: [hash]} segment used up the room the finding had left.
     *
     * @param isNewPeer true when this is the peer's first RouterInfo here, false when
     *                  it already had one and the addresses changed
     * @param routerTag the peer, from {@link PeerLogFormatter#routerHashTag}
     * @param address the address that matched the blocklist, null when it is not known
     * @param newAddresses how many addresses the new RouterInfo holds, negative to leave
     *                     the segment off, as it is for a first RouterInfo where there
     *                     is no old set
     * @param oldAddresses how many addresses the RouterInfo we held before it
     * @return the row, one line whenever the address fits beside the finding
     * @since 0.9.72+ the address rides the finding instead of being a labelled segment
     */
    static String blocklistedPeerRow(boolean isNewPeer, String routerTag, String address,
                                     int newAddresses, int oldAddresses) {
        List<String> counts = new ArrayList<>(3);
        if (newAddresses >= 0) {counts.add("New addresses: " + newAddresses);}
        if (oldAddresses >= 0) {counts.add("Previous addresses: " + oldAddresses);}
        String head = "Refusing " + (isNewPeer ? "a new peer's RouterInfo"
                                              : "a peer that changed address") + ' ' + routerTag;
        if (address == null) {
            return Log.packRow(head + ARROW + "An address is on the blocklist", counts);
        }
        // A full-form IPv6 is 39 characters and does not fit beside the finding inside the
        // page; the address then goes down as a segment rather than the head running past
        // the page with the value it exists to name.
        String finding = address + " is blocklisted";
        if (head.length() + ARROW.length() + finding.length() <= ROW_BUDGET) {
            return Log.packRow(head + ARROW + finding, counts);
        }
        counts.add(0, "Address: " + address);
        return Log.packRow(head + ARROW + "Address is on the blocklist", counts);
    }

    /** <p>Columns one rendered line of this row may use, as the house rules set them. */
    private static final int ROW_BUDGET = 100;

    /** <p>Between the event and what happened, as the house rules write it. */
    private static final String ARROW = " -> ";

    /**
     * <p>The row for a RouterInfo store we received, before it is validated or stored.
     * <p>The pair to read it beside is {@link KademliaNetworkDatabaseFacade#duplicateRouterInfoRow}:
     * this one says we are storing it, that one says why we are not. The row used to open
     * with {@code [MainNetDb]} - a form the console linkifier parses as a router hash - wrap
     * the publish time onto a continuation line, print it as a wall-clock time rather than
     * an age, and append "reply req." or "unsolicited" as a bare suffix. It named the
     * sender's capability string, which repeats what the peers page says, and left out
     * which edge the store arrived on, the one thing that separates a client publish from
     * a flood. Measured live on 2026-12-16 after that fix: 11,919 of these rows in an
     * 8.6-minute ring, 34.2% of the log, one per store, the largest family in the file -
     * so the row is now DEBUG and collapsed per key and edge, like the LeaseSet receipt.
     *
     * @param facade the NetDb that received it, {@code MainNetDb} or {@code ClientNetDb}
     * @param key the router the store names
     * @param from the router that sent it, or null for a tunnel-delivered store
     * @param isDirect true if the sender asked for an ack, false for a flooded copy
     * @param published the store's publish date, in ms since the epoch
     * @param now the current time, in ms since the epoch
     * @return the log message, on one line, with the sender, the publish age and the edge
     * @since 0.9.72+
     */
    static String routerInfoStoreRow(String facade, Hash key, Hash from, boolean isDirect, long published,
                                     long now) {
        return storeReceiptRow(facade, "RouterInfo", key.toShortBase64(), senderLabel(key, from), isDirect,
                               published, now);
    }

    /**
     * <p>The row for a LeaseSet store we received, before it is validated or stored.
     * <p>The same pair as the RouterInfo receipt and the facade's refusal row: this row says
     * we are storing it, the refusal row says why we are not. It used to read "Handling a
     * NetDbStore of a LeaseSet", which named neither the verb the reader cares about nor the
     * sender, and printed the destination at full 60-character base32.
     *
     * @param facade the NetDb that received it, {@code MainNetDb} or {@code ClientNetDb}
     * @param key the destination the store names
     * @param from the router that sent it, or null for a tunnel-delivered store
     * @param isDirect true if the sender asked for an ack, false for a flooded copy
     * @param published the store's publish date, in ms since the epoch
     * @param now the current time, in ms since the epoch
     * @return the log message, on one line, with the sender, the publish age and the edge
     * @since 0.9.72+
     */
    static String leaseSetStoreRow(String facade, Hash key, Hash from, boolean isDirect, long published, long now) {
        return storeReceiptRow(facade, "LeaseSet", KademliaNetworkDatabaseFacade.liveShortBase32(key),
                               senderLabel(key, from), isDirect, published, now);
    }

    /**
     * <p>The body of both receipt rows, so the two entry types cannot drift apart.
     * <p>Delivery facts go inline before the arrow, the finding and the measurement after
     * it, and a fact is only written when it is the exception for that entry type — measured
     * over 155,985 receipts in a 217-minute ring:
     * <ul>
     * <li>a RouterInfo is never in a client sub-NetDb, so the NetDb is left off that row;
     *     97.9% of receipts are floods, so the flood is silent and only a publish we owe an
     *     ack for says so;
     * <li>70.9% of RouterInfo receipts come from the router the entry names, the expected
     *     case, so that sender is left off — a LeaseSet store always names its sender,
     *     because a LeaseSet is never delivered by the router its key names;
     * <li>a LeaseSet row always names the NetDb it went into: 94.4% go to one of the 16
     *     client sub-NetDbs here and 5.6% to the main one, so that segment discriminates.
     * </ul>
     *
     * @param facade the NetDb that received the store, named on a LeaseSet row only
     * @param what {@code RouterInfo} or {@code LeaseSet}
     * @param hashLabel the entry's hash, already truncated to the house form
     * @param senderLabel the words naming the deliverer, from {@link #senderLabel}, or
     *                    null to leave the sender off the row
     * @param isDirect true if the sender asked for an ack, false for a flooded copy
     * @param published the store's publish date, in ms since the epoch
     * @param now the current time, in ms since the epoch
     * @return the log message, on one line
     */
    private static String storeReceiptRow(String facade, String what, String hashLabel, String senderLabel,
                                          boolean isDirect, long published, long now) {
        boolean lease = "LeaseSet".equals(what);
        boolean showSender = senderLabel != null && (lease || !SELF_SENDER.equals(senderLabel));
        StringBuilder buf = new StringBuilder(96);
        buf.append("Storing a ").append(what).append(" [").append(hashLabel).append(']');
        if (showSender) {buf.append(" from ").append(senderLabel);}
        if (lease) {buf.append(" to ").append(facade);}
        buf.append(" -> ");
        if (isDirect) {buf.append("Client publish * ");}
        buf.append("Published: ").append(KademliaNetworkDatabaseFacade.leaseDate(published, now));
        return buf.toString();
    }

    /**
     * <p>The name of a NetDb entry type, for a log row that reports an entry this job
     * cannot handle. A bare type number is not a finding - a reader at 3am cannot tell
     * 7 from 9 - so the row carries the word instead. Only the names a store message
     * can actually carry are mapped; anything else is reported as unknown, which is
     * itself the finding.
     *
     * @param type the {@link DatabaseEntry} type code from the store message
     * @return the entry type's name, or {@code "unknown"} for a code outside the
     *         types a store message can carry
     * @since 0.9.72+
     */
    static String typeName(int type) {
        switch (type) {
            case DatabaseEntry.KEY_TYPE_ROUTERINFO:     return "RouterInfo";
            case DatabaseEntry.KEY_TYPE_LEASESET:       return "LeaseSet";
            case DatabaseEntry.KEY_TYPE_LS2:            return "LeaseSet2";
            case DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2:  return "EncryptedLeaseSet2";
            case DatabaseEntry.KEY_TYPE_META_LS2:       return "MetaLeaseSet";
            case DatabaseEntry.KEY_TYPE_SERVICE_RECORD: return "ServiceRecord";
            case DatabaseEntry.KEY_TYPE_SERVICE_LIST:   return "ServiceList";
            default:                                    return "unknown";
        }
    }

    /**
     * <p>The key a store message names, in the bracketed form the console linkifier
     * resolves for that entry type: six characters of base64 for a RouterInfo, eight of
     * base32 for a LeaseSet. An eight-character base32 string is parsed as a lease set, so
     * a RouterInfo key rendered that way links to the wrong object, and an unbracketed or
     * mis-sized hash is dead text in the log viewer.
     *
     * @param key the key from the store message, null if the message carried none
     * @param entry the entry the store carries, null if it was not parsed
     * @return the label to put inside the brackets
     * @since 0.9.72+
     */
    static String storeKeyLabel(Hash key, DatabaseEntry entry) {
        return KademliaNetworkDatabaseFacade.entryTag(key, entry);
    }

    /**
     * <p>The repeat suppressor's identity for a refused store. The condition
     * belongs to the (key, payload) pair rather than to the delivery: every
     * floodfill closest to the key forwards the same broken pairing, so the
     * second and later copies report nothing new - one pair arrived 8,582 times
     * in 14 minutes of a live router on 2026-12-16. The payload's own hash is
     * part of the identity so a key that is handed several different wrong
     * entries still gets one row per entry, not one row that hides the rest.
     *
     * @param key the key from the store message, null if the message carried none
     * @param entry the entry the store carries, null if it was not parsed
     * @return an identity for {@link net.i2p.util.Log#debugThrottled}
     * @since 0.9.72+
     */
    static String invalidStoreRowKey(Hash key, DatabaseEntry entry) {
        StringBuilder buf = new StringBuilder(40);
        buf.append("netdb-store-invalid ");
        buf.append(key != null ? key.toShortBase32() : "none");
        if (entry != null) {
            Hash eh = entry.getHash();
            if (eh != null) {buf.append(' ').append(eh.toShortBase32());}
        }
        return buf.toString();
    }

    /** <p>Throttle identity for the in-flight flood refusals - one condition, all slots. */
    static final String FLOOD_SLOT_REFUSAL_ROW_KEY = "netdb-flood-slots";

    /**
     * <p>The repeat suppressor's identity for an entry refused by the per-key flood
     * allowance. The condition belongs to the entry: its owner re-publishes on a schedule
     * and every publish past the allowance is the same refusal - one entry on a live router
     * was refused 106 times in 159 minutes, one row every 90 seconds, each naming the same
     * entry and nothing else.
     *
     * @param key the key from the store message, null if the message carried none
     * @return an identity for {@link net.i2p.util.Log#warnThrottled}
     * @since 0.9.72+
     */
    static String floodRefusalRowKey(Hash key) {
        return "netdb-flood-throttled " + (key != null ? key.toShortBase32() : "none");
    }

    /**
     * <p>The row for an entry the per-key flood allowance refused.
     * <p>The entry leads and the rule follows the arrow, and the rule names its number:
     * the old row read "Too many recent stores -&gt; Not flooding key [x]", which called the
     * entry a "key", never said what "too many" meant, and put the finding ahead of the
     * object it was about.
     *
     * @param entryLabel the entry in the bracketed log form, without the brackets
     * @param limit how many stores for one entry the allowance carries, from
     *              {@link FloodThrottler#MAX_FLOODS}
     * @return the row, on one line
     * @since 0.9.72+
     */
    static String floodThrottledRow(String entryLabel, int limit) {
        return "Not flooding [" + entryLabel + "] -> More than " + limit +
               " stores for it recently";
    }

    /**
     * <p>The row for an entry refused because every in-flight flood slot was busy.
     * <p>The slot count is the finding: it says the refusal is about this router's own
     * capacity, not about the entry or its sender.
     *
     * @param entryLabel the entry in the bracketed log form, without the brackets
     * @param slots how many floods the router runs at once, from
     *              {@link FloodThrottler#MAX_CONCURRENT_FLOODS}
     * @return the row, on one line
     * @since 0.9.72+
     */
    static String floodSlotRow(String entryLabel, int slots) {
        return "Not flooding [" + entryLabel + "] -> All " + slots + " flood slots busy";
    }

    /**
     * <p>Whether a RouterInfo is the entry its store message's key names, i.e. the
     * key equals the hash of the entry's own identity. The key is picked by the
     * sender and is not covered by the entry's signature, so a mismatch is not
     * evidence against the router the key names — it only shows the message
     * talks about two different routers.
     *
     * @param key the key the store message asks us to store under
     * @param ri the RouterInfo carried by the store message
     * @return true only if both are present and the entry's identity hashes to the key
     * @since 0.9.72+
     */
    static boolean keyMatchesIdentity(Hash key, RouterInfo ri) {
        if (key == null || ri == null || ri.getIdentity() == null) {
            return false;
        }
        Hash id = ri.getIdentity().getHash();
        return id != null && id.equals(key);
    }

    /**
     * <p>Whether a new RouterInfo is admitted past the fill-level drop probability
     * because it declares itself fast. The bandwidth tier and the version that
     * qualify it are written by the entry's own signer, so they are a claim and
     * not evidence, and the exemption is bounded by
     * {@link #FAST_ADMISSION_CEILING}: past the ceiling a minted identity
     * labelled X is subject to the same admission check as every other new
     * entry, which is the only thing keeping the RouterInfo side of the netDb
     * from growing without limit.
     *
     * @param isFast true if the entry's caps name a fast bandwidth tier
     * @param isOld true if the entry's version predates the minimum accepted
     * @param count entries currently held in the data store
     * @return true if the entry skips the drop probability
     * @since 0.9.72+
     */
    static boolean bypassesStoreThrottle(boolean isFast, boolean isOld, int count) {
        return isFast && !isOld && count <= LIMIT_ROUTERS * FAST_ADMISSION_CEILING;
    }

    /**
     * <p>Sends the store reply to the sender.
     *
     * @param storedKey the key that was stored
     */
    private void sendAck(Hash storedKey) {
        DeliveryStatusMessage msg = new DeliveryStatusMessage(getContext());
        msg.setMessageId(_message.getReplyToken());
        // Randomize for a little protection against clock-skew fingerprinting.
        // But the "arrival" isn't used for anything, right?
        // TODO we have no session to garlic wrap this with, needs new message
        msg.setArrival(getContext().clock().now() - getContext().random().nextInt(RESEND_DELAY));
        // may be null
        TunnelId replyTunnel = _message.getReplyTunnel();
        // A store of our own RI, only if we are not FF
        DatabaseStoreMessage msg2;
        if (_facade.floodfillEnabled() ||
            storedKey.equals(getContext().routerHash())) {
            // don't send our RI if the store was our RI (from PeerTestJob)
            msg2 = null;
        } else {
            // we aren't ff, send a go-away message
            msg2 = new DatabaseStoreMessage(getContext());
            RouterInfo me = getContext().router().getRouterInfo();
            msg2.setEntry(me);
            if (_fromHash != null && _from != null && _log.shouldWarn()) {
                _log.warn("Received a DatabaseStoreMessage with a reply token -> We are not a floodfill"
                          + "\n* From: " + _from + " [" + _fromHash.toShortBase64() + ']');
            }
        }
        Hash toPeer = _message.getReplyGateway();
        boolean toUs = getContext().routerHash().equals(toPeer);
        // to reduce connection congestion, send directly if connected already,
        // else through an exploratory tunnel.
        if (toUs && replyTunnel != null) {
            // if we are the gateway, act as if we received it
            TunnelGatewayMessage tgm = new TunnelGatewayMessage(getContext());
            tgm.setMessage(msg);
            tgm.setTunnelId(replyTunnel);
            tgm.setMessageExpiration(msg.getMessageExpiration());
            getContext().tunnelDispatcher().dispatch(tgm);
            if (msg2 != null) {
                TunnelGatewayMessage tgm2 = new TunnelGatewayMessage(getContext());
                tgm2.setMessage(msg2);
                tgm2.setTunnelId(replyTunnel);
                tgm2.setMessageExpiration(msg.getMessageExpiration());
                getContext().tunnelDispatcher().dispatch(tgm2);
            }
            return;
        }
        if (toUs) {
            if (_facade.isClientDb()) {
                _log.error("[" + _facade + "] -> SendMessageDirectJob (toUs) attempted in the client NetDb" +
                           " * MsgID: " + msg.getUniqueId());
                return;
            }
            Job send = new SendMessageDirectJob(getContext(), msg, toPeer, REPLY_TIMEOUT, MESSAGE_PRIORITY, _msgIDBloomXor);
            send.runJob();
            if (msg2 != null) {
                Job send2 = new SendMessageDirectJob(getContext(), msg2, toPeer, REPLY_TIMEOUT, MESSAGE_PRIORITY, _msgIDBloomXor);
                send2.runJob();
            }
            return;
        }

        DatabaseEntry entry = _message.getEntry();
        int type = entry.getType();
        // only send direct for RI replies or non-tunnel
        boolean isEstab = (type == DatabaseEntry.KEY_TYPE_ROUTERINFO || replyTunnel == null) &&
                          getContext().commSystem().isEstablished(toPeer);

        if (isEstab && !_facade.isClientDb()) {
            I2NPMessage out1 = msg;
            I2NPMessage out2 = msg2;
            if (replyTunnel != null) {
                // wrap reply in a TGM
                TunnelGatewayMessage tgm = new TunnelGatewayMessage(getContext());
                tgm.setMessage(msg);
                tgm.setTunnelId(replyTunnel);
                tgm.setMessageExpiration(msg.getMessageExpiration());
                out1 = tgm;
                if (out2 != null) {
                    TunnelGatewayMessage tgm2 = new TunnelGatewayMessage(getContext());
                    tgm2.setMessage(msg2);
                    tgm2.setTunnelId(replyTunnel);
                    tgm2.setMessageExpiration(msg.getMessageExpiration());
                    out2 = tgm2;
                }
            }
            Job send = new SendMessageDirectJob(getContext(), out1, toPeer, REPLY_TIMEOUT, MESSAGE_PRIORITY, _msgIDBloomXor);
            send.runJob();
            if (msg2 != null) {
                Job send2 = new SendMessageDirectJob(getContext(), out2, toPeer, REPLY_TIMEOUT, MESSAGE_PRIORITY, _msgIDBloomXor);
                send2.runJob();
            }
            return;
        }

        // pick tunnel with endpoint closest to toPeer
        TunnelInfo outTunnel = getContext().tunnelManager().selectOutboundExploratoryTunnel(toPeer);
        if (outTunnel == null) {
            if (_log.shouldWarn()) {_log.warn("No Outbound tunnel could be found");}
            return;
        }
        getContext().tunnelDispatcher().dispatchOutbound(msg, outTunnel.getSendTunnelId(0), replyTunnel, toPeer);
        if (msg2 != null) {
            getContext().tunnelDispatcher().dispatchOutbound(msg2, outTunnel.getSendTunnelId(0), replyTunnel, toPeer);
        }
    }

    public String getName() {return "Handle Floodfill DbStoreMessage";}

    @Override
    public void dropped() {
        getContext().messageHistory().messageProcessingError(_message.getUniqueId(),
                                     _message.getClass().getName(), "Dropped due to overload");
    }

}
