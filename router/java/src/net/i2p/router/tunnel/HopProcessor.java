package net.i2p.router.tunnel;

import net.i2p.I2PAppContext;
import net.i2p.crypto.AESEngine;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.router.BanLogger;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Take a received tunnel message, verify that it isn't a
 * duplicate, and translate it into what the next hop will
 * want.  The hop processor works the same on all peers -
 * inbound and outbound participants, outbound endpoints,
 * and inbound gateways (with a small modification per
 * InboundGatewayProcessor).
 */
class HopProcessor {
    /** <p>Router or client context, supplying the log and the AES engine. */
    protected final I2PAppContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Config for this hop, holding the IV and layer keys and the expected previous hop. */
    protected final HopConfig _config;
    /** <p>Checks the IV of each relay message. */
    private final IVValidator _validator;

    /**
     * <p>Length in bytes of the per-hop IV preceding the message data (16).
     * The tunnel crypto encrypts the IV both before and after using it at each
     * hop so as to prevent a certain type of replay/confirmation attack.
     * <p>
     * See: http://osdir.com/ml/network.i2p/2005-07/msg00031.html
     */
    static final int IV_LENGTH = 16;

    /**
     * <p>Create a processor for a single hop of a tunnel.
     * @param ctx the router or client context
     * @param config this hop's tunnel config
     * @param validator checks that the message IV is one we have not seen
     */
    public HopProcessor(I2PAppContext ctx, HopConfig config, IVValidator validator) {
        _context = ctx;
        _log = ctx.logManager().getLog(HopProcessor.class);
        _config = config;
        _validator = validator;
    }

    /**
     * <p>Process the data for the current hop, overwriting the original data with
     * what should be sent to the next peer.  This also validates the previous
     * peer and the IV, making sure its not a repeat and not a loop.
     *
     * @param orig IV+data of the message
     * @param offset index into orig where the IV begins
     * @param length how long after the offset does the IV+message go for?
     *               Should always be 1024 bytes.
     * @param prev previous hop in the tunnel, or null if we are the gateway
     * @return true if the message was updated and valid, false if it was not.
     */
    public boolean process(byte[] orig, int offset, int length, Hash prev) {
        // prev is null on gateways
        if (prev != null) {
            if (_config.getReceiveFrom() == null) {
                _config.setReceiveFrom(prev);
            } else if (!_config.getReceiveFrom().equals(prev)) {
                // shouldn't happen now that we have good dup ID detection in BuildHandler
                RouterContext ctx = (RouterContext) I2PAppContext.getGlobalContext();
                long now = ctx.clock().now();
                if (_log.shouldWarn()) {
                    _log.warn("Banning [" + prev.toShortBase64() +
                              "] for 24h -> Attempted mid-tunnel injection \n* Expected: [" +
                              _config.getReceiveFrom().toShortBase64() + "]");
                }
                BanLogger banLog = BanLogger.getInstance();
                if (banLog != null) {
                    banLog.logBan(prev, ctx, "Mid-tunnel injection attempt", 24*60*60*1000L);
                }
                ctx.banlist().banlistRouter(prev, "Mid-tunnel injection attempt", null, null, now + 24*60*60*1000);
                return false;
            }
        }

        boolean okIV = _validator.receiveIV(orig, offset, orig, offset + IV_LENGTH);
        if (!okIV) {
            if (_log.shouldInfo())
                _log.info("Invalid IV -> Dropping the message at a hop * " + _config);
            return false;
        }

        SessionKey ivkey = _config.getIVKey();
        AESEngine aes = _context.aes();
        // double IV encryption
        aes.encryptBlock(orig, offset, ivkey, orig, offset);
        aes.encrypt(orig, offset + IV_LENGTH, orig, offset + IV_LENGTH, _config.getLayerKey(),
                    orig, offset, length - IV_LENGTH);
        aes.encryptBlock(orig, offset, ivkey, orig, offset);

        return true;
    }

    /**
     * <p>Processor summary for log messages.
     *
     * @since 0.8.12
     */
    @Override
    public String toString() {
        return getClass().getSimpleName() + _config;
    }
}
