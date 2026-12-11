package net.i2p.client.impl;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSessionException;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.data.i2cp.ReceiveMessageBeginMessage;

/**
 * <p>Handle I2CP MessageStatusMessages from the router.  This currently only takes
 * into account status of available, automatically prefetching them as soon as
 * possible.
 *
 */
class MessageStatusMessageHandler extends HandlerImpl {
    /**
     * <p>Create the handler for I2CP message status messages.
     *
     * @param context the client context this handler runs in, passed to the superclass for logging
     */
    public MessageStatusMessageHandler(I2PAppContext context) {
        super(context, MessageStatusMessage.MESSAGE_TYPE);
    }

    /**
     * <p>Handle an incoming I2CP message.
     *
     * @param message the inbound MessageStatusMessage to act on, already checked by the
     *                superclass to be of the type this handler registered for
     * @param session the session that received the message, used to send the
     *                ReceiveMessageBeginMessage that fetches a newly available message
     */
    @Override
    public void handleMessage(I2CPMessage message, I2PSessionImpl session) {
        if (_log.shouldDebug()) {
            _log.debug("Handling " + message);
        }
        MessageStatusMessage msg = (MessageStatusMessage) message;
        int status = msg.getStatus();
        long id = msg.getMessageId();
        switch (status) {
            case MessageStatusMessage.STATUS_AVAILABLE: ReceiveMessageBeginMessage m = new ReceiveMessageBeginMessage();
                m.setMessageId(id);
                m.setSessionId(msg.getSessionId());
                try {
                    session.sendMessage(m);
                } catch (I2PSessionException ise) {
                    _log.error("Error asking for the message", ise);
                }
                return;

            case MessageStatusMessage.STATUS_SEND_ACCEPTED: session.receiveStatus((int) id, msg.getNonce(), status);
                return; // noop

            default: if (msg.isSuccessful()) {
                    if (_log.shouldDebug()) {
                        _log.debug("Message delivery succeeded -> Closing the send state * MsgID: " + id);
                    }
                } else {
                    // The arrow points at the reason, and the reason is the status
                    // words, not the number.
                    if (_log.shouldDebug()) {
                        _log.debug("Message delivery FAILED -> " +
                                   MessageStatusMessage.getStatusString(status) + " * MsgID: " + id);
                    }
                }
                session.receiveStatus((int) id, msg.getNonce(), status); // if (!skipStatus)
                return;
        }
    }
}
