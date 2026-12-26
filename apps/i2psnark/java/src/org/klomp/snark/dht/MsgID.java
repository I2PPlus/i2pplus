package org.klomp.snark.dht;

/*
 *  GPLv2 or later
 */

import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;

/**
 * <p>Used for both incoming and outgoing message IDs.
 *
 * @since 0.9.2
 */
class MsgID extends ByteArray {

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 1L;

    /** <p>BEP 5: 2 bytes, incremented. */
    private static final int MY_TOK_LEN = 8;

    /** <p>Longest token accepted in a message. */
    private static final int MAX_TOK_LEN = 16;

    /**
     * <p>Create an outgoing message ID with a random value.
     *
     * @param ctx the I2P application context for random number generation
     */
    public MsgID(I2PAppContext ctx) {
        super(null);
        byte[] data = new byte[MY_TOK_LEN];
        ctx.random().nextBytes(data);
        setData(data);
        setValid(MY_TOK_LEN);
    }

    /**
     * <p>Create an incoming message ID from received data.
     *
     * @param data the message ID bytes
     * @throws IllegalArgumentException if data exceeds maximum length
     */
    public MsgID(byte[] data) {
        super(data);
        // lets not get carried away
        if (data.length > MAX_TOK_LEN) throw new IllegalArgumentException();
    }
}
