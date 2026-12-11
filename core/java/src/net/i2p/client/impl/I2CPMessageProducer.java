package net.i2p.client.impl;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSessionException;
import net.i2p.client.SendMessageOptions;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.LeaseSet;
import net.i2p.data.Payload;
import net.i2p.data.PrivateKey;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.i2cp.AbuseReason;
import net.i2p.data.i2cp.AbuseSeverity;
import net.i2p.data.i2cp.CreateLeaseSet2Message;
import net.i2p.data.i2cp.CreateLeaseSetMessage;
import net.i2p.data.i2cp.CreateSessionMessage;
import net.i2p.data.i2cp.DestroySessionMessage;
import net.i2p.data.i2cp.MessageId;
import net.i2p.data.i2cp.ReconfigureSessionMessage;
import net.i2p.data.i2cp.ReportAbuseMessage;
import net.i2p.data.i2cp.SendMessageExpiresMessage;
import net.i2p.data.i2cp.SendMessageMessage;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.data.i2cp.SessionId;
import net.i2p.stat.RateConstants;
import net.i2p.util.Log;

/**
 * <p>Produce the various messages the session needs to send to the router.
 *
 */
class I2CPMessageProducer {
    /** <p>The log for the producer. */
    private final Log _log;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The send rate limit, zero for none. */
    private volatile int _maxBytesPerSecond;
    /**
     * <p>Bytes used in the current send period, counted against
     * {@link #_maxBytesPerSecond}.
     * <p>Not volatile and needs no atomic update: every read and write is inside
     * {@link #_lock}, taken for the whole throttle decision in
     * {@code updateBps()}, so the compound updates there cannot lose bytes and the
     * lock supplies the visibility.
     */
    private int _sendPeriodBytes;
    /**
     * <p>When the current send period began, in milliseconds.
     * <p>Guarded by {@link #_lock} with {@link #_sendPeriodBytes} - the two move
     * together, so they are read and written under the same lock.
     */
    private long _sendPeriodBeginTime;
    /** <p>The lock guarding the send state. */
    private final ReentrantLock _lock;
    /** <p>Signalled when the send period refills. */
    private final java.util.concurrent.locks.Condition _throttleCondition;
    /** <p>Config key of the send rate limit. */
    private static final String PROP_MAX_BW = "i2cp.outboundBytesPerSecond";

    /** <p>See ConnectionOptions in streaming  - MTU + streaming overhead + gzip overhead. */
    private static final int TYP_SIZE = 1730 + 28 + 23;

    /** <p>Smallest send rate limit allowed. */
    private static final int MIN_RATE = 2 * TYP_SIZE;

    /**
     * <p>The I2CP options set by the client side, not the ones listed
     * for both the client and the server side.
     * See also: <a href="http://i2p-projekt.i2p/en/docs/protocol/i2cp">the I2CP protocol</a>
     */
    private static final String[] CLIENT_SIDE_OPTIONS = new String[] {
        "i2cp.closeIdleTime",
        "i2cp.closeOnIdle",
        "i2cp.encryptLeaseSet",
        I2PClient.PROP_GZIP,
        "i2cp.leaseSetKey",
        "i2cp.leaseSetPrivateKey",
        "i2cp.leaseSetSigningPrivateKey",
        "i2cp.reduceIdleTime",
        "i2cp.reduceOnIdle",
        I2PClient.PROP_ENABLE_SSL,
        I2PClient.PROP_TCP_HOST,
        I2PClient.PROP_TCP_PORT,
        // long and shouldn't be passed through
        "i2p.reseedURL"
    };

    /**
     * <p>Create a message producer for the given context.
     *
     * @param context the router context
     */
    public I2CPMessageProducer(I2PAppContext context) {
        _context = context;
        _log = context.logManager().getLog(I2CPMessageProducer.class);
        _lock = new ReentrantLock(true);
        _throttleCondition = _lock.newCondition();
        context.statManager()
                .createRateStat(
                        "client.sendThrottled",
                        "Time we waited for bandwidth (throttled)",
                        "ClientMessages",
                        new long[] {RateConstants.ONE_MINUTE});
        context.statManager()
                .createRateStat(
                        "client.sendDropped",
                        "Length of message dropped while waiting for bandwidth",
                        "ClientMessages",
                        new long[] {RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR});
    }

    /**
     * <p>Update bandwidth limits from session options.
     *
     * @param session the session whose PROP_MAX_BW option supplies the new limit
     * @since 0.8.4
     */
    public void updateBandwidth(I2PSessionImpl session) {
        String max = session.getOptions().getProperty(PROP_MAX_BW);
        if (max != null) {
            try {
                int iMax = Integer.parseInt(max);
                if (iMax > 0)
                    // round up to next higher TYP_SIZE for efficiency, then add some fudge for small messages
                    _maxBytesPerSecond = 256 + Math.max(MIN_RATE, TYP_SIZE * ((iMax + TYP_SIZE - 1) / TYP_SIZE));
                else _maxBytesPerSecond = 0;
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        if (_log.shouldDebug()) _log.debug("Setting " + _maxBytesPerSecond + "Bps max");
    }

    /**
     * <p>Strip out the client-side options from the session options.
     *
     * @param session the session whose options are copied and filtered
     * @return a new copy, may be modified
     * @since 0.9.38
     */
    private Properties getRouterOptions(I2PSessionImpl session) {
        Properties props = new Properties();
        List<String> clientOpts = Arrays.asList(CLIENT_SIDE_OPTIONS);
        for (Map.Entry<Object, Object> e : session.getOptions().entrySet()) {
            String key = (String) e.getKey();
            if (clientOpts.contains(key))
                continue;
            String val = (String) e.getValue();
            // Long strings MUST be removed, even in router context,
            // as the session config properties must be serialized to be signed.
            // fixme, bytes could still be over 255 (unlikely)
            if (key.length() > 255 || val.length() > 255) {
                if (_log.shouldWarn())
                    // The whole value runs off the line - one snark poolMembers
                    // list was 346 characters - so the row carries its length and
                    // the start of it, enough to tell which property is meant.
                    _log.warn("Not passing on session config property [" + key +
                              "] -> Over 255 characters" +
                              "\n* Characters: " + val.length() +
                              " * Value: " + val.substring(0, Math.min(64, val.length())));
                continue;
            }
            props.setProperty(key, val);
        }
        return props;
    }

    /**
     * <p>Send all the messages that a client needs to send to a router to establish
     * a new session.
     *
     * @param session the session to create the CreateSessionMessage for
     * @throws I2PSessionException if the session's offline signature has expired,
     *                             if the session config cannot be signed, or if the message cannot be queued
     */
    public void connect(I2PSessionImpl session) throws I2PSessionException {
        updateBandwidth(session);
        CreateSessionMessage msg = new CreateSessionMessage();
        SessionConfig cfg = new SessionConfig(session.getMyDestination());
        Properties p = getRouterOptions(session);
        boolean isOffline = session.isOffline();
        if (isOffline && !p.containsKey(RequestLeaseSetMessageHandler.PROP_LS_TYPE))
            p.setProperty(RequestLeaseSetMessageHandler.PROP_LS_TYPE, "3");
        cfg.setOptions(p);
        if (isOffline) {
            long exp = session.getOfflineExpiration();
            if (exp < _context.clock().now()) {
                String s = "Offline signature for tunnel expired " + DataHelper.formatTime(exp);
                _log.log(Log.CRIT, s);
                throw new I2PSessionException(s);
            }
            cfg.setOfflineSignature(exp, session.getTransientSigningPublicKey(), session.getOfflineSignature());
        }
        try {
            cfg.signSessionConfig(session.getPrivateKey());
        } catch (DataFormatException dfe) {
            throw new I2PSessionException("Unable to sign the session config", dfe);
        }
        msg.setSessionConfig(cfg);
        session.sendMessage_unchecked(msg);
    }

    /**
     * <p>Send a message to the router destroying the session, which could be a subsession.
     * This does NOT close the socket.
     *
     * @param session the session or subsession to destroy, ignored if already closed
     * @throws I2PSessionException if the message cannot be queued to the router
     */
    public void disconnect(I2PSessionImpl session) throws I2PSessionException {
        if (session.isClosed()) return;
        DestroySessionMessage dmsg = new DestroySessionMessage();
        SessionId id = session.getSessionId();
        if (id == null) id = I2PSessionImpl.DUMMY_SESSION;
        dmsg.setSessionId(id);
        session.sendMessage_unchecked(dmsg);
        // use DisconnectMessage only if we fail and drop connection...
        // todo: update the code to fire off DisconnectMessage on socket error
    }

    /**
     * <p>Package up and send the payload to the router for delivery.
     *
     * @param session the session to send the message on
     * @param dest the destination to deliver the message to
     * @param nonce 0 to 0xffffffff; if 0, the router will not reply with a MessageStatusMessage
     * @param payload the unencrypted message data
     * @param tag unused - no end-to-end crypto
     * @param key unused - no end-to-end crypto
     * @param tags unused - no end-to-end crypto
     * @param newKey unused - no end-to-end crypto
     * @param expires message expiration in milliseconds since the epoch, 0 for none
     * @throws I2PSessionException if the payload is null or the message cannot be queued
     */
    public void sendMessage(
            I2PSessionImpl session,
            Destination dest,
            long nonce,
            byte[] payload,
            SessionTag tag,
            SessionKey key,
            Set<SessionTag> tags,
            SessionKey newKey,
            long expires)
            throws I2PSessionException {
        sendMessage(session, dest, nonce, payload, expires, 0);
    }

    /**
     * <p>Package up and send the payload to the router for delivery.
     *
     * @param session the session to send the message on
     * @param dest the destination to deliver the message to
     * @param nonce 0 to 0xffffffff; if 0, the router will not reply with a MessageStatusMessage
     * @param payload the unencrypted message data
     * @param expires message expiration in milliseconds since the epoch, 0 for none
     * @param flags the raw flag bitmask to pass to the router, 0 for the defaults
     * @throws I2PSessionException if the payload is null or the message cannot be queued
     * @since 0.8.4
     */
    public void sendMessage(
            I2PSessionImpl session, Destination dest, long nonce, byte[] payload, long expires, int flags)
            throws I2PSessionException {

        if (!updateBps(payload.length, expires))
            // drop the message... send fail notification?
            return;
        SendMessageMessage msg;
        SessionId sid = session.getSessionId();
        if (sid == null) {
            _log.error("Cannot send a message -> Session closed * Session: " + session);
            return;
        }
        Payload data = createPayload(payload);
        if (expires > 0 || flags > 0) {
            SendMessageExpiresMessage smsg = new SendMessageExpiresMessage(sid, dest, data, nonce);
            smsg.setExpiration(expires);
            smsg.setFlags(flags);
            msg = smsg;
        } else {
            msg = new SendMessageMessage(sid, dest, data, nonce);
        }
        session.sendMessage(msg);
    }

    /**
     * <p>Package up and send the payload to the router for delivery.
     *
     * @param session the session to send the message on
     * @param dest the destination to deliver the message to
     * @param nonce 0 to 0xffffffff; if 0, the router will not reply with a MessageStatusMessage
     * @param payload the unencrypted message data
     * @param options the expiration, flags, tags and reliability to send with the message
     * @throws I2PSessionException if the payload is null or the message cannot be queued
     * @since 0.9.2
     */
    public void sendMessage(
            I2PSessionImpl session, Destination dest, long nonce, byte[] payload, SendMessageOptions options)
            throws I2PSessionException {

        long expires = options.getTime();
        if (!updateBps(payload.length, expires))
            // drop the message... send fail notification?
            return;
        SessionId sid = session.getSessionId();
        if (sid == null) {
            _log.error("Cannot send a message -> Session closed * Session: " + session);
            return;
        }
        Payload data = createPayload(payload);
        SendMessageMessage msg = new SendMessageExpiresMessage(sid, dest, data, nonce, options);
        session.sendMessage(msg);
    }

    /**
     * <p>Super-simple bandwidth throttler.
     * We only calculate on a one-second basis, so large messages
     * (compared to the one-second limit) may exceed the limits.
     * Tuned for streaming, may not work well for large datagrams.
     * <p>
     * This does poorly with low rate limits since it doesn't credit
     * bandwidth across two periods. So the limit is rounded up,
     * and the min limit is set to 2x the typ size, above.
     * <p>
     * Blocking so this could be very bad for retransmissions,
     * as it could clog StreamingTimer.
     * Waits are somewhat "fair" using {@link ReentrantLock}.
     * While out-of-order transmission is acceptable, fairness
     * reduces the chance of starvation. ReentrantLock does not
     * guarantee in-order execution due to thread priority issues,
     * so out-of-order may still occur. But shouldn't happen within
     * the same thread anyway... Also note that small messages may
     * go ahead of large ones that are waiting for the next window.
     * Also, threads waiting a second time go to the back of the line.
     * <p>
     * Since this is at the I2CP layer, it includes streaming overhead,
     * streaming acks and retransmissions,
     * gzip overhead (or "underhead" for compression),
     * repliable datagram overhead, etc.
     * However, it does not, of course, include the substantial overhead
     * imposed by the router for the leaseset, tags, encryption,
     * and fixed-size tunnel messages.
     *
     * @param len the size of the message in bytes, counted against the throttle
     * @param expires if $gt; 0, an expiration date
     * @return true if we should send the message, false to drop it
     */
    private boolean updateBps(int len, long expires) {
        if (_maxBytesPerSecond <= 0) return true;
        _lock.lock();
        try {
            int waitCount = 0;
            while (true) {
                long now = _context.clock().now();
                if (waitCount > 0 && expires > 0 && expires < now) {
                    // just say no to bufferbloat... drop the message right here
                    _context.statManager().addRateData("client.sendDropped", len, 0);
                    _log.warnThrottled("producer-expired-in-queue",
                                       "Dropped a " + len + " byte message -> Expired in the queue");
                    return false;
                }

                long period = now - _sendPeriodBeginTime;
                if (period >= 2000) {
                    // start new period, always let it through no matter how big
                    _sendPeriodBytes = len;
                    _sendPeriodBeginTime = now;
                    if (_log.shouldDebug()) _log.debug("New period after idle -> " + len + " bytes");
                    return true;
                }

                if (period >= 1000) {
                    // start new period
                    // Allow burst within 2 sec, only advance window by 1 sec, and
                    // every other second give credit for unused bytes in previous period
                    if (_sendPeriodBytes > 0 && ((_sendPeriodBeginTime / 1000) & 0x01) == 0)
                        _sendPeriodBytes += len - _maxBytesPerSecond;
                    else _sendPeriodBytes = len;
                    _sendPeriodBeginTime += 1000;
                    if (_log.shouldDebug()) _log.debug("New period -> " + len + " bytes");
                    return true;
                }

                if (_sendPeriodBytes + len <= _maxBytesPerSecond) {
                    // still bytes available in this period
                    _sendPeriodBytes += len;
                    if (_log.shouldDebug())
                        _log.debug("Sending " + len + " bytes (elapsed: " + period + "ms) -> Total: " + _sendPeriodBytes
                                + " bytes");
                    return true;
                }

                if (waitCount >= 2) {
                    // just say no to bufferbloat... drop the message right here
                    _context.statManager().addRateData("client.sendDropped", len, 0);
                        _log.warnThrottled("producer-rate-limit-drop",
                                           "Dropped a " + len + " byte message -> The rate limit held it for " +
                                           waitCount + " periods");
                    return false;
                }

                // wait until next period
                _context.statManager().addRateData("client.sendThrottled", ++waitCount, 0);
                if (_log.shouldDebug())
                    _log.debug("Throttled " + len + " bytes, wait #" + waitCount + ' ' + (1000 - period)
                            + "ms" /*, new Exception()*/);
                try {
                    _throttleCondition.await(1000 - period, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) { /* ignored */ }
            }
        } finally {
            _lock.unlock();
        }
    }

    /**
     * <p>Create a new payload.
     * No more end-to-end encryption, just set the "encrypted" data to the payload.
     *
     * @param payload the message data, must not be null
     * @return a Payload wrapping a copy of the supplied data, unencrypted
     * @throws I2PSessionException if the payload is null
     */
    private static Payload createPayload(byte[] payload) throws I2PSessionException {
        if (payload == null) throw new I2PSessionException("No payload specified");
        Payload data = new Payload();
        data.setEncryptedData(payload);
        return data;
    }

    /**
     * <p>Send an abuse message to the router.
     *
     * @param session the session on whose behalf the abuse is reported
     * @param msgId the message ID the abuse refers to
     * @param severity the abuse severity level, larger numbers being more severe
     * @throws I2PSessionException if the message cannot be queued to the router
     */
    public void reportAbuse(I2PSessionImpl session, int msgId, int severity) throws I2PSessionException {
        ReportAbuseMessage msg = new ReportAbuseMessage();
        MessageId id = new MessageId();
        id.setMessageId(msgId);
        msg.setMessageId(id);
        AbuseReason reason = new AbuseReason();
        reason.setReason("Not specified");
        msg.setReason(reason);
        AbuseSeverity sv = new AbuseSeverity();
        sv.setSeverity(severity);
        msg.setSeverity(sv);
        session.sendMessage(msg);
    }

    /**
     * <p>In response to a RequestLeaseSet Message from the router, send a
     * CreateLeaseset Message back to the router.
     * This method is misnamed, it does not create the LeaseSet,
     * the caller does that.
     *
     * @param session the session on whose behalf the LeaseSet is created
     * @param leaseSet the LeaseSet to send, of type 0, 1 or 3
     * @param signingPriv unused for LS2 lease sets
     * @param privs the private keys to encrypt the LeaseSet with, the first
     *              entry being the signing key for type 0 and 1 LeaseSets
     * @throws I2PSessionException if the session is closed
     */
    public void createLeaseSet(
            I2PSessionImpl session, LeaseSet leaseSet, SigningPrivateKey signingPriv, List<PrivateKey> privs)
            throws I2PSessionException {
        CreateLeaseSetMessage msg;
        int type = leaseSet.getType();
        if (type == DatabaseEntry.KEY_TYPE_LEASESET) {
            msg = new CreateLeaseSetMessage();
            msg.setPrivateKey(privs.get(0));
            msg.setSigningPrivateKey(signingPriv);
        } else {
            CreateLeaseSet2Message msg2 = new CreateLeaseSet2Message();
            for (PrivateKey priv : privs) {
                msg2.addPrivateKey(priv);
            }
            msg = msg2;
        }
        msg.setLeaseSet(leaseSet);
        SessionId sid = session.getSessionId();
        if (sid == null) {
            _log.error("Cannot create a LeaseSet -> Session closed * Session: " + session);
            throw new I2PSessionException("Session closed");
        }
        msg.setSessionId(sid);
        session.sendMessage_unchecked(msg);
    }

    /**
     * <p>Update number of tunnels.
     *
     * @param session the session to reconfigure
     * @param tunnels 0 for original configured number
     * @throws I2PSessionException if the session configuration cannot be signed
     */
    public void updateTunnels(I2PSessionImpl session, int tunnels) throws I2PSessionException {
        ReconfigureSessionMessage msg = new ReconfigureSessionMessage();
        SessionConfig cfg = new SessionConfig(session.getMyDestination());
        Properties props = getRouterOptions(session);
        if (tunnels > 0) {
            String stunnels = Integer.toString(tunnels);
            props.setProperty("inbound.quantity", stunnels);
            props.setProperty("outbound.quantity", stunnels);
            props.setProperty("inbound.backupQuantity", "0");
            props.setProperty("outbound.backupQuantity", "0");
        }
        cfg.setOptions(props);
        try {
            cfg.signSessionConfig(session.getPrivateKey());
        } catch (DataFormatException dfe) {
            throw new I2PSessionException("Unable to sign the session configuration", dfe);
        }
        msg.setSessionConfig(cfg);
        SessionId sid = session.getSessionId();
        if (sid == null) {
            _log.error("Cannot update the config -> Session closed * Session: " + session);
            return;
        }
        msg.setSessionId(sid);
        session.sendMessage(msg);
    }
}
