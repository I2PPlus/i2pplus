package net.i2p.sam;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.Properties;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;

/**
 * <p>SAM v3 datagram session implementation.
 *
 * @since 0.9.25
 */
class SAMv3DatagramSession extends SAMDatagramSession implements Session, SAMDatagramReceiver {

    /** <p>The handler that created this session. */
    private final SAMv3Handler handler;
    /** <p>The UDP server the session is registered with. */
    private final SAMv3DatagramServer server;
    /** <p>Name the client gave this session. */
    private final String nick;
    /** <p>Where the client's datagrams come from. */
    private final SocketAddress clientAddress;

    /**
     * <p>Get the session nickname.
     *
     * @return the nickname this session is registered under with the SAM v3 handler
     */
    public String getNick() {
        return nick;
    }

    /**
     * <p>Build a DatagramSession according to informations registered
     * with the given nickname
     * <p>
     * Caller MUST call start().
     *
     * @param nick nickname of the session
     * @param dgServer the datagram server that dispatches datagrams to this session
     * @param version datagram version 1/2/3
     * @throws IOException declared on this constructor, but not raised by the body
     * @throws DataFormatException likewise declared, but not raised by the body
     * @throws I2PSessionException if the session registered under nick cannot
     * be rebuilt from the record's destination
     * @throws SAMException if the nickname is no longer registered
     */
    public SAMv3DatagramSession(String nick, SAMv3DatagramServer dgServer, int version)
            throws IOException, DataFormatException, I2PSessionException, SAMException {
        this(getRec(nick), nick, dgServer, version);
    }

    /**
     * <p>Builds a DatagramSession from a record already looked up, so the
     * destination, the properties and the handler all come from one registration.
     * <p>
     * The nickname used to be looked up three times - twice for the superclass
     * arguments, once again for the handler - so a session destroyed and re-created
     * under the same nickname in between built this session out of one record's
     * destination and another's properties, and a record that only disappeared
     * between the second and third read threw a NullPointerException out of a
     * constructor that declares checked failures.
     * <p>
     * Caller MUST call start().
     *
     * @param rec the registered session record to build from
     * @param nick nickname of the session
     * @param dgServer the datagram server that dispatches datagrams to this session
     * @param version datagram version 1/2/3
     * @throws IOException declared on this constructor, but not raised by the body
     * @throws DataFormatException likewise declared, but not raised by the body
     * @throws I2PSessionException if the session cannot be rebuilt from the record's destination
     */
    private SAMv3DatagramSession(SessionRecord rec, String nick,
                                 SAMv3DatagramServer dgServer, int version)
            throws IOException, DataFormatException, I2PSessionException {
        super(rec.getDest(), rec.getProps(),
              null, // to be replaced by this
              version
              );
        this.nick = nick;
        this.recv = this; // replacement
        this.server = dgServer;

        this.handler = rec.getHandler();

        Properties props = rec.getProps();
        clientAddress = SAMv3RawSession.getSocketAddress(props, handler);
    }

    /**
     * <p>Look up the registered session record for the given nickname,
     * throwing if it has already disappeared.
     * <p>
     * Package-visible for testing.
     *
     * @param nick the nickname the session was registered under
     * @return the registered session record, never null because a missing one is
     *         thrown rather than returned
     * @throws SAMException if the nickname is not registered
     */
    static SessionRecord getRec(String nick) throws SAMException {
        SessionRecord rec = SAMv3Handler.sSessionsHash.get(nick);
        if (rec == null)
            throw new SAMException("Record disappeared for nickname : \"" + nick + "\"");
        return rec;
    }

    /**
     * <p>Build a Datagram Session on an existing i2p session
     * registered with the given nickname
     * <p>
     * Caller MUST call start().
     *
     * @param nick nickname of the session
     * @param props session properties read from the SESSION CREATE command
     * @param handler handler used to send DATAGRAM replies back to the client
     * @param isess the existing I2P session this datagram session runs over
     * @param listenProtocol datagram protocol number to listen for, 0 for any
     * @param listenPort local port to listen on, 0 for any
     * @param dgServer the datagram server that dispatches datagrams to this session
     * @param version datagram version 1/2/3
     * @throws IOException declared on this constructor, but not raised by the body
     * @throws DataFormatException likewise declared, but not raised by the body
     * @throws I2PSessionException declared on this constructor, but not raised
     *                             by the body
     * @since 0.9.25
     */
    public SAMv3DatagramSession(
            String nick,
            Properties props,
            SAMv3Handler handler,
            I2PSession isess,
            int listenProtocol,
            int listenPort,
            SAMv3DatagramServer dgServer,
            int version)
            throws IOException, DataFormatException, I2PSessionException {
        super(isess, props, listenProtocol, listenPort, null, version); // to be replaced by this
        this.nick = nick;
        this.recv = this; // replacement
        this.server = dgServer;
        this.handler = handler;
        clientAddress = SAMv3RawSession.getSocketAddress(props, handler);
    }

    /**
     * <p>Receive a datagram from I2P and forward to the SAM client.
     *
     * @param sender the destination that sent the datagram
     * @param data the datagram payload
     * @param proto the I2CP protocol
     * @param fromPort the I2CP from port
     * @param toPort the I2CP to port
     * @throws IOException if forwarding to the client fails
     */
    public void receiveDatagramBytes(Destination sender, byte[] data, int proto, int fromPort, int toPort)
            throws IOException {
        if (this.clientAddress == null) {
            this.handler.receiveDatagramBytes(sender, data, proto, fromPort, toPort);
        } else {
            receiveDatagramBytes(sender.toBase64(), data, proto, fromPort, toPort);
        }
    }

    /**
     * <p>Receive a datagram from I2P and forward to the SAM client, for DG3, where
     * the sender is only known by hash.
     *
     * @param sender hash of the destination that sent the datagram
     * @param data the datagram payload
     * @param proto the I2CP protocol
     * @param fromPort the I2CP from port
     * @param toPort the I2CP to port
     * @throws IOException if forwarding to the client fails
     * @since 0.9.72+
     */
    public void receiveDatagramBytes(Hash sender, byte[] data, int proto, int fromPort, int toPort)
            throws IOException {
        if (this.clientAddress == null) {
            this.handler.receiveDatagramBytes(sender, data, proto, fromPort, toPort);
        } else {
            receiveDatagramBytes(sender.toBase64(), data, proto, fromPort, toPort);
        }
    }

    /**
     * <p>Writes one DATAGRAM REPLY to the UDP client: the sender, as base64 for
     * DG1/DG2 or base32 for DG3, then the ports, then the payload.
     *
     * @param sender the sender, already encoded for the wire
     * @param data the datagram payload
     * @param proto the I2CP protocol
     * @param fromPort the I2CP from port
     * @param toPort the I2CP to port
     * @throws IOException if forwarding to the client fails
     * @since 0.9.72+ split out from the two methods above
     */
    private void receiveDatagramBytes(String sender, byte[] data, int proto, int fromPort, int toPort)
            throws IOException {
        StringBuilder buf = new StringBuilder(600);
        buf.append(sender);
        if ((handler.verMajor == 3 && handler.verMinor >= 2) || handler.verMajor > 3) {
            buf.append(" FROM_PORT=").append(fromPort).append(" TO_PORT=").append(toPort);
        }
        buf.append('\n');
        String msg = buf.toString();
        ByteBuffer msgBuf = ByteBuffer.allocate(msg.length() + data.length);
        msgBuf.put(DataHelper.getASCII(msg));
        msgBuf.put(data);
        msgBuf.flip();
        this.server.send(this.clientAddress, msgBuf);
    }

    /**
     * <p>Stop receiving datagrams.
     */
    public void stopDatagramReceiving() { /* no-op */ }
}
