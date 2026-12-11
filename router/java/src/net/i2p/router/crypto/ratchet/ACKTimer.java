package net.i2p.router.crypto.ratchet;

import net.i2p.data.Destination;
import net.i2p.data.i2cp.MessageId;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.router.ClientMessage;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Timer for sending ratchet-layer acknowledgments when application responses are delayed,
 * supporting NS, NSR, ACK requests, and forward next key blocks.
 * <p>
 * The vast majority of these will be cancelled before firing,
 * when streaming sends a response.
 * This should only fire if streaming drops completely,
 * and for certain datagram traffic patterns.
 *
 * @since 0.9.47
 */
class ACKTimer extends SimpleTimer2.TimedEvent {
    /** <p>The router the timer runs on. */
    private final RouterContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The peer we sent the message to. */
    private final Destination _from;
    /** <p>The peer we received the message from. */
    private final Destination _to;

    /** <p>How long an unacknowledged message is kept - 60 seconds. */
    private static final long EXPIRATION = 60*1000L;
    /**
     * <p>SendMessageOptions.LS_MASK, don't send LS. Never bundle our lease set
     * with a ratchet-layer ACK: we don't need to, and it would be the wrong
     * lease set for subsessions.
     */
    private static final int LS_MASK = 0x0100;

/**
 * <p>ACK timer for ratchet.
 *
 * @param context router context for timer and logging
 * @param from local destination ACK will come from, non-null
 * @param to remote destination ACK will go to, non-null
 */
    public ACKTimer(RouterContext context, Destination from, Destination to) {
        super(context.simpleTimer2());
        _context = context;
        _log = context.logManager().getLog(ACKTimer.class);
        _from = from;
        _to = to;
    }

    public void timeReached() {
        SessionConfig config = _context.clientManager().getClientSessionConfig(_from);
        if (config == null) {
            // Client gone
            return;
        }
        long now = _context.clock().now();
        long exp = now + EXPIRATION;
        MessageId msgID = new MessageId();
        // null payload, no nonce
        ClientMessage cmsg = new ClientMessage(_to, null, config, _from, msgID, 0, exp, LS_MASK);
        _context.clientMessagePool().add(cmsg, true);
        if (_log.shouldInfo())
            _log.info("Sent ratchet ACK -> From: [" + _from.toBase32().substring(0, 8) +
                      "] * Target: [" + _to.toBase32().substring(0, 8) + ']');
    }
}
