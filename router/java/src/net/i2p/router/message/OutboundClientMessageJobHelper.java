package net.i2p.router.message;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.Set;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.Certificate;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.DeliveryInstructions;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.crypto.ratchet.ReplyCallback;
import net.i2p.router.networkdb.kademlia.MessageWrapper;
import net.i2p.util.Log;

/**
 * <p>Static methods to create a Garlic Message with one or more cloves.
 * <pre>
 *
 * GarlicMessage
 *     Ack Clove (optional)
 *         Tunnel delivery instructions
 *         Garlic Message
 *             Delivery Status Clove
 *                 Local delivery instructions
 *                 Delivery Status Message
 *     LeaseSet Clove (optional)
 *         Local delivery instructions
 *         Database Store Message
 *     Data Clove (required)
 *         Destination delivery instructions
 *         Data Message
 * </pre>
 * <p>
 * The low-level construction is in {@link GarlicMessageBuilder}.
 */
class OutboundClientMessageJobHelper {

    /** <p>Utility class, not intended for instantiation. */
    private OutboundClientMessageJobHelper() {}

    /** <p>Extra ms an ack lives beyond its payload's expiry */
    private static final long ACK_EXTRA_EXPIRATION = 60*1000L;

    /**
     * <p>
     * Build a garlic message that will be delivered to the router on which the target is located.
     * Inside the message are two cloves: one containing the payload with instructions for
     * delivery to the (now local) destination, and the other containing a DeliveryStatusMessage with
     * instructions for delivery to an inbound tunnel of this router.
     * <p>
     * How the DeliveryStatusMessage is wrapped can vary - it can be simply sent to a tunnel (as above),
     * wrapped in a GarlicMessage and source routed a few hops before being tunneled, source routed the
     * entire way back, or not wrapped at all - in which case the payload clove contains a SourceRouteBlock
     * and a request for a reply.
     * <p>
     * For now, its just a tunneled DeliveryStatusMessage
     * <p>
     * Allow the app to specify the data clove directly, which enables OutboundClientMessage to resend the
     * same payload (including expiration and unique id) in different garlics (down different tunnels).
     * This is called from OCMOSJ.
     *
     * @param ctx the router context
     * @param replyToken the reply token
     * @param expiration the message expiration
     * @param recipientPK the recipient public key
     * @param dataClove may be null for ECIES-layer ack
     * @param from the sender hash
     * @param dest the remote destination the message is addressed to
     * @param replyTunnel non-null if requireAck is true or bundledReplyLeaseSet is non-null
     * @param tagsToSendOverride if &gt; 0, use this instead of skm's default
     * @param lowTagsOverride if &gt; 0, use this instead of skm's default
     * @param wrappedKey for ElGamal, non-null with null data, output parameter
     *                   that will be filled with the SessionKey used, may be null for ECIES
     * @param wrappedTags for ElGamal, output parameter that will be filled with the sessionTags used,
     *                    may be null for ECIES
     *
     * @param requireAck if true, bundle replyToken in an ack clove
     * @param bundledReplyLeaseSet may be null; if non-null, put it in a clove
     * @param callback only for ECIES, may be null
     * @return garlic, or null if no tunnels were found (or other errors)
     */
    static GarlicMessage createGarlicMessage(RouterContext ctx, long replyToken, long expiration, PublicKey recipientPK,
                                             PayloadGarlicConfig dataClove, Hash from, Destination dest, TunnelInfo replyTunnel,
                                             int tagsToSendOverride, int lowTagsOverride, SessionKey wrappedKey,
                                             Set<SessionTag> wrappedTags, boolean requireAck, LeaseSet bundledReplyLeaseSet,
                                             ReplyCallback callback) {

        SessionKeyManager skm = ctx.clientManager().getClientSessionKeyManager(from);
        if (skm == null) {return null;}
        boolean isECIES = recipientPK.getType() != EncType.ELGAMAL_2048;
        boolean ackInGarlic = isECIES ? false : requireAck; // force ack off if ECIES // NOSONAR S1125
        GarlicConfig config = createGarlicConfig(ctx, replyToken, expiration, recipientPK, dataClove,
                                                 from, dest, replyTunnel, ackInGarlic, bundledReplyLeaseSet, skm);
        if (config == null) {return null;}
        GarlicMessage msg;
        if (isECIES) {msg = GarlicMessageBuilder.buildECIESMessage(ctx, config, from, dest, skm, callback);}
        else {
            // no use sending tags unless we have a reply token set up already
            int tagsToSend;
            if (replyToken >= 0) {
                if (tagsToSendOverride > 0) {
                    tagsToSend = tagsToSendOverride;
                } else {
                    tagsToSend = skm.getTagsToSend();
                }
            } else {
                tagsToSend = 0;
            }
            int lowThreshold = lowTagsOverride > 0 ? lowTagsOverride : skm.getLowThreshold();
            msg = GarlicMessageBuilder.buildMessage(ctx, config, wrappedKey, wrappedTags,
                                                    tagsToSend, lowThreshold, skm);
        }
        return msg;
    }

    /**
     * <p>Make the top-level config, with a data clove, an optional ack clove, and
     * an optional leaseset clove.
     * <p>
     * The returned GarlicConfig will have the recipientPublicKey set.
     *
     * @param ctx the router context, source of the log and the random clove set IDs
     * @param replyToken the token the receiver echoes back in the ack, negative when no reply is
     *                   expected
     * @param expiration the expiration time in milliseconds, also used for the ack clove 60
     *                   seconds later
     * @param recipientPK the key the whole message is encrypted to, set on the returned config
     * @param dataClove may be null for ECIES-layer ack
     * @param from our own hash, named in the log when the ack clove cannot be built
     * @param dest the remote destination we are sending to, named in the debug log
     * @param replyTunnel non-null if requireAck is true or bundledReplyLeaseSet is non-null
     * @param requireAck if true, bundle replyToken in an ack clove
     * @param bundledReplyLeaseSet may be null; if non-null, put it in a clove
     * @param skm encrypt dsm with this skm non-null
     * @return null on error
     */
    private static GarlicConfig createGarlicConfig(RouterContext ctx, long replyToken, long expiration, PublicKey recipientPK,
                                                   PayloadGarlicConfig dataClove, Hash from, Destination dest,
                                                   TunnelInfo replyTunnel, boolean requireAck,
                                                   LeaseSet bundledReplyLeaseSet, SessionKeyManager skm) {
        Log log = ctx.logManager().getLog(OutboundClientMessageJobHelper.class);
        if (replyToken >= 0 && log.shouldDebug()) {log.debug("Reply token: " + replyToken);}
        // need random CloveSet ID as it's checked in receiver MessageValidator pre-0.9.44
        // See GarlicMessageReceiver
        GarlicConfig config = new GarlicConfig(Certificate.NULL_CERT,
                                               ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE),
                                               expiration, DeliveryInstructions.LOCAL);

        // for now, skip this for ratchet if there's no LS to bundle
        if (requireAck && (bundledReplyLeaseSet != null || recipientPK.getType() == EncType.ELGAMAL_2048)) {
            // extend the expiration of the return message
            PayloadGarlicConfig ackClove = buildAckClove(ctx, from, replyTunnel, replyToken,
                                                         expiration + ACK_EXTRA_EXPIRATION, skm);
            if (ackClove == null) {return null;} // no tunnels... TODO carry on anyway?
            config.addClove(ackClove);
        }

        if (bundledReplyLeaseSet != null) {
            PayloadGarlicConfig leaseSetClove = buildLeaseSetClove(ctx, expiration, bundledReplyLeaseSet);
            config.addClove(leaseSetClove);
        }

        // As of 0.9.2, since the receiver processes them in-order,
        // put data clove last to speed up the ack,
        // and get the leaseset stored before handling the data
        if (dataClove != null) {config.addClove(dataClove);}

        config.setRecipientPublicKey(recipientPK);

        if (log.shouldDebug()) {
            log.debug(garlicConfigLine(recipientPK, dest.calculateHash(), config.getCloveCount()));
        }
        return config;
    }

    /**
     * <p>The line naming the garlic config that was just built: the encryption
     * type the message is sealed to, the destination it is addressed to, and
     * how many cloves it holds.
     * <p>
     * The key itself is not printed. It used to be, at info, once per message -
     * 17,950 records in an 18-minute ring, and the recipient is already named
     * by the destination hash beside it. The path is counted by the required
     * stat {@code client.dispatchTime}, so nothing is lost by taking the line
     * to debug.
     *
     * @param recipientPK the key the whole message is encrypted to
     * @param destHash the hash of the remote destination we are sending to
     * @param cloves nested cloves the config holds, 0 for a single-clove config
     * @return the line to log
     * @since 0.9.72+
     */
    static String garlicConfigLine(PublicKey recipientPK, Hash destHash, int cloves) {
        Object type = recipientPK.getType();
        return "Building garlic config -> Encrypting to " +
               (type != null ? type : "unknown key type " + recipientPK.getUnknownTypeCode()) +
               " * Destination: " + (destHash != null ? "[" + destHash.toShortBase32() + "]" : "unknown") +
               " * Cloves: " + cloves;
    }

    /**
     * <p>Build a clove that sends a DeliveryStatusMessage to us.
     * As of 0.9.12, the DSM is wrapped in a GarlicMessage.
     *
     * @param ctx the router context, source of the log, our keys and the random clove set IDs
     * @param from our own hash, whose keys are looked up and named when no inbound tunnel is
     *             available
     * @param replyToTunnel the inbound tunnel the ack travels back on, null means no ack is
     *                      possible
     * @param replyToken the token the DSM carries so the receiver can match it to the data message
     * @param expiration the clove's expiration time in milliseconds
     * @param skm encrypt dsm with this skm non-null
     * @return null on error
     */
    private static PayloadGarlicConfig buildAckClove(RouterContext ctx, Hash from, TunnelInfo replyToTunnel,
                                                     long replyToken, long expiration,
                                                     SessionKeyManager skm) {
        Log log = ctx.logManager().getLog(OutboundClientMessageJobHelper.class);

        if (replyToTunnel == null) {
            if (log.shouldWarn()) {
                log.warn("Unable to send client message from [" + from.toShortBase64()
                         + "] -> No Inbound tunnels available");
            }
            return null;
        }

        TunnelId replyToTunnelId = replyToTunnel.getReceiveTunnelId(0); // tunnel id on that gateway
        Hash replyToTunnelRouter = replyToTunnel.getPeer(0); // inbound tunnel gateway
        if (log.shouldDebug()) {
            log.debug("ACK for the data message will come back along -> TunnelID: " +
                      replyToTunnelId + " * Gateway: [" +
                      replyToTunnelRouter.toShortBase64() + ']');
        }
        DeliveryInstructions ackInstructions = new DeliveryInstructions();
        ackInstructions.setDeliveryMode(DeliveryInstructions.DELIVERY_MODE_TUNNEL);
        ackInstructions.setRouter(replyToTunnelRouter);
        ackInstructions.setTunnelId(replyToTunnelId);

        /**
         * <p>Defaults:
         * ackInstructions.setDelayRequested(false);
         * ackInstructions.setDelaySeconds(0);
         * ackInstructions.setEncrypted(false);
         */

        DeliveryStatusMessage dsm = buildDSM(ctx, replyToken);
        // wrap the DSM if we can
        LeaseSetKeys lsk = ctx.keyManager().getKeys(from);
        I2NPMessage msg;
        if (lsk == null || lsk.isSupported(EncType.ELGAMAL_2048)) {
            msg = wrapDSM(ctx, skm, dsm, expiration);
            if (msg == null) {
                if (log.shouldWarn())
                    log.warn("Failed to wrap ACK clove");
                return null;
            }
        } else {
            msg = dsm;
        }
        // need random CloveSet ID as it's checked in receiver GMR.isValid() MessageValidator pre-0.9.44
        // See GarlicMessageReceiver
        return new PayloadGarlicConfig(Certificate.NULL_CERT,
                                                               ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE),
                                                               expiration, ackInstructions, msg);
    }

    /**
     * <p>Make a basic DSM.
     *
     * @param ctx the context the message is created for
     * @param replyToken the message id the receiver matches the ack against
     * @return a DSM stamped with the current time and the given reply token
     * @since 0.9.12
     */
    private static DeliveryStatusMessage buildDSM(RouterContext ctx, long replyToken) {
        DeliveryStatusMessage msg = new DeliveryStatusMessage(ctx);
        msg.setArrival(ctx.clock().now());
        msg.setMessageId(replyToken);
        return msg;
    }

    /**
     * <p>Wrap a DSM in a GarlicMessage, add the fake session to the SKM.
     * Since 0.9.12 it is encrypted, to hide it from the target and the return
     * path OBEP and IBGW.
     *
     * @param ctx the router context, source of the random session key and tags
     * @param skm encrypt dsm with this skm non-null
     * @param dsm the delivery status message to wrap
     * @param expiration the message's expiration time in milliseconds, from which the fake
     *                   session's lifetime is taken
     * @return null on error
     * @since 0.9.12
     */
    private static GarlicMessage wrapDSM(RouterContext ctx, SessionKeyManager skm,
                                         DeliveryStatusMessage dsm, long expiration) {
        // garlic route that DeliveryStatusMessage to ourselves so the endpoints and gateways
        // can't tell its a test.  to simplify this, we encrypt it with a random key and tag,
        // remembering that key+tag so that we can decrypt it later.  this means we can do the
        // garlic encryption without any ElGamal (yay)
        long fromNow = expiration - ctx.clock().now();
        MessageWrapper.OneTimeSession sess = MessageWrapper.generateSession(ctx, skm, fromNow, true);
        return MessageWrapper.wrap(ctx, dsm, sess);
    }

    /**
     * <p>Build a clove that stores the leaseSet locally.
     *
     * @param ctx the router context, source of the random clove set ID
     * @param expiration the clove's expiration time in milliseconds
     * @param replyLeaseSet the lease set the target is asked to store for us
     * @return a clove with local delivery instructions, carrying the database store message
     */
    private static PayloadGarlicConfig buildLeaseSetClove(RouterContext ctx, long expiration, LeaseSet replyLeaseSet) {
        DatabaseStoreMessage msg = new DatabaseStoreMessage(ctx);
        msg.setEntry(replyLeaseSet);
        msg.setMessageExpiration(expiration);
        // need random CloveSet ID as it's checked in receiver GMR.isValid() MessageValidator pre-0.9.44
        // See GarlicMessageReceiver
        return new PayloadGarlicConfig(Certificate.NULL_CERT,
                                                            ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE),
                                                            expiration, DeliveryInstructions.LOCAL, msg);
    }
}
