/* Peer - All public information concerning a peer.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.Log;
import org.klomp.snark.bencode.BEValue;
import org.klomp.snark.bencode.InvalidBEncodingException;

/**
 * <p>Represents a peer in the BitTorrent network, managing all public information and communication
 * with that peer.
 *
 * <p>This class handles:
 *
 * <ul>
 * <li>Peer identification and handshaking
 * <li>BitTorrent protocol communication
 * <li>Upload/download statistics tracking
 * <li>Connection state management
 * <li>Bandwidth monitoring and limiting
 * </ul>
 *
 * <p>Peers can be either incoming (they connected to us) or outgoing (we connected to them)
 * connections.
 */
public class Peer implements Comparable<Peer>, BandwidthListener {
    /** <p>Logger for this peer instance. */
    protected final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());
    /** <p>The remote peer's id. */
    private final PeerID peerID;

    /** <p>Our 20-byte peer id. */
    private final byte[] my_id;
    /** <p>SHA-1 of this torrent's info dictionary, sent in the handshake and checked against the remote copy. */
    protected final byte[] infohash;

    /**
     * <p>Will start out null in magnet mode. Volatile: reassigned when the
     * metadata arrives, read by the peer's connection threads.
     */
    protected volatile MetaInfo metainfo;

    /** <p>The handshake map received from the peer. */
    private Map<String, BEValue> handshakeMap;

    /** <p>Stream reading the data from the peer. */
    private DataInputStream din;
    /** <p>Stream writing the data to the peer. */
    private DataOutputStream dout;

    /** <p>Running counters. */
    private final AtomicLong downloaded = new AtomicLong();

    /** <p>Bytes uploaded to this peer. */
    private final AtomicLong uploaded = new AtomicLong();

    /**
     * <p>` Keeps state for in/out connections. Non-null when the handshake was successful, the
     * connection setup and runs. Do not access directly. All actions should be through Peer
     * methods.
     */
    volatile PeerState state;

    /** <p>Shared across all peers on this torrent. */
    MagnetState magnetState;

    /**
     * <p>The socket connected to the peer. Volatile: published by the connect
     * thread and closed by disconnect() on whichever thread dropped the peer,
     * which may be while the connect thread is still inside connect().
     */
    private volatile I2PSocket sock;

    /** <p>True to deregister the peer when it disconnects. */
    private boolean deregister = true;
    /** <p>Counter numbering the peer objects. */
    private static final AtomicLong __id = new AtomicLong();
    /** <p>This peer's id, for the logs. */
    private final long _id;
    /** <p>True once the peer has been disconnected. */
    private final AtomicBoolean _disconnected = new AtomicBoolean();
    /**
     * <p>Why this connection ended, in the words the log shows. The first cause recorded wins -
     * the cause ends the connection, and the cleanup cascade that follows must not overwrite it
     * with a generic label.
     */
    private volatile String _endReason;
    /**
     * <p>The choke and interest bits the last check pass reported about this peer, -1 before the
     * first pass. The checker prints its per-peer matrix only when these move: every connected
     * peer printed it on every pass, thousands of lines saying the same thing.
     */
    private volatile int _checkedState = -1;

    /** <p>How often to recompute upload slots and UI download speeds. */
    static final long CHECK_PERIOD = PeerCoordinator.CHECK_PERIOD; // 40 seconds
    /** <p>Number of samples in the upload/download rate windows. */
    static final int RATE_DEPTH =
            PeerCoordinator.RATE_DEPTH; // make following arrays RATE_DEPTH long
    /** <p>Upload totals at the rate stat boundaries. */
    private final long[] uploaded_old = {-1, -1, -1};
    /** <p>Download totals at the rate stat boundaries. */
    private final long[] downloaded_old = {-1, -1, -1};

    /** <p>Protocol name sent in the handshake. */
    private static final byte[] HANDSHAKE = DataHelper.getASCII("BitTorrent protocol");
    /** <p>Extension protocol option bit. */
    private static final long OPTION_EXTENSION = 0x0000000000100000L;
    /** <p>Fast extension option bit. */
    private static final long OPTION_FAST = 0x0000000000000004L;
    /** <p>Options negotiated with the peer. */
    private long options;
    /** <p>True if we accepted the connection. */
    private final boolean _isIncoming;
    /** <p>True if the peer only receives uploads. */
    private volatile boolean _uploadOnly;
    /** <p>Pieces the peer told us it does not have. */
    private final DontHaveMemo _dontHave = new DontHaveMemo();
    /** <p>Comments sent to the peer so far. */
    private int _totalCommentsSent;
    /** <p>Maximum pipelined requests for the peer. */
    private int _maxPipeline = PeerState.MIN_PIPELINE;
    /** <p>When the peer connected. */
    private long connected;
    /** <p>When PEX was last sent to the peer. */
    private long pexLastSent;

    /**
     * <p>
     * Outgoing connection. Creates a disconnected peer given a PeerID, your own id and the relevant
     * MetaInfo.
     *
     * @param peerID the remote peer's ID
     * @param myId our own peer ID, sent during the handshake
     * @param infohash the info hash of the torrent
     * @param metainfo null if in magnet mode
     */
    public Peer(PeerID peerID, byte[] myId, byte[] infohash, MetaInfo metainfo) {
        this.peerID = peerID;
        this.my_id = myId;
        this.infohash = infohash;
        this.metainfo = metainfo;
        _id = __id.incrementAndGet();
        _isIncoming = false;
    }

    /**
     * <p>
     * Incoming connection. Creates a unconnected peer from the input and output stream got from the
     * socket. Note that the complete handshake (which can take some time or block indefinitely) is
     * done in the calling Thread to get the remote peer id. To completely start the connection call
     * the connect() method.
     *
     * @param sock the connected socket the handshake runs over
     * @param in the stream the handshake is read from
     * @param out the stream the handshake is written to
     * @param myId our own peer ID, sent during the handshake
     * @param infohash the info hash of the torrent
     * @param metainfo null if in magnet mode
     * @throws IOException when an error occurred during the handshake.
     */
    public Peer(
            final I2PSocket sock,
            InputStream in,
            OutputStream out,
            byte[] myId,
            byte[] infohash,
            MetaInfo metainfo)
            throws IOException {
        this.my_id = myId;
        this.infohash = infohash;
        this.metainfo = metainfo;
        this.sock = sock;

        byte[] id = handshake(in, out);
        this.peerID = new PeerID(id, sock.getPeerDestination());
        _id = __id.incrementAndGet();
        if (_log.shouldDebug())
            _log.debug("Incoming peer connection from " + peerName()
                       + " -> Handshake complete" + torrentKey());
        _isIncoming = true;
    }

    /**
     * <p>Returns whether this is an incoming connection (initiated by the remote peer).
     *
     * @return true if incoming, false if outgoing
     * @since 0.9.30
     */
    public boolean isIncoming() {
        return _isIncoming;
    }

    /**
     * <p>The peer declared itself a partial seed (BEP 21 upload_only).
     *
     * <p>A partial seed has some files but does not want to download anything more.
     *
     * @param uploadOnly whether the peer is a partial seed
     * @since 0.9.71+
     */
    public void setUploadOnly(boolean uploadOnly) {
        _uploadOnly = uploadOnly;
    }

    /**
     * <p>Whether the peer declared itself a partial seed (BEP 21 upload_only).
     *
     * <p>A partial seed has some files but does not want to download anything more.
     *
     * @return true if the peer is a partial seed
     * @since 0.9.71+
     */
    public boolean isUploadOnly() {
        return _uploadOnly;
    }

    /**
     * <p>Remember that this peer said it no longer has the piece (BEP 54 dont_have), so it is not
     * re-requested from this peer until the remembered state expires, even if it re-announces HAVE.
     *
     * @param piece the piece index
     * @since 0.9.71+
     */
    public void addDontHave(int piece) {
        _dontHave.add(piece);
    }

    /**
     * <p>Whether this peer recently said it does not have the piece (BEP 54 dont_have).
     *
     * @param piece the piece index
     * @return true if within the retention window
     * @since 0.9.71+
     */
    public boolean dontHave(int piece) {
        return _dontHave.contains(piece);
    }

    /**
     * <p>This peer's ID, assigned when it was created.
     *
     * @return the peer ID this peer was created with
     */
    public PeerID getPeerID() {
        return peerID;
    }

    /**
     * <p>The peer for this class's log lines - the bracketed destination hash the
     * console log viewer links. {@link #toString()} is a four-character peer id,
     * a four-character public-key prefix and an internal counter, which matches
     * neither of the two bracketed shapes the viewer parses, so every line that
     * named a peer that way rendered as dead text and no line tied a peer to the
     * destination it was actually connected to.
     *
     * @return the peer's identity, never empty
     */
    private String peerName() {
        PeerID id = peerID;
        if (id != null) {
            return SnarkLogFormatter.peer(id);
        }
        // handshake() runs before the constructor assigns peerID on an incoming
        // connection, so name the destination the socket came from instead
        I2PSocket s = sock;
        return SnarkLogFormatter.dest(s != null ? s.getPeerDestination() : null);
    }

    /**
     * <p>The torrent key for this peer's log lines - the capped name once the
     * metadata arrives, the info hash prefix while a magnet fetch is still
     * running. A peer's lines are otherwise unattributable: one download runs
     * dozens of peers at once and the reader needs to know which torrent a
     * handshake, a drop or a failed connection belongs to.
     *
     * @return the {@code " * Torrent: x"} segment, never empty
     */
    private String torrentKey() {
        return " * Torrent: " + SnarkLogFormatter.torrent(metainfo, infohash);
    }

    /** <p>Returns the String representation of the peerID. */
    @Override
    public String toString() {
        if (peerID != null) {
            return peerID.toString() + ' ' + _id;
        } else {
            return "[unknown id] " + _id;
        }
    }

    /**
     * <p>Socket debug string, for debug printing.
     *
     * @return socket debug string (for debug printing)
     */
    public String getSocket() {
        if (state != null) {
            String r = state.getRequests();
            if (r != null)
                return sock.toString()
                        + "<br><b>Requests:</b> <span class=debugRequests>"
                        + r
                        + "</span>";
        }
        return sock.toString();
    }

    /**
     * <p>The I2PSocket of this connection, or null if never connected.
     *
     * @return the socket backing this connection, or null if never connected
     */
    I2PSocket getI2PSocket() {
        return sock;
    }

    /** <p>The hash code of a Peer is the hash code of the peerID. */
    @Override
    public int hashCode() {
        return peerID.hashCode() ^ (7777 * (int) _id);
    }

    /** <p>Two Peers are equal when they have the same PeerID. All other properties are ignored. */
    @Override
    public boolean equals(Object o) {
        if (o instanceof Peer) {
            Peer p = (Peer) o;
            return _id == p._id && peerID.equals(p.peerID);
        } else {
            return false;
        }
    }

    /**
     * <p>Compares this peer to another by {@link PeerID}, then by internal ID.
     *
     * @param p the peer to compare to
     * @return a negative, zero, or positive integer
     */
    public int compareTo(Peer p) {
        int rv = peerID.compareTo(p.peerID);
        if (rv == 0) {
            if (_id > p._id) return 1;
            else if (_id < p._id) return -1;
            else return 0;
        } else {
            return rv;
        }
    }

    /**
     * <p>Runs the connection to the other peer. This method does not return until the connection is
     * terminated.
     *
     * <p>When the connection is correctly started the connected() method of the given PeerListener
     * is called. If the connection ends or the connection could not be setup correctly the
     * disconnected() method is called.
     *
     * <p>If the given BitField is non-null it is send to the peer as first message.
     *
     * @param util the utility holding this client's connection settings
     * @param listener notified when the connection is established or ends
     * @param bwl the bandwidth limiter this peer's traffic is accounted against
     * @param bitfield the bitfield sent as the first message, or null to send none
     * @param mState the magnet state recording this peer's piece availability
     * @param uploadOnly if we are complete with skipped files, i.e. a partial seed
     */
    public void runConnection(
            I2PSnarkUtil util,
            PeerListener listener,
            BandwidthListener bwl,
            BitField bitfield,
            MagnetState mState,
            boolean uploadOnly) {
        if (state != null) throw new IllegalStateException("Peer already started");

        if (_log.shouldDebug())
            _log.debug("Connecting to " + peerName() + " -> Opening the socket" + torrentKey());
        Hash h = null;
        try {
            // Do we need to handshake?
            if (din == null) {
                // Outgoing connection
                Destination d = peerID.getAddress();
                // That lookup may block for seconds, and a disconnect() during it
                // finds no socket to close, so the connect has to notice the peer
                // was dropped before it opens one.
                if (_disconnected.get()) {
                    setEndReason("Cancelled while the peer's address was looked up");
                    return;
                }
                if (d == null)
                    throw new IOException("No destination for " + SnarkLogFormatter.peer(peerID));
                h = d.calculateHash();
                if (listener.isBanned(h))
                    throw new IOException("Peer banned " + SnarkLogFormatter.peer(peerID));
                I2PSocket newSock = util.connect(peerID, infohash);
                if (_disconnected.get()) {
                    // disconnect() ran while the connect was in flight and closed
                    // nothing, because there was no socket for it to see yet
                    setEndReason("Cancelled while the socket was opening");
                    closeSocket(newSock);
                    return;
                }
                sock = newSock;
                if (_disconnected.get()) {
                    // Or it ran between the check above and publishing the socket,
                    // which is the same gap seen from the other side
                    sock = null;
                    setEndReason("Cancelled while the socket was published");
                    closeSocket(newSock);
                    return;
                }
                if (_log.shouldDebug())
                    _log.debug("Connecting to " + peerName() + " -> Socket open");
                if ((sock == null) || (sock.isClosed())) {
                    throw new IOException("Unable to reach " + SnarkLogFormatter.peer(peerID));
                }
                // Buffered, as the accepted connection is in ConnectionAcceptor:
                // without it every header field is a separate call on the socket
                InputStream in = buffered(sock.getInputStream());
                OutputStream out = sock.getOutputStream();
                byte[] id = handshake(in, out);
                byte[] expectedId = peerID.getID();
                if (expectedId == null) {
                    peerID.setID(id);
                } else if (Arrays.equals(expectedId, id)) {
                    if (_log.shouldDebug())
                        _log.debug("Handshake with " + peerName()
                                   + " -> Peer ID matches the one we had");
                } else {
                    throw new IOException(
                            "Unexpected peerID '"
                                    + PeerID.idencode(id)
                                    + "' expected '"
                                    + PeerID.idencode(expectedId)
                                    + "'");
                }
            } else {
                // Incoming connection
                if (_log.shouldDebug())
                    _log.debug("Incoming connection from " + peerName()
                               + " -> Handshake done at accept" + torrentKey());
            }

            // bad idea?
            if (metainfo == null && (options & OPTION_EXTENSION) == 0) {
                if (_log.shouldInfo())
                    _log.info("Peer " + peerName() + " dropped"
                              + " -> No extensions and we need metainfo" + torrentKey());
                throw new IOException(
                        "Peer does not support extensions and we need metainfo, dropping");
            }

            PeerConnectionIn in = new PeerConnectionIn(this, din);
            PeerConnectionOut out = new PeerConnectionOut(this, dout);
            PeerState s = new PeerState(this, listener, bwl, metainfo, in, out);

            if ((options & OPTION_EXTENSION) != 0) {
                int metasize = metainfo != null ? metainfo.getInfoBytesLength() : -1;
                boolean pexAndMetadata = metainfo == null || !metainfo.isPrivate();
                boolean dht = util.getDHT() != null;
                boolean comment = util.utCommentsEnabled();
                if (_log.shouldDebug())
                    _log.debug("Sending our handshake reply to " + peerName()
                               + " -> It supports extensions"
                               + "\n* Metadata: "
                               + (metasize >= 0 ? metasize + " bytes" : "not offered")
                               + " * Peer exchange: " + pexAndMetadata
                               + " * DHT: " + dht + " * Comments: " + comment);
                ClientID.Profile cid = util.getClientID(infohash);
                out.sendExtension(
                        0,
                        ExtensionHandler.getHandshake(
                                metasize,
                                pexAndMetadata,
                                dht,
                                uploadOnly,
                                comment,
                                cid != null ? cid.getExtHandshakeName() : null));
            }

            // Send our bitmap
            if (bitfield != null) {
                s.out.sendBitfield(bitfield);
                // BEP 6: advertise the fast pieces servable while choking
                s.sendAllowedFast(bitfield);
            }

            // We are up and running!
            state = s;
            if (_disconnected.get()) {
                // disconnect() ran during the handshake, when there was no state
                // for it to clean up and no socket published for it to close
                state = null;
                setEndReason("Cancelled during the handshake");
                in.disconnect();
                I2PSocket dropped = sock;
                sock = null;
                closeSocket(dropped);
                return;
            }
            magnetState = mState;
            connected = util.getContext().clock().now();
            listener.connected(this);

            if (_log.shouldDebug())
                _log.debug(peerName() + " connected -> Starting the reader" + torrentKey());
            // Use this thread for running the incoming connection.
            // The outgoing connection creates its own Thread.
            out.startup();
            Thread.currentThread().setName("SnarkRd");
            s.in.run();
        } catch (PeerAcceptor.ProtocolException pe) {
            setEndReason("Handshake failed");
            if (_log.shouldWarn())
                _log.warn("Peer " + peerName() + " dropped -> Handshake failed" + torrentKey()
                          + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(pe)));
            if (h != null)
                listener.ban(h);
            try { sock.reset(); } catch (IOException ioe) { /* ignored */ }
        } catch (IOException eofe) {
            // Ignore, probably just the other side closing the connection.
            // Or refusing the connection, timing out, etc.
            // the exception's own words are the reason the peer is going away, and the
            // coordinator's line for taking it out of the lists has nothing else to say
            setEndReason(eofe.getMessage() != null ? eofe.getMessage()
                                                   : eofe.getClass().getSimpleName());
            if (_log.shouldDebug())
                _log.debug("Peer " + peerName() + " dropped -> Connection ended" + torrentKey()
                           + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(eofe)));
        } catch (OutOfMemoryError oome) {
            setEndReason("Out of memory");
            _log.error("Peer " + peerName() + " dropped -> Out of memory", oome);
            throw oome;
        } catch (Throwable t) {
            setEndReason(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
            _log.error("Peer " + peerName() + " dropped -> Connection failed" + torrentKey(), t);
        } finally {
            if (deregister) listener.disconnected(this);
            disconnect();
        }
    }

    /** <p>Bound on the socket read timeout while reading the handshake, to avoid hanging a thread on a stalled peer. */
    private static final long HANDSHAKE_READ_TIMEOUT = (long) 45 * 1000;

    /**
     * <p>Wrap a socket's input stream in a buffer, as the accepted connection's stream
     * already is. Each primitive a {@code DataInputStream} reads is a separate call on
     * the stream beneath it, so framing one PIECE message costs four calls against the
     * streaming socket and a REQUEST costs three, each one a lock acquisition and a
     * copy of a few bytes. A buffer turns the whole header into a single fill.
     *
     * @param in the stream to read from, raw or already buffered
     * @return a buffered stream, or in itself when it is already buffered, so an
     *         accepted connection is not wrapped twice
     * @since 0.9.72+
     */
    static InputStream buffered(InputStream in) {
        return in instanceof BufferedInputStream ? in : new BufferedInputStream(in);
    }

    /**
     * <p>Perform the handshake over the data streams and return the ID reported by the other side.
     *
     * @param in the socket input stream to read the peer's handshake from
     * @param out the socket output stream to write our handshake to
     * @return the 20-byte peer ID reported by the other side
     * @throws IOException if the peer's handshake is malformed or its metainfo
     *                     hash does not match ours
     */
    private byte[] handshake(InputStream in, OutputStream out) throws IOException {
        dout = new DataOutputStream(out);

        // Handshake write - header
        dout.write(HANDSHAKE.length);
        dout.write(HANDSHAKE);
        // Handshake write - options
        long myOptions = OPTION_EXTENSION;
        // we can't handle HAVE_ALL or HAVE_NONE if we don't know the number of pieces
        if (metainfo != null) myOptions |= OPTION_FAST;
        dout.writeLong(myOptions);
        // Handshake write - metainfo hash
        dout.write(infohash);
        // Handshake write - peer id
        dout.write(my_id);
        dout.flush();

        if (_log.shouldDebug())
            _log.debug("Wrote our handshake to " + peerName() + " -> Options: 0x"
                       + Long.toHexString(myOptions));

        // Handshake read - header
        long timeout = sock.getReadTimeout();
        sock.setReadTimeout(HANDSHAKE_READ_TIMEOUT);
        byte[] bs;
        try {
            din = new DataInputStream(in);
            byte b = din.readByte();
            if (b != HANDSHAKE.length) {
                throw new PeerAcceptor.ProtocolException(handshakeLengthMessage(b));
            }

            bs = new byte[HANDSHAKE.length];
            din.readFully(bs);
            if (!Arrays.equals(HANDSHAKE, bs)) {
                throw new PeerAcceptor.ProtocolException("Handshake failure, expected " + "'BitTorrent protocol'");
            }

            // Handshake read - options
            options = din.readLong();

            // Handshake read - metainfo hash
            bs = new byte[20];
            din.readFully(bs);
            if (!Arrays.equals(infohash, bs)) {
                throw new IOException("Unexpected MetaInfo hash");
            }

            // Handshake read - peer id
            bs = new byte[20];
            din.readFully(bs);
        } finally {
            sock.setReadTimeout(timeout);
        }
        if (_log.shouldDebug())
            _log.debug("Read the handshake from " + peerName() + " -> Options: 0x"
                       + Long.toHexString(options));

        if (DataHelper.eq(my_id, bs)) {
            throw new IOException("Connected to myself");
        }

        return bs;
    }

    /**
     * <p>The message for a handshake whose first byte is not the length of the protocol
     * identifier.
     * <p>Both numbers are labelled and the socket is left out. The old message ran
     * {@code expected 19, got 72 on Connection [bwtgh5n3]: zAjXDg/2wWQeg to [by7luzwh]} -
     * two bare numbers a reader has to guess the meaning of, then 45 characters of
     * connection and stream identifiers that repeat the peer the row already names. It put
     * the row at 103 characters, and the byte that says what the peer actually sent was the
     * only new fact in it.
     *
     * @param firstByte the first byte of the handshake as read, unsigned
     * @return the message, on one line, short enough to ride as an error segment
     * @since 0.9.72+
     */
    static String handshakeLengthMessage(int firstByte) {
        return "Handshake failure -> The protocol identifier length was the byte " +
               (firstByte & 0xff) + ", not " + HANDSHAKE.length;
    }


    /**
     * <p>Returns whether the peer supports the FAST protocol extension (BEP 6).
     *
     * @return true if FAST extension is supported
     * @since 0.9.21
     */
    public boolean supportsFast() {
        return (options & OPTION_FAST) != 0;
    }

    /**
     * <p>Returns the I2P destination of the connected peer.
     *
     * @return the peer's Destination, or null if not connected
     * @since 0.8.4
     */
    public Destination getDestination() {
        if (sock == null) {
            return null;
        }
        return sock.getPeerDestination();
    }

    /**
     * <p>Returns the shared magnet state across all peers on this torrent.
     * Callers must synchronize on the returned object.
     *
     * @return the magnet state (non-null)
     * @since 0.8.4
     */
    public MagnetState getMagnetState() {
        return magnetState;
    }

    /**
     * <p>Returns the extension handshake data from the peer.
     *
     * @return the handshake map, or null if not yet received
     * @since 0.8.4
     */
    public Map<String, BEValue> getHandshakeMap() {
        return handshakeMap;
    }

    /**
     * <p>Store the extension handshake data and update the request pipeline limit.
     *
     * @param map the handshake map (non-null)
     * @since 0.8.4
     */
    public void setHandshakeMap(Map<String, BEValue> map) {
        handshakeMap = map;
        BEValue bev = map.get("reqq");
        if (bev != null) {
            try {
                int reqq = bev.getInt();
                _maxPipeline =
                        Math.min(PeerState.MAX_PIPELINE, Math.max(PeerState.MIN_PIPELINE, reqq));
            } catch (InvalidBEncodingException ibee) { /* ignored */ }
        } else {
            // BEP 10 "The default in libtorrent is 250"
            _maxPipeline = PeerState.MAX_PIPELINE;
        }
    }

    /**
     * <p>Returns the maximum request pipeline depth negotiated with the peer.
     *
     * @return the max pipeline depth, bounded by MIN_PIPELINE and MAX_PIPELINE
     * @since 0.9.47
     */
    public int getMaxPipeline() {
        return _maxPipeline;
    }

    /**
     * <p>Sends a protocol extension message to the peer.
     *
     * @param type the extension message type
     * @param payload the extension message payload
     * @since 0.8.4
     */
    public void sendExtension(int type, byte[] payload) {
        PeerState s = state;
        if (s != null) {
            s.out.sendExtension(type, payload);
        }
    }

    /**
     * <p>Switches from magnet mode to normal mode with metainfo.
     *
     * @param meta the metainfo to set
     * @since 0.8.4
     */
    public void setMetaInfo(MetaInfo meta) {
        metainfo = meta;
        PeerState s = state;
        if (s != null) {
            s.setMetaInfo(meta);
        }
    }

    /**
     * <p>Returns whether the peer is in active communication.
     *
     * @return true if the peer has an active PeerState
     */
    public boolean isConnected() {
        return state != null;
    }

    /**
     * <p>Records why this connection is ending. The coordinator writes one line when it takes the
     * peer out of its lists, and that line has no other way to know what ended the connection -
     * the cause is only visible at the site that caught it. The first reason recorded wins.
     *
     * @param reason the words to show, e.g. {@code "Inactive too long"}
     * @since 0.9.72+
     */
    void setEndReason(String reason) {
        if (reason != null && _endReason == null) {
            _endReason = reason;
        }
    }

    /**
     * <p>Why this connection ended, for the log. Where nothing recorded a cause, this says what the
     * peer's own state shows: a peer that never finished its handshake was dropped while we were
     * dialing it, one that did was closed by the reader or by us.
     *
     * @return the words to show after the arrow, never null
     * @since 0.9.72+
     */
    String endReason() {
        String reason = _endReason;
        if (reason != null) {
            return reason;
        }
        return connected > 0 ? "The connection closed" : "The dial never connected";
    }

    /**
     * <p>The choke and interest bits the last check pass reported.
     *
     * @return the packed state from {@link PeerCheckerTask#checkState}, or -1 if this peer has
     *         not been checked yet
     * @since 0.9.72+
     */
    int checkedState() {
        return _checkedState;
    }

    /**
     * <p>Records the choke and interest bits a check pass reported, so the next pass can tell
     * whether it has anything new to say about this peer.
     *
     * @param state the packed state from {@link PeerCheckerTask#checkState}
     * @since 0.9.72+
     */
    void setCheckedState(int state) {
        _checkedState = state;
    }

    /**
     * <p>Disconnects this peer if it was connected.
     * {@link org.klomp.snark.PeerListener#disconnected} will be called when the
     * connection is completely terminated. If deregister is true, partial pieces
     * will be returned.
     *
     * @param deregister true if partial pieces should be returned
     */
    public void disconnect(boolean deregister) {
        // Both in and out connection will call this.
        this.deregister = deregister;
        disconnect();
    }

    /**
     * <p>Disconnects this peer, closing the socket and cleaning up state.
     * Partial pieces are returned if deregister is true.
     */
    void disconnect() {
        if (!_disconnected.compareAndSet(false, true)) {
            return;
        }
        PeerState s = state;
        if (s != null) {
            // try to save partial piece
            if (this.deregister) {
                PeerListener p = s.listener;
                if (p != null) {
                    List<Request> pcs = s.returnPartialPieces();
                    if (!pcs.isEmpty()) p.savePartialPieces(this, pcs);
                }
            }
            state = null;

            PeerConnectionIn in = s.in;
            if (in != null) {
                in.disconnect();
            }
            // This is blocking in streaming, so do this after closing the socket so it won't really
            // block
            PeerListener pl = s.listener;
            if (pl != null) {
                pl.disconnected(this);
            }
        }

        I2PSocket csock = sock;
        sock = null;
        closeSocket(csock);
        if (s != null) {
            // This is blocking in streaming, so do this after closing the socket so it won't really
            // block
            PeerConnectionOut out = s.out;
            if (out != null) {
                out.disconnect();
            }
        }
    }

    /**
     * <p>Close a socket this peer is giving up on. disconnect() uses it for the
     * socket it can see, and the connect thread uses it for one a concurrent
     * disconnect() could not see because it had not been published yet - left
     * open, it stays open until its own read timeout fires.
     *
     * @param csock the socket to close, null for nothing to close
     * @since 0.9.72+
     */
    private void closeSocket(I2PSocket csock) {
        if (csock == null || csock.isClosed()) {
            return;
        }
        try {
            csock.close();
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Closing the socket to " + peerName()
                          + " failed -> Ignored the error"
                          + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(ioe)));
        }
    }

    /**
     * <p>Notifies the peer that we have a new piece.
     *
     * @param piece the piece index
     */
    public void have(int piece) {
        PeerState s = state;
        if (s != null) {
            s.havePiece(piece);
        }
    }

    /**
     * <p>
     * Tell the other side that we are no longer interested in any of the outstanding requests (if
     * any) for this piece.
     *
     * @param piece the piece index
     * @since 0.8.1
     */
    void cancel(int piece) {
        PeerState s = state;
        if (s != null) {
            s.cancelPiece(piece);
        }
    }

    /**
     * <p>Update the request queue. Call after adding wanted pieces.
     *
     * @since 0.8.1
     */
    void request() {
        PeerState s = state;
        if (s != null) {
            s.addRequest();
        }
    }

    /**
     * <p>Whether or not the peer is interested in pieces we have.
     *
     * @return true if interested, false if not connected
     */
    public boolean isInterested() {
        PeerState s = state;
        return (s != null) && s.interested;
    }

    /**
     * <p>Whether or not the peer has pieces we want from it.
     *
     * @return true if interesting, false if not connected
     */
    public boolean isInteresting() {
        PeerState s = state;
        return (s != null) && s.interesting;
    }

    /**
     * <p>Whether we are choking the peer. Defaults to true. When choke is false and the
     * peer requests some pieces we upload them, otherwise requests of this peer are ignored.
     *
     * @param choke true to choke (stop uploading), false to unchoke (allow uploads)
     */
    public void setChoking(boolean choke) {
        PeerState s = state;
        if (s != null) {
            s.setChoking(choke);
        }
    }

    /**
     * <p>Whether or not we are choking the peer.
     *
     * @return true when choking or not connected
     */
    public boolean isChoking() {
        PeerState s = state;
        return (s == null) || s.choking;
    }

    /**
     * <p>Whether or not the peer choked us.
     *
     * @return true when choked or not connected
     */
    public boolean isChoked() {
        PeerState s = state;
        return (s == null) || s.choked;
    }

    /**
     * <p>Whether or not the peer is snubbing us (unchoked but not requesting).
     *
     * @return true if snubbing, false if not connected
     * @since 0.9.71+
     */
    public boolean isSnubbing() {
        PeerState s = state;
        return (s != null) && s.isSnubbing();
    }

    /**
     * <p>BandwidthListener interface - increments the download counter for this peer.
     *
     * @param size the number of bytes downloaded
     * @since 0.8.4
     */
    public void downloaded(int size) {
        downloaded.addAndGet(size);
        PeerState s = state;
        if (s != null) s.getBandwidthListener().downloaded(size);
    }

    /**
     * <p>Increments the upload counter for this peer.
     *
     * @param size the number of bytes uploaded
     * @since 0.8.4
     */
    public void uploaded(int size) {
        uploaded.addAndGet(size);
        PeerState s = state;
        if (s != null) {
            s.getBandwidthListener().uploaded(size);
        }
    }

    /**
     * <p>Returns the number of bytes that have been downloaded. Can be reset to zero with <code>
     * resetCounters()</code> which is called every CHECK_PERIOD by {@link PeerCheckerTask}.
     * @return the downloaded byte count since the last counter reset
     */
    public long getDownloaded() {
        return downloaded.get();
    }

    /**
     * <p>Returns the number of bytes that have been uploaded. Can be reset to zero with <code>
     * resetCounters()</code> which is called every CHECK_PERIOD by PeerCheckerTask.
     * @return the uploaded byte count since the last counter reset
     */
    public long getUploaded() {
        return uploaded.get();
    }

    /**
     * <p>Returns the average rate in Bps.
     *
     * @return average upload rate in bytes per second
     */
    public long getUploadRate() {
        return PeerCoordinator.getRate(uploaded_old);
    }

    /**
     * <p>Returns the average rate in Bps.
     *
     * @return average download rate in bytes per second
     */
    public long getDownloadRate() {
        return PeerCoordinator.getRate(downloaded_old);
    }

    /**
     * <p>Should we send this many bytes? Do NOT call {@link #uploaded} after this.
     *
     * @return true if the bandwidth listener allows the send, which is then counted
     * @since 0.9.62
     */
    public boolean shouldSend(int size) {
        PeerState s = state;
        if (s != null) {
            boolean rv = s.getBandwidthListener().shouldSend(size);
            if (rv) {
                uploaded.addAndGet(size);
            }
            return rv;
        }
        return false;
    }

    /**
     * <p>Should we request this many bytes?
     *
     * @param size the number of bytes about to be requested
     * @return true if the bandwidth listener allows this peer to request them
     * @since 0.9.62
     */
    public boolean shouldRequest(int size) {
        PeerState s = state;
        if (s != null) {
            return s.getBandwidthListener().shouldRequest(this, size);
        }
        return false;
    }

    /**
     * <p>Should we request this many bytes? Only true for this peer, which is how a callback
     * that was handed one peer is prevented from answering for another.
     *
     * @param peer the peer the callback was invoked for
     * @param size the requested size in bytes
     * @return true only if peer is this peer and the listener allows the request
     * @since 0.9.62
     */
    public boolean shouldRequest(Peer peer, int size) {
        if (peer != this) {
            return false;
        }
        PeerState s = state;
        if (s != null) {
            return s.getBandwidthListener().shouldRequest(this, size);
        }
        return false;
    }

    /**
     * <p>Current limit in Bps.
     *
     * @return the up b w limit
     * @since 0.9.62
     */
    public long getUpBWLimit() {
        PeerState s = state;
        if (s != null) {
            return s.getBandwidthListener().getUpBWLimit();
        }
        return Integer.MAX_VALUE;
    }

    /**
     * <p>Is snark as a whole over its limit?
     *
     * @since 0.9.62
     */
    public boolean overUpBWLimit() {
        PeerState s = state;
        if (s != null) {
            return s.getBandwidthListener().overUpBWLimit();
        }
        return false;
    }

    /**
     * <p>Current limit in Bps.
     *
     * @return the down b w limit
     * @since 0.9.62
     */
    public long getDownBWLimit() {
        PeerState s = state;
        if (s != null) {
            return s.getBandwidthListener().getDownBWLimit();
        }
        return Integer.MAX_VALUE;
    }

    /**
     * <p>Are we currently over the limit?
     *
     * @since 0.9.62
     */
    public boolean overDownBWLimit() {
        PeerState s = state;
        if (s != null) {
            return s.getBandwidthListener().overDownBWLimit();
        }
        return false;
    }

    /**
     * <p>Push the total uploaded/downloaded onto a RATE_DEPTH deep stack.
     * Resets the downloaded and uploaded counters to zero.
     */
    void setRateHistory() {
        long up = uploaded.getAndSet(0);
        PeerCoordinator.setRate(up, uploaded_old);
        long down = downloaded.getAndSet(0);
        PeerCoordinator.setRate(down, downloaded_old);
    }

    /**
     * <p>Returns the time in milliseconds since the last activity on either
     * the incoming or outgoing connection.
     *
     * @return inactive time in ms, or -1 if not connected
     */
    public long getInactiveTime() {
        PeerState s = state;
        if (s != null) {
            PeerConnectionIn in = s.in;
            PeerConnectionOut out = s.out;
            if (in != null && out != null) {
                long now = System.currentTimeMillis();
                return Math.max(now - out.lastSent, now - in.lastRcvd);
            } else {
                return -1;
            } // "state, no out";
        } else {
            return -1;
        } // "no state";
    }

    /**
     * <p>The max inactive time.
     *
     * @return inactivity limit in ms before the peer is disconnected
     */
    public long getMaxInactiveTime() {
        return isCompleted() && !isInteresting()
                ? PeerCoordinator.MAX_SEED_INACTIVE
                : PeerCoordinator.MAX_INACTIVE;
    }

    /** <p>Send keepalive. */
    public void keepAlive() {
        PeerState s = state;
        if (s != null) {
            s.keepAlive();
        }
    }

    /**
     * <p>Retransmit outstanding requests if necessary
     * Does nothing if {@link #supportsFast()}.
     */
    public void retransmitRequests() {
        if (supportsFast())
            return;
        PeerState s = state;
        if (s != null) {
            s.retransmitRequests();
        }
    }

    /**
     * <p>Return how much the peer has.
     *
     * @return number of completed pieces (not bytes)
     */
    public int completed() {
        PeerState s = state;
        if (s == null || s.bitfield == null) {
            return 0;
        }
        return s.bitfield.count();
    }

    /**
     * <p>Return if a peer is a seeder.
     *
     * @return true if the peer has all pieces
     */
    public boolean isCompleted() {
        PeerState s = state;
        if (s == null || s.bitfield == null) {
            return false;
        }
        return s.bitfield.complete();
    }

    /**
     * <p>Returns the total number of UT comments sent to this peer.
     *
     * @return the comment count
     * @since 0.9.31
     */
    int getTotalCommentsSent() {
        return _totalCommentsSent;
    }

    /**
     * <p>Store the total number of UT comments sent to this peer.
     *
     * @param count the count to set
     * @since 0.9.31
     */
    void setTotalCommentsSent(int count) {
        _totalCommentsSent = count;
    }

    /**
     * <p>Returns whether this is a web peer.
     *
     * @return false (base Peer is never a web peer)
     * @since 0.9.49
     */
    public boolean isWebPeer() {
        return false;
    }

    /**
     * <p>Returns the timestamp when the handshake completed.
     *
     * @return the connection timestamp in milliseconds
     * @since 0.9.63
     */
    public long getWhenConnected() {
        return connected;
    }

    /**
     * <p>Returns the timestamp when PEX peers were last sent to this peer.
     *
     * @return the last PEX timestamp in milliseconds
     * @since 0.9.63
     */
    public long getPexLastSent() {
        return pexLastSent;
    }

    /**
     * <p>Store the timestamp when PEX peers were last sent to this peer.
     *
     * @param now the current timestamp in milliseconds
     * @since 0.9.63
     */
    public void setPexLastSent(long now) {
        pexLastSent = now;
    }
}
