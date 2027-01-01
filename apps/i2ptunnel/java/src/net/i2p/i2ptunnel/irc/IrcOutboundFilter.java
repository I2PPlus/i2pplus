package net.i2p.i2ptunnel.irc;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.util.Log;

import java.nio.charset.StandardCharsets;
/**
 * <p>Thread to do outbound filtering.
 * Moved from I2PTunnelIRCClient.java.
 *
 * @since 0.8.9
 */
public class IrcOutboundFilter implements Runnable {

    /** <p>The local IRC client's socket. */
    private final Socket local;
    /** <p>The I2P socket to the IRC server. */
    private final I2PSocket remote;
    /** <p>Holds the PONG token expected back from the IRC server, staged by the outbound filter's PING rewrite. */
    private final StringBuffer expectedPong;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Rewrites DCC lines for I2P addresses. */
    private final DCCHelper _dccHelper;
    /** <p>Shared teardown bookkeeping for the session this filter shares with the other one. */
    private final IrcSession _session;

    /**
     * <p>Create an outbound filter without DCC support.
     *
     * @param lcl the local socket
     * @param rem the remote I2P socket
     * @param pong buffer for expected PONG responses
     * @param log logger used for filter messages
     */
    public IrcOutboundFilter(Socket lcl, I2PSocket rem, StringBuffer pong, Log log) {
        this(lcl, rem, pong, log, null);
    }

    /**
     * <p>Create an outbound filter with optional DCC support.
     *
     * @param lcl the local socket
     * @param rem the remote I2P socket
     * @param pong buffer for expected PONG responses
     * @param log logger used for filter messages
     * @param helper may be null
     * @since 0.8.9
     */
    public IrcOutboundFilter(Socket lcl, I2PSocket rem, StringBuffer pong, Log log, DCCHelper helper) {
        this(lcl, rem, pong, log, helper, new IrcSession(log, null));
    }

    /**
     * <p>Create an outbound filter sharing one session record with the inbound
     * filter, so the session is reported once however it ends.
     *
     * @param lcl the local socket
     * @param rem the remote I2P socket
     * @param pong buffer for expected PONG responses
     * @param log logger used for filter messages
     * @param helper may be null
     * @param session the record shared with the inbound filter, never null
     * @since 0.9.72+
     */
    public IrcOutboundFilter(Socket lcl, I2PSocket rem, StringBuffer pong, Log log, DCCHelper helper,
                             IrcSession session) {
        local = lcl;
        remote = rem;
        expectedPong = pong;
        _log = log;
        _dccHelper = helper;
        _session = session;
    }

    /**
     * <p>Run the outbound filter loop. Reads lines from the local socket,
     * applies outbound filtering, and writes allowed messages to the remote I2P socket.
     */
    @Override
    public void run() {
        BufferedReader in;
        OutputStream output;
        try {
            in = new BufferedReader(new InputStreamReader(local.getInputStream(), StandardCharsets.ISO_8859_1));
            output=remote.getOutputStream();
        } catch (IOException e) {
            if (_log.shouldWarn())
                _log.warn("[IRC Client] Outbound streams not opened -> " + IRCFilter.failureReason(e));
            return;
        }
        if (_log.shouldDebug())
            _log.debug("[IRC Client] Outbound Filter: Running");
        // When the session last carried a line, and whether the failure below was on
        // the read from the client or the write to the server: the two failures want
        // naming differently, and the age says how long the client has been quiet.
        long lastLineAt = System.currentTimeMillis();
        boolean toServer = false;
        try {
            while(true)
            {
                try {
                    String inmsg = in.readLine();
                    if(inmsg==null) {
                        // EOF from the local IRC client: the client program closed
                        // its socket, so the session ends from this end.
                        _session.end("IRC client closed the connection",
                                     System.currentTimeMillis() - lastLineAt);
                        break;
                    }
                    lastLineAt = System.currentTimeMillis();
                    _session.lineOut();
                    if(inmsg.endsWith("\r"))
                        inmsg=inmsg.substring(0,inmsg.length()-1);
                    String outmsg = IRCFilter.outboundFilter(inmsg, expectedPong, _dccHelper);
                    if(outmsg!=null)
                    {
                        // The line is logged at DEBUG only: an IRC session is a line
                        // per keystroke of channel traffic, and the client's own lines
                        // carry its password in the clear (PRIVMSG NickServ :IDENTIFY).
                        if(!inmsg.equals(outmsg)) {
                            _log.warnThrottled("irc-outbound-rewritten",
                                               "[IRC Client] Outbound message rewritten -> " + outmsg +
                                               " * Was: " + inmsg);
                        } else if (_log.shouldDebug() && !IRCFilter.isChatter(outmsg)) {
                            _log.debug("[IRC Client] Outbound message -> " + IRCFilter.echo(outmsg));
                        }
                        outmsg = outmsg + "\r\n"; // rfc1459 sec. 2.3
                        toServer = true;
                        output.write(outmsg.getBytes(StandardCharsets.ISO_8859_1));
                        // save 250 ms in streaming
                        // Check ready() so we don't split the initial handshake up into multiple streaming messages
                        if (!in.ready())
                            output.flush();
                        toServer = false;
                    } else {
                        _log.warnThrottled("irc-outbound-blocked",
                                           "[IRC Client] Outbound message blocked -> " + inmsg);
                    }
                } catch (IOException e1) {
                    // One row per session, not one per filter: the exception's
                    // class and cause are the diagnosis - SocketTimeoutException
                    // is our own read timeout, SocketException is the client
                    // hanging up, and "Socket closed" means the other filter
                    // ended the session first, so this failure is only its echo.
                    if (IRCFilter.isLocalClose(e1)) {
                        if (_log.shouldDebug())
                            _log.debug("[IRC Client] " + (toServer ? "Server write" : "Client read") +
                                       " failed -> The other filter ended the session", e1);
                    } else {
                        if (_log.shouldDebug())
                            _log.debug("[IRC Client] " + (toServer ? "Server write" : "Client read") +
                                       " failed", e1);
                        _session.end(IRCFilter.failureReason(e1),
                                     System.currentTimeMillis() - lastLineAt);
                    }
                    break;
                }
            }
        } catch (RuntimeException re) {
            // Unexpected - a filter bug - so this is the one place the trace is wanted.
            _log.error("[IRC Client] Outbound filtering failed", re);
        } finally {
            try { remote.close(); } catch (IOException e) { /* ignored */ }
        }
        if (_log.shouldDebug())
            _log.debug("[IRC Client] Outbound Filter: Stopped");
    }
}
