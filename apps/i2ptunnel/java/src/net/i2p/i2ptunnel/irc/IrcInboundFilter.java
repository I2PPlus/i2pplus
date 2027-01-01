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
 * <p>Thread to do inbound filtering.
 * Moved from I2PTunnelIRCClient.java.
 *
 * @since 0.8.9
 */
public class IrcInboundFilter implements Runnable {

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
    /** <p>MOTD lines counted since the last summary row, reset at numeric 376. */
    private int _motdLines;

    /**
     * <p>Create an inbound filter without DCC support.
     *
     * @param lcl the local socket
     * @param rem the remote I2P socket
     * @param pong buffer for expected PONG responses
     * @param log the logger used for filtered-line and error reporting
     */
    public IrcInboundFilter(Socket lcl, I2PSocket rem, StringBuffer pong, Log log) {
        this(lcl, rem, pong, log, null);
    }

    /**
     * <p>Create an inbound filter with optional DCC support.
     *
     * @param lcl the local socket allowed messages are written to
     * @param rem the remote I2P socket lines are read from
     * @param pong buffer for expected PONG responses, to identify our own IRC session
     * @param log the logger for filtered-line and error reporting
     * @param helper may be null
     * @since 0.8.9
     */
    public IrcInboundFilter(Socket lcl, I2PSocket rem, StringBuffer pong, Log log, DCCHelper helper) {
        this(lcl, rem, pong, log, helper, new IrcSession(log, null));
    }

    /**
     * <p>Create an inbound filter sharing one session record with the outbound
     * filter, so the session is reported once however it ends.
     *
     * @param lcl the local socket allowed messages are written to
     * @param rem the remote I2P socket lines are read from
     * @param pong buffer for expected PONG responses, to identify our own IRC session
     * @param log the logger for filtered-line and error reporting
     * @param helper may be null
     * @param session the record shared with the outbound filter, never null
     * @since 0.9.72+
     */
    public IrcInboundFilter(Socket lcl, I2PSocket rem, StringBuffer pong, Log log, DCCHelper helper,
                            IrcSession session) {
        local = lcl;
        remote = rem;
        expectedPong = pong;
        _log = log;
        _dccHelper = helper;
        _session = session;
    }

    /**
     * <p>Run the inbound filter loop. Reads lines from the remote I2P socket,
     * applies inbound filtering, and writes allowed messages to the local socket.
     */
    @Override
    public void run() {
        BufferedReader in;
        OutputStream output;
        try {
            in = new BufferedReader(new InputStreamReader(remote.getInputStream(), StandardCharsets.ISO_8859_1));
            output=local.getOutputStream();
        } catch (IOException e) {
            if (_log.shouldWarn())
                _log.warn("[IRC Client] Inbound streams not opened -> " + IRCFilter.failureReason(e));
            return;
        }
        if (_log.shouldDebug())
            _log.debug("[IRC Client] Inbound Filter: Running");
        // When the session last carried a line, and whether the failure below was on
        // the read from the server or the write to the client: the age is what tells a
        // read timeout from a peer that hung up, and the two failures want naming
        // differently.
        long lastLineAt = System.currentTimeMillis();
        boolean toClient = false;
        try {
            while(true)
            {
                try {
                    String inmsg = in.readLine();
                    if(inmsg == null) {
                        // EOF from the IRC server: the peer closed the stream.
                        // This is the teardown an IRC client reports as "Remote
                        // host closed socket", and it used to leave no row at all.
                        _session.end("IRC server closed the stream",
                                     System.currentTimeMillis() - lastLineAt);
                        break;
                    }
                    lastLineAt = System.currentTimeMillis();
                    _session.lineIn();
                    if(inmsg.endsWith("\r"))
                        inmsg=inmsg.substring(0,inmsg.length()-1);
                    String outmsg = IRCFilter.inboundFilter(inmsg, expectedPong, _dccHelper);
                    if(outmsg != null)
                    {
                        if(!inmsg.equals(outmsg)) {
                            _log.warnThrottled("irc-inbound-rewritten",
                                               "[IRC Client] Inbound message rewritten -> " + outmsg +
                                               " * Was: " + inmsg);
                        } else {
                            if (_log.shouldDebug())
                                logInboundEcho(outmsg);
                        }
                        outmsg = outmsg + "\r\n";   // rfc1459 sec. 2.3
                        toClient = true;
                        output.write(outmsg.getBytes(StandardCharsets.ISO_8859_1));
                        // probably doesn't do much but can't hurt
                        if (!in.ready())
                            output.flush();
                        toClient = false;
                    } else {
                        _log.warnThrottled("irc-inbound-blocked",
                                           "[IRC Client] Inbound message blocked -> " + inmsg);
                    }
                } catch (IOException e1) {
                    // One row per session, not one per filter: whichever filter
                    // notices the break first closes the socket, and the other one
                    // then fails with "Socket closed" as an echo of it. The
                    // exception's class and cause are the diagnosis -
                    // SocketTimeoutException is our own read timeout, a cause of
                    // "Connection reset" is the peer, "Inactivity timeout" is
                    // streaming giving up on the path.
                    if (IRCFilter.isLocalClose(e1)) {
                        if (_log.shouldDebug())
                            _log.debug("[IRC Client] " + (toClient ? "Client write" : "Server read") +
                                       " failed -> The other filter ended the session", e1);
                    } else {
                        if (_log.shouldDebug())
                            _log.debug("[IRC Client] " + (toClient ? "Client write" : "Server read") +
                                       " failed", e1);
                        _session.end(IRCFilter.failureReason(e1),
                                     System.currentTimeMillis() - lastLineAt);
                    }
                    break;
                }
            }
        } catch (RuntimeException re) {
            _log.error("[IRC Client] Inbound filtering failed", re);
        } finally {
            try { in.close(); } catch (IOException e) { /* ignored */ }
            try { local.close(); } catch(IOException e) { /* ignored */ }
        }
        if(_log.shouldDebug())
            _log.debug("[IRC Client] Inbound Filter: Stopped");
    }

    /**
     * <p>Echo one inbound line the filter passed through unchanged.
     * <p>The MOTD block is counted and reported once, at its numeric 376, and
     * lines the filter only forwards are not echoed at all: 480 of the 849 echo
     * rows in a 75-minute window were the 372 lines of one server's message of
     * the day, each saying only that the server had a line.
     *
     * @param line the line about to be written to the client, non-null
     * @since 0.9.72+
     */
    private void logInboundEcho(String line) {
        if (IRCFilter.isMotd(line)) {
            _motdLines++;
            if (IRCFilter.isMotdEnd(line)) {
                if (_log.shouldDebug())
                    _log.debug("[IRC Client] MOTD received -> " + _motdLines + " lines");
                _motdLines = 0;
            }
            return;
        }
        if (IRCFilter.isChatter(line)) {return;}
        if (_log.shouldDebug())
            _log.debug("[IRC Client] Inbound message -> " + IRCFilter.echo(line));
    }
}
