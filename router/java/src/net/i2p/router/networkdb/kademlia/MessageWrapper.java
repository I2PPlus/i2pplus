package net.i2p.router.networkdb.kademlia;

import java.util.HashSet;
import java.util.Set;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.crypto.TagSetHandle;
import net.i2p.data.Certificate;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.i2np.DeliveryInstructions;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;
import net.i2p.router.crypto.TransientSessionKeyManager;
import net.i2p.router.crypto.ratchet.MuxedPQSKM;
import net.i2p.router.crypto.ratchet.MuxedSKM;
import net.i2p.router.crypto.ratchet.RatchetSKM;
import net.i2p.router.crypto.ratchet.RatchetSessionTag;
import net.i2p.router.message.GarlicMessageBuilder;
import net.i2p.router.message.PayloadGarlicConfig;
import net.i2p.router.util.RemovableSingletonSet;

/**
 * <p>Method and class for garlic encrypting outbound netdb traffic,
 * and sending keys and tags for others to encrypt inbound netdb traffic,
 * including management of the ElGamal/AES tags.
 */
public class MessageWrapper {

    /** <p>Wraps an I2NP message with metadata. */
    private MessageWrapper() {}

    /** <p>Number of tags to deliver with a garlic wrap. */
    private static final int NETDB_TAGS_TO_DELIVER = 6;
    /** <p>Low threshold for delivered tags. */
    private static final int NETDB_LOW_THRESHOLD = 3;

    /**
     * <p>Garlic wrap a message from a client or this router, destined for a router,
     * to hide the contents from the OBEP.
     * Caller must call acked() or fail() on the returned object.
     * <p>
     * ELGAMAL ONLY. Both from and to must support ElGamal.
     *
     * @param ctx router context, used for the session key manager and the random
     *            message ID
     * @param m the message to garlic wrap
     * @param from must be a local client with a session key manager,
     *             or null to use the router's session key manager.
     *             SessionKeyManager MUST support ElGamal.
     * @param to must be ELGAMAL_2048 EncType
     * @return null on encrypt failure
     */
    static WrappedMessage wrap(RouterContext ctx, I2NPMessage m, Hash from, RouterInfo to) {
        PublicKey sentTo = to.getIdentity().getPublicKey();
        if (sentTo.getType() != EncType.ELGAMAL_2048)
            return null;

        PayloadGarlicConfig payload = new PayloadGarlicConfig(Certificate.NULL_CERT,
                                                              ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE),
                                                              m.getMessageExpiration(),
                                                              DeliveryInstructions.LOCAL, m);
        payload.setRecipient(to);

        SessionKeyManager skm;
        if (from != null)
            skm = ctx.clientManager().getClientSessionKeyManager(from);
        else
            skm = ctx.sessionKeyManager();
        if (skm == null)
            return null;
        SessionKey sentKey = new SessionKey();
        Set<SessionTag> sentTags = new HashSet<>(NETDB_TAGS_TO_DELIVER);
        GarlicMessage msg = GarlicMessageBuilder.buildMessage(ctx, payload, sentKey, sentTags,
                                                              NETDB_TAGS_TO_DELIVER, NETDB_LOW_THRESHOLD, skm);
        if (msg == null)
            return null;
        TagSetHandle tsh = null;
        if (!sentTags.isEmpty())
            tsh = skm.tagsDelivered(sentTo, sentKey, sentTags);
        return new WrappedMessage(msg, skm, sentTo, sentKey, tsh);
    }

    /** <p>Wrapper so that we can keep track of the key and tags  for later notification to the SKM.  */
    static class WrappedMessage {
        /** <p>The wrapped GarlicMessage. */
        private GarlicMessage msg;
        /** <p>The session key manager used for wrapping. */
        private SessionKeyManager skm;
        /** <p>The recipient's public key. */
        private PublicKey sentTo;
        /** <p>The session key used for wrapping. */
        private SessionKey sessionKey;
        /** <p>Handle for the delivered tags. */
        private TagSetHandle tsh;

        /**
         * <p>Wrapped message.
         *
         * @param msg the garlic message that was built, to be sent as-is
         * @param skm the session key manager that owns the session key, notified
         * on ack or failure
         * @param sentTo the recipient's public key, used when reporting tags
         * @param sentKey the session key the tags were delivered under, or null
         * if none were sent
         * @param tsh handle for the delivered tags, or null if none were sent
         */
        WrappedMessage(GarlicMessage msg, SessionKeyManager skm, PublicKey sentTo, SessionKey sentKey, TagSetHandle tsh) {
            this.msg = msg;
            this.skm = skm;
            this.sentTo = sentTo;
            this.sessionKey = sentKey;
            this.tsh = tsh;
        }

        /**
         * <p>The wrapped I2NP message.
         *
         * @return the garlic message to hand to the transport for delivery
         */
        GarlicMessage getMessage() {
            return this.msg;
        }

        /** <p>Delivered tags (if any) were acked. */
        void acked() {
            if (this.tsh != null) {
                this.skm.tagsAcked(this.sentTo, this.sessionKey, this.tsh);
            }
        }

        /** <p>Delivered tags (if any) were not acked. */
        void fail() {
            if (this.tsh != null) {
                this.skm.failTags(this.sentTo, this.sessionKey, this.tsh);
            }
        }
    }

    /**
     * <p>Garlic wrap a message from nobody, destined for a router,
     * to hide the contents from the OBEP.
     * Forces full asymmetric encryption.
     *
     * @param ctx the router context
     * @param m the message to wrap
     * @param to must be ELGAMAL_2048 or ECIES_X25519 EncType
     * @return null on encrypt failure
     */
    public static GarlicMessage wrap(RouterContext ctx, I2NPMessage m, RouterInfo to) {

        PayloadGarlicConfig payload = new PayloadGarlicConfig(Certificate.NULL_CERT,
                                                              ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE),
                                                              m.getMessageExpiration(),
                                                              DeliveryInstructions.LOCAL, m);
        payload.setRecipient(to);

        PublicKey key = to.getIdentity().getPublicKey();
        EncType type = key.getType();
        GarlicMessage msg;
        if (type == EncType.ELGAMAL_2048) {
            SessionKey sentKey = ctx.keyGenerator().generateSessionKey();
            msg = GarlicMessageBuilder.buildMessage(ctx, payload, null, key, sentKey, null);
        } else if (type == EncType.ECIES_X25519) {
            payload.setRecipientPublicKey(key);
            msg = GarlicMessageBuilder.buildECIESMessage(ctx, payload);
        } else {
            // unsupported
            msg = null;
        }
        return msg;
    }

    /** <p>A single key and tag, for receiving a single message.  */
    public static class OneTimeSession {
        /** <p>ElG or ratchet. */
        public final SessionKey key;
        /** <p>Non-null for ElG. */
        public final SessionTag tag;
        /** <p>Non-null for ratchet. */
        public final RatchetSessionTag rtag;

        /**
         * <p>Builds an ElGamal session, leaving the ratchet tag null.
         *
         * @param key the session key
         * @param tag the session tag for ElGamal
         */
        public OneTimeSession(SessionKey key, SessionTag tag) {
            this.key = key; this.tag = tag;
            rtag = null;
        }

        /**
         * <p>Creates a new one-time session with a ratchet tag.
         *
         * @param key the session key
         * @param tag the ratchet session tag
         */
        public OneTimeSession(SessionKey key, RatchetSessionTag tag) {
            this.key = key; rtag = tag;
            this.tag = null;
        }
    }

    /**
     * <p>Create a single key and tag, for receiving a single encrypted message,
     * and register it with our router's session key manager, to expire in the time specified.
     * The recipient can then send us an AES- or ChaCha- encrypted message,
     * avoiding full ElGamal or ECIES.
     *
     * @param ctx the router context
     * @param expiration time from now
     * @return non-null
     */
    public static OneTimeSession generateSession(RouterContext ctx, long expiration) {
        return generateSession(ctx, ctx.sessionKeyManager(), expiration, false);
    }

    /**
     * <p>Create a single key and tag, for receiving a single encrypted message,
     * and register it with the client's session key manager, to expire in the time specified.
     * The recipient can then send us an AES- or ChaCha- encrypted message,
     * avoiding full ElGamal or ECIES.
     *
     * @param ctx the router context
     * @param localDest the local client destination
     * @param expiration time from now
     * @param forceElG if true, force ElGamal even if ratchet is available
     * @return null if we can't find the SKM for the localDest
     */
    public static OneTimeSession generateSession(RouterContext ctx, Hash localDest,
                                                 long expiration, boolean forceElG) {
        SessionKeyManager skm = ctx.clientManager().getClientSessionKeyManager(localDest);
        if (skm == null)
            return null;
        return generateSession(ctx, skm, expiration, forceElG);
    }

    /**
     * <p>Create a single key and tag, for receiving a single encrypted message,
     * and register it with the client's session key manager, to expire in the time specified.
     * The recipient can then send us an AES- or ChaCha- encrypted message,
     * avoiding full ElGamal or ECIES.
     *
     * @param ctx the router context
     * @param skm the session key manager
     * @param expiration time from now
     * @param forceElG if true, force ElGamal even if ratchet is available
     * @return non-null
     */
    public static OneTimeSession generateSession(RouterContext ctx, SessionKeyManager skm,
                                                 long expiration, boolean forceElG) {
        SessionKey key = ctx.keyGenerator().generateSessionKey();
        if (forceElG || (skm instanceof TransientSessionKeyManager)) {
            SessionTag tag = new SessionTag(true);
            Set<SessionTag> tags = new RemovableSingletonSet<>(tag);
            skm.tagsReceived(key, tags, expiration);
            return new OneTimeSession(key, tag);
        }
        // ratchet
        RatchetSKM rskm;
        if (skm instanceof RatchetSKM) {
            rskm = (RatchetSKM) skm;
        } else if (skm instanceof MuxedSKM) {
            rskm = ((MuxedSKM) skm).getECSKM();
        } else if (skm instanceof MuxedPQSKM) {
            rskm = ((MuxedPQSKM) skm).getECSKM();
        } else {
            throw new IllegalStateException("skm not a ratchet " + skm);
        }
        RatchetSessionTag tag = new RatchetSessionTag(ctx.random().nextLong());
        rskm.tagsReceived(key, tag, expiration);
        return new OneTimeSession(key, tag);
    }

    /**
     * <p>Garlic wrap a message from nobody, destined for an unknown router,
     * to hide the contents from the IBGW.
     * Uses a supplied one-time session key tag for AES or AEAD encryption,
     * avoiding ElGamal or X25519.
     * <p>
     * Used by OCMJH for DSM.
     *
     * @param ctx the router context
     * @param m the message to wrap
     * @param session non-null
     * @return null on encrypt failure
     */
    public static GarlicMessage wrap(RouterContext ctx, I2NPMessage m, OneTimeSession session) {
        if (session.tag != null)
            return wrap(ctx, m, session.key, session.tag);
        return wrap(ctx, m, session.key, session.rtag);
    }

    /**
     * <p>Garlic wrap a message from nobody, destined for an unknown router,
     * to hide the contents from the IBGW.
     * Uses a supplied session key and session tag for AES encryption,
     * avoiding ElGamal.
     * <p>
     * Used by above and for DLM replies in HDLMJ.
     *
     * @param ctx the router context
     * @param m the message to wrap
     * @param encryptKey non-null
     * @param encryptTag non-null
     * @return null on encrypt failure
     */
    public static GarlicMessage wrap(RouterContext ctx, I2NPMessage m, SessionKey encryptKey, SessionTag encryptTag) {
        PayloadGarlicConfig payload = new PayloadGarlicConfig(Certificate.NULL_CERT,
                                                              ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE),
                                                              m.getMessageExpiration(),
                                                              DeliveryInstructions.LOCAL, m);
        return GarlicMessageBuilder.buildMessage(ctx, payload, null,
                                                              null, encryptKey, encryptTag);
    }

    /**
     * <p>Garlic wrap a message from nobody, destined for an unknown router,
     * to hide the contents from the IBGW.
     * Uses a supplied session key and session tag for ratchet encryption,
     * avoiding full ECIES.
     * <p>
     * Used by above and for DLM replies in HDLMJ.
     *
     * @param ctx the router context
     * @param m the message to wrap
     * @param encryptKey non-null
     * @param encryptTag non-null
     * @return null on encrypt failure
     */
    public static GarlicMessage wrap(RouterContext ctx, I2NPMessage m, SessionKey encryptKey, RatchetSessionTag encryptTag) {
        PayloadGarlicConfig payload = new PayloadGarlicConfig(Certificate.NULL_CERT,
                                                              ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE),
                                                              m.getMessageExpiration(),
                                                              DeliveryInstructions.LOCAL, m);
        return GarlicMessageBuilder.buildMessage(ctx, payload, encryptKey, encryptTag);
    }
}

