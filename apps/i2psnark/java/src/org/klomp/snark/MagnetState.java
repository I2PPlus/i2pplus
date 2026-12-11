package org.klomp.snark;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import net.i2p.data.DataHelper;
import net.i2p.util.RandomSource;
import org.klomp.snark.bencode.BDecoder;
import org.klomp.snark.bencode.BEValue;

/**
 * <p>Simple state for the download of the metainfo, shared between Peer and ExtensionHandler.
 *
 * <p>Nothing is synchronized here! Caller must synchronize on this for everything!
 *
 * <p>Reference: BEP 9
 *
 * @since 0.8.4 author zzz
 */
class MagnetState {
    /**
     * <p>Chunk size for magnet metadata fetches (16 KB).
     */
    public static final int CHUNK_SIZE = 16 * 1024;

    /** <p>The torrent's info hash. */
    private final byte[] infohash;
    /** <p>True once the metadata is fully fetched. */
    private boolean complete;

    /** <p>If false, nothing below is valid. */
    private boolean isInitialized;

    /** <p>Total size of the metadata, in bytes. */
    private int metaSize;
    /** <p>Number of metadata pieces. */
    private int totalChunks;

    /** <p>Bitfield for the metainfo chunks; remains null if we start out complete. */
    private BitField requested;

    /** <p>Which metadata pieces have arrived. */
    private BitField have;

    /**
     * <p>The bencoded info dictionary. For a magnet fetch in progress this is the
     * accumulator the received chunks are copied into. For a torrent that started
     * out complete it is null until a peer asks for a metadata chunk, and
     * {@link #release()} drops it again while the torrent is stopped.
     */
    private byte[] metainfoBytes;

    /** <p>Only valid when finished. */
    private MetaInfo metainfo;

    /**
     * <p>Creates a new MagnetState for the given info hash.
     *
     * @param iHash the 20-byte info hash
     * @param meta the MetaInfo if already available, or null for a new magnet download
     */
    public MagnetState(byte[] iHash, MetaInfo meta) {
        infohash = iHash;
        if (meta != null) {
            metainfo = meta;
            initialize(meta.getInfoBytesLength());
            complete = true;
        }
    }

    /**
     * <p>Initializes the magnet state with the given metadata size. Must only be called once.
     *
     * @param size the metadata size in bytes
     * @throws IllegalArgumentException if already initialized
     */
    public void initialize(int size) {
        if (isInitialized) throw new IllegalArgumentException("Already set");
        isInitialized = true;
        metaSize = size;
        totalChunks = (size + (CHUNK_SIZE - 1)) / CHUNK_SIZE;
        if (metainfo == null) {
            // fetching: allocate the accumulator the received chunks go into
            have = new BitField(totalChunks);
            requested = new BitField(totalChunks);
            metainfoBytes = new byte[metaSize];
        }
        // Already complete: the bytes are derived from the MetaInfo when a peer asks
        // for a chunk, so a torrent that never serves metadata holds no second copy
        // of the info dictionary, which costs 20 bytes of piece hash per piece.
    }

    /**
     * <p>Store the MetaInfo for a completed magnet download.
     *
     * @param meta the completed MetaInfo
     */
    public void setMetaInfo(MetaInfo meta) {
        metainfo = meta;
    }

    /**
     * <p>Returns the MetaInfo for this magnet state.
     *
     * @return the MetaInfo built from the gathered pieces
     * @throws IllegalArgumentException if not complete
     */
    public MetaInfo getMetaInfo() {
        if (!complete) throw new IllegalArgumentException("Not complete");
        return metainfo;
    }

    /**
     * <p>Returns the total metadata size in bytes.
     *
     * @return the metadata size
     * @throws IllegalArgumentException if not initialized
     */
    public int getSize() {
        if (!isInitialized) throw new IllegalArgumentException("Not initialized");
        return metaSize;
    }

    /**
     * <p>Check if the magnet state has been initialized.
     *
     * @return true if initialized, false otherwise
     */
    public boolean isInitialized() {
        return isInitialized;
    }

    /**
     * <p>Check if the magnet download is complete.
     *
     * @return true if complete, false otherwise
     */
    public boolean isComplete() {
        return complete;
    }

    /**
     * <p>The size of a specific chunk.
     *
     * @param chunk the chunk number
     * @return the size of the chunk in bytes
     */
    public int chunkSize(int chunk) {
        return Math.min(CHUNK_SIZE, metaSize - (chunk * CHUNK_SIZE));
    }

    /**
     * <p>The number of chunks remaining to be downloaded.
     *
     * @return the number of chunks remaining
     * @throws IllegalArgumentException if not initialized
     */
    public int chunksRemaining() {
        if (!isInitialized) throw new IllegalArgumentException("Not initialized");
        if (complete) return 0;
        return totalChunks - have.count();
    }

    /**
     * <p>The next chunk number to request. Uses a random selection algorithm to avoid requesting
     * the same chunks repeatedly.
     *
     * @return the next chunk number to request
     * @throws IllegalArgumentException if not initialized or complete
     */
    public int getNextRequest() {
        if (!isInitialized) throw new IllegalArgumentException("Not initialized");
        if (complete) throw new IllegalArgumentException("Complete");
        int rand = RandomSource.getInstance().nextInt(totalChunks);
        for (int i = 0; i < totalChunks; i++) {
            int chk = (i + rand) % totalChunks;
            if (!(have.get(chk) || requested.get(chk))) {
                requested.set(chk);
                return chk;
            }
        }
        // all requested - end game
        for (int i = 0; i < totalChunks; i++) {
            int chk = (i + rand) % totalChunks;
            if (!have.get(chk)) return chk;
        }
        throw new IllegalArgumentException("Complete");
    }

    /**
     * <p>The data for a specific chunk.
     *
     * @param chunk the chunk number to retrieve
     * @return the chunk data as a byte array
     * @throws IllegalArgumentException if not complete or chunk number is invalid
     */
    public synchronized byte[] getChunk(int chunk) {
        if (!complete) throw new IllegalArgumentException("Not complete");
        if (chunk < 0 || chunk >= totalChunks)
            throw new IllegalArgumentException("Bad chunk number");
        int size = chunkSize(chunk);
        byte[] rv = new byte[size];
        System.arraycopy(metainfoBytes(), chunk * CHUNK_SIZE, rv, 0, size);
        return rv;
    }

    /**
     * <p>The bencoded info dictionary the chunks are cut from, derived from the
     * MetaInfo when the cached copy is not held. The caller holds this object's
     * monitor.
     *
     * @return the bencoded info dictionary, null only while a magnet fetch is still
     *         filling the accumulator
     */
    private byte[] metainfoBytes() {
        if (metainfoBytes == null && metainfo != null) {
            metainfoBytes = metainfo.getInfoBytes();
        }
        return metainfoBytes;
    }

    /**
     * <p>Drop the cached copy of the bencoded info dictionary, leaving the accumulator
     * of a magnet fetch that is still in progress alone. A stopped torrent keeps
     * this object alive, and for a large torrent the copy is 20 bytes of piece hash
     * per piece; {@link #getChunk} rebuilds it from the MetaInfo when a peer asks
     * for a chunk again.
     *
     * @since 0.9.72+
     */
    public synchronized void release() {
        if (metainfo != null) {
            metainfoBytes = null;
        }
    }

    /**
     * <p>Save a chunk of data to the magnet state.
     *
     * @param chunk the chunk number to save
     * @param data the byte array containing the chunk data
     * @param off the offset in the data array where the chunk starts
     * @param length the byte count to copy, which must equal the chunk size in a complete file
     * @return true if this was the last piece, false otherwise
     * @throws IllegalArgumentException if not initialized, chunk number is invalid, or length is
     *                                  incorrect
     * @see #buildMetaInfo()
     */
    public boolean saveChunk(int chunk, byte[] data, int off, int length) {
        if (!isInitialized) throw new IllegalArgumentException("Not initialized");
        if (chunk < 0 || chunk >= totalChunks)
            throw new IllegalArgumentException("bad chunk number");
        if (have.get(chunk)) return false; // shouldn't happen if synced
        int size = chunkSize(chunk);
        if (size != length) throw new IllegalArgumentException("Bad chunk length");
        System.arraycopy(data, off, metainfoBytes, chunk * CHUNK_SIZE, size);
        have.set(chunk);
        // deliberately NOT building the MetaInfo here: the caller holds this
        // object's monitor, and bdecoding plus hashing up to MAX_METADATA_SIZE
        // bytes under it stalls every other peer fetching metadata for the
        // same torrent. The caller calls buildMetaInfo() after releasing it.
        return have.complete();
    }

    /**
     * <p>Builds a MetaInfo from the collected metadata bytes and marks this
     * state complete. Call after {@link #saveChunk} returns true, outside
     * the monitor used for the chunk copies.
     *
     * <p>Verifies the info hash matches. metainfoBytes is fully written once
     * the last chunk lands, so reading it outside the monitor is safe.
     *
     * @return the built MetaInfo
     * @throws IOException if the info hash doesn't match or data is corrupt
     * @throws Exception if there's an error parsing the metadata
     * @throws StackOverflowError if the bencoded metadata is nested too deeply
     *                            for the decoder
     * @since 0.9.72+ public (was a private helper of saveChunk)
     */
    public MetaInfo buildMetaInfo() throws Throwable {
        // top map has nothing in it but the info map (no announce)
        Map<String, BEValue> map = new HashMap<>();
        InputStream is = new ByteArrayInputStream(metainfoBytes);
        BDecoder dec = new BDecoder(is, metainfoBytes.length);
        BEValue bev = dec.bdecodeMap();
        map.put("info", bev);
        MetaInfo newmeta = new MetaInfo(map);
        if (!DataHelper.eq(newmeta.getInfoHash(), infohash)) {
            // Disaster. Start over. ExtensionHandler will catch
            // the IOE and disconnect the peer, hopefully we will
            // find a new peer.
            // TODO: Count fails and give up eventually
            synchronized (this) {
                have = new BitField(totalChunks);
                requested = new BitField(totalChunks);
            }
            throw new IOException("Info hash mismatch");
        }
        synchronized (this) {
            metainfo = newmeta;
            complete = true;
        }
        return newmeta;
    }
}
