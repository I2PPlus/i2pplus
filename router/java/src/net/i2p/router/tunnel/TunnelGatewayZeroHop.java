package net.i2p.router.tunnel;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageException;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.data.i2np.UnknownI2NPMessage;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;

/**
 * <p>Serve as the gatekeeper for a tunnel with no hops, either inbound or outbound.
 *
 */
class TunnelGatewayZeroHop extends TunnelGateway {
    /** <p>The tunnel this hop is the gateway of. */
    private final TunnelCreatorConfig _config;
    /** <p>Sends messages to the next hop. */
    private OutboundMessageDistributor _outDistributor;
    /** <p>Reads messages back from the next hop. */
    private InboundMessageDistributor _inDistributor;

    /**
     * <p>Create a zero-hop gateway for the specified tunnel.
     * @param context the router context passed to the superclass and to the message distributor
     * @param config the tunnel's configuration, which determines the direction and destination
     */
    public TunnelGatewayZeroHop(RouterContext context, TunnelCreatorConfig config) {
        super(context, null, null, null);
        _config = config;
        if (config.isInbound())
            _inDistributor = new InboundMessageDistributor(context, config.getDestination());
        else
            _outDistributor = new OutboundMessageDistributor(context, OutNetMessage.PRIORITY_MY_DATA);
    }

    /**
     * <p>Add a message to be sent down the tunnel, where we are the inbound gateway.
     * This requires converting the message included in the TGM from an
     * UnknownI2NPMessage to the correct message class.
     * See TunnelGatewayMessage for details.
     *
     * @param msg message received to be sent through the tunnel
     * @return true if the message was accepted, false on conversion failure
     */
    @Override
    public boolean add(TunnelGatewayMessage msg) {
        I2NPMessage imsg = msg.getMessage();
        if (_config.isInbound() && imsg instanceof UnknownI2NPMessage) {
            // Do the delayed deserializing - convert to a standard message class
            try {
                UnknownI2NPMessage umsg = (UnknownI2NPMessage) imsg;
                imsg = umsg.convert();
            } catch (I2NPMessageException ime) {
                if (_log.shouldDebug())
                    _log.debug("Unable to convert to standard message class at zero-hop inbound gateway", ime);
                else if (_log.shouldInfo())
                    _log.info("Unable to convert to standard message class at zero-hop inbound gateway -> " + DataHelper.messageOf(ime));
                return false;
            }
        }
        return add(imsg, null, null);
    }

    /**
     * <p>Add a message to be sent down the tunnel (immediately forwarding it to the
     * {@link InboundMessageDistributor} or {@link OutboundMessageDistributor}, as
     * necessary).
     *
     * @param msg message to be sent through the tunnel
     * @param toRouter router to send to after the endpoint (or null for endpoint processing)
     * @param toTunnel tunnel to send to after the endpoint (or null for endpoint or router processing)
     * @return true always, as zero-hop gateways forward immediately
     */
    @Override
    public boolean add(I2NPMessage msg, Hash toRouter, TunnelId toTunnel) {
        if (_log.shouldDebug())
            _log.debug("Zero hop gateway: distribute" + (_config.isInbound() ? "Inbound" : " Outbound")
                       + " to [" + (toRouter != null ? toRouter.toShortBase64() + "]" : "" )
                       + " " + (toTunnel != null ? toTunnel.getTunnelId() + "" : "")
                       + " " + msg);
        if (_config.isInbound()) {
            _inDistributor.distribute(msg, toRouter, toTunnel);
        } else {
            _outDistributor.distribute(msg, toRouter, toTunnel);
        }
        _config.incrementProcessedMessages();
        // A zero-hop tunnel carries the message without a wire, but it is still the
        // tunnel's own traffic: the direction is the tunnel's, inbound or outbound.
        _config.incrementProcessedBytes(msg.getMessageSize(), _config.isInbound());
        return true;
    }
}
