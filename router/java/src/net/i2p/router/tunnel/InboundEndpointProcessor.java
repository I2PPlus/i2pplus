package net.i2p.router.tunnel;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Receive the inbound tunnel message, removing all of the layers
 * added by earlier hops to recover the preprocessed data sent
 * by the gateway.  This delegates the crypto to the
 * OutboundGatewayProcessor, since the tunnel creator does the
 * same thing in both instances.
 *
 */
class InboundEndpointProcessor {
    /** <p>The router ending the tunnel. */
    private final RouterContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The tunnel's configuration. */
    private final TunnelCreatorConfig _config;
    /** <p>Rejects reused initialization vectors. */
    private final IVValidator _validator;

    /**
     * <p>Binds the router context, tunnel creator config, and IV validator.
     *
     * @param ctx the router context supplying the log and network database
     * @param cfg the tunnel creator config describing the inbound tunnel
     * @param validator the IV validator that authenticates and strips the per-message IV
     */
    public InboundEndpointProcessor(RouterContext ctx, TunnelCreatorConfig cfg, IVValidator validator) {
        _context = ctx;
        _log = ctx.logManager().getLog(InboundEndpointProcessor.class);
        _config = cfg;
        _validator = validator;
    }

    /**
     * <p>The destination this inbound tunnel was created for.
     *
     * @return the destination hash this inbound tunnel serves, or null for
     *         exploratory tunnels
     */
    public Hash getDestination() { return _config.getDestination(); }
    /**
     * <p>The tunnel creator config for this endpoint.
     *
     * @return the config passed to the constructor, describing the inbound
     *         tunnel this processor belongs to
     */
    public TunnelCreatorConfig getConfig() { return _config; }

    /**
     * <p>Undo all of the encryption done by the peers in the tunnel, recovering the
     * preprocessed data sent by the gateway.
     *
     * @param orig original data with an extra 16 byte IV prepended.
     * @param offset index into the array where the extra 16 bytes (IV) begins
     * @param length how much of orig can we write to (must be a multiple of 16).
     *               Should always be 1024 bytes.
     * @param prev the sending peer's hash, matched against the tunnel's second-to-last hop
     * @return true if the data was recovered (and written in place to orig), false
     *         if it was a duplicate or from the wrong peer.
     */
    public boolean retrievePreprocessedData(byte[] orig, int offset, int length, Hash prev) {
        Hash last = _config.getPeer(_config.getLength()-2);
        if (!last.equals(prev)) {
            // shouldn't happen now that we have good dup ID detection in BuildHandler
            if (_log.shouldWarn())
                _log.warn("Attempted Inbound Endpoint injection -> Sent by: [" +
                            prev.toShortBase64() + "] * Expected: [" +
                            last.toShortBase64() + "]");
            return false;
        }

        boolean ok = _validator.receiveIV(orig, offset, orig, offset + HopProcessor.IV_LENGTH);
        if (!ok) {
            if (_log.shouldInfo())
                _log.info("Invalid IV -> Dropping the message at the inbound endpoint * " + _config);
            return false;
        }

        // inbound endpoints and outbound gateways have to undo the crypto in the same way
        decrypt(_context, _config, orig, offset, length);

        if (_config.getLength() > 0) {
            // The per-hop profile crediting that used to sit here moved into
            // TunnelCreatorConfig.coalescePeakThroughput(), which totals the
            // same bytes over a one minute window and then credits each hop
            // once. PeerProfile.dataPushed() is a plain counter add, so the
            // per-fragment loop and the per-minute flush accumulate identical
            // totals - but the loop cost a ProfileManager probe (and a
            // RouterInfo hash compare) per hop per 1KB fragment, the hottest
            // path in the router. This call does both totals.
            _config.incrementVerifiedBytesTransferred(length);
            _config.recordRealTraffic();
        }

        return true;
    }

    /**
     * <p>Iteratively undo the crypto that the various layers in the tunnel added.
     *
     * @param ctx the router context, passed on to each layer's decryption
     * @param cfg the tunnel's configuration, supplying the crypto settings of every
     *            hop except the endpoint (this gateway created the tunnel)
     * @param orig original data with an extra 16 byte IV prepended.
     * @param offset index into the array where the extra 16 bytes (IV) begins
     * @param length how much of orig can we write to (must be a multiple of 16).
     *               Should always be 1024 bytes.
     */
    private void decrypt(RouterContext ctx, TunnelCreatorConfig cfg, byte[] orig, int offset, int length) {
        // Don't include the endpoint, since that is the creator
        for (int i = cfg.getLength() - 2; i >= 0; i--) {
            OutboundGatewayProcessor.decrypt(ctx, orig, offset, length, cfg.getConfig(i));
        }
    }

}
