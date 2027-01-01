package net.i2p.sam;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Locale;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.Addresses;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.LogSuppressor;

/**
 * <p>Base class for SAM protocol handlers.  It implements common
 * methods, but is not able to actually parse the protocol itself:
 * this task is delegated to subclasses.
 */
abstract class SAMHandler implements Runnable, Handler {

    /**
     * <p>Log scoped to this handler's class.
     */
    protected final Log _log;

    /**
     * <p>Thread running the SAM protocol loop for this connection.
     */
    protected I2PAppThread thread;
    /**
     * <p>Router bridge this handler routes sessions over.
     */
    protected final SAMBridge bridge;

    /** <p>Held while writing to the SAM socket. */
    private final Object socketWLock = new Object(); // Guards writings on socket
    /**
     * <p>Client channel this handler reads commands from.
     */
    protected final SocketChannel socket;

    /**
     * <p>Major version this handler was negotiated at.
     */
    public final int verMajor;
    /**
     * <p>Minor version this handler was negotiated at.
     */
    public final int verMinor;

    /** <p>I2CP options configuring the I2CP connection (port, host, numHops, etc). */
    protected final Properties i2cpProps;

    /**
     * <p>Monitor guarding the stop flag.
     */
    protected final Object stopLock = new Object();
    /**
     * <p>Whether shutdown has been requested for this handler.
     */
    protected boolean stopHandler;

    /**
     * <p>Username this connection authenticated with during the HELLO handshake,
     * or null when the bridge has authentication disabled or the connection
     * was never authenticated. Records created for sub-sessions copy the
     * username of the control connection that created them.
     *
     * @since 0.9.71+
     */
    private volatile String authUser;

    /**
     * <p>Get the username this connection authenticated with, if any.
     *
     * @return the authenticated username, or null if not authenticated
     * @since 0.9.71+
     */
    final String getAuthUser() {
        return authUser;
    }

    /**
     * <p>Record the username this connection authenticated with.
     *
     * @param user the authenticated username, or null
     * @since 0.9.71+
     */
    final void setAuthUser(String user) {
        authUser = user;
    }

    /**
     * <p>Get the remote address and port of this connection, bracketing IPv6,
     * for rejection and ban logging.
     *
     * @return e.g. "127.0.0.1:54321" or "[::1]:1234", "unknown" if unavailable
     * @since 0.9.71+
     */
    final String getRemoteAddrPort() {
        return remoteAddrPort(socket);
    }

    /**
     * <p>Remote address and port of a SAM client socket, for the log rows that
     * have to say which client they are about. A loopback port is not a
     * permanent identifier, and before the client has created a session it is
     * the only thing that names it.
     *
     * @param ch the accepted socket, null or closed yields the fallback
     * @return e.g. "127.0.0.1:54321" or "[::1]:1234", "unknown" if unavailable
     * @since 0.9.72+
     */
    static String remoteAddrPort(SocketChannel ch) {
        try {
            Socket sock = ch != null ? ch.socket() : null;
            InetAddress addr = sock != null ? sock.getInetAddress() : null;
            if (addr == null) {return "unknown";}
            return Addresses.toString(addr.getAddress(), sock.getPort());
        } catch (Exception e) {
            return "unknown";
        }
    }

    /**
     * <p>Get the remote address of this connection.
     *
     * @return the remote IP, or null if unavailable
     * @since 0.9.71+
     */
    private String getRemoteHost() {
        try {
            InetAddress addr = socket.socket().getInetAddress();
            return addr != null ? addr.getHostAddress() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * <p>Determine whether two connections belong to the same client, which is
     * what decides whether one of them may use a session nickname owned by
     * the other. Connections that authenticated share their username;
     * otherwise the remote address decides, so a session may be used by a
     * second connection from the same host but not by a host that merely
     * knows the nickname. All loopback addresses count as the same host.
     *
     * @param other the other connection's handler, may be null
     * @return true if this connection may act on the other's sessions
     * @since 0.9.71+
     */
    final boolean sameClient(SAMHandler other) {
        if (other == null || other == this) {return true;}
        return sameClient(authUser, other.authUser, getRemoteHost(), other.getRemoteHost());
    }

    /**
     * <p>Decide whether two SAM connections belong to the same client. When both
     * carry an authenticated user the user decides; otherwise the connections
     * are the same only if they come from the same address, with any loopback
     * address treated as the same host since the platform may report it in
     * several forms.
     *
     * @param myAuthUser authenticated user of this connection, may be null
     * @param otherAuthUser authenticated user of the other connection, may be null
     * @param myHost address of this connection, may be null
     * @param otherHost address of the other connection, may be null
     * @return true if the two connections belong to the same client
     * @since 0.9.71+
     */
    static boolean sameClient(String myAuthUser, String otherAuthUser,
                              String myHost, String otherHost) {
        if (myAuthUser != null && otherAuthUser != null) {return myAuthUser.equals(otherAuthUser);}
        if (myHost == null || otherHost == null) {return false;}
        if (myHost.equals(otherHost)) {return true;}
        return isLoopbackAddress(myHost) && isLoopbackAddress(otherHost);
    }

    /**
     * <p>Determine whether an address is a loopback address, in any of the
     * forms the platform may report it.
     *
     * @param host the address, may be null
     * @return true if it is a loopback address
     * @since 0.9.71+
     */
    static boolean isLoopbackAddress(String host) {
        if (host == null) {return false;}
        if (host.equals("::1") || host.equals("0:0:0:0:0:0:0:1") ||
            host.equals("::ffff:127.0.0.1")) {return true;}
        return host.startsWith("127.");
    }

    /**
     * <p>SAMHandler constructor (to be called by subclasses).
     *
     * @param s Socket attached to a SAM client
     * @param verMajor SAM major version to manage
     * @param verMinor SAM minor version to manage
     * @param i2cpProps properties to configure the I2CP connection (host, port, etc)
     * @param parent owning SAM bridge, which registers this handler as a live client on connect
     */
    protected SAMHandler(SocketChannel s, int verMajor, int verMinor,
                         Properties i2cpProps, SAMBridge parent) {
        _log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());
        socket = s;

        this.verMajor = verMajor;
        this.verMinor = verMinor;
        this.i2cpProps = i2cpProps;
        bridge = parent;
    }

    /**
     * <p>Log a session startup failure. During the first minute of uptime these
     * are expected - the router's client manager may not be listening yet - so
     * they are logged at warn with the uptime that explains them; after that
     * they are errors.
     *
     * @param e the error that stopped the session from starting - at WARN in its own
     *          words, at ERROR with its trace
     * @since 0.9.71+
     */
    protected void logSessionError(Exception e) {
        String what = "Starting the SAM session failed for the client at " + getRemoteAddrPort();
        long up = bridge.getUptime();
        if (up < 60 * 1000L) {
            // WARN, and no trace: in the first minute this is the client manager not
            // listening yet, and the frames under it are SAM's own startup path. The
            // exception's words are the finding; the ERROR arm below keeps its trace.
            if (_log.shouldWarn())
                _log.warn(what + " -> The router may not be ready yet (Uptime: " +
                          DataHelper.formatDuration(up) + ")" + Log.errorWords(e));
        } else {
            _log.error(what, e);
        }
    }

    /**
     * <p>Start handling the SAM connection, detaching a handling thread.
     * Subclasses (e.g. SAMv3Handler) may override to use a shared
     * thread pool instead of a dedicated thread.
     */
    public void startHandling() {
        thread = new I2PAppThread(this, getClass().getSimpleName());
        thread.start();
    }

    /**
     * <p>Actually handle the SAM protocol.
     */
    protected abstract void handle();

    /**
     * <p>Get the channel of the socket connected to the SAM client.
     *
     * @return the client socket, or null before it is accepted
     */
    protected final SocketChannel getClientSocket() {
        return socket;
    }

    /**
     * <p>Write a byte array on the handler's socket.  This method must
     * always be used when writing data, unless you really know what
     * you're doing.
     *
     * @param data A byte array to be written
     * @throws IOException if the client socket refuses or fails the write
     */
    protected final void writeBytes(ByteBuffer data) throws IOException {
        synchronized (socketWLock) {
            writeBytes(data, socket);
        }
    }

    /**
     * <p>Caller must synch.
     *
     * @param data the bytes to write
     * @param out the socket channel to write to
     * @throws IOException on write errors
     */
    private static void writeBytes(ByteBuffer data, SocketChannel out) throws IOException {
        while (data.hasRemaining()) out.write(data);
        // codeql[java/unsafe-cert-trust] flush of the authenticated TLS socket stream; not a trust decision
        out.socket().getOutputStream().flush();
    }

    /**
     * <p>If you're crazy enough to write to the raw socket, grab the write lock
     * with {@link #getWriteLock()}, synchronize against it, and write to the getOut().
     *
     * @return socket Write lock object
     */
    protected Object getWriteLock() { return socketWLock; }

    /**
     * <p>Write a string to the handler's socket.  This method must
     * always be used when writing strings, unless you really know what
     * you're doing.
     *
     * @param str A string to be written
     *
     * @return True if the string was successfully written, false otherwise
     */
    protected final boolean writeString(String str) {
        synchronized (socketWLock) {
            logReply(str);
            return writeString(str, socket);
        }
    }

    /**
     * <p>Log one reply to the SAM client. A reply that reports a result the
     * client will act on is worth a warn row; the rest of the conversation -
     * every PING REPLY, every successful status - is what a chatty client
     * generates continuously and belongs at debug.
     * <p>A failure reply is the protocol echo of a row the producer has already
     * written, so it is throttled per result code and written without the
     * {@code MESSAGE=} it carries. A live router wrote 592 pairs of these rows in
     * 592 minutes: {@code STREAM CONNECT to [qglp4jpr] failed -> Connection
     * failed: No LeaseSet for destination * Result: CANT_REACH_PEER} and then
     * {@code Reply to 127.0.0.1:33728 -> STREAM STATUS * Result: CANT_REACH_PEER *
     * Message: Connection failed: No LeaseSet for destination} - the same reason
     * twice, one row naming no destination at all, and the local port varying per
     * connection so no per-row key could ever collapse it. The producer's row keeps
     * the destination and the reason; this one keeps the result the client was
     * handed, and says how many of them the window holds.
     *
     * @param str the reply about to be written, not null
     * @since 0.9.72+
     */
    private void logReply(String str) {
        String result = errorStatus(str);
        boolean failure = result != null;
        if (failure ? !_log.shouldWarn() : !_log.shouldDebug()) {return;}
        String lead = "Reply to " + getRemoteAddrPort() + " -> ";
        if (failure) {
            _log.warnThrottled(REPLY_ROW_SUPPRESSOR, failureReplyKey(result),
                               replyRow(str, lead));
        } else {
            if (_log.shouldDebug())
                _log.debug(lead + loggable(str, lead.length()));
        }
    }

    /**
     * <p>The throttle key for a failure reply row - one per result code, not one per
     * reply. A row keyed on the reply text can never collapse: it carries the local
     * port, and a client reconnecting gets a new one every time. 584 distinct local
     * ports appeared on these rows in 592 minutes on a live router.
     *
     * @param result the SAM result code from {@link #errorStatus(String)}, non-null
     * @return the key to hand to the {@code *Throttled} log methods, never null
     * @since 0.9.72+
     */
    static String failureReplyKey(String result) {
        return "sam-failure-reply-" + result;
    }

    /**
     * <p>A failure reply as a row: the reply words and its result code, with the
     * {@code MESSAGE=} left off.
     * <p>The message is the exception text the producer of the failure logged a
     * moment earlier, on its own row, beside the destination it happened to - so on
     * the reply row it is a second copy of a finding already in the log, and it is
     * the half that pushes the row past the column.
     *
     * @param str the reply about to be written, not null
     * @param lead the row up to its first segment, including the local address
     * @return the row, never null
     * @since 0.9.72+
     */
    static String replyRow(String str, String lead) {
        return lead + loggable(dropMessage(str), lead.length());
    }

    /**
     * <p>The reply with its {@code MESSAGE=} parameter cut out, for the log only -
     * the wire text the client receives is untouched.
     * <p>The value is quoted in every reply the router writes, and an unquoted one
     * runs to the next space, so both forms are cut to their own end and nothing
     * after them goes with them.
     *
     * @param str the reply, not null
     * @return the reply without its message parameter, or {@code str} unchanged when
     *         it carries none
     * @since 0.9.72+
     */
    static String dropMessage(String str) {
        int at = str.indexOf("MESSAGE=");
        if (at < 0) {return str;}
        int end = at + "MESSAGE=".length();
        if (end < str.length() && str.charAt(end) == '"') {
            int q = str.indexOf('"', end + 1);
            end = q < 0 ? str.length() : q + 1;
        } else {
            int sp = str.indexOf(' ', end);
            end = sp < 0 ? str.length() : sp;
        }
        int from = at > 0 && str.charAt(at - 1) == ' ' ? at - 1 : at;
        return str.substring(0, from) + str.substring(end);
    }

    /**
     * <p>The result code of a SAM reply, when it is one the client will treat as
     * a failure.
     *
     * @param str the reply, not null
     * @return the result code, null when the reply reports success or carries no
     *         result at all, as PING REPLY and HELLO REPLY do
     */
    static String errorStatus(String str) {
        int at = str.indexOf("RESULT=");
        if (at < 0) {return null;}
        int from = at + 7;
        int end = from;
        while (end < str.length() && !Character.isWhitespace(str.charAt(end)) &&
               str.charAt(end) != '"') end++;
        String rv = str.substring(from, end);
        // CLOSING and QUIT are the two ends of a session shutting down by
        // request, not something the client did wrong
        if (rv.isEmpty() || rv.equals("OK") || rv.equals("PARTIAL_SUCCESS") ||
            rv.equals("CLOSING") || rv.equals("QUIT")) {
            return null;
        }
        return rv;
    }

    /**
     * <p>A SAM command or reply rendered for the log: the command words first,
     * then its parameters as key: value segments, put on a continuation line
     * before the row would pass {@value #LOG_LINE_MAX} characters. A private key
     * is never written - the log is readable by anyone with console access - only
     * its length. A full base64 destination becomes the destination's short
     * base32 hash, the form every other log line in the router uses for one,
     * whether it arrives as a parameter value or as a bare word; any other text
     * over {@value #LOG_VALUE_MAX} characters keeps its ends and
     * loses its middle. The wire text itself is untouched, this is only what the
     * log sees.
     *
     * @param str the command or reply, not null
     * @param used characters already on the log line before this text, so the
     *             wrapping accounts for the words the caller wrote there
     * @return the same text in log form, never null
     * @since 0.9.72+
     */
    static String loggable(String str, int used) {
        String s = str.trim();
        int len = s.length();
        StringBuilder buf = new StringBuilder(Math.min(len, 256));
        // Characters on the line being built, counting what the caller wrote
        int line = used;
        int i = skipBlanks(s, 0);
        // The command words, up to the first parameter
        while (i < len) {
            int end = tokenEnd(s, i);
            int eq = s.indexOf('=', i);
            if (eq >= 0 && eq < end) {break;}
            String word = shortenWord(s.substring(i, end));
            if (buf.length() > 0) {
                buf.append(' ');
                line++;
            }
            buf.append(word);
            line += word.length();
            i = skipBlanks(s, end);
        }
        while (i < len) {
            int tokEnd = tokenEnd(s, i);
            int eq = s.indexOf('=', i);
            String seg;
            if (eq < 0 || eq > tokEnd) {
                // a bare word between parameters, kept as it was sent
                seg = shortenWord(s.substring(i, tokEnd));
                i = skipBlanks(s, tokEnd);
            } else if (eq == i && eq + 1 >= tokEnd) {
                // A SAM v3 reply ends in ": =", the marker for "no error"
                seg = "Result: OK";
                i = skipBlanks(s, tokEnd);
            } else {
                // A quoted value runs past its spaces, so the quotes say where it ends
                int end = eq + 1;
                if (end < len && s.charAt(end) == '"') {
                    int q = s.indexOf('"', end + 1);
                    end = q < 0 ? len : q + 1;
                } else {
                    int sp = s.indexOf(' ', end);
                    end = sp < 0 ? len : sp;
                }
                String key = s.substring(i, eq);
                seg = displayKey(key) + ": " + displayValue(key, unquote(s.substring(eq + 1, end)));
                i = skipBlanks(s, end);
            }
            if (buf.length() > 0) {
                if (line + 3 + seg.length() > LOG_LINE_MAX) {
                    buf.append("\n* ");
                    line = 2;
                } else {
                    buf.append(" * ");
                    line += 3;
                }
            }
            buf.append(seg);
            line += seg.length();
        }
        return buf.toString();
    }

    /**
     * <p>A SAM command or reply rendered for a log line that starts with it.
     *
     * @param str the command or reply, not null
     * @return the same text in log form, never null
     */
    static String loggable(String str) {
        return loggable(str, 0);
    }

    /**
     * <p>A word that is not a {@code KEY=VALUE} parameter, shortened the way a
     * parameter value is. A SAM v3 reply is {@code <destination>: =}, so a full
     * base64 destination reaches the log as a bare word - over 500 characters of
     * it - and the row spends its whole budget repeating a destination the reader
     * only needs the short name of.
     *
     * @param word the word as sent, not null
     * @return the word unchanged when it is short enough, otherwise the
     *         destination's short base32 hash, or its first and last
     *         {@value #LOG_VALUE_TAIL} characters when it is not a destination,
     *         with the trailing {@code :} or {@code =} of the wire syntax kept
     * @since 0.9.72+
     */
    static String shortenWord(String word) {
        int end = word.length();
        while (end > 0 && (word.charAt(end - 1) == ':' || word.charAt(end - 1) == '=')) {
            end--;
        }
        String core = word.substring(0, end);
        if (core.length() <= LOG_VALUE_MAX) {return word;}
        return displayValue("", core) + word.substring(end);
    }

    /**
     * <p>A parameter value with its surrounding quotes removed, if it has them.
     *
     * @param val the value as sent
     * @return the value to write
     */
    private static String unquote(String val) {
        if (val.length() > 1 && val.charAt(0) == '"' && val.charAt(val.length() - 1) == '"') {
            return val.substring(1, val.length() - 1);
        }
        return val;
    }

    /**
     * <p>A parameter value as it goes in the log: secret material is replaced by
     * its length, a destination by its short base32 hash, and any other long
     * value by its first and last {@value #LOG_VALUE_TAIL} characters.
     * <p>
     * A {@code PASSWORD=} value is short enough that the length-based shortening
     * below never reaches it, so an {@code AUTH ADD} line that failed reached the
     * log with the account password in the clear - the log is readable by anyone
     * with console access.
     *
     * @param key the parameter's name, as sent
     * @param val the parameter's value, unquoted
     * @return the value to write
     */
    private static String displayValue(String key, String val) {
        String up = key.toUpperCase(Locale.US);
        // PRIV is a key by name; PASSWORD and SECRET are the SAM v3 AUTH
        // parameters, and neither is long enough to be shortened below.
        if (up.endsWith("PRIV") || up.equals("PASSWORD") || up.equals("SECRET")) {
            return "<not logged, " + val.length() + " characters>";
        }
        if (val.length() <= LOG_VALUE_MAX) {return val;}
        // A base64 destination is the only long value a SAM session sends, and
        // its hash is what identifies it; anything else keeps its ends
        if (val.length() >= DEST_MIN_LEN && val.length() <= DEST_MAX_LEN) {
            try {
                String label = SAMUtils.destLabel(new Destination(val));
                if (!SAMUtils.DEST_LABEL_UNKNOWN.equals(label)) {return label;}
            } catch (DataFormatException e) { /* not a destination, keep its ends */ }
        }
        return val.substring(0, LOG_VALUE_TAIL) + "..." + val.substring(val.length() - LOG_VALUE_TAIL);
    }

    /**
     * <p>A parameter name in prose form, {@code DESTINATION} as Destination.
     *
     * @param key the parameter's name, as sent
     * @return the name to write, PUB and PRIV spelled out
     */
    private static String displayKey(String key) {
        String up = key.toUpperCase(Locale.US);
        if (up.equals("PUB")) {return "Public";}
        if (up.equals("PRIV")) {return "Private";}
        if (up.isEmpty()) {return "Value";}
        return up.charAt(0) + up.substring(1).toLowerCase(Locale.US);
    }

    /**
     * <p>End of the token starting at from - a quoted run ends after its closing
     * quote, anything else ends at the next space.
     *
     * @param s the text, not null
     * @param from index of the first character of the token
     * @return index just past the token, at most the length of s
     */
    private static int tokenEnd(String s, int from) {
        if (s.charAt(from) == '"') {
            int q = s.indexOf('"', from + 1);
            return q < 0 ? s.length() : q + 1;
        }
        int sp = s.indexOf(' ', from);
        return sp < 0 ? s.length() : sp;
    }

    /**
     * <p>Index of the first character that is not a newline or a space.
     *
     * @param s the text, not null
     * @param from index to start at
     * @return index of the next character to render, at most the length of s
     */
    private static int skipBlanks(String s, int from) {
        int i = from;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\n' || s.charAt(i) == '\r')) i++;
        return i;
    }

    /** <p>A value this long or shorter is written to the log whole. */
    private static final int LOG_VALUE_MAX = 60;
    /** <p>Characters of an elided value kept at each end. */
    private static final int LOG_VALUE_TAIL = 8;
    /** <p>Longest rendered log line, the house limit for one row. */
    private static final int LOG_LINE_MAX = 100;
    /** <p>Shortest base64 that can be a destination, a DSA one. */
    private static final int DEST_MIN_LEN = 391;
    /** <p>Longest base64 a destination of any signature type reaches. */
    private static final int DEST_MAX_LEN = 1600;

    /**
     * <p>Failure reply rows for one result code allowed through before suppressing.
     * <p>Sits at how many replies of one code arrive inside the window below, so the two
     * pace the row together and a genuine burst of client errors is reported as it
     * happens. See {@link #REPLY_ROW_SUPPRESSOR}.
     */
    static final int REPLY_ROW_BURST = 10;

    /** <p>How long one result code's reply rows stay hidden, in ms. */
    static final long REPLY_ROW_WINDOW_MS = 10 * 60 * 1000L;

    /**
     * <p>Collapses the failure reply rows of one result code into a tally.
     * <p>The row cannot be keyed on its own text: it names the local port of the SAM
     * connection, and a client that reconnects gets a new one every time - 584 distinct
     * local ports appeared on these rows on a live router in 592 minutes. Keyed per
     * result code instead, the family is one condition per code. A live router wrote 592
     * {@code CANT_REACH_PEER} reply rows in those 592 minutes, exactly one a minute, each
     * a second copy of a {@code STREAM CONNECT} row written a millisecond earlier; a
     * ten-minute window writes 59, each standing for the replies it hid.
     *
     * @since 0.9.72+
     */
    static final LogSuppressor REPLY_ROW_SUPPRESSOR =
            new LogSuppressor(REPLY_ROW_BURST, REPLY_ROW_WINDOW_MS);

    /**
     * <p>Unsynchronized, use with caution.
     *
     * @param str the string to write
     * @param out the socket channel to write to
     * @return true on success
     */
    public static boolean writeString(String str, SocketChannel out) {
        try {
            writeBytes(ByteBuffer.wrap(DataHelper.getUTF8(str)), out);
        } catch (IOException e) {
            return false;
        }
        return true;
    }

    /**
     * <p>Close the socket connected to the SAM client.
     *
     * @throws IOException if the client socket cannot be closed
     */
    protected final void closeClientSocket() throws IOException {
            socket.close();
    }

    /**
     * <p>Stop the SAM handler, close the client socket,
     * unregister with the bridge.
     */
    public void stopHandling() {
        if (_log.shouldDebug())
            _log.debug("Stopping the SAM client at " + getRemoteAddrPort());
        synchronized (stopLock) {
            stopHandler = true;
        }
        try {
            closeClientSocket();
        } catch (IOException e) { /* ignored */ }
        bridge.unregister(this);
    }

    /**
     * <p>Should the handler be stopped?
     *
     * @return True if the handler should be stopped, false otherwise
     */
    protected final boolean shouldStop() {
        synchronized (stopLock) {
            return stopHandler;
        }
    }

    /**
     * <p>Get a string describing the handler.
     *
     * @return A String describing the handler;
     */
    @Override
    public final String toString() {
        return (this.getClass().getSimpleName()
                + " [Version " + verMajor + "." + verMinor
                + " - Client: "
                + this.socket.socket().getInetAddress().getHostAddress() + ":"
                + this.socket.socket().getPort() + "]");
    }

    /**
     * <p>Register with the bridge, call {@link #handle()},
     * unregister with the bridge.
     */
    public final void run() {
        bridge.register(this);
        try {
            handle();
        } finally {
            bridge.unregister(this);
        }
    }
}
