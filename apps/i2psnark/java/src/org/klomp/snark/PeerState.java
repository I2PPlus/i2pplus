/* PeerState - Keeps track of the Peer state through connection callbacks.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.crypto.SHA1;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;
import net.i2p.util.RandomSource;
import org.klomp.snark.bencode.BEValue;
import org.klomp.snark.bencode.InvalidBEncodingException;

/**
 * <p>Manages the state and protocol logic for a BitTorrent peer connection.<br>
 * This class tracks peer interest/choking status, piece availability, request queues, and handles
 * all BitTorrent protocol message processing.
 * Methods that inspect or change the state synchronize (on this).
 *
 * @since 0.1
 */
class PeerState implements DataLoader {
    /** <p>Logger for this class. */
    private final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(PeerState.class);
    /** <p>The peer this state describes. */
    private final Peer peer;

    /** <p>Fixme, used by {@code Peer.disconnect()} to get to the coordinator. */
    final PeerListener listener;

    /** <p>Told about bytes transferred with this peer. */
    private final BandwidthListener bwListener;

    /**
     * <p>Null before we have it. locking: this. Volatile: set in the
     * constructor, read by the peer's connection threads.
     */
    private volatile MetaInfo metainfo;

    /** <p>Null unless needed. Contains -1 for all. locking: this. */
    private List<Integer> havesBeforeMetaInfo;

    /** <p>Whether we are interested in the peer. */
    volatile boolean interesting;
    /** <p>Whether we are choking the peer. */
    volatile boolean choking = true;

    /** <p>Whether the peer is interested in us. */
    volatile boolean interested;
    /** <p>Whether the peer has choked us. */
    volatile boolean choked = true;

    /** <p>BEP 6: pieces we advertised to the peer, servable even while choking it. */
    private volatile Set<Integer> _allowedFast;

    /** <p>BEP 6: pieces the peer advertised to us, requestable while it chokes us. */
    final Set<Integer> _peerAllowedFast = new HashSet<>(8);

    /**
     * <p>BEP 6: pieces a conforming sender may advertise to us. The union of two
     * derivations: our own destination-hash-based set, for I2PSnark peers, and the
     * libtorrent-style set derived from a zeroed IPv4 address, for qBittorrent and
     * other libtorrent clients over I2P whose "remote address" is 0.0.0.0 for every
     * I2P connection. Null until computed, or when nothing can be derived.
     */
    Set<Integer> _expectedAllowedFast;

    /**
     * <p>The four zero bytes libtorrent uses in place of an IPv4 address when its
     * remote peer is an I2P destination; shared read-only.
     */
    private static final byte[] LT_I2P_ADDR_PREFIX = new byte[4];

    /** <p>The pieces the peer has. Locking: this. */
    BitField bitfield;

    /** <p>Inbound connection. */
    final PeerConnectionIn in;
    /** <p>Outbound connection. */
    final PeerConnectionOut out;

    /**
     * <p>Piece requests sent but not yet answered, in the order they were sent. An array list,
     * not a linked one: the block-arrival path walks this by index - it finds the first
     * request for the piece, then steps forward until the chunk offset matches - and a
     * {@code get(i)} on a linked list walks from the head each time, which made every
     * received block quadratic in the pipeline depth. Pre-sized to the usual pipeline cap so
     * a peer's first requests do not reallocate.
     */
    private final List<Request> outstandingRequests = new ArrayList<>(DEFAULT_MAX_PIPELINE);

    /**
     * <p>Bytes of piece data the peer cancelled after requesting, within the
     * current CHECK_PERIOD window; reset in step with Peer's rolling
     * uploaded counter so the discard ratio compares like windows.
     */
    private long _cancelledBytes;
    /** <p>Start of the current _cancelledBytes window, in millis. */
    private long _cancelledWindowStart;

    /** <p>Time of the last inbound request from the peer. */
    private long _lastRequestTime;

    /**
     * <p>Anti-snub: unchoked peers that send no request for this long are snubbing.
     * Measured from the last request, or from the last unchoke we sent.
     */
    private static final long SNUB_TIMEOUT = 60 * 1000;

    /** <p>The tail (NOT the head) of the request queue. */
    private Request lastRequest;

    /** <p>Most requests that may be outstanding at once. */
    private int currentMaxPipeline;

    /** <p>Default minimum request pipeline depth for outbound requests. */
    private static final int DEFAULT_MIN_PIPELINE = 5;

    /** <p>Default maximum request pipeline depth for outbound requests. */
    private static final int DEFAULT_MAX_PIPELINE = 32;

    /** <p>Default chunk size for outbound piece requests. */
    private static final int DEFAULT_PARTSIZE = 16 * 1024;

    /** <p>Default cap on a single piece request from a peer. */
    private static final int DEFAULT_MAX_PARTSIZE = 128 * 1024;

    /**
     * <p>Buffers the shared block cache holds. Three classes pool buffers of one chunk size -
     * the piece writer in Storage, the assembler in PartialPiece and the reader in Message -
     * and ByteCache keys its caches by entry size, so all three get the same cache object and
     * the capacity has to be one number: asking for 16 in one class and 64 in another means
     * whichever class initialises last decides how many buffers exist. Sixty-four is the count
     * the assembler already needed, and it is a ceiling rather than a reservation - ByteCache
     * caps a cache at an eighth of the heap (8 MB at most) and halves it when it sits idle.
     *
     * @since 0.9.72+
     */
    static final int BLOCK_CACHE_OBJECTS = 64;

    /** <p>Discard-ratio auto-ban: minimum cancelled+uploaded bytes before evaluation. */
    private static final long DISCARD_MIN_BYTES = 5L * 1024 * 1024;

    /** <p>Discard-ratio auto-ban: cancelled percentage above which the peer is banned. */
    private static final int DISCARD_BAN_PERCENT = 90;

    /** <p>Absolute cap on pipeline depth, outbound or inbound. */
    private static final int MAX_PIPELINE_CAP = 256;

    /**
     * <p>How much data to keep in flight with one peer, expressed as time rather than as a
     * count: this many seconds of that peer's own measured download rate. Three seconds
     * is the round trip the request loop already assumes when it budgets bytes.
     */
    static final int REQUEST_RTT_SECONDS = 3;

    /**
     * <p>Minimum request pipeline depth for outbound requests.
     *
     * @since 0.9.47
     */
    public static volatile int MIN_PIPELINE = DEFAULT_MIN_PIPELINE;

    /**
     * <p>Maximum request pipeline depth for outbound requests. Bumped from 16 to 32 so a single
     * peer can keep enough chunks in flight to saturate a fast connection at tunnel latency;
     * the per-connection AIMD still dials this down under bandwidth pressure.
     *
     * @since public since 0.9.47
     */
    public static volatile int MAX_PIPELINE = DEFAULT_MAX_PIPELINE;

    /**
     * <p>Chunk size for outbound piece requests.
     */
    public static volatile int PARTSIZE = DEFAULT_PARTSIZE;

    /**
     * <p>Maximum bytes of pipelined inbound requests to a single peer. Derived from MAX_PIPELINE
     * and PARTSIZE, so it follows the configurable values.
     *
     * @return the inbound pipeline byte ceiling
     */
    public static int maxPipelineBytes() {
        return (MAX_PIPELINE + 2) * PARTSIZE;
    }

    /**
     * <p>Cap on a single piece request from a peer.
     *
     * @since 0.9.71+
     */
    public static volatile int MAX_PARTSIZE = DEFAULT_MAX_PARTSIZE;
    /**
     * <p>Stands for every piece at once, in the piece-number sets used to record that a
     * peer has everything rather than listing all of them. Piece numbers are zero-based
     * and never negative, so -1 cannot be mistaken for one.
     */
    private static final Integer PIECE_ALL = Integer.valueOf(-1);

    /**
     * <p>The pooled block buffers for the chunk size in force. Resolved once per chunk
     * size rather than per block: {@link ByteCache#getInstance} takes a global lock,
     * and the block path reaches it twice per 16 KB block on every peer thread, so
     * looking it up each time serialises the uploads behind one static monitor.
     *
     * <p>Published before {@link #PARTSIZE} whenever that changes, so a caller that
     * reads the new chunk size always finds the pool matching it.
     */
    private static volatile ByteCache _blockCache =
            ByteCache.getInstance(BLOCK_CACHE_OBJECTS, DEFAULT_PARTSIZE);

    /**
     * <p>Apply configurable pipeline bounds, chunk size, and per-request cap, clamped to safe
     * limits. Call once at startup; standalone snark reads these from its own config file.
     *
     * @param min minimum pipeline depth, clamped to [1, max]
     * @param max maximum pipeline depth, clamped to [min, MAX_PIPELINE_CAP]
     * @param chunk request chunk size in bytes, clamped to [1KiB, maxPart]
     * @param maxPart cap on a single request in bytes, clamped to [chunk, 1MiB]
     * @since 0.9.71+
     */
    public static void setPipelineParams(int min, int max, int chunk, int maxPart) {
        MAX_PIPELINE = Math.max(1, Math.min(MAX_PIPELINE_CAP, max));
        MIN_PIPELINE = Math.max(1, Math.min(min, MAX_PIPELINE));
        int oldPartsize = PARTSIZE;
        int newPartsize = Math.max(1024, Math.min(chunk, 1024 * 1024));
        MAX_PARTSIZE = Math.max(newPartsize, Math.min(maxPart, 1024 * 1024));
        if (newPartsize != oldPartsize) {
            // Resolve the pool for the new chunk size before publishing that size, so
            // no caller can read the new size and still be handed the old pool: a
            // buffer of one size handed to a pool of another is dropped, and every
            // block in flight at the change would cost a WARN and an allocation.
            _blockCache = ByteCache.getInstance(BLOCK_CACHE_OBJECTS, newPartsize);
        }
        PARTSIZE = newPartsize;
    }

    /**
     * <p>The pooled buffers for one chunk of piece data, sized to the chunk size as it
     * is now rather than as it was when the calling class loaded. The console can
     * change the chunk size while a download runs, and ByteCache keys a cache by
     * its entry size, so a cache bound at class load to the size we no longer ask
     * for is never acquired from again: every block becomes a fresh array and every
     * buffer is dropped for the GC instead of being reused.
     * <p>
     * Callers that acquire and later release the same buffer take the size once and
     * pass it to both calls, so a change between the two cannot put a buffer into a
     * pool of a different size.
     *
     * @param size the buffer size the pool should hold, the chunk size at the call
     * @return the cache for buffers of that size, never null
     * @since 0.9.72+
     */
    static ByteCache blockCache(int size) {
        // The chunk size in force is what nearly every caller asks for, and its pool
        // is already resolved, so the common path is one volatile read. Any other
        // size - a buffer acquired before a chunk-size change, being released - goes
        // the long way round, and lands in the pool its length matches.
        ByteCache cache = _blockCache;
        return size == PARTSIZE && cache.getEntrySize() == size
               ? cache
               : ByteCache.getInstance(BLOCK_CACHE_OBJECTS, size);
    }

    /**
     * <p>Effective request pipeline depth for this peer. When the torrent's piece length is
     * smaller than a chunk size, each request carries fewer bytes, so we scale the count up to
     * keep roughly the same volume in flight. Starts from the negotiated peer reqq and is
     * capped at the absolute pipeline limit, keeping the byte volume intact for small pieces.
     *
     * @return the pipeline limit for the current torrent, at least MIN_PIPELINE
     */
    private int getPipelineLimit() {
        int max = peer.getMaxPipeline();
        if (metainfo != null && metainfo.getPieces() > 0) {
            int pieceLen = metainfo.getPieceLength(0);
            if (pieceLen > 0 && pieceLen < PARTSIZE) {
                long scaled = (long) max * PARTSIZE / pieceLen;
                max = (int) Math.min(MAX_PIPELINE_CAP, scaled);
            }
        }
        return Math.max(MIN_PIPELINE, max);
    }

    /**
     * <p>The blocks one peer may have in flight, sized from that peer's own measured
     * download rate as a time target: the blocks of {@code blockSize} bytes it can pull in
     * {@code rttSeconds}. Sizing the window from the aggregate download rate against the
     * aggregate limit, as this did, makes it a deadband shared by every torrent: the
     * window only ever tracked how busy the router was, so a peer delivering well on a
     * busy router was held to one or two blocks and could never fill its own pipe, while
     * a peer that had stalled kept the same window as a healthy one.
     *
     * @param peerRate the peer's measured download rate in bytes per second; it reads 0
     *                 until the first checker pass has sampled the peer
     * @param rttSeconds how much data to keep in flight with the peer, in seconds
     * @param min the floor, {@link #MIN_PIPELINE}
     * @param max the ceiling, from {@link #getPipelineLimit()}
     * @param blockSize the size of the blocks being asked for, from
     *                  {@link #requestSize(long, boolean, int, int, int)}
     * @return the number of blocks to keep in flight with this peer
     * @since 0.9.72+
     */
    static int requestWindow(long peerRate, int rttSeconds, int min, int max, int blockSize) {
        if (peerRate <= 0) {
            // no sample yet - start at the floor and let the ramp find the pipe
            return min;
        }
        long blocks = peerRate * rttSeconds / blockSize;
        if (blocks < min) {
            return min;
        }
        return blocks > max ? max : (int) blocks;
    }

    /**
     * <p>The largest block to ask a peer for, in bytes.
     *
     * <p>Snark asks every peer for {@link #PARTSIZE} and serves up to {@link #MAX_PARTSIZE}, so
     * the larger allowance is receive-only: a peer that could answer with 128 KiB in one message
     * gets eight requests and eight replies for the same bytes. Asking for the big block is only
     * worth it when the peer can move it inside the window kept in flight - below that the block
     * sits in the pipe longer than the window is long, and piece completion, and therefore the
     * cancel-and-reassign of the endgame, gets slower. BEP 6 allows the big request only of peers
     * carrying its FAST option bit, so a peer without it is never asked for more than the chunk
     * size.
     *
     * @param peerRate the peer's measured download rate in bytes per second; it reads 0 until
     *                 the first checker pass has sampled the peer
     * @param supportsFast whether the peer carries the BEP 6 FAST option bit
     * @param partSize the configured chunk size, the floor
     * @param maxPartSize the configured per-request cap, the ceiling
     * @param rttSeconds how much data the window keeps in flight, in seconds
     * @return the block size in bytes, a multiple of {@link PartialPiece#SUB_PARTSIZE}
     *         between partSize and maxPartSize
     * @since 0.9.72+
     */
    static int requestSize(
            long peerRate, boolean supportsFast, int partSize, int maxPartSize, int rttSeconds) {
        if (!supportsFast || peerRate <= 0) {
            return partSize;
        }
        // The window floor is MIN_PIPELINE blocks, so a block bigger than the window divided by
        // that would leave too few of them in flight to cover a round trip.
        long size = peerRate * rttSeconds / MIN_PIPELINE;
        if (size <= partSize) {
            return partSize;
        }
        if (size > maxPartSize) {
            size = maxPartSize;
        }
        // chunks are handed out in whole sub-blocks, so round down to one
        return (int) ((size / PartialPiece.SUB_PARTSIZE) * PartialPiece.SUB_PARTSIZE);
    }

    /**
     * <p>This peer's block size right now, from its own measured rate and whether it carries the
     * BEP 6 FAST option bit.
     *
     * @return the block size to ask this peer for, in bytes
     */
    private int requestSize() {
        return requestSize(peer.getDownloadRate(), peer.supportsFast(), PARTSIZE, MAX_PARTSIZE,
                           REQUEST_RTT_SECONDS);
    }

    /**
     * <p>The window for the next request: one block more while below the target, the target
     * itself once at or above it. Growing one block per call instead of jumping to the
     * target is the slow start - a peer finds its own pipe rather than being handed a
     * full window it may not be able to drain. Falling is immediate: a peer that has
     * slowed must stop being fed at once.
     *
     * @param current the window in use now
     * @param target the window from {@link #requestWindow(long, int, int, int, int)}
     * @return the window to use for the next request
     * @since 0.9.72+
     */
    static int nextWindow(int current, int target) {
        return current < target ? current + 1 : target;
    }

    /**
     * <p>Create the peer state for the torrent.
     *
     * @param peer the peer this state tracks, whose availability and stats drive the decisions
     * @param listener the coordinator callback told about choke, interest, haves and requests
     * @param bwl the bandwidth listener notified of the bytes uploaded to the peer
     * @param metainfo null if in magnet mode
     * @param in the connection the peer's messages arrive on
     * @param out the connection requests and control messages are sent on
     */
    PeerState(
            Peer peer,
            PeerListener listener,
            BandwidthListener bwl,
            MetaInfo metainfo,
            PeerConnectionIn in,
            PeerConnectionOut out) {
        this.peer = peer;
        this.listener = listener;
        bwListener = bwl;
        this.metainfo = metainfo;

        this.in = in;
        this.out = out;
        _lastRequestTime = System.currentTimeMillis();
    }

    /**
     * <p>Returns the bandwidth listener for this peer state.
     *
     * @return the bandwidth listener
     * @since 0.9.62
     */
    BandwidthListener getBandwidthListener() {
        return bwListener;
    }

    /**
     * <p>Handle a keepalive message from the peer. Nothing to report: the receipt
     * is already on the wire line PeerConnectionIn writes for it.
     */
    void keepAliveMessage() {
    }

    /**
     * <p>Handle a choke or unchoke message from the peer.
     *
     * @param choke true if the peer is now choking us, false if it has unchoked
     */
    void chokeMessage(boolean choke) {
        boolean resend = choked && !choke;
        choked = choke;

        listener.gotChoke(peer, choke);

        if (interesting && !choked) request(resend);

        if (choked) {
            out.cancelRequestMessages();
            List<Request> pcs = returnPartialPieces();
            if (!pcs.isEmpty()) {
                if (_log.shouldDebug())
                    _log.debug("Choked by " + SnarkLogFormatter.peer(peer)
                               + " -> Returned the partial pieces to the coordinator"
                               + " * Pieces: " + pcs.size());
                listener.savePartialPieces(this.peer, pcs);
            }
        }
    }

    /**
     * <p>Handle an interested or uninterested message from the peer.
     *
     * @param interest true if the peer is now interested in us, false if not
     */
    void interestedMessage(boolean interest) {
        interested = interest;
        listener.gotInterest(peer, interest);
    }

    /**
     * <p>Handle a have message from the peer.
     *
     * @param piece the zero-based index of the piece being acted on
     */
    void haveMessage(int piece) {
        // Sanity check
        if (piece < 0) {
            if (_log.shouldWarn())
                _log.warn("Have from " + SnarkLogFormatter.peer(peer)
                          + " out of range -> Ignored it * Piece: " + piece);
            return;
        }

        synchronized (this) {
            if (metainfo == null) {
                if (_log.shouldWarn())
                    _log.warn("Have from " + SnarkLogFormatter.peer(peer)
                              + " before the metadata -> Recorded it * Piece: " + piece);
                if (bitfield != null) {
                    if (piece < bitfield.size()) bitfield.set(piece);
                } else {
                    // note reception for later
                    if (havesBeforeMetaInfo == null) {
                        havesBeforeMetaInfo = new ArrayList<>(8);
                    } else if (havesBeforeMetaInfo.size() > 1000) {
                        // don't blow up
                        if (_log.shouldWarn())
                            _log.warn("Too many haves from " + SnarkLogFormatter.peer(peer)
                                      + " before the metadata -> Stopped noting them");
                        return;
                    }
                    havesBeforeMetaInfo.add(Integer.valueOf(piece));
                }
                return;
            }

            // Sanity check
            if (piece >= metainfo.getPieces()) {
                // XXX disconnect?
                if (_log.shouldWarn())
                    _log.warn("Have from " + SnarkLogFormatter.peer(peer)
                              + " for a piece past the end -> Ignored it * Piece: " + piece
                              + " * Pieces: " + metainfo.getPieces());
                return;
            }

            // Can happen if the other side never send a bitfield message.
            if (bitfield == null) bitfield = new BitField(metainfo.getPieces());
            bitfield.set(piece);
        }

        if (listener.gotHave(peer, piece)) setInteresting(true);
    }

    /**
     * <p>Handle a bitfield message from the peer.
     *
     * @param bitmap the peer's have bits as received, highest bit first
     */
    void bitfieldMessage(byte[] bitmap) {
        bitfieldMessage(bitmap, false);
    }

    /**
     * <p>Mark the peer's bitfield.
     *
     * @param bitmap null to use the isAll param
     * @param isAll only if bitmap == null: true for have_all, false for have_none
     * @since 0.9.21
     */
    private void bitfieldMessage(byte[] bitmap, boolean isAll) {
        synchronized (this) {
            if (bitfield != null) {
                // XXX - Be liberal in what you accept?
                if (_log.shouldWarn()) {
                    _log.warn(SnarkLogFormatter.peer(peer) + " sent a BITFIELD again"
                              + " -> Ignored it");
                }
                return;
            }

            // XXX - Check for weird bitfield and disconnect?
            // Will have to regenerate the bitfield after we know exactly
            // how many pieces there are, as we don't know how many spare bits there are.
            // This happens in setMetaInfo() below.
            if (metainfo == null) {
                if (bitmap != null) {
                    bitfield = new BitField(bitmap, bitmap.length * 8);
                } else {
                    if (isAll) {
                        if (_log.shouldWarn())
                            _log.warn("Have all from " + SnarkLogFormatter.peer(peer)
                                      + " before the metadata -> Recorded it for later");
                        // note reception for later
                        if (havesBeforeMetaInfo == null)
                            havesBeforeMetaInfo = new ArrayList<>(1);
                        else havesBeforeMetaInfo.clear();
                        havesBeforeMetaInfo.add(PIECE_ALL);
                    } // else HAVE_NONE, ignore
                }
                return;
            } else {
                if (bitmap != null) {
                    bitfield = new BitField(bitmap, metainfo.getPieces());
                } else if (isAll) {
                    bitfield = new CompleteBitField(metainfo.getPieces());
                } else {
                    bitfield = new BitField(metainfo.getPieces());
                }
            }
        } // synch

        boolean interest = listener.gotBitField(peer, bitfield);
        if ((bitfield.complete() || peer.isUploadOnly()) && !interest) {
            // They are seeding (or a partial seed) and we are seeding,
            // why did they contact us? (robert)
            // Dump them quick before we send our whole bitmap
            // A partial seed never requests anything, so it is equally useless to us

            // If we both support comments, allow it
            if (listener.getUtil().utCommentsEnabled()) {
                Map<String, BEValue> handshake = peer.getHandshakeMap();
                if (handshake != null) {
                    BEValue bev = handshake.get("m");
                    if (bev != null) {
                        try {
                            if (bev.getMap().get(ExtensionHandler.TYPE_COMMENT) != null) {
                                if (_log.shouldInfo()) {
                                    _log.info("Seed to seed connection with "
                                              + SnarkLogFormatter.peer(peer)
                                              + " -> Kept it for comments");
                                }
                                setInteresting(interest);
                                return;
                            }
                        } catch (InvalidBEncodingException ibee) { /* ignored */ }
                    }
                }
            }
            // one line for the event: the coordinator's line for taking the peer out
            // of the lists carries the reason, so this site only records it
            peer.setEndReason("Both seeding");
            peer.disconnect(true);
        } else {
            setInteresting(interest);
        }
    }

    /**
     * <p>Handle a request message from the peer.
     *
     * @param piece the zero-based index of the piece being acted on
     * @param begin the byte offset into the piece where the requested block starts
     * @param length the size of the requested block in bytes
     */
    void requestMessage(int piece, int begin, int length) {
        if (metainfo == null) return;
        synchronized (this) {
            _lastRequestTime = System.currentTimeMillis();
        }
        if (choking && !isAllowedFast(piece)) {
            if (peer.supportsFast()) {
                if (_log.shouldDebug())
                    _log.debug("Choking " + SnarkLogFormatter.peer(peer)
                               + " -> Rejected the request * "
                               + Request.logSegments(piece, begin, length));
                out.sendReject(piece, begin, length);
            } else {
                if (_log.shouldDebug())
                    _log.debug("Choking " + SnarkLogFormatter.peer(peer)
                               + " -> Dropped the request * "
                               + Request.logSegments(piece, begin, length));
            }
            return;
        }

        // The block has to fit inside the piece. begin is already known to be
        // below the piece length, so the subtraction cannot go negative. Without
        // this the read starts inside the piece and runs past it: on a middle
        // piece we hand over bytes of the neighbouring pieces, and on the final
        // piece, short in almost every torrent, it walks off the end of the
        // torrent and the storage layer throws.
        if (piece < 0
                || piece >= metainfo.getPieces()
                || begin < 0
                || begin >= metainfo.getPieceLength(piece)
                || length <= 0
                || length > MAX_PARTSIZE
                || length > metainfo.getPieceLength(piece) - begin) {
            // XXX - Protocol error -> disconnect?
            if (_log.shouldDebug())
                _log.debug("Rejected a bad request from " + SnarkLogFormatter.peer(peer) + " -> "
                           + Request.logSegments(piece, begin, length));
            if (peer.supportsFast()) out.sendReject(piece, begin, length);
            return;
        }

        // Anti-desync guard: the peer's own bitfield says it already has this
        // piece, yet it is requesting it from us. Drop and reject (fast) -
        // serving it wastes our upload and encourages the peer's bad state.
        boolean hasit;
        synchronized (this) {
            hasit = bitfield != null && bitfield.get(piece);
        }
        if (hasit) {
            if (_log.shouldDebug())
                _log.debug("Rejected a request from " + SnarkLogFormatter.peer(peer)
                           + " -> It already has the piece * "
                           + Request.logSegments(piece, begin, length));
            if (peer.supportsFast()) out.sendReject(piece, begin, length);
            return;
        }

        // Limit total pipelined requests to MAX_PIPELINE bytes
        // to conserve memory and prevent DOS
        // Todo: limit number of requests also? (robert 64 x 4KB)
        if (out.queuedBytes() + length > maxPipelineBytes()) {
            if (peer.supportsFast()) {
                if (_log.shouldInfo())
                    _log.info("Rejecting a request from " + SnarkLogFormatter.peer(peer)
                              + " -> Over our pipeline limit");
                out.sendReject(piece, begin, length);
            } else {
                if (_log.shouldInfo())
                    _log.info("Dropping a request from " + SnarkLogFormatter.peer(peer)
                              + " -> Over our pipeline limit");
            }
            return;
        }

        if (_log.shouldDebug())
            _log.debug("Queueing block for " + SnarkLogFormatter.peer(peer)
                       + Request.logForm(piece, begin, length));

        // don't load the data into mem now, let PeerConnectionOut do it
        out.sendPiece(piece, begin, length, this);
    }

    /**
     * <p>This is the callback that PeerConnectionOut calls.
     *
     * @return bytes or null for errors such as not having the piece yet
     * @throws RuntimeException on IOE getting the data
     * @since 0.8.2
     */
    @Override
    public ByteArray loadData(int piece, int begin, int length) {
        ByteArray pieceBytes = listener.gotRequest(peer, piece, begin, length);
        if (pieceBytes == null) {
            // XXX - Protocol error-> diconnect?
            if (_log.shouldDebug())
                _log.debug("Request from " + SnarkLogFormatter.peer(peer)
                           + " for a piece we do not have -> Rejected it * Piece: " + piece);
            if (peer.supportsFast()) out.sendReject(piece, begin, length);
            return null;
        }

        // More sanity checks
        if (length != pieceBytes.getData().length) {
            // XXX - Protocol error-> disconnect?
            if (_log.shouldDebug())
                _log.debug("Rejecting a request from " + SnarkLogFormatter.peer(peer)
                           + " -> Length mismatch * "
                           + Request.logSegments(piece, begin, length)
                           + " * Asked: " + pieceBytes.getData().length + " bytes");
            if (peer.supportsFast()) out.sendReject(piece, begin, length);
            return null;
        }

        if (_log.shouldDebug())
            _log.debug("Sending block to " + SnarkLogFormatter.peer(peer)
                       + Request.logForm(piece, begin, length));
        return pieceBytes;
    }

    /**
     * <p>Called when some bytes have left the outgoing connection.
     * Does not indicate whether the bytes were a real piece or overhead.
     *
     * @param size the number of bytes just sent to the peer
     */
    void uploaded(int size) {
        peer.uploaded(size);
    }

    /**
     * <p>
     * True if the peer is snubbing us: it is unchoked by us and interested but has sent no request
     * for SNUB_TIMEOUT, and nothing is queued to send it. The clock restarts when we unchoke the
     * peer, so a freshly unchoked peer always gets the full window to respond.
     *
     * @return true if the peer is snubbing
     * @since 0.9.71+
     */
    boolean isSnubbing() {
        if (out.hasPendingPiece()) {
            return false;
        }
        long lastRequest;
        synchronized (this) {
            lastRequest = _lastRequestTime;
        }
        return System.currentTimeMillis() - lastRequest > SNUB_TIMEOUT;
    }

    /** <p>Flag to back up from firstOutstandingRequest when calculating progress. */
    private Request pendingRequest;

    /**
     * <p>
     * Called when a full chunk (i.e. a piece message) has been received by {@link PeerConnectionIn}.
     *
     * <p>If this chunk completes a piece, the hash check, the write and the have
     * announcement for it are handed to the torrent's piece-writer thread, so this
     * connection keeps reading. It only blocks here when that torrent's write queue is
     * full, which is the backpressure that keeps a few pieces of data in memory at most.
     *
     * @param req the request satisfied by the block that just arrived
     */
    void pieceMessage(Request req) {
        // Last chunk needed for this piece?
        PartialPiece pp = req.getPartialPiece();
        boolean complete = pp.isComplete();
        if (complete) {
            // Hands the hash verify and the disk write to the torrent's writer
            // thread, so this connection keeps reading; it only blocks here when
            // that queue is full, which is the intended backpressure.
            // PeerCoordinator logs the piece when it verifies it.
            listener.gotPiece(peer, pp);
        }

        synchronized (this) {
            pendingRequest = null;
        }

        if (outstandingRequests.isEmpty()) {
            addRequest();
            if (!complete) {
                synchronized (this) {
                    if (outstandingRequests.isEmpty()) {
                        // we MUST return the partial piece to PeerCoordinator,
                        // or else we will lose it and leak the data
                        if (_log.shouldDebug())
                            _log.debug("Throttling a request from " + SnarkLogFormatter.peer(peer)
                                       + " -> Returning it to the coordinator * "
                                       + req.logSegments());
                        List<Request> pcs = Collections.singletonList(req);
                        listener.savePartialPieces(this.peer, pcs);
                        lastRequest = null;
                    }
                }
            }
        }
    }

    /**
     * <p>Drop the claim that this peer holds a piece, because the copy it sent us failed
     * the hash check or could not be written. Called from the torrent's piece-writer
     * thread, which is where the hash check now runs, so it takes this state's
     * monitor rather than relying on being on the connection thread.
     *
     * <p>Clearing the bit makes the piece un-interesting from this peer, so we stop
     * asking it for the same corrupt piece again.
     *
     * @param piece the zero-based index of the piece to forget
     * @since 0.9.72+
     */
    void clearHave(int piece) {
        synchronized (this) {
            if (bitfield != null) bitfield.clear(piece);
        }
    }

    /**
     * <p>Finds the first outstanding request for a piece.
     *
     * @param piece the piece number asked about, or PIECE_ALL
     * @return its position, -1 if there is none
     */
    private synchronized int getFirstOutstandingRequest(int piece) {
        for (int i = 0; i < outstandingRequests.size(); i++) {
            if (outstandingRequests.get(i).getPiece() == piece) {
                return i;
            }
        }
        return -1;
    }

    /**
     * <p>
     * Called when a piece message is being processed by the incoming connection. That is, when the
     * header of the piece message was received. Returns null when there was no such request. It
     * also requeues/sends requests when it thinks that they must have been lost.
     *
     * @param piece the zero-based index of the piece being acted on
     * @param begin the byte offset into the piece where the received block starts
     * @param length the size of the received block in bytes
     * @return the outstanding request matching that chunk, or null if none was sent
     */
    Request getOutstandingRequest(int piece, int begin, int length) {
        // TODO this is how we tell we got all the chunks in pieceMessage() above.
        // Lookup the correct piece chunk request from the list.
        Request req;
        synchronized (this) {
            int r = getFirstOutstandingRequest(piece);

            // Unrequested piece number?
            if (r == -1) {
                if (_log.shouldDebug()) {
                    _log.debug(unaskedBlockRow(SnarkLogFormatter.peer(peer), piece, begin, length));
                }
                return null;
            }

            req = outstandingRequests.get(r);
            // Advance past any entry that does not match this chunk exactly -
            // peers (notably i2pd) may deliver chunks out of order.
            while ((req.off != begin || req.getPiece() != piece)
                    && r < outstandingRequests.size() - 1) {
                r++;
                req = outstandingRequests.get(r);
            }

            // Something wrong?
            if (req.getPiece() != piece || req.off != begin || req.len != length) {
                if (_log.shouldDebug()) {
                    // the pipeline it did not match is in the per-peer request
                    // lines - dumping every outstanding request as a bare comma
                    // tuple ran the line past 300 characters
                    _log.debug(unmatchedBlockRow(SnarkLogFormatter.peer(peer), piece, begin, length));
                }
                return null;
            }

            // note that this request is being read
            pendingRequest = req;

            // remove before reorder so the non-fast rerequest loop below
            // never resends this one
            outstandingRequests.remove(r);

            // Report skipped requests and rerequest them for non-fast peers.
            if (r != 0) {
                // no summary line - the loop below logs one line per skipped
                // request, and the summary printed the same event a second time
                // with the request as a bare comma tuple
                for (int i = 0; i < r; i++) {
                    Request dropReq;
                    if (!peer.supportsFast()) {
                        // Non-fast peers have no reject obligation, so rerequest
                        // each skipped chunk by moving it to the end of the pipeline.
                        dropReq = outstandingRequests.remove(0);
                        outstandingRequests.add(dropReq);
                        if (!choked) {
                            out.sendRequest(dropReq);
                        }
                    } else {
                        // Fast peers are BEP 6-obligated to deliver or reject;
                        // rerequesting would overinflate the request bandwidth
                        // estimator. Just log - reference only.
                        dropReq = outstandingRequests.get(i);
                    }
                    if (_log.shouldDebug()) {
                        // the outcome leads, because that is what differs between
                        // the two branches above
                        _log.debug((peer.supportsFast()
                                    ? "Leaving a late block in flight"
                                    : "Re-requesting a block sent out of order")
                                   + " -> Peer: " + SnarkLogFormatter.peer(peer)
                                   + " * Piece: " + dropReq.getPiece()
                                   + " * Offset: " + dropReq.off + " bytes");
                    }
                }
            }
        }

        addRequest(); // Request more if necessary to keep the pipeline filled.
        return req;
    }

    /**
     * <p>The row for a block a peer sent for a piece we never asked about, with the block named
     * on the line below.
     * <p>This row and the one {@link PeerConnectionIn} wrote for the same event were the same
     * finding twice - the connection wrote its own once this method returned null - and neither
     * gave the size of the block that arrived.
     *
     * @param peer the peer, in the short form a log row names it by
     * @param piece the piece index the block starts in
     * @param begin the byte offset into the piece
     * @param length the size of the block in bytes
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    static String unaskedBlockRow(String peer, int piece, int begin, int length) {
        return "Unrequested block from " + peer + " -> No request was sent for this piece" +
               "\n* " + Request.logSegments(piece, begin, length);
    }

    /**
     * <p>The row for a block that arrived for a piece we did ask about, but at another offset or
     * in another size, so it matches nothing in the pipeline.
     *
     * @param peer the peer, in the short form a log row names it by
     * @param piece the piece index the block starts in
     * @param begin the byte offset into the piece
     * @param length the size of the block in bytes
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    static String unmatchedBlockRow(String peer, int piece, int begin, int length) {
        return "Unexpected block from " + peer + " -> It matches no request we sent" +
               "\n* " + Request.logSegments(piece, begin, length);
    }

    /**
     * <p>Finds the outstanding request for the piece with the lowest offset.
     *
     * @param piece the piece number to look for among the outstanding requests
     * @return the request, null if none outstanding for the piece
     * @since 0.8.2
     */
    private synchronized Request getLowestOutstandingRequest(int piece) {
        Request rv = null;
        int lowest = Integer.MAX_VALUE;
        for (Request r : outstandingRequests) {
            if (r.getPiece() == piece && r.off < lowest) {
                lowest = r.off;
                rv = r;
            }
        }
        if (pendingRequest != null
                && pendingRequest.getPiece() == piece
                && pendingRequest.off < lowest) rv = pendingRequest;

        if (_log.shouldDebug())
            // the request that won, not the whole queue it was picked out of - the
            // list printed every outstanding request as a bare comma tuple and ran
            // the line to 159 characters
            _log.debug("Lowest request for piece " + piece + " -> Peer: "
                       + SnarkLogFormatter.peer(peer)
                       + (rv == null ? " * None outstanding"
                          : " * Offset: " + rv.off + " bytes * Size: " + rv.len + " bytes"));
        return rv;
    }

    /**
     * <p>Return partial pieces to the PeerCoordinator and clear the request queue.
     *
     * @return List of PartialPieces, even those with an offset == 0, or empty list
     * @since 0.8.2
     */
    synchronized List<Request> returnPartialPieces() {
        Set<Integer> pcs = getRequestedPieces();
        List<Request> rv = new ArrayList<>(pcs.size());
        for (Integer p : pcs) {
            Request req = getLowestOutstandingRequest(p.intValue());
            if (req != null) rv.add(req);
        }
        // whatever is dropped below, and whatever is handed back, stops being claimed
        clearClaims(outstandingRequests);
        outstandingRequests.clear();
        pendingRequest = null;
        lastRequest = null;
        return rv;
    }

    /**
     * <p>Return the partial piece for a piece to the PeerCoordinator. Clears the requests
     * for that piece.
     *
     * @param piece the piece index
     * @return List of one PartialPiece, or empty list
     * @since 0.9.71+
     */
    synchronized List<Request> returnPartialPieces(int piece) {
        List<Request> rv = new ArrayList<>(1);
        List<Request> dropped = null;
        for (Iterator<Request> iter = outstandingRequests.iterator(); iter.hasNext(); ) {
            Request req = iter.next();
            if (req.getPiece() == piece) {
                if (rv.isEmpty()) {
                    rv.add(req);
                } else {
                    if (dropped == null) dropped = new ArrayList<>(2);
                    dropped.add(req);
                }
                iter.remove();
            }
        }
        // every block these were claiming goes back into the pool for the piece, the
        // one handed back by savePartialPieces() and the rest right here
        clearClaims(rv);
        if (dropped != null) {
            clearClaims(dropped);
        }
        if (pendingRequest != null && pendingRequest.getPiece() == piece) pendingRequest = null;
        if (lastRequest != null && lastRequest.getPiece() == piece) lastRequest = null;
        return rv;
    }

    /**
     * <p>Gives back the blocks these requests were claiming on their pieces, so another
     * peer can be asked for them. A piece several peers are filling tracks which blocks
     * are already spoken for, and a block nobody is pulling any more has to be put back.
     *
     * @param reqs the requests being dropped or handed back
     */
    static void clearClaims(List<Request> reqs) {
        for (Request req : reqs) {
            req.getPartialPiece().clearRequested(req.off, req.len);
        }
    }

    /**
     * <p>How many requests for one piece are still in flight with this peer. For the tests.
     *
     * @param piece the piece to count the requests for
     * @return the number of outstanding requests for that piece
     * @since 0.9.72+
     */
    int outstandingFor(int piece) {
        int n = 0;
        for (Request req : outstandingRequests) {
            if (req.getPiece() == piece) {
                n++;
            }
        }
        return n;
    }

    /**
     * <p>Whether to stop asking a peer for pieces and tell it we are uninterested.
     *
     * <p>A peer with requests still in flight stops sending as soon as we say we are
     * uninterested, so giving up while it still owes us blocks strands them: the blocks
     * stay claimed on the shared copy of the piece, no other peer is allowed to take
     * them over, and the piece never finishes.
     *
     * @param interesting true if we are currently interested in this peer
     * @param lastRequest the piece we are working through with it, null if none
     * @param hasOutstanding true if requests are still in flight with it
     * @return true to mark the peer uninteresting and stop requesting from it
     * @since 0.9.72+
     */
    static boolean shouldGiveUpOnPeer(boolean interesting, Request lastRequest,
                                      boolean hasOutstanding) {
        return interesting && lastRequest == null && !hasOutstanding;
    }

    /**
     * <p>All pieces we are currently requesting, or an empty set.
     *
     * @return all pieces we are currently requesting, or empty Set
     */
    private synchronized Set<Integer> getRequestedPieces() {
        Set<Integer> rv = new HashSet<>(outstandingRequests.size() + 1);
        for (Request req : outstandingRequests) {
            rv.add(Integer.valueOf(req.getPiece()));
            if (pendingRequest != null) rv.add(Integer.valueOf(pendingRequest.getPiece()));
        }
        return rv;
    }

    /**
     * <p>Handle a cancel message from the peer.
     *
     * @param piece the zero-based index of the piece being acted on
     * @param begin the byte offset into the piece where the cancelled block starts
     * @param length the size of the cancelled block in bytes
     */
    void cancelMessage(int piece, int begin, int length) {
        if (_log.shouldDebug())
            _log.debug("Cancelled a request from " + SnarkLogFormatter.peer(peer)
                       + Request.logForm(piece, begin, length));
        out.cancelRequest(piece, begin, length);
        if (listener.getUtil().isBanDiscardRatio()) {
            checkDiscardRatio(length);
        }
    }

    /**
     * <p>Count cancelled bytes and ban the peer if it cancels most of what it
     * requests within one window. Conservative: requires at least
     * DISCARD_MIN_BYTES of windowed volume and a cancel ratio above
     * DISCARD_BAN_PERCENT, so legitimate peers under congestion are not affected.
     * The cancelled count is windowed to CHECK_PERIOD, matching the period of
     * Peer's rolling uploaded counter, so numerator and denominator measure
     * the same span. The disconnect runs outside this monitor: it takes the
     * PeerCoordinator's peers lock, which callers take before entering
     * PeerState monitors.
     *
     * @param length the number of cancelled bytes
     * @since 0.9.71+
     */
    private void checkDiscardRatio(int length) {
        boolean ban;
        long cancelled;
        long uploaded;
        synchronized (this) {
            long now = System.currentTimeMillis();
            if (now - _cancelledWindowStart >= PeerCoordinator.CHECK_PERIOD) {
                _cancelledWindowStart = now;
                _cancelledBytes = 0;
            }
            _cancelledBytes += length;
            cancelled = _cancelledBytes;
            uploaded = peer.getUploaded();
            ban = shouldBanForDiscardRatio(cancelled, uploaded);
        }
        if (ban) {
            long period = listener.getUtil().getBanDiscardPeriod();
            Destination dest = peer.getPeerID().getAddress();
            if (dest != null) {
                listener.getUtil().banPeer(dest.calculateHash(), period);
            }
            if (_log.shouldWarn()) {
                _log.warn("Banning a peer " + SnarkLogFormatter.peer(peer)
                          + " -> Excessive discard ratio"
                          + "\n* Duration: " + DataHelper.formatDuration(period)
                          + " * Ratio: " + (cancelled * 100 / (cancelled + uploaded)) + "%"
                          + " * Cancelled: " + cancelled + " bytes * Uploaded: " + uploaded
                          + " bytes");
            }
            peer.setEndReason("Excessive discard ratio");
            peer.disconnect();
        }
    }

    /**
     * <p>Whether a peer's windowed cancel volume warrants a ban: at least
     * DISCARD_MIN_BYTES of combined cancelled and uploaded bytes, with the
     * cancelled share at or above DISCARD_BAN_PERCENT.
     *
     * @param cancelled bytes cancelled by the peer in the current window
     * @param uploaded bytes uploaded to the peer over the matching window
     * @return true to ban and disconnect the peer
     * @since 0.9.72+
     */
    static boolean shouldBanForDiscardRatio(long cancelled, long uploaded) {
        long total = cancelled + uploaded;
        return total >= DISCARD_MIN_BYTES
                && cancelled * 100 >= total * DISCARD_BAN_PERCENT;
    }

    /**
     * <p>Handle an extension message from the peer.
     *
     * @param id the extension message ID
     * @param bs the message payload
     * @since 0.8.2
     */
    void extensionMessage(int id, byte[] bs) {
        if (metainfo != null
                && metainfo.isPrivate()
                && (id == ExtensionHandler.ID_METADATA || id == ExtensionHandler.ID_PEX)) {
            // shouldn't get this since we didn't advertise it but they could send it anyway
            if (_log.shouldInfo())
                _log.info("Extension message from " + SnarkLogFormatter.peer(peer)
                          + " in a private torrent -> Ignored it * ID: " + id);
            return;
        }
        if (id == ExtensionHandler.ID_LT_DONTHAVE) {
            if (bs.length != 4) {
                if (_log.shouldWarn())
                    _log.warn("Ignoring a DONT_HAVE from " + SnarkLogFormatter.peer(peer)
                              + " -> Invalid length * Size: " + bs.length + " bytes");
                return;
            }
            dontHaveMessage((int) DataHelper.fromLong(bs, 0, 4));
            return;
        }
        ExtensionHandler.handleMessage(peer, listener, id, bs);
        // Peer coord will get metadata from MagnetState,
        // verify, and then call gotMetaInfo()
        listener.gotExtension(peer, id, bs);
    }

    /**
     * <p>Handle a BEP 54 lt_donthave message: the peer no longer has a piece it advertised.
     * Without the Fast extension, silently cancel outstanding requests for the piece.
     *
     * @param piece the piece index
     * @since 0.9.71+
     */
    void dontHaveMessage(int piece) {
        if (_log.shouldDebug())
            _log.debug("Received DONT_HAVE from " + SnarkLogFormatter.peer(peer)
                       + " -> Piece: " + piece);
        synchronized (this) {
            if (metainfo == null) {
                // Clear any deferred have state so the piece isn't re-marked later
                if (bitfield != null && piece >= 0 && piece < bitfield.size()) {
                    bitfield.clear(piece);
                } else if (havesBeforeMetaInfo != null) {
                    havesBeforeMetaInfo.remove(Integer.valueOf(piece));
                } else if (_log.shouldWarn()) {
                    _log.warn("DONT_HAVE from " + SnarkLogFormatter.peer(peer)
                              + " before the metadata -> Nothing deferred to clear"
                              + " * Piece: " + piece);
                }
                return;
            }
            // Sanity check
            if (piece < 0 || piece >= metainfo.getPieces()) {
                if (_log.shouldWarn())
                    _log.warn("DONT_HAVE from " + SnarkLogFormatter.peer(peer)
                              + " out of range -> Ignored it * Piece: " + piece
                              + " * Pieces: " + metainfo.getPieces());
                return;
            }
            if (bitfield != null) {
                bitfield.clear(piece);
            }
            // Remember so the piece is not re-requested from this peer even if it re-haves it
            peer.addDontHave(piece);
        }
        if (!peer.supportsFast()) {
            out.cancelRequestMessages(piece);
            List<Request> pcs = returnPartialPieces(piece);
            if (!pcs.isEmpty()) {
                if (_log.shouldDebug())
                    _log.debug("DONT_HAVE from " + SnarkLogFormatter.peer(peer)
                               + " -> Returned the partial pieces to the coordinator"
                               + " * Pieces: " + pcs.size());
                listener.savePartialPieces(this.peer, pcs);
            }
        }
    }

    /**
     * <p>
     * Switch from magnet mode to normal mode. If we already have the metainfo, this does nothing.
     *
     * @param meta non-null
     * @since 0.8.4
     */
    public synchronized void setMetaInfo(MetaInfo meta) {
        if (metainfo != null) return;
        if (bitfield != null) {
            if (bitfield.size() != meta.getPieces())
                // fix bitfield, it was too big by 1-7 bits
                bitfield = new BitField(bitfield.getFieldBytes(), meta.getPieces());
            // else no extra
        } else if (havesBeforeMetaInfo != null) {
            bitfield = new BitField(meta.getPieces());
        } else {
            /* no bitfield and no pre-metainfo haves; leave bitfield null until the first have arrives */
        }
        metainfo = meta;
        if (bitfield != null) {
            if (havesBeforeMetaInfo != null) {
                for (Integer i : havesBeforeMetaInfo) {
                    if (i.equals(PIECE_ALL)) {
                        bitfield.setAll();
                        if (_log.shouldDebug())
                            _log.debug("Deferred have-all applied after the metadata arrived");
                        break;
                    }
                    int piece = i.intValue();
                    if (piece >= 0 && piece < meta.getPieces()) bitfield.set(piece);
                    if (_log.shouldDebug())
                        _log.debug("Applied a deferred have from " + SnarkLogFormatter.peer(peer)
                                   + " -> Piece: " + piece);
                }
                havesBeforeMetaInfo = null;
            }
            if (bitfield.count() > 0) setInteresting(true);
        }
    }

    /**
     * <p>Handle a port message from the peer.
     *
     * @param port the port number
     * @since 0.8.4
     */
    void portMessage(int port) {
        // for compatibility with old DHT PORT message
        listener.gotPort(peer, port, port + 1);
    }

    /////////// fast message handlers /////////

    /**
     * <p>
     * BEP 6 Suggest. Treated as a one-shot request hint: the peer is hinting that this piece is a
     * good one to request from it. Request it immediately if we want it and are unchoked. Never
     * recorded as a permanent have, as that would distort availability for the swarm.
     *
     * @param piece the zero-based index of the piece being suggested
     * @since 0.9.71+
     */
    void suggestMessage(int piece) {
        if (metainfo == null) {
            return;
        }
        if (piece < 0 || piece >= metainfo.getPieces()) {
            if (_log.shouldWarn()) {
                _log.warn("SUGGEST from " + SnarkLogFormatter.peer(peer)
                          + " out of range -> Ignored it * Piece: " + piece
                          + " * Pieces: " + metainfo.getPieces());
            }
            return;
        }
        synchronized (this) {
            if (choked) {
                // Cannot request now; the hint is one-shot so do not remember it
                return;
            }
            if (getRequestedPieces().contains(Integer.valueOf(piece))) {
                return; // already in flight
            }
            if (outstandingRequests.size() >= currentMaxPipeline) {
                // Pipeline full, drop the one-shot hint; the pump will re-fill it
                return;
            }
            PartialPiece pp = listener.getPartialPiece(peer, piece);
            if (pp == null) {
                return; // not wanted or already being fetched elsewhere
            }
            Request r = pp.getRequest(0, requestSize());
            if (r == null) {
                // BEP 47: piece is all padding, nothing to fetch
                pp.release();
                return;
            }
            outstandingRequests.add(r);
            lastRequest = r;
            out.sendRequest(r);
            if (interesting) {
                request(true); // fill the request pipeline for this piece
            } else {
                setInteresting(true);
            }
        }
    }

    /**
     * <p>BEP 6.
     *
     * @param isAll true for have_all, false for have_none
     * @since 0.9.21
     */
    void haveMessage(boolean isAll) {
        bitfieldMessage(null, isAll);
    }

    /**
     * <p>BEP 6.
     *
     * @param piece the zero-based index of the piece being acted on
     * @param begin the byte offset into the piece where the rejected block starts
     * @param length the size of the rejected block in bytes
     * @since 0.9.21
     */
    void rejectMessage(int piece, int begin, int length) {
        out.cancelRequest(piece, begin, length);
        synchronized (this) {
            Request deletedRequest = null;
            // for this piece only
            boolean haveMoreRequests = false;
            for (Iterator<Request> iter = outstandingRequests.iterator(); iter.hasNext(); ) {
                Request req = iter.next();
                if (req.getPiece() == piece) {
                    if (req.off == begin && req.len == length) {
                        iter.remove();
                        deletedRequest = req;
                    } else {
                        haveMoreRequests = true;
                    }
                }
            }
            if (deletedRequest != null) {
                // The rejected blocks belong to nobody now, so put them back in the pool
                // for the piece. This has to happen whether or not the peer still holds
                // other blocks of it: if it does, savePartialPieces() is not called and
                // the piece would stay claimed by a peer that has just told us it will
                // not send them.
                clearClaims(Collections.singletonList(deletedRequest));
                if (_log.shouldDebug())
                    _log.debug("Received a REJECT from " + SnarkLogFormatter.peer(peer)
                               + " -> Released the claim * Piece: " + piece
                               + " * Offset: " + begin + " bytes");
                if (!haveMoreRequests) {
                    List<Request> pcs = Collections.singletonList(deletedRequest);
                    listener.savePartialPieces(this.peer, pcs);
                }
            }
            if (lastRequest != null
                    && lastRequest.getPiece() == piece
                    && lastRequest.off == begin
                    && lastRequest.len == length) lastRequest = null;
        }
    }

    /**
     * <p>
     * Handle an allowed fast message (BEP 6): the peer will serve this piece even while it chokes
     * us. Store it and pull a request now, while we are still choked.
     *
     * <p>Indices outside the accepted derivations (see {@link #expectedAllowedFast}) are
     * dropped, defending against buggy or malicious senders that invent pieces. Membership
     * bounds what such a sender can get us to request while choked to at most the union size.
     *
     * @param piece the piece index
     * @since 0.9.21
     */
    void allowedFastMessage(int piece) {
        if (metainfo == null || piece < 0 || piece >= metainfo.getPieces()) {
            if (_log.shouldDebug()) {
                _log.debug("ALLOWED_FAST from " + SnarkLogFormatter.peer(peer)
                           + " for an unknown piece -> Ignored it * Piece: " + piece);
            }
            return;
        }
        Set<Integer> expected = expectedAllowedFast();
        if (expected != null && !expected.contains(Integer.valueOf(piece))) {
            if (_log.shouldDebug()) {
                _log.debug("Unexpected ALLOWED_FAST from " + SnarkLogFormatter.peer(peer)
                           + " -> Ignored it * Piece: " + piece);
            }
            return;
        }
        boolean isNew;
        synchronized (this) {
            isNew = _peerAllowedFast.add(Integer.valueOf(piece));
        }
        if (isNew && choked) {
            addRequest();
            // The receipt is on the wire line PeerConnectionIn writes; this says
            // what the piece was good for, which that line cannot know.
            if (_log.shouldDebug())
                _log.debug("ALLOWED_FAST from " + SnarkLogFormatter.peer(peer)
                           + " while choked -> Requesting a piece * Piece: " + piece);
        }
    }

    /**
     * <p>The set of piece indices a conforming sender may advertise to us, or null when nothing
     * can be derived. The union of two derivations:
     *
     * <ul>
     *   <li>our own destination-hash-based set - matches other I2PSnark peers</li>
     * <li>the libtorrent-style set derived from a zeroed IPv4 address - qBittorrent and
     *       other libtorrent clients over I2P see 0.0.0.0 as their remote address for every
     * I2P connection, so their advertised set is torrent-wide and computable by anyone</li>
     * </ul>
     *
     * <p>Membership is still enforced: indices outside this union are dropped, bounding what
     * a malicious peer can get us to request while choked to at most the union size, and the
     * requests remain subject to normal pipeline limits.
     *
     * <p>Computed once per connection; called only from the reader thread.
     *
     * @return the expected set, or null for no verification
     */
    Set<Integer> expectedAllowedFast() {
        Set<Integer> expected = _expectedAllowedFast;
        if (expected == null) {
            byte[] infohash = metainfo.getInfoHash();
            int pieces = metainfo.getPieces();
            // libtorrent-style: constant per torrent, enables qBittorrent interop
            expected = generateAllowedFastSet(LT_I2P_ADDR_PREFIX, infohash, pieces);
            Destination myDest = null;
            I2PSocket mySock = peer.getI2PSocket();
            if (mySock != null) {
                myDest = mySock.getThisDestination();
            }
            if (myDest != null) {
                // I2PSnark-style: per-peer set from our own destination hash
                Set<Integer> mine = generateAllowedFastSet(
                        myDest.calculateHash().getData(), infohash, pieces);
                expected.addAll(mine);
            }
            _expectedAllowedFast = expected;
        }
        return expected;
    }

    /**
     * <p>Whether the piece is in our BEP 6 allowed fast set for this peer.
     *
     * @param piece the piece index
     * @return true if servable even while we choke the peer
     * @since 0.9.71+
     */
    boolean isAllowedFast(int piece) {
        Set<Integer> allowed = _allowedFast;
        return allowed != null && allowed.contains(Integer.valueOf(piece));
    }

    /**
     * <p>Generate and queue the BEP 6 allowed fast set for this peer.
     *
     * <p>The set is derived from the peer's destination hash, so both ends compute the same
     * pieces. Only pieces we actually have are advertised, and requests for them are served even
     * while we choke the peer.
     *
     * @param ourBitfield the pieces we have, may be null
     * @since 0.9.71+
     */
    void sendAllowedFast(BitField ourBitfield) {
        if (!peer.supportsFast()
                || metainfo == null
                || ourBitfield == null
                || ourBitfield.count() <= 0) {
            return;
        }
        byte[] peerHash = peer.getPeerID().getDestHash();
        if (peerHash == null) {
            return;
        }
        Set<Integer> set =
                generateAllowedFastSet(peerHash, metainfo.getInfoHash(), metainfo.getPieces());
        if (set.isEmpty()) {
            return;
        }
        Set<Integer> mine = new HashSet<>(10);
        for (Integer piece : set) {
            if (ourBitfield.get(piece.intValue())) {
                out.sendAllowedFast(piece.intValue());
                mine.add(piece);
            }
        }
        if (mine.isEmpty()) {
            return;
        }
        synchronized (this) {
            _allowedFast = mine;
        }
    }

    /**
     * <p>Generate the BEP 6 allowed fast set for a peer.
     *
     * <p>The first four bytes of the peer's destination hash stand in for the masked IP
     * address, so both ends of an I2P connection can compute the same up to ten piece
     * indices from the torrent infohash.
     *
     * @param peerHash the 32-byte destination hash of the peer
     * @param infohash the infohash of the torrent
     * @param pieces the number of pieces in the torrent
     * @return the allowed fast set, never null
     * @since 0.9.71+
     */
    static Set<Integer> generateAllowedFastSet(byte[] peerHash, byte[] infohash, int pieces) {
        Set<Integer> rv = new HashSet<>(10);
        if (peerHash == null || infohash == null || pieces <= 0 || peerHash.length < 4) {
            return rv;
        }
        // torrents with fewer pieces than the target set size: every piece is
        // fast, and the modular loop below could never terminate otherwise
        // (same guard as libtorrent's allowed_fast_set_size handling)
        if (pieces <= 10) {
            for (int i = 0; i < pieces; i++) {
                rv.add(Integer.valueOf(i));
            }
            return rv;
        }
        // x = first four destination hash bytes ++ first 20 of the infohash
        byte[] x = new byte[24];
        System.arraycopy(peerHash, 0, x, 0, 4);
        System.arraycopy(infohash, 0, x, 4, Math.min(20, infohash.length));
        MessageDigest md = SHA1.getInstance();
        // bounded like libtorrent's 500-loop safety net, unreachable in practice
        int attempts = 500;
        while (rv.size() < 10 && attempts-- > 0) {
            x = md.digest(x);
            for (int i = 0; i < 5 && rv.size() < 10; i++) {
                long y = DataHelper.fromLong(x, i * 4, 4) & 0xffffffffL;
                rv.add(Integer.valueOf((int) (y % pieces)));
            }
        }
        return rv;
    }

    /**
     * <p>Handle an unknown message type from the peer.
     *
     * @param type the message type byte
     * @param bs the message payload
     */
    void unknownMessage(int type, byte[] bs) {
        if (_log.shouldDebug())
            _log.debug("Unknown message from " + SnarkLogFormatter.peer(peer)
                       + " -> Ignored it * Type: " + type
                       + " * Size: " + bs.length + " bytes");
    }

    /////////// end message handlers /////////

    /**
     * <p>We now have this piece. Tell the peer and cancel any requests for the piece.
     *
     * @param piece the zero-based index of the piece we now hold in full
     */
    void havePiece(int piece) {
        if (_log.shouldDebug())
            _log.debug("We have piece " + piece + " -> Telling "
                       + SnarkLogFormatter.peer(peer) + " and cancelling its requests");

        // Tell the other side that we are no longer interested in any of
        // the outstanding requests for this piece.
        cancelPiece(piece);

        // Tell the other side that we really have this piece.
        out.sendHave(piece);

        // Request something else if necessary.
        addRequest();

    }

    /**
     * <p>Tell the other side that we are no longer interested in any of its
     * outstanding requests for this piece.
     *
     * @param piece the zero-based index of the piece whose requests are dropped
     * @since 0.8.1
     */
    synchronized void cancelPiece(int piece) {
        if (lastRequest != null && lastRequest.getPiece() == piece) lastRequest = null;

        PartialPiece released = null;
        Iterator<Request> it = outstandingRequests.iterator();
        while (it.hasNext()) {
            Request req = it.next();
            if (req.getPiece() == piece) {
                it.remove();
                // Send cancel even when we are choked to make sure that it is
                // really never ever send.
                out.sendCancel(req);
                PartialPiece pp = req.getPartialPiece();
                // hand the blocks back so another peer can be asked for them
                pp.clearRequested(req.off, req.len);
                if (released != pp) {
                    // one release per piece, however many blocks of it we drop
                    if (released != null) released.release();
                    released = pp;
                }
            }
        }
        if (released != null) released.release();
    }

    /**
     * <p>Starts or resumes requesting pieces.
     *
     * @param resend should we resend outstanding requests?
     */
    private void request(boolean resend) {
        // Are there outstanding requests that have to be resend?
        if (resend) {
            synchronized (this) {
                if (!outstandingRequests.isEmpty()) {
                    out.sendRequests(outstandingRequests);
                    if (_log.shouldDebug())
                        _log.debug(SnarkLogFormatter.peer(peer) + " unchoked -> Resent "
                                   + outstandingRequests.size() + " requests");
                }
            }
        }

        // Add/Send some more requests if necessary.
        addRequest();
    }

    /**
     * <p>
     * Adds a new request to the outstanding requests list. Then send interested if we weren't. Then
     * send new requests if not choked. If nothing to request, send not interested if we were.
     *
     * <p>This is called from several places:
     *
     * <pre>
     *   By getOutstandingRequest() when the first part of a chunk comes in
     *   By havePiece() when somebody got a new piece completed
     *   By chokeMessage() when we receive an unchoke
     *   By setInteresting() when we are now interested
     *   By PeerCoordinator.updatePiecePriorities()
     * </pre>
     */
    void addRequest() {
        // no bitfield yet? nothing to request then.
        if (bitfield == null) return;
        if (metainfo == null) return;
        // Initial bw check. We do the actual accounting in PeerConnectionOut.
        // Implement a simple AIMD slow-start on the request queue size with
        // currentMaxPipeline counter.
        // Avoid cross-peer deadlocks from PeerCoordinator, call this outside the lock
        if (!bwListener.shouldRequest(peer, 0)) {
            // This gets called linearly, on reception of each chunk, so
            // we decrease currentMaxPipeline linearly as well.
            // As reqq drops with each chunk received, we will rapidly drop the
            // reqq to zero within a couple windows unless we reduce
            // currentMaxPipeline more slowly, to prevent returning the
            // partial piece to the coordinator and thrashing the piece
            // back and forth between the peer state and the coordinator.
            // And sitting idle-and-interested for a few windows which is bad.
            synchronized (this) {
                // Due to changes elsewhere we can let this go down to zero now
                if (currentMaxPipeline > 0) {
                    if (RandomSource.getInstance().nextBoolean()) {currentMaxPipeline--;}
                }
            }
            // One row per burst, not per chunk. This runs on the reception of every chunk from
            // every peer while our own limit holds, which is thousands of times an hour for one
            // download; the suppressor counts onto the row what it collapses. No shouldWarn()
            // guard - the suppressor has to see every occurrence for its count to be right, and
            // it checks the level itself. Our own bandwidth limit stopped us asking, not the
            // peer - the old line named the peer, asked three yes/no questions and printed two
            // abbreviated counters.
            _log.warnThrottled("snark-held-requests-" + SnarkLogFormatter.peer(peer),
                               heldRequestsRow(SnarkLogFormatter.peer(peer),
                                               outstandingRequests.size(), currentMaxPipeline));
            return;
        }

        synchronized (this) {
            // adjust currentMaxPipeline
            long rate = bwListener.getDownloadRate();
            long limit = bwListener.getDownBWLimit();
            if (rate > limit * 13 / 10) {
                currentMaxPipeline = 0;
                return;
            }
            // The block size and the window are both this peer's own, and they are derived from
            // the same number: how much it can move in REQUEST_RTT_SECONDS. Asking a fast peer
            // for bigger blocks while counting the window in 16 KiB chunks would put eight times
            // the bytes in flight; counting the window in the blocks actually asked for keeps the
            // bytes in flight at one time window's worth and cuts the message count instead.
            long peerRate = peer.getDownloadRate();
            int reqSize =
                    requestSize(peerRate, peer.supportsFast(), PARTSIZE, MAX_PARTSIZE,
                                REQUEST_RTT_SECONDS);
            int target = requestWindow(peerRate, REQUEST_RTT_SECONDS, MIN_PIPELINE,
                                       getPipelineLimit(), reqSize);
            if (rate > limit * 9 / 10) {
                // close to the limit - hold the window at one block rather than growing it
                target = Math.min(target, 1);
            }
            currentMaxPipeline = nextWindow(currentMaxPipeline, target);
            // BEP 6: pieces requestable while choked, null when none allowed
            Set<Integer> fastPieces = null;
            if (choked && !_peerAllowedFast.isEmpty()) {
                fastPieces = new HashSet<>(_peerAllowedFast);
            }
            // assume 3 sec RTT, only request this much, but
            // minimum 1 request (check at bottom of loop)
            // to avoid filling up the request queue all at once
            // and rapid throttle/unthrottle cycles
            long maxReq = (limit - rate) * 3;
            boolean more_pieces = true;
            while (more_pieces) {
                more_pieces = outstandingRequests.size() < currentMaxPipeline;
                // We want something and we don't have outstanding requests?
                if (more_pieces && lastRequest == null) {
                    // we have nothing in the queue right now
                    if (!interesting) {
                        // If we need something, set interesting but delay pulling
                        // a request from the PeerCoordinator until unchoked.
                        if (listener.needPiece(this.peer, bitfield)) {
                            setInteresting(true);
                            if (_log.shouldDebug()) {
                                _log.debug(SnarkLogFormatter.peer(peer)
                                           + " has what we need -> Marking it interesting,"
                                           + " requesting after it unchokes");
                            }
                        } else {
                            if (_log.shouldDebug()) {
                                _log.debug(SnarkLogFormatter.peer(peer)
                                           + " has nothing we need -> Leaving it uninteresting");
                            }
                        }
                        return;
                    }
                    if (choked && fastPieces == null) {
                        // If choked without allowed fast pieces, delay pulling
                        // a request from the PeerCoordinator until unchoked.
                        if (_log.shouldDebug()) {
                            _log.debug("Choked by " + SnarkLogFormatter.peer(peer)
                                       + " with no allowed fast pieces"
                                       + " -> Delaying the request until it unchokes");
                        }
                        return;
                    }
                    more_pieces = requestNextPiece(fastPieces, reqSize);
                    maxReq -= reqSize;
                } else if (more_pieces) { // We want something
                    // Continue requesting the rest of the current piece; padding-only
                    // sub-blocks are marked as received (zeros) and skipped inside
                    PartialPiece nextPiece = lastRequest.getPartialPiece();
                    Request req =
                            nextPiece.getRequest(lastRequest.off + lastRequest.len, reqSize);
                    if (req == null) {
                        more_pieces = requestNextPiece(fastPieces, reqSize);
                        maxReq -= reqSize;
                    } else {
                        outstandingRequests.add(req);
                        // BEP 6: allowed fast pieces are requested even while choked
                        if (!choked
                                || (fastPieces != null
                                        && fastPieces.contains(
                                                Integer.valueOf(nextPiece.getPiece())))) {
                            out.sendRequest(req);
                        }
                        lastRequest = req;
                        maxReq -= req.len;
                    }
                }
                // don't exceed the download limit calculated above
                if (maxReq <= 0) {more_pieces = false;}
            }
        }

        // failsafe
        // However this is bad as it thrashes the peer when we change our mind
        // Ticket 691 cause here?
        if (shouldGiveUpOnPeer(interesting, lastRequest, !outstandingRequests.isEmpty())) {
            setInteresting(false);
        }

        if (_log.shouldDebug() && choked && !outstandingRequests.isEmpty()) {
            // Only while the peer is throttling us. Every request that goes on the wire is
            // already logged by PeerConnectionOut with its offset and size, and this tally
            // repeated that - 95 thousand lines in a two and a half hour window. What the wire
            // lines cannot show is the requests we hold back because the peer will not send.
            // A per-piece tally, not the request list - the list named every block
            // offset and ran to 596 characters for one peer
            Map<Integer, Integer> tally = new TreeMap<>();
            for (Request req : outstandingRequests) {
                Integer key = Integer.valueOf(req.getPiece());
                Integer prior = tally.get(key);
                tally.put(key, Integer.valueOf(prior == null ? 1 : prior.intValue() + 1));
            }
            _log.debug("Holding requests back from " + SnarkLogFormatter.peer(peer) + " ->"
                       + SnarkLogFormatter.requestTally(tally));
        }
    }

    /**
     * <p>The row for our own bandwidth limit holding requests back from one peer, with the
     * window this peer is asking under.
     * <p>The two counters are the whole finding: how much is already on its way and how much more
     * this peer may have outstanding. They used to sit on a continuation line, and the row was
     * written once per chunk.
     *
     * @param peer the peer, in the short form a log row names it by
     * @param inFlight requests asked for and not yet answered
     * @param limit requests this peer may have outstanding at once
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String heldRequestsRow(String peer, int inFlight, int limit) {
        return "Holding requests back from " + peer + " -> Our bandwidth limit" +
               " * In flight: " + inFlight + " * Request limit: " + limit;
    }

    /**
     * <p>
     * Starts requesting first chunk of next piece. Returns true if something has been added to the
     * requests, false otherwise. Caller should synchronize.
     *
     * @param allowed the pieces servable while choked, or null for no restriction
     * @param reqSize the block size to ask this peer for, from {@link #requestSize()}
     * @return true if a request was added for this peer, false if nothing was requested
     */
    private boolean requestNextPiece(Set<Integer> allowed, int reqSize) {
        // Check that we already know what the other side has.
        if (bitfield != null) {
            // Check for adopting an orphaned partial piece
            PartialPiece pp = listener.getPartialPiece(peer, bitfield, allowed);
            if (pp != null) {
                // Double-check that r not already in outstandingRequests
                if (!getRequestedPieces().contains(Integer.valueOf(pp.getPiece()))) {
                    Request r = pp.getRequest(0, reqSize);
                    if (r == null) {
                        // BEP 47: piece is all padding, nothing to fetch
                        pp.release();
                        return false;
                    }
                    outstandingRequests.add(r);
                    // BEP 6: allowed fast pieces are requested even while choked
                    if (!choked
                            || (allowed != null
                                    && allowed.contains(Integer.valueOf(pp.getPiece())))) {
                        out.sendRequest(r);
                    }
                    lastRequest = r;
                    return true;
                } else {
                    if (_log.shouldDebug()) {
                        _log.debug("Piece already in flight for " + SnarkLogFormatter.peer(peer)
                                   + " -> Ignored the coordinator's copy"
                                   + " * Piece: " + pp.getPiece());
                    }
                    pp.release();
                }
            }
        }

        // failsafe
        // However this is bad as it thrashes the peer when we change our mind
        // Ticket 691 cause here?
        if (outstandingRequests.isEmpty()) {
            lastRequest = null;
        }

        // We may run out of things to ask for because other peers are filling the same
        // pieces, so say so now rather than wait for those other requests to come back
        // through havePiece(). Only once nothing of ours is in flight with this peer and
        // it has no current piece: a peer stops sending as soon as we say uninterested,
        // and the blocks it owes us would then sit claimed on the shared copy of the
        // piece until the checker re-queues it.
        if (shouldGiveUpOnPeer(interesting, lastRequest, !outstandingRequests.isEmpty())) {
            interesting = false;
            out.sendInterest(false);
            if (_log.shouldDebug()) {
                _log.debug("Nothing more to request from " + SnarkLogFormatter.peer(peer)
                           + " -> Marking it uninteresting");
            }
        }
        return false;
    }

    /**
     * <p>Whether we are interested in pieces from this peer.
     *
     * @param interest true if interested
     */
    synchronized void setInteresting(boolean interest) {
        if (interest != interesting) {
            if (_log.shouldDebug()) {
                _log.debug(SnarkLogFormatter.peer(peer) + " -> Setting interesting: "
                           + interest);
            }
            interesting = interest;
            out.sendInterest(interest);

            // we shouldnt have any pending requests, but if we do, resend them
            if (interesting && !choked) {
                request(true);
            }
        }
    }

    /** <p>Last time a choke message was sent. */
    private long lastChokeSendTime = 0;

    /**
     * <p>Minimum spacing between two choke-state messages to one peer, in millis. A peer that is
     * told it is unchoked and choked again inside a few hundred milliseconds learns nothing
     * useful from either.
     */
    private static final long CHOKE_SEND_SPACING_MS = 200;

    /**
     * <p>The choke state the wire has not been told about yet, or null when the wire and
     * {@link #choking} agree. Set when the spacing guard below holds a message back, and
     * cleared when it goes out, so a suppressed decision is not lost - the next call for this
     * peer sends it once the spacing allows.
     */
    private Boolean _chokeMsgPending;

    /**
     * <p>Whether we are choking the peer.
     *
     * @param choke true to choke, false to unchoke
     */
    synchronized void setChoking(boolean choke) {
        setChoking(choke, System.currentTimeMillis());
    }

    /**
     * <p>Whether we are choking the peer, with the clock the message spacing is judged against
     * supplied, for the tests.
     *
     * @param choke true to choke, false to unchoke
     * @param now the current time, in millis
     * @since 0.9.72+
     */
    synchronized void setChoking(boolean choke, long now) {
        if (choking == choke) {
            // Nothing to change, but the spacing guard may still owe the peer a message.
            if (_chokeMsgPending != null && now - lastChokeSendTime >= CHOKE_SEND_SPACING_MS) {
                sendChokeState(_chokeMsgPending.booleanValue(), now);
            }
            return;
        }
        // The state moves whatever the guard below decides. The checker adjusts its uploader
        // counters for this decision before calling, so holding the field back until the
        // message is allowed out leaves the counters and the peer's choke state disagreeing.
        choking = choke;
        if (!choke) {
            // Restart the snub clock: the peer gets a full SNUB_TIMEOUT from the moment
            // we unchoke it, so a just-unchoked peer is never re-choked before it can respond
            _lastRequestTime = now;
        }
        // Only allow sending a choke message if 200ms has passed since last send
        if (now - lastChokeSendTime >= CHOKE_SEND_SPACING_MS) {
            sendChokeState(choke, now);
        } else {
            _chokeMsgPending = Boolean.valueOf(choke);
        }
    }

    /**
     * <p>Puts a choke-state change on the wire and records that the wire now agrees with us.
     *
     * @param choke the state to announce
     * @param now the time the message goes out, in millis
     */
    private void sendChokeState(boolean choke, long now) {
        _chokeMsgPending = null;
        if (_log.shouldDebug()) {
            _log.debug(SnarkLogFormatter.peer(peer) + " -> Setting choking: " + choke);
        }
        out.sendChoke(choke);
        lastChokeSendTime = now;
    }

    /**
     * <p>Send a keepalive message to the peer.
     */
    void keepAlive() {
        out.sendAlive();
    }

    /**
     * <p>Retransmit outstanding requests if necessary.
     *
     * Only call if !supportsFast()
     */
    synchronized void retransmitRequests() {
        if (interesting && !choked) {
            out.retransmitRequests(outstandingRequests);
        }
    }

    /**
     * <p>Debug string for the peer, or null.
     *
     * @return string or null
     * @since 0.8.1
     */
    synchronized String getRequests() {
        if (outstandingRequests.isEmpty()) {
            return null;
        } else {
            return outstandingRequests.toString();
        }
    }
}
