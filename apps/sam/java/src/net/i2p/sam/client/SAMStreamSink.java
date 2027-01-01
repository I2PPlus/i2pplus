package net.i2p.sam.client;

import gnu.getopt.Getopt;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import net.i2p.I2PAppContext;
import net.i2p.data.Base32;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.I2PAppThread;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.Log;
import net.i2p.util.VersionComparator;

import java.nio.charset.StandardCharsets;
/**
 * <p>Swiss army knife tester.
 * Saves our transient b64 destination to myKeyFile where SAMStreamSend can get it.
 * Saves received data to a file (in sinkDir).
 * <p>
 * Usage: SAMStreamSink [options] myKeyFile sinkDir
 * <p>
 * See apps/sam/doc/README-test.txt for info on test setup.
 * Receives data in one of 7 modes.
 * Optionally uses SSL.
 * Configurable SAM client version.
 *
 */
public class SAMStreamSink {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the SAM client. */
    private final Log _log;
    /** <p>Host of the SAM bridge. */
    private final String _samHost;
    /** <p>Port of the SAM bridge. */
    private final String _samPort;
    /** <p>File holding our destination. */
    private final String _destFile;
    /** <p>Directory the received files are written to. */
    private final String _sinkDir;
    /** <p>Extra connection options from the command line. */
    private String _conOptions;
    /** <p>Reader for the SAM session replies. */
    private SAMReader _reader;
    /** <p>Reader for the second master session stream. */
    private SAMReader _reader2;
    /** <p>Whether SAM version 3 is used. */
    private boolean _isV3;
    /** <p>Whether SAM version 3.2 or later is used. */
    private boolean _isV32;
    /** <p>Session id used with SAM version 3. */
    private String _v3ID;
    /** <p>Connection id (Integer) to peer (Flooder). */
    private final Map<String, Sink> _remotePeers;
    /** <p>Factory for the SSL bridge connections. */
    private static I2PSSLSocketFactory sslSocketFactory;

    /** <p>Mode number for stream receive. */
    private static final int STREAM=0;
    /** <p>Mode number for datagram receive. */
    private static final int DG=1;
    /** <p>Mode number for version 1 datagram receive. */
    private static final int V1DG=2;
    /** <p>Mode number for raw receive. */
    private static final int RAW=3;
    /** <p>Mode number for version 1 raw receive. */
    private static final int V1RAW=4;
    /** <p>Mode number for raw receive with headers. */
    private static final int RAWHDR = 5;
    /** <p>Mode number for stream forwarding. */
    private static final int FORWARD = 6;
    /** <p>Mode number for SSL stream forwarding. */
    private static final int FORWARDSSL=7;
    /** <p>Mode number for a master session. */
    private static final int MASTER=8;
    /** <p>The usage message printed on bad arguments. */
    private static final String USAGE = "Usage: SAMStreamSink [-s] [-m mode] [-v version] [-b samHost] [-p samPort]\n" +
                                        "                     [-o opt=val] [-u user] [-w password] myDestFile sinkDir\n" +
                                        "       modes: stream: 0; datagram: 1; v1datagram: 2;\n" +
                                        "              raw: 3; v1raw: 4; raw-with-headers: 5;\n" +
                                        "              stream-forward: 6; stream-forward-ssl: 7\n" +
                                        "              default is stream\n" +
                                        "       -s: use SSL to connect to bridge\n" +
                                        "       -x: use master session (forces -v 3.3)\n" +
                                        "       multiple -o session options are allowed";
    /** <p>Default forward port for SAM version 3. */
    private static final int V3FORWARDPORT=9998;
    /** <p>Default datagram port for SAM version 3. */
    private static final int V3DGPORT=9999;

    /**
     * <p>Command line entry point, connecting to a SAM bridge and writing streams to disk.
     * @param args the command line: getopt flags, then the destination file and sink dir
     */
    public static void main(String[] args) {
        Getopt g = new Getopt("SAM", args, "sxhb:m:p:u:v:w:");
        boolean isSSL = false;
        boolean isMaster = false;
        int mode = STREAM;
        String version = "3.3";
        String host = "127.0.0.1";
        String port = "7656";
        String user = null;
        String password = null;
        StringBuilder optsBuf = new StringBuilder("inbound.length=0 outbound.length=0");
        int c;
        while ((c = g.getopt()) != -1) {
          switch (c) {
            case 's':
                isSSL = true;
                break;

            case 'x':
                isMaster = true;
                break;

            case 'm':
                try {
                    mode = Integer.parseInt(g.getOptarg());
                } catch (NumberFormatException nfe) {
                    System.err.println(USAGE);
                    return;
                }
                if (mode < 0 || mode > FORWARDSSL) {
                    System.err.println(USAGE);
                    return;
                }
                break;

            case 'v':
                version = g.getOptarg();
                break;

            case 'b':
                host = g.getOptarg();
                break;

            case 'o':
                optsBuf.append(' ').append(g.getOptarg());
                break;

            case 'p':
                port = g.getOptarg();
                break;

            case 'u':
                user = g.getOptarg();
                break;

            case 'w':
                password = g.getOptarg();
                break;

            case 'h':
            case '?':
            case ':':
            default:
                System.err.println(USAGE);
                return;
          }  // switch
        } // while

        int startArgs = g.getOptind();
        if (args.length - startArgs != 2) {
            System.err.println(USAGE);
            return;
        }
        if (isMaster) {
            mode += MASTER;
            version = "3.3";
        }
        if ((user == null && password != null) ||
            (user != null && password == null)) {
            System.err.println("both user and password or neither");
            return;
        }
        if (user != null && password != null && VersionComparator.comp(version, "3.2") < 0) {
            System.err.println("user/password require 3.2");
            return;
        }
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        SAMStreamSink sink = new SAMStreamSink(ctx, host, port,
                                                    args[startArgs], args[startArgs + 1]);
        sink.startup(version, isSSL, mode, user, password, optsBuf.toString());
    }

    /**
     * <p>Holds the SAM bridge connection that received streams are written from.
     * @param ctx the I2P context
     * @param samHost the hostname of the SAM bridge
     * @param samPort the port of the SAM bridge
     * @param destFile the file naming our own destination
     * @param sinkDir the directory received streams are written to
     */
    public SAMStreamSink(I2PAppContext ctx, String samHost, String samPort, String destFile, String sinkDir) {
        _context = ctx;
        _log = ctx.logManager().getLog(SAMStreamSink.class);
        _samHost = samHost;
        _samPort = samPort;
        _destFile = destFile;
        _sinkDir = sinkDir;
        _conOptions = "";
        _remotePeers = new HashMap<>();
    }

    /**
     * <p>Connects to the bridge, handshakes, and starts the receiving threads.
     * @param version the SAM protocol version to handshake with, e.g. "3.3"
     * @param isSSL true to use TLS when connecting to the SAM bridge
     * @param mode the stream mode constant, optionally plus MASTER
     * @param user the bridge authentication user name, or null for none
     * @param password the bridge authentication password, or null for none
     * @param sessionOpts the comma-separated SAM session options
     */
    public void startup(String version, boolean isSSL, int mode, String user, String password, String sessionOpts) {
        if (_log.shouldDebug())
            _log.debug("Starting up");
        try {
            Socket sock = connect(isSSL);
            // codeql[java/unsafe-cert-trust] writing over the hostname-verified TLS socket from I2PSSLSocketFactory
            OutputStream out = sock.getOutputStream();
            SAMEventHandler eventHandler = new SinkEventHandler(_context, out);
            _reader = new SAMReader(_context, sock.getInputStream(), eventHandler);
            _reader.startReading();
            if (_log.shouldDebug())
                _log.debug("Reader created");
            String ourDest = handshake(out, version, true, eventHandler, mode, user, password, sessionOpts);
            if (mode >= MASTER)
                mode -= MASTER;
            if (ourDest == null)
                throw new IOException("handshake failed");
            if (_log.shouldDebug())
                _log.debug("Handshake complete.  we are " + ourDest);
            if (_isV32) {
                if (_log.shouldDebug())
                    _log.debug("Starting pinger");
                Thread t = new Pinger(out);
                t.start();
            }
            if (_isV3 && (mode == STREAM || mode == FORWARD || mode == FORWARDSSL)) {
                // test multiple acceptors, only works in 3.2
                int acceptors = (_isV32 && mode == STREAM) ? 4 : 1;
                for (int i = 0; i < acceptors; i++) {
                    Socket sock2 = connect(isSSL);
                    // codeql[java/unsafe-cert-trust] writing over the hostname-verified TLS socket from I2PSSLSocketFactory
                    out = sock2.getOutputStream();
                    eventHandler = new SinkEventHandler2(_context, sock2.getInputStream(), out);
                    _reader2 = new SAMReader(_context, sock2.getInputStream(), eventHandler);
                    _reader2.startReading();
                    if (_log.shouldDebug())
                        _log.debug("Reader " + (2 + i) + " created");
                    String ok = handshake(out, version, false, eventHandler, mode, user, password, "");
                    if (ok == null)
                        throw new IOException("handshake " + (2 + i) + " failed");
                    if (_log.shouldDebug())
                        _log.debug("Handshake " + (2 + i) + " complete.");
                }
                if (mode == FORWARD) {
                    // set up a listening ServerSocket
                    (new FwdRcvr(false, null)).start();
                } else if (mode == FORWARDSSL) {
                    // set up a listening ServerSocket
                    String scfile = SSLUtil.DEFAULT_SAMCLIENT_CONFIGFILE;
                    File file = new File(scfile);
                    Properties opts = new Properties();
                    if (file.exists())
                        DataHelper.loadProps(opts, file);
                    boolean shouldSave = SSLUtil.verifyKeyStore(opts);
                    if (shouldSave)
                        DataHelper.storeProps(opts, file);
                    (new FwdRcvr(true, opts)).start();
                }
            } else if (_isV3 && (mode == DG || mode == RAW || mode == RAWHDR)) {
                // set up a listening DatagramSocket
                (new DGRcvr(mode)).start();
            }
            writeDest(ourDest);
        } catch (IOException e) {
            _log.error("Unable to connect to SAM at " + _samHost + ":" + _samPort, e);
        }
    }

    /** <p>Receives datagram or raw messages and writes them to files. */
    private class DGRcvr extends I2PAppThread {
        /** <p>The receive mode to run. */
        private final int _mode;

        /**
         * <p>Thread receiving datagrams sent to the SAM datagram port.
         *
         * @param mode the receive mode, DG or RAWHDR
         */
        public DGRcvr(int mode) {
            super("SAMDRX");
            _mode = mode;
        }

        /**
         * <p>Receives datagrams and writes them to the first active sink.
         */
        public void run() {
            DatagramSocket dg = null;
            byte[] buf = new byte[32768];
            try {
                Sink sink = new Sink("FAKE", "FAKEFROM");
                dg = new DatagramSocket(V3DGPORT);
                while (true) {
                    DatagramPacket p = new DatagramPacket(buf, 32768);
                    dg.receive(p);
                    int len = p.getLength();
                    int off = p.getOffset();
                    byte[] data = p.getData();
                    if (_log.shouldInfo())
                        _log.info("Received datagram (length " + len + " bytes)");
                    if (_mode == DG || _mode == RAWHDR) {
                        ByteArrayInputStream bais = new ByteArrayInputStream(data, off, len);
                        String line = DataHelper.readLine(bais);
                        if (line == null) {
                            _log.errorThrottled("dg-no-header-line",
                                                "Datagram with no header line -> Dropped");
                            continue;
                        }
                        if (_mode == DG && line.length() < 516) {
                            _log.errorThrottled("dg-short-header",
                                                Log.packRow("Datagram header too short -> Dropped",
                                                            "Size: " + line.length() + " bytes"));
                            continue;
                        }
                        String[] parts = line.split(" ");
                        int i = 0;
                        if (_mode == DG) {
                            String dest = parts[0];
                            if (_log.shouldInfo())
                                _log.info("Datagram is from " + dest);
                            i++;
                        }
                        if (_log.shouldInfo()) {
                            for ( ; i < parts.length; i++)
                                _log.info("Parameter: " + parts[i]);
                        }
                        int left = bais.available();
                        sink.received(data, off + len - left, left);
                    } else {
                        sink.received(data, off, len);
                    }
                }
            } catch (IOException ioe) {
                _log.error("DGRcvr", ioe);
            } finally {
                if (dg != null) dg.close();
            }
        }
    }

    /** <p>Forwards received messages to a local port. */
    private class FwdRcvr extends I2PAppThread {
        /** <p>Whether the forward connection uses SSL. */
        private final boolean _isSSL;
        /** <p>SSL options for the forward connection. */
        private final Properties _opts;

        /**
         * <p>Thread accepting forwarded connections from the SAM forwarding port.
         *
         * @param isSSL true to accept the forwarded connection over SSL
         * @param opts SSL connection options, used only when isSSL is true
         */
        public FwdRcvr(boolean isSSL, Properties opts) {
            super("SAMFwdRX");
            _isSSL = isSSL;
            _opts = opts;
        }

        /**
         * <p>Accepts forwarded connections and streams their data to the sink.
         */
        public void run() {
            try {
                ServerSocket ss;
                if (_isSSL) {
                    SSLServerSocketFactory fact = SSLUtil.initializeFactory(_opts);
                    SSLServerSocket sock = (SSLServerSocket) fact.createServerSocket(V3FORWARDPORT);
                    I2PSSLSocketFactory.setProtocolsAndCiphers(sock);
                    ss = sock;
                } else {
                    ss = new ServerSocket(V3FORWARDPORT);
                }
                while (true) {
                    Socket s = ss.accept();
                    Sink sink = new Sink("FAKE", "FAKEFROM");
                    try {
                        InputStream in = s.getInputStream();
                        boolean gotDest = false;
                        byte[] dest = new byte[1024];
                        int dlen = 0;
                        byte[] buf = new byte[32768];
                        int len;
                        while((len = in.read(buf)) >= 0) {
                            if (!gotDest) {
                                // eat the dest line
                                for (int i = 0; i < len; i++) {
                                    byte b = buf[i];
                                    if (b == (byte) '\n') {
                                        gotDest = true;
                                        if (_log.shouldInfo()) {
                                            _log.info("Incoming accept on the forward port -> From: \"" +
                                                      new String(dest, 0, dlen, StandardCharsets.ISO_8859_1) + '"');
                                        }
                                        // feed any remaining to the sink
                                        i++;
                                        if (i < len)
                                            sink.received(buf, i, len - i);
                                        break;
                                    } else {
                                        if (dlen < dest.length) {
                                            dest[dlen++] = b;
                                        } else if (dlen == dest.length) {
                                            dlen++;
                                            _log.errorThrottled("fwd-long-first-line",
                                                                "First line from the forward port exceeds "
                                                                + "1024 bytes -> Truncating it");
                                        }
                                    }
                                }
                            } else {
                                sink.received(buf, 0, len);
                            }
                        }
                        sink.closed();
                    } catch (IOException ioe) {
                        _log.errorThrottled("fwd-read-failed",
                                            Log.packRow("Reading the forwarded connection failed -> Closing it",
                                                        "Error: " + DataHelper.messageOf(ioe)));
                    }
                }
            } catch (IOException ioe) {
                _log.error("Fwdcvr", ioe);
            }
        }
    }

    /** <p>Sends periodic ping messages on the stream. */
    private static class Pinger extends I2PAppThread {
        /** <p>Stream the pings are written to. */
        private final OutputStream _out;

        /**
         * <p>Thread sending the SAM keepalive PING to the bridge.
         *
         * @param out the bridge output stream to write PING commands to
         */
        public Pinger(OutputStream out) {
            super("SAMSnkPing");
            setDaemon(true);
            _out = out;
        }

        /**
         * <p>Sends a PING to the bridge about every 127 seconds.
         */
        public void run() {
            while (true) {
                try {
                    Thread.sleep((long) 127*1000);
                    synchronized(_out) {
                        _out.write(DataHelper.getUTF8("PING " + System.currentTimeMillis() + '\n'));
                        _out.flush();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (IOException ioe) {
                    break;
                }
            }
        }
    }

    /** <p>Handles session events and writes received messages to files. */
    private class SinkEventHandler extends SAMEventHandler {

        /**
         * <p>Stream to the SAM bridge, used to answer keepalives.
         */
        protected final OutputStream _out;

        /**
         * <p>Remember the bridge output stream for the event replies.
         *
         * @param ctx the application context for the event handler
         * @param out the bridge output stream, used to answer keepalives
         */
        public SinkEventHandler(I2PAppContext ctx, OutputStream out) {
            super(ctx);
            _out = out;
        }

        /**
         * <p>Closes the sink file and records the connection lifetime.
         */
        @Override
        public void streamClosedReceived(String result, String id, String message) {
            Sink sink;
            synchronized (_remotePeers) {
                sink = _remotePeers.remove(id);
            }
            if (sink != null) {
                sink.closed();
                if (_log.shouldDebug())
                    _log.debug("Connection " + sink.getConnectionId() + " closed to " + sink.getDestination());
            } else {
                _log.error(Log.packRow("Stream close for a connection that is not open -> Nothing to close",
                                       "Connection: " + id));
            }
        }

        /**
         * <p>Appends the received stream data to the sink file.
         */
        @Override
        public void streamDataReceived(String id, byte[] data, int offset, int length) {
            Sink sink;
            synchronized (_remotePeers) {
                sink = _remotePeers.get(id);
            }
            if (sink != null) {
                sink.received(data, offset, length);
            } else {
                _log.error(Log.packRow("Stream data for a connection that is not open -> Dropped",
                                       "Connection: " + id,
                                       "Size: " + length + " bytes"));
            }
        }

        /**
         * <p>Opens a sink file for a newly connected stream.
         */
        @Override
        public void streamConnectedReceived(String dest, String id) {
            if (_log.shouldDebug())
                _log.debug(Log.packRow("Sink connection opened -> Receiving from " + destinationLabel(dest),
                                       "ID: " + id));

            try {
                Sink sink = new Sink(id, dest);
                synchronized (_remotePeers) {
                    _remotePeers.put(id, sink);
                }
            } catch (IOException ioe) {
                _log.error("Error creating a new sink", ioe);
            }
        }

        /**
         * <p>Answers a bridge keepalive with a matching PONG.
         */
        @Override
        public void pingReceived(String data) {
            if (_log.shouldInfo())
                _log.info("Received PING " + data + ", sending PONG " + data);
            synchronized (_out) {
                try {
                    _out.write(("PONG " + data + '\n').getBytes(StandardCharsets.UTF_8));
                    _out.flush();
                } catch (IOException ioe) {
                    _log.error("PONG fail", ioe);
                }
            }
        }

        /**
         * <p>Appends the received datagram to the first open sink.
         */
        @Override
        public void datagramReceived(String dest, byte[] data, int offset, int length, int fromPort, int toPort) {
            // just get the first
            Sink sink;
            synchronized (_remotePeers) {
                if (_remotePeers.isEmpty()) {
                    _log.error(Log.packRow("Datagram for a connection that is not open -> Dropped",
                                           "Size: " + length + " bytes"));
                    return;
                }
                sink = _remotePeers.values().iterator().next();
            }
            sink.received(data, offset, length);
        }

        /**
         * <p>Appends the received raw datagram to the first open sink.
         */
        @Override
        public void rawReceived(byte[] data, int offset, int length, int fromPort, int toPort, int protocol) {
            // just get the first
            Sink sink;
            synchronized (_remotePeers) {
                if (_remotePeers.isEmpty()) {
                    _log.error(Log.packRow("Raw datagram for a connection that is not open -> Dropped",
                                           "Size: " + length + " bytes"));
                    return;
                }
                sink = _remotePeers.values().iterator().next();
            }
            sink.received(data, offset, length);
        }
    }

    /** <p>Handler for the second master session stream. */
    private class SinkEventHandler2 extends SinkEventHandler {

        /** <p>Stream the second session's messages arrive on. */
        private final InputStream _in;

        /**
         * <p>SinkEventHandler2.
         *
         * @param ctx the application context for the event handler
         * @param in the forwarded connection's input stream, read for the
         *           destination line and the streamed data
         * @param out the bridge output stream, used to answer keepalives
         */
        public SinkEventHandler2(I2PAppContext ctx, InputStream in, OutputStream out) {
            super(ctx, out);
            _in = in;
        }

        /**
         * <p>Opens the sink once the bridge confirms the stream connection.
         */
        @Override
        public void streamStatusReceived(String result, String id, String message) {
            if (_log.shouldDebug())
                _log.debug("STREAM STATUS received -> Result: " + result);
            super.streamStatusReceived(result, id, message);
            Sink sink = null;
            try {
                String dest = "TODO_if_not_silent";
                sink = new Sink(_v3ID, dest);
                synchronized (_remotePeers) {
                    _remotePeers.put(_v3ID, sink);
                }
            } catch (IOException ioe) {
                _log.error("Error creating a new sink", ioe);
                try { _in.close(); } catch (IOException ioe2) { /* ignored */ }
                return;
            }
            // inline so the reader doesn't grab the data
            try {
                boolean gotDest = false;
                byte[] dest = new byte[1024];
                int dlen = 0;
                byte[] buf = new byte[4096];
                int len;
                while((len = _in.read(buf)) >= 0) {
                    if (!gotDest) {
                        // eat the dest line
                        for (int i = 0; i < len; i++) {
                            byte b = buf[i];
                            if (b == (byte) '\n') {
                                gotDest = true;
                                if (_log.shouldInfo()) {
                                    _log.info("Incoming accept from the bridge -> From: \"" +
                                              new String(dest, 0, dlen, StandardCharsets.ISO_8859_1) + '"');
                                }
                                // feed any remaining to the sink
                                i++;
                                if (i < len)
                                    sink.received(buf, i, len - i);
                                break;
                            } else {
                                if (dlen < dest.length) {
                                    dest[dlen++] = b;
                                } else if (dlen == dest.length) {
                                    dlen++;
                                    _log.errorThrottled("bridge-long-first-line",
                                                        "First line from the bridge exceeds "
                                                        + "1024 bytes -> Truncating it");
                                }
                            }
                        }
                    } else {
                        sink.received(buf, 0, len);
                    }
                }
                sink.closed();
            } catch (IOException ioe) {
                _log.error("Reading the bridge connection failed -> Closing it", ioe);
            } finally {
                try { _in.close(); } catch (IOException ioe) { /* ignored */ }
            }
        }
    }

    /**
     * <p>Opens the connection to the SAM bridge.
     *
     * @param isSSL whether to connect over SSL
     * @return the connected socket
     * @throws IOException if the bridge cannot be reached
     */
    private Socket connect(boolean isSSL) throws IOException {
        int port;
        try {
            port = Integer.parseInt(_samPort);
        } catch (NumberFormatException nfe) {
            throw new IOException("Invalid SAM port: " + _samPort);
        }
        if (!isSSL)
            return new Socket(_samHost, port);
        synchronized(SAMStreamSink.class) {
            if (sslSocketFactory == null) {
                try {
                    sslSocketFactory = new I2PSSLSocketFactory(
                        _context, true, "certificates/sam");
                } catch (GeneralSecurityException gse) {
                    throw new IOException("SSL error", gse);
                }
            }
        }
        SSLSocket sock = (SSLSocket) sslSocketFactory.createSocket(_samHost, port);
        I2PSSLSocketFactory.verifyHostname(_context, sock, _samHost);
        return sock;
    }

    /**
     * <p>Send the HELLO and log in.
     *
     * @param samOut where to write the HELLO and session commands
     * @param version maximum SAM protocol version to request, e.g. "3.3"
     * @param isMaster is this the control socket
     * @param eventHandler reads the HELLO and status replies from the socket
     * @param mode STREAM, FORWARD or FORWARDSSL, selects the initial STREAM
     *             command on a non-master socket
     * @param user SAM authentication user, sent only together with a password
     * @param password SAM authentication password, sent only together with a user
     * @param sopts extra session options appended to the SESSION command
     * @return our b64 dest or null
     */
    private String handshake(OutputStream samOut, String version, boolean isMaster,
                             SAMEventHandler eventHandler, int mode, String user, String password,
                             String sopts) {
        synchronized (this) {
            try {
                if (user != null && password != null)
                    samOut.write(("HELLO VERSION MIN=1.0 MAX=" + version + " USER=" + user + " PASSWORD=" + password + '\n').getBytes(StandardCharsets.UTF_8));
                else
                    samOut.write(("HELLO VERSION MIN=1.0 MAX=" + version + '\n').getBytes(StandardCharsets.UTF_8));
                samOut.flush();
                if (_log.shouldDebug())
                    _log.debug("Hello sent");
                String hisVersion = eventHandler.waitForHelloReply();
                if (_log.shouldDebug())
                    _log.debug("Hello reply found: " + hisVersion);
                if (hisVersion == null)
                    throw new IOException("Hello failed");
                if (!isMaster) {
                    // TO_PORT not supported until 3.2 but 3.0-3.1 will ignore
                    String req;
                    if (mode == STREAM)
                        req = "STREAM ACCEPT SILENT=false TO_PORT=5678 ID=" + _v3ID + "\n";
                    else if (mode == FORWARD)
                        req = "STREAM FORWARD ID=" + _v3ID + " PORT=" + V3FORWARDPORT + '\n';
                    else if (mode == FORWARDSSL)
                        req = "STREAM FORWARD ID=" + _v3ID + " PORT=" + V3FORWARDPORT + " SSL=true\n";
                    else
                        throw new IllegalStateException("mode " + mode);
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    samOut.flush();
                    if (_log.shouldDebug())
                        _log.debug("STREAM ACCEPT/FORWARD sent");
                    if (mode == FORWARD || mode == FORWARDSSL) {
                        // docs were wrong, we do not get a STREAM STATUS if SILENT=true for ACCEPT
                        boolean ok = eventHandler.waitForStreamStatusReply();
                        if (!ok)
                            throw new IOException("Stream status failed");
                        if (_log.shouldDebug())
                            _log.debug("Received STREAM STATUS, awaiting connection");
                    }
                    return "OK";
                }
                _isV3 = VersionComparator.comp(hisVersion, "3") >= 0;
                String dest;
                if (_isV3) {
                    _isV32 = VersionComparator.comp(hisVersion, "3.2") >= 0;
                    // we use the filename as the name in sam.keys
                    // and read it in ourselves
                    File keys = new File("sam.keys");
                    String saved = null;
                    if (keys.exists()) {
                        Properties opts = new Properties();
                        DataHelper.loadProps(opts, keys);
                        saved = opts.getProperty(_destFile);
                    }
                    if (saved != null) {
                        dest = saved;
                    } else {
                        // Nothing saved for this tunnel, so start over: drop the old
                        // destination file and let SAM create a transient destination.
                        dest = "TRANSIENT";
                        if (!new File(_destFile).delete() && _log.shouldWarn())
                            _log.warn(Log.packRow("Deleting the old destination file failed -> "
                                                  + "Replacing it anyway",
                                                  "File: " + _destFile));
                        if (_log.shouldDebug())
                            _log.debug("Requesting new transient destination");
                    }
                    if (isMaster) {
                        byte[] id = new byte[5];
                        _context.random().nextBytes(id);
                        _v3ID = Base32.encode(id);
                        _conOptions = "ID=" + _v3ID;
                    }
                } else {
                    // we use the filename as the name in sam.keys
                    // and give it to the SAM server
                    dest = _destFile;
                }
                boolean masterMode;  // are we using v3.3 master session
                String command;
                if (mode >= MASTER) {
                    masterMode = true;
                    command = "ADD";
                    mode -= MASTER;
                } else {
                    masterMode = false;
                    command = "CREATE DESTINATION=" + dest;
                }
                String style;
                if (mode == STREAM || mode == FORWARD || mode == FORWARDSSL)
                    style = "STREAM";
                else if (mode == V1DG)
                    style = "DATAGRAM";
                else if (mode == DG)
                    style = "DATAGRAM PORT=" + V3DGPORT;
                else if (mode == V1RAW)
                    style = "RAW";
                else if (mode == RAW)
                    style = "RAW PORT=" + V3DGPORT;
                else
                    style = "RAW HEADER=true PORT=" + V3DGPORT;

                if (masterMode) {
                    if (mode == V1DG || mode == V1RAW)
                        throw new IllegalArgumentException("v1 dg/raw incompatible with master session");
                    String req = "SESSION CREATE DESTINATION=" + dest + " STYLE=MASTER ID=masterSink " + sopts + '\n';
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    samOut.flush();
                    if (_log.shouldDebug())
                        _log.debug("SESSION CREATE sent -> Style: MASTER");
                    boolean ok = eventHandler.waitForSessionCreateReply();
                    if (!ok)
                        throw new IOException("SESSION CREATE STYLE=MASTER failed");
                    if (_log.shouldDebug())
                        _log.debug("SESSION CREATE reply received -> Style: MASTER");
                }

                String req = "SESSION " + command + " STYLE=" + style + ' ' + _conOptions + ' ' + sopts + '\n';
                samOut.write(req.getBytes(StandardCharsets.UTF_8));
                samOut.flush();
                if (_log.shouldDebug())
                    _log.debug("SESSION " + command + " sent");
                boolean ok;
                if (masterMode)
                    ok = eventHandler.waitForSessionAddReply();
                else
                    ok = eventHandler.waitForSessionCreateReply();
                if (!ok)
                    throw new IOException("SESSION " + command + " failed");
                if (_log.shouldDebug())
                    _log.debug("SESSION " + command + " reply received");
                if (masterMode) {
                    // do a bunch more
                    req = "SESSION ADD STYLE=STREAM FROM_PORT=99 ID=stream99\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION ADD STYLE=STREAM FROM_PORT=98 ID=stream98\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION ADD STYLE=DATAGRAM PORT=9997 LISTEN_PORT=97 ID=dg97\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION ADD STYLE=DATAGRAM PORT=9996 FROM_PORT=96 ID=dg96\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION ADD STYLE=RAW PORT=9995 LISTEN_PORT=95 ID=raw95\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION ADD STYLE=RAW PORT=9994 FROM_PORT=94 LISTEN_PROTOCOL=222 ID=raw94\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION REMOVE ID=stream99\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION REMOVE ID=raw95\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION REMOVE ID=notfound\n";
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    req = "SESSION REMOVE ID=masterSink\n"; // shouldn't remove ourselves
                    samOut.write(req.getBytes(StandardCharsets.UTF_8));
                    samOut.flush();
                }
                req = "NAMING LOOKUP NAME=ME\n";
                samOut.write(req.getBytes(StandardCharsets.UTF_8));
                samOut.flush();
                if (_log.shouldDebug())
                    _log.debug("Naming lookup sent");
                String destination = eventHandler.waitForNamingReply("ME");
                if (_log.shouldDebug())
                    _log.debug("Naming lookup reply found: " + destination);
                if (destination == null) {
                    _log.error("No naming lookup reply found!");
                    return null;
                }
                if (_log.shouldInfo())
                    _log.info(_destFile + " is located at " + destination);
                if (mode == V1DG || mode == V1RAW) {
                    // fake it so the sink starts
                    eventHandler.streamConnectedReceived(destination, "FAKE");
                }
                return destination;
            } catch (IOException e) {
                _log.error("Error handshaking", e);
                return null;
            }
        }
    }

    /**
     * <p>Writes our destination to the destination file.
     *
     * @param dest the destination to write
     * @return true on success
     */
    private boolean writeDest(String dest) {
        File f = new File(_destFile);

        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f);
            fos.write(dest.getBytes(StandardCharsets.UTF_8));
            if (_log.shouldDebug())
                _log.debug("My destination written to " + _destFile);
        } catch (IOException e) {
            _log.error("Error writing to " + _destFile, e);
            return false;
        } finally {
            if(fos != null) try { fos.close(); } catch(IOException ioe) { /* ignored */ }
        }
        return true;
    }

    /** <p>How a row names a reported destination with no hash to name it by. */
    private static final String DEST_UNKNOWN = "[unknown]";

    /**
     * <p>A destination the SAM server reported, named in the one form the console log
     * links to a destination - its LeaseSet hash in short base32, in brackets.
     * <p>
     * The name arrives as text on the SAM stream and is often a placeholder, so the
     * fallback says so instead of printing a prefix of a 450-character address, which
     * is dead text in the log viewer.
     * <p>
     * Package-visible and static so the form can be tested without a session.
     *
     * @param dest the destination as the SAM server reported it, may be null
     * @return e.g. {@code [tc73n4ki]}, {@code [unknown]} when the name is not a
     *         destination string
     * @since 0.9.72+
     */
    static String destinationLabel(String dest) {
        if (dest == null || dest.isEmpty()) {
            return DEST_UNKNOWN;
        }
        try {
            String b32 = new Destination(dest).calculateHash().toShortBase32();
            return b32 != null ? '[' + b32 + ']' : DEST_UNKNOWN;
        } catch (DataFormatException | IllegalStateException e) {
            // not a destination string, or its keys are not set, so there is no hash
            return DEST_UNKNOWN;
        }
    }

    /** <p>One open SAM session receiving messages. */
    private class Sink {
        /** <p>The SAM connection id. */
        private final String _connectionId;
        /** <p>The remote destination, for datagram modes. */
        private final String _remoteDestination;
        /**
         * <p>The remote destination in the form a log row names it by. Resolved once
         * here: parsing and hashing a destination for every message is a cost the
         * receive path should not pay for a DEBUG row.
         */
        private final String _destLabel;
        /** <p>Whether the session has been closed. */
        private volatile boolean _closed;
        /** <p>When the session opened. */
        private final long _started;
        /** <p>When the last message arrived. */
        private long _lastReceivedOn;
        /** <p>Stream for sending through this session. */
        private final OutputStream _out;

        /**
         * <p>Opens the sink file and starts the connection lifetime statistics.
         *
         * @param conId connection id, names the sink file and the stats
         * @param remDest remote destination name recorded in the stats
         * @throws IOException if the sink file cannot be created or opened
         */
        public Sink(String conId, String remDest) throws IOException {
            _connectionId = conId;
            _remoteDestination = remDest;
            _destLabel = destinationLabel(remDest);
            _closed = false;
            _lastReceivedOn = _context.clock().now();
            _context.statManager().createRateStat("sink." + conId + ".totalReceived", "Data size received", "swarm", new long[] { RateConstants.ONE_MINUTE });
            _context.statManager().createRateStat("sink." + conId + ".started", "When we start", "swarm", new long[] { RateConstants.ONE_MINUTE });
            _context.statManager().createRateStat("sink." + conId + ".lifetime", "How long we talk to a peer", "swarm", new long[] { RateConstants.ONE_MINUTE });

            File sinkDir = new File(_sinkDir);
            if (!sinkDir.exists())
                sinkDir.mkdirs();

            File out = File.createTempFile("sink", ".dat", sinkDir);
            if (_log.shouldWarn())
                _log.warn("Outputting to " + out);
            _out = new FileOutputStream(out);
            _started = _context.clock().now();
        }

        /**
         * <p>SAM connection id.
         *
         * @return the connection id
         */
        public String getConnectionId() { return _connectionId; }
        /**
         * <p>Remote destination of the stream.
         *
         * @return the remote destination string reported when this connection was
         * established, which is used only for logging
         */
        public String getDestination() { return _remoteDestination; }

        /**
         * <p>Marks the sink closed and closes its output file.
         * <p>The three statistics this sink created are named after its
         * connection id, so they are dropped here: a client that accepts many
         * connections otherwise accumulates three for every connection it ever
         * had, held for the life of the process and listed on the stats page the
         * whole time.
         */
        public void closed() {
            if (_closed) return;
            _closed = true;
            long lifetime = _context.clock().now() - _started;
            _context.statManager().addRateData("sink." + _connectionId + ".lifetime", lifetime, lifetime);
            removeSinkStats(_context.statManager(), _connectionId);
            try {
                _out.close();
            } catch (IOException ioe) {
                if (_log.shouldInfo())
                    _log.info("Error closing", ioe);
            }
        }
        /**
         * <p>Appends incoming data to the sink file.
         *
         * @param data the received bytes
         * @param offset start of the data to write within data
         * @param len number of bytes to write from offset
         */
        public void received(byte[] data, int offset, int len) {
            if (_closed) return;
            try {
                _out.write(data, offset, len);
            } catch (IOException ioe) {
                _log.error("Error writing received data");
                closed();
                return;
            }
            if (_log.shouldDebug()) {
                long since = _context.clock().now() - _lastReceivedOn;
                _log.debug(Log.packRow("Received data -> Appended to the sink file",
                                       "Size: " + len + " bytes",
                                       "Connection: " + _connectionId,
                                       "Since last message: " + DataHelper.formatDuration(since),
                                       "Destination: " + _destLabel));
            }

            _lastReceivedOn = _context.clock().now();
        }
    }

    /**
     * <p>Drops the three statistics one sink connection created, so a client
     * process does not hold a set per connection for the rest of its life.
     * <p>The names carry the connection id, which is unique per connection, and
     * nothing else removes them: the group they sit in is listed on the stats
     * page, so every connection ever accepted stays visible there.
     *
     * @param sm the stat manager holding the names, not null
     * @param connectionId the connection whose statistics are dropped
     * @since 0.9.72+
     */
    static void removeSinkStats(StatManager sm, String connectionId) {
        sm.removeRateStat("sink." + connectionId + ".totalReceived");
        sm.removeRateStat("sink." + connectionId + ".started");
        sm.removeRateStat("sink." + connectionId + ".lifetime");
    }
}
