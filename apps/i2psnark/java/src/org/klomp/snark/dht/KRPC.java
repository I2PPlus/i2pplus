package org.klomp.snark.dht;

/*
 *  GPLv2 or later
 */

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSessionMuxedListener;
import net.i2p.client.SendMessageOptions;
import net.i2p.client.datagram.I2PDatagramDissector;
import net.i2p.client.datagram.I2PDatagramMaker;
import net.i2p.client.datagram.I2PInvalidDatagramException;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import org.klomp.snark.BandwidthGraph;
import org.klomp.snark.SnarkLogFormatter;
import org.klomp.snark.SnarkManager;
import org.klomp.snark.TrackerClient;
import org.klomp.snark.bencode.BDecoder;
import org.klomp.snark.bencode.BEValue;
import org.klomp.snark.bencode.BEncoder;
import org.klomp.snark.bencode.InvalidBEncodingException;

/**
 * <p>Kademlia Remote Procedure Call implementation for BitTorrent DHT (BEP 5) adapted for I2P.
 *
 * <p>This class implements the DHT node communication protocol used for decentralized peer
 * discovery in BitTorrent networks. It handles:
 *
 * <ul>
 *   <li>Kademlia routing table management
 * <li>DHT queries (ping, find_node, get_peers, announce_peer)
 * <li>Token-based peer announcement system
 * <li>Node discovery and maintenance
 * <li>Blacklist management for unreachable nodes
 * </ul>
 *
 * <h2>I2P-Specific Modifications:</h2>
 *
 * <pre>
 * - The UDP port need not be pinged after receiving a PORT message.
 *
 * - The UDP (datagram) port listed in the compact node info is used
 *   to receive repliable (signed) datagrams.
 *   This is used for queries, except for announces.
 *   We call this the "query port".
 *   In addition to that UDP port, we use a second datagram
 *   port equal to the signed port + 1. This is used to receive
 *   unsigned (raw) datagrams for replies, errors, and announce queries.
 *   We call this the "response port".
 *
 * - Compact peer info is 32 bytes (32 byte SHA256 Hash)
 *   instead of 4 byte IP + 2 byte port. There is no peer port.
 *
 * - Compact node info is 54 bytes (20 byte SHA1 Hash + 32 byte SHA256 Hash + 2 byte port)
 *   instead of 20 byte SHA1 Hash + 4 byte IP + 2 byte port.
 *   Port is the query port, the response port is always the query port + 1.
 *
 * - The trackerless torrent dictionary "nodes" key is a list of
 *   32 byte binary strings (SHA256 Hashes) instead of a list of lists
 *   containing a host string and a port integer.
 * </pre>
 *
 * <p>This implementation uses I2P's datagram infrastructure for secure, anonymous DHT operations
 * within the I2P network.
 *
 * @since 0.9.2
 */
public class KRPC implements I2PSessionMuxedListener, DHT {

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the DHT. */
    private final Log _log;

    /** <p>Our tracker. */
    private final DHTTracker _tracker;

    /** <p>Who we know. */
    private final DHTNodes _knownNodes;

    /** <p>Index to sent queries awaiting reply. */
    private final ConcurrentHashMap<MsgID, ReplyWaiter> _sentQueries;

    /** <p>Index to outgoing tokens we generated, sent in reply to a get_peers query. */
    private final ConcurrentHashMap<Token, NodeInfo> _outgoingTokens;

    /** <p>Index to incoming opaque tokens, received in a peers or nodes reply. */
    private final ConcurrentHashMap<NID, Token> _incomingTokens;

    /**
     * <p>Nodes that have failed to answer, keyed by node id. A map rather than a set because
     * a set keeps the key instance that was inserted first, while a later failure for the
     * same node arrives as a different {@link NID} object - refreshing the count has to
     * land on the entry the cleaner reads, or a node we keep failing on is pruned while it
     * is still failing. The count and the mark's age are kept here rather than on the
     * {@code NID} because {@link NID#setLastSeen()} zeroes the failure count, and stamping
     * when a node was marked must not erase why it was marked.
     */
    private final ConcurrentHashMap<NID, BlacklistMark> _blacklist;

    /** <p>Infohashes this instance serves tracker queries for, empty when serving all. */
    private final Set<InfoHash> _servedTorrents = new CopyOnWriteArraySet<>();

    /** <p>False to answer no tracker queries, keeping the instance routing-only. */
    private volatile boolean _serveAll = true;

    /** <p>Queued cleanup event, kept for cancellation. */
    private SimpleTimer2.TimedEvent _cleaner;
    /** <p>Queued exploration event, kept for cancellation. */
    private SimpleTimer2.TimedEvent _explorer;

    /** <p>Hook to inject and receive datagrams. */
    protected I2PSession _session;

    /**
     * <p>Snark's destination cache, shared so a node the dial path has already failed to
     * resolve is not searched for again by the DHT, and vice versa. Null for a KRPC built
     * without one, which then keeps only the copy it stores on each node.
     */
    private final DestCache _destCache;

    /** <p>20 byte random id. */
    private final byte[] _myID;

    /** <p>20 byte random id. */
    private final NID _myNID;

    /** <p>20 byte random id + 32 byte Hash + 2 byte port. */
    private final NodeInfo _myNodeInfo;

    /** <p>Unsigned datagrams. */
    protected int _rPort;

    /** <p>Signed datagrams. */
    protected int _qPort;

    /** <p>File storing known DHT nodes. */
    private final File _dhtFile;
    /** <p>Backup copy of the node file. */
    private final File _backupDhtFile;
    /** <p>True between {@link #start()} and stop(), so the reply threads know to keep going. */
    protected volatile boolean _isRunning;
    /** <p>True once the DHT has been joined. */
    private volatile boolean _hasBootstrapped;

    /** <p>Stats. */
    private final AtomicLong _rxPkts = new AtomicLong();

    /** <p>DHT packets sent. */
    private final AtomicLong _txPkts = new AtomicLong();
    /** <p>DHT bytes received. */
    private final AtomicLong _rxBytes = new AtomicLong();
    /** <p>DHT bytes sent. */
    private final AtomicLong _txBytes = new AtomicLong();

    /**
     * <p>Datagrams read off the session and waiting to be parsed and answered. The session's
     * listener thread reads them and hands them over rather than working on them itself: that
     * thread carries every other message of the torrent's session, so a get_peers flood that
     * keeps it busy stalls the torrent's streaming as well as its DHT.
     */
    private final BlockingQueue<RxMessage> _rxQueue = new ArrayBlockingQueue<>(RX_QUEUE);

    /** <p>Datagrams dropped because the receive worker could not keep up. */
    private final AtomicLong _rxDropped = new AtomicLong();
    /** <p>When the last "queue full" warning was logged. */
    private volatile long _lastRxDropWarn;

    /**
     * <p>The threads parsing and answering received datagrams. At least one runs
     * while the DHT does; more are started while the queue backs up and retire
     * themselves when it empties - see {@link #RX_THREADS_MAX}.
     *
     * @since 0.9.72+ (a pool; one worker before)
     */
    private final List<Receiver> _receivers = new CopyOnWriteArrayList<>();
    /**
     * <p>Workers running, the value both the grow and the retire decision are taken
     * on. Kept separate from the list so the two decisions can compare-and-set it
     * without a lock.
     */
    private final AtomicInteger _rxWorkers = new AtomicInteger();
    /** <p>Sequence for worker thread names, so a dump says how many there are. */
    private final AtomicInteger _rxThreadSeq = new AtomicInteger();
    /** <p>When the DHT was started. */
    private long _started;
    /** <p>When the node list was last saved. */
    private long _nodesLastSaved;

    /** <p>All-zero NID used for pings. */
    public static final NID FAKE_NID = new NID(new byte[NID.HASH_LENGTH]);

    /** <p>Max number of nodes to return. BEP 5 says 8. */
    private static final int K = 8;

    /**
     * <p>Max number of peers one get_peers message carries, in either direction - the reply
     * we send, and the reply we accept. BEP 5 bounds neither. The requester queries the
     * {@link #K} closest nodes and asks again later, so one reply does not have to hold
     * the whole swarm, and every entry is a 32-byte hash in a UDP packet: 64 addresses is
     * 2 KB, where the 900 this used to allow was 28 KB.
     * <p>
     * Deliberately not derived from <code>I2PSnarkUtil.MAX_CONNECTIONS</code>, as it was
     * originally: that is an operator setting about how many connections a torrent holds,
     * which says nothing about how many addresses one query wants.
     *
     * @since 0.9.72+
     */
    static final int MAX_PEERS = 64;

    /**
     * <p>How many peer addresses one incoming get_peers reply may carry before the rest are
     * dropped. A partial hash is not an address, so it is not counted.
     *
     * @param offered how many addresses the reply holds
     * @return the number to keep, at most {@link #MAX_PEERS}
     * @since 0.9.72+
     */
    static int peersToRead(int offered) {
        return Math.min(offered, MAX_PEERS);
    }

    /** <p>Overloads error codes which start with 201. */
    private static final int REPLY_NONE = 0;

    /** <p>Reply code for a ping response. */
    private static final int REPLY_PONG = 1;
    /** <p>Reply code for a peer response. */
    private static final int REPLY_PEERS = 2;
    /** <p>Reply code for a node response. */
    private static final int REPLY_NODES = 3;
    /** <p>Reply code for a network failure. */
    private static final int REPLY_NETWORK_FAIL = 4;

    /**
     * <p>The word for a reply type, so a log line never prints a bare code. The word
     * is the greppable term - {@code "Type: peers"} finds every peer reply - so the
     * number is not repeated beside it.
     *
     * @param replyType one of the {@code REPLY_*} codes above
     * @return the name to show, e.g. {@code "peers"}, or {@code unrecognised} for a
     *         type outside the protocol
     */
    static String replyName(int replyType) {
        String name;
        switch (replyType) {
            case REPLY_PONG: name = "pong"; break;
            case REPLY_PEERS: name = "peers"; break;
            case REPLY_NODES: name = "nodes"; break;
            case REPLY_NETWORK_FAIL: name = "network failure"; break;
            default: name = "unrecognised"; break;
        }
        return name;
    }

    /**
     * <p>The node ids of a collection of nodes, for the sub-list form of
     * {@link SnarkLogFormatter#nodeList}. A list line names a node by its id
     * only, so the port in {@code NodeInfo.toString()} does not eat the node's
     * share of the line.
     *
     * @param nodes the nodes to name, in the order to print them, null allowed
     * @return the node ids in the same order, never null
     * @since 0.9.72+
     */
    static List<NID> nids(Collection<NodeInfo> nodes) {
        List<NID> ids = new ArrayList<>(nodes.size());
        for (NodeInfo ni : nodes) {
            if (ni != null) {ids.add(ni.getNID());}
        }
        return ids;
    }

    /**
     * <p>When true, generated NIDs must satisfy a cryptographic puzzle.
     */
    public static final boolean SECURE_NID = true;

    /** <p>How long since generated do we delete - BEP 5 says 10 minutes. */
    private static final long MAX_TOKEN_AGE = 10 * (long) 60 * 1000;

    /** <p>Age limit for inbound crypto tokens. */
    private static final long MAX_INBOUND_TOKEN_AGE = MAX_TOKEN_AGE - 2 * 60 * 1000;
    /** <p>Outbound crypto tokens held at once. */
    static final int MAX_OUTBOUND_TOKENS = 5000;
    /** <p>Cap on stored inbound tokens, enforced at put time as well as in the cleaner. */
    private static final int MAX_INBOUND_TOKENS = 5000;

    /** <p>Most of a decoded datagram a row shows - a peer sends up to the 1400 bytes a UDP packet holds. */
    static final int CONTENTS_LIMIT = Log.segmentBudget("Contents: ");

    /**
     * <p>Datagrams the receive worker may have waiting in front of it. This is the throttle the
     * receive path always lacked: past it a datagram is dropped rather than queued, and the
     * session's listener thread is never allowed to wait.
     * <p>Two hundred and fifty-six, not sixty-four. On a live router on 2026-12-08 the
     * drop counter reached 2,503 datagrams, which is a receive path that cannot keep up
     * rather than a momentary burst — parsing bencode and sending each reply is
     * synchronous, so one slow I2CP send parks everything queued behind it.
     * A queue sized for a few tens of milliseconds of parsing therefore drops replies to
     * our own queries, and the query is re-issued and the node counted deaf.
     * <p>The cost is bounded per torrent's DHT instance: 256 datagrams at the ~1.3 KB the
     * signed-port path carries is a few hundred KB, and the queue is empty unless a peer is
     * already sending faster than we parse.
     *
     * @since 0.9.72+
     */
    static final int RX_QUEUE = 256;

    /**
     * <p>Workers a DHT instance holds open while its queue is idle. Zero: a torrent
     * whose DHT has gone quiet retires its worker and pays a thread start when the
     * traffic returns, which is the cheaper trade for a client running a DHT instance
     * per torrent - see {@link #RX_WORKER_IDLE_POLLS}.
     *
     * @since 0.9.72+
     */
    static final int RX_THREADS_MIN = 0;

    /**
     * <p>Most receive workers one DHT instance runs.
     * <p>Parsing a datagram is not a memory move: the signed-port path deserialises
     * the sender's Destination and hashes it, bdecodes the map, and the reply it
     * triggers bencodes and signs a datagram of its own. That is CPU work, all of it
     * synchronous, so one worker covers an ordinary trickle and no more, and what a
     * worker that falls behind takes are the replies to our own queries - re-issued,
     * and the node counted deaf.
     * <p>Sized from the cores the router has and capped at 8: a client on a busy
     * desktop runs one DHT per torrent, and a thread per torrent per core is more
     * threads than the work needs.
     *
     * @since 0.9.72+
     */
    static final int RX_THREADS_MAX = Math.min(8, Math.max(2, SystemVersion.getCores()));

    /**
     * <p>Queue occupancy at which another worker is started - before the queue is
     * full and datagrams start being dropped. Starting a worker costs microseconds;
     * the datagram a full queue loses may be the reply a query is waiting on.
     *
     * @since 0.9.72+
     */
    static final int RX_GROW_AT = RX_QUEUE * 3 / 4;

    /**
     * <p>How many empty polls a worker tolerates before it retires, back toward
     * {@link #RX_THREADS_MIN}. Each poll waits {@code RX_POLL_TIMEOUT}, so this is
     * roughly 30 seconds of an empty queue: long enough that a flood which pauses
     * does not pay a fresh thread start on its next burst, short enough that an idle
     * torrent does not hold threads open for hours.
     *
     * @since 0.9.72+
     */
    static final int RX_WORKER_IDLE_POLLS = 30;

    /**
     * <p>How long since sent we wait for a reply before treating the query as unanswered.
     * Measured on this router over 171 minutes: 15,000 DHT queries, 3,556 of them
     * unanswered - 24% - spread over 867 distinct nodes, and 34% of those nodes failed
     * exactly once. A node that answers slowly is not a deaf node, and at 75 seconds a
     * reply that took a little over a minute was counted as a failure and cost the node
     * its place in the walk. Three minutes covers a reply across a slow tunnel and a
     * router that was busy, and it is the price of one attempt, not of a walk: the
     * get_peers lookup keeps moving on after its own shorter step wait, so this only
     * decides when a node is called deaf. Package-visible so the blacklist window can be
     * pinned against it by test: reaching the routing-table bar costs this many times
     * six queries.
     *
     * @since 0.9.72+
     */
    static final long DEFAULT_QUERY_TIMEOUT = (long) 180 * 1000;

    /**
     * <p>How long one step of an exploration waits for one node before moving on. It has to
     * outlast {@link #DEFAULT_QUERY_TIMEOUT}: a shorter wait gives up while the query is
     * still pending, so the reply, if it ever arrives, lands on a waiter nobody is waiting
     * on, and the step reports an answer that never came. Measured on this router, the
     * 60 seconds used here expired 15 seconds early on every deaf node, 93 times in 37
     * minutes. Package-visible so the relation to {@link #DEFAULT_QUERY_TIMEOUT} can be
     * pinned by test.
     *
     * @since 0.9.72+
     */
    static final long EXPLORE_NODE_WAIT = DEFAULT_QUERY_TIMEOUT + 5 * 1000L;

    /** <p>Timeout for a destination lookup. */
    private static final long DEST_LOOKUP_TIMEOUT = (long) 10 * 1000;

    /** <p>Stagger with other cleaners. */
    private static final long CLEAN_TIME = (long) 63 * 1000;

    /**
     * <p>Interval between DHT explorations. Package-visible so the blacklist window can be
     * pinned against it by test: a mark that expires before this pass runs is never seen
     * by the walk that would use it.
     *
     * @since 0.9.72+
     */
    static final long EXPLORE_TIME = 10 * (long) 60 * 1000;

    /**
     * <p>How long a node stays blacklisted for the lightest offence - it failed to answer
     * {@link #BLACKLIST_FAILS} queries in a row. The mark has to outlast the walk that
     * would otherwise try it again: the explorer runs every {@link #EXPLORE_TIME}, so this
     * is a whole explore pass plus half again - the old five minutes always expired before
     * the next pass, which is why the blacklist measured empty on every cleaner pass while
     * one deaf node was queried seven times in 37 minutes. This is the floor for every
     * mark, major offence included. Package-visible for the invariant test.
     *
     * @since 0.9.72+
     */
    static final long BLACKLIST_MINOR_TIME = 15 * (long) 60 * 1000;

    /**
     * <p>How long a node stays blacklisted for the heaviest offence - it keeps handing us data
     * we cannot use. A node that answers nothing costs one attempt and a wait; a node that
     * answers with garbage costs the parse, a routing-table entry that cannot be trusted,
     * and every later query that believes what it said. So the mark for that offence
     * doubles from {@link #BLACKLIST_MINOR_TIME} with each repeat and stops here: one
     * malformed reply is a fifteen-minute pause, a node that keeps doing it is left alone
     * for an hour. Package-visible for the invariant test.
     *
     * @since 0.9.72+
     */
    static final long BLACKLIST_MAJOR_TIME = 60 * (long) 60 * 1000;

    /**
     * <p>Unanswered queries a node must rack up before the walks step over it. One lost
     * datagram is not proof a node has gone away: measured over 171 minutes, 867 distinct
     * nodes failed to answer a query and 295 of them - 34% - failed exactly once, while
     * 135 nodes that had been marked went on to answer again. Marking on the first failure
     * filled the blacklist to its {@link #BLACKLIST_MAX_PEERS} cap and held it there on 149
     * of 160 cleaner passes, which makes it a list of everyone we ever asked rather than a
     * list of deaf nodes. Five failures in {@link #BLACKLIST_FAIL_WINDOW} is the shape of
     * a node that is really not answering, and it cuts the marked set from 867 nodes to the
     * 110 that reach it. Package-visible for the invariant test.
     *
     * @since 0.9.72+
     */
    static final int BLACKLIST_FAILS = 5;

    /**
     * <p>How close together those unanswered queries have to be to count as one run. It is
     * exactly {@link #BLACKLIST_FAILS} query timeouts, so a node that is queried
     * continuously and never answers reaches the bar inside a single window, while a node
     * that fails once every half hour never does. A gap longer than this restarts the run.
     * Package-visible for the invariant test.
     *
     * @since 0.9.72+
     */
    static final long BLACKLIST_FAIL_WINDOW = BLACKLIST_FAILS * DEFAULT_QUERY_TIMEOUT;

    /** <p>Peers held in the DHT blacklist. */
    private static final int BLACKLIST_MAX_PEERS = 500;
    /** <p>How often the local dht node list is saved, in milliseconds. */
    private static final long NODES_SAVE_TIME =
            30 * (long) 60 * 1000;
    /**
     * <p>File suffix for DHT persistent storage.
     */
    public static final String DHT_FILE_SUFFIX = ".dht.dat";

    /** <p>Crypto tags sent per session. */
    private static final int SEND_CRYPTO_TAGS = 8;
    /** <p>Tag count below which more are sent. */
    private static final int LOW_CRYPTO_TAGS = 4;

    /**
     * <p>Create the DHT instance.
     *
     * @param ctx the I2P context supplying the log manager and random source
     * @param baseName generally "i2psnark"
     * @param session the I2P session the DHT messages are sent over
     */
    public KRPC(I2PAppContext ctx, String baseName, I2PSession session) {
        this(ctx, baseName, session, (KRPC) null);
    }

    /**
     * <p>Create the DHT instance sharing snark's destination answers.
     *
     * @param ctx the I2P context supplying the log manager and random source
     * @param baseName generally "i2psnark"
     * @param session the I2P session the DHT messages are sent over
     * @param cache the destination answers snark has already paid for, or null for a DHT
     *              that keeps only the copy it stores on each node
     * @since 0.9.72+
     */
    public KRPC(I2PAppContext ctx, String baseName, I2PSession session, DestCache cache) {
        this(ctx, baseName, session, null, cache);
    }

    /**
     * <p>Create the DHT instance sharing state.
     *
     * @param ctx the I2P context, supplying the log manager, random source and router
     * @param baseName generally "i2psnark"
     * @param session the I2P session the DHT messages are sent over
     * @param shared the KRPC instance whose routing table, tracker, and blacklist are shared with
     *               this instance, or null for a standalone instance; a TorrentKRPC passes the main
     *               instance and overrides start() and {@link #stop()} to run only the message
     *               listener and this instance's own receive workers
     */
    protected KRPC(I2PAppContext ctx, String baseName, I2PSession session, KRPC shared) {
        this(ctx, baseName, session, shared, shared != null ? shared._destCache : null);
    }

    /**
     * <p>Create the DHT instance sharing state and destination answers.
     *
     * @param ctx the I2P context, supplying the log manager, random source and router
     * @param baseName generally "i2psnark"
     * @param session the I2P session the DHT messages are sent over
     * @param shared the KRPC instance whose routing table, tracker and blacklist are
     *               shared with this instance, or null for a standalone one
     * @param cache the destination answers snark has already paid for, or null
     */
    private KRPC(I2PAppContext ctx, String baseName, I2PSession session, KRPC shared,
                 DestCache cache) {
        _context = ctx;
        _session = session;
        _destCache = cache;
        _log = ctx.logManager().getLog(KRPC.class);
        _tracker = (shared != null) ? shared._tracker : new DHTTracker(ctx);

        _sentQueries = new ConcurrentHashMap<>();
        _outgoingTokens = new ConcurrentHashMap<>();
        _incomingTokens = new ConcurrentHashMap<>();
        _blacklist = (shared != null) ? shared._blacklist : new ConcurrentHashMap<>();

        // Construct my NodeInfo
        // Pick ports over a big range to marginally increase security
        // If we add a search DHT, adjust to stay out of each other's way
        _qPort = TrackerClient.PORT + 10 + ctx.random().nextInt(65535 - 20 - TrackerClient.PORT);
        _rPort = _qPort + 1;
        if (SECURE_NID) {
            _myNID =
                    NodeInfo.generateNID(
                            session.getMyDestination().calculateHash(), _qPort, _context.random());
            _myID = _myNID.getData();
        } else {
            _myID = new byte[NID.HASH_LENGTH];
            ctx.random().nextBytes(_myID);
            _myNID = new NID(_myID);
        }
        _myNodeInfo = new NodeInfo(_myNID, session.getMyDestination(), _qPort);
        File conf =
                new File(ctx.getConfigDir(), baseName + ".config" + SnarkManager.CONFIG_DIR_SUFFIX);
        _dhtFile = new File(conf, "i2psnark" + DHT_FILE_SUFFIX);
        if (baseName.equals("i2psnark")) {
            _backupDhtFile = null;
        } else {
            File bconf =
                    new File(
                            ctx.getConfigDir(), "i2psnark.config" + SnarkManager.CONFIG_DIR_SUFFIX);
            _backupDhtFile = new File(bconf, "i2psnark" + DHT_FILE_SUFFIX);
        }
        _knownNodes = (shared != null) ? shared._knownNodes : new DHTNodes(ctx, _myNID);

        if (shared == null) {
            start();
        }
    }

    /**
     * <p>Whether tracker queries (get_peers and announce_peer) are served for the
     * given infohash: all infohashes for the main instance in single-dest
     * mode, only the configured torrents for a per-torrent instance.
     *
     * @param ih the infohash being queried
     * @return true if queries for this infohash are served
     */
    private boolean serves(InfoHash ih) {
        return _serveAll || _servedTorrents.contains(ih);
    }

    /**
     * <p>Whether tracker queries are served for every infohash. Multi-dest
     * mode passes false, keeping the main instance a routing-table-only node
     * so probing the primary destination never reveals torrents hosted on
     * per-torrent destinations.
     *
     * @param serveAll true to serve every infohash, false to serve none
     */
    public void setServeAll(boolean serveAll) {
        _serveAll = serveAll;
        if (!serveAll) {
            _servedTorrents.clear();
        }
    }

    /**
     * <p>Serve tracker queries for the given infohash in addition to any already
     * served. A per-torrent DHT instance registers its own torrent; a pooled
     * destination registers each torrent assigned to it, so probing one
     * destination never reveals torrents hosted elsewhere.
     *
     * @param ih the infohash to serve
     */
    public void addServedTorrent(InfoHash ih) {
        _serveAll = false;
        _servedTorrents.add(ih);
    }

    /**
     * <p>Stop serving tracker queries for the given infohash. Called when a
     * torrent is removed from a pooled destination.
     *
     * @param ih the infohash to stop serving
     */
    public void removeServedTorrent(InfoHash ih) {
        _servedTorrents.remove(ih);
    }

    /**
     * <p>Known nodes, not estimated total network size.
     *
     * @return the number of known nodes
     */
    public int size() {
        return _knownNodes.size();
    }

    /**
     * <p>The UDP query port.
     *
     * @return the port number
     */
    public int getPort() {
        return _qPort;
    }

    /**
     * <p>The UDP response port.
     *
     * @return the port number
     */
    public int getRPort() {
        return _rPort;
    }

    /**
     * <p>Datagrams dropped because the receive queue was full, since this instance started.
     *
     * @return the count, 0 while the receive worker has always kept up
     * @since 0.9.72+
     */
    long getRxDropped() {
        return _rxDropped.get();
    }

    /**
     * <p>Ping. We don't have a NID yet so the node is presumed to be absent from our DHT.
     * Non-blocking, does not wait for pong. If and when the pong is received the node will be
     * inserted in our DHT.
     */
    public void ping(Destination dest, int port) {
        NodeInfo nInfo = new NodeInfo(dest, port);
        sendPing(nInfo);
    }

    /**
     * <p>Bootstrapping or background thread. Blocking! This is almost the same as getPeers().
     *
     * @param target the key we are searching for
     * @param maxNodes how many to contact
     * @param maxWait how long to wait for each to reply (not total) must be &gt; 0
     * @param parallel how many outstanding at once (unimplemented, always 1)
     */
    @SuppressWarnings("unchecked")
    private void explore(NID target, int maxNodes, long maxWait, int parallel) {
        List<NodeInfo> nodes = removeSelf(_knownNodes.findClosest(target, maxNodes), _myNodeInfo);
        if (nodes.isEmpty()) {
            if (_log.shouldInfo()) _log.info("DHT is empty, cannot explore");
            return;
        }
        SortedSet<NodeInfo> toTry = new TreeSet<>(new NodeInfoComparator(target));
        toTry.addAll(nodes);
        Set<NodeInfo> tried = new HashSet<>();
        // how many recently-failed nodes we have stepped over without charging them
        // an attempt
        int skips = 0;

        if (_log.shouldInfo()) _log.info("Starting explore of " + SnarkLogFormatter.node(target));
        for (int i = 0; i < maxNodes; i++) {
            if (!_isRunning) break;
            NodeInfo nInfo;
            try {
                nInfo = toTry.first();
            } catch (NoSuchElementException nsee) {
                break;
            }
            toTry.remove(nInfo);
            // see the same skip in getPeersAndAnnounce(): a deaf node costs a query and
            // the whole wait for its timeout, and here it delays filling a stale bucket
            if (recentlyFailed(nInfo) && skips++ < maxNodes) {
                if (_log.shouldDebug())
                    _log.debug("Skipping recently failed node " + nInfo);
                i--;
                continue;
            }
            tried.add(nInfo);

            ReplyWaiter waiter = sendFindNode(nInfo, target);
            if (waiter == null) continue;
            synchronized (waiter) {
                try {
                    waiter.wait(maxWait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            int replyType = waiter.getReplyCode();
            // REPLY_NONE means the query timed out, and timeReached() logged it
            if (replyType == REPLY_NODES) {
                List<NodeInfo> reply = (List<NodeInfo>) waiter.getReplyObject();
                // It seems like we are just going to get back ourselves all the time
                for (NodeInfo ni : reply) {
                    if (!(ni.equals(_myNodeInfo) || tried.contains(ni) || toTry.contains(ni)))
                        toTry.add(ni);
                }
            } else if (replyType == REPLY_NETWORK_FAIL) {
                break;
            } else if (replyType != REPLY_NONE) {
                // REPLY_NONE means nothing came back at all, and the query's own timeout
                // says so, with the node's name and the wait it ran. Reporting it again
                // here as an "unexpected reply" was measured at 93 lines in 37 minutes,
                // every one of them a node that never answered. Anything else is an
                // answer this query cannot use, and that is worth one line - it says the
                // node is speaking a different dialect.
                if (_log.shouldInfo())
                    _log.info("Received an unexpected reply from " + nInfo
                              + " -> Ignored it (type: " + replyName(replyType) + ")");
            }
        }
        if (_log.shouldInfo()) _log.info("Finished explore of " + SnarkLogFormatter.node(target));
    }

    /**
     * <p>Local lookup only.
     *
     * @param ih a 20-byte info hash
     * @param max max to return
     * @return list or empty list (never null)
     */
    public List<NodeInfo> findClosest(byte[] ih, int max) {
        List<NodeInfo> nodes = _knownNodes.findClosest(new InfoHash(ih), max);
        return nodes;
    }

    /**
     * <p>Find peers for a torrent, announcing to the closest annMax nodes found. This is an
     * iterative lookup in the DHT. Blocking! Caller should run in a thread.
     *
     * @param ih the Info Hash (torrent)
     * @param max maximum number of peers to return
     * @param maxWait the maximum time to wait (ms) must be &gt; 0
     * @param annMax the number of peers to announce to
     * @param annMaxWait the maximum total time to wait for announces, may be 0 to return
     *                   immediately without waiting for acks
     * @param isSeed true if seed, false for a leech
     * @param noSeeds true if we do not want seeds in the result
     * @return possibly empty (never null)
     */
    public Collection<Hash> getPeersAndAnnounce(
            byte[] ih,
            int max,
            long maxWait,
            int annMax,
            long annMaxWait,
            boolean isSeed,
            boolean noSeeds) {
        return lookupPeers(ih, max, maxWait, annMax, annMaxWait, isSeed, noSeeds, true);
    }

    /**
     * <p>Find peers for a torrent and leave the swarm alone - the same iterative get_peers
     * as {@link #getPeersAndAnnounce}, with no announce afterwards. A torrent that is
     * only looking the metadata up holds no data for this swarm and is deleted minutes
     * later, so announcing it spends one announce_peer round trip per node and gets
     * refused by every node that never handed us a token for it. Blocking! Caller should
     * run in a thread.
     *
     * @param ih the Info Hash (torrent)
     * @param max maximum number of peers to return
     * @param maxWait the maximum time to wait (ms) must be &gt; 0
     * @param noSeeds true if we do not want seeds in the result
     * @return possibly empty (never null)
     * @since 0.9.72+
     */
    public Collection<Hash> getPeers(byte[] ih, int max, long maxWait, boolean noSeeds) {
        return lookupPeers(ih, max, maxWait, 0, 0, false, noSeeds, false);
    }

    /**
     * <p>The iterative get_peers, with the announce that follows it optional.
     *
     * @param ih the Info Hash (torrent)
     * @param max maximum number of peers to return
     * @param maxWait the maximum time to wait (ms) must be &gt; 0
     * @param annMax the number of peers to announce to, unused without the announce
     * @param annMaxWait the maximum total time to wait for announces, may be 0
     * @param isSeed true if seed, false for a leech
     * @param noSeeds true if we do not want seeds in the result
     * @param andAnnounce true to announce to the swarm once the lookup is done
     * @return possibly empty (never null)
     * @since 0.9.72+
     */
    @SuppressWarnings("unchecked")
    private Collection<Hash> lookupPeers(
            byte[] ih,
            int max,
            long maxWait,
            int annMax,
            long annMaxWait,
            boolean isSeed,
            boolean noSeeds,
            boolean andAnnounce) {
        // check local tracker first
        InfoHash iHash = new InfoHash(ih);
        Collection<Hash> rv = _tracker.getPeers(iHash, max, noSeeds);
        rv.remove(_myNodeInfo.getHash());
        if (rv.size() >= max) {
            // we have enough local peers, but still announce remotely so
            // other nodes can find us; no lookup was done, so spray the
            // kbuckets like we do when a lookup fails
            if (andAnnounce)
                announce(ih, annMax, annMaxWait, isSeed);
            return rv;
        }
        rv = new HashSet<>(rv);
        long endTime = _context.clock().now() + maxWait;

        // needs to be much higher than log(size) since many lookups will fail
        // at first and we will give up too early
        int maxNodes = 30;
        // Initial set to try, will get added to as we go
        List<NodeInfo> nodes = removeSelf(_knownNodes.findClosest(iHash, maxNodes), _myNodeInfo);
        NodeInfoComparator comp = new NodeInfoComparator(iHash);
        SortedSet<NodeInfo> toTry = new TreeSet<>(comp);
        SortedSet<NodeInfo> heardFrom = new TreeSet<>(comp);
        toTry.addAll(nodes);
        SortedSet<NodeInfo> tried = new TreeSet<>(comp);
        // how many recently-failed nodes we have stepped over without charging them
        // an attempt
        int skips = 0;

        if (_log.shouldInfo())
            _log.info("Starting get_peers for " + SnarkLogFormatter.infoHash(ih)
                      + " -> DHT key: " + SnarkLogFormatter.node(new NID(ih))
                      + " * To try: " + nodes.size());
        for (int i = 0; i < maxNodes; i++) {
            if (!_isRunning || Thread.currentThread().isInterrupted()) break;
            NodeInfo nInfo;
            try {
                nInfo = toTry.first();
            } catch (NoSuchElementException nsee) {
                break;
            }
            toTry.remove(nInfo);
            // A node that failed to answer a query recently is unlikely to answer this
            // one, and trying it spends one of the limited attempts plus up to 45 s of
            // the lookup's clock. Skip it without counting the attempt, but keep a bound
            // on how many we step over so a routing table full of deaf nodes cannot turn
            // this into an unbounded walk.
            if (recentlyFailed(nInfo) && skips++ < maxNodes) {
                if (_log.shouldDebug())
                    _log.debug("Skipping recently failed node " + nInfo);
                i--;
                continue;
            }
            tried.add(nInfo);
            if (_log.shouldDebug()) {
                // one line per attempt, naming the query and the torrent it is for:
                // several torrents' DHT threads interleave, so the round's own INFO
                // line can be hundreds of lines away by the time this one is read
                _log.debug("Trying the closest get_peers node " + nInfo
                           + " -> Infohash: " + SnarkLogFormatter.infoHash(ih)
                           + " * Attempt: " + (i + 1) + " of " + maxNodes);
            }

            long toWait = endTime - _context.clock().now();
            if (toWait <= 0) break;
            ReplyWaiter waiter = sendGetPeers(nInfo, iHash, noSeeds);
            if (waiter == null) continue;
            synchronized (waiter) {
                try {
                    waiter.wait(Math.min((long) 45 * 1000, toWait));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            int replyType = waiter.getReplyCode();
            // REPLY_NONE means the query timed out, and timeReached() logged it
            if (replyType == REPLY_PONG) {
                if (_log.shouldDebug()) _log.debug("Received pong from " + nInfo);
            } else if (replyType == REPLY_PEERS) {
                heardFrom.add(waiter.getSentTo());
                // receivePeers() logs the reply itself, with the node named
                List<Hash> reply = (List<Hash>) waiter.getReplyObject();
                // shouldn't send us an empty peers list but through
                // 0.9.8.1 it will; keep walking when empty so a node with no
                // stored peers cannot end the lookup for a small swarm
                if (!reply.isEmpty()) {
                    for (int j = 0; j < reply.size() && rv.size() < max; j++) {
                        Hash h = reply.get(j);
                        if (!h.equals(_myNodeInfo.getHash())) rv.add(h);
                    }
                }
                if (_log.shouldInfo())
                    _log.info("Received " + reply.size() + " peers from " + nInfo
                              + " -> Total: " + rv.size() + " peers");
                if (rv.size() >= max) {
                    break;
                }
            } else if (replyType == REPLY_NODES) {
                heardFrom.add(waiter.getSentTo());
                List<NodeInfo> reply = (List<NodeInfo>) waiter.getReplyObject();
                for (NodeInfo ni : reply) {
                    if (!(ni.equals(_myNodeInfo) || tried.contains(ni) || toTry.contains(ni)))
                        toTry.add(ni);
                }
            } else if (replyType == REPLY_NETWORK_FAIL) {
                break;
            } else if (replyType != REPLY_NONE) {
                // REPLY_NONE means nothing came back at all, and the query's own timeout
                // says so, with the node's name and the wait it ran. Reporting it again
                // here as an "unexpected reply" was measured at 93 lines in 37 minutes,
                // every one of them a node that never answered. Anything else is an
                // answer this query cannot use, and that is worth one line - it says the
                // node is speaking a different dialect.
                if (_log.shouldInfo())
                    _log.info("Received an unexpected reply from " + nInfo
                              + " -> Ignored it (type: " + replyName(replyType) + ")");
            }
            if (_context.clock().now() > endTime) break;
            if (!toTry.isEmpty()
                    && !heardFrom.isEmpty()
                    && comp.compare(toTry.first(), heardFrom.first()) >= 0) {
                if (_log.shouldInfo())
                    _log.info("Finished get_peers -> Nothing closer * Nodes tried: " + (i + 1));
                break;
            }
        }
        // now announce
        if (andAnnounce) {
            if (!heardFrom.isEmpty() && !Thread.currentThread().isInterrupted()) {
                announce(ih, isSeed);
                // announce to the closest we've heard from
                int annCnt = 0;
                for (Iterator<NodeInfo> iter = heardFrom.iterator();
                        iter.hasNext()
                                && annCnt < annMax
                                && _isRunning
                                && !Thread.currentThread().isInterrupted(); ) {
                    NodeInfo annTo = iter.next();
                    if (_log.shouldInfo())
                        _log.info("Announcing to the closest node found by get_peers"
                                  + " -> Node: " + annTo);
                    long toWait = annMaxWait > 0 ? Math.min(annMaxWait, (long) 60 * 1000) : 0;
                    // measure this announce only - subtracting the time since the
                    // loop start each pass charged every iteration for all the
                    // earlier ones and collapsed the budget early
                    long iterStart = _context.clock().now();
                    if (announce(ih, annTo, toWait, isSeed)) annCnt++;
                    if (annMaxWait > 0) {
                        annMaxWait -= _context.clock().now() - iterStart;
                        if (annMaxWait < 1000) break;
                    }
                }
            } else {
                // spray it, but unlikely to work, we just went through the kbuckets,
                // so this is essentially just a retry
                if (_log.shouldInfo())
                    _log.info("Announcing to the closest kbucket nodes -> Get_peers failed");
                announce(ih, annMax, annMaxWait, isSeed);
            }
        }
        if (_log.shouldDebug()) {
            // the nodes that answered first - they are the ones the announce used,
            // and the ones worth retrying; the rest is background
            _log.debug("Finished get_peers -> Returning " + rv.size() + " peers"
                       + SnarkLogFormatter.onOwnLine(
                               SnarkLogFormatter.nodeList(nids(heardFrom), "Heard from",
                                                          heardFrom.size()))
                       + SnarkLogFormatter.onOwnLine(
                               SnarkLogFormatter.nodeList(nids(tried), "Tried", tried.size()))
                       + SnarkLogFormatter.onOwnLine(
                               SnarkLogFormatter.nodeList(nids(toTry), "Not tried",
                                                          toTry.size())));
        }
        return rv;
    }

    /**
     * <p>Announce to ourselves. Non-blocking.
     *
     * @param ih the Info Hash (torrent)
     */
    public void announce(byte[] ih, boolean isSeed) {
        InfoHash iHash = new InfoHash(ih);
        _tracker.announce(iHash, _myNodeInfo.getHash(), isSeed);
    }

    /**
     * <p>Announce somebody else we know about to ourselves. Non-blocking.
     *
     * @param ih the Info Hash (torrent)
     * @param peerHash the peer's Hash
     */
    public void announce(byte[] ih, byte[] peerHash, boolean isSeed) {
        InfoHash iHash = new InfoHash(ih);
        _tracker.announce(iHash, new Hash(peerHash), isSeed);
    }

    /**
     * <p>Remove reference to ourselves in the local tracker. Use when shutting down the torrent
     * locally. Non-blocking.
     *
     * @param ih the Info Hash (torrent)
     */
    public void unannounce(byte[] ih) {
        InfoHash iHash = new InfoHash(ih);
        _tracker.unannounce(iHash, _myNodeInfo.getHash());
    }

    /**
     * <p>Not recommended - use {@link #getPeersAndAnnounce}.
     *
     * <p>Announce to the closest peers in the local DHT. This is NOT iterative - call getPeers()
     * first to get the closest peers into the local DHT. Blocking unless maxWait &lt;= 0 Caller
     * should run in a thread. This also automatically announces ourself to our local tracker. For
     * best results do a getPeersAndAnnounce() instead, as this announces to the closest in the
     * kbuckets, it does NOT sort through the known nodes hashmap.
     *
     * @param ih the Info Hash (torrent)
     * @param max maximum number of peers to announce to
     * @param maxWait the maximum total time to wait (ms) or 0 to do all in parallel and return
     * @param isSeed true if seed, false if leech
     * @return the number of successful announces, not counting ourselves.
     */
    public int announce(byte[] ih, int max, long maxWait, boolean isSeed) {
        announce(ih, isSeed);
        int rv = 0;
        InfoHash iHash = new InfoHash(ih);
        List<NodeInfo> nodes = removeSelf(_knownNodes.findClosest(iHash, max), _myNodeInfo);
        if (_log.shouldInfo())
            _log.info("Found " + nodes.size() + " nodes to announce to -> Infohash: "
                      + SnarkLogFormatter.infoHash(iHash.getData()));
        for (NodeInfo nInfo : nodes) {
            if (!_isRunning || Thread.currentThread().isInterrupted()) break;
            // measure this announce only, see the getPeersAndAnnounce loop
            long iterStart = _context.clock().now();
            if (announce(ih, nInfo, Math.min(maxWait, (long) 60 * 1000), isSeed)) rv++;
            maxWait -= _context.clock().now() - iterStart;
            if (maxWait < 1000) break;
        }
        return rv;
    }

    /**
     * <p>
     * Announce to a single DHT peer. Blocking unless maxWait &lt;= 0 Caller should run in a thread.
     * For best results do a getPeers() first so we have a token.
     *
     * @param ih the Info Hash (torrent)
     * @param nInfo the peer to announce to
     * @param maxWait the maximum time to wait (ms) or 0 to return immediately.
     * @param isSeed true if seed, false if leech
     * @return true if the peer replied with a pong, or - when maxWait was 0 -
     *         true as soon as the announce was queued without waiting
     */
    private boolean announce(byte[] ih, NodeInfo nInfo, long maxWait, boolean isSeed) {
        InfoHash iHash = new InfoHash(ih);
        Token token = _incomingTokens.get(nInfo.getNID());
        if (token != null && token.lastSeen() < _context.clock().now() - MAX_INBOUND_TOKEN_AGE) {
            token = null;
        }
        if (token == null) {
            // we have no token, have to do a getPeers first to get a token
            if (maxWait <= 0) return false;
            if (_log.shouldInfo())
                _log.info("No token for announce to " + nInfo + " -> Sending get_peers first");
            ReplyWaiter waiter = sendGetPeers(nInfo, iHash, false);
            if (waiter == null) return false;
            long start = _context.clock().now();
            synchronized (waiter) {
                try {
                    waiter.wait(maxWait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            int replyType = waiter.getReplyCode();
            if (!(replyType == REPLY_PEERS || replyType == REPLY_NODES)) {
                if (_log.shouldInfo())
                    _log.info("Announce aborted -> Get_peers failed for " + nInfo);
                return false;
            }
            // we should have a token now
            token = _incomingTokens.get(nInfo.getNID());
            if (token == null
                    || token.lastSeen() < _context.clock().now() - MAX_INBOUND_TOKEN_AGE) {
                if (_log.shouldInfo())
                    _log.info("Announce aborted -> No token after get_peers from " + nInfo);
                return false;
            }
            maxWait -= _context.clock().now() - start;
            if (maxWait < 1000) {
                if (_log.shouldInfo())
                    _log.info("Announce aborted -> Out of time after get_peers from " + nInfo);
                return false;
            }
        }

        // send and wait on rcv msg lock unless maxWait <= 0
        ReplyWaiter waiter = sendAnnouncePeer(nInfo, iHash, token, isSeed);
        if (waiter == null) return false;
        if (maxWait <= 0) return true;
        synchronized (waiter) {
            try {
                waiter.wait(maxWait);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        int replyType = waiter.getReplyCode();
        return replyType == REPLY_PONG;
    }

    /**
     * <p>Starts the receive workers and drops whatever an earlier run left queued.
     * Subclasses that register their own listeners must call this before they do:
     * a queue with no worker behind it fills once and then loses every datagram
     * that arrives after it.
     *
     * @since 0.9.72+
     */
    protected final void startRxWorkers() {
        _rxQueue.clear();
        addRxWorker();
    }

    /**
     * <p>Stops the receive workers and drops whatever they left queued. Call after
     * the port listeners are gone, so nothing can add to the queue behind them.
     *
     * @since 0.9.72+
     */
    protected final void stopRxWorkers() {
        for (Receiver r : _receivers) {
            r.interrupt();
        }
        _receivers.clear();
        _rxWorkers.set(0);
        _rxQueue.clear();
    }

    /**
     * <p>Starts one more receive worker, if the DHT is running and the pool has room.
     * Called at start, by {@link #enqueue} when the queue backs up or no worker is
     * left, and by a worker that retires to find work waiting behind it.
     *
     * @return true if a worker was started
     * @since 0.9.72+
     */
    private boolean addRxWorker() {
        if (!_isRunning) {
            return false;
        }
        while (true) {
            int workers = _rxWorkers.get();
            if (workers >= RX_THREADS_MAX) {
                return false;
            }
            if (_rxWorkers.compareAndSet(workers, workers + 1)) {
                _receivers.add(new Receiver());
                return true;
            }
        }
    }

    /**
     * <p>Whether a receive worker may leave the pool: it has found the queue empty
     * {@link #RX_WORKER_IDLE_POLLS} polls in a row, the pool is above its floor, and
     * nothing is waiting for it right now. The queue is checked at the moment of the
     * decision, not at the moment of the empty poll, because a datagram that arrived
     * in between has to be left somebody to read it.
     *
     * @param workers workers in the pool now
     * @param idlePolls polls this worker has found the queue empty on in a row
     * @param queued true if the queue holds a datagram right now
     * @return true if this worker should exit
     * @since 0.9.72+
     */
    static boolean retireWorker(int workers, int idlePolls, boolean queued) {
        return idlePolls >= RX_WORKER_IDLE_POLLS && workers > RX_THREADS_MIN && !queued;
    }

    /**
     * <p>Start the DHT. Loads the DHT from file. Can't be restarted after stopping.
     */
    public synchronized void start() {
        if (_isRunning) return;
        if (_log.shouldInfo()) _log.info("KRPC starting");
        // set before the worker is created, its loop reads it
        _isRunning = true;
        // the worker has to be running before the session starts handing datagrams over
        startRxWorkers();
        _session.addMuxedSessionListener(this, I2PSession.PROTO_DATAGRAM_RAW, _rPort);
        _session.addMuxedSessionListener(this, I2PSession.PROTO_DATAGRAM, _qPort);
        _knownNodes.start();
        _tracker.start();
        PersistDHT.loadDHT(this, _dhtFile, _backupDhtFile);
        // start the cleaner and explore threads
        _cleaner = new Cleaner();
        _explorer = new Explorer((long) 5 * 1000);
        _txPkts.set(0);
        _rxPkts.set(0);
        _txBytes.set(0);
        _rxBytes.set(0);
        _started = _context.clock().now();
        _nodesLastSaved = _started;
    }

    /** <p>Stop everything. */
    public synchronized void stop() {
        if (!_isRunning) return;
        _isRunning = false;
        if (_log.shouldInfo()) _log.info("KRPC stopping");
        _cleaner.cancel();
        _explorer.cancel();
        // unregister port listeners
        _session.removeListener(I2PSession.PROTO_DATAGRAM, _qPort);
        _session.removeListener(I2PSession.PROTO_DATAGRAM_RAW, _rPort);
        // now nothing else can add to the queue
        stopRxWorkers();
        // clear the DHT and tracker
        _tracker.stop();
        // don't lose all our peers if we didn't have time to check them
        boolean saveAll = _context.clock().now() - _started < 20 * 60 * 1000;
        PersistDHT.saveDHT(_knownNodes, saveAll, _dhtFile);
        _knownNodes.stop();
        for (Iterator<ReplyWaiter> iter = _sentQueries.values().iterator(); iter.hasNext(); ) {
            ReplyWaiter waiter = iter.next();
            iter.remove();
            waiter.networkFail();
        }
        _outgoingTokens.clear();
        _incomingTokens.clear();
        _blacklist.clear();
    }

    /**
     * <p>Clears the tracker and DHT data. Call after saving DHT data to disk.
     */
    public void clear() {
        _tracker.stop();
        _knownNodes.clear();
    }

    /**
     * <p>Debug info, HTML formatted.
     *
     * @return HTML string with DHT status information
     */
    public String renderStatusHTML() {
        long uptime = Math.max(1000, _context.clock().now() - _started);
        StringBuilder buf = new StringBuilder(256);
        String separator = " <span class=bullet>&nbsp;&bullet;&nbsp;</span> ";
        String bullet = " &bullet; ";
        buf.append("<div class=debugStats>")
                .append("<span id=rx_in class=stat><b>Received:</b> <span class=dbug>")
                .append(_rxPkts.get())
                .append(" packets")
                .append(bullet)
                .append(DataHelper.formatSize2(_rxBytes.get()).replace("i", ""))
                .append("B")
                .append(bullet)
                .append(DataHelper.formatSize2Decimal(_rxBytes.get() * 1000 / uptime))
                .append("B/s")
                .append(bullet)
                .append(_incomingTokens.size())
                .append(" tokens")
                .append(bullet)
                .append(_rxDropped.get())
                .append(" dropped")
                .append(bullet)
                .append(_rxWorkers.get())
                .append(" receive workers</span></span>")
                .append(separator)
                .append("<span id=rx_out class=stat><b>Sent:</b> <span class=dbug>")
                .append(_txPkts.get())
                .append(" packets")
                .append(bullet)
                .append(DataHelper.formatSize2(_txBytes.get()).replace("i", ""))
                .append("B")
                .append(bullet)
                .append(DataHelper.formatSize2Decimal(_txBytes.get() * 1000 / uptime))
                .append("B/s")
                .append(bullet)
                .append(_outgoingTokens.size())
                .append(" tokens</span></span>")
                .append(separator)
                .append("<span id=q_pending class=stat><b>Queries pending:</b> <span class=dbug>")
                .append(_sentQueries.size())
                .append("</span></span></div>");
        _tracker.renderStatusHTML(buf);
        buf.append("<span id=blacklisted class=stat><b>Blacklisted Peers:</b> <span class=dbug>")
                .append(markedCount())
                .append("</span></span>")
                .append("</div>");
        return buf.toString();
    }

    /**
     * <p>How many nodes the walks are stepping over right now - the runs that have reached the
     * blacklist bar, not every run still counting toward it. Counting the map itself would
     * report a node that has missed one reply as blacklisted.
     *
     * @return the number of marked nodes
     */
    private int markedCount() {
        long now = _context.clock().now();
        int rv = 0;
        for (BlacklistMark mark : _blacklist.values()) {
            if (mark._markedAt > 0 && mark._expiresAt > now) {
                rv++;
            }
        }
        return rv;
    }

    /**
     * <p>Send a ping query to a node, on the query port.
     * Blocking if we have to look up the dest for the nodeinfo.
     *
     * @param nInfo who to send it to
     * @return null on error
     */
    private ReplyWaiter sendPing(NodeInfo nInfo) {
        if (_log.shouldDebug()) {
            _log.debug("Sending ping to " + nInfo);
        }
        Map<String, Object> map = new HashMap<>();
        map.put("q", "ping");
        Map<String, Object> args = new HashMap<>();
        map.put("a", args);
        return sendQuery(nInfo, map, true);
    }

    /**
     * <p>Send a find_node query to a node, on the query port.
     * Blocking if we have to look up the dest for the nodeinfo.
     *
     * @param nInfo who to send it to
     * @param tID target ID we are looking for
     * @return null on error
     */
    private ReplyWaiter sendFindNode(NodeInfo nInfo, NID tID) {
        if (_log.shouldInfo()) {
            _log.info("Sending find_node to " + nInfo + " -> Target: "
                      + SnarkLogFormatter.node(tID));
        }
        Map<String, Object> map = new HashMap<>();
        map.put("q", "find_node");
        Map<String, Object> args = new HashMap<>();
        args.put("target", tID.getData());
        map.put("a", args);
        return sendQuery(nInfo, map, true);
    }

    /**
     * <p>Send a get_peers query to a node, on the query port.
     * Blocking if we have to look up the dest for the nodeinfo.
     *
     * @param nInfo who to send it to
     * @param ih the info hash to look up
     * @param noSeeds true if we do not want seeds in the result
     * @return null on error
     */
    private ReplyWaiter sendGetPeers(NodeInfo nInfo, InfoHash ih, boolean noSeeds) {
        // Per-query flow control - the announce loop writes hundreds of these a
        // minute and the reply path already reports what came of each one.
        if (_log.shouldDebug()) {
            _log.debug("Sending get_peers to " + nInfo + " -> Infohash: "
                       + SnarkLogFormatter.infoHash(ih.getData()));
        }
        Map<String, Object> map = new HashMap<>();
        map.put("q", "get_peers");
        Map<String, Object> args = new HashMap<>();
        args.put("info_hash", ih.getData());
        if (noSeeds) {
            args.put("noseed", Integer.valueOf(1));
        }
        args.put("scrape", Integer.valueOf(1));
        map.put("a", args);
        ReplyWaiter rv = sendQuery(nInfo, map, true);
        if (rv != null) {
            rv.setSentObject(ih);
        } // save the InfoHash so we can get it later
        return rv;
    }

    /**
     * <p>Send an announce_peer query to a node, on the response port.
     * Non-blocking, will fail if we don't have the dest for the nodeinfo.
     *
     * @param nInfo who to send it to
     * @param ih the info hash to announce
     * @param token the token received from a previous get_peers response
     * @param isSeed true if seed, false if leech
     * @return null on error
     */
    private ReplyWaiter sendAnnouncePeer(NodeInfo nInfo, InfoHash ih, Token token, boolean isSeed) {
        if (_log.shouldInfo()) {
            _log.info("Sending announce to " + nInfo + " -> Announcing as a "
                      + (isSeed ? "seed" : "leech") + " * Infohash: "
                      + SnarkLogFormatter.infoHash(ih.getData()));
        }
        Map<String, Object> map = new HashMap<>();
        map.put("q", "announce_peer");
        Map<String, Object> args = new HashMap<>();
        args.put("info_hash", ih.getData());
        args.put("port", Integer.valueOf(TrackerClient.PORT)); // port ignored
        args.put("token", token.getData());
        args.put("seed", Integer.valueOf(isSeed ? 1 : 0));
        map.put("a", args);
        ReplyWaiter rv = sendQuery(nInfo, map, false); // no need to sign announce, we have a token
        return rv;
    }

    /**
     * <p>Send a pong response, on the response port used by all responses.
     *
     * @param nInfo who to send it to
     * @param msgID the message ID to respond to
     * @return true if the response was queued for delivery to the peer
     */
    private boolean sendPong(NodeInfo nInfo, MsgID msgID) {
        if (_log.shouldDebug()) {
            _log.debug("Sending pong to " + nInfo);
        }
        Map<String, Object> map = new HashMap<>();
        Map<String, Object> resps = new HashMap<>();
        map.put("r", resps);
        return sendResponse(nInfo, msgID, map);
    }

    /**
     * <p>Send a nodes response (no token).
     *
     * @param nInfo who to send it to
     * @param msgID the message ID to respond to
     * @param ids the concatenated 54-byte node infos
     * @return true if the response was queued for delivery to the peer
     */
    private boolean sendNodes(NodeInfo nInfo, MsgID msgID, byte[] ids) {
        return sendNodes(nInfo, msgID, null, ids);
    }

    /**
     * <p>Send a nodes response (token is null for find_node, non-null for get_peers).
     *
     * @param nInfo who to send it to
     * @param msgID the message ID to respond to
     * @param token the token to include, or null for find_node responses
     * @param ids the concatenated 54-byte node infos
     * @return true if the response was queued for delivery to the peer
     */
    private boolean sendNodes(NodeInfo nInfo, MsgID msgID, Token token, byte[] ids) {
        return sendNodes(nInfo, msgID, token, ids, null, null);
    }

    /**
     * <p>Send a nodes response, optionally with BEP 33 scrape bloom filters.
     *
     * @param nInfo who to send it to
     * @param msgID the message ID to respond to
     * @param token the token to include, or null for find_node responses
     * @param ids the concatenated 54-byte node infos
     * @param bFsd 256-byte seed filter, null to omit
     * @param bFpe 256-byte peer filter, null to omit
     * @return true if the response was queued for delivery to the peer
     */
    private boolean sendNodes(
            NodeInfo nInfo, MsgID msgID, Token token, byte[] ids, byte[] bFsd, byte[] bFpe) {
        if (_log.shouldInfo()) {
            _log.info("Sending nodes to " + nInfo);
        }
        Map<String, Object> map = new HashMap<>();
        Map<String, Object> resps = new HashMap<>();
        map.put("r", resps);
        if (token != null) {
            resps.put("token", token.getData());
        }
        resps.put("nodes", ids);
        if (bFsd != null && bFpe != null) {
            resps.put("BFsd", bFsd);
            resps.put("BFpe", bFpe);
        }
        return sendResponse(nInfo, msgID, map);
    }

    /**
     * <p>Send a peers response, optionally with BEP 33 scrape bloom filters.
     *
     * @param nInfo who to send it to
     * @param msgID the message ID to respond to
     * @param token non-null token to include
     * @param peers the list of peer hashes to send
     * @param bFsd 256-byte seed filter, null to omit
     * @param bFpe 256-byte peer filter, null to omit
     * @return true if the response was queued for delivery to the peer
     */
    private boolean sendPeers(
            NodeInfo nInfo, MsgID msgID, Token token, List<byte[]> peers, byte[] bFsd, byte[] bFpe) {
        if (_log.shouldInfo()) {
            _log.info("Sending peers to " + nInfo);
        }
        Map<String, Object> map = new HashMap<>();
        Map<String, Object> resps = new HashMap<>();
        map.put("r", resps);
        resps.put("token", token.getData());
        resps.put("values", peers);
        if (bFsd != null && bFpe != null) {
            resps.put("BFsd", bFsd);
            resps.put("BFpe", bFpe);
        }
        return sendResponse(nInfo, msgID, map);
    }



    /**
     * <p>Send a query message.
     * Blocking if repliable and we must lookup b32.
     *
     * @param nInfo who to send it to
     * @param map the bencoded message to send
     * @param repliable true for all but announce
     * @return null on error
     */
    @SuppressWarnings("unchecked")
    private ReplyWaiter sendQuery(NodeInfo nInfo, Map<String, Object> map, boolean repliable) {
        // Peers may echo our own node entry back to us; drop rather than throw,
        // which used to kill the DHTFetcher thread and disable DHT lookups.
        if (nInfo.equals(_myNodeInfo)) {
            if (_log.shouldInfo())
                _log.info("Dropping a query to " + nInfo + " -> It is our own node");
            return null;
        }
        if (nInfo.getDestination() == null) {
            NodeInfo newInfo = _knownNodes.get(nInfo.getNID());
            if (newInfo != null && newInfo.getDestination() != null) {
                nInfo = newInfo;
            } else if (!repliable) { // Don't lookup for announce query, we should already have it
                if (_log.shouldDebug())
                    _log.debug("Dropping non-repliable query -> No destination for " + nInfo);
                return null;
            } else {
                // Lookup the dest for the hash
                // TODO spin off into thread or queue? We really don't want to block here
                if (!lookupDest(nInfo)) {
                    // A node with no reachable destination is the normal state of a
                    // DHT walk, not an anomaly, and timeout() below records the node
                    // if it fails often enough to be worth evicting.
                    if (_log.shouldDebug()) {
                        _log.debug("Dropping repliable query -> No destination for " + nInfo);
                    }
                    timeout(nInfo);
                    return null;
                }
            }
        }
        map.put("y", "q");
        MsgID mID = new MsgID(_context);
        map.put("t", mID.getData());
        Map<String, Object> args = (Map<String, Object>) map.get("a");
        if (args == null) {
            throw new IllegalArgumentException("No arguments supplied");
        }
        args.put("id", _myID);
        int port = nInfo.getPort();
        if (!repliable) {
            port++;
        }
        boolean success = sendMessage(nInfo.getDestination(), port, map, repliable);
        if (success) {
            ReplyWaiter rv = new ReplyWaiter(mID, nInfo, null, null); // save for the caller to get
            _sentQueries.put(mID, rv);
            return rv;
        }
        return null;
    }

    /**
     * <p>Send a response message.
     *
     * @param nInfo who to send it to
     * @param msgID the message ID to respond to
     * @param map the bencoded response message
     * @return true if the message was queued for delivery to the peer; false if
     *         it was dropped as self-addressed or as having no destination
     */
    @SuppressWarnings("unchecked")
    private boolean sendResponse(NodeInfo nInfo, MsgID msgID, Map<String, Object> map) {
        // drop rather than throw, see sendQuery()
        if (nInfo.equals(_myNodeInfo)) {
            if (_log.shouldInfo())
                _log.info("Dropping a response to " + nInfo + " -> It is our own node");
            return false;
        }
        if (_log.shouldDebug()) {
            _log.debug("Sending response to " + nInfo);
        }
        if (nInfo.getDestination() == null) {
            NodeInfo newInfo = _knownNodes.get(nInfo.getNID());
            if (newInfo != null && newInfo.getDestination() != null) {
                nInfo = newInfo;
            } else { // TODO: lookup b32?
                if (_log.shouldInfo())
                    _log.info("Dropping response -> No destination for " + nInfo);
                return false;
            }
        }
        map.put("y", "r");
        map.put("t", msgID.getData());
        Map<String, Object> resps = (Map<String, Object>) map.get("r");
        if (resps == null) {
            throw new IllegalArgumentException("No response received");
        }
        resps.put("id", _myID);
        return sendMessage(nInfo.getDestination(), nInfo.getPort() + 1, map, false);
    }

    /**
     * <p>The destination for a node that lacks one: from snark's shared destination cache
     * when it holds an answer, otherwise from a network-database search whose answer goes
     * back there. Blocking only when the search runs. Package-visible so the sharing can
     * be pinned by test.
     *
     * @param nInfo the node to look up
     * @return true if a destination was resolved and cached on the node
     */
    boolean lookupDest(NodeInfo nInfo) {
        Hash h = nInfo.getHash();
        Destination cached = _destCache != null ? _destCache.cachedDest(h) : null;
        // A cached destination that does not hash to the node is no answer at all, so
        // the naming lookup below gets the chance to supply the right one.
        if (cached != null && attachDestination(nInfo, cached)) {
            return true;
        }
        long quiet = _destCache != null ? _destCache.destLookupQuiet(h) : 0;
        if (quiet > 0) {
            // The dial path already asked and got nothing. The swarm keeps naming the
            // same node for the life of a torrent, and every query aimed at it used to
            // pay for that same search again - 3,348 dropped queries in a four hour
            // window, each behind a lookup that had already failed.
            if (_log.shouldDebug()) {
                _log.debug("Skipping a destination lookup for " + SnarkLogFormatter.dest(h)
                           + " -> Held as unresolvable"
                           + " * Retry in: " + DataHelper.formatDuration(quiet));
            }
            return false;
        }
        try {
            Destination dest =
                    _session.lookupDest(
                            h, DEST_LOOKUP_TIMEOUT); // use a short timeout for now
            if (_destCache != null) {
                // the answer, including "nothing", so the next query for this node and
                // the next dial of this peer share one backoff rather than two
                _destCache.noteDest(h, dest);
            }
            if (dest != null && attachDestination(nInfo, dest)) {
                if (_log.shouldInfo()) {
                    _log.info("Resolved the destination for " + nInfo);
                }
                return true;
            }
        } catch (I2PSessionException ise) {
            // Usually thread interrupted on torrent/router shutdown - the caller
            // reports the query being dropped, this says why the lookup could not run
            if (_log.shouldDebug()) {
                // the session's own words are the reason, so nothing else is added
                // between the event and it
                _log.debug("Destination lookup failed for " + nInfo + " -> "
                           + DataHelper.messageOf(ise));
            }
        }
        // A node with no reachable destination is the normal state of a DHT walk, and
        // the caller logs the query it is dropping because of it, so nothing here
        // needs to say the lookup found nothing
        return false;
    }

    /**
     * <p>Attach a resolved destination to a node, and say what was wrong when the
     * destination is not the one the node's hash names.
     *
     * <p>Both ways of getting here can produce a mismatch that is not our bug: a
     * peer's node list may pair a node id with a destination belonging to another
     * hash, and the shared destination cache may still hold an entry that outlived
     * its key. The setter used to throw straight through the caller, and the caller
     * is the peer-fetch thread partway through a walk, so one bad node cost the
     * torrent every peer the rest of that walk would have found, with the reason on
     * stderr and nothing in the router log. One bad node is worth a log line and a
     * skip, not a lost fetch.
     *
     * @param nInfo the node to attach the destination to
     * @param dest the destination resolved for that node's hash
     * @return true if the node now carries the destination, false if it was refused
     * @since 0.9.72+
     */
    boolean attachDestination(NodeInfo nInfo, Destination dest) {
        try {
            nInfo.setDestination(dest);
            return true;
        } catch (IllegalArgumentException iae) {
            if (_log.shouldWarn()) {
                Hash want = nInfo.getHash();
                Hash got = dest.calculateHash();
                // Two hashes that print the same and still fail to compare are a
                // different fault from a peer pairing the wrong destination with the
                // node, and the reader needs to know which one they are looking at.
                boolean sameText = want.toBase64().equals(got.toBase64());
                _log.warn("Rejected a DHT node's destination -> " +
                          (sameText ? "It prints the same hash but does not compare equal"
                                    : "It hashes to a different node") +
                          "\n* Node: " + nInfo +
                          " * Expected: [" + want.toShortBase32() + ']' +
                          " * Received: [" + got.toShortBase32() + ']');
            }
            return false;
        }
    }

    /**
     * <p>Lowest-level send message call.
     *
     * @param dest the destination to send to
     * @param toPort the port to send to
     * @param map the bencoded message to send
     * @param repliable true for all but announce
     * @return true if the datagram was handed to the session for delivery;
     *         false if the session is closed, the target is ourselves, or the
     *         send failed
     */
    private boolean sendMessage(
            Destination dest, int toPort, Map<String, Object> map, boolean repliable) {
        if (_session.isClosed()) {
            if (_log.shouldWarn()) {
                _log.warn("Not sending message, session is closed");
            }
            return false; // Don't allow DHT to open a closed session
        }
        Hash destHash = dest.calculateHash();
        // drop rather than throw, see sendQuery(); also covers stale self
        // entries from a previous run persisted in the DHT file
        if (destHash.equals(_myNodeInfo.getHash())) {
            if (_log.shouldInfo())
                _log.info("Dropping message to ourselves " + SnarkLogFormatter.dest(destHash));
            return false;
        }
        byte[] payload = BEncoder.bencode(map);

        // Always send query port, peer will increment for unsigned replies
        int fromPort = _qPort;
        if (repliable) {
            // I2PDatagramMaker is not thread-safe, a new instance is required per send
            I2PDatagramMaker dgMaker = new I2PDatagramMaker(_session);
            payload = dgMaker.makeI2PDatagram(payload);
            if (payload == null) {
                if (_log.shouldWarn()) {
                    _log.warn("Building the datagram for " + SnarkLogFormatter.dest(destHash)
                              + " failed -> Message not sent");
                }
                return false;
            }
        }

        SendMessageOptions opts = new SendMessageOptions();
        opts.setDate(_context.clock().now() + 60 * 1000);
        opts.setTagsToSend(SEND_CRYPTO_TAGS);
        opts.setTagThreshold(LOW_CRYPTO_TAGS);
        opts.setGzip(false);
        if (!repliable) {
            opts.setSendLeaseSet(false);
        }
        try {
            boolean success =
                    DatagramSender.send(_session, opts, dest, payload, fromPort, toPort, repliable);
            if (success) {
                _txPkts.incrementAndGet();
                _txBytes.addAndGet(payload.length);
            } else {
                if (_log.shouldWarn()) {
                    _log.warn("Sending the KRPC message to "
                              + SnarkLogFormatter.dest(dest.calculateHash())
                              + " failed -> The session refused it");
                }
            }
            return success;
        } catch (I2PSessionException ise) {
            if (_log.shouldWarn()) {
                _log.warn("Sending the KRPC message to "
                          + SnarkLogFormatter.dest(dest.calculateHash()) + " failed"
                          + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(ise)));
            }
            return false;
        }
    }

    /**
     * <p>Hand one received datagram to the receive workers. This runs on the session's
     * listener thread, so it does nothing but queue the bytes: past the bounded queue a
     * datagram is dropped and counted rather than queued, which is the throttle the
     * receive path never had. The sender retransmits a repliable query, and a reply to
     * one of our own queries is worth less the further behind we are, so dropping is
     * cheaper than holding an unbounded backlog of remote-triggered allocations.
     * <p>Dropping is still the last resort: a queue that backs up or a pool with no
     * worker left gets another worker first, up to {@link #RX_THREADS_MAX}, because a
     * legitimate datagram is worth more than a thread.
     *
     * @param toPort the port we received it on, {@link #_qPort} or {@link #_rPort}
     * @param fromPort the sender's port, 1-65535 or 0 if unspecified
     * @param payload the datagram payload
     * @since 0.9.72+
     */
    private void enqueue(int toPort, int fromPort, byte[] payload) {
        RxMessage msg = new RxMessage(toPort, fromPort, payload);
        if (_rxQueue.offer(msg)) {
            // no worker left (they retire once the queue goes idle) or the queue is
            // filling up - start another before the first datagram is lost, a thread
            // start costs microseconds and the queue only grows under real load
            int workers = _rxWorkers.get();
            if (workers == 0 || (workers < RX_THREADS_MAX && _rxQueue.size() >= RX_GROW_AT)) {
                addRxWorker();
            }
            return;
        }
        // full: a worker is cheaper than the datagram, and one that starts now may
        // still take it - the listener thread is never allowed to wait
        if (addRxWorker() && _rxQueue.offer(msg)) {
            return;
        }
        long dropped = _rxDropped.incrementAndGet();
        // one line a minute at most, a flood can go on for hours
        long now = _context.clock().now();
        if (dropped == 1 || now - _lastRxDropWarn > 60 * 1000L) {
            _lastRxDropWarn = now;
            if (_log.shouldWarn())
                _log.warn("KRPC datagrams dropped -> The receive queue is full"
                          + " * Dropped: " + dropped + " * Workers: " + _rxWorkers.get());
        }
    }

    /**
     * <p>Dissect and handle one queued datagram. Runs on the receive thread, so the
     * per-destination work and the reply send stay off the listener thread.
     *
     * @param msg the datagram taken off the queue
     * @since 0.9.72+
     */
    private void process(RxMessage msg) {
        try {
            if (msg._toPort == _qPort) {
                // repliable
                I2PDatagramDissector dgDiss = new I2PDatagramDissector();
                dgDiss.loadI2PDatagram(msg._payload);
                // TODO per-dest throttle
                receiveMessage(dgDiss.getSender(), msg._fromPort, dgDiss.getPayload());
            } else {
                // raw
                receiveMessage(null, msg._fromPort, msg._payload);
            }
        } catch (DataFormatException | I2PInvalidDatagramException e) {
            if (_log.shouldWarn()) {
                _log.warn("Parsing a received KRPC datagram failed"
                          + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(e)));
            }
        }
    }

    /**
     * <p>Handle an incoming datagram.
     *
     * @param from dest or null if it didn't come in on signed port
     * @param fromPort the sender's port, 1-65535 or 0 if unspecified
     * @param payload the bencoded KRPC message to parse
     */
    private void receiveMessage(Destination from, int fromPort, byte[] payload) {
        BandwidthGraph.datagramReceived(payload.length);
        try {
            InputStream is = new ByteArrayInputStream(payload);
            BDecoder dec = new BDecoder(is, payload.length);
            BEValue bev = dec.bdecodeMap();
            Map<String, BEValue> map = bev.getMap();

            // Lazy here, just let missing Map entries throw NPEs, caught below

            byte[] msgIDBytes = map.get("t").getBytes();
            MsgID mID = new MsgID(msgIDBytes);
            String type = map.get("y").getString();
            if (type.equals("q")) {
                // queries must be repliable
                String method = map.get("q").getString();
                Map<String, BEValue> args = map.get("a").getMap();
                receiveQuery(mID, from, fromPort, method, args);
            } else if (type.equals("r") || type.equals("e")) {
                // get dest from id->dest map
                ReplyWaiter waiter = _sentQueries.remove(mID);
                if (waiter != null) {
                    // TODO verify waiter NID and port?
                    if (type.equals("r")) {
                        Map<String, BEValue> response = map.get("r").getMap();
                        receiveResponse(waiter, response);
                    } else {
                        List<BEValue> error = map.get("e").getList();
                        receiveError(waiter, error);
                    }
                } else {
                    if (_log.shouldInfo()) {
                        _log.info(Log.packRow("Received a datagram with no query waiting -> Dropping it",
                                              "Contents: " + contents(bev)));
                    }
                }
            } else {
                if (_log.shouldWarn()) {
                    _log.warn(Log.packRow("Received an unknown message type -> Dropping it",
                                          "Contents: " + contents(bev)));
                }
                throw new InvalidBEncodingException("Unknown type: " + type);
            }
            // success
        } catch (Throwable e) {
            // remote-triggerable: a malformed datagram. No trace at all - the frames
            // are the bdecoder, identical for every bad packet, and the exception's
            // own words say what was wrong with this one.
            if (_log.shouldWarn()) {
                _log.warn("Processing a received DHT message failed -> Dropping it"
                          + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(e)));
            }
        }
    }
    /**
     * <p>Renders a decoded datagram for a log row, cut to the columns one
     * continuation line carries. The rows that print it already say the datagram
     * was dropped, so the whole structure - up to the 1400 bytes a UDP packet
     * holds - spends fourteen lines of the log page to repeat a finding the first
     * line made.
     * <p>
     * Package-visible and static so the bound can be tested without a router.
     *
     * @param bev the decoded datagram, never null
     * @return its rendering, at most {@link #CONTENTS_LIMIT} characters, marked
     *         with {@code ...} when it was cut
     * @since 0.9.72+
     */
    static String contents(BEValue bev) {
        return Log.bounded(bev.toString(), CONTENTS_LIMIT);
    }

    /**
     * <p>Handle and respond to an incoming query. Adds sender to our DHT.
     *
     * @param msgID the message ID
     * @param dest the sender's destination, may be null for announce_peer method only
     * @param fromPort the sender's port
     * @param method the query method name
     * @param args the query arguments
     * @throws InvalidBEncodingException if the message is malformed
     */
    private void receiveQuery(
            MsgID msgID, Destination dest, int fromPort, String method, Map<String, BEValue> args)
            throws InvalidBEncodingException {
        if (dest == null && !method.equals("announce_peer")) {
            if (_log.shouldWarn()) {
                _log.warn("Received non-announce_peer query method on reply port: " + method);
            }
            return;
        }
        byte[] nid = args.get("id").getBytes();
        NodeInfo nInfo;
        if (dest != null) {
            NID nID = new NID(nid);
            Hash from = dest.calculateHash();
            // The sender's destination is authenticated by the session that carried the
            // datagram, so the destination hash is the trustworthy half of the pair and
            // the node id is what is in question. The constructor used to throw on the
            // mismatch, out of here and into receiveMessage()'s catch-all, where it read
            // as "Processing a received DHT message failed * Error: NID/Hash mismatch" -
            // no node, no method, no reason, and it spent the once-a-minute stack-trace
            // allowance that a real parse failure needs. Same answer, stated: the query
            // is dropped and the node is not added.
            if (!NodeInfo.nidMatches(nID, from, fromPort)) {
                if (_log.shouldWarn()) {
                    if (DataHelper.eq(nID.getData(), 0, from.getData(), 0, 4)) {
                        _log.warn("Refused a DHT query -> The node id names another port"
                                  + "\n* From: " + SnarkLogFormatter.dest(from)
                                  + " * Method: " + method
                                  + " * Named port: " + NodeInfo.nidPort(nID, from)
                                  + " * Received port: " + fromPort);
                    } else {
                        _log.warn("Refused a DHT query -> The node id names another destination"
                                  + "\n* From: " + SnarkLogFormatter.dest(from)
                                  + " * Method: " + method
                                  + " * Port: " + fromPort);
                    }
                }
                return;
            }
            nInfo = new NodeInfo(nID, dest, fromPort);
            nInfo = heardFrom(nInfo);
            nInfo.setDestination(dest);
        } else {
            nInfo = null;
        }

        if (method.equals("ping")) {
            receivePing(msgID, nInfo);
        } else if (method.equals("find_node")) {
            byte[] tid = args.get("target").getBytes();
            NID tID = new NID(tid);
            receiveFindNode(msgID, nInfo, tID);
        } else if (method.equals("get_peers")) {
            byte[] hash = args.get("info_hash").getBytes();
            InfoHash ih = new InfoHash(hash);
            boolean noSeeds = false;
            BEValue nos = args.get("noseed");
            if (nos != null) {
                noSeeds = nos.getInt() == 1;
            }
            boolean scrape = false;
            BEValue scr = args.get("scrape");
            if (scr != null) {
                scrape = scr.getInt() == 1;
            }
            receiveGetPeers(msgID, nInfo, ih, noSeeds, scrape);
        } else if (method.equals("announce_peer")) {
            byte[] hash = args.get("info_hash").getBytes();
            InfoHash ih = new InfoHash(hash);
            byte[] token = args.get("token").getBytes();
            boolean isSeed = false;
            BEValue iss = args.get("seed");
            if (iss != null) {
                isSeed = iss.getInt() == 1;
            }
            receiveAnnouncePeer(msgID, ih, token, isSeed);
        } else {
            if (_log.shouldWarn()) {
                _log.warn("Received unknown query method: " + method);
            }
        }
    }

    /**
     * <p>Remove any entries equal to ourselves from a list of candidate nodes.
     * Peers may echo our own node entry back to us (we include our NID in every
     * query), and we must never query, respond to, or announce to ourselves.
     * Near-misses (same hash with a different NID or port) are kept; they are
     * distinct nodes and only the exact self entry is dropped here.
     *
     * @param nodes candidate nodes, not modified
     * @param self our own node info
     * @return a list without any entry equal to self, possibly empty, never null
     * @since 0.9.71+
     */
    static List<NodeInfo> removeSelf(List<NodeInfo> nodes, NodeInfo self) {
        List<NodeInfo> rv = new ArrayList<>(nodes.size());
        for (NodeInfo n : nodes) {
            if (!n.equals(self)) {
                rv.add(n);
            }
        }
        return rv;
    }

    /**
     * <p>Called when anything at all arrives from a node: it puts the node in the routing
     * table, restarts its run of unanswered queries, and takes it off the blacklist, so a
     * node that starts answering again is back in play for the next lookup. The exception
     * is a node marked for sending us unusable data - answering is what that node does, so
     * an answer does not shorten that mark. Package private for the tests.
     *
     * @param nInfo the node we heard from
     * @return the routing table's entry for it, or {@code nInfo} itself if it is new - the
     *         one to use, so a caller does not keep a copy the table has replaced
     */
    NodeInfo heardFrom(NodeInfo nInfo) {
        // try to keep ourselves out of the DHT
        if (nInfo.equals(_myNodeInfo)) {
            return _myNodeInfo;
        }
        NID nID = nInfo.getNID();
        NodeInfo oldInfo = _knownNodes.get(nID);
        if (oldInfo == null) {
            if (_log.shouldInfo()) {
                _log.info("Adding node " + nInfo);
            }
            oldInfo = nInfo;
            NodeInfo nInfo2 = _knownNodes.putIfAbsent(nInfo);
            if (nInfo2 != null) {
                oldInfo = nInfo2;
            }
        } else {
            if (oldInfo.getDestination() == null && nInfo.getDestination() != null)
                attachDestination(oldInfo, nInfo.getDestination());
        }
        nID = oldInfo.getNID();
        nID.setLastSeen();
        BlacklistMark cleared = _blacklist.remove(nID);
        long now = _context.clock().now();
        if (cleared != null && cleared._majorOffences > 0 && cleared._expiresAt > now) {
            // A node that hands us garbage is marked for the data, not for being deaf,
            // and answering a query says nothing about the data it will send next time.
            // The mark stands until it expires; only its run of unanswered queries
            // starts over, so a later timeout still has to be earned.
            cleared._windowStart = now;
            cleared._fails = 0;
            _blacklist.put(nID, cleared);
        } else if (cleared != null && cleared._markedAt > 0) {
            if (_log.shouldInfo()) {
                _log.info("Unblacklisted node " + oldInfo + " -> It answered again");
            }
        }
        return oldInfo;
    }

    /**
     * <p>Called for bootstrap or for all nodes in a receiveNodes reply. Package private for
     * PersistDHT.
     *
     * @param nInfo the node heard about, whose NID timestamp is refreshed when newly added
     * @return non-null nodeInfo from DB if present, otherwise the nInfo parameter is returned
     */
    NodeInfo heardAbout(NodeInfo nInfo) {
        // try to keep ourselves out of the DHT
        if (nInfo.equals(_myNodeInfo)) {
            return _myNodeInfo;
        }
        NodeInfo rv = _knownNodes.putIfAbsent(nInfo);
        if (rv == null) {
            rv = nInfo;
            // If we didn't know about it before, set the timestamp
            // so it isn't immediately removed by the DHTNodes cleaner
            rv.getNID().setLastSeen();
        }
        return rv;
    }

    /**
     * <p>One unanswered query for this node. The node joins the blacklist - the set the
     * iterative walks step over - once {@link #BLACKLIST_FAILS} of its queries have gone
     * unanswered inside {@link #BLACKLIST_FAIL_WINDOW}, and it leaves again as soon as it
     * answers anything. The routing-table eviction is unchanged: {@link NID#timeout()}
     * still takes the node out of the table after its own run of consecutive failures.
     * Package private for the tests.
     *
     * <p>The bar is a run of failures, not the first one. Marking on a single timeout
     * measured badly: over 171 minutes 867 distinct nodes failed to answer something, 295
     * of them only once, and 135 marked nodes went on to answer again, while the blacklist
     * sat at its {@link #BLACKLIST_MAX_PEERS} cap on 149 of 160 cleaner passes. A list of
     * everyone we have asked tells a walk nothing; a list of nodes that have failed five
     * times in fifteen minutes names the ones that are actually deaf.
     *
     * @param nInfo the node whose reply timed out
     */
    void timeout(NodeInfo nInfo) {
        NID nid = nInfo.getNID();
        // a fake NID means we never heard from the node, so there is no
        // routing table entry to evict and no real node to blacklist;
        // the shared fake must never accumulate failure counts
        if (nid.equals(FAKE_NID)) {
            return;
        }
        // Count on the routing table's own copy where there is one, so a run of failures
        // is not restarted by a walk that parsed a fresh NodeInfo for the same node.
        NodeInfo known = _knownNodes.get(nid);
        NID counted = known != null ? known.getNID() : nid;
        long now = _context.clock().now();
        // The run is counted in the map, not on the NID: setLastSeen() zeroes the failure
        // count, and this used to call it here, so the run restarted the moment a node
        // reached the bar and it had to fail six more times before it was marked.
        _blacklist.compute(counted, (key, mark) -> {
            if (mark == null) {
                mark = new BlacklistMark(now);
            } else if (now - mark._windowStart > BLACKLIST_FAIL_WINDOW) {
                // a gap past the window starts the run over, but a node already marked
                // for an earlier run stays marked until that mark expires
                mark._windowStart = now;
                mark._fails = 0;
            }
            mark._fails++;
            if (mark._fails >= BLACKLIST_FAILS) {
                // being deaf is the lightest offence - the mark is the floor duration,
                // refreshed each time the node fails another run
                mark._markedAt = now;
                mark._expiresAt = now + mark._duration();
            }
            return mark;
        });
        if (counted.timeout()) {
            if (_knownNodes.remove(counted) != null) {
                if (_log.shouldInfo()) {
                    _log.info("Removed " + nInfo + " from the routing table -> Failed to answer"
                              + " * Timed-out queries: " + counted.getFailCount());
                }
            }
        }
    }

    /**
     * <p>True if this node is on the blacklist - it has failed to answer
     * {@link #BLACKLIST_FAILS} queries inside {@link #BLACKLIST_FAIL_WINDOW}, or it has
     * handed us data we could not use, and its mark has not expired yet. The iterative
     * lookups step over these nodes instead of spending one of their limited attempts, and
     * the seconds of clock each attempt waits for a reply, on a node that has already
     * proved deaf. A node whose failures have not reached the bar is counted and tried
     * again. Package-private for the tests.
     *
     * @param nInfo the node to check
     * @return true if this node has used up the slack its first failures buy it
     * @since 0.9.72+
     */
    boolean recentlyFailed(NodeInfo nInfo) {
        BlacklistMark mark = _blacklist.get(nInfo.getNID());
        return mark != null && mark._markedAt > 0 && mark._expiresAt > _context.clock().now();
    }

    /**
     * <p>When this node reached the blacklist bar, or -1 if it has not. The age is what the
     * cleaner expires, and it is held in the map rather than on the node id, so a failure
     * arriving as a different {@link NID} instance for the same node refreshes the entry
     * the cleaner reads instead of leaving the old one to expire. Package private for the
     * tests.
     *
     * @param nid the node id to look up
     * @return the time the node was last marked, in millis, or -1 if it is not marked
     * @since 0.9.72+
     */
    long blacklistedAt(NID nid) {
        BlacklistMark mark = _blacklist.get(nid);
        return mark != null && mark._markedAt > 0 ? mark._markedAt : -1;
    }

    /**
     * <p>How many unanswered queries this node has counted in its current run. Package private
     * for the tests.
     *
     * @param nid the node id to look up
     * @return the failures counted in the current window, 0 when there are none
     * @since 0.9.72+
     */
    int blacklistFails(NID nid) {
        BlacklistMark mark = _blacklist.get(nid);
        return mark != null ? mark._fails : 0;
    }

    /**
     * <p>Called when a node answers and what it answers with is unusable - a node list with
     * entries that do not parse. Unlike a timeout this is not a node having a bad minute:
     * it is a node that talks to us and talks nonsense, and that costs the parse, a
     * routing-table entry we cannot trust, and every later query that believes what it
     * said. So it is marked on the spot, with no run of offences needed, and each repeat
     * doubles the mark from {@link #BLACKLIST_MINOR_TIME} up to
     * {@link #BLACKLIST_MAJOR_TIME}. An answer does not wipe this mark the way it wipes a
     * deaf node's ({@link #heardFrom}) - replying is exactly what a node that sends
     * garbage does. Package private for the tests.
     *
     * @param nInfo the node that sent the unusable data
     * @since 0.9.72+
     */
    void badData(NodeInfo nInfo) {
        NID nid = nInfo.getNID();
        // the shared fake NID is not a node we can blacklist, and it must never
        // accumulate offence counts
        if (nid.equals(FAKE_NID)) {
            return;
        }
        // Same rule as timeout(): count on the routing table's copy so the offence
        // history follows the node, not the object the reply happened to carry.
        NodeInfo known = _knownNodes.get(nid);
        NID counted = known != null ? known.getNID() : nid;
        long now = _context.clock().now();
        _blacklist.compute(counted, (key, mark) -> {
            // a bad reply is not an unanswered query, so nothing is charged to the run
            if (mark == null) {
                mark = new BlacklistMark(now);
            }
            mark._majorOffences++;
            mark._markedAt = now;
            mark._expiresAt = now + mark._duration();
            return mark;
        });
    }

    /**
     * <p>When a node's current mark stops holding the walks over, or -1 if it is not marked.
     * Package private for the tests, which pin the escalation: fifteen minutes for a deaf
     * node, doubling to an hour for one that keeps sending us unusable data.
     *
     * @param nid the node id to look up
     * @return the mark's expiry time in millis, or -1 if the node is not marked
     * @since 0.9.72+
     */
    long blacklistedUntil(NID nid) {
        BlacklistMark mark = _blacklist.get(nid);
        return mark != null && mark._markedAt > 0 ? mark._expiresAt : -1;
    }

    /**
     * <p>One node's standing with us: its run of unanswered queries, how many heavy offences
     * it has racked up, and when its mark expires. Held in {@link #_blacklist} rather than
     * on the {@link NID} so that a fresh {@link NodeInfo} for the same node, as every
     * parsed reply hands the walk, counts into the same record instead of starting a new one.
     */
    static class BlacklistMark {

        /** <p>When this run began; a gap past {@link #BLACKLIST_FAIL_WINDOW} starts a new one. */
        long _windowStart;

        /** <p>Unanswered queries counted in this run, counting from one. */
        int _fails;

        /** <p>When this run last reached the bar, or 0 while it has not. */
        long _markedAt;

        /** <p>When the mark stops holding the walks over, in millis. */
        long _expiresAt;

        /** <p>Times this node has been marked for a heavy offence, counting from zero. */
        int _majorOffences;

        /**
         * <p>Opens a record at the time of a node's first recent failure, with nothing
         * counted yet - the caller counts it.
         *
         * @param now the time of that failure, in millis
         */
        BlacklistMark(long now) {
            _windowStart = now;
            _fails = 0;
            _markedAt = 0;
            _expiresAt = 0;
        }

        /**
         * <p>How long to hold the mark, escalating with the offence. A node that is deaf, or
         * that hands us unusable data for the first time, is held for
         * {@link #BLACKLIST_MINOR_TIME}; each further bad reply doubles that, up to
         * {@link #BLACKLIST_MAJOR_TIME}.
         *
         * @return the mark's duration, in millis
         */
        long _duration() {
            long dur = BLACKLIST_MINOR_TIME;
            for (int i = 1; i < _majorOffences; i++) {
                dur *= 2;
                if (dur >= BLACKLIST_MAJOR_TIME) {
                    return BLACKLIST_MAJOR_TIME;
                }
            }
            return dur;
        }
    }

    /**
     * <p>Handle and respond to the query.
     *
     * @param msgID the message ID of the query
     * @param nInfo the node the query came from
     * @throws InvalidBEncodingException not thrown by this method
     */
    private void receivePing(MsgID msgID, NodeInfo nInfo) throws InvalidBEncodingException {
        if (_log.shouldDebug()) {
            _log.debug("Received ping from " + nInfo);
        }
        sendPong(nInfo, msgID);
    }

    /**
     * <p>Handle and respond to the query.
     *
     * @param msgID the message ID of the query
     * @param nInfo the node the query came from
     * @param tID target ID they are looking for
     * @throws InvalidBEncodingException not thrown by this method
     */
    private void receiveFindNode(MsgID msgID, NodeInfo nInfo, NID tID)
            throws InvalidBEncodingException {
        if (_log.shouldInfo()) {
            _log.info("Received find_node from " + nInfo + " -> Target: "
                      + SnarkLogFormatter.node(tID));
        }
        NodeInfo peer = _knownNodes.get(tID);
        if (peer != null) {
            sendNodes(nInfo, msgID, peer.getData());
        } // success, one answer
        else {
            // get closest from DHT
            List<NodeInfo> nodes = _knownNodes.findClosest(tID, K);
            nodes.remove(nInfo); // him
            nodes.remove(_myNodeInfo); // me
            byte[] nodeArray = packNodes(nodes);
            sendNodes(nInfo, msgID, nodeArray);
        }
    }

    /**
     * <p>Pack the given nodes' data into a single byte array for a nodes response.
     *
     * @param nodes the nodes to pack
     * @return the packed node data
     */
    private static byte[] packNodes(List<NodeInfo> nodes) {
        byte[] nodeArray = new byte[nodes.size() * NodeInfo.LENGTH];
        for (int i = 0; i < nodes.size(); i++) {
            System.arraycopy(
                    nodes.get(i).getData(), 0, nodeArray, i * NodeInfo.LENGTH, NodeInfo.LENGTH);
        }
        return nodeArray;
    }

    /**
     * <p>Handle and respond to the query.
     *
     * @param msgID the message ID of the query
     * @param nInfo the node the query came from
     * @param ih the info hash of the torrent being looked up
     * @param noSeeds true if the requester does not want seeds in the result
     * @param scrape true if BEP 33 scrape was requested, may add BFsd and BFpe to the response
     * @throws InvalidBEncodingException not thrown by this method
     */
    private void receiveGetPeers(MsgID msgID, NodeInfo nInfo, InfoHash ih, boolean noSeeds, boolean scrape)
            throws InvalidBEncodingException {
        if (!serves(ih)) {
            if (_log.shouldDebug()) {
                _log.debug("Ignoring get_peers for an unserved torrent "
                           + SnarkLogFormatter.infoHash(ih.getData()));
            }
            // Answer as a routing node only: closest nodes, no token, so the
            // querying node learns nothing about whether we host this torrent.
            List<NodeInfo> nodes = _knownNodes.findClosest(ih, K);
            nodes.remove(nInfo);
            nodes.remove(_myNodeInfo);
            sendNodes(nInfo, msgID, null, packNodes(nodes));
            return;
        }
        if (_log.shouldInfo()) {
            _log.info("Received get_peers from " + nInfo + " -> "
                      + (noSeeds ? "No seeds to give" : "Seeds to give") + " * Infohash: "
                      + SnarkLogFormatter.infoHash(ih.getData()));
        }
        // generate and save random token
        Token token = new Token(_context);
        // Bound the map at put time: the periodic cleaner only runs minutes
        // later, so a get_peers flood could otherwise pile up unbounded
        // tokens in the gap (and a per-torrent TorrentKRPC has no cleaner
        // at all). A token we did not store must not go out either: the node
        // would try to announce back with it and be refused, which is worse
        // than never offering it.
        boolean stored = storeOutgoingToken(token, nInfo);
        if (stored && _log.shouldInfo()) {
            _log.info("Stored a token for " + nInfo + " -> Size: "
                      + token.getData().length + " bytes");
        }

        byte[] bFsd = null;
        byte[] bFpe = null;
        if (scrape) {
            BloomFilter[] filters = _tracker.getBloomFilters(ih);
            if (filters != null) {
                bFsd = filters[0].getData();
                bFpe = filters[1].getData();
            }
        }
        List<Hash> peers = _tracker.getPeers(ih, MAX_PEERS, noSeeds);
        // Check this before removing him, so we don't needlessly send nodes
        // if he's the only one on the torrent.
        boolean noPeers = peers.isEmpty();
        peers.remove(nInfo.getHash()); // him
        if (noPeers) {
            // similar to find node, but with token
            // get closest from DHT
            List<NodeInfo> nodes = _knownNodes.findClosest(ih, K);
            nodes.remove(nInfo); // him
            nodes.remove(_myNodeInfo); // me
            byte[] nodeArray = packNodes(nodes);
            sendNodes(nInfo, msgID, stored ? token : null, nodeArray, bFsd, bFpe);
        } else {
            List<byte[]> hashes;
            if (peers.isEmpty()) {
                hashes = Collections.emptyList();
            } else {
                hashes = new ArrayList<>(peers.size());
                for (Hash peer : peers) {
                    hashes.add(peer.getData());
                }
            }
            sendPeers(nInfo, msgID, stored ? token : null, hashes, bFsd, bFpe);
        }
    }

    /**
     * <p>Remember a token we are about to hand out, so the announce that comes back with it
     * can be traced to the node it was given to.
     *
     * @param token the token to remember
     * @param nInfo the node the token is being handed to
     * @return true if the token was stored, false if the map was still full after a prune
     * @since 0.9.72+
     */
    boolean storeOutgoingToken(Token token, NodeInfo nInfo) {
        if (!tokenRoom(_outgoingTokens.size(), MAX_OUTBOUND_TOKENS)) {
            pruneOutgoingTokens();
            if (!tokenRoom(_outgoingTokens.size(), MAX_OUTBOUND_TOKENS)) {
                if (_log.shouldInfo())
                    _log.info("Too many outbound tokens -> Not handing the token out");
                return false;
            }
        }
        _outgoingTokens.put(token, nInfo);
        return true;
    }

    /**
     * <p>Whether the outbound token map can take another token.
     *
     * @param size how many tokens the map holds now
     * @param cap the bound the map is held to
     * @return true if one more token fits
     * @since 0.9.72+
     */
    static boolean tokenRoom(int size, int cap) {
        return size < cap;
    }

    /**
     * <p>
     * Handle and respond to the query. We have no node info here, it came on response port, we have
     * to get it from the token. So we can't verify that it came from the same peer, as BEP 5
     * specifies.
     *
     * @param msgID the message ID of the query
     * @param ih the info hash of the torrent being announced
     * @param tok the token from a previous get_peers response, identifies the announcer
     * @param isSeed true if the announcer claims to be a seed
     * @throws InvalidBEncodingException not thrown by this method
     */
    private void receiveAnnouncePeer(MsgID msgID, InfoHash ih, byte[] tok, boolean isSeed)
            throws InvalidBEncodingException {
        if (!serves(ih)) {
            if (_log.shouldDebug()) {
                _log.debug("Ignoring announce_peer for an unserved torrent "
                           + SnarkLogFormatter.infoHash(ih.getData()));
            }
            return;
        }
        Token token = new Token(tok);
        NodeInfo nInfo = _outgoingTokens.get(token);
        if (nInfo == null) {
            if (_log.shouldWarn()) {
                _log.warn("Unknown token in announce_peer -> Dropping it * Size: "
                          + token.getData().length + " bytes");
            }
            return;
        }
        if (_log.shouldInfo()) {
            _log.info("Received announce from " + nInfo + " -> Announced as a "
                      + (isSeed ? "seed" : "leech") + " * Infohash: "
                      + SnarkLogFormatter.infoHash(ih.getData()));
        }

        _tracker.announce(ih, nInfo.getHash(), isSeed);
        sendPong(nInfo, msgID); // the reply for an announce is the same as the reply for a ping
    }

    /**
     * <p>Handle the response and alert whoever sent the query it is responding to. Adds sender
     * nodeinfo to our DHT.
     *
     * @param waiter the reply waiter for the original query
     * @param response the bencoded reply fields keyed by method-specific names
     * @throws InvalidBEncodingException if the response is malformed
     */
    private void receiveResponse(ReplyWaiter waiter, Map<String, BEValue> response)
            throws InvalidBEncodingException {
        NodeInfo nInfo = waiter.getSentTo();

        BEValue nodes = response.get("nodes");
        BEValue values = response.get("values");

        // token handling - save it for later announces
        if (nodes != null || values != null) {
            BEValue btok = response.get("token");
            InfoHash ih = (InfoHash) waiter.getSentObject();
            if (btok != null && ih != null) {
                byte[] tok = btok.getBytes();
                Token token = new Token(_context, tok);
                // bound at put time, see the outbound token guard
                boolean saved = false;
                if (_incomingTokens.size() < MAX_INBOUND_TOKENS) {
                    _incomingTokens.put(nInfo.getNID(), token);
                    saved = true;
                }
                if (_log.shouldDebug()) {
                    _log.debug("Received a token from " + nInfo + " -> "
                               + (saved ? "Saved for a later announce"
                                        : "Not saved, the token cache is full")
                               + " * Size: " + token.getData().length + " bytes");
                }
            } else {
                if (_log.shouldDebug()) {
                    _log.debug("No token to save for " + nInfo
                               + " -> Nothing stored for a later announce");
                }
            }
        }

        // now do the right thing
        if (nodes != null) {
            // find node or get peers response - concatenated NodeInfos
            byte[] ids = nodes.getBytes();
            List<NodeInfo> rlist = receiveNodes(nInfo, ids);
            waiter.gotReply(REPLY_NODES, rlist);
        } else if (values != null) {
            // get peers response - list of Hashes
            List<BEValue> peers = values.getList();
            List<Hash> rlist = receivePeers(nInfo, peers);
            waiter.gotReply(REPLY_PEERS, rlist);
        } else {
            // a ping response or an announce peer response
            byte[] nid = response.get("id").getBytes();
            receivePong(nInfo, nid);
            waiter.gotReply(REPLY_PONG, null);
        }

        // BEP 33 scrape - estimate the swarm size from the bloom filters
        // in the response to a get_peers query
        BEValue bFsd = response.get("BFsd");
        BEValue bFpe = response.get("BFpe");
        if (bFsd != null && bFpe != null) {
            byte[] sd = bFsd.getBytes();
            byte[] pe = bFpe.getBytes();
            if (sd.length == BloomFilter.SIZE && pe.length == BloomFilter.SIZE) {
                BloomFilter seeds = new BloomFilter(sd);
                BloomFilter peers = new BloomFilter(pe);
                if (_log.shouldInfo()) {
                    _log.info("Received scrape from " + nInfo + " -> Estimated seeds: "
                              + (int) seeds.estimateSize() + " * Estimated peers: "
                              + (int) peers.estimateSize());
                }
            } else if (_log.shouldWarn()) {
                _log.warn("Bad bloom filter sizes from " + nInfo
                          + " -> Seed filter: " + sd.length + " bytes"
                          + " * Peer filter: " + pe.length + " bytes");
            }
        }
    }

    /**
     * <p>Receive concatenated 54-byte NodeInfos and return as a list. Adds all received nodeinfos
     * to our DHT.
     *
     * @param nInfo the peer the node list arrived from, used for logging only
     * @param ids the concatenated node info bytes
     * @return list of node infos
     * @throws InvalidBEncodingException if the data is malformed
     */
    private List<NodeInfo> receiveNodes(NodeInfo nInfo, byte[] ids)
            throws InvalidBEncodingException {
        // Azureus sends 20
        if (ids.length % NodeInfo.LENGTH != 0) {
            throw new InvalidBEncodingException(
                    "Invalid node list length " + ids.length + ", not divisible by " + NodeInfo.LENGTH);
        }
        int max = Math.min(3 * K, ids.length / NodeInfo.LENGTH);
        List<NodeInfo> rv = new ArrayList<>(max);
        int bad = 0;
        for (int off = 0; off < ids.length && rv.size() < max; off += NodeInfo.LENGTH) {
            NodeInfo nInf;
            try {
                nInf = new NodeInfo(ids, off);
            } catch (IllegalArgumentException iae) {
                bad++;
                if (_log.shouldWarn()) {
                    _log.warn("Ignoring invalid node in list received from " + nInfo);
                }
                continue;
            }
            if (recentlyFailed(nInf)) {
                if (_log.shouldInfo()) {
                    _log.info("Ignoring blacklisted node " + nInf
                              + " named in a reply from " + nInfo);
                }
                continue;
            }
            nInf = heardAbout(nInf);
            rv.add(nInf);
        }
        // One offence for the reply, not one per bad entry - a node that hands us a list
        // with five unusable entries in it is not five times as guilty as one that hands
        // us a single one. What matters is that it keeps doing it, and each reply that
        // does escalates the mark. See badData().
        if (bad > 0) {
            badData(nInfo);
        }
        if (_log.shouldDebug()) {
            _log.debug("Received a node list from " + nInfo + " ->"
                       + SnarkLogFormatter.afterArrow(
                                SnarkLogFormatter.nodeList(nids(rv), "Nodes", rv.size())));
        }
        return removeSelf(rv, _myNodeInfo);
    }

    /**
     * <p>Receive 32-byte hashes as peer list.
     *
     * @param nInfo the peer the hash list arrived from, used for logging only
     * @param peers the list of peer hash values
     * @return list of peer hashes
     * @throws InvalidBEncodingException if the data is malformed
     */
    private List<Hash> receivePeers(NodeInfo nInfo, List<BEValue> peers)
            throws InvalidBEncodingException {
        if (_log.shouldInfo()) {
            _log.info("Received peers from " + nInfo);
        }
        int max = peersToRead(peers.size());
        List<Hash> rv = new ArrayList<>(max);
        for (BEValue bev : peers) {
            byte[] b = bev.getBytes();
            if (b.length != Hash.HASH_LENGTH) {
                if (_log.shouldInfo()) {
                    _log.info("Bad peers entry from " + nInfo);
                }
                continue;
            }
            Hash h = Hash.create(b);
            rv.add(h);
            if (rv.size() >= max) {
                break;
            }
        }
        if (_log.shouldInfo()) {
            _log.info("Received a peer list from " + nInfo + " ->"
                      + SnarkLogFormatter.afterArrow(
                               SnarkLogFormatter.destList(rv, "Peers", rv.size())));
        }
        return rv;
    }

    /**
     * <p>If node info was previously created with the dummy NID, replace it with the received NID.
     *
     * @param nInfo the node the pong arrived from
     * @param nid the node ID from the reply, replacing the dummy NID if one was in use
     */
    private void receivePong(NodeInfo nInfo, byte[] nid) {
        if (nInfo.getNID().equals(FAKE_NID)) {
            NodeInfo newInfo = new NodeInfo(new NID(nid), nInfo.getHash(), nInfo.getPort());
            Destination dest = nInfo.getDestination();
            if (dest != null) {
                attachDestination(newInfo, dest);
            }
            heardFrom(newInfo);
        }
        if (_log.shouldDebug()) {
            _log.debug("Received pong from " + nInfo);
        }
    }

    /**
     * <p>Handle an error response.
     *
     * @param waiter the reply waiter for the original query
     * @param error the error data (1st item is error code, 2nd is message string)
     * @throws InvalidBEncodingException if the error data is malformed
     */
    private void receiveError(ReplyWaiter waiter, List<BEValue> error)
            throws InvalidBEncodingException {
        int errorCode = error.get(0).getInt();
        String errorString = error.get(1).getString();
        if (_log.shouldWarn()) {
            _log.warn("Received error from " + waiter + " -> Code: " + errorCode
                      + " * Message: " + errorString);
        }
        waiter.gotReply(errorCode, errorString); // this calls heardFrom()
    }

    /** <p>Callback for replies. */
    protected class ReplyWaiter extends SimpleTimer2.TimedEvent {
        /** <p>The message id being tracked. */
        private final MsgID mid;
        /** <p>The node the request was sent to. */
        private final NodeInfo sentTo;
        /** <p>Runnable run when the reply arrives. */
        private final Runnable onReply;
        /** <p>Runnable run when the reply times out. */
        private final Runnable onTimeout;
        /** <p>Reply code received, zero until it arrives. */
        private volatile int replyCode;
        /** <p>Object sent with the request. */
        private Object sentObject;
        /** <p>Object returned by the reply. */
        private Object replyObject;

        /**
         * <p>
         * Either wait on this object with a timeout, or use non-null Runnables. Any sent data to be
         * remembered may be stored by {@link #setSentObject}. Reply object may be in getReplyObject().
         *
         * @param mID the message ID of the query being awaited
         * @param nInfo the node the query was sent to, and whose reply is credited
         * @param onReply must be fast, otherwise set to null and wait on this UNUSED
         * @param onTimeout must be fast, otherwise set to null and wait on this UNUSED
         */
        public ReplyWaiter(MsgID mID, NodeInfo nInfo, Runnable onReply, Runnable onTimeout) {
            super(SimpleTimer2.getInstance(), DEFAULT_QUERY_TIMEOUT);
            this.mid = mID;
            this.sentTo = nInfo;
            this.onReply = onReply;
            this.onTimeout = onTimeout;
        }

        /**
         * <p>The destination the packet was sent to.
         *
         * @return the sent to
         */
        public NodeInfo getSentTo() {
            return sentTo;
        }

        /**
         * <p>Only used for get_peers, to save the Info Hash.
         *
         * @param o the payload remembered alongside the query, read back by {@link #getSentObject()}
         */
        public void setSentObject(Object o) {
            sentObject = o;
        }

        /**
         * <p>The object stored with setSentObject().
         *
         * @return that stored with setSentObject()
         */
        public Object getSentObject() {
            return sentObject;
        }

        /**
         * <p>Should contain null if getReplyCode is REPLY_PONG. Should contain List&lt;Hash&gt; if
         * getReplyCode is REPLY_PEERS. Should contain List&lt;NodeInfo&gt; if getReplyCode is
         * REPLY_NODES. Should contain String if getReplyCode is &gt; 200.
         *
         * @return may be null depending on what happened. Cast to expected type.
         */
        public Object getReplyObject() {
            return replyObject;
        }

        /**
         * <p>If nonzero, we got a reply, and {@link #getReplyObject()} may contain something.
         *
         * @return code or 0 if no error
         */
        public int getReplyCode() {
            return replyCode;
        }

        /**
         * <p>
         * Will notify this and run onReply. Also removes from _sentQueries and calls {@link #heardFrom}.
         * @param code the reply status code, as returned by {@link #getReplyCode()}
         * @param o the parsed reply payload, stored in getReplyObject()
         */
        public void gotReply(int code, Object o) {
            cancel();
            _sentQueries.remove(mid);
            replyObject = o;
            replyCode = code;
            // if it is fake, heardFrom is called by receivePong()
            if (!sentTo.getNID().equals(FAKE_NID)) {
                heardFrom(sentTo);
            }
            if (onReply != null) {
                onReply.run();
            }
            synchronized (this) {
                this.notifyAll();
            }
        }

        /** <p>Timer callback on timeout. */
        public void timeReached() {
            _sentQueries.remove(mid);
            if (onTimeout != null) {
                onTimeout.run();
            }
            timeout(sentTo);
            // A DHT query timing out is normal network behaviour, so this stays at
            // DEBUG - and it is the only record of the event unless the node fails
            // often enough for timeout() above to evict or blacklist it.
            if (_log.shouldDebug()) {
                _log.debug("DHT query timed out ("
                           + DataHelper.formatDuration(DEFAULT_QUERY_TIMEOUT)
                           + ") -> No reply from " + sentTo);
            }
            synchronized (this) {
                this.notifyAll();
            }
        }

        /**
         * <p>
         * Will notify this but not run onReply or onTimeout, or remove from _sentQueries, or call
         * heardFrom().
         */
        public void networkFail() {
            cancel();
            replyCode = REPLY_NETWORK_FAIL;
            synchronized (this) {
                this.notifyAll();
            }
        }
    }

    /**
     * <p>Instruct the client that the given session has received a message.
     *
     * <p>Will be called only if you register via addMuxedSessionListener(). Will be called only for
     * the proto(s) and toPort(s) you register for.
     *
     * @param session session to notify
     * @param msgId message number available
     * @param size size of the message - why it's a long and not an int is a mystery
     * @param proto 1-254 or 0 for unspecified
     * @param fromPort 1-65535 or 0 for unspecified
     * @param toPort 1-65535 or 0 for unspecified
     */
    @Override
    public void messageAvailable(
            I2PSession session, int msgId, long size, int proto, int fromPort, int toPort) {
        try {
            byte[] payload = session.receiveMessage(msgId);
            if (payload == null) {
                return;
            }
            _rxPkts.incrementAndGet();
            _rxBytes.addAndGet(payload.length);
            if (toPort == _qPort || toPort == _rPort) {
                // Handed to the receive thread - the dissection, the bdecode and the
                // reply send must not run out here, see enqueue()
                enqueue(toPort, fromPort, payload);
            } else {
                if (_log.shouldWarn()) {
                    _log.warn("Received a message on an unexpected port -> Dropped it"
                              + " * Port: " + toPort + " * Expected: " + _qPort + " and " + _rPort);
                }
            }
        } catch (I2PSessionException e) {
            if (_log.shouldWarn()) {
                _log.warn("Reading a received KRPC message failed -> Dropping it" +
                          SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(e)));
            }
        }
    }

    /** <p>For non-muxed. */
    @Override
    public void messageAvailable(I2PSession session, int msgId, long size) { /* no-op */ }

    /**
     * <p>Handle a reportAbuse message from the session.
     *
     * @param session the I2P session that reported the abuse, used only for context
     * @param severity the abuse severity
     */
    @Override
    public void reportAbuse(I2PSession session, int severity) { /* no-op */ }

    /**
     * <p>Handle a session disconnect.
     *
     * @param session the I2P session that closed
     */
    @Override
    public void disconnected(I2PSession session) {
        if (_log.shouldWarn()) {
            _log.warn("KRPC disconnected");
        }
        stop();
    }

    /**
     * <p>Handle a session error.
     *
     * @param session the I2P session that reported the error
     * @param message the error message
     * @param error the throwable reported with the error
     */
    @Override
    public void errorOccurred(I2PSession session, String message, Throwable error) {
        if (_log.shouldWarn()) {
            _log.warn("KRPC session reported an error", error);
        }
    }

    /**
     * <p>Drop expired outbound tokens, then trim toward MAX_OUTBOUND_TOKENS if
     * still over. Shared by the periodic cleaner and the put-time guard in
     * handleGetPeers, so a flood between cleaner runs cannot grow the map
     * without bound.
     *
     * @since 0.9.72+
     */
    private void pruneOutgoingTokens() {
        long expire = _context.clock().now() - MAX_TOKEN_AGE;
        int cnt = 0;
        for (Iterator<Token> iter = _outgoingTokens.keySet().iterator(); iter.hasNext(); ) {
            Token tok = iter.next();
            // just delete at random if we have too many
            // TODO reduce the expire time and iterate again?
            if (tok.lastSeen() < expire || cnt >= MAX_OUTBOUND_TOKENS) {
                iter.remove();
            } else {
                cnt++;
            }
        }
    }

    /**
     * <p>One received datagram, waiting for the receive thread to work on it.
     *
     * @since 0.9.72+
     */
    private static class RxMessage {

        /** <p>The port we received it on, {@link KRPC#_qPort} or {@link KRPC#_rPort}. */
        final int _toPort;
        /** <p>The sender's port, 1-65535 or 0 if unspecified. */
        final int _fromPort;
        /** <p>The datagram payload, signed or raw, as read off the session. */
        final byte[] _payload;

        /**
         * <p>One message as it arrived, before it is decrypted and dispatched.
         *
         * @param toPort the port we received it on, {@link KRPC#_qPort} or {@link KRPC#_rPort}
         * @param fromPort the sender's port, 0 if it was not specified
         * @param payload the datagram payload, signed or raw, as read off the session
         */
        RxMessage(int toPort, int fromPort, byte[] payload) {
            _toPort = toPort;
            _fromPort = fromPort;
            _payload = payload;
        }
    }

    /**
     * <p>Takes datagrams off the receive queue and answers them. Several run at once
     * while a torrent is busy - see {@link #RX_THREADS_MAX} - and they retire
     * themselves once their queue has been idle for {@link #RX_WORKER_IDLE_POLLS}
     * polls, so an idle torrent holds no thread. The state they write is the state
     * the explorer and cleaner threads already wrote alongside the listener: the
     * routing table, the token maps, the blacklist and the peer sets are concurrent
     * maps, and the tracker's filter cache is synchronized. A worker exits when
     * {@link #stop()} clears the running flag and interrupts it.
     *
     * @since 0.9.72+ (a pool; one worker before)
     */
    private class Receiver extends I2PAppThread {

        /** <p>How long to wait for a datagram before checking whether to keep going. */
        private static final long RX_POLL_TIMEOUT = 1000;

        /** <p>Starts the thread. */
        Receiver() {
            super("DHTReceive-" + _rxThreadSeq.incrementAndGet());
            setDaemon(true);
            start();
        }

        /**
         * <p>Handles datagrams until the DHT stops or the worker retires. A datagram
         * that cannot be parsed is logged by {@link #process(RxMessage)}, and anything
         * else that throws is caught here so one bad packet cannot leave the DHT deaf
         * for the rest of the torrent's uptime.
         */
        @Override
        public void run() {
            int idlePolls = 0;
            while (_isRunning) {
                RxMessage msg;
                try {
                    msg = _rxQueue.poll(RX_POLL_TIMEOUT, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    // stop() interrupts us once the listeners are gone
                    break;
                }
                if (msg == null) {
                    if (retire(++idlePolls)) {
                        return;
                    }
                    continue;
                }
                idlePolls = 0;
                try {
                    process(msg);
                } catch (RuntimeException e) {
                    _log.error("Handling a received KRPC datagram failed", e);
                }
            }
        }

        /**
         * <p>Takes this worker out of the pool, leaving at least
         * {@link #RX_THREADS_MIN} behind, on the decision in
         * {@link #retireWorker(int, int, boolean)}; the count is taken again until the
         * decrement sticks so two workers polling empty at the same moment cannot
         * retire together and leave a datagram with nobody to read it.
         *
         * @param idlePolls polls this worker has found the queue empty on in a row
         * @return true if this worker left the pool and should exit
         */
        private boolean retire(int idlePolls) {
            while (true) {
                int workers = _rxWorkers.get();
                if (!retireWorker(workers, idlePolls, !_rxQueue.isEmpty())) {
                    return false;
                }
                if (_rxWorkers.compareAndSet(workers, workers - 1)) {
                    break;
                }
            }
            _receivers.remove(this);
            // a datagram may have arrived while we were deciding
            if (!_rxQueue.isEmpty()) {
                addRxWorker();
            }
            return true;
        }
    }

    /** <p>Periodic expiry pass over the nodes, the tokens and the blacklist. */
    private class Cleaner extends SimpleTimer2.TimedEvent {

        /** <p>Schedules the periodic cleanup pass. */
        public Cleaner() {
            super(SimpleTimer2.getInstance(), 7 * CLEAN_TIME);
        }

        public void timeReached() {
            // one unexpected exception must not kill the expiry chain for
            // the router's whole uptime - reschedule in finally
            try {
                if (!_isRunning) {
                    return;
                }
                long now = _context.clock().now();
                // snapshot the sizes the pass changes, so the one log line it
                // writes can say what it pruned, not only what is left
                int blacklistsBefore = _blacklist.size();
                int sentTokensBefore = _outgoingTokens.size();
                int receivedTokensBefore = _incomingTokens.size();
                pruneOutgoingTokens();
                long expire = now - MAX_INBOUND_TOKEN_AGE;
                for (Iterator<Token> iter = _incomingTokens.values().iterator(); iter.hasNext(); ) {
                    Token tok = iter.next();
                    if (tok.lastSeen() < expire) {
                        iter.remove();
                    }
                }
                long staleRun = now - BLACKLIST_FAIL_WINDOW;
                for (Iterator<Map.Entry<NID, BlacklistMark>> iter =
                        _blacklist.entrySet().iterator(); iter.hasNext(); ) {
                    BlacklistMark mark = iter.next().getValue();
                    // A marked node is dropped once its own mark expires - fifteen minutes
                    // for being deaf, up to an hour for a node that keeps sending us data
                    // we cannot use. A run that never reached the bar is dropped as soon as
                    // its window closes, so the map holds the nodes that are failing, not
                    // everyone who has ever missed one reply.
                    if (mark._markedAt > 0 ? mark._expiresAt < now
                                           : mark._windowStart < staleRun) {
                        iter.remove();
                    }
                }
                int sz = _blacklist.size();
                if (sz > BLACKLIST_MAX_PEERS) {
                    // just remove random peers
                    for (Iterator<NID> iter = _blacklist.keySet().iterator();
                            iter.hasNext() && sz > BLACKLIST_MAX_PEERS;
                            sz--) {
                        iter.next();
                        iter.remove();
                    }
                }
                if (now - _nodesLastSaved > NODES_SAVE_TIME) {
                    PersistDHT.saveDHT(_knownNodes, false, _dhtFile);
                    _nodesLastSaved = now;
                }
                // TODO sent queries?
                if (_log.shouldDebug()) {
                    // One pruned total, not one per map: the per-map deltas are zero on
                    // nearly every pass, and the sizes after the pass say what it did.
                    int pruned = blacklistsBefore - _blacklist.size()
                                 + sentTokensBefore - _outgoingTokens.size()
                                 + receivedTokensBefore - _incomingTokens.size();
                    _log.debug("Cleaner pass -> Pruned " + pruned
                               + (pruned == 1 ? " entry" : " entries")
                               + " * Sent tokens: " + _outgoingTokens.size()
                               + " * Received tokens: " + _incomingTokens.size()
                               + "\n* Blacklisted nodes: " + markedCount()
                               + " * Failing nodes: " + _blacklist.size()
                               + " * Known nodes: " + _knownNodes.size()
                               + " * Pending queries: " + _sentQueries.size());
                }
            } catch (Throwable t) {
                _log.error("KRPC cleaner cycle failed", t);
            } finally {
                // must not re-arm after stop() cancelled the chain - a
                // stopped KRPC would otherwise stay reachable forever
                if (_isRunning) {
                    schedule(CLEAN_TIME);
                }
            }
        }
    }

    /** <p>Fire off explorer thread. */
    private class Explorer extends SimpleTimer2.TimedEvent {

        /**
         * <p>Schedules the next DHT exploration.
         *
         * @param delay the initial delay
         */
        public Explorer(long delay) {
            super(SimpleTimer2.getInstance(), delay);
        }

        public void timeReached() {
            if (!_isRunning) {
                return;
            }
            if (_knownNodes.size() > 0) {
                (new I2PAppThread(new ExplorerThread(), "DHTExplore", true)).start();
            } else {
                schedule((long) 60 * 1000);
            }
        }
    }

    /** <p>Explorer thread. */
    private class ExplorerThread implements Runnable {

        /** <p>Runs one DHT exploration. */
        private ExplorerThread() {}
        public void run() {
            // a throwing explore() or bootstrap must not end the explore
            // chain for the router's whole uptime - reschedule in finally
            try {
                if (!_isRunning) {
                    return;
                }
                if (!_hasBootstrapped) {
                    if (_log.shouldInfo()) {
                        _log.info("Bootstrap starting -> Known nodes: " + _knownNodes.size());
                    }
                    explore(_myNID, 8, EXPLORE_NODE_WAIT, 1);
                    if (_log.shouldInfo()) {
                        _log.info("Bootstrap finished -> Known nodes: " + _knownNodes.size());
                    }
                    _hasBootstrapped = true;
                }
                if (!_isRunning) {
                    return;
                }
                if (_log.shouldInfo()) {
                    _log.info("Explore starting -> Known nodes: " + _knownNodes.size());
                }
                List<NID> keys = _knownNodes.getExploreKeys();
                for (NID nid : keys) {
                    explore(nid, 8, EXPLORE_NODE_WAIT, 1);
                    if (!_isRunning) {
                        return;
                    }
                }
                if (_log.shouldInfo()) {
                    _log.info("Explore of " + keys.size() + " buckets finished -> Known nodes: "
                              + _knownNodes.size());
                }
            } catch (Throwable t) {
                _log.error("DHT explore cycle failed", t);
            } finally {
                if (_isRunning) {
                    _explorer = new Explorer(EXPLORE_TIME);
                }
            }
        }
    }
}
