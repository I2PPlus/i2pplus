package net.i2p.router.tunnel;

import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.Payload;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DataMessage;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.DeliveryInstructions;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.OutboundTunnelBuildReplyMessage;
import net.i2p.data.i2np.TunnelBuildReplyMessage;
import net.i2p.data.i2np.VariableTunnelBuildReplyMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.ClientMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.message.GarlicMessageReceiver;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.util.Log;
import net.i2p.util.RandomSource;

/**
 * <p>When a message arrives at the inbound tunnel endpoint, this distributor
 * honors the instructions (safely).
 */
class InboundMessageDistributor implements GarlicMessageReceiver.CloveReceiver {
    /** <p>The router the tunnel terminates on. */
    private final RouterContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The client at the end of the tunnel. */
    private final Hash _client;
    /** <p>Where garlic messages are handed on. */
    private final GarlicMessageReceiver _receiver;
    /** <p>Client name shown in the logs. */
    private final String _clientNickname;
    /** <p>Xor mask for this tunnel's message ids. */
    private final long _msgIDBloomXor;
    /**
     * <p>Create a new inbound message distributor.
     *
     * @param ctx the router context
     * @param client null for router tunnel
     */
    public InboundMessageDistributor(RouterContext ctx, Hash client) {
        _context = ctx;
        _client = client;
        _log = ctx.logManager().getLog(InboundMessageDistributor.class);
        _receiver = new GarlicMessageReceiver(ctx, this, client);
        // all createRateStat in TunnelDispatcher

        if (_client != null) {
            TunnelPoolSettings clienttps = _context.tunnelManager().getInboundSettings(_client);
            String nickname = clienttps != null ? clienttps.getDestinationNickname() : "UNKNOWN";
            if (_log.shouldLog(Log.DEBUG)) {
                _log.debug("Initializing client " + nickname +
                           " [ " + _client.toShortBase32() + "] " +
                           "\n* InboundMessageDistributor with tunnel pool settings: " + clienttps);
            }
            // A torrent client names its pool after the torrent, and this router
            // has seen a 78-character one push a delivery row to 232 columns. The
            // cap is the formatter's, applied here once, so every row this class
            // writes about the tunnel is sized.
            _clientNickname = PeerLogFormatter.nickname(nickname);
            _msgIDBloomXor = clienttps != null ? clienttps.getMsgIdBloomXor()
                                               : RandomSource.getInstance().nextLong(I2NPMessage.MAX_ID_VALUE);
        } else {
            _clientNickname = "NULL/EXPL";
            _msgIDBloomXor = RandomSource.getInstance().nextLong(I2NPMessage.MAX_ID_VALUE);
            if (_log.shouldLog(Log.DEBUG))
                _log.debug("Initializing NULL or Exploratory InboundMessageDistributor");
        }
    }

    /**
     * <p>Distribute the message to the target, with no tunnel ID.
     *
     * @param msg the message unwrapped from the garlic clove
     * @param target the router or client destination hash named by the delivery instructions
     */
    public void distribute(I2NPMessage msg, Hash target) {
        distribute(msg, target, null);
    }

    /**
     * <p>Distribute the message to the target, giving the tunnel ID for remote delivery.
     *
     * @param msg the message unwrapped from the garlic clove
     * @param target the router or client destination hash named by the delivery instructions
     * @param tunnel the tunnel to deliver down, or null for local delivery at this router
     */
    public void distribute(I2NPMessage msg, Hash target, TunnelId tunnel) {
        if (_log.shouldDebug()) {
            _log.debug("Distributing an inbound message -> Tunnel: " +
                       tunnelLabel(_clientNickname, _client) +
                       "\n* Router: [" + target.toShortBase64() + "] * Tunnel ID: " + tunnel +
                       " * Message: " + msg);
        }
        int type = msg.getType();

        // if the message came down a client tunnel:
        if (_client != null) {
            switch (type) {
                case DatabaseSearchReplyMessage.MESSAGE_TYPE:
                    // FVSJ or client lookups could also result in a DSRM.
                    // Since there's some code that replies directly to this to gather new ff RouterInfos,
                    // sanitize it
                    break;

                case DatabaseStoreMessage.MESSAGE_TYPE:
                    DatabaseStoreMessage dsm = (DatabaseStoreMessage) msg;
                    if (dsm.getEntry().getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                        // FVSJ may result in an unsolicited RI store if the peer went non-ff.
                        // We handle this safely, so we don't ask him again.
                        // Todo: if peer was ff and RI is not ff, queue for exploration in netdb (but that isn't part of the facade now)
                        if (_log.shouldWarn()) {
                            _log.warn(dbStoreRow(_clientNickname, dsm.getKey().toShortBase64(),
                                                 msg.getUniqueId()));
                        }
                        // Handle safely by just updating the caps table, after doing basic validation
                        Hash key = dsm.getKey();
                        if (_context.routerHash().equals(key))
                            return;
                        RouterInfo ri = (RouterInfo) dsm.getEntry();
                        if (!key.equals(ri.getIdentity().getHash()))
                            return;
                        if (!ri.isValid())
                            return;
                        RouterInfo oldri = _context.netDb().lookupRouterInfoLocally(key);
                        // only update if RI is newer and non-ff
                        if (oldri != null && oldri.getPublished() < ri.getPublished() &&
                            !FloodfillNetworkDatabaseFacade.isFloodfill(ri)) {
                            if (_log.shouldInfo()) {
                                _log.info("Updating capabilities for [" + key.toShortBase64() + "] from \"" +
                                          oldri.getCapabilities() + "\" to \"" + ri.getCapabilities() + '"');
                            }
                            _context.peerManager().setCapabilities(key, ri.getCapabilities());
                        }
                        return;
                    } else if (dsm.getReplyToken() != 0) {
                        _context.statManager().addRateData("tunnel.dropDangerousClientTunnelMessage", 1, type);
                        if (_log.shouldError()) {
                            _log.errorThrottled("imd-ls-reply-token-client-tunnel",
                                                clientTunnelDropRow("Dropping a LeaseSet DatabaseStore" +
                                                                    " with a reply token",
                                                                    "No reply down a client tunnel",
                                                                    _clientNickname, msg.getUniqueId(),
                                                                    dsm.getKey().toShortBase32()));
                        }
                        return;
                    } else {
                        // allow DSM of our own key (used by FloodfillVerifyStoreJob)
                        // or other keys (used by IterativeSearchJob)
                        // as long as there's no reply token (we will never set a reply token but an attacker might)
                        ((LeaseSet)dsm.getEntry()).setReceivedBy(_client);
                    }
                    break;

                case DeliveryStatusMessage.MESSAGE_TYPE:
                case GarlicMessage.MESSAGE_TYPE:
                case OutboundTunnelBuildReplyMessage.MESSAGE_TYPE:
                case TunnelBuildReplyMessage.MESSAGE_TYPE:
                case VariableTunnelBuildReplyMessage.MESSAGE_TYPE:
                    // these are safe, handled below
                    break;

                default:
                    // drop it, since we should only get the above message types down
                    // client tunnels
                    _context.statManager().addRateData("tunnel.dropDangerousClientTunnelMessage", 1, type);
                    if (_log.shouldError()) {
                        _log.errorThrottled("imd-drop-client-tunnel-message",
                                            forbiddenTypeDropRow(I2NPMessage.typeName(type),
                                                                 _clientNickname,
                                                                 msg.getUniqueId()));
                    }
                    return;

            } // switch
        } else {
            // expl. tunnel
            switch (type) {
                case DatabaseStoreMessage.MESSAGE_TYPE:
                    DatabaseStoreMessage dsm = (DatabaseStoreMessage) msg;
                    if (dsm.getReplyToken() != 0) {
                        _context.statManager().addRateData("tunnel.dropDangerousExplTunnelMessage", 1, type);
                        if (_log.shouldError()) {
                            _log.errorThrottled("imd-dsm-reply-token-exploratory-tunnel",
                                                "Dropping a DatabaseStore with a reply token ->" +
                                                " It came down an exploratory tunnel" +
                                                "\n* Key: [" + dsm.getKey().toShortBase32() + "]" +
                                                " * MsgID: " + msg.getUniqueId());
                        }
                        return;
                    }
                    if (dsm.getEntry().isLeaseSet())
                        ((LeaseSet)dsm.getEntry()).setReceivedBy(_client);
                    break;

                case DatabaseSearchReplyMessage.MESSAGE_TYPE:
                case DeliveryStatusMessage.MESSAGE_TYPE:
                case GarlicMessage.MESSAGE_TYPE:
                case OutboundTunnelBuildReplyMessage.MESSAGE_TYPE:
                case TunnelBuildReplyMessage.MESSAGE_TYPE:
                case VariableTunnelBuildReplyMessage.MESSAGE_TYPE:
                    // these are safe, handled below
                    break;

                default:
                    _context.statManager().addRateData("tunnel.dropDangerousExplTunnelMessage", 1, type);
                    if (_log.shouldError()) {
                        _log.errorThrottled("imd-drop-exploratory-tunnel-message",
                                            "Dropping a message that must not come down an exploratory tunnel -> Type: " + type +
                                            " * MsgID: " + msg.getUniqueId());
                    }
                    return;
            } // switch
        } // client != null

        if ((target == null) || ((tunnel == null) && (_context.routerHash().equals(target)))) {
            // targetting us either implicitly (no target) or explicitly (no tunnel)
            // make sure we don't honor any remote requests directly (garlic instructions, etc)
            if (type == GarlicMessage.MESSAGE_TYPE) {
                    // in case we're looking for replies to a garlic message (cough load tests cough)
                    _context.inNetMessagePool().handleReplies(msg);
                    _receiver.receive((GarlicMessage)msg);
            } else {
                if (_log.shouldLog(Log.INFO)) {
                    _log.info("Distributing inbound message to the inbound net message pool -> Type: " + msg.getType()
                              + " * MsgID: " + msg.getUniqueId());
                }
                _context.inNetMessagePool().add(msg, null, null);
            }
        } else {
            // ok, they want us to send it remotely, but that'd bust our anonymity,
            // so we send it out a tunnel first
            // TODO use the OCMOSJ cache to pick OB tunnel we are already using?
            TunnelInfo out = _context.tunnelManager().selectOutboundTunnel(_client, target);
            if (out == null) {
                if (_log.shouldInfo()) {
                    _log.info(Log.packRow("No outbound tunnel to send a client message out" +
                                          " -> Type: " + I2NPMessage.typeName(msg.getType()),
                                          "Tunnel: " + tunnelLabel(_clientNickname, _client),
                                          "MsgID: " + msg.getUniqueId()));
                }
                return;
            }
            if (_log.shouldLog(Log.DEBUG))
                _log.debug("Distributing an inbound tunnel message -> Type: " + type +
                              " * Out: " + out + " * Router: [" +
                              target.toShortBase64() + "]");
            TunnelId outId = out.getSendTunnelId(0);
            if (outId == null) {
                if (_log.shouldLog(Log.ERROR)) {
                    _log.errorThrottled("imd-no-send-tunnel-id",
                                        "Outbound tunnel has no send tunnel ID -> Cannot distribute the message"
                                        + "\n* Type: " + msg.getType() + " * MsgID: " + msg.getUniqueId()
                                        + " * Tunnel length: " + out.getLength() + " hops");
                }
                return;
            }
            long exp = _context.clock().now() + 20*1000;
            if (msg.getMessageExpiration() < exp)
                msg.setMessageExpiration(exp);
            _context.tunnelDispatcher().dispatchOutbound(msg, outId, tunnel, target);
        }
    }

    /**
     * <p>How deep a garlic message may nest another garlic message before we stop
     * opening them.
     * <p>
     * A clove that decrypts to another garlic message is handed straight back to
     * the receiver, so the peer that built the message chooses how deep the
     * recursion through handleClove, receive and readCloveSet goes. The only
     * bound was the size of what arrived down the tunnel: at roughly 110 bytes of
     * clove overhead, a 16 KB tunnel message carries on the order of 140 levels.
     * Real garlic carries one or two - a session reply wrapped for a destination,
     * a clove set of replies - so ten is generous for anything a peer has a
     * reason to send and small enough that the stack is never the thing that
     * stops it.
     */
    static final int MAX_CLOVE_DEPTH = 10;

    /**
     * <p>Whether a clove holding another garlic message may be opened at all.
     *
     * @param depth how many garlic messages enclose the clove
     * @return true to open it and go one level deeper, false to drop the clove
     * @since 0.9.72+
     */
    static boolean mayOpenNestedGarlic(int depth) {
        return depth < MAX_CLOVE_DEPTH;
    }

    /**
     * <p>Opens a clove that holds another garlic message, one level deeper than the
     * clove it came from. Package-visible so a test can watch the recursion point
     * without having to decrypt a message to reach it.
     *
     * @param nested the garlic message the clove carried
     * @param depth the level that message's own cloves sit at
     */
    void openNestedGarlic(GarlicMessage nested, int depth) {
        _receiver.receive(nested, depth);
    }

    /**
     * <p>A clove nested too deep to open: drop it, count it, and say so once per
     * period for all tunnels together rather than once per clove.
     *
     * @param data the payload we will not open
     */
    void dropDeepGarlicClove(I2NPMessage data) {
        _context.statManager().addRateData("tunnel.dropDeepGarlicClove", 1);
        _log.warnThrottled("imd-garlic-too-deep",
                           "Dropping a deeply nested garlic clove -> Past the depth limit"
                           + " * Limit: " + MAX_CLOVE_DEPTH + " levels"
                           + "\n* MsgID: " + data.getUniqueId());
    }

    /**
     * <p>The line for a LeaseSet that arrived encrypted down a tunnel and is being
     * queued so a pending lookup can match it: the key it holds, and whose
     * tunnel it came down.
     * <p>
     * The line used to run at info once per LeaseSet - 3,335 records in an
     * 18-minute ring - under the label "Sent to", which named neither that the
     * message was queued nor that the tunnel was the client's own. The
     * aggregate for the same path is the required stat
     * {@code tunnel.participatingMessageCount}, so the line goes to debug.
     *
     * @param key the netdb key the store message carries
     * @param nickname what the tunnel is called - a client nickname, or exploratory
     * @param client the client whose tunnel it was, null for an exploratory tunnel
     * @return the line to log
     * @since 0.9.72+
     */
    static String garlicLeaseSetLine(Hash key, String nickname, Hash client) {
        return Log.packRow("LeaseSet DatabaseStore received -> Queued it so a pending lookup can match it",
                           "Key: [" + key.toShortBase32() + ']',
                           "Tunnel: " + tunnelLabel(nickname, client));
    }

    /**
     * <p>The line for a RouterInfo store that arrived down a tunnel and is being
     * queued so a pending lookup can match it.
     *
     * @param key the netdb key the store message carries
     * @param nickname what the tunnel it came down is called
     * @param client the client whose tunnel it was, null for an exploratory tunnel
     * @return the line to log
     * @since 0.9.72+
     */
    static String routerInfoStoreLine(Hash key, String nickname, Hash client) {
        return Log.packRow("RouterInfo DatabaseStore received -> Queued it so a pending lookup can match it",
                           "Key: [" + key.toShortBase32() + ']',
                           "Tunnel: " + tunnelLabel(nickname, client));
    }

    /**
     * <p>The tunnel a clove came down, in words a reader can use: the client's
     * nickname for a client tunnel, "Exploratory" for one of our own. The stored
     * nickname for an exploratory distributor is the internal marker "NULL/EXPL",
     * which reads as a failure.
     * <p>The tunnel's destination hash is left out. For a client tunnel it is one
     * of our own destinations - a permanent identifier of ours, in a log anyone
     * with console access can read - and the nickname already names the tunnel.
     *
     * @param nickname the tunnel's stored nickname
     * @param client the client whose tunnel it was, null for an exploratory tunnel
     * @return the label to log
     * @since 0.9.72+
     */
    static String tunnelLabel(String nickname, Hash client) {
        return client != null ? nickname : "Exploratory";
    }

    /**
     * <p>The row for a message this router drops because it had no business coming
     * down a client tunnel - a RouterInfo store, a LeaseSet store carrying a reply
     * token, or a message type a client tunnel never carries.
     * <p>The tunnel is named, not hashed: its destination hash is one of ours, and
     * the nickname already says which pool the message arrived on. The key is
     * bracketed because it is a hash the console linkifier can resolve.
     *
     * @param finding what is being dropped, up to the arrow
     * @param outcome what makes it wrong, or the message's type, after the arrow
     * @param nickname the tunnel's stored nickname
     * @param msgId the message's unique ID, for correlating with other rows
     * @param key the netdb key the store carries, unbracketed, null when the message
     *            carries none
     * @return the row, packed onto as few lines as the column allows, never null
     * @since 0.9.72+
     */
    static String clientTunnelDropRow(String finding, String outcome, String nickname,
                                      long msgId, String key) {
        String head = finding + " -> " + outcome;
        return key != null ? Log.packRow(head, "Key: [" + key + ']', "Tunnel: " + nickname,
                                         "MsgID: " + msgId)
                           : Log.packRow(head, "Tunnel: " + nickname, "MsgID: " + msgId);
    }

    /**
     * <p>The drop row for a message type that has no business arriving down a client
     * tunnel, reached from two paths - the message as it arrived, and one unwrapped
     * from a garlic clove. Both write the same finding, so it is written once here.
     *
     * @param typeName the message's type in words, as {@code I2NPMessage.typeName}
     *                 renders it
     * @param nickname the tunnel's stored nickname
     * @param msgId the message's unique ID, for correlating with other rows
     * @return the row, packed onto as few lines as the column allows, never null
     * @since 0.9.72+
     */
    static String forbiddenTypeDropRow(String typeName, String nickname, long msgId) {
        return clientTunnelDropRow("Dropping a message that must not come down a client tunnel",
                                   "Type: " + typeName, nickname, msgId, null);
    }

    /**
     * <p>Handle a clove removed from the garlic message.
     *
     * @param instructions where the clove asks for its payload to go
     * @param data the payload the clove carries
     */
    @Override
    public void handleClove(DeliveryInstructions instructions, I2NPMessage data) {
        handleClove(instructions, data, 0);
    }

    /**
     * <p>Handle a clove removed from the garlic message at a given nesting level.
     *
     * @param instructions where the clove asks for its payload to go
     * @param data the payload the clove carries
     * @param depth how many garlic messages enclose this clove, zero for the
     *              message that arrived down the tunnel
     */
    @Override
    public void handleClove(DeliveryInstructions instructions, I2NPMessage data, int depth) {
        int type = data.getType();
        switch (instructions.getDeliveryMode()) {
            case DeliveryInstructions.DELIVERY_MODE_LOCAL:
                if (_log.shouldDebug())
                    _log.debug("Local delivery instructions for clove: " + data.getClass().getSimpleName());
                    switch (type) {
                        case GarlicMessage.MESSAGE_TYPE:
                            if (mayOpenNestedGarlic(depth)) {
                                openNestedGarlic((GarlicMessage) data, depth + 1);
                            } else {
                                dropDeepGarlicClove(data);
                            }
                            break;

                        case DatabaseStoreMessage.MESSAGE_TYPE:

                            // Treat db store explicitly here (not in HandleFloodfillDatabaseStoreMessageJob),
                            // since we don't want to republish (or flood)
                            // unnecessarily. Reply tokens ignored.
                            DatabaseStoreMessage dsm = (DatabaseStoreMessage)data;
                            // Ensure the reply info is cleared, just in case
                            dsm.setReplyToken(0);
                            dsm.setReplyTunnel(null);
                            dsm.setReplyGateway(null);

                            if (dsm.getEntry().isLeaseSet()) {
                                // Case 1:
                                // store of our own LS.
                                // This is almost certainly a response to a FloodfillVerifyStoreJob search.
                                // We must send to the InNetMessagePool so the message can be matched
                                // and the verify marked as successful.

                                // Case 2:
                                // Store of somebody else's LS.
                                // This could be an encrypted response to an IterativeSearchJob search.
                                // We must send to the InNetMessagePool so the message can be matched
                                // and the search marked as successful.
                                // Or, it's a normal LS bundled with data and a MessageStatusMessage.

                                // ... and inject it.
                                ((LeaseSet)dsm.getEntry()).setReceivedBy(_client);
                                if (_log.shouldDebug()) {
                                    _log.debug(garlicLeaseSetLine(dsm.getKey(), _clientNickname, _client));
                                }
                                _context.inNetMessagePool().add(dsm, null, null, _msgIDBloomXor);
                            } else {
                                if (_client != null) {
                                    // drop it, since the data we receive shouldn't include router
                                    // references, as that might get us to talk to them (and therefore
                                    // open an attack vector)
                                    _context.statManager().addRateData("tunnel.dropDangerousClientTunnelMessage", 1,
                                                                       DatabaseStoreMessage.MESSAGE_TYPE);
                                    if (_log.shouldError()) {
                                        _log.errorThrottled("imd-ri-down-client-tunnel",
                                                            clientTunnelDropRow("Dropping a RouterInfo"
                                                                        + " DatabaseStore message",
                                                                        "It came down a client tunnel",
                                                                        _clientNickname, dsm.getUniqueId(),
                                                                        dsm.getKey().toShortBase32()));
                                    }
                                    return;
                                }
                                // Case 3:
                                // Store of an RI (ours or somebody else's)
                                // This is almost certainly a response to an IterativeSearchJob search.
                                // We must send to the InNetMessagePool so the message can be matched
                                // and the search marked as successful.
                                // note that encrypted replies to RI lookups is currently disabled in ISJ, we won't get here.
                                // ... and inject it.
                                if (_log.shouldInfo()) {
                                    _log.info(routerInfoStoreLine(dsm.getKey(), _clientNickname, _client));
                                }
                                _context.inNetMessagePool().add(dsm, null, null, _msgIDBloomXor);
                            }
                            break;

                        case DatabaseSearchReplyMessage.MESSAGE_TYPE:

                            // DSRMs show up here now that replies are encrypted
                            // TODO: Strip in IterativeLookupJob etc. instead, depending on
                            // LS or RI and client or expl., so that we can safely follow references
                            // in a reply to a LS lookup over client tunnels.
                            // ILJ would also have to follow references via client tunnels
                            DatabaseSearchReplyMessage orig = (DatabaseSearchReplyMessage) data;
                            _context.inNetMessagePool().add(orig, null, null, _msgIDBloomXor);
                            break;

                        case DataMessage.MESSAGE_TYPE:

                            // a data message targeting the local router is how we send load tests
                            // (real data messages target destinations)
                            _context.statManager().addRateData("tunnel.handleLoadClove", 1);
                            break;

                        case DeliveryStatusMessage.MESSAGE_TYPE:
                        case OutboundTunnelBuildReplyMessage.MESSAGE_TYPE:
                            _context.inNetMessagePool().add(data, null, null, _msgIDBloomXor);
                            break;

                        default:
                            // drop it, since the data we receive shouldn't include other stuff,
                            // as that might open an attack vector
                            if (_client != null) {
                                _context.statManager().addRateData("tunnel.dropDangerousClientTunnelMessage", 1, data.getType());
                                if (_log.shouldError()) {
                                    _log.errorThrottled("imd-garlic-drop-client-tunnel-message",
                                                        forbiddenTypeDropRow(
                                                                OutboundTunnelEndpoint.typeName(data),
                                                                _clientNickname, data.getUniqueId()));
                                }
                            } else {
                                if (_log.shouldError()) {
                                    _log.errorThrottled("imd-garlic-drop-exploratory-tunnel-message",
                                                        Log.packRow("Dropping a message that must not come down " +
                                                                    "an exploratory tunnel -> Type: " +
                                                                    OutboundTunnelEndpoint.typeName(data),
                                                                    "MsgID: " + data.getUniqueId()));
                                }
                            }
                            break;

                    } // switch (type)
                return;

                case DeliveryInstructions.DELIVERY_MODE_DESTINATION:
                    Hash to = instructions.getDestination();
                    // Can we route UnknownI2NPMessages to a destination too?
                    if (type != DataMessage.MESSAGE_TYPE) {
                        if (_log.shouldError()) {
                            _log.error("Cannot send a " + data.getClass().getSimpleName() + " to a destination");
                        }
                    } else if (_client != null && _client.equals(to)) {
                        if (_log.shouldDebug()) {
                            _log.debug("Data message for this tunnel's own destination" +
                                       " -> Tunnel: " + _clientNickname);
                        }
                        DataMessage dm = (DataMessage)data;
                        Payload payload = new Payload();
                        payload.setEncryptedData(dm.getData());
                        ClientMessage m = new ClientMessage(_client, payload);
                        _context.clientManager().messageReceived(m);
                    } else if (_client != null) {
                        // Shared tunnel?
                        TunnelPoolSettings tgt = _context.tunnelManager().getInboundSettings(to);
                        if (tgt != null && _client.equals(tgt.getAliasOf())) {
                            // same as above, just different log
                            if (_log.shouldDebug()) {
                                _log.debug(Log.packRow("Data message for a shared client tunnel" +
                                                       " -> Target: [" + to.toShortBase32() + ']',
                                                       "Tunnel: " + _clientNickname));
                            }
                            DataMessage dm = (DataMessage)data;
                            Payload payload = new Payload();
                            payload.setEncryptedData(dm.getData());
                            ClientMessage m = new ClientMessage(to, payload);
                            _context.clientManager().messageReceived(m);
                        } else {
                            // The message names a destination this tunnel does not
                            // serve, so there is nobody to hand it to and it is
                            // dropped. Nothing else breaks, so it is reported as a
                            // warning about the sender rather than an error in our
                            // own state. The usual cause is a LeaseSet that
                            // outlived the tunnel it advertised, but the line
                            // cannot prove that, and it cannot name the sender
                            // either - an inbound tunnel does not carry one. The
                            // nickname says which of our pools it arrived on; the
                            // tunnel's own destination hash is one of ours, so it
                            // stays out of a log a browser can read. Throttled,
                            // because one sender flushed 136 of these in 55 seconds.
                            _log.warnThrottled("imd-wrong-target",
                                               Log.packRow("Data message -> Wrong target: [" +
                                                           to.toShortBase32() + ']',
                                                           "Tunnel: " + _clientNickname,
                                                           "MsgID: " + data.getUniqueId()));
                        }
                    } else {
                        // Same drop on an exploratory inbound tunnel: the message
                        // names a destination we do not serve, so there is no
                        // client at the end of the tunnel to hand it to.
                        _log.warnThrottled("imd-exploratory-wrong-target",
                                           "Data message via an exploratory tunnel" +
                                           " -> No client for target: [" +
                                           to.toShortBase32() + ']' +
                                           " * MsgID: " + data.getUniqueId());
                    }
                    return;

                case DeliveryInstructions.DELIVERY_MODE_ROUTER: // fall through
                case DeliveryInstructions.DELIVERY_MODE_TUNNEL:
                // Targeted messages are usually dropped, but it is safe to
                // allow distribute() to evaluate the message.
                if (_log.shouldInfo())
                    _log.info(Log.packRow("Clove targeted [" + instructions.getRouter().toShortBase64() +
                                          "] -> Handling it recursively to prevent leakage",
                                          "Tunnel ID: " + instructions.getTunnelId(),
                                          "Message: " + data.getClass().getSimpleName(),
                                          "Tunnel: " + tunnelLabel(_clientNickname, _client)));
                distribute(data, instructions.getRouter(), instructions.getTunnelId());
                return;

            default:
                if (_log.shouldError())
                    _log.error("Unknown delivery mode " + instructions.getDeliveryMode() + " for inbound tunnel message");
                return;
        }
    }

    /**
     * <p>The row for a RouterInfo store that arrived down a client tunnel - a peer
     * pushing us its RouterInfo when we never asked for one down that tunnel.
     * <p>The tunnel is a keyed segment, not a bare bracketed base32. The old row printed
     * the tunnel's destination hash beside the nickname, which for a client tunnel is our
     * own destination: a permanent identifier of ours in a log a browser can read, and
     * redundant with the nickname that already names the tunnel. 13 of these rows landed
     * in a 21-minute window on a live router, each spending a second line on one MsgID
     * under an 82-character head, and its arrow pointed at a value instead of a finding.
     * <p>Pure formatting - no state, safe for unit tests.
     *
     * @param tunnelNickname the client tunnel's name as the console shows it
     * @param keyHash the stored key as a 6-character base64 router-info hash, unbracketed
     * @param msgId the message's unique ID, for correlating with other rows
     * @return the row, packed onto as few lines as the column allows, never null
     * @since 0.9.72+
     */
    static String dbStoreRow(String tunnelNickname, String keyHash, long msgId) {
        return Log.packRow("RouterInfo DbStoreMessage down a client tunnel",
                           "Tunnel: " + tunnelNickname,
                           "Key: [" + keyHash + ']',
                           "MsgID: " + msgId);
    }
}
