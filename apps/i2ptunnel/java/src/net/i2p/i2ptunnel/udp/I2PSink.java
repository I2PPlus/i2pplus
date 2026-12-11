package net.i2p.i2ptunnel.udp;

import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.datagram.I2PDatagramMaker;
import net.i2p.data.Destination;

/**
 * <p>I2P sink implementation that sends datagrams to a fixed destination
 * specified in the constructor.
 * <p>Supports both repliable and raw datagram modes. When not in raw mode,
 * data is wrapped with {@link I2PDatagramMaker} before sending.</p>
 */
public class I2PSink implements Sink {

    /** <p>True to send data unwrapped, false to wrap it in a repliable datagram. */
    protected final boolean raw;
    /** <p>Session the datagrams are sent out on. */
    protected final I2PSession sess;
    /** <p>Destination every datagram is addressed to, fixed at construction. */
    protected final Destination dest;
    /** <p>Repliable datagram wrapper, null when raw. */
    protected final I2PDatagramMaker maker;
    /**
     * <p>I2CP destination port sent with every datagram.
     *
     * @since 0.9.53
     */
    protected final int toPort;

    /**
     * <p>Creates a repliable (non-raw) sink for the given session and destination.
     *
     * @param sess the I2P session to send through
     * @param dest the fixed destination to send to
     */
    public I2PSink(I2PSession sess, Destination dest) {
        this(sess, dest, false);
    }

    /**
     * <p>Creates a sink for the given session and destination.
     *
     * @param sess the I2P session to send through
     * @param dest the fixed destination to send to
     * @param raw true for raw datagrams, false for repliable
     */
    public I2PSink(I2PSession sess, Destination dest, boolean raw) {
        this(sess, dest, raw, I2PSession.PORT_UNSPECIFIED);
    }

    /**
     * <p>Creates a sink for the given session, destination, and port.
     *
     * @param sess the I2P session to send through
     * @param dest the fixed destination to send to
     * @param raw true for raw datagrams, false for repliable
     * @param toPort I2CP destination port, 0-65535
     * @since 0.9.53
     */
    public I2PSink(I2PSession sess, Destination dest, boolean raw, int toPort) {
        this.sess = sess;
        this.dest = dest;
        this.raw = raw;
        this.toPort = toPort;

        if (raw) {
            this.maker = null;
        } else {
            this.maker = new I2PDatagramMaker();
            this.maker.setI2PDatagramMaker(this.sess);
        }
    }

    /**
     * <p>Sends data to the fixed destination configured in the constructor.
     *
     * @param src ignored; the destination is fixed by the constructor
     * @param fromPort I2CP source port, 0-65535
     * @param ignToPort ignored; the destination port is fixed by the constructor
     * @param data the data to send
     * @throws RuntimeException if the session is closed
     * @since 0.9.53 added fromPort and toPort parameters, breaking change, sorry
     */
    @Override
    public synchronized void send(Destination src, int fromPort, int ignToPort, byte[] data) {
        byte[] payload;
        if (!this.raw) {
            synchronized(this.maker) {
                payload = this.maker.makeI2PDatagram(data);
            }
        } else {
            payload = data;
        }

        try {
            this.sess.sendMessage(this.dest, payload,
                                  (this.raw ? I2PSession.PROTO_DATAGRAM_RAW : I2PSession.PROTO_DATAGRAM),
                                  fromPort, toPort);
        } catch (I2PSessionException ise) {
            throw new RuntimeException("failed to send data", ise);
        }
    }
}
