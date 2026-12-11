package net.i2p.client.impl;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import net.i2p.I2PAppContext;
import net.i2p.data.Destination;
import net.i2p.data.i2cp.HostReplyMessage;
import net.i2p.data.i2cp.I2CPMessage;

/**
 * <p>Handle I2CP dest replies from the router.
 *
 * @since 0.9.11
 */
class HostReplyMessageHandler extends HandlerImpl {

    /**
     * <p>Create the handler for I2CP host replies.
     *
     * @param ctx application context used to reach the session and log
     */
    public HostReplyMessageHandler(I2PAppContext ctx) {
        super(ctx, HostReplyMessage.MESSAGE_TYPE);
    }

    /**
     * <p>Handle an incoming I2CP message.
     *
     * @param message the HostReplyMessage from the router
     * @param session the session the reply result applies to
     */
    @Override
    public void handleMessage(I2CPMessage message, I2PSessionImpl session) {
        if (_log.shouldDebug()) _log.debug("Handling " + message);
        HostReplyMessage msg = (HostReplyMessage) message;
        Destination d = msg.getDestination();
        long id = msg.getReqID();
        if (d != null) {
            session.destReceived(id, d);
        } else {
            session.destLookupFailed(id, msg.getResultCode());
        }
    }
}
