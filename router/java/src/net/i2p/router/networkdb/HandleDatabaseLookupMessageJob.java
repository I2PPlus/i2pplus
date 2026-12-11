package net.i2p.router.networkdb;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.crypto.ratchet.RatchetSessionTag;
import net.i2p.router.message.SendMessageDirectJob;
import net.i2p.router.networkdb.kademlia.MessageWrapper;
import net.i2p.util.Log;

/**
 * <p>Handle a lookup for a key received from a remote peer.  Needs to be implemented
 * to send back replies, etc
 * Unused directly - see kademlia/ for extension.
 */
public class HandleDatabaseLookupMessageJob extends JobImpl {
    /** <p>The log for the lookup job. */
    private final Log _log;
    /** <p>The lookup message being handled. */
    private final DatabaseLookupMessage _message;
    /** <p>True once the reply key was used. */
    private boolean _replyKeyConsumed;
    /** <p>Our own router hash. */
    private final Hash _us;
    /** <p>The bloom filter xor of the message id. */
    private final long _msgIDBloomXor;

    /** <p>Most routers returned in a reply. */
    private static final int MAX_ROUTERS_RETURNED = 3;
    /** <p>Time allowed for sending a reply. */
    private static final int REPLY_TIMEOUT = 60*1000;
    /** <p>The priority of the reply messages. */
    private static final int MESSAGE_PRIORITY = OutNetMessage.PRIORITY_NETDB_REPLY;

    /**
     * <p>Replies we encrypted with the requester's reply tag before sending them
     * back through the reply tunnel. The rate of this is the only place the
     * encrypted-reply path stays visible once its per-reply record moved to
     * debug, since the floodfill handler's own reply line does not say whether
     * the reply was wrapped.
     */
    public static final String STAT_REPLIES_ENCRYPTED = "netDb.lookupRepliesEncrypted";

    /**
     * <p>If a routerInfo structure isn't this recent, don't send it out.
     * Equal to KNDF.ROUTER_INFO_EXPIRATION_FLOODFILL.
     */
    public static final long EXPIRE_DELAY = 60*60*1000L;

    /**
     * <p>Creates a new HandleDatabaseLookupMessageJob.
     *
     * @param ctx the router context
     * @param receivedMessage the received message
     * @param _from the router identity of the sender
     * @param _fromHash the hash of the sender
     * @param msgIDBloomXor the message ID bloom XOR value
     */
    public HandleDatabaseLookupMessageJob(RouterContext ctx, DatabaseLookupMessage receivedMessage, RouterIdentity _from, Hash _fromHash, long msgIDBloomXor) {
        super(ctx);
        _log = ctx.logManager().getLog(HandleDatabaseLookupMessageJob.class);
        _message = receivedMessage;
        _us = ctx.routerHash();
        _msgIDBloomXor = msgIDBloomXor;
    }

    public void runJob() {

        Hash fromKey = _message.getFrom();
        TunnelId toTunnel = _message.getReplyTunnel();
        Hash searchKey = _message.getSearchKey();
        if (toTunnel == null && fromKey.equals(_us)) {
            if (_log.shouldWarn()) {
                // exploratory, no reply key/tag. i2pd bug?
                _log.warn("Dropping NetDb Lookup for [" + searchKey.toShortBase64() + "] with replies to us");
            }
            return;
        }

        // If we are hidden we should not get queries, log and return
        if (getContext().router().isHidden() && !searchKey.equals(_us)) {
            if (_log.shouldWarn()) {
                _log.warn("Ignoring unexpected NetDb Lookup for our key from [" +  fromKey.toShortBase64() + "] " +
                          "while in hidden mode");
            }
            return;
        }

        if (searchKey.equals(Hash.FAKE_HASH)) { // i2pd bug?
            if (_log.shouldWarn()) {_log.warn("Dropping NetDb Lookup for fake hash key");}
            getContext().statManager().addRateData("netDb.DLMAllZeros", 1);
            return;
        }

        if (_log.shouldDebug()) {
            if (toTunnel != null) {
                _log.debug("NetDb Lookup received with replies going to [" + fromKey.toShortBase64() +
                           "] -> [Tunnel " + toTunnel + "]");
            } else {
                _log.debug("Handling database lookup message for [" + searchKey.toShortBase64() + "] with replies to [" +
                           fromKey.toShortBase64() + "]");
            }
        }

        DatabaseLookupMessage.Type lookupType = _message.getSearchType();
        // only lookup once, then cast to correct type
        DatabaseEntry dbe = getContext().netDb().lookupLocally(searchKey);
        int type = dbe != null ? dbe.getType() : -1;
        if (DatabaseEntry.isLeaseSet(type) && (lookupType == DatabaseLookupMessage.Type.ANY ||
                                               lookupType == DatabaseLookupMessage.Type.LS)) {
            LeaseSet ls = (LeaseSet) dbe;
            /**
             * <p>Answer any request for a LeaseSet if it has been published to us.
             * getReceivedAsPublished:
             * - false for received over a client tunnel(if associated with a client, goes to client subDB)
             * - true for received in a DatabaseStoreMessage unsolicited(goes to main Db).
             */
            if (ls != null && ls.getReceivedAsPublished()) {
                /**
                 * <p>Answer anything that was stored to us directly.
                 * (i.e. "received as published" - not the result of a query).
                 * LeaseSets received over a client tunnel will be routed into subDbs.
                 * subDbs are responsible for publishing their "own" client LeaseSets.
                 * The "main" netDb can safely store it's own copies of a LeaseSet
                 * belonging to a Local client, when it is published back to it. Therefore,
                 * they do not require special handling and are handled here.
                 */
                if (_log.shouldInfo()) {
                    _log.info("We have the published LeaseSet [" + searchKey.toShortBase64() + "] -> Answering query");
                }
                getContext().statManager().addRateData("netDb.lookupsMatchedReceivedPublished", 1);
                sendData(searchKey, ls, fromKey, toTunnel);
            }
        } else if (type == DatabaseEntry.KEY_TYPE_ROUTERINFO && lookupType != DatabaseLookupMessage.Type.LS) {
            RouterInfo info = (RouterInfo) dbe;
            if (info == null) return;
            String cap = info.getCapabilities();
            String bw = info.getBandwidthTier();
            boolean isReachable = cap != null && cap.indexOf(Router.CAPABILITY_REACHABLE) >= 0;
            boolean isFast = cap != null && isReachable && (bw.equals("O") || bw.equals("P") || bw.equals("X"));
            if (searchKey.equals(_us)) {
                sendData(searchKey, info, fromKey, toTunnel);
            } else if (info.isCurrent(EXPIRE_DELAY) && isFast) {
                if (info.isHidden()) {
                    if (_log.shouldWarn()) {
                        _log.warn("Ignoring NetDb Lookup for a hidden peer from [" +fromKey.toShortBase64() + "]");
                    }
                    Set<Hash> us = Collections.singleton(_us);
                    sendClosest(searchKey, us, fromKey, toTunnel);
                } else {
                    // send that routerInfo to the _message.getFromHash peer
                    if (_log.shouldDebug()) {
                        _log.debug("We have key [" + searchKey.toShortBase64() +
                                   "] locally as a RouterInfo -> Sending to [" + fromKey.toShortBase64() + "]");
                    }
                    sendData(searchKey, info, fromKey, toTunnel);
                }
            } else if (info.isCurrent(10*60*1000L)) {
                if (info.isHidden()) {
                    if (_log.shouldWarn()) {
                        _log.warn("Ignoring NetDb Lookup for a hidden peer from [" + fromKey.toShortBase64() + "]");
                    }
                    Set<Hash> us = Collections.singleton(_us);
                    sendClosest(searchKey, us, fromKey, toTunnel);
                } else {
                    // send that routerInfo to the _message.getFromHash peer
                    if (_log.shouldDebug()) {
                        _log.debug("We have key [" + searchKey.toShortBase64() +
                                   "] locally as a RouterInfo -> Sending to [" + fromKey.toShortBase64() + "]");
                    }
                    sendData(searchKey, info, fromKey, toTunnel);
                }
            } else {
                // expired locally - return closest peer hashes
                Set<Hash> routerHashSet = getNearestRouters(lookupType);

                if (_log.shouldDebug()) {
                    _log.debug("Expired [" + searchKey.toShortBase64() + "] locally -> Sending back " +
                               routerHashSet.size() + " peers to [" + fromKey.toShortBase64() + "]");
                }
                sendClosest(searchKey, routerHashSet, fromKey, toTunnel);
            }
        } else {
            // not found locally - return closest peer hashes
            Set<Hash> routerHashSet = getNearestRouters(lookupType);
            if (_log.shouldDebug()) {
                _log.debug("We don't have key [" + searchKey.toShortBase64() + "] locally -> Sending back " +
                           routerHashSet.size() + " peers to [" + fromKey.toShortBase64() + "]");
            }
            sendClosest(searchKey, routerHashSet, fromKey, toTunnel);
        }
    }

    /**
     * <p>Closest to the message's search key,
     * honoring the message's dontInclude set.
     * Will not include us.
     * Side effect - adds us to the message's dontInclude set.
     *
     * @param lookupType the message's lookup type, EXPL also excludes the fake hash
     * @return the nearest routers
     */
    private Set<Hash> getNearestRouters(DatabaseLookupMessage.Type lookupType) {
        // convert the new EXPL type flag to the old-style FAKE_HASH
        // to pass to findNearestRouters()
        Set<Hash> dontInclude = _message.getDontIncludePeers();
        if (dontInclude == null && lookupType == DatabaseLookupMessage.Type.EXPL) {
            dontInclude = new HashSet<>(2);
            dontInclude.add(_us);
            dontInclude.add(Hash.FAKE_HASH);
        } else if (dontInclude == null) {dontInclude = Collections.singleton(_us);}
        else if (lookupType == DatabaseLookupMessage.Type.EXPL) {
            dontInclude.add(_us);
            dontInclude.add(Hash.FAKE_HASH);
        } else {dontInclude.add(_us);}

        return getContext().netDb().findNearestRouters(_message.getSearchKey(),
                                                       MAX_ROUTERS_RETURNED,
                                                       dontInclude);
    }

    /**
     * <p>Sends the data that was found.
     *
     * @param key the key that was searched
     * @param data the entry that was found
     * @param toPeer the peer to reply to
     * @param replyTunnel the tunnel for the reply
     */
    private void sendData(Hash key, DatabaseEntry data, Hash toPeer, TunnelId replyTunnel) {
        if (!key.equals(data.getHash())) {
            if (_log.shouldWarn()) {
                _log.warn("Cannot send to [" + toPeer.toShortBase64() +
                           "] -> BAD key (Hash mismatch detected in HandleDatabaseLookupMessageJob)");
            }
            return;
        }
        if (_log.shouldDebug()) {
            _log.debug("Sending data matching key [" + key.toShortBase32() + "] to [" +
                       toPeer.toShortBase64() + "] via [TunnelId " + replyTunnel + "]");
        }
        DatabaseStoreMessage msg = new DatabaseStoreMessage(getContext());
        if (data.isLeaseSet()) {getContext().statManager().addRateData("netDb.lookupsMatchedLeaseSet", 1);}
        msg.setEntry(data);
        getContext().statManager().addRateData("netDb.lookupsMatched", 1);
        getContext().statManager().addRateData("netDb.lookupsHandled", 1);
        sendMessage(msg, toPeer, replyTunnel);
    }

    /**
     * <p>Send the closest routers to the requesting peer.
     *
     * @param key the search key
     * @param routerHashes the set of router hashes to send
     * @param toPeer the destination peer
     * @param replyTunnel the reply tunnel
     */
    protected void sendClosest(Hash key, Set<Hash> routerHashes, Hash toPeer, TunnelId replyTunnel) {
        if (_log.shouldDebug()) {
            _log.debug("Sending " + routerHashes.size() + " of our closest routers to [" +
                       key.toShortBase64() + "] -> [Tunnel " + replyTunnel + "]");
        }
        DatabaseSearchReplyMessage msg = new DatabaseSearchReplyMessage(getContext());
        msg.setFromHash(_us);
        msg.setSearchKey(key);
        int i = 0;
        for (Hash h : routerHashes) {
            msg.addReply(h);
            if (++i >= MAX_ROUTERS_RETURNED) {break;}
        }
        getContext().statManager().addRateData("netDb.lookupsHandled", 1);
        sendMessage(msg, toPeer, replyTunnel); // should this go via garlic messages instead?
    }

    /**
     * <p>Send an I2NP message to the specified peer.
     *
     * @param message the I2NP message being sent as the reply
     * @param toPeer the destination peer
     * @param replyTunnel the reply tunnel, or null for direct delivery
     */
    protected void sendMessage(I2NPMessage message, Hash toPeer, TunnelId replyTunnel) {
        if (replyTunnel != null) {
            sendThroughTunnel(message, toPeer, replyTunnel);
        } else {
            if (_log.shouldDebug()) {
                _log.debug("Sending reply directly to [" + toPeer.toShortBase64() + "]");
            }
            Job send = new SendMessageDirectJob(getContext(), message, toPeer, REPLY_TIMEOUT, MESSAGE_PRIORITY, _msgIDBloomXor);
            send.runJob();
        }
    }

    /**
     * <p>Sends the message through the reply tunnel.
     *
     * @param message the message to send
     * @param toPeer the peer to send to
     * @param replyTunnel the tunnel for the reply
     */
    private void sendThroughTunnel(I2NPMessage message, Hash toPeer, TunnelId replyTunnel) {
        if (_us.equals(toPeer)) {
            // if we are the gateway, act as if we received it
            TunnelGatewayMessage m = new TunnelGatewayMessage(getContext());
            m.setMessage(message);
            m.setTunnelId(replyTunnel);
            m.setMessageExpiration(message.getMessageExpiration());
            getContext().tunnelDispatcher().dispatch(m);
        } else {
            // if we aren't the gateway, forward it on
            if (!_replyKeyConsumed) {
                // if we send a followup DSM w/ our RI, don't reuse key
                SessionKey replyKey = _message.getReplyKey();
                if (replyKey != null) {
                    // encrypt the reply
                    SessionTag tag = _message.getReplyTag();
                    if (tag != null) {
                        // Never log the reply session key - it is key material, and
                        // anyone reading the log could decrypt the reply.
                        if (_log.shouldDebug()) {
                            _log.debug(encryptedReplyLine("AES", "Session", toPeer,
                                                          message.getUniqueId(), tag.fingerprint()));
                        }
                        getContext().statManager().addRateData(STAT_REPLIES_ENCRYPTED, 1);
                        message = MessageWrapper.wrap(getContext(), message, replyKey, tag);
                    } else {
                        RatchetSessionTag rtag = _message.getRatchetReplyTag();
                        // Never log the reply session key - it is key material.
                        if (_log.shouldDebug()) {
                            _log.debug(encryptedReplyLine("AEAD", "Ratchet", toPeer,
                                                          message.getUniqueId(), rtag.fingerprint()));
                        }
                        getContext().statManager().addRateData(STAT_REPLIES_ENCRYPTED, 1);
                        message = MessageWrapper.wrap(getContext(), message, replyKey, rtag);
                    }
                    if (message == null) {
                        if (_log.shouldWarn()) {_log.warn("DbLookupMessage reply -> Encryption error");}
                        return;
                    }
                    _replyKeyConsumed = true;
                }
            }
            TunnelGatewayMessage m = new TunnelGatewayMessage(getContext());
            m.setMessage(message);
            m.setMessageExpiration(message.getMessageExpiration());
            m.setTunnelId(replyTunnel);
            SendMessageDirectJob j = new SendMessageDirectJob(getContext(), m, toPeer, 10*1000, MESSAGE_PRIORITY, _msgIDBloomXor);
            j.runJob();
        }
    }

    /**
     * <p>The record for a reply we encrypted with the requester's reply tag on its
     * way back through the reply tunnel. Both reply paths build the same line,
     * differing only in the cipher and the kind of tag, so the shape lives here
     * once. The peer hash keeps its brackets because it is the one value the
     * console log viewer resolves; the tag is named by eight characters of its
     * Base 64 because the full tag is longer than the line budget and the reply
     * key itself is never logged at all.
     *
     * @param replyKind the cipher used, AES for a session tag or AEAD for a ratchet tag
     * @param tagKind what kind of tag carried the key, Session or Ratchet
     * @param toPeer the peer the reply goes to
     * @param msgId the id of the message being wrapped
     * @param tagFingerprint eight characters of the reply tag's Base 64
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String encryptedReplyLine(String replyKind, String tagKind, Hash toPeer, long msgId,
                                     String tagFingerprint) {
        return "Sending " + replyKind + " reply -> To [" + toPeer.toShortBase64() + ']' +
               "\n* MsgID: " + msgId + " * " + tagKind + " Tag: " + tagFingerprint;
    }

    @Override
    public String getName() {return "Handle Database Lookup Message";}

    @Override
    public void dropped() {
        getContext().messageHistory().messageProcessingError(_message.getUniqueId(), _message.getClass().getName(), "Dropped due to overload");
    }

}
