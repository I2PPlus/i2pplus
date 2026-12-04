package net.i2p.i2ptunnel.irc;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;

import java.nio.charset.StandardCharsets;
/**
 * Thread to do outbound filtering.
 * Moved from I2PTunnelIRCClient.java.
 *
 * @since 0.8.9
 */
public class IrcOutboundFilter implements Runnable {

    /** The local IRC client's socket. */
    private final Socket local;
    /** The I2P socket to the IRC server. */
    private final I2PSocket remote;
    /** Holds the PONG token expected back from the IRC server, staged by the outbound filter's PING rewrite. */
    private final StringBuffer expectedPong;
    /** Logger for this class. */
    private final Log _log;
    /** Rewrites DCC lines for I2P addresses. */
    private final DCCHelper _dccHelper;

    /**
     * Create an outbound filter without DCC support.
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
     * Create an outbound filter with optional DCC support.
     *
     * @param lcl the local socket
     * @param rem the remote I2P socket
     * @param pong buffer for expected PONG responses
     * @param log logger used for filter messages
     * @param helper may be null
     * @since 0.8.9
     */
    public IrcOutboundFilter(Socket lcl, I2PSocket rem, StringBuffer pong, Log log, DCCHelper helper) {
        local = lcl;
        remote = rem;
        expectedPong = pong;
        _log = log;
        _dccHelper = helper;
    }

    /**
     * Run the outbound filter loop. Reads lines from the local socket,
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
                    if(inmsg==null)
                        break;
                    lastLineAt = System.currentTimeMillis();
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
                    // One row, at WARN, no stack trace: a teardown is not a defect, and
                    // the exception's class is the diagnosis - SocketTimeoutException is
                    // our own read timeout, SocketException is the client hanging up, and
                    // IOException: Socket closed means the other filter got here first.
                    // The old WARN branch printed none of that.
                    String row = "[IRC Client] " +
                                 (toServer ? "Server write" : "Client read") +
                                 " failed -> " + IRCFilter.failureReason(e1) +
                                 " * Idle: " +
                                 DataHelper.formatDuration(System.currentTimeMillis() - lastLineAt);
                    if (_log.shouldDebug())
                        _log.debug(row, e1);
                    else
                        _log.warn(row);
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
