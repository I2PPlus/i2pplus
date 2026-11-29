/* TrackerInfo - Holds information returned by a tracker, mainly the peer list.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import org.klomp.snark.bencode.BDecoder;
import org.klomp.snark.bencode.BEValue;
import org.klomp.snark.bencode.InvalidBEncodingException;

/**
 * The data structure for the tracker response. Handles both traditional and compact formats.
 *
 * <p>Compact format 1 - a list of hashes - early format for testing.
 * Compact format 2 - One big string of concatenated hashes - official format.
 */
class TrackerInfo {
    /**
     * The most of the tracker's own failure words to keep. They are text from a
     * reply that reached us, so their length is bounded only by the tracker and
     * a CR or LF in them writes a log line the router never logged - and the
     * reason is also put in the IOException message a failed announce throws,
     * which is logged wherever that error is handled.
     */
    private static final int MAX_FAILURE_REASON = 100;
    /** Why the last announce failed, capped and control-character free, null on success. */
    private final String failure_reason;
    /** Seconds the tracker asks between announces. */
    private final int interval;
    /**
     * The peers from the response, unmodifiable and never null: a failure response has no
     * peers, and is reported by {@link #getFailureReason} instead.
     */
    private final Set<Peer> peers;
    /** Peers reported as complete. */
    private int complete;
    /** Peers reported as incomplete. */
    private int incomplete;
    /** Peers reported as downloading. */
    private int downloaders;
    /**
     * The torrent this reply answers. Every constructor is given it, and naming
     * the torrent in {@link #logForm()} rather than at the call sites is what
     * keeps the torrent off none of the announce lines.
     */
    private final byte[] infohash;

    /**
     * Create tracker info for the metainfo.
     *
     * @param in the bencoded tracker response to parse
     * @param my_id our 20-byte peer ID, used to tell our own entry from the others
     * @param infohash the torrent infohash, needed to build peers in magnet mode
     * @param metainfo may be null
     * @param util supplies the router context the peer IDs are resolved in
     * @throws IOException if the response stream cannot be read
     * @throws Throwable if the bencoded map is malformed, including InvalidBEncodingException
     */
    /**
     * Reads a tracker response from a stream and parses it.
     *
     * @param in the stream to read
     * @param my_id our peer id to send
     * @param infohash the torrent's info hash
     * @param metainfo the torrent being announced to
     * @param util the snark instance running the announce
     * @throws IOException if the response stream cannot be read
     * @throws Throwable if the bencoded map is malformed, including InvalidBEncodingException
     */
    public TrackerInfo(
            InputStream in, byte[] my_id, byte[] infohash, MetaInfo metainfo, I2PSnarkUtil util)
            throws IOException, Throwable {
        this(new BDecoder(in), my_id, infohash, metainfo, util);
    }

    /**
     * Parses a tracker response from a decoder.
     *
     * @param be the decoder to read from
     * @param my_id our peer id to send
     * @param infohash the torrent's info hash
     * @param metainfo the torrent being announced to
     * @param util the snark instance running the announce
     * @throws IOException if the response stream cannot be read
     * @throws Throwable if the bencoded map is malformed, including InvalidBEncodingException
     */
    private TrackerInfo(
            BDecoder be, byte[] my_id, byte[] infohash, MetaInfo metainfo, I2PSnarkUtil util)
            throws IOException, Throwable {
        this(be.bdecodeMap().getMap(), my_id, infohash, metainfo, util);
    }

    /**
     * Reads a tracker response into a record.
     *
     * @param m the decoded map from the tracker
     * @param my_id our node id
     * @param infohash the info hash of the torrent
     * @param metainfo the metadata of the torrent
     * @param util the snark utilities
     * @throws IOException if the tracker reported a failure
     */
    private TrackerInfo(
            Map<String, BEValue> m,
            byte[] my_id,
            byte[] infohash,
            MetaInfo metainfo,
            I2PSnarkUtil util)
            throws IOException {
        this.infohash = infohash;
        BEValue reason = m.get("failure reason");
        if (reason != null) {
            failure_reason = DataHelper.sanitizeLogValue(reason.getString(), MAX_FAILURE_REASON);
            interval = -1;
            // a failure response carries no peer list
            peers = Collections.emptySet();
        } else {
            failure_reason = null;
            BEValue beInterval = m.get("interval");
            if (beInterval == null) {
                throw new InvalidBEncodingException("No interval given");
            } else {
                interval = beInterval.getInt();
            }

            BEValue bePeers = m.get("peers");
            if (bePeers == null) {
                peers = Collections.emptySet();
            } else {
                Set<Peer> p;
                try {
                    p = getPeers(bePeers.getBytes(), my_id, infohash, metainfo, util);
                } // One big string (the official compact format)
                catch (InvalidBEncodingException ibe) {
                    // List of Dictionaries or List of Strings
                    p = getPeers(bePeers.getList(), my_id, infohash, metainfo, util);
                }
                peers = Collections.unmodifiableSet(p);
            }

            BEValue bev = m.get("complete");
            if (bev != null) {
                try {
                    complete = bev.getInt();
                    if (complete < 0) {
                        complete = 0;
                    }
                } catch (InvalidBEncodingException ibe) { /* ignored */ }
            }

            bev = m.get("incomplete");
            if (bev != null)
                try {
                    incomplete = bev.getInt();
                    if (incomplete < 0) {
                        incomplete = 0;
                    }
                } catch (InvalidBEncodingException ibe) { /* ignored */ }

            bev = m.get("downloaders");
            if (bev != null)
                try {
                    downloaders = bev.getInt();
                    if (downloaders < 0) {
                        downloaders = 0;
                    }
                } catch (InvalidBEncodingException ibe) { /* ignored */ }
        }
    }

    /**
     * To convert returned UDPTracker data to the standard structure.
     *
     * @param hashes may be null
     * @param interval seconds to wait before re-announcing, from the tracker's response
     * @param complete the seeding count, 0 if the tracker did not report one
     * @param incomplete the downloading count, 0 if the tracker did not report one
     * @param downloaders the active downloader count, 0 if unknown (BEP 21)
     * @param error may be null
     * @param my_id our 20-byte peer ID, used to tell our own entry from the others
     * @param infohash the torrent infohash, needed to build peers in magnet mode
     * @param metainfo may be null
     * @param util supplies the router context the peer IDs are resolved in
     * @since 0.9.14
     */
    public TrackerInfo(
            Set<Hash> hashes,
            int interval,
            int complete,
            int incomplete,
            int downloaders,
            String error,
            byte[] my_id,
            byte[] infohash,
            MetaInfo metainfo,
            I2PSnarkUtil util) {
        this.infohash = infohash;
        peers = Collections.unmodifiableSet(getPeers(hashes, my_id, infohash, metainfo, util));
        this.interval = interval;
        this.complete = complete;
        this.incomplete = incomplete;
        this.downloaders = downloaders;
        // null means the announce succeeded, so keep null a null
        failure_reason = error != null ?
                         DataHelper.sanitizeLogValue(error, MAX_FAILURE_REASON) : null;
    }

    /**
     * List of Dictionaries or List of Strings.
     *
     * @param l the peer list from a non-compact announce, each entry a dictionary or a raw string
     * @param my_id our peer id from the tracker, used by each Peer for its handshake
     * @param infohash the 20-byte torrent info hash carried by each Peer
     * @param metainfo the torrent metadata carried by each Peer
     * @param util supplies the crypto used to decrypt peer ids
     * @return the parsed peers, entries that fail to parse being skipped
     * @throws IOException declared on the method; every parse failure is caught and skipped
     */
    static Set<Peer> getPeers(
            List<BEValue> l, byte[] my_id, byte[] infohash, MetaInfo metainfo, I2PSnarkUtil util)
            throws IOException {
        Set<Peer> peers = new HashSet<>(l.size());

        for (BEValue bev : l) {
            PeerID peerID;
            try {
                // Case 1 - non-compact - A list of dictionaries (maps)
                peerID = new PeerID(bev.getMap());
            } catch (InvalidBEncodingException ibe) {
                try {
                    peerID = new PeerID(bev.getBytes(), util);
                } catch (InvalidBEncodingException ibe2) {
                    continue;
                }
            }
            peers.add(new Peer(peerID, my_id, infohash, metainfo));
        }
        return peers;
    }

    /** Length of the info hash, in bytes. */
    private static final int HASH_LENGTH = 32;

    /**
     * One big string of concatenated 32-byte hashes.
     *
     * @param l concatenated 32-byte peer hashes, a trailing partial hash being ignored
     * @param my_id our peer id from the tracker, used by each Peer for its handshake
     * @param infohash the 20-byte torrent info hash carried by each Peer
     * @param metainfo the torrent metadata carried by each Peer
     * @param util supplies the crypto used to decrypt peer ids
     * @return a peer for each whole 32-byte hash in the array, skipping any that fail to
     * parse as a peer ID; a trailing partial hash is ignored
     * @throws IOException declared on the method; every parse failure is caught and skipped
     * @since 0.8.1
     */
    private static Set<Peer> getPeers(
            byte[] l, byte[] my_id, byte[] infohash, MetaInfo metainfo, I2PSnarkUtil util)
            throws IOException {
        int count = l.length / HASH_LENGTH;
        Set<Peer> peers = new HashSet<>(count);

        for (int i = 0; i < count; i++) {
            PeerID peerID;
            byte[] hash = new byte[HASH_LENGTH];
            System.arraycopy(l, i * HASH_LENGTH, hash, 0, HASH_LENGTH);
            try {
                peerID = new PeerID(hash, util);
            } catch (InvalidBEncodingException ibe) {
                // won't happen
                continue;
            }
            peers.add(new Peer(peerID, my_id, infohash, metainfo));
        }

        return peers;
    }

    /**
     * From Hash to Peer.
     *
     * @param hashes the peer hashes from the router's cache, null yielding an empty set
     * @param my_id our peer id from the tracker, used by each Peer for its handshake
     * @param infohash the 20-byte torrent info hash carried by each Peer
     * @param metainfo the torrent metadata carried by each Peer
     * @param util supplies the crypto used to decrypt peer ids
     * @return a peer for each hash, empty if {@code hashes} is null
     * @since 0.9.14
     */
    private static Set<Peer> getPeers(
            Set<Hash> hashes, byte[] my_id, byte[] infohash, MetaInfo metainfo, I2PSnarkUtil util) {
        if (hashes == null) {
            return Collections.emptySet();
        }
        Set<Peer> peers = new HashSet<>(hashes.size());
        for (Hash h : hashes) {
            PeerID peerID;
            byte[] hash = new byte[HASH_LENGTH];
            System.arraycopy(h.getData(), 0, hash, 0, HASH_LENGTH);
            try {
                peerID = new PeerID(hash, util);
            } catch (InvalidBEncodingException ibe) {
                continue;
            } // won't happen
            peers.add(new Peer(peerID, my_id, infohash, metainfo));
        }
        return peers;
    }

    /**
     * Peers returned by the tracker. Empty when the response was a failure, or carried no
     * peer list.
     *
     * @return an unmodifiable set of peers, never null
     */
    public Set<Peer> getPeers() {
        return peers;
    }

    /**
     * Peer count including seeds and leeches from the tracker response.
     *
     * @return the number of known peers, or 0 if none
     */
    public int getPeerCount() {
        return Math.max(peers.size(), complete + incomplete - 1);
    }

    /**
     * Compute peer count from tracker response data.
     * Shared by TrackerInfo and UDPTrackerClient.TrackerResponse.
     *
     * @param peers the peer set from the tracker, may be null
     * @param complete the seed count
     * @param incomplete the leech count
     * @return the peer count
     */
    static int getPeerCount(Set<Hash> peers, int complete, int incomplete) {
        int pc = peers == null ? 0 : peers.size();
        return Math.max(pc, complete + incomplete - 1);
    }

    /**
     * The seed count.
     *
     * @return number of complete peers (seeds) from the last reply
     * @since 0.9.9
     */
    public int getSeedCount() {
        return complete;
    }

    /**
     * The leech count.
     *
     * @return number of incomplete peers (leeches) from the last reply
     * @since 0.9.71+
     */
    public int getLeechCount() {
        return incomplete;
    }

    /**
     * The partial seed count, derived from the BEP 21 downloaders scrape field.
     *
     * <p>Partial seeds have some files but download nothing more; trackers report them
     * separately from active downloaders. Zero when the tracker omits the field.
     *
     * @return the partial seed count
     * @since 0.9.71+
     */
    public int getPartialSeedCount() {
        return Math.max(0, incomplete - downloaders);
    }

    /**
     * Not HTML escaped.
     *
     * @return the tracker's failure reason, or null if the announce succeeded
     */
    public String getFailureReason() {
        return failure_reason;
    }

    /**
     * Interval in seconds.
     *
     * @return the re-announce interval in seconds, -1 after a failure response
     */
    public int getInterval() {
        return interval;
    }

    /**
     * The tracker's reply as the values that follow an arrow - {@code " ->
     * Infohash: 1a2b3c4d * Interval: 30m * Seeds: 5 * Peers: 2"} - for a caller
     * that has named the tracker and said what happened to the announce. There is
     * no "response received" clause: the counts are the finding, and a line whose
     * only news is that something arrived tells a reader nothing.
     *
     * <p>The peers are counted, not listed - a tracker hands back tens of
     * destinations and the reader of an announce line wants the size of the
     * swarm. The torrent is named here rather than at the call sites so that no
     * announce line can be written without it.
     *
     * @return the arrow and the labelled values, beginning with {@code " -> "}
     * @since 0.9.72+
     */
    String logForm() {
        StringBuilder sb = new StringBuilder(" -> Infohash: ");
        sb.append(SnarkLogFormatter.infoHash(infohash));
        // The reason is the tracker's own words from a reply that reached us, so
        // the announce failed at the tracker, not on the wire.
        if (failure_reason != null) {
            return sb.append(" * Reason: ").append(failure_reason).toString();
        }
        sb.append(" * Interval: ").append(DataHelper.formatDuration(interval * 1000L));
        if (complete > 0) {sb.append(" * Seeds: ").append(complete);}
        if (incomplete > 0) {sb.append(" * Leeches: ").append(incomplete);}
        // no segment at all when the tracker handed us nobody
        if (!peers.isEmpty()) {sb.append(" * Peers: ").append(peers.size());}
        return sb.toString();
    }
}
