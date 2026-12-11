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

import net.i2p.data.Payload;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.MessagePayloadMessage;
import net.i2p.data.i2cp.ReceiveMessageEndMessage;

/**
 * <p>Handle I2CP MessagePayloadMessages from the router delivering the contents
 * of a message by accepting it, decrypting the payload, adding it to the set of
 * received messages, and telling the router that it has been received correctly.
 * <p>
 * We don't really decrypt (no more end-to-end crypto).
 *
 */
class MessagePayloadMessageHandler extends HandlerImpl {
    /**
     * <p>Create the handler for I2CP message payload messages.
     *
     * @param context the application context, whose log manager supplies the handler logger
     */
    public MessagePayloadMessageHandler(I2PAppContext context) {
        super(context, MessagePayloadMessage.MESSAGE_TYPE);
    }

    /**
     * <p>Handle an incoming I2CP message.
     *
     * @param message the incoming I2CP message, expected to be a MessagePayloadMessage
     * @param session the session the payload belongs to, which collects the message
     */
    @Override
    public void handleMessage(I2CPMessage message, I2PSessionImpl session) {
        if (_log.shouldDebug()) {
            // One line, and the session named once. This is the chattiest DEBUG in
            // the router - 21,046 arrivals in 22 minutes of log - and it took three
            // lines: the class name, then the message's own toString() putting the
            // MsgID, the session id and the payload on a second bullet, then the
            // session on a third. The numeric session id is the same fact the
            // session string carries - hash, nickname and state - and every other
            // site that logs the message object prints it, so this line does not
            // repeat it. The payload object supplies its own "Payload: N bytes"
            // key, so naming it here again would print the word twice.
            MessagePayloadMessage pm = (MessagePayloadMessage) message;
            _log.debug(session + " -> Handling " + pm.getClass().getSimpleName() +
                       " (MsgID: " + pm.getMessageId() + ')' +
                       " * " + pm.getPayload());
        }
        try {
            MessagePayloadMessage msg = (MessagePayloadMessage) message;
            long id = msg.getMessageId();
            decryptPayload(msg, session);
            session.addNewMessage(msg);

            // Small chance of this, but
            // if we are a new I2P lib talking to an old router
            // and we don't send this, the router will OOM as it has
            // no cleaner for old messages.
            // Check router version from handshake
            // and send it all the time if 0.9.3 or less
            // (needs router version saving support in SetDateMessageHandler)
            if (!session.getFastReceive()) {
                ReceiveMessageEndMessage m = new ReceiveMessageEndMessage();
                m.setMessageId(id);
                m.setSessionId(msg.getSessionId());
                session.sendMessage(m);
            }
        } catch (I2PSessionException ise) {
            session.propagateError("Error handling a new payload message", ise);
        }
    }

    /**
     * <p>Decrypt the payload
     * <p>
     * We don't really decrypt (no more end-to-end crypto)
     * If we do, we need to use the correct key manager in the decrypt() call below.
     *
     * @param msg the message carrying the payload
     * @param session unused, kept for the end-to-end crypto that was removed
     * @return the payload with its encrypted data copied to the unencrypted data
     */
    private Payload decryptPayload(MessagePayloadMessage msg, I2PSessionImpl session) {
        Payload payload = msg.getPayload();
        payload.setUnencryptedData(payload.getEncryptedData());
        return payload;

        // byte[] data = _context.elGamalAESEngine().decrypt(payload.getEncryptedData(), session.getDecryptionKey());
    }
}
