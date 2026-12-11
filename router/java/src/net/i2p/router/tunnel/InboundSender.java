package net.i2p.router.tunnel;

import net.i2p.I2PAppContext;

/**
 * <p>Receive the preprocessed data for an inbound gateway, encrypt it, and forward
 * it on to the first hop.
 */
class InboundSender implements TunnelGateway.Sender {
    /** <p>The processor whose queue this sender drains. */
    private final InboundGatewayProcessor _processor;

    /**
     * <p>Binds the given context and hop config for the inbound gateway.
     *
     * @param ctx application context, passed to the gateway processor
     * @param config hop configuration for the inbound tunnel
     */
    public InboundSender(I2PAppContext ctx, HopConfig config) {
        _processor = new InboundGatewayProcessor(ctx, config);
    }

    /**
     * <p>Encrypt the preprocessed data and forward it to the receiver for delivery.
     */
    public long sendPreprocessed(byte[] preprocessed, TunnelGateway.Receiver receiver) {
        _processor.process(preprocessed, 0, preprocessed.length);
        return receiver.receiveEncrypted(preprocessed);
    }
}
