// ========================================================================
// Copyright 2004-2005 Mort Bay Consulting Pty. Ltd.
// ------------------------------------------------------------------------
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
// ========================================================================

package net.i2p.jetty;

import java.nio.channels.ClosedChannelException;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.log.Logger;

/**
 * <p>Modified from Jetty 6.1.26 StdErrLog.java and Slf4jLog.java
 *
 * Usage: org.eclipse.log.Log.setLog(new I2PLogger(ctx));
 *
 * @since Jetty 6
 */
public class I2PLogger implements Logger {
    /** <p>The I2P logger messages go to. */
    private final Log _log;

    /** <p>Builds the formatted message. */
    private final StringBuilder _buffer = new StringBuilder();


    /**
     * <p>Construct a logger against the global application context.
     */
    public I2PLogger() {
        this(I2PAppContext.getGlobalContext());
    }

    /**
     * <p>Construct a logger against a specific application context.
     *
     * @param ctx the I2P application context
     */
    public I2PLogger(I2PAppContext ctx) {
        _log = ctx.logManager().getLog(Server.class);
        if (System.getProperty("DEBUG") != null)
            setDebugEnabled(true);
    }

    public boolean isDebugEnabled() {
        return _log.shouldDebug();
    }

    public void setDebugEnabled(boolean enabled) {
        if (enabled)
            _log.setMinimumPriority(Log.DEBUG);
        else
            // LogManager.getDefaultLimit() returns a String, not worth it
            _log.setMinimumPriority(Log.ERROR);
    }

    /**
     * <p>Throwable when it is the only non-null argument
     * together with the formatted line
     *
     * @param msg the message to log @param arg0 first arg @param arg1 second arg
     * @param arg0 substituted for the first {} placeholder in msg, or logged as the
     * @param arg1 substituted for the second {} placeholder, or logged as the throwable
     */
    public void info(String msg,Object arg0, Object arg1) {
        if (arg0 == null && arg1 == null) {
            if (_log.shouldInfo())
                _log.info(msg);
        } else if (arg0 != null && arg1 == null && arg0 instanceof Throwable) {
            if (_log.shouldInfo())
                _log.info(msg, (Throwable) arg0);
        } else if (_log.shouldInfo()) {
            synchronized(_buffer) {
                format(msg,arg0,arg1);
                if (arg1 != null && arg1 instanceof Throwable)
                    _log.info(_buffer.toString(), (Throwable) arg1);
                else
                    _log.info(_buffer.toString());
            }
        }
    }

    /**
     * <p>Log a debug message with a throwable.
     *
     * @param msg the message to log @param th the throwable
     */
    public void debug(String msg,Throwable th) {
        if (_log.shouldDebug())
            _log.debug(msg,th);
    }

    /**
     * <p>Throwable when it is the only non-null argument
     * together with the formatted line
     *
     * @param msg the message to log @param arg0 first arg @param arg1 second arg
     * @param arg0 substituted for the first {} placeholder in msg, or logged as the
     * @param arg1 substituted for the second {} placeholder, or logged as the throwable
     */
    public void debug(String msg,Object arg0, Object arg1) {
        if (arg0 == null && arg1 == null) {
            if (_log.shouldDebug())
                _log.debug(msg);
        } else if (arg0 != null && arg1 == null && arg0 instanceof Throwable) {
            if (_log.shouldDebug())
                _log.debug(msg, (Throwable) arg0);
        } else if (_log.shouldDebug()) {
            synchronized(_buffer) {
                format(msg,arg0,arg1);
                if (arg1 != null && arg1 instanceof Throwable)
                    _log.debug(_buffer.toString(), (Throwable) arg1);
                else
                    _log.debug(_buffer.toString());
            }
        }
    }

    /**
     * <p>Throwable when it is the only non-null argument
     * together with the formatted line
     *
     * @param msg the message to log @param arg0 first arg @param arg1 second arg
     * @param arg0 substituted for the first {} placeholder in msg, or logged as the
     * @param arg1 substituted for the second {} placeholder, or logged as the throwable
     */
    public void warn(String msg,Object arg0, Object arg1) {
        if (arg0 == null && arg1 == null) {
            if (_log.shouldWarn())
                _log.warn(msg);
        } else if (arg0 != null && arg1 == null && arg0 instanceof Throwable) {
            warn(msg, (Throwable) arg0);
        } else if (_log.shouldWarn()) {
            synchronized(_buffer) {
                format(msg,arg0,arg1);
                if (arg1 != null && arg1 instanceof Throwable)
                    _log.warn(_buffer.toString(), (Throwable) arg1);
                else
                    _log.warn(_buffer.toString());
            }
        }
    }

    public void warn(String msg, Throwable th) {
        // Jetty's async-completion row is a URI and an exception chain and nothing
        // else, and the chain says the same thing three times over: an IOException
        // whose message is a TimeoutException whose message repeats it. What the
        // reader needs is that the request timed out, on which host, and how long
        // the wait was - the path is the part that never varies between one
        // occurrence and the next, and the tracker endpoint renews this row every
        // 30s while its upstream is down, so it is throttled per host.
        String row = idleTimeoutRow(msg, th);
        if (row != null) {
            _log.warnThrottled("jetty-idle-timeout:" + hostOf(msg), row);
            return;
        }
        // some of these are serious, some aren't
        // no way to get it right
        if (th != null) {
            if (_log.shouldWarn())
                _log.warn(msg, th);
            else if (!(th instanceof ClosedChannelException))
                _log.logAlways(Log.WARN, msg + ": " + th);
        } else {
            _log.logAlways(Log.WARN, msg);
        }
    }

    /**
     * <p>The words Jetty puts in the exception it fails an async request with when
     * the idle timer fires: "Idle timeout expired: 30000/30000 ms". Matched in the
     * whole exception chain, because by the time the failure reaches the logger it
     * is usually wrapped - an {@link java.io.IOException} whose message is the
     * {@link java.util.concurrent.TimeoutException} that carries the words.
     *
     * @since 0.9.72+
     */
    private static final String IDLE_TIMEOUT = "Idle timeout expired";

    /**
     * <p>Pure decision: the condensed row for a Jetty idle-timeout warning, or null
     * when this warning is about something else and must keep its exception.
     * <p>Only the host is kept from the URI. Jetty hands over the request URI, and
     * for a proxied or virtual-hosted console the path is the same endpoint
     * repeating, so the path adds a line of noise and the host is the whole
     * finding. The limit is the idle half of Jetty's {@code idle/total} pair - the
     * one that fired - and it is dropped entirely when the message carries no
     * number rather than printed as a guess.
     *
     * @param uri the request URI as Jetty renders it, {@code //host/path} for a
     *            request with no scheme; may be null
     * @param th the failure Jetty is reporting; may be null
     * @return the one-line row, or null if this is not an idle timeout
     * @since 0.9.72+
     */
    static String idleTimeoutRow(String uri, Throwable th) {
        boolean found = false;
        long limitMs = -1;
        Throwable t = th;
        // The words are usually two layers down: Jetty's TimeoutException is handed
        // to the channel, which fails the request with an IOException carrying it.
        // Bounded, and a self-referential cause ends the walk too.
        for (int depth = 0; t != null && depth < MAX_CAUSE_DEPTH; depth++) {
            String text = t.toString();
            int at = text.indexOf(IDLE_TIMEOUT);
            if (at >= 0) {
                found = true;
                limitMs = idleLimitMs(text, at + IDLE_TIMEOUT.length());
                break;
            }
            Throwable next = t.getCause();
            if (next == t) {break;}
            t = next;
        }
        if (!found) {return null;}
        String head = "Idle timeout expired -> Ending the request";
        String host = hostOf(uri);
        String limit = limitMs > 0 ? " * Limit: " + DataHelper.formatDuration(limitMs) : "";
        // The host leads when it fits: it is the part a reader acts on. A
        // destination-length host - a b32.i2p address is 60 characters - is one
        // indivisible value, so it moves to a continuation line rather than pushing
        // the row past the log page.
        int oneLine = head.length() + host.length() + HOST_SEGMENT.length() + limit.length();
        if (oneLine <= MAX_ROW_CHARS) {
            return head + HOST_SEGMENT + host + limit;
        }
        return head + limit + "\n* Host: " + host;
    }

    /** <p>How far down a throwable chain the idle-timeout words are looked for. */
    private static final int MAX_CAUSE_DEPTH = 10;

    /** <p>The segment naming the host on the row. */
    private static final String HOST_SEGMENT = " * Host: ";

    /** <p>The width one rendered row may not exceed, per the house logging rules. */
    private static final int MAX_ROW_CHARS = 100;

    /**
     * <p>Pure decision: the milliseconds Jetty printed after its idle-timeout
     * words, from the first run of digits that follows them - the idle timeout,
     * which is the first half of its {@code 30000/30000 ms} pair. A number with a
     * minus sign in front of it is Jetty's "no timeout" sentinel, not a limit, so
     * it is not read as one and the row prints no limit instead.
     *
     * @param text the text carrying the number, normally {@code Throwable.toString()}
     * @param from the index to start looking at, just past the marker words
     * @return the value in ms, or -1 when no number follows the marker
     * @since 0.9.72+
     */
    static long idleLimitMs(String text, int from) {
        int i = from;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (Character.isDigit(c) && (i == 0 || text.charAt(i - 1) != '-')) {break;}
            i++;
        }
        int start = i;
        while (i < text.length() && Character.isDigit(text.charAt(i))) {i++;}
        if (start == i) {return -1;}
        try {
            return Long.parseLong(text.substring(start, i));
        } catch (NumberFormatException re) {
            return -1;
        }
    }

    /**
     * <p>Pure decision: the host part of the request URI Jetty reports.
     * <p>Jetty renders the URI of a failed async request without a scheme, as
     * {@code //host/path}, and a connector may hand over
     * {@code scheme://host:port/path} instead. The port is dropped: it is the
     * connector's own, the same on every row this router writes. A URI with no
     * authority at all - a bare path - is returned unchanged, because then the
     * path is the only thing identifying the request.
     *
     * @param uri the URI as Jetty hands it over; may be null
     * @return the host, or {@code "unknown"} when there is nothing to name
     * @since 0.9.72+
     */
    static String hostOf(String uri) {
        if (uri == null) {return "unknown";}
        String s = uri.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        } else if (s.startsWith("//")) {
            s = s.substring(2);
        } else {
            return s.isEmpty() ? "unknown" : s;
        }
        int cut = s.length();
        int slash = s.indexOf('/');
        if (slash >= 0 && slash < cut) {cut = slash;}
        int colon = s.indexOf(':');
        if (colon >= 0 && colon < cut) {cut = colon;}
        s = s.substring(0, cut);
        return s.isEmpty() ? "unknown" : s;
    }

    /**
     * <p>Writes one message with two arguments.
     *
     * @param msg the message to log with placeholders
     * @param arg0 the first argument
     * @param arg1 the second argument
     */
    private void format(String msg, Object arg0, Object arg1) {
        _buffer.setLength(0);
        int i0=msg==null?-1:msg.indexOf("{}");
        int i1=i0<0?-1:msg.indexOf("{}",i0+2);

        if (i0>=0)
        {
            format(msg.substring(0,i0));
            format(String.valueOf(arg0==null?"null":arg0));

            if (i1>=0)
            {
                format(msg.substring(i0+2,i1));
                format(String.valueOf(arg1==null?"null":arg1));
                format(msg.substring(i1+2));
            }
            else
            {
                format(msg.substring(i0+2));
                if (arg1!=null)
                {
                    _buffer.append(' ');
                    format(String.valueOf(arg1));
                }
            }
        }
        else
        {
            format(msg);
            if (arg0!=null)
            {
                _buffer.append(' ');
                format(String.valueOf(arg0));
            }
            if (arg1!=null)
            {
                _buffer.append(' ');
                format(String.valueOf(arg1));
            }
        }
    }

    /**
     * <p>Writes one message with no arguments.
     *
     * @param msg the message to log
     */
    private void format(String msg) {
        if (msg == null)
            _buffer.append("null");
        else
            _buffer.append(msg);
    }

    public Logger getLogger(String name) {
            return this;
    }

    @Override
    public String toString() {
        return "I2PLogger";
    }

    /**
     * <p>No-op, required by the Jetty logger interface.
     *
     * @since Jetty 7
     */
    public void ignore(Throwable ignored) {
            debug("IGNORED", ignored);
    }

    /**
     * <p>Log a throwable at debug level.
     *
     * @since Jetty 7
     */
    public void debug(Throwable thrown) {
            debug("", thrown);
    }

    /**
     * <p>Log a formatted debug message.
     *
     * @since Jetty 7
     */
    public void debug(String msg, Object... args) {
            Object a1 = args.length > 0 ? args[0] : null;
            Object a2 = args.length > 1 ? args[1] : null;
            debug(msg, a1, a2);
    }

    /**
     * <p>Log a throwable at info level.
     *
     * @since Jetty 7
     */
    public void info(Throwable thrown) {
            info("", thrown);
    }

    /**
     * <p>Log a formatted info message.
     *
     * @since Jetty 7
     */
    public void info(String msg, Object... args) {
            Object a1 = args.length > 0 ? args[0] : null;
            Object a2 = args.length > 1 ? args[1] : null;
            info(msg, a1, a2);
    }

    /**
     * <p>Log an info message with a throwable.
     *
     * @since Jetty 7
     */
    public void info(String msg, Throwable th) {
        if (_log.shouldInfo())
            _log.info(msg,th);
    }

    /**
     * <p>Log a throwable at warn level.
     *
     * @since Jetty 7
     */
    public void warn(Throwable thrown) {
            warn("", thrown);
    }

    /**
     * <p>Log a formatted warn message.
     *
     * @since Jetty 7
     */
    public void warn(String msg, Object... args) {
            Object a1 = args.length > 0 ? args[0] : null;
            Object a2 = args.length > 1 ? args[1] : null;
            warn(msg, a1, a2);
    }

    /**
     * <p>Return the logger's name, as Jetty reports it.
     * @return the logger's class name, "net.i2p.jetty.I2PLogger"
     * @since Jetty 7
     */
    public String getName() {
        return "net.i2p.jetty.I2PLogger";
    }

    /**
     * <p>Log a debug message with one argument.
     *
     * @since Jetty 9
     */
    public void debug(String msg, long arg) {
        debug(msg, Long.valueOf(arg), null);
    }
}
