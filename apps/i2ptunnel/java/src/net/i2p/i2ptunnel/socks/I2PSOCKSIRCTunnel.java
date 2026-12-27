// License: GPLv2+ with I2PTunnel exception. See I2PTunnel.java and docs/LICENSES.md
package net.i2p.i2ptunnel.socks;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.i2ptunnel.I2PTunnel;
import net.i2p.i2ptunnel.Logging;
import net.i2p.i2ptunnel.irc.IrcInboundFilter;
import net.i2p.i2ptunnel.irc.IrcOutboundFilter;
import net.i2p.i2ptunnel.irc.IrcSession;
import net.i2p.socks.SOCKSException;
import net.i2p.util.EventDispatcher;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

/**
 * <p>SOCKS tunnel specialized for IRC traffic with I2P filtering and security.
 * <p>
 * This class extends I2PSOCKSTunnel to provide IRC-specific filtering
 * through I2PTunnelIRCClient filters, combining the flexibility of SOCKS
 * (dynamic destination specification) with IRC security features. It applies
 * inbound and outbound IRC filters to protect against common IRC attacks
 * and ensure proper IRC protocol handling.
 * <p>
 * This allows users to connect to any IRC server through I2P without
 * pre-configuring individual tunnels for each server, while maintaining
 * the security benefits of IRC-specific filtering.
 *
 * @since 0.7.12
 */
public class I2PSOCKSIRCTunnel extends I2PSOCKSTunnel {

    /** <p>Hands out the client number for each new connection. */
    private static final AtomicInteger __clientId = new AtomicInteger();

    /**
     * <p>Construct a SOCKS IRC tunnel.
     *
     * @param localPort the local port to listen on
     * @param l the logging instance
     * @param ownDest true if the tunnel has its own destination
     * @param notifyThis the event dispatcher for notifications
     * @param tunnel the I2P tunnel
     * @param pkf private key file name or null for transient key
     */
    public I2PSOCKSIRCTunnel(int localPort, Logging l, boolean ownDest, EventDispatcher notifyThis, I2PTunnel tunnel, String pkf) {
        super(localPort, l, ownDest, notifyThis, tunnel, pkf);
        setName("SocksIRC");
    }

    /**
     * <p>Same as in {@link I2PSOCKSTunnel}, but run the filters from I2PTunnelIRCClient
     * instead of I2PTunnelRunner.
     */
    @Override
    protected void clientConnectionRun(Socket s) {
        I2PSocket destSock = null;
        try {
            try {
                s.setSoTimeout(INITIAL_SO_TIMEOUT);
            } catch (SocketException ioe) { /* ignored */ }
            SOCKSServer serv = SOCKSServerFactory.createSOCKSServer(_context, s, getTunnel().getClientOptions());
            Socket clientSock = serv.getClientSocket();
            try {
                s.setSoTimeout(0);
            } catch (SocketException ioe) { /* ignored */ }
            destSock = serv.getDestinationI2PSocket(this);
            StringBuffer expectedPong = new StringBuffer();
            int id = __clientId.incrementAndGet();
            // One record for both filters: a SOCKS IRC session ends once, and the
            // filter that sees the break is the one that reports it.
            IrcSession session = new IrcSession(_log, null);
            Thread in = new I2PAppThread(new IrcInboundFilter(clientSock, destSock, expectedPong,
                                                              _log, null, session),
                                         "SocksIRCI" + ThreadNames.seq(id), true);
            in.start();
            Runnable out = new IrcOutboundFilter(clientSock, destSock, expectedPong, _log, null, session);
            out.run();
        } catch (SOCKSException e) {
            if (_log.shouldWarn())
                _log.warn("The SOCKS IRC connection failed -> Closing the socket" + Log.errorWords(e));
        } finally {
            // only because we are running it inline
            closeSocket(s);
            if (destSock != null) try { destSock.close(); } catch (IOException ioe) { /* ignored */ }
        }
    }
}
