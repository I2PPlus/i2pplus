package net.i2p.sam.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import java.util.StringTokenizer;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.data.DataHelper;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

/**
 * <p>Read from a socket, producing events for any SAM message read.
 *
 */
public class SAMReader {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The stream read from the SAM server. */
    private final InputStream _inRaw;
    /** <p>Told about the messages read. */
    private final SAMClientEventListener _listener;
    /** <p>False once the reader is stopping. */
    private volatile boolean _live;
    /** <p>The thread reading messages, null before start. */
    private Thread _thread;
    /** <p>Counts the readers created, for thread names. */
    private static final AtomicInteger _count = new AtomicInteger();

    /**
     * <p>Reads a SAM protocol stream and passes each message to a listener.
     *
     * @param context the router context used to obtain the class log
     * @param samIn the stream positioned at the start of a SAM protocol stream
     * @param listener notified of each SAM message parsed off samIn
     */
    public SAMReader(I2PAppContext context, InputStream samIn, SAMClientEventListener listener) {
        _log = context.logManager().getLog(SAMReader.class);
        _inRaw = samIn;
        _listener = listener;
    }

    /**
     * <p>Starts the thread that reads and parses the SAM stream.
     */
    public synchronized void startReading() {
        if (_live)
            throw new IllegalStateException();
        _live = true;
        I2PAppThread t = new I2PAppThread(new Runner(), "SAMRX" + ThreadNames.seq(_count.incrementAndGet()));
        t.start();
        _thread = t;
    }

    /**
     * <p>Stops the reader thread and closes the underlying stream.
     */
    public synchronized void stopReading() {
        _live = false;
        if (_thread != null) {
            _thread.interrupt();
            _thread = null;
            try { _inRaw.close(); } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Async event notification interface for SAM clients.
     *
     */
    public interface SAMClientEventListener {
        /**
         * <p>Session creation succeeded.
         */
        public static final String SESSION_STATUS_OK = "OK";
        /**
         * <p>Session creation failed because the destination is already in use.
         */
        public static final String SESSION_STATUS_DUPLICATE_DEST = "DUPLICATE_DEST";
        /**
         * <p>SESSION_STATUS_I2P_ERROR.
         */
        public static final String SESSION_STATUS_I2P_ERROR = "I2P_ERROR";
        /**
         * <p>Session creation failed because the supplied private key is invalid.
         */
        public static final String SESSION_STATUS_INVALID_KEY = "INVALID_KEY";

        /**
         * <p>Stream connect succeeded.
         */
        public static final String STREAM_STATUS_OK = "OK";
        /**
         * <p>Stream connect failed because the peer could not be reached.
         */
        public static final String STREAM_STATUS_CANT_REACH_PEER = "CANT_REACH_PEER";
        /**
         * <p>STREAM_STATUS_I2P_ERROR.
         */
        public static final String STREAM_STATUS_I2P_ERROR = "I2P_ERROR";
        /**
         * <p>Stream connect failed because the private key is invalid.
         */
        public static final String STREAM_STATUS_INVALID_KEY = "INVALID_KEY";
        /**
         * <p>Stream connect failed because the lease expired before it was established.
         */
        public static final String STREAM_STATUS_TIMEOUT = "TIMEOUT";

        /**
         * <p>Stream closed normally.
         */
        public static final String STREAM_CLOSED_OK = "OK";
        /**
         * <p>Stream closed because the peer became unreachable.
         */
        public static final String STREAM_CLOSED_CANT_REACH_PEER = "CANT_REACH_PEER";
        /**
         * <p>STREAM_CLOSED_I2P_ERROR.
         */
        public static final String STREAM_CLOSED_I2P_ERROR = "I2P_ERROR";
        /**
         * <p>Stream closed because the destination was no longer known to the router.
         */
        public static final String STREAM_CLOSED_PEER_NOT_FOUND = "PEER_NOT_FOUND";
        /**
         * <p>Stream closed because the lease expired.
         */
        public static final String STREAM_CLOSED_TIMEOUT = "CLOSED";

        /**
         * <p>Naming lookup succeeded.
         */
        public static final String NAMING_REPLY_OK = "OK";
        /**
         * <p>Naming lookup failed because the private key is invalid.
         */
        public static final String NAMING_REPLY_INVALID_KEY = "INVALID_KEY";
        /**
         * <p>Naming lookup failed because no key matches the requested name.
         */
        public static final String NAMING_REPLY_KEY_NOT_FOUND = "KEY_NOT_FOUND";

        /**
         * <p>Called when the HELLO reply arrives.
         *
         * @param ok whether the SAM bridge accepted our HELLO greeting
         * @param version the bridge version string it reported, null if none was sent
         */
        public void helloReplyReceived(boolean ok, String version);
        /**
         * <p>Called when a SESSION STATUS reply arrives.
         *
         * @param result the session status, one of the SESSION_STATUS_* constants
         * @param destination the base64 destination the status refers to
         * @param message the human-readable explanation supplied by the bridge
         */
        public void sessionStatusReceived(String result, String destination, String message);
        /**
         * <p>Called when a STREAM STATUS reply arrives.
         *
         * @param result the stream status, one of the STREAM_STATUS_* constants
         * @param id the stream ID from the reply, null under SAM v3
         * @param message the human-readable explanation supplied by the bridge
         */
        public void streamStatusReceived(String result, String id, String message);
        /**
         * <p>Called when a STREAM CONNECTED reply arrives.
         *
         * @param remoteDestination the base64 destination the stream is connected to
         * @param id the stream ID assigned by the SAM bridge
         */
        public void streamConnectedReceived(String remoteDestination, String id);
        /**
         * <p>Called when a STREAM CLOSED reply arrives.
         *
         * @param result the close status, one of the STREAM_CLOSED_* constants
         * @param id the stream ID of the stream that was closed
         * @param message the human-readable explanation supplied by the bridge
         */
        public void streamClosedReceived(String result, String id, String message);
        /**
         * <p>Called when data arrives on a stream.
         *
         * @param id the stream ID the data arrived on
         * @param data the buffer holding the payload
         * @param offset the index within data where the payload starts
         * @param length the number of payload bytes valid from offset
         */
        public void streamDataReceived(String id, byte[] data, int offset, int length);
        /**
         * <p>Called when a NAMING reply arrives.
         *
         * @param name the requested host name or service string
         * @param result the reply status, one of the NAMING_REPLY_* constants
         * @param value the resolved value, null when the lookup failed
         * @param message the human-readable explanation supplied by the bridge
         */
        public void namingReplyReceived(String name, String result, String value, String message);
        /**
         * <p>Called when a DEST reply arrives.
         *
         * @param publicKey the base64 destination the bridge generated for us
         * @param privateKey the base64 private key matching that destination
         */
        public void destReplyReceived(String publicKey, String privateKey);
        /**
         * <p>Called when a datagram arrives.
         *
         * @param dest the base64 destination that sent the datagram
         * @param data the buffer holding the datagram body
         * @param offset the index within data where the body starts
         * @param length the number of body bytes valid from offset
         * @param fromPort the source port in host byte order
         * @param toPort the destination port in host byte order
         */
        public void datagramReceived(String dest, byte[] data, int offset, int length, int fromPort, int toPort);
        /**
         * <p>Called when a raw datagram arrives.
         *
         * @param data the buffer holding the raw datagram body
         * @param offset the index within data where the body starts
         * @param length the number of body bytes valid from offset
         * @param fromPort the source port in host byte order
         * @param toPort the destination port in host byte order
         * @param protocol the IP protocol number, or I2PSession.PROTO_DATAGRAM_RAW when unreported
         */
        public void rawReceived(byte[] data, int offset, int length, int fromPort, int toPort, int protocol);
        /**
         * <p>Called when a PING reply arrives.
         *
         * @param data the payload echoed back, limited to the first token of the line
         */
        public void pingReceived(String data);
        /**
         * <p>Called when a PONG reply arrives.
         *
         * @param data the payload echoed back, limited to the first token of the line
         */
        public void pongReceived(String data);

        /**
         * <p>Called for a SAM message the reader does not parse.
         *
         * @param major the first token of the SAM message, naming the command family
         * @param minor the second token, naming the specific command within that family
         * @param params the remaining name=value pairs of the line, quotes stripped
         */
        public void unknownMessageReceived(String major, String minor, Properties params);
    }

    /** <p>Reads SAM messages on its own thread. */
    private class Runner implements Runnable {
        /** <p>Reads the SAM server's replies. */
        private Runner() {}

        /**
         * <p>Reads SAM lines off the stream and dispatches them until stopped.
         */
        public void run() {
            Properties params = new Properties();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(80);
            while (_live) {

                try {
                    int c = -1;
                    while ((c = _inRaw.read()) != -1) {
                        if (c == '\n') {
                            break;
                        }
                        baos.write(c);
                    }
                    if (c == -1) {
                        if (_log.shouldInfo())
                            _log.info("EOF reading from the SAM Bridge");
                        break;
                    }
                } catch (IOException ioe) {
                    _log.error("Error reading from SAM", ioe);
                    break;
                }

                String line = DataHelper.getUTF8(baos.toByteArray());
                baos.reset();

                if (_log.shouldDebug())
                    _log.debug("Line read from the SAM Bridge: " + line);

                StringTokenizer tok = new StringTokenizer(line);

                if (tok.countTokens() <= 0) {
                    _log.error("Empty SAM command line -> Closing the connection");
                    break;
                }

                String major = tok.nextToken();
                String minor = tok.hasMoreTokens() ? tok.nextToken() : "";

                params.clear();
                while (tok.hasMoreTokens()) {
                    String pair = tok.nextToken();
                    int eq = pair.indexOf('=');
                    if ( (eq > 0) && (eq < pair.length() - 1) ) {
                        String name = pair.substring(0, eq);
                        String val = pair.substring(eq+1);
                        if (val.length() <= 0) {
                            _log.errorThrottled("sam-empty-parameter",
                                                Log.packRow("SAM parameter with no value -> Skipped",
                                                            "Parameter: " + name));
                            continue;
                        }
                        while ( (val.charAt(0) == '\"') && (!val.isEmpty()) )
                            val = val.substring(1);
                        while ( (!val.isEmpty()) && (val.charAt(val.length()-1) == '\"') )
                            val = val.substring(0, val.length()-1);
                        params.setProperty(name, val);
                    }
                }

                processEvent(major, minor, params);
            }
            _live = false;
            if (_log.shouldWarn())
                _log.warn("SAMReader exiting");
        }
    }

    /**
     * <p>Big ugly method parsing everything.  If I cared, I'd factor this out into
     * a dozen tiny methods.
     *
     * @param major the event's major verb, e.g. HELLO or SESSION
     * @param minor the event's minor noun, e.g. REPLY or STATUS
     * @param params the name-value pairs parsed from the event line
     */
    private void processEvent(String major, String minor, Properties params) {
        if ("HELLO".equals(major)) {
            if ("REPLY".equals(minor)) {
                String result = params.getProperty("RESULT");
                String version= params.getProperty("VERSION");
                if ("OK".equals(result) && version != null)
                    _listener.helloReplyReceived(true, version);
                else
                    _listener.helloReplyReceived(false, version);
            } else {
                _listener.unknownMessageReceived(major, minor, params);
            }
        } else if ("SESSION".equals(major)) {
            if ("STATUS".equals(minor)) {
                String result = params.getProperty("RESULT");
                String dest = params.getProperty("DESTINATION");
                String msg = params.getProperty("MESSAGE");
                _listener.sessionStatusReceived(result, dest, msg);
            } else {
                _listener.unknownMessageReceived(major, minor, params);
            }
        } else if ("STREAM".equals(major)) {
            if ("STATUS".equals(minor)) {
                String result = params.getProperty("RESULT");
                String id = params.getProperty("ID");
                String msg = params.getProperty("MESSAGE");
                // id is null in v3, so pass it through regardless
                _listener.streamStatusReceived(result, id, msg);
            } else if ("CONNECTED".equals(minor)) {
                String dest = params.getProperty("DESTINATION");
                String id = params.getProperty("ID");
                if (id != null) {
                    _listener.streamConnectedReceived(dest, id);
                } else {
                    _listener.unknownMessageReceived(major, minor, params);
                }
            } else if ("CLOSED".equals(minor)) {
                String result = params.getProperty("RESULT");
                String id = params.getProperty("ID");
                String msg = params.getProperty("MESSAGE");
                if (id != null) {
                    _listener.streamClosedReceived(result, id, msg);
                } else {
                    _listener.unknownMessageReceived(major, minor, params);
                }
            } else if ("RECEIVED".equals(minor)) {
                String id = params.getProperty("ID");
                String size = params.getProperty("SIZE");
                if (id != null) {
                    try {
                        int sizeVal = Integer.parseInt(size);

                        byte[] data = new byte[sizeVal];
                        int read = DataHelper.read(_inRaw, data);
                        if (read != sizeVal) {
                            _listener.unknownMessageReceived(major, minor, params);
                        } else {
                            _listener.streamDataReceived(id, data, 0, sizeVal);
                        }
                    } catch (NumberFormatException nfe) {
                        _listener.unknownMessageReceived(major, minor, params);
                    } catch (IOException ioe) {
                        _live = false;
                        _listener.unknownMessageReceived(major, minor, params);
                    }
                } else {
                    _listener.unknownMessageReceived(major, minor, params);
                }
            } else {
                _listener.unknownMessageReceived(major, minor, params);
            }
        } else if ("DATAGRAM".equals(major)) {
            if ("RECEIVED".equals(minor)) {
                String dest = params.getProperty("DESTINATION");
                String size = params.getProperty("SIZE");
                String fp = params.getProperty("FROM_PORT");
                String tp = params.getProperty("TO_PORT");
                int fromPort = 0;
                int toPort = 0;
                if (dest != null) {
                    try {
                      if (fp != null)
                          fromPort = Integer.parseInt(fp);
                      if (tp != null)
                          toPort = Integer.parseInt(tp);
                        int sizeVal = Integer.parseInt(size);
                        byte[] data = new byte[sizeVal];
                        int read = DataHelper.read(_inRaw, data);
                        if (read != sizeVal) {
                            _listener.unknownMessageReceived(major, minor, params);
                        } else {
                            _listener.datagramReceived(dest, data, 0, sizeVal, fromPort, toPort);
                        }
                    } catch (NumberFormatException nfe) {
                        _listener.unknownMessageReceived(major, minor, params);
                    } catch (IOException ioe) {
                        _live = false;
                        _listener.unknownMessageReceived(major, minor, params);
                    }
                } else {
                    _listener.unknownMessageReceived(major, minor, params);
                }
            } else {
                _listener.unknownMessageReceived(major, minor, params);
            }
        } else if ("RAW".equals(major)) {
            if ("RECEIVED".equals(minor)) {
                String size = params.getProperty("SIZE");
                String fp = params.getProperty("FROM_PORT");
                String tp = params.getProperty("TO_PORT");
                String pr = params.getProperty("PROTOCOL");
                int fromPort = 0;
                int toPort = 0;
                int protocol = I2PSession.PROTO_DATAGRAM_RAW;
                try {
                    if (fp != null)
                        fromPort = Integer.parseInt(fp);
                    if (tp != null)
                        toPort = Integer.parseInt(tp);
                    if (pr != null)
                        protocol = Integer.parseInt(pr);
                    int sizeVal = Integer.parseInt(size);
                    byte[] data = new byte[sizeVal];
                    int read = DataHelper.read(_inRaw, data);
                    if (read != sizeVal) {
                        _listener.unknownMessageReceived(major, minor, params);
                    } else {
                        _listener.rawReceived(data, 0, sizeVal, fromPort, toPort, protocol);
                    }
                } catch (NumberFormatException nfe) {
                    _listener.unknownMessageReceived(major, minor, params);
                } catch (IOException ioe) {
                    _live = false;
                    _listener.unknownMessageReceived(major, minor, params);
                }
            } else {
                _listener.unknownMessageReceived(major, minor, params);
            }
        } else if ("NAMING".equals(major)) {
            if ("REPLY".equals(minor)) {
                String name = params.getProperty("NAME");
                String result = params.getProperty("RESULT");
                String value = params.getProperty("VALUE");
                String msg = params.getProperty("MESSAGE");
                _listener.namingReplyReceived(name, result, value, msg);
            } else {
                _listener.unknownMessageReceived(major, minor, params);
            }
        } else if ("DEST".equals(major)) {
            if ("REPLY".equals(minor)) {
                String pub = params.getProperty("PUB");
                String priv = params.getProperty("PRIV");
                _listener.destReplyReceived(pub, priv);
            } else {
                _listener.unknownMessageReceived(major, minor, params);
            }
        } else if ("PING".equals(major)) {
            // this omits anything after a space
            _listener.pingReceived(minor);
        } else if ("PONG".equals(major)) {
            // this omits anything after a space
            _listener.pongReceived(minor);
        } else {
            _listener.unknownMessageReceived(major, minor, params);
        }
    }
}
