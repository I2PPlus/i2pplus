package org.klomp.snark;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.streaming.I2PServerSocket;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.data.Destination;

import org.klomp.snark.dht.InfoHash;
import org.klomp.snark.dht.KRPC;
import org.klomp.snark.dht.TorrentKRPC;

/**
 * <p>Bundles the transient I2P destination, session, server socket, DHT instance, and UDP
 * tracker client for one torrent or for a pool of torrents, so that all of a torrent's
 * network activity goes out through its own identity. Created lazily when a torrent starts,
 * destroyed when its last torrent stops, and recreated by the pooling logic when a pool
 * index is reused. Not persisted; a new destination is generated on each start.
 *
 * @since 0.9.71+
 */
public class TorrentDest {

    /** <p>The context the destination runs in. */
    private final I2PAppContext _context;
    /** <p>Base64-encoded info hash of the first torrent assigned, for thread names and logs. */
    private final String _key;
    /** <p>-1 when dedicated to a single torrent, else the shared pool index. */
    private final int _poolIndex;
    /** <p>Sequential pool number for the "I2PSnark - Pool N" nickname, -1 when dedicated. */
    private final int _poolNum;
    /** <p>Opens this destination's sockets. */
    private final I2PSocketManager _mgr;
    /** <p>Accepts incoming connections for the torrent. */
    private final I2PServerSocket _serverSocket;
    /** <p>Session property carrying the pool's torrent names, for the /tunnels pool tooltip. */
    public static final String PROP_POOL_MEMBERS = "i2psnark.poolMembers";

    /**
     * <p>The longest value this property may carry, in characters.
     * <p>The router drops any session config property longer than this: the session config
     * is serialized before it is signed, and a longer value cannot be carried at all. A
     * snark pool of a dozen torrents runs past it - measured live, one pool pushed 263,
     * 287 and 304 characters as torrents joined - and each push was dropped, so the pool
     * tooltip the property exists for never appeared, and the router warned about it six
     * times per session.
     *
     * @see "I2CPMessageProducer.getRouterOptions()"
     * @since 0.9.72+
     */
    static final int MAX_MEMBERS_CHARS = 255;
    /**
     * <p>
     * Tunnel quantity most recently pushed to this pool's session by {@link IdleChecker}, so each
     * pool's floor can be judged against what it was actually given rather than against the
     * client-wide configured option. Starts at the floor, which is how {@link I2PSnarkUtil}
     * creates a pool.
     */
    private volatile int _appliedTunnelQuantity = 2;

    /** <p>Assigned torrents by Base64-encoded info hash key, guarded by synchronized methods. */
    private final Map<String, InfoHash> _torrents = new HashMap<>(1);
    /**
     * <p>Assigned torrent names by Base64-encoded info hash key, for the pool tooltip.
     * <p>Kept in assignment order: the tooltip value is truncated to what the router can
     * carry, and an unordered map would drop a different set of torrents on every push.
     */
    private final Map<String, String> _names = new LinkedHashMap<>(1);
    /** <p>The DHT node serving the torrent, if any. */
    private TorrentKRPC _dht;
    /** <p>The UDP tracker client, if any. */
    private UDPTrackerClient _udpTracker;

    /**
     * <p>Assign a torrent to this destination.
     *
     * @param ctx the application context supplying the logging and timing services
                          this destination and its DHT and tracker clients need
     * @param key Base64 encoding of the first torrent's info hash
     * @param poolIndex the shared pool index, or -1 for a dedicated destination
     * @param poolNum the sequential pool number for the nickname, -1 when dedicated
     * @param mgr the socket manager of the new transient destination; must be connected
     * @param serverSocket the destination's server socket, or null
     */
    public TorrentDest(I2PAppContext ctx, String key, int poolIndex, int poolNum, I2PSocketManager mgr, I2PServerSocket serverSocket) {
        _context = ctx;
        _key = key;
        _poolIndex = poolIndex;
        _poolNum = poolNum;
        _mgr = mgr;
        _serverSocket = serverSocket;
    }

    /**
     * <p>The Base64-encoded info hash of the first torrent assigned.
     *
     * @return the info hash as base64
     */
    public String getKey() {
        return _key;
    }

    /**
     * <p>Identifies the shared tunnel pool serving this destination.
     *
     * @return the pool index, or -1 when dedicated to a single torrent
     */
    public int getPoolIndex() {
        return _poolIndex;
    }

    /**
     * <p>The sequential pool number shown in the tunnel nickname "I2PSnark - Pool
     * &lt;n&gt;", or -1 when dedicated to a single torrent.
     *
     * @return the pool number, or -1 when dedicated
     */
    public int getPoolNum() {
        return _poolNum;
    }

    /**
     * <p>Whether any torrent is assigned to this destination, so it still needs its tunnel floor
     * even with no peers connected yet.
     *
     * @return true if at least one torrent is assigned
     * @since 0.9.71+
     */
    public synchronized boolean hasTorrents() {
        return !_torrents.isEmpty();
    }

    /**
     * <p>The tunnel quantity last applied to this pool's own session, which is also its floor.
     *
     * @return the applied quantity in each direction, never below 2
     * @since 0.9.71+
     */
    public int getAppliedTunnelQuantity() {
        return _appliedTunnelQuantity;
    }

    /**
     * <p>Record the tunnel quantity pushed to this pool's session.
     *
     * @param qty the quantity in each direction
     * @since 0.9.71+
     */
    public void setAppliedTunnelQuantity(int qty) {
        _appliedTunnelQuantity = qty;
    }

    /**
     * <p>The socket manager of the transient destination this pool's traffic uses.
     *
     * @return the socket manager, never null
     */
    public I2PSocketManager getSocketManager() {
        return _mgr;
    }

    /**
     * <p>The inbound server socket for this destination.
     *
     * @return the server socket, or null when the destination has none
     */
    public I2PServerSocket getServerSocket() {
        return _serverSocket;
    }

    /**
     * <p>This router's own destination.
     *
     * @return null if the session is not open
     */
    public Destination getMyDestination() {
        I2PSession sess = _mgr.getSession();
        if (sess != null) {
            return sess.getMyDestination();
        }
        return null;
    }

    /**
     * <p>Assign a torrent to this destination, serving its infohash on the DHT instance when
     * one already runs, and updating the pool tooltip and tunnel nickname. The nickname
     * changes only when the pool crosses the one-to-two torrent boundary; further members
     * keep the pool name until the pool reverts to a single torrent.
     *
     * @param key the Base64-encoded info hash key
     * @param ih the torrent's info hash
     * @param name the torrent name, shown in the pool tooltip
     */
    public synchronized void assign(String key, InfoHash ih, String name) {
        _torrents.put(key, ih);
        if (name != null) {
            _names.put(key, name);
        }
        if (_dht != null) {
            _dht.addServedTorrent(ih);
        }
        updatePoolProps();
    }

    /**
     * <p>Remove a torrent from this destination, stopping its DHT serving when an instance
     * runs and updating the pool tooltip and tunnel nickname. The nickname reverts to the
     * remaining torrent's name when the pool drops back to a single torrent.
     *
     * @param key the Base64-encoded info hash key
     * @return true when no torrents remain assigned
     */
    public synchronized boolean unassign(String key) {
        InfoHash ih = _torrents.remove(key);
        _names.remove(key);
        if (ih != null && _dht != null) {
            _dht.removeServedTorrent(ih);
        }
        updatePoolProps();
        return _torrents.isEmpty();
    }

    /**
     * <p>Push the pool's torrent names to the session's i2psnark.poolMembers property, which
     * the console reads to render the pool tooltip on the tunnels page. The property must
     * carry the inbound./outbound. prefix, because the router only stores prefixed session
     * options in the pool settings. Also sets the tunnel nickname: the single torrent's
     * name while one torrent is assigned, the "I2PSnark - Pool N" name once a second joins
     * and until the pool reverts to one. Dedicated destinations have no tooltip and skip
     * the update.
     */
    private void updatePoolProps() {
        if (_poolIndex < 0) {
            return;
        }
        I2PSession sess = _mgr.getSession();
        if (sess == null) {
            return;
        }
        String members = poolMembers(_names.values(), MAX_MEMBERS_CHARS);
        Properties props = new Properties();
        props.setProperty("inbound." + PROP_POOL_MEMBERS, members);
        props.setProperty("outbound." + PROP_POOL_MEMBERS, members);
        String nick;
        if (_torrents.size() == 1 && !_names.isEmpty()) {
            nick = I2PSnarkUtil.getNickname(_names.values().iterator().next());
        } else if (_torrents.size() > 1) {
            nick = I2PSnarkUtil.getPoolNickname(_poolNum);
        } else {
            nick = null;
        }
        if (nick != null) {
            props.setProperty("inbound.nickname", nick);
            props.setProperty("outbound.nickname", nick);
        }
        sess.updateOptions(props);
    }

    /**
     * <p>Joins the pool's torrent names into the value of the poolMembers property, kept
     * inside the length the router can carry.
     * <p>A pool of a dozen torrents runs past that limit, and the router drops the whole
     * property rather than shortening it - so the tooltip the property exists for never
     * appeared. Names are taken in assignment order until the limit is reached and the rest
     * are named by how many there are, so a reader can tell a short list from a complete
     * one. A name holding the separator is rewritten with a space, as it always was.
     *
     * @param names the pool's torrent names, in assignment order
     * @param limit the longest value the property may carry, in characters
     * @return the joined names, never longer than {@code limit}
     * @since 0.9.72+
     */
    static String poolMembers(Collection<String> names, int limit) {
        if (namesFitting(names, limit) >= names.size()) {
            return joinNames(names, names.size());
        }
        // Refit with room reserved for the marker naming the names left out, sized for the
        // widest marker this pool could need, so the result cannot pass the limit.
        int reserve = (" (+" + names.size() + ')').length();
        int shown = namesFitting(names, limit - reserve);
        String joined = joinNames(names, shown);
        String marker = " (+" + (names.size() - shown) + ')';
        return joined.length() > 0 ? joined + marker : marker.trim();
    }

    /**
     * <p>How many of the names fit a joined value no longer than the given budget.
     *
     * @param names the pool's torrent names, in assignment order
     * @param budget the longest joined value allowed, in characters
     * @return how many names fit, stopping at the first that does not
     */
    private static int namesFitting(Collection<String> names, int budget) {
        int used = 0;
        int shown = 0;
        for (String name : names) {
            int len = name.replace("|", " ").length();
            if (shown > 0) {
                len++;
            }
            if (used + len > budget) {
                break;
            }
            used += len;
            shown++;
        }
        return shown;
    }

    /**
     * <p>Joins the first {@code count} names with the separator.
     *
     * @param names the pool's torrent names, in assignment order
     * @param count how many of them to include
     * @return the joined value, an empty string when {@code count} is zero
     */
    private static String joinNames(Collection<String> names, int count) {
        StringBuilder buf = new StringBuilder(count * 16);
        int i = 0;
        for (String name : names) {
            if (i >= count) {
                break;
            }
            if (i > 0) {
                buf.append('|');
            }
            buf.append(name.replace("|", " "));
            i++;
        }
        return buf.toString();
    }

    /**
     * <p>Lazily create the DHT instance on this destination's session, sharing the main
     * instance's routing table, tracker, and blacklist, serving tracker queries only for
     * the torrents assigned here.
     *
     * @param shared the main DHT instance, or null if the DHT is disabled
     * @return the DHT instance, or null if disabled
     */
    public synchronized TorrentKRPC getDHT(KRPC shared) {
        if (_dht == null && shared != null) {
            // Snapshot so a concurrent assign/unassign cannot disturb the registration loop
            _dht = new TorrentKRPC(_context, shared, _mgr.getSession(),
                                   new ArrayList<>(_torrents.values()));
        }
        return _dht;
    }

    /**
     * <p>Lazily create the UDP tracker client on this destination's session.
     *
     * @param util the shared util, for destination lookups
     * @return the tracker client, or null if the session is gone
     */
    public synchronized UDPTrackerClient getUDPTracker(I2PSnarkUtil util) {
        if (_udpTracker == null) {
            I2PSession sess = _mgr.getSession();
            if (sess == null) {
                return null;
            }
            _udpTracker = new UDPTrackerClient(_context, sess, util);
            _udpTracker.start();
        }
        return _udpTracker;
    }

    /**
     * <p>Stop the DHT instance and UDP tracker client and destroy the destination. Call only
     * when no torrents remain assigned.
     */
    public synchronized void destroy() {
        if (_dht != null) {
            _dht.stop();
            _dht = null;
        }
        if (_udpTracker != null) {
            _udpTracker.stop();
            _udpTracker = null;
        }
        _mgr.destroySocketManager();
    }
}
