package net.i2p.router.transport.udp;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.i2p.router.RouterContext;
import net.i2p.util.Addresses;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;

/**
 * <p>Blocking thread to grab new packets off the outbound fragment
 * pool and toss them onto the outbound packet queues.
 * <p>
 * This class runs a dedicated thread that continuously pulls batches of
 * UDP packets from the OutboundMessageFragments pool and sends them out
 * through appropriate UDPEndpoints based on the packet IP version.
 * <p>
 * Thread safety is improved by using concurrent safe collections and
 * volatile flag visibility.
 * <p>
 * Endpoint selection currently picks the first matching endpoint for IPv4 or IPv6.
 */
class PacketPusher implements Runnable {

    /**
     * <p>Name of the single pusher thread. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, so the
     * name here and the Tuner's stage table are one fact, not two that can
     * drift.
     *
     * @since 0.9.72+
     */
    static final String THREAD_NAME_PREFIX = "UDPPktPusher";

    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Where outgoing messages are fragmented. */
    private final OutboundMessageFragments _fragments;
    /**
     * <p>Endpoints to push to, in a thread-safe copy-on-write list, for safe
     * concurrent iterations with minimal locking.
     */
    private final List<UDPEndpoint> _endpoints;
    /** <p>False once the job has been cancelled. */
    private volatile boolean _alive;
    /** <p>The thread running the push loop. */
    private volatile Thread _thread;

    /**
     * <p>Creates the packet pusher.
     *
     * @param ctx the router context used to get the logger
     * @param fragments the outbound message fragment pool to pull packets from
     * @param endpoints a thread-safe or effectively immutable list of UDPEndpoints
     */
    public PacketPusher(RouterContext ctx, OutboundMessageFragments fragments, List<UDPEndpoint> endpoints) {
        _log = ctx.logManager().getLog(PacketPusher.class);
        _fragments = fragments;

        // Defensive copy into a thread-safe list for safe concurrent use during sending
        _endpoints = (endpoints instanceof CopyOnWriteArrayList) ? endpoints : new CopyOnWriteArrayList<>(endpoints);
    }

    /** <p>Idle backoff, used only if the fragment pool ever comes back empty while alive. */
    private static final long IDLE_BACKOFF_MS = 10;

    /**
     * <p>Starts the packet pusher thread.
     * This method is synchronized to prevent concurrent startups/shutdowns.
     * <p>Left at {@link Thread#NORM_PRIORITY}, which is what {@link I2PThread} sets. This
     * was the only router thread at MAX_PRIORITY, so when the pool had nothing to send its
     * spin preempted every other router thread; a local inefficiency became a router-wide
     * latency problem.
     */
    public synchronized void startup() {
        if (_alive) {
            return;
        }
        _alive = true;
        I2PThread t = new I2PThread(this, THREAD_NAME_PREFIX, true);
        _thread = t;
        t.start();
    }

    /**
     * <p>Stops the packet pusher thread.
     * This method is synchronized to prevent concurrent shutdown/startup races.
     */
    public synchronized void shutdown() {
        _alive = false;
        Thread t = _thread;
        if (t != null) {
            t.interrupt();
        }
    }

    /**
     * <p>The main loop for the packet pusher thread.
     * Continuously pulls packets from the fragment pool and sends them out via endpoints.
     * Includes a blocking wait if no packets are currently available.
     */
    public void run() {
        while (_alive) {
            try {
                List<UDPPacket> packets = _fragments.getNextVolley();
                if (packets != null && !packets.isEmpty()) {
                    for (UDPPacket packet : packets) {
                        send(packet);
                    }
                } else {
                    // Not dead code, despite what the old comment here said. getNextVolley
                    // returns null on shutdown, and also when a round allocated states that
                    // pushed no fragments because they were all already acked - a transient
                    // case. A bare yield spins on it: the scheduler hands the thread straight
                    // back on an idle host, which costs a whole core. Back off briefly, and
                    // keep it interruptible so shutdown stays responsive.
                    try {
                        Thread.sleep(IDLE_BACKOFF_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            } catch (RuntimeException e) {
                // Throttled: this is the run loop, and a persistent failure spins here.
                _log.errorThrottled("ssu-pusher-loop",
                                    "SSU output queue error -> Continuing the loop * Reason: " + e);
            }
        }
    }

    /**
     * <p>Sends a single UDP packet directly out by selecting an appropriate UDPEndpoint.
     * This bypasses the outbound fragment pool's queue and only blocks if the endpoint queue is full.
     * <p>
     * Endpoint selection tries to match the packet's IP version to an endpoint's
     * IP version.
     * <p>Tracked limitation: the first endpoint of the matching family wins, so
     * packets to different peers on the same family can leave over different
     * sockets. A per-peer endpoint affinity would keep a session on one socket
     * for its lifetime; nothing here depends on that today, because the reply
     * path keys off the peer's RouterIdentity rather than the local socket.
     *
     * @param packet the non-null UDPPacket to send
     */
    public void send(UDPPacket packet) {
        byte[] ip = packet.getPacket().getAddress().getAddress();
        // An IPv4-mapped address is an IPv4 peer, so it goes out the IPv4 endpoint.
        // Tested on the bytes rather than through normalize() to keep the array copy out
        // of this per-packet path.
        boolean isIPv4 = ip.length == 4 || Addresses.isIPv4Mapped(ip);

        // Iterate over endpoints safely via CopyOnWriteArrayList avoiding concurrent modification issues
        for (UDPEndpoint ep : _endpoints) {
            if ((isIPv4 && ep.isIPv4()) || (!isIPv4 && ep.isIPv6())) {
                try {
                    // This will block if the endpoint's queue is full as per original design
                    ep.getSender().add(packet);
                    return;
                } catch (Exception e) {
                    // Throttled: one per packet per endpoint in this loop.
                    _log.errorThrottled("ssu-pusher-endpoint",
                                        "Sending a packet through an endpoint failed -> Trying the next one" +
                                        "\n* Endpoint: " + ep + " * Reason: " + e);
                    // Continue trying other endpoints if available
                }
            }
        }

        // No suitable endpoint found - log warning and release the packet resources
        if (_log.shouldWarn()) {
            _log.warn("No endpoint (socket) available to send out packet to " + packet);
        }
        packet.release();
    }
}
