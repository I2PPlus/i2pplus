package org.klomp.snark;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.TreeMap;
import java.util.List;
import java.util.Map;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import org.klomp.snark.bencode.BDecoder;
import org.klomp.snark.bencode.BEValue;
import org.klomp.snark.bencode.BEncoder;
import org.klomp.snark.comments.Comment;
import org.klomp.snark.comments.CommentSet;

/**
 * <p>REF: BEP 10 Extension Protocol.
 *
 * @since 0.8.2
 */
abstract class ExtensionHandler {
     /**
      * <p>Constructor for subclasses, each of which handles one BEP 10 extension protocol.
      */

     ExtensionHandler() {}


    /**
     * <p>Handshake extension message ID (0).
     */
    public static final int ID_HANDSHAKE = 0;
    /**
     * <p>Metadata extension message ID (1).
     */
    public static final int ID_METADATA = 1;
    /**
     * <p>Metadata extension type string.
     */
    public static final String TYPE_METADATA = "ut_metadata";
    /**
     * <p>PEX extension message ID (2).
     */
    public static final int ID_PEX = 2;

    /** <p>Not ut_pex since the compact format is different. */
    public static final String TYPE_PEX = "i2p_pex";

    /**
     * <p>DHT extension message ID (3).
     */
    public static final int ID_DHT = 3;

    /** <p>Not using the option bit since the compact format is different. */
    public static final String TYPE_DHT = "i2p_dht";

    /**
     * <p>Comment extension message ID (4).
     *
     * @since 0.9.31
     */
    public static final int ID_COMMENT = 4;

    /**
     * <p>Comment extension type string, carried in the handshake's type map.
     *
     * @since 0.9.31
     */
    public static final String TYPE_COMMENT = "ut_comment";

    /**
     * <p>BEP 54 lt_donthave extension message ID (5).
     *
     * @since 0.9.71+
     */
    public static final int ID_LT_DONTHAVE = 5;

    /**
     * <p>BEP 54 lt_donthave extension type string.
     *
     * @since 0.9.71+
     */
    public static final String TYPE_LT_DONTHAVE = "lt_donthave";

    /** <p>Pieces * SHA1 Hash length, + 25% extra for file names, bencoding overhead, etc. */
    private static final int MAX_METADATA_SIZE = Storage.MAX_PIECES * 20 * 5 / 4;

    /** <p>Extension requests in flight per peer. */
    private static final int PARALLEL_REQUESTS = 8;

    /**
     * <p>Send an extension message to a peer, looking up its message code for the given type in the
     * handshake. Silently ignores peers that did not advertise the extension.
     *
     * @param peer the peer to send to
     * @param type the extension type name (TYPE_* constant)
     * @param payload the bencoded message payload
     */
    private static void sendExtension(Peer peer, String type, byte[] payload) {
        try {
            int hisMsgCode = peer.getHandshakeMap().get("m").getMap().get(type).getInt();
            peer.sendExtension(hisMsgCode, payload);
        } catch (Throwable e) {
            // NPE, no capability - the peer never advertised the extension.
            // Log at debug so a genuine bug in the chain above is not
            // silently indistinguishable from "no capability"
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(ExtensionHandler.class);
            if (log.shouldDebug())
                log.debug("Not sending an extension message to "
                          + SnarkLogFormatter.peer(peer)
                          + " -> It never advertised it * Extension: " + type, e);
        }
    }

    /**
     * <p>Creates a bencoded extension handshake message.
     *
     * @param metasize the metadata size in bytes, or -1 if unknown
     * @param pexAndMetadata true to advertise PEX and metadata extensions
     * @param dht true to advertise DHT capability
     * @param uploadOnly true to advertise upload-only mode (BEP 21)
     * @param comment true to advertise ut_comment extension
     * @param clientName the "v" value, or null for the default "I2PSnark"
     * @return bencoded outgoing handshake message
     */
    public static byte[] getHandshake(
            int metasize,
            boolean pexAndMetadata,
            boolean dht,
            boolean uploadOnly,
            boolean comment,
            String clientName) {
        Map<String, Object> handshake = new TreeMap<>();
        Map<String, Integer> m = new TreeMap<>();
        if (pexAndMetadata) {
            m.put(TYPE_METADATA, Integer.valueOf(ID_METADATA));
            m.put(TYPE_PEX, Integer.valueOf(ID_PEX));
            if (metasize >= 0) handshake.put("metadata_size", Integer.valueOf(metasize));
        }
        if (dht) {
            m.put(TYPE_DHT, Integer.valueOf(ID_DHT));
        }
        if (comment) {
            m.put(TYPE_COMMENT, Integer.valueOf(ID_COMMENT));
        }
        // advertise support for receiving BEP 54 lt_donthave messages
        m.put(TYPE_LT_DONTHAVE, Integer.valueOf(ID_LT_DONTHAVE));
        // include the map even if empty so the far-end doesn't NPE
        handshake.put("m", m);
        handshake.put("p", Integer.valueOf(TrackerClient.PORT));
        handshake.put("v", clientName != null ? clientName : "I2PSnark");
        handshake.put("reqq", Integer.valueOf(PeerState.MAX_PIPELINE));
        // BEP 21
        if (uploadOnly) handshake.put("upload_only", Integer.valueOf(1));
        return BEncoder.bencode(handshake);
    }

    /**
     * <p>
     * Send a BEP 54 lt_donthave message to a peer that advertised support: the piece is no longer
     * available. The payload is the raw 4-byte piece index.
     *
     * @param peer the peer to send to
     * @param piece the piece index
     * @since 0.9.71+
     */
    public static void sendDontHave(Peer peer, int piece) {
        byte[] payload = new byte[4];
        DataHelper.toLong(payload, 0, 4, piece);
        sendExtension(peer, TYPE_LT_DONTHAVE, payload);
    }

    /**
     * <p>Handles an incoming extension message from a peer.
     *
     * @param peer the peer the message arrived from
     * @param listener the peer listener for callbacks
     * @param id the extension message ID
     * @param bs the raw message bytes
     */
    public static void handleMessage(Peer peer, PeerListener listener, int id, byte[] bs) {
        Log log = I2PAppContext.getGlobalContext().logManager().getLog(ExtensionHandler.class);
        // one of these per PEX/metadata message - INFO is a flood
        if (log.shouldDebug())
            log.debug("Received extension message from " + SnarkLogFormatter.peer(peer)
                      + " -> ID: " + id + " * Size: " + bs.length + " bytes");
        if (id == ID_HANDSHAKE) handleHandshake(peer, listener, bs, log);
        else if (id == ID_METADATA) handleMetadata(peer, listener, bs, log);
        else if (id == ID_PEX) handlePEX(peer, listener, bs, log);
        else if (id == ID_DHT) handleDHT(peer, listener, bs, log);
        else if (id == ID_COMMENT) handleComment(peer, listener, bs, log);
        else if (log.shouldInfo())
            log.info("Unknown extension message from " + SnarkLogFormatter.peer(peer)
                     + " -> Ignored it * ID: " + id);
    }

    /**
     * <p>Handles an incoming extension handshake message.
     *
     * @param peer the peer the message arrived from
     * @param listener the peer listener for callbacks
     * @param bs the raw message bytes
     * @param log the logger instance
     */
    private static void handleHandshake(Peer peer, PeerListener listener, byte[] bs, Log log) {
        if (log.shouldDebug())
            log.debug("Received the extension handshake from " + SnarkLogFormatter.peer(peer));
        try {
            // this throws NPE on missing keys
            InputStream is = new ByteArrayInputStream(bs);
            BDecoder dec = new BDecoder(is, bs.length);
            BEValue bev = dec.bdecodeMap();
            Map<String, BEValue> map = bev.getMap();
            peer.setHandshakeMap(map);
            BEValue uploadOnly = map.get("upload_only");
            if (uploadOnly != null) {
                peer.setUploadOnly(uploadOnly.getInt() != 0);
            }
            BEValue m = map.get("m");
            Map<String, BEValue> msgmap = m != null ? m.getMap() : Collections.emptyMap();

            if (log.shouldDebug())
                log.debug(SnarkLogFormatter.peer(peer) + " advertises extensions -> Extensions: "
                          + msgmap.keySet());

            MagnetState state = peer.getMagnetState();

            if (msgmap.get(TYPE_METADATA) == null) {
                if (log.shouldDebug())
                    log.debug(SnarkLogFormatter.peer(peer)
                              + " does not support the metadata extension"
                              + " -> No chunks to ask for");
                // drop if we need metainfo and we haven't found anybody yet
                synchronized (state) {
                    if (!state.isInitialized()) {
                        if (log.shouldDebug())
                            log.debug("Dropping " + SnarkLogFormatter.peer(peer)
                                      + " -> We need metadata and it offers none");
                        peer.setEndReason("No metadata extension");
                        peer.disconnect();
                    }
                }
                return;
            }

            BEValue msize = map.get("metadata_size");
            if (msize == null) {
                if (log.shouldDebug())
                    log.debug(SnarkLogFormatter.peer(peer)
                              + " sent no metadata size -> Cannot initialize the state");
                // drop if we need metainfo and we haven't found anybody yet
                synchronized (state) {
                    if (!state.isInitialized()) {
                        if (log.shouldDebug())
                            log.debug("Dropping " + SnarkLogFormatter.peer(peer)
                                      + " -> We need metadata and it has no size");
                        peer.setEndReason("No metadata size");
                        peer.disconnect();
                    }
                }
                return;
            }
            int metaSize = msize.getInt();
            if (log.shouldDebug())
                log.debug("Received the metadata size -> Size: " + metaSize + " bytes");
            // a negative or zero size is a protocol error; the MAX check
            // alone let it through to allocate/initialize the state
            if (metaSize <= 0) {
                if (log.shouldDebug())
                    log.debug("Dropping " + SnarkLogFormatter.peer(peer)
                              + " -> Invalid metadata size * Size: " + metaSize + " bytes");
                peer.setEndReason("Invalid metadata size");
                peer.disconnect();
                return;
            }

            int remaining;
            synchronized (state) {
                if (state.isComplete()) return;

                if (state.isInitialized()) {
                    if (state.getSize() != metaSize) {
                        if (log.shouldDebug())
                            log.debug("Dropping " + SnarkLogFormatter.peer(peer)
                                      + " -> Metadata size does not match the state"
                                      + "\n* Size: " + metaSize + " bytes * Expected: "
                                      + state.getSize() + " bytes");
                        peer.setEndReason("Metadata size mismatch");
                        peer.disconnect();
                        return;
                    }
                } else {
                    // initialize it
                    if (metaSize > MAX_METADATA_SIZE) {
                        if (log.shouldDebug())
                            log.debug("Dropping " + SnarkLogFormatter.peer(peer)
                                      + " -> Metadata size over the limit"
                                      + "\n* Size: " + metaSize + " bytes * Limit: "
                                      + MAX_METADATA_SIZE + " bytes");
                        peer.setEndReason("Metadata size over the limit");
                        peer.disconnect(false);
                        return;
                    }
                    if (log.shouldInfo())
                        log.info("Initialized the metadata state with "
                                 + SnarkLogFormatter.peer(peer)
                                 + " -> Ready to receive chunks * Size: " + metaSize + " bytes");
                    state.initialize(metaSize);
                }
                remaining = state.chunksRemaining();
            }

            // send requests for chunks
            int count = Math.min(remaining, PARALLEL_REQUESTS);
            for (int i = 0; i < count; i++) {
                int chk;
                synchronized (state) {
                    chk = state.getNextRequest();
                }
                if (log.shouldInfo())
                    log.info("Requesting a metadata chunk from " + SnarkLogFormatter.peer(peer)
                             + " -> Chunk: " + chk);
                // ignore the rv, always request
                peer.shouldRequest(state.chunkSize(chk));
                sendRequest(peer, chk);
            }
        } catch (Throwable e) {
            if (log.shouldWarn())
                log.warn("Handling an extension handshake failed -> Ignored the handshake" +
                         " " + SnarkLogFormatter.peer(peer) +
                         SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(e)));
        }
    }

    /** <p>Extension message asking for data. */
    private static final int TYPE_REQUEST = 0;
    /** <p>Extension message carrying data. */
    private static final int TYPE_DATA = 1;
    /** <p>Extension message refusing a request. */
    private static final int TYPE_REJECT = 2;

    /**
     * <p>Handles an incoming metadata extension message (BEP 9).
     *
     * @param peer the peer the message arrived from
     * @param listener the peer listener for callbacks
     * @param bs the raw message bytes
     * @param log the logger instance
     */
    private static void handleMetadata(Peer peer, PeerListener listener, byte[] bs, Log log) {
        if (log.shouldDebug())
            log.debug("Received a metadata message from " + SnarkLogFormatter.peer(peer));
        try {
            InputStream is = new ByteArrayInputStream(bs);
            BDecoder dec = new BDecoder(is, bs.length);
            BEValue bev = dec.bdecodeMap();
            Map<String, BEValue> map = bev.getMap();
            int type = map.get("msg_type").getInt();
            int piece = map.get("piece").getInt();

            MagnetState state = peer.getMagnetState();
            if (type == TYPE_REQUEST) {
                if (log.shouldDebug())
                    log.debug(SnarkLogFormatter.peer(peer)
                              + " asks for a metadata chunk -> Chunk: " + piece);
                byte[] pc;
                int totalSize;
                synchronized (state) {
                    pc = state.getChunk(piece);
                    totalSize = state.getSize();
                }
                sendPiece(peer, piece, pc, totalSize);
                // Do this here because PeerConnectionOut only reports for PIECE messages
                peer.uploaded(pc.length);
            } else if (type == TYPE_DATA) {
                boolean done;
                int chk = -1;
                synchronized (state) {
                    if (state.isComplete()) return;
                    int len = is.available();
                    peer.downloaded(len);
                    // this checks the size
                    done = state.saveChunk(piece, bs, bs.length - len, len);
                    if (log.shouldInfo())
                        log.info("Received a metadata chunk from " + SnarkLogFormatter.peer(peer)
                                 + " -> Chunk: " + piece);
                    if (!done) chk = state.getNextRequest();
                }
                // out of the lock
                if (done) {
                    // Decode and hash the completed metadata here, outside
                    // the state monitor, so the parse does not stall the
                    // other peers' chunk saves; a hash mismatch throws and
                    // the outer catch disconnects this peer
                    state.buildMetaInfo();
                    // Done!
                    // PeerState will call the listener (peer coord), who will
                    // check to see if the MagnetState has it.
                    // Info, not warn: this is the fetch succeeding, and the row
                    // is one per magnet lookup - a router downloading a handful
                    // of torrents wrote 60 of them in half an hour, at a level
                    // that means something went wrong.
                    if (log.shouldInfo())
                        log.info("Received the last metadata chunk from "
                                 + SnarkLogFormatter.peer(peer) + " -> Metadata complete");
                } else {
                    // get the next chunk
                    if (log.shouldInfo())
                        log.info("Metadata incomplete -> Requesting the next chunk from "
                                 + SnarkLogFormatter.peer(peer) + " * Chunk: " + chk);
                    // ignore the rv, always request
                    peer.shouldRequest(state.chunkSize(chk));
                    sendRequest(peer, chk);
                }
            } else if (type == TYPE_REJECT) {
                if (log.shouldWarn())
                    log.warn(SnarkLogFormatter.peer(peer) + " refused the metadata -> Dropped it");
                peer.setEndReason("Metadata refused");
                peer.disconnect(false);
            } else {
                if (log.shouldWarn())
                    log.warn("Unknown metadata message type from " + SnarkLogFormatter.peer(peer)
                             + " -> Dropping it * Type: " + type);
                peer.setEndReason("Unknown metadata message");
                peer.disconnect(false);
            }
        } catch (Throwable e) {
            if (log.shouldInfo())
                log.info("Handling a metadata message from " + SnarkLogFormatter.peer(peer)
                         + " failed -> Dropped it", e);
            // fatal ?
            peer.setEndReason("Metadata handling failed");
            peer.disconnect(false);
        }
    }

    /**
     * <p>Sends a metadata chunk request to a peer.
     *
     * @param peer the peer the message arrived from
     * @param piece the chunk number to request
     */
    private static void sendRequest(Peer peer, int piece) {
        sendMessage(peer, TYPE_REQUEST, piece);
    }

    /**
     * <p>Sends a metadata request or reject message to a peer.
     *
     * @param peer the peer the message arrived from
     * @param type the message type (TYPE_REQUEST or TYPE_REJECT)
     * @param piece the chunk number
     */
    private static void sendMessage(Peer peer, int type, int piece) {
        Map<String, Object> map = new TreeMap<>();
        map.put("msg_type", Integer.valueOf(type));
        map.put("piece", Integer.valueOf(piece));
        byte[] payload = BEncoder.bencode(map);
        sendExtension(peer, TYPE_METADATA, payload);
    }

    /**
     * <p>Sends a metadata chunk data message to a peer.
     *
     * @param peer the peer the message arrived from
     * @param piece the chunk number
     * @param data the chunk data bytes
     * @param totalSize the total metadata size
     */
    private static void sendPiece(Peer peer, int piece, byte[] data, int totalSize) {
        Map<String, Object> map = new TreeMap<>();
        map.put("msg_type", Integer.valueOf(TYPE_DATA));
        map.put("piece", Integer.valueOf(piece));
        map.put("total_size", Integer.valueOf(totalSize));
        byte[] dict = BEncoder.bencode(map);
        byte[] payload = new byte[dict.length + data.length];
        System.arraycopy(dict, 0, payload, 0, dict.length);
        System.arraycopy(data, 0, payload, dict.length, data.length);
        sendExtension(peer, TYPE_METADATA, payload);
    }

    /** <p>Length of the piece hashes, in bytes. */
    private static final int HASH_LENGTH = 32;

    /**
     * <p>Most peer addresses one PEX message carries, in either direction. BEP 11 bounds
     * neither side: the "added" string is as long as the sender likes, and every entry we
     * read becomes a {@link PeerID} with a destination lookup behind it, while every entry
     * we write is 32 bytes of payload sent to each of our peers. Sixty-four is well above
     * what a torrent normally holds - see <code>PeerCoordinator.getMaxConnections()</code> -
     * it is enough per message because a peer assembles the swarm from all of its peers,
     * each advertising its own newest additions, rather than from one list.
     * <p>
     * Deliberately not derived from <code>I2PSnarkUtil.MAX_CONNECTIONS</code>, as it was
     * originally: that is an operator setting (<code>i2psnark.maxConnections</code>) about
     * how many connections to <em>hold</em>, and an operator who set it to 8 would have
     * capped how many addresses a peer could tell us about at 7.
     *
     * @since 0.9.72+
     */
    static final int MAX_PEX_PEERS = 64;

    /**
     * <p>How many peer addresses one outgoing PEX message advertises.
     *
     * @param known how many peers the caller would like to advertise
     * @return the number to put in the message, at most {@link #MAX_PEX_PEERS}
     * @since 0.9.72+
     */
    static int pexPeersToSend(int known) {
        return Math.min(known, MAX_PEX_PEERS);
    }

    /**
     * <p>How many peer addresses one incoming PEX message may describe. A trailing partial
     * hash is not an address, so it is not counted.
     *
     * @param bytes the length of the "added" string, in bytes
     * @return the number of addresses to decode, at most {@link #MAX_PEX_PEERS}
     * @since 0.9.72+
     */
    static int pexPeersToRead(int bytes) {
        return Math.min(bytes / HASH_LENGTH, MAX_PEX_PEERS);
    }

    /**
     * <p>Handles an incoming PEX message. Uses the "added" key as a single string of concatenated
     * 32-byte peer hashes. added.f and dropped are unsupported.
     *
     * @param peer the peer the message arrived from
     * @param listener the peer listener for callbacks
     * @param bs the raw message bytes
     * @param log the logger instance
     */
    private static void handlePEX(Peer peer, PeerListener listener, byte[] bs, Log log) {
        if (log.shouldDebug())
            log.debug("Received a PEX message from " + SnarkLogFormatter.peer(peer));
        try {
            InputStream is = new ByteArrayInputStream(bs);
            BDecoder dec = new BDecoder(is, bs.length);
            BEValue bev = dec.bdecodeMap();
            Map<String, BEValue> map = bev.getMap();
            bev = map.get("added");
            if (bev == null) return;
            byte[] ids = bev.getBytes();
            if (ids.length < HASH_LENGTH) return;
            int count = pexPeersToRead(ids.length);
            List<PeerID> peers = new ArrayList<>(count);
            for (int off = 0; off < count * HASH_LENGTH; off += HASH_LENGTH) {
                byte[] hash = new byte[HASH_LENGTH];
                System.arraycopy(ids, off, hash, 0, HASH_LENGTH);
                if (DataHelper.eq(hash, peer.getPeerID().getDestHash())) continue;
                PeerID pID = new PeerID(hash, listener.getUtil());
                peers.add(pID);
            }
            listener.gotPeers(peer, peers);
        } catch (Throwable e) {
            if (log.shouldInfo())
                log.info("PEX message handling failed for " + SnarkLogFormatter.peer(peer)
                         + " -> No peers added", e);
        }
    }

    /**
     * <p>Handles an incoming DHT port message.
     *
     * @param peer the peer the message arrived from
     * @param listener the peer listener for callbacks
     * @param bs the raw message bytes
     * @param log the logger instance
     */
    private static void handleDHT(Peer peer, PeerListener listener, byte[] bs, Log log) {
        if (log.shouldDebug())
            log.debug("Received a DHT port message from " + SnarkLogFormatter.peer(peer));
        try {
            InputStream is = new ByteArrayInputStream(bs);
            BDecoder dec = new BDecoder(is, bs.length);
            BEValue bev = dec.bdecodeMap();
            Map<String, BEValue> map = bev.getMap();
            int qport = map.get("port").getInt();
            int rport = map.get("rport").getInt();
            listener.gotPort(peer, qport, rport);
        } catch (Throwable e) {
            if (log.shouldInfo())
                log.info("DHT port message handling failed for " + SnarkLogFormatter.peer(peer)
                         + " -> No ports recorded", e);
        }
    }

    /**
     * <p>Sends a PEX message with the given peer list. added.f and dropped are unsupported.
     * The list is truncated at {@link #MAX_PEX_PEERS}; the peers past the cut are the ones
     * this peer is least likely to want, and it hears about them from its other peers.
     *
     * @param peer the peer the message arrived from
     * @param pList non-null list of peers to share
     */
    public static void sendPEX(Peer peer, List<Peer> pList) {
        if (pList.isEmpty()) return;
        Map<String, Object> map = new TreeMap<>();
        int count = pexPeersToSend(pList.size());
        byte[] peers = new byte[HASH_LENGTH * count];
        int off = 0;
        for (Peer p : pList) {
            if (off >= peers.length) break;
            System.arraycopy(p.getPeerID().getDestHash(), 0, peers, off, HASH_LENGTH);
            off += HASH_LENGTH;
        }
        map.put("added", peers);
        byte[] payload = BEncoder.bencode(map);
        sendExtension(peer, TYPE_PEX, payload);
    }

    /**
     * <p>Sends DHT port numbers to a peer.
     *
     * @param peer the peer the message arrived from
     * @param qport the query port
     * @param rport the response port
     */
    public static void sendDHT(Peer peer, int qport, int rport) {
        Map<String, Object> map = new TreeMap<>();
        map.put("port", Integer.valueOf(qport));
        map.put("rport", Integer.valueOf(rport));
        byte[] payload = BEncoder.bencode(map);
        sendExtension(peer, TYPE_DHT, payload);
    }

    /**
     * <p>Handles an incoming comment request or response message.
     *
     * @param peer the peer the message arrived from
     * @param listener the peer listener for callbacks
     * @param bs the raw message bytes
     * @param log the logger instance
     */
    private static void handleComment(Peer peer, PeerListener listener, byte[] bs, Log log) {
        if (log.shouldDebug())
            log.debug("Received a comment message from " + SnarkLogFormatter.peer(peer));
        try {
            InputStream is = new ByteArrayInputStream(bs);
            BDecoder dec = new BDecoder(is, bs.length);
            BEValue bev = dec.bdecodeMap();
            Map<String, BEValue> map = bev.getMap();
            int type = map.get("msg_type").getInt();
            if (type == 0) {
                // request
                int num = 20;
                BEValue b = map.get("num");
                if (b != null) num = b.getInt();
                listener.gotCommentReq(peer, num);
            } else if (type == 1) {
                // response
                List<BEValue> list = map.get("comments").getList();
                if (list.isEmpty()) return;
                List<Comment> comments = new ArrayList<>(list.size());
                long now = I2PAppContext.getGlobalContext().clock().now();
                for (BEValue li : list) {
                    Map<String, BEValue> m = li.getMap();
                    String owner = m.get("owner").getString();
                    String text = m.get("text").getString();
                    // 0-5 range for rating is enforced by Comment constructor
                    int rating = m.get("like").getInt();
                    long time = now - (Math.max(0, m.get("timestamp").getInt()) * 1000L);
                    Comment c = new Comment(text, owner, rating, time, false);
                    comments.add(c);
                }
                listener.gotComments(peer, comments);
            } else {
                if (log.shouldInfo())
                    log.info("Unknown comment message type from " + SnarkLogFormatter.peer(peer)
                             + " -> Ignored it * Type: " + type);
            }
        } catch (Throwable e) {
            if (log.shouldInfo())
                log.info("Comment message handling failed for " + SnarkLogFormatter.peer(peer)
                         + " -> No comments added", e);
        }
    }

    /** <p>Filter saying comment requests are not wanted. */
    private static final byte[] COMMENTS_FILTER = new byte[64];

    /**
     * <p>Sends a comment request to a peer.
     *
     * @param peer the peer the message arrived from
     * @param num the maximum number of comments to request
     */
    public static void sendCommentReq(Peer peer, int num) {
        Map<String, Object> map = new TreeMap<>();
        map.put("msg_type", Integer.valueOf(0));
        map.put("num", Integer.valueOf(num));
        map.put("filter", COMMENTS_FILTER);
        byte[] payload = BEncoder.bencode(map);
        sendExtension(peer, TYPE_COMMENT, payload);
    }

    /**
     * <p>Sends comments to a peer. Caller must synchronize on comments.
     *
     * @param peer the peer the message arrived from
     * @param num the maximum number of comments to send
     * @param comments non-null set of comments to send
     */
    public static void locked_sendComments(Peer peer, int num, CommentSet comments) {
        int toSend = Math.min(num, comments.size());
        if (toSend <= 0) return;
        Map<String, Object> map = new TreeMap<>();
        map.put("msg_type", Integer.valueOf(1));
        List<Object> lc = new ArrayList<>(toSend);
        long now = I2PAppContext.getGlobalContext().clock().now();
        int i = 0;
        for (Comment c : comments) {
            if (i++ >= toSend) break;
            Map<String, Object> mc = new TreeMap<>();
            String s = c.getName();
            mc.put("owner", s != null ? s : "");
            s = c.getText();
            mc.put("text", s != null ? s : "");
            mc.put("like", Integer.valueOf(c.getRating()));
            mc.put("timestamp", Long.valueOf((now - c.getTime()) / 1000L));
            lc.add(mc);
        }
        map.put("comments", lc);
        byte[] payload = BEncoder.bencode(map);
        sendExtension(peer, TYPE_COMMENT, payload);
    }
}
