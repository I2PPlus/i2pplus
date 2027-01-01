package net.i2p.router.transport.udp;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.FIFOBandwidthLimiter;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Receives raw UDP datagrams off the wire as fast as possible, controlled by
 * the bandwidth limiter and the router's throttle. Pushes received packets
 * into the PacketHandler queue.
 * <p>
 * There is a UDPReceiver for each UDPEndpoint. It contains a thread but no queue.
 * Received packets are queued in the common PacketHandler queue.
 */
class UDPReceiver {

    /**
     * <p>Stem of the receiver thread's name. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, so the
     * name here and the Tuner's stage table are one fact, not two that can
     * drift.
     *
     * @since 0.9.72+
     */
    static final String THREAD_NAME_PREFIX = "UDPReceiver";

    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the UDP receiver. */
    private final Log _log;
    /** <p>The socket being read. */
    private final DatagramSocket _socket;
    /** <p>Thread name of the receiver. */
    private String _name;
    /** <p>True while the receiver should run. */
    private volatile boolean _keepRunning;
    /** <p>The thread reading the socket. */
    private final Runner _runner;
    /** <p>The transport that owns this receiver. */
    private final UDPTransport _transport;
    /** <p>Handler of the received packets. */
    private final PacketHandler _handler;
    /** <p>Listener for the socket events. */
    private final SocketListener _endpoint;
    /** <p>Reused inbound bandwidth request, only touched on the runner thread. */
    private FIFOBandwidthLimiter.Request _bandwidthRequest;

    /** <p>True when running on Android. */
    private static final boolean IS_ANDROID = SystemVersion.isAndroid();
    /** <p>How long to sleep between throttle checks while inbound is throttled. */
    private static final int THROTTLE_WAIT_MS = 10;

    /**
     * <p>Constructor name parameter.
     * @param ctx the router context supplying the log and rate statistics
     * @param transport the transport whose PacketHandler queue receives the inbound packets
     * @param socket the bound datagram socket the receiver thread reads from
     * @param name the thread name to give the receiver thread
     * @param lsnr the socket listener that owns this receiver and supplies the endpoint
     */
    public UDPReceiver(RouterContext ctx, UDPTransport transport, DatagramSocket socket, String name,
                       SocketListener lsnr) {
        _context = ctx;
        _log = ctx.logManager().getLog(UDPReceiver.class);
        _name = name;
        _socket = socket;
        _transport = transport;
        _endpoint = lsnr;
        _handler = transport.getPacketHandler();
        if (_handler == null) {throw new IllegalStateException();}
        _runner = new Runner();
        _context.statManager().createRateStat("udp.ignorePacketFromDroplist", "Packet lifetime for those dropped on the drop list", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.receiveFailsafe", "How often we failed to receive a UDP packet", "Transport [UDP]", UDPTransport.RATES);
        // Required, not plain: createRateStat() only registers when stat.full is
        // set, so a plain declaration would leave the bandwidth page reading a
        // missing stat on a stock router. The send side has had its packet size
        // since 0.9.38; the receive side was written and commented out, which is
        // why inbound SSU2 volume has never been measurable at packet level.
        _context.statManager().createRequiredRateStat("udp.receivePacketSize", "Size of received packets (bytes)", "Transport [UDP]", UDPTransport.RATES);
    }

    /** <p>Cannot be restarted (socket is final). */
    public synchronized void startup() {
        _keepRunning = true;
        I2PThread t = new I2PThread(_runner, _name, true);
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    /** <p>Stop the receiver thread and cease reading from the socket. */
    public synchronized void shutdown() {
        _keepRunning = false;
    }


    /**
     * <p>Receive a UDP packet.
     *
     * @param packet the received packet to process
     * @return zero (was queue size)
     */
    private int receive(UDPPacket packet) {return doReceive(packet);}

    /**
     * <p>BLOCKING if queue between here and PacketHandler is full.
     *
     * @param packet the received packet, queued for processing or released if
     *               it is invalid or from a drop-listed peer
     * @return zero (was queue size)
     */
    private final int doReceive(UDPPacket packet) { // NOSONAR S3516 returns 0 by design
        if (!_keepRunning) {return 0;}
        RemoteHostId from = packet.getRemoteHost();
        if (from == null) {
            if (_log.shouldInfo()) {_log.info("Dropping UDP packet with null RemoteHostId");}
            packet.release();
            return 0;
        }
        // One line per datagram, so DEBUG, and it names the peer and the size.
        // Concatenating the packet itself printed UDPPacket's toString, which
        // below DEBUG is "UDPPacket[size=1200]" - a size with no peer beside it.
        if (_log.shouldDebug()) {
            _log.debug("Received UDP datagram from " + from +
                       " (" + packet.getPacket().getLength() + " bytes)");
        }
        if (_transport.isInDropList(from)) {
            if (_log.shouldInfo()) {_log.info("Ignoring UDP packet from the drop-listed peer: " + from);}
            _context.statManager().addRateData("udp.ignorePacketFromDroplist", packet.getLifetime());
            packet.release();
            return 0;
        }

        // drop anything apparently from our IP (any port)
        if (_transport.isCurrentIPv4(from.getIP()) && !_transport.allowLocal()) {
            if (_log.shouldInfo()) {_log.info("Dropping a UDP packet sent from our own address -> Probably a spoofed source");}
            packet.release();
            return 0;
        }

        try {_handler.queueReceived(packet);}
        catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            packet.release();
            _keepRunning = false;
        }
        return 0;
    }

    /** <p>Thread reading packets off the socket. */
    private class Runner implements Runnable {

        /** <p>Reads packets from the socket. */
        private Runner() {}

        /**
         * <p>Main receive loop: throttle-check, acquire packet, wait for datagram, push to handler.
         */
        @Override
        public void run() {
            while (_keepRunning) {
                // Wait out any inbound throttle before acquiring a pooled packet, so a
                // stall doesn't pin a pool entry doing nothing.
                while (_keepRunning && !_context.throttle().acceptNetworkMessage()) {
                    try {Thread.sleep(THROTTLE_WAIT_MS);}
                    catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        _keepRunning = false;
                        break;
                    }
                }
                if (!_keepRunning) {break;}

                UDPPacket packet = UDPPacket.acquire(_context, true);
                DatagramPacket dpacket = packet.getPacket();

                // Android ICS bug - http://code.google.com/p/android/issues/detail?id=24748
                if (IS_ANDROID) {dpacket.setLength(UDPPacket.MAX_PACKET_SIZE);}

                try {
                    _socket.receive(dpacket);
                    int size = dpacket.getLength();
                    // No line here: doReceive() below logs the same datagram with
                    // the peer and this same size, and this one printed an
                    // identity hash in brackets, which names nothing.
                    packet.resetBegin();

                    // and block after we know how much we read but before we release the packet to the inbound queue
                    if (size >= UDPPacket.MAX_PACKET_SIZE) {
                        // DatagramSocket javadocs: If the message is longer than the packet's length, the message is truncated.
                        throw new IOException("UDP packet too large! Truncated and dropped from: " + packet.getRemoteHost());
                    }
                    if (_context.commSystem().isDummy()) {packet.release();} // testing
                    else if (size >= SSU2Util.MIN_DATA_LEN) {
                        FIFOBandwidthLimiter.Request req = _context.bandwidthLimiter().requestInbound(_bandwidthRequest, size, "UDP receiver");
                        _bandwidthRequest = req;
                        int waitCount = 0; // failsafe, don't wait forever
                        while (req.getPendingRequested() > 0 && waitCount++ < 5) {req.waitForNextAllocation();}
                        if (waitCount >= 5) {
                            // tell FBL we didn't receive it, but accept it anyway
                            req.abort();
                            // aborted requests stay queued in the limiter until swept;
                            // drop it so the next cycle allocates a fresh one
                            _bandwidthRequest = null;
                            _context.statManager().addRateData("udp.receiveFailsafe", 1);
                        }
                        receive(packet);
                        _context.statManager().addRateData("udp.receivePacketSize", size);
                    } else {
                        // an SSU2 hole punch always carries a header, so a packet
                        // this short is junk
                        if (_log.shouldInfo()) {
                            String ipAddress = dpacket.getAddress().getHostAddress();
                            _log.info("Dropping short " + size + " byte UDP packet from " + ipAddress + ":" + dpacket.getPort());
                        }
                        packet.release();
                    }
                } catch (IOException ioe) {
                    if (_log.shouldDebug()) {_log.debug("Error receiving UDP packet", ioe);}
                    else if (_log.shouldWarn()) {_log.warn("Error receiving UDP packet: " + DataHelper.messageOf(ioe));}
                    packet.release();
                    if (_socket.isClosed()) {
                        if (_keepRunning) {
                            _keepRunning = false;
                            _endpoint.fail();
                        }
                    } else if (_keepRunning) {
                        // TODO count consecutive errors, give up after too many?
                        try {Thread.sleep(100);}
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
            if (_log.shouldWarn()) {_log.warn("Stopped receiving UDP packets on: " + _endpoint);}
        }
    }

}
