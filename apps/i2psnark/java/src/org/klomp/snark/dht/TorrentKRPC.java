package org.klomp.snark.dht;

import java.util.Collection;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;

/**
 * <p>A DHT instance for one or more torrents on a shared transient I2P session and
 * destination. Shares the main instance's routing table, tracker, and blacklist, but
 * generates its own NID, query ports, and token maps, so that tokens issued for one
 * destination can never authorize an announce from another, which would make remote
 * nodes store the wrong peer hash for a torrent.  Serves tracker queries only for its
 * assigned torrents' infohashes, so probing this destination never reveals torrents
 * hosted elsewhere on the router.
 *
 * @since 0.9.71+
 */
public class TorrentKRPC extends KRPC {

    /**
     * <p>Create a DHT instance on a torrent's transient destination.
     *
     * @param ctx the application context owning the session and logging
     * @param shared the main DHT instance, whose routing table, tracker, and blacklist are
     *               shared; must be started already
     * @param session the transient session of the torrents' destination
     * @param ihs the infohashes of the torrents served on this destination
     */
    public TorrentKRPC(I2PAppContext ctx, KRPC shared, I2PSession session, Collection<InfoHash> ihs) {
        super(ctx, "i2psnark", session, shared);
        for (InfoHash ih : ihs) {
            addServedTorrent(ih);
        }
        start();
    }

    /**
     * <p>Registers the datagram listeners on this instance's own session and ports and
     * starts its own receive workers, without loading the DHT file or starting the
     * cleaner, explorer, tracker, and routing table, which remain the job of the main
     * instance.
     */
    @Override
    public synchronized void start() {
        if (_isRunning) {
            return;
        }
        // set before the workers are created, their loop reads it
        _isRunning = true;
        // these datagrams arrive on this instance's own session and ports, so the main
        // instance's workers never see them: a queue with no worker behind it fills
        // once and then loses every datagram that arrives after
        startRxWorkers();
        _session.addMuxedSessionListener(this, I2PSession.PROTO_DATAGRAM_RAW, _rPort);
        _session.addMuxedSessionListener(this, I2PSession.PROTO_DATAGRAM, _qPort);
    }

    /**
     * <p>Unregisters the datagram listeners and stops this instance's receive workers,
     * leaving the shared routing table, tracker, and blacklist running for the main
     * instance.
     */
    @Override
    public synchronized void stop() {
        if (!_isRunning) {
            return;
        }
        _isRunning = false;
        _session.removeListener(I2PSession.PROTO_DATAGRAM, _qPort);
        _session.removeListener(I2PSession.PROTO_DATAGRAM_RAW, _rPort);
        // after the listeners are gone, so nothing can add to the queue behind them
        stopRxWorkers();
    }
}
