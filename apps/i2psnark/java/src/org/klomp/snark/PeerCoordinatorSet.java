package org.klomp.snark;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.crypto.SHA1Hash;

/**
 * <p>Thread-safe collection for managing PeerCoordinator instances across multiple torrents.
 *
 * <p>This class provides a centralized registry for PeerCoordinator objects, enabling the
 * multi-torrent functionality in I2PSnark. It is primarily used by:
 *
 * <ul>
 *   <li>PeerAcceptor - to route incoming connections to the correct coordinator
 *   <li>Snark instances - to register and unregister themselves
 *   <li>DHT and tracker systems - to find the appropriate coordinator for a torrent
 * </ul>
 *
 * <p>The set maps torrent info hashes to their corresponding PeerCoordinator instances, allowing
 * efficient lookup by torrent identifier. All operations are thread-safe through ConcurrentHashMap.
 *
 * <p>Each PeerCoordinator is automatically added when a torrent starts and removed when the torrent
 * stops, ensuring the set always reflects currently active torrents.
 *
 * @since 0.9.2
 */
class PeerCoordinatorSet implements Iterable<PeerCoordinator> {
    /** <p>Keyed by the info hash of the torrent each coordinator works on. */
    private final Map<SHA1Hash, PeerCoordinator> _coordinators;

    /**
     * <p>Creates a new empty PeerCoordinatorSet.
     */
    public PeerCoordinatorSet() {
        _coordinators = new ConcurrentHashMap<>();
    }

    /**
     * <p>Returns an iterator over all registered coordinators.
     *
     * @return iterator of PeerCoordinator instances
     */
    public Iterator<PeerCoordinator> iterator() {
        return _coordinators.values().iterator();
    }

    /**
     * <p>Register a coordinator for its torrent's info hash.
     *
     * @param coordinator the peer coordinator, filed under its torrent's info hash
     */
    public void add(PeerCoordinator coordinator) {
        _coordinators.put(new SHA1Hash(coordinator.getInfoHash()), coordinator);
    }

    /**
     * <p>Unregister a coordinator.
     *
     * @param coordinator the peer coordinator to unregister, matched on its torrent's info hash
     */
    public void remove(PeerCoordinator coordinator) {
        _coordinators.remove(new SHA1Hash(coordinator.getInfoHash()));
    }

    /**
     * <p>
     * Whether any other live, non-halted coordinator is registered. Consulted before dropping the
     * shared I2CP session in single-destination mode, where every torrent runs on one session and
     * one torrent tearing it down strands the rest.
     *
     * @param exclude the coordinator being torn down, so it does not count as another user
     * @return true if some other torrent still needs the shared session
     * @since 0.9.71+
     */
    public boolean hasOtherRunning(PeerCoordinator exclude) {
        for (PeerCoordinator pc : _coordinators.values()) {
            if (pc == exclude) {
                continue;
            }
            if (!pc.halted()) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Look up the coordinator handling a torrent.
     *
     * @param infoHash the 20-byte info hash to look up
     * @return the coordinator running that torrent, or null if there is none
     * @since 0.9.2
     */
    public PeerCoordinator get(byte[] infoHash) {
        return _coordinators.get(new SHA1Hash(infoHash));
    }
}
