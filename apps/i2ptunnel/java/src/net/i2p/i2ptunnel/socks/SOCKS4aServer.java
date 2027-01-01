// License: GPLv2+ with I2PTunnel exception. See I2PTunnel.java and docs/LICENSES.md
package net.i2p.i2ptunnel.socks;

import static net.i2p.socks.SOCKS4Constants.*;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.app.Outproxy;
import net.i2p.client.naming.NamingService;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.I2PTunnelHTTPClientBase;
import net.i2p.socks.SOCKSException;
import net.i2p.util.HexDump;

/**
 * <p>SOCKS4a server implementation for handling SOCKS version 4/4a connections.
 * <p>
 * This class processes SOCKS4a protocol requests, supporting both IPv4 addresses
 * and domain name resolution (the "4a" extension). It validates requests,
 * maps IP addresses to domain names when configured, and forwards connections
 * to I2P destinations or outproxies.
 * <p>
 * Handles CONNECT commands, rejects unsupported BIND commands, and provides
 * proper error responses. The server integrates with I2P naming service
 * for destination resolution and supports security restrictions on localhost access.
 */
class SOCKS4aServer extends SOCKSServer {

    /** <p>Longest hostname a request may carry. */
    private static final int MAX_STRING_LEN = 1024;

    /** <p>True once the tunnel setup has finished. */
    private boolean setupCompleted;

    /** <p>Sticky proxy cache: host -&gt; selected proxy. */
    private final ConcurrentHashMap<String, String> _proxyCache = new ConcurrentHashMap<>();

    /**
     * <p>Create a SOCKS4a server that communicates with the client using
     * the specified socket.  This method should not be invoked
     * directly: new SOCKS4aServer objects should be created by using
     * {@link net.i2p.i2ptunnel.socks.SOCKSServerFactory#createSOCKSServer(net.i2p.I2PAppContext, java.net.Socket, java.util.Properties)}.
     * It is assumed that the
     * SOCKS VER field has been stripped from the input stream of the
     * client socket.
     *
     * @param ctx application context, passed to the SOCKSServer superclass
     * @param clientSock the already-connected client socket, whose input stream
     * has had its VER field stripped
     * @param props non-null
     */
    public SOCKS4aServer(I2PAppContext ctx, Socket clientSock, Properties props) {
        super(ctx, clientSock, props);
    }

    public Socket getClientSocket() throws SOCKSException {
        setupServer();
        return clientSock;
    }

    protected void setupServer() throws SOCKSException {
        if (setupCompleted) { return; }

        DataInputStream in;
        DataOutputStream out;
        try {
            in = new DataInputStream(clientSock.getInputStream());
            out = new DataOutputStream(clientSock.getOutputStream());

            manageRequest(in, out);
        } catch (IOException e) {
            throw new SOCKSException("Connection error", e);
        }

        setupCompleted = true;
    }

    /**
     * <p>SOCKS4a request management.  This method assumes that all the
     * stuff preceding or enveloping the actual request
     * has been stripped out of the input/output streams.
     *
     * @param in the client input stream, positioned at the request command byte
     * @param out the client output stream for the failure reply
     * @throws IOException if a stream read or write fails, or if the request has
     *                     an unsupported command or an invalid port number
     */
    private void manageRequest(DataInputStream in, DataOutputStream out) throws IOException {

        int command = in.readByte() & 0xff;
        switch (command) {
        case Command.CONNECT:
            break;
        case Command.BIND:
            if (_log.shouldDebug())
                _log.debug("BIND command not supported -> Replying CONNECTION_REFUSED");
            sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
            throw new SOCKSException("BIND command not supported");
        default:
            if (_log.shouldDebug())
                _log.debug("Unknown command in request (" + Integer.toHexString(command) + ")");
            sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
            throw new SOCKSException("Invalid command in request");
        }

        connPort = in.readUnsignedShort();
        if (connPort == 0) {
            if (_log.shouldDebug())
                _log.debug("SOCKS request named TCP port 0 -> Refusing the connection");
            sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
            throw new SOCKSException("Invalid port number in request");
        }

        byte[] addrBytes = new byte[4];
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 4; ++i) {
            int octet = in.readByte() & 0xff;
            addrBytes[i] = (byte) octet;
            builder.append(Integer.toString(octet));
            if (i != 3) {
                builder.append(".");
            }
        }
        connHostName = builder.toString();

        // SOCKS4a signals a domain name follows with 0.0.0.x; a literal
        // address means the client resolved the name locally.
        boolean literalAddress = !connHostName.startsWith("0.0.0.");
        if (literalAddress) {
            InetAddress addr;
            try {
                addr = InetAddress.getByAddress(addrBytes);
            } catch (UnknownHostException e) {
                addr = null;
            }
            if (addr != null && !addr.isLoopbackAddress() &&
                !addr.isSiteLocalAddress() && !addr.isLinkLocalAddress()) {
                if (_log.shouldWarn())
                    _log.warn("IPV4 address type in request: " + connHostName + ". Is your client secure?");
            }
        }

        // Check if the requested IP should be mapped to a domain name
        String mappedDomainName = getMappedDomainNameForIP(connHostName);
        if (mappedDomainName != null) {
            if (_log.shouldDebug())
                _log.debug("IPV4 address " + connHostName + " was mapped to domain name " + mappedDomainName);
            connHostName = mappedDomainName;
        }

        // discard user name
        readString(in);

        // SOCKS 4a
        if (connHostName.startsWith("0.0.0.") && !connHostName.equals("0.0.0.0"))
            connHostName = readString(in);
    }

    /**
     * <p>Reads a NUL-terminated string from the request.
     *
     * @param in the stream to read
     * @return the string read, without the terminator
     * @throws IOException if the stream ends early
     */
    private static String readString(DataInputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(16);
        int i = 0;
        char c;
        while ((c = (char) (in.readByte() & 0xff)) != 0) {
            if (i++ >= MAX_STRING_LEN)
                throw new IOException("String too long");
            sb.append(c);
        }
        return sb.toString();
    }

    protected void confirmConnection() throws SOCKSException {
        DataOutputStream out;
        try {
            out = new DataOutputStream(clientSock.getOutputStream());

            sendRequestReply(Reply.SUCCEEDED, InetAddress.getByName("127.0.0.1"), 1, out);
        } catch (IOException e) {
            throw new SOCKSException("Connection error", e);
        }
    }

    /**
     * <p>Send the specified reply to a request of the client.  The reply
     * carries the given IPv4 address and port.
     *
     * @param replyCode the Reply constant to send
     * @param inetAddr the IPv4 address to report in the reply
     * @param bindPort the port to report in the reply, 0-65535
     * @param out the client output stream
     * @throws IOException if the write to the client fails
     */
    private void sendRequestReply(int replyCode, InetAddress inetAddr,
                                  int bindPort, DataOutputStream out) throws IOException {
        ByteArrayOutputStream reps = new ByteArrayOutputStream();
        DataOutputStream dreps = new DataOutputStream(reps);

        // Reserved byte, should be 0x00
        dreps.write(0x00);
        dreps.write(replyCode);
        dreps.writeShort(bindPort);
        dreps.write(inetAddr.getAddress());

        byte[] reply = reps.toByteArray();

        if (_log.shouldDebug()) {
            _log.debug("Sending request reply:\n" + HexDump.dump(reply));
        }

        out.write(reply);
    }

    /**
     * <p>Get an I2PSocket for sending/receiving 8-bit clean data
     * to/from the destination of the SOCKS connection.
     *
     * @return an I2PSocket connected with the destination
     */
    @Override
    public I2PSocket getDestinationI2PSocket(I2PSOCKSTunnel t) throws SOCKSException {
        setupServer();

        if (connHostName == null) {
            _log.error("Destination hostname not set -> Failing the SOCKS request");
            throw new SOCKSException("BUG! See the logs!");
        }
        if (connPort == 0) {
            _log.error("Destination port not set -> Failing the SOCKS request");
            throw new SOCKSException("BUG! See the logs!");
        }

        DataOutputStream out; // for errors
        try {
            out = new DataOutputStream(clientSock.getOutputStream());
        } catch (IOException e) {
            throw new SOCKSException("Connection error", e);
        }

        I2PSocket destSock = null;

        try {
            String hostLowerCase = connHostName.toLowerCase(Locale.US);
            if (NamingService.isI2PHost(hostLowerCase)) {
                Destination dest = _context.namingService().lookup(connHostName);
                if (dest == null) {
                    try {
                        sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
                    } catch (IOException ioe) { /* ignored */ }
                    throw new SOCKSException("Host not found");
                }
                if (_log.shouldDebug())
                    _log.debug("Connecting to " + logSafe(connHostName));
                Properties overrides = new Properties();
                I2PSocketOptions sktOpts = t.buildOptions(overrides);
                sktOpts.setPort(connPort);
                destSock = t.createI2PSocket(dest, sktOpts);
            } else if (I2PTunnelHTTPClientBase.isBlockedLocalAddress(connHostName)) {
                String err = "No local or private accesses allowed through the Socks Proxy: " +
                             logSafe(connHostName);
                _log.error(err);
                try {
                    sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
                } catch (IOException ioe) { /* ignored */ }
                throw new SOCKSException(err);
          } else {
                Outproxy outproxy = getOutproxyPlugin();
                if (outproxy != null) {
                    try {
                        destSock = new SocketWrapper(outproxy.connect(connHostName, connPort));
                    } catch (IOException ioe) {
                        try {
                            sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
                        } catch (IOException ioe2) { /* ignored */ }
                        throw new SOCKSException("connect failed via outproxy plugin", ioe);
                    }
                } else {
                    List<String> proxies = t.getProxies(connPort);
                    if (proxies == null || proxies.isEmpty()) {
                        String err = "No outproxy configured for port " + connPort +
                                     " and no default configured either - host: " + logSafe(connHostName);
                        _log.error(err);
                        try {
                            sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
                        } catch (IOException ioe) { /* ignored */ }
                        throw new SOCKSException(err);
                    }
                    String proxy = selectProxy(proxies, connHostName);
                    if (_log.shouldDebug())
                        _log.debug("Connecting to port " + connPort + " proxy " + proxy + " for " + logSafe(connHostName));
                    try {
                        destSock = outproxyConnect(t, proxy);
                    } catch (SOCKSException se) {
                        _proxyCache.remove(connHostName);
                        try {
                            sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
                        } catch (IOException ioe) { /* ignored */ }
                        throw se;
                    }
                }
            }
            confirmConnection();
            if (_log.shouldDebug())
                _log.debug("Connection confirmed - exchanging data");
        } catch (DataFormatException e) {
            closeDestSocket(destSock);
            try {
                sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
            } catch (IOException ioe) { /* ignored */ }
            throw new SOCKSException("Error in destination format: " + e.getMessage());
        } catch (IOException e) {
            // confirmConnection() throws SOCKSException (an IOException) after
            // the destination socket is already open — a local client that died
            // between handshake and success reply must not leave it connected.
            closeDestSocket(destSock);
            try {
                sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
            } catch (IOException ioe) { /* ignored */ }
            throw new SOCKSException("Error connecting: " + e.getMessage());
        } catch (I2PException e) {
            closeDestSocket(destSock);
            try {
                sendRequestReply(Reply.CONNECTION_REFUSED, InetAddress.getByName("127.0.0.1"), 0, out);
            } catch (IOException ioe) { /* ignored */ }
            throw new SOCKSException("Error connecting: " + e.getMessage());
        }

        return destSock;
    }

    /**
     * <p>Close a destination I2P socket left open when the SOCKS handshake fails
     * after connecting, so a dead local client cannot accumulate idle streams.
     *
     * @param destSock the socket to close, null is ignored
     */
    private static void closeDestSocket(I2PSocket destSock) {
        if (destSock != null) {
            try {destSock.close();}
            catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Select a proxy, preferring a cached one for the same host.
     *
     * @param proxies the configured proxy destinations, non-empty
     * @param host the destination host whose earlier choice is reused if
     *             it is still in the list
     * @return the proxy to use: the cached one for this host if still
     *         listed, otherwise a random pick that is then cached
     */
    private String selectProxy(List<String> proxies, String host) {
        if (proxies.size() == 1) return proxies.get(0);
        String cached = _proxyCache.get(host);
        if (cached != null && proxies.contains(cached)) return cached;
        String picked = proxies.get(_context.random().nextInt(proxies.size()));
        _proxyCache.put(host, picked);
        return picked;
    }
}
