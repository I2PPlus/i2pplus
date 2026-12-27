package net.i2p.i2ptunnel;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.RejectedExecutionException;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.crypto.SHA256Generator;
import net.i2p.data.Base32;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.EventDispatcher;
import net.i2p.util.Log;

import java.nio.charset.StandardCharsets;
/**
 * <p>IRC server tunnel that filters registration to pass client destination hash as hostname.
 * <p>
 * Enables IRC servers to track users across nick changes. Requires IRC daemon
 * to use client-provided hostname rather than IP. Many IRCds ignore
 * hostname in USER message (easily spoofed) unless from another server.
 * May require IRCd configuration; not configurable in unrealircd/ngircd.
 * <p>
 * Destination mangling options (in i2ptunnel custom options):
 * <pre>
 *   ircserver.method unset:     Defaults to user method
 *   ircserver.method=user:       Use described method
 *   ircserver.method=webirc:     Use WEBIRC protocol
 *   ircserver.cloakKey unset:    Random persistent cloaking (default)
 *   ircserver.cloakKey=pass:     Consistent cloaking via passphrase hash
 *   ircserver.webircPassword=pw:  WEBIRC protocol password
 *   ircserver.webircSpoofIP=IP:   Spoofed IP for WEBIRC
 *   ircserver.fakeHostname=%f.b32.i2p: Fake hostname (%f=full B32, %c=cloaked)
 * </pre>
 * Note: No quotes/spaces in passphrase for GUI compatibility.
 * No outbound filtering.
 */
public class I2PTunnelIRCServer extends I2PTunnelServer implements Runnable {
    /** <p>The key used to cloak the client addresses. */
    private final byte[] cloakKey; // 32 bytes of stuff to scramble the dest with
    /** <p>The hostname sent to the IRC server. */
    private final String hostname;
    /** <p>The webirc method name, if any. */
    private final String method;
    /** <p>The webirc password, if any. */
    private final String webircPassword;
    /** <p>The IP the webirc handshake spoofs. */
    private final String webircSpoofIP;

    /** <p>Config key for the registration method, {@code user} (default) or {@code webirc}. */
    public static final String PROP_METHOD="ircserver.method";
    /** <p>Default for {@link #PROP_METHOD}, selecting the USER-based hostname mangling. */
    public static final String PROP_METHOD_DEFAULT="user";
    /** <p>Config key for the cloak passphrase, where unset means random persistent cloaking. */
    public static final String PROP_CLOAK="ircserver.cloakKey";
    /** <p>Config key for the password sent in the WEBIRC handshake, with no quotes or spaces. */
    public static final String PROP_WEBIRC_PASSWORD="ircserver.webircPassword";
    /** <p>Config key for the IP address spoofed in the WEBIRC handshake. */
    public static final String PROP_WEBIRC_SPOOF_IP="ircserver.webircSpoofIP";
    /** <p>Default for {@link #PROP_WEBIRC_SPOOF_IP}, the loopback address. */
    public static final String PROP_WEBIRC_SPOOF_IP_DEFAULT="127.0.0.1";
    /** <p>Config key for the fake hostname template, where {@code %f} is the full B32 destination. */
    public static final String PROP_HOSTNAME="ircserver.fakeHostname";
    /** <p>Default for {@link #PROP_HOSTNAME}, the full B32 destination as a hostname. */
    public static final String PROP_HOSTNAME_DEFAULT="%f.b32.i2p";
    /** <p>Time allowed for one line of the server greeting. */
    private static final long HEADER_TIMEOUT = (long) 30*1000;
    /** <p>Total time allowed for the server greeting. */
    private static final long TOTAL_HEADER_TIMEOUT = 2 * HEADER_TIMEOUT;
    /** <p>Longest IRC line accepted. */
    private static final int MAX_LINE_LENGTH = 1024;
    /** <p>Default idle time before the drop, the client should time out first. */
    private static final long DEFAULT_IRC_READ_TIMEOUT = 10 * (long) 60 * 1000;

    /** <p>Error line sent when the destination is unavailable. */
    private final static String ERR_UNAVAILABLE =
        ":ircserver.i2p 499 you :" +
         "This I2P IRC server is unavailable. It may be down or undergoing maintenance. " +
         "Please try again later." +
         "\r\n";

    /** <p>Error line sent when the registration fails. */
    private final static String ERR_REGISTRATION =
        ":ircserver.i2p 499 you :" +
         "Bad registration." +
         "\r\n";

    /** <p>Error line sent when the connection times out. */
    private final static String ERR_TIMEOUT =
        ":ircserver.i2p 499 you :" +
         "Timeout registering." +
         "\r\n";

    /** <p>Error line sent when the connection closes early. */
    private final static String ERR_EOF =
        ":ircserver.i2p 499 you :" +
         "EOF while registering." +
         "\r\n";

    /** <p>IRC protocol options stripped from the client's request. */
    private static final String[] BAD_PROTOCOLS = {
        "GET ", "HEAD ", "POST ", "GNUTELLA CONNECT", "\023BitTorrent protocol"
    };


    /**
     * <p>Construct an IRC client tunnel server.
     * <p>The cloak key is generated on first use from a random 32 bytes when no
     * passphrase is configured. The options supply the WEBIRC and cloaking
     * settings, and the configuration must be valid to contact the router.
     *
     * @param host the IRC server to connect to on the far side of the tunnel
     * @param port the port on that server to connect to
     * @param privkey the file holding this tunnel's private key, or null if the
     *                destination comes from elsewhere
     * @param privkeyname the name to show for the key in the console and logs
     * @param l the logging implementation shared with the owning I2PTunnel
     * @param notifyThis dispatcher told about connection events for this client
     * @param tunnel the I2PTunnel this IRC client tunnel server belongs to,
     *               supplying the context, client options and host
     * @throws IllegalArgumentException if the I2PTunnel does not contain
     *                                  usable I2CP configuration, or the key
     *                                  file cannot be read
     */

    public I2PTunnelIRCServer(InetAddress host, int port, File privkey, String privkeyname, Logging l, EventDispatcher notifyThis, I2PTunnel tunnel) {
        super(host, port, privkey, privkeyname, l, notifyThis, tunnel);

        // generate a random 32 bytes, or the hash of the passphrase

        // get the properties of this server-tunnel
        Properties opts = tunnel.getClientOptions();

        // get method of host faking
        this.method = opts.getProperty(PROP_METHOD, PROP_METHOD_DEFAULT);
        assert this.method != null;

        // get the password for the webirc method
        this.webircPassword = opts.getProperty(PROP_WEBIRC_PASSWORD);

        // get the spoof IP for the webirc method
        this.webircSpoofIP = opts.getProperty(PROP_WEBIRC_SPOOF_IP, PROP_WEBIRC_SPOOF_IP_DEFAULT);

        // get the cloaking passphrase
        String passphrase = opts.getProperty(PROP_CLOAK);
        if (passphrase == null) {
            this.cloakKey = new byte[Hash.HASH_LENGTH];
            tunnel.getContext().random().nextBytes(this.cloakKey);
        } else {
            this.cloakKey = SHA256Generator.getInstance().calculateHash(DataHelper.getUTF8(passphrase.trim())).getData();
        }

        // get the fake hostmask to use
        this.hostname = opts.getProperty(PROP_HOSTNAME, PROP_HOSTNAME_DEFAULT);
        readTimeout = DEFAULT_IRC_READ_TIMEOUT;
    }

    /**
     * <p>Register one incoming IRC client connection, blocking until it closes.
     *
     * @param socket the accepted connection from a local IRC client
     */
    @Override
    protected void blockingHandle(I2PSocket socket) {
        if (_log.shouldInfo())
            _log.info("Incoming connection to " + toString() + " (port " + socket.getLocalPort() + ")" +
                      "\n* From: [" + socket.getPeerDestination().calculateHash().toShortBase32() + "]" +
                      " port " + socket.getPort());
        try {
            String modifiedRegistration;
            if(!this.method.equals("webirc")) {
                // The headers _should_ be in the first packet, but
                // may not be, depending on the client-side options
                modifiedRegistration = filterRegistration(socket, cloakDest(socket.getPeerDestination()));
                socket.setReadTimeout(readTimeout);
            } else {
                StringBuilder buf = new StringBuilder("WEBIRC ");
                buf.append(this.webircPassword);
                buf.append(" cgiirc ");
                buf.append(cloakDest(socket.getPeerDestination()));
                buf.append(' ');
                buf.append(this.webircSpoofIP);
                buf.append("\r\n");
                modifiedRegistration = buf.toString();
            }
            Socket s = getSocket(socket.getPeerDestination().calculateHash(), socket.getLocalPort());
            I2PTunnelRunner runner = new I2PTunnelRunner(s, socket, slock, null, DataHelper.getUTF8(modifiedRegistration),
                                           null, (I2PTunnelRunner.FailCallback) null);
            // run in the client pool
            runner.setExecutor(_clientExecutor);
            try {
                _clientExecutor.execute(runner);
            } catch (RejectedExecutionException ree) {
                // pool saturated - close so the IRC client can retry rather than hang
                if (_log.shouldWarn())
                    _log.warn("IRC client pool saturated -> Closing connection");
                // also close the raw TCP socket opened above - the runner never ran
                try {s.close();} catch (IOException ioe) { /* ignored */ }
                try {socket.close();} catch (IOException ioe) { /* ignored */ }
                return;
            }
        } catch (RegistrationException ex) {
            try {
                // Send a response so the user doesn't just see a disconnect
                // and blame his router or the network.
                socket.getOutputStream().write(ERR_REGISTRATION.getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException ioe) { /* ignored */ } finally {
                 try { socket.close(); } catch (IOException ioe) { /* ignored */ }
            }
            if (_log.shouldWarn())
                _log.warn("IRC registration was not usable -> Sending an error and closing" +
                          Log.errorWords(ex));
        } catch (EOFException ex) {
            try {
                // Send a response so the user doesn't just see a disconnect
                // and blame his router or the network.
                socket.getOutputStream().write(ERR_EOF.getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException ioe) { /* ignored */ } finally {
                 try { socket.close(); } catch (IOException ioe) { /* ignored */ }
            }
            if (_log.shouldWarn())
                _log.warn("IRC client hung up during registration -> Sending an error and closing");
        } catch (SocketTimeoutException ex) {
            try {
                // Send a response so the user doesn't just see a disconnect
                // and blame his router or the network.
                socket.getOutputStream().write(ERR_TIMEOUT.getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException ioe) { /* ignored */ } finally {
                 try { socket.close(); } catch (IOException ioe) { /* ignored */ }
            }
            if (_log.shouldWarn())
                _log.warn("IRC registration read timed out -> Sending an error and closing");
        } catch (SocketException ex) {
            try {
                // Send a response so the user doesn't just see a disconnect
                // and blame his router or the network.
                socket.getOutputStream().write(ERR_UNAVAILABLE.getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException ioe) { /* ignored */ }
            try {
                socket.close();
            } catch (IOException ioe) { /* ignored */ }
            if (_log.shouldError())
                _log.error("Connecting to the IRC server failed -> Telling the client and closing" +
                           "\n* Server: " + remoteHost + ':' + remotePort, ex);
        } catch (IOException ex) {
            try {
                socket.reset();
            } catch (IOException ioe) { /* ignored */ }
            if (_log.shouldWarn())
                _log.warn("Reading the IRC registration failed -> Resetting the connection" +
                          Log.errorWords(ex));
        } catch (OutOfMemoryError oom) {
            try {
                socket.reset();
            } catch (IOException ioe) { /* ignored */ }
            if (_log.shouldError())
                _log.error("Out of memory in the IRC tunnel -> Dropping the connection", oom);
        }
    }

    /**
     * <p>(Optionally) append 32 bytes of crap to the destination then return
     * the first few characters of the hash of the whole thing, + ".i2p".
     * Or do we want the full hash if the ircd is going to use this for
     * nickserv auto-login? Or even Base32 if it will be used in a
     * case-insensitive manner?
     *
     * @param d the destination to cloak
     * @return the hostname template with %f replaced by the destination hash
     *         prefix and %c by the cloaked hash prefix
     */
    private String cloakDest(Destination d) {
        String hf;
        String hc;

        byte[] b = new byte[d.size() + this.cloakKey.length];
        // src, srcPos, dest, destPos, len — the destination bytes and the cloak
        // key go INTO the hash buffer; the old argument order copied the fresh
        // zeros out of it instead, hashing 48 zero bytes for every destination
        // and overwriting cloakKey with zeros.
        System.arraycopy(d.toByteArray(), 0, b, 0, d.size());
        System.arraycopy(this.cloakKey, 0, b, d.size(), this.cloakKey.length);
        hc = Base32.encode(SHA256Generator.getInstance().calculateHash(b).getData());

        hf = Base32.encode(d.calculateHash().getData());

        return this.hostname.replace("%f", hf).replace("%c", hc);
    }

    /**
     * <p>Keep reading until we see USER or SERVER.
     * This modifies the socket readTimeout, caller must save and restore.
     *
     * @param socket the client socket to read the registration lines from
     * @param newHostname the cloaked .i2p hostname substituted into the USER line
     * @return the rewritten registration lines ending at the USER or SERVER line
     * @throws SocketTimeoutException if timeout is reached before newline
     * @throws EOFException if EOF is reached before newline
     * @throws RegistrationException if line too long
     * @throws IOException on other errors in the underlying stream
     */
    private static String filterRegistration(I2PSocket socket, String newHostname) throws IOException {
        StringBuilder buf = new StringBuilder(128);
        int lineCount = 0;

        // slowloris / darkloris
        long expire = System.currentTimeMillis() + TOTAL_HEADER_TIMEOUT;
        while (true) {
            String s = readLine(socket, expire - System.currentTimeMillis());
            if (s == null)
                throw new EOFException("EOF reached before the end of the headers");
            if (lineCount == 0) {
                for (int i = 0; i < BAD_PROTOCOLS.length; i++) {
                    if (s.startsWith(BAD_PROTOCOLS[i]))
                        throw new RegistrationException("Bad protocol " + BAD_PROTOCOLS[i]);
                }
            }
            if (++lineCount > 10)
                throw new RegistrationException("Too many lines before USER or SERVER, giving up");
            if (System.currentTimeMillis() > expire)
                throw new SocketTimeoutException("Headers took too long");
            s = s.trim();
            String[] field = DataHelper.split(s, " ", 5);
            String command;
            int idx=0;

            try {
                if (field[0].charAt(0) == ':')
                    idx++;
                command = field[idx++].toUpperCase(Locale.US);
            } catch (IndexOutOfBoundsException ioobe) {
                throw new RegistrationException("Dropping defective message: [" + s + ']');
            }

            if ("USER".equals(command)) {
                if (field.length < idx + 4)
                    throw new RegistrationException("Too few parameters in USER message: " + s);
                // USER zzz1 hostname localhost :zzz
                //  =>
                // USER zzz1 abcd1234.i2p localhost :zzz
                // this whole class is for these two lines...
                buf.append("USER ").append(field[idx]).append(' ').append(newHostname);
                buf.append(' ');
                buf.append(field[idx+2]).append(' ').append(field[idx+3]).append("\r\n");
                break;
            }
            buf.append(s).append("\r\n");
            if ("SERVER".equals(command))
                break;
        }
        return buf.toString();
    }

    /**
     * <p>Read a line terminated by newline, with a total read timeout.
     * <p>
     * Warning - strips \n but not \r
     * Warning - 1KB line length limit (MAX_LINE_LENGTH) as of 0.7.13, @throws IOException if exceeded
     * Warning - not UTF-8.
     *
     * @param socket the socket to read one line from
     * @param timeout throws SocketTimeoutException immediately if zero or negative
     * @return the line without the terminating newline, carriage returns kept
     * @throws SocketTimeoutException if timeout is reached before newline
     * @throws EOFException if EOF is reached before newline
     * @throws RegistrationException if line too long
     * @throws IOException on other errors in the underlying stream
     * @since 0.9.19 modified from {@link DataHelper} and I2PTunnelHTTPServer
     */
    private static String readLine(I2PSocket socket, long timeout) throws IOException {
        StringBuilder buf = new StringBuilder(128);
        if (timeout <= 0)
            throw new SocketTimeoutException();
        long expires = System.currentTimeMillis() + timeout;
        InputStream in = socket.getInputStream();
        int c;
        int i = 0;
        socket.setReadTimeout(timeout);
        while ( (c = in.read()) != -1) {
            if (++i > MAX_LINE_LENGTH)
                throw new RegistrationException("Line too long - max " + MAX_LINE_LENGTH);
            if (c == '\n')
                break;
            long newTimeout = expires - System.currentTimeMillis();
            if (newTimeout <= 0)
                throw new SocketTimeoutException();
            buf.append((char)c);
            if (newTimeout != timeout) {
                timeout = newTimeout;
                socket.setReadTimeout(timeout);
            }
        }
        if (c == -1) {
            if (System.currentTimeMillis() >= expires)
                throw new SocketTimeoutException();
            else
                throw new EOFException();
        }
        return buf.toString();
    }

    /**
     * <p>
     * Thrown when a client's registration sequence is unacceptable and the connection is dropped.
     *
     * @since 0.9.19
     */
    private static class RegistrationException extends IOException {
        /**
         * <p>Builds the exception with a message.
         *
         * @param s the message for the client
         */
        public RegistrationException(String s) {
            super(s);
        }
    }
}
