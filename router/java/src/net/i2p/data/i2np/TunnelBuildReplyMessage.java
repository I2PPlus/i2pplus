package net.i2p.data.i2np;

import net.i2p.I2PAppContext;

/**
 * <p>The basic build reply message with 8 records.
 * Transmitted from the new outbound endpoint to the creator through a
 * reply tunnel.
 */
public class TunnelBuildReplyMessage extends TunnelBuildMessageBase {
    /** <p>I2NP message type of a build reply. */

    public static final int MESSAGE_TYPE = 22;

    /**
     * <p>Passes the context on with the standard eight-record count.
     *
     * @param context the I2P app context, used for message ID generation
     */
    public TunnelBuildReplyMessage(I2PAppContext context) {
        super(context, MAX_RECORD_COUNT);
    }

    /**
     * <p>Create a tunnel build reply message with a custom record count.
     *
     * @param context the I2P app context
     * @param records the number of records
     * @since 0.7.12
     */
    protected TunnelBuildReplyMessage(I2PAppContext context, int records) {
        super(context, records);
    }

    /**
     * <p>The I2NP message type of a build reply.
     * @return {@link #MESSAGE_TYPE}, 22
     */
    public int getType() { return MESSAGE_TYPE; }

    /**
     * <p>String form for debugging.
     */
    @Override
    public String toString() {
        return "[TunnelBuildReplyMessage]";
    }
}
