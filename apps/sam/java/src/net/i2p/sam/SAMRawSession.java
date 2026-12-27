package net.i2p.sam;
/**
 * <p>free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.data.DataFormatException;

/**
 * <p>SAM RAW session class.
 *
 */
class SAMRawSession extends SAMMessageSession {

    /**
     * <p>Largest datagram this session will send, in bytes; larger is rejected.
     */
    public static final int RAW_SIZE_MAX = 32*1024;

    // FIXME make final after fixing SAMv3RawSession override
    /**
     * <p>Receiver handed the raw bytes arriving from the tunnel.
     */
    protected SAMRawReceiver recv;

    /**
     * <p>Create a new SAM RAW session.
     *
     * @param dest Base64-encoded destination and private keys (same format as PrivateKeyFile)
     * @param props Properties to setup the I2P session
     * @param recv Object that will receive incoming data
     * @throws IOException declared on this constructor, but not raised by the body
     * @throws DataFormatException likewise declared, but not raised by the body
     * @throws I2PSessionException if the I2P session cannot be created from dest
     */
    protected SAMRawSession(String dest, Properties props,
                         SAMRawReceiver recv) throws IOException, DataFormatException, I2PSessionException {
        super(dest, props);
        this.recv = recv;
    }

    /**
     * <p>Create a new SAM RAW session.
     * <p>
     * Caller MUST call start().
     *
     * @param destStream Input stream containing the destination and private keys (same format as PrivateKeyFile)
     * @param props Properties to setup the I2P session
     * @param recv Object that will receive incoming data
     * @throws I2PSessionException if the I2P session cannot be created from the
     *                             keys read out of destStream
     */
    public SAMRawSession(InputStream destStream, Properties props,
                         SAMRawReceiver recv) throws I2PSessionException {
        super(destStream, props);
        this.recv = recv;
    }

    /**
     * <p>Create a new SAM RAW session on an existing I2P session.
     *
     * @param sess the already established session to share
     * @param props unused for now
     * @param listenProtocol protocol number to accept datagrams for, 1-254 or PROTO_ANY (0)
     * @param listenPort port to accept datagrams on, 1-65535 or PORT_ANY (0)
     * @param recv Object that will receive incoming data
     * @throws I2PSessionException if the shared session cannot be attached to
     * @since 0.9.25
     */
    protected SAMRawSession(I2PSession sess, Properties props, int listenProtocol, int listenPort,
                            SAMRawReceiver recv) throws
                              I2PSessionException {
        super(sess, listenProtocol, listenPort);
        this.recv = recv;
    }

    /**
     * <p>Send bytes through a SAM RAW session.
     *
     * @param data Bytes to be sent
     * @param proto if 0, will use PROTO_DATAGRAM_RAW (18)
     *
     * @return True if the data was sent, false otherwise
     * @throws DataFormatException on unknown / bad dest
     * @throws I2PSessionException on serious error, probably session closed
     */
    public boolean sendBytes(String dest, byte[] data, int proto,
                             int fromPort, int toPort) throws DataFormatException, I2PSessionException {
        if (data.length > RAW_SIZE_MAX)
            throw new DataFormatException("Data size limit exceeded (" + data.length + ")");
        if (proto == I2PSession.PROTO_UNSPECIFIED)
            proto = I2PSession.PROTO_DATAGRAM_RAW;
        return sendBytesThroughMessageSession(dest, data, proto, fromPort, toPort);
    }

    /**
     * <p>Send bytes through a SAM RAW session.
     *
     * @since 0.9.25
     */
    public boolean sendBytes(String dest, byte[] data, int proto,
                             int fromPort, int toPort,
                             boolean sendLeaseSet, int sendTags,
                             int tagThreshold, int expiration)
                                 throws DataFormatException, I2PSessionException {
        if (data.length > RAW_SIZE_MAX)
            throw new DataFormatException("Data size limit exceeded (" + data.length + ")");
        if (proto == I2PSession.PROTO_UNSPECIFIED)
            proto = I2PSession.PROTO_DATAGRAM_RAW;
        return sendBytesThroughMessageSession(dest, data, proto, fromPort, toPort,
                                              sendLeaseSet, sendTags,tagThreshold, expiration);
    }

    /**
     * <p>Handle a received raw message from I2P.
     *
     * @param msg the raw I2P message
     * @param proto the I2CP protocol
     * @param fromPort the I2CP from port
     * @param toPort the I2CP to port
     */
    protected void messageReceived(byte[] msg, int proto, int fromPort, int toPort) {
        try {
            recv.receiveRawBytes(msg, proto, fromPort, toPort);
        } catch (IOException e) {
            _log.error("Passing raw bytes to the SAM client failed", e);
            close();
        }
    }

    /**
     * <p>Shut down the raw session.
     */
    protected void shutDown() {
        recv.stopRawReceiving();
    }
}
