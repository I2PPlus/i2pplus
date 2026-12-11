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
            _log.info(msg);
        } else if (arg0 != null && arg1 == null && arg0 instanceof Throwable) {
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
            _log.debug(msg);
        } else if (arg0 != null && arg1 == null && arg0 instanceof Throwable) {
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
