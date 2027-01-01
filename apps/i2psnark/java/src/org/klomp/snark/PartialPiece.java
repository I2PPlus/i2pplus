package org.klomp.snark;

import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.Objects;
import net.i2p.I2PAppContext;
import net.i2p.crypto.SHA1;
import net.i2p.data.ByteArray;
import net.i2p.util.Log;
import net.i2p.util.SecureFile;

/**
 * <p>
 * Represents a piece of a torrent being downloaded, storing partial data either on the heap or in a
 * temporary file if the piece is large.
 *
 * <p>Handles out-of-order chunk reception and manages a BitField tracking received chunks.
 * Implements Comparable for prioritization by piece number and completeness.
 *
 * <p>Usage Notes: - Not thread-safe except for synchronized public methods. - Used extensively by
 * {@link PeerCoordinator} and PeerState for request management.
 *
 * <p>A piece may be fetched by several peers at once, in which case they share one PartialPiece and
 * each is handed a different run of sub-blocks: {@link #getRequest} skips, and then marks, the
 * sub-blocks already claimed by another peer, so the peers fill complementary parts of the piece
 * instead of each pulling a duplicate copy of the whole thing. A shared piece is registered in
 * {@link PeerCoordinator}, which owns it; the peers holding requests for it hold non-owning
 * references, so {@link #release()} does nothing while it is shared and only the coordinator can
 * free it. See {@link PartialPiece#setShared}.
 *
 * @since 0.8.2
 */
class PartialPiece implements Comparable<PartialPiece> {

    /** <p>The piece being filled in. */
    private final Piece piece;
    /** <p>In-memory storage if the piece is small. */
    private final byte[] bs; // in-memory storage if piece is small
    /** <p>Length of the piece in bytes. */
    private final int pclen; // piece length in bytes
    /** <p>Directory for the temp file of a large piece. */
    private final File tempDir;
    /** <p>BEP 47: to recognize padding-only chunks and skip requesting them; may be null. */
    private final MetaInfo _meta;
    /** <p>BEP 47: per-piece padding sub-block mask, lazily computed; null until first use. */
    private volatile BitField _paddingMask;

    /** <p>The temp file holding the piece data. */
    private File tempfile;
    /** <p>File the piece data is written through. */
    private RandomAccessFile raf;

    /** <p>Which chunks have arrived so far. */
    private final BitField bitfield;

    /**
     * <p>Which chunks some peer has asked for and has not delivered yet. Kept alongside
     * bitfield so a second peer working on the same piece is handed a different run of
     * sub-blocks than the first is already pulling. Cleared when the bytes arrive, and
     * when a request is dropped without being satisfied.
     */
    private final BitField _requested;

    /**
     * <p>True while this piece is registered as being downloaded, which makes it shared:
     * the peers pulling blocks of it hold non-owning references and cannot free it.
     * Only the coordinator, which owns the registration, frees a shared piece.
     */
    private volatile boolean _shared;

    /** <p>Offset of the next expected chunk start, in bytes from the piece start. */
    private int off;

    /**
     * <p>BEP 47: sub-block granularity for requests that straddle padding files. A request is a run
     * of consecutive real sub-blocks capped at PARTSIZE, so at most SUB_PARTSIZE bytes of padding
     * are ever requested per boundary. A power of two, so it is the same class of block size as
     * the short tail block every client accepts.
     *
     * <p>Deliberately read once, unlike the chunk size the block buffers are pooled for: the
     * bitfields below are sized and indexed by this, so a chunk size changed on the console
     * mid-download leaves a running piece's sub-blocks where they are, rather than putting the
     * offsets out of step with the bitfields.
     *
     * <p>Next logical step: request the exact real sub-range of a straddling sub-block instead of
     * the whole sub-block, eliminating the remaining pad waste entirely. Risk: arbitrary
     * (non power-of-two) block sizes are rejected by a few strict peers; reward: up to
     * ~2K average pad
     * bytes per boundary, tens of MB on pad-heavy torrents. Would require a per-peer fallback to
     * sub-block requests.
     *
     * <p>Not private so a caller sizing a request cap can round it to a whole number of these.
     */
    static final int SUB_PARTSIZE = PeerState.PARTSIZE / 4;

    /** <p>Largest piece kept in memory by default. */
    private static final int MAX_IN_MEM = 1024 * 1024;

    /**
     * <p>The log for this class, held once because the class logs from static
     * methods with no instance to carry one.
     */
    private static final Log _log =
            I2PAppContext.getGlobalContext().logManager().getLog(PartialPiece.class);

    /**
     * <p>Threshold below which pieces are kept in memory rather than a
     * temp file. Reduced when a piece allocation runs the process out of memory, so the
     * pieces after it go to disk instead of failing the same way; see the constructor.
     * <p>
     * Lowered only through {@link #shrinkInMemCap()}, which holds a monitor while it
     * reads and halves it, because the ceiling is one process-wide number and several
     * torrents can fail over the same oversized piece at once.
     */
    private static volatile int maxInMem = MAX_IN_MEM;

    /**
     * <p>Halve the in-memory ceiling after an allocation of this size failed,
     * stopping at one partial-piece buffer so pieces still go to a temp file
     * rather than to a zero-length array.
     * <p>
     * The monitor is what makes the read-modify-write safe: several torrents
     * can run out of memory over the same oversized piece at the same moment,
     * and unguarded each would halve a value another had already lowered, so N
     * failures might lower the ceiling once and the pieces after them would
     * attempt the allocation that just failed. The lock is taken only on the
     * failure path, never while a piece is allocated. Package-visible so a test
     * can drive it from several threads without a running torrent.
     *
     * @since 0.9.72+
     */
    static synchronized void shrinkInMemCap() {
        if (maxInMem > PeerState.PARTSIZE) {
            maxInMem /= 2;
        }
    }

    /**
     * <p>A PartialPiece for the given piece with the specified length. If piece length exceeds
     * threshold or memory is constrained, stores on disk.
     *
     * @param piece The Piece identifier object
     * @param len Length of this piece in bytes (must match piece length)
     * @param tempDir Directory for temporary file storage if needed
     */
    public PartialPiece(Piece piece, int len, File tempDir) {
        this(piece, len, tempDir, null);
    }

    /**
     * <p>A PartialPiece for the given piece with the specified length. If piece length exceeds
     * threshold or memory is constrained, stores on disk.
     *
     * @param piece The Piece identifier object
     * @param len Length of this piece in bytes (must match piece length)
     * @param tempDir Directory for temporary file storage if needed
     * @param meta the torrent meta info, for skipping BEP 47 padding-only chunks, or null
     * @since 0.9.71+
     */
    public PartialPiece(Piece piece, int len, File tempDir, MetaInfo meta) {
        this.piece = Objects.requireNonNull(piece);
        this.pclen = len;
        this.tempDir = tempDir;
        this._meta = meta;
        this.bitfield = new BitField((len + SUB_PARTSIZE - 1) / SUB_PARTSIZE);
        this._requested = new BitField(this.bitfield.size());

        byte[] tempBs = null;
        try {
            // the live threshold, not the default: once a piece of this size has run the
            // process out of memory, the pieces after it go to a temp file instead of
            // trying the same allocation and failing the same way
            if (len <= maxInMem) {
                try {
                    tempBs = new byte[len];
                } catch (OutOfMemoryError oom) {
                    shrinkInMemCap();
                    _log.logAlways(Log.WARN,
                                   "OOM creating new partial piece -> RAM cache reduced to " +
                                   maxInMem / 1024 + "KB");
                    // fall through to use temp file
                }
            }
            // else use temp file (tempBs stays null)
        } finally {
            // Final single assignment
            this.bs = tempBs;
        }
    }

    /**
     * <p>Creates the temporary file and opens a RandomAccessFile. Synchronized for safe concurrent
     * use.
     *
     * @throws IOException if file creation or opening fails
     * @since 0.9.1
     */
    private synchronized void createTemp() throws IOException {
        tempfile = SecureFile.createTempFile("piece_" + piece.getId() + '_', null, tempDir);
        raf = new RandomAccessFile(tempfile, "rw");
        // Pad sub-blocks are marked received without ever being written, so a piece whose last
        // real sub-block ends early (pad suffix) would otherwise leave the temp file shorter
        // than the piece and readFully() in getHash()/write() would throw EOFException.
        raf.setLength(pclen);
    }

    /**
     * <p>
     * Creates a Request object for the next missing chunk in this piece. Returns null if the entire
     * piece is complete. Chunks lying entirely within BEP 47 padding files are marked as received
     * (their data is all zeros) and never requested.
     *
     * @return the next Request for downloading or null if complete
     * @since 0.9.1
     */
    public synchronized Request getRequest() {
        return getRequest(0);
    }

    /**
     * <p>Creates a Request object for the next missing chunk at or after the given offset,
     * skipping the chunks another peer has already been asked for, and marks the chunks it
     * hands out as requested so no second peer is given the same bytes. Chunks lying
     * entirely within BEP 47 padding files are marked as received (their data is all zeros)
     * and never requested. A request is a run of consecutive real sub-blocks capped at
     * PARTSIZE, so a chunk straddling a padding file is fetched at sub-block granularity,
     * wasting at most SUB_PARTSIZE bytes of padding.
     *
     * @param minOffset byte offset to start scanning at, rounded up to a sub-block boundary; the
     *                  caller advances it past the last request, so in-flight chunks are not
     *                  re-requested - callers pass 0 or off + len, both already sub-block aligned
     * @return the next Request for downloading or null if every chunk is present or claimed
     */
    public synchronized Request getRequest(int minOffset) {
        return getRequest(minOffset, PeerState.PARTSIZE);
    }

    /**
     * <p>As {@link #getRequest(int)}, but merging the run of sub-blocks up to a caller-given cap
     * instead of the configured chunk size, so a peer that supports the BEP 6 large-block
     * allowance can be asked for more than one chunk at a time.
     *
     * @param minOffset byte offset to start scanning at, rounded up to a sub-block boundary
     * @param maxSize the most bytes to hand out in one request, at least one sub-block
     * @return the next Request for downloading or null if every chunk is present or claimed
     * @since 0.9.72+
     */
    public synchronized Request getRequest(int minOffset, int maxSize) {
        int sz = bitfield.size();
        int s = (minOffset + SUB_PARTSIZE - 1) / SUB_PARTSIZE;
        for (; s < sz; s++) {
            if (bitfield.get(s) || _requested.get(s)) {
                continue;
            }
            if (isPaddingSubBlock(s)) {
                markSubBlock(s);
                continue;
            }
            int offset = s * SUB_PARTSIZE;
            int len = SUB_PARTSIZE;
            int s2 = s + 1;
            // merge consecutive real sub-blocks up to the cap for this peer
            while (len < maxSize
                    && s2 < sz
                    && !bitfield.get(s2)
                    && !_requested.get(s2)
                    && !isPaddingSubBlock(s2)) {
                len += SUB_PARTSIZE;
                s2++;
            }
            for (int i = s; i < s2; i++) {
                _requested.set(i);
            }
            return new Request(this, offset, Math.min(len, pclen - offset));
        }
        return null;
    }

    /**
     * <p>Stops claiming the chunks of the given range, so they can be requested again by
     * this or another peer. Called when a request is dropped without being satisfied:
     * cancelled, or left behind by a peer that went away.
     *
     * @param offset byte offset of the range, rounded down to a sub-block boundary
     * @param len length of the range in bytes
     * @since 0.9.72+
     */
    public synchronized void clearRequested(int offset, int len) {
        int s = offset / SUB_PARTSIZE;
        int end = Math.min(_requested.size(), (offset + len + SUB_PARTSIZE - 1) / SUB_PARTSIZE);
        for (int i = s; i < end; i++) {
            _requested.clear(i);
        }
    }

    /**
     * <p>Stops claiming every chunk of this piece, used when the piece changes hands and the
     * new holder starts its scan from the beginning.
     *
     * @since 0.9.72+
     */
    public synchronized void clearAllRequested() {
        for (int i = 0, sz = _requested.size(); i < sz; i++) {
            _requested.clear(i);
        }
    }

    /**
     * <p>True if no peer holds a claim on any chunk of this piece, that is, every chunk
     * still missing is unclaimed and can be fetched by whoever asks.
     *
     * @return true if nothing is outstanding
     * @since 0.9.72+
     */
    public synchronized boolean isFullyClaimed() {
        for (int i = 0, sz = _requested.size(); i < sz; i++) {
            if (!bitfield.get(i) && !_requested.get(i)) {
                return false;
            }
        }
        return true;
    }


    /**
     * <p>Marks a sub-block as received without any data, for BEP 47 padding-only sub-blocks whose
     * bytes are all zeros. The in-memory buffer stays zero-filled, so the piece hashes correctly
     * once the remaining sub-blocks arrive. Does not advance the sequential offset; the caller's
     * scan does that.
     *
     * @param subBlock zero-based sub-block index
     * @since 0.9.71+
     */
    public synchronized void markSubBlock(int subBlock) {
        piece.setActive();
        if (!bitfield.get(subBlock)) {
            bitfield.set(subBlock);
        }
        _requested.clear(subBlock);
    }

    /**
     * <p>True if the sub-block lies entirely within BEP 47 padding files. The padding layout of a
     * piece never changes, so the sub-block mask is computed once on first use.
     *
     * @param subBlock zero-based sub-block index
     * @return true if the whole sub-block falls inside the padded range of the
     *         file, false if it carries real data
     */
    synchronized boolean isPaddingSubBlock(int subBlock) {
        if (_meta == null) {
            return false;
        }
        BitField mask = _paddingMask;
        if (mask == null) {
            mask = new BitField(bitfield.size());
            // every piece except the last is full length, so the piece start is id * full piece length
            long pieceStart = (long) piece.getId() * _meta.getPieceLength(0);
            int sz = bitfield.size();
            for (int i = 0; i < sz; i++) {
                int offset = i * SUB_PARTSIZE;
                int len = Math.min(pclen - offset, SUB_PARTSIZE);
                if (_meta.isRangePadding(pieceStart + offset, len)) {
                    mask.set(i);
                }
            }
            _paddingMask = mask;
        }
        return mask.get(subBlock);
    }

    /**
     * <p>Returns the piece number.
     *
     * @return piece number identifier
     */
    public int getPiece() {
        return piece.getId();
    }

    /**
     * <p>Returns the length of the piece in bytes.
     *
     * @return the piece length; the last piece of a torrent may be shorter
     * @since 0.9.1
     */
    public int getLength() {
        return pclen;
    }

    /**
     * <p>Checks if the entire piece has been downloaded.
     *
     * @return true if complete, else false
     * @since 0.9.62
     */
    public synchronized boolean isComplete() {
        return bitfield.complete();
    }

    /**
     * <p>Checks if any chunks of this piece have been downloaded.
     *
     * @return true if any data present, false if none
     * @since 0.9.63
     */
    public synchronized boolean hasData() {
        return bitfield.count() > 0;
    }

    /**
     * <p>Checks if the given sub-block index has been downloaded.
     *
     * @param subBlock zero-based sub-block index
     * @return true if sub-block downloaded, false otherwise
     * @since 0.9.63
     */
    public synchronized boolean hasSubBlock(int subBlock) {
        return bitfield.get(subBlock);
    }

    /**
     * <p>
     * Returns the total number of bytes downloaded in this piece, accurately accounting for holes.
     *
     * @return number of bytes downloaded
     * @since 0.9.63
     */
    public synchronized int getDownloaded() {
        if (bitfield.complete()) return pclen;

        int count = bitfield.count();
        int downloaded = count * SUB_PARTSIZE;
        int remainder = pclen % SUB_PARTSIZE;
        // the short tail is the LAST sub-block, index size-1, not count-1
        // (count is how many are set, which differs whenever pieces arrive
        // out of order or the tail itself is missing)
        int last = bitfield.size() - 1;
        if (remainder != 0 && last >= 0 && bitfield.get(last)) {
            downloaded -= SUB_PARTSIZE - remainder;
        }
        return downloaded;
    }

    /**
     * <p>Computes and returns the SHA1 hash of the complete piece data. Caller must ensure piece
     * completeness and synchronize before calling.
     *
     * @return the 20 byte SHA1 of the piece data
     * @throws IOException if data is incomplete or read fails
     * @since 0.9.1
     */
    public byte[] getHash() throws IOException {
        MessageDigest sha1 = SHA1.getInstance();
        if (bs != null) {
            sha1.update(bs);
        } else {
            int read = 0;
            // the pool is found by the chunk size in use now, held here so the release matches
            int bufsize = PeerState.PARTSIZE;
            int buflen = Math.min(pclen, bufsize);
            ByteArray ba = (buflen == bufsize) ? PeerState.blockCache(bufsize).acquire() : null;
            try {
                byte[] buf = (ba != null) ? ba.getData() : new byte[buflen];
                synchronized (this) {
                    if (raf == null) throw new IOException("File not created");
                    raf.seek(0);
                    while (read < pclen) {
                        int toRead = Math.min(buf.length, pclen - read);
                        raf.readFully(buf, 0, toRead);
                        read += toRead;
                        sha1.update(buf, 0, toRead);
                    }
                }
                if (read < pclen) throw new IOException("Incomplete piece data");
            } finally {
                if (ba != null) PeerState.blockCache(bufsize).release(ba, false);
            }
        }
        return sha1.digest();
    }

    /**
     * <p>Reads data from the input stream into this piece starting at offset. Marks chunks as
     * downloaded in the bitfield. Handles out-of-order chunks by logging warnings.
     *
     * @param din input stream to read from
     * @param offset offset to read into the piece (must be multiple of chunk size)
     * @param len length of data to read
     * @param bwl bandwidth listener to report downloaded bytes
     * @throws IOException on I/O errors or incorrect offset
     * @since 0.9.1
     */
    public void read(DataInputStream din, int offset, int len, BandwidthListener bwl)
            throws IOException {
        if (offset % SUB_PARTSIZE != 0) throw new IOException("Bad offset " + offset);
        int subBlock = offset / SUB_PARTSIZE;

        if (bs != null) {
            // Read directly into the memory buffer
            int bytesRead = 0;
            while (bytesRead < len) {
                int n = din.read(bs, offset + bytesRead, len - bytesRead);
                if (n < 0) throw new EOFException();
                bytesRead += n;
                bwl.downloaded(n);
            }
            synchronized (this) {
                handleChunkReception(subBlock, offset, len);
            }
        } else {
            // Use temporary file
            ByteArray ba = null;
            // The pool is found by the chunk size in use now, held here so the release
            // matches. A chunk that is not that size gets its own array, since a buffer
            // of another size cannot go back to this pool.
            int bufsize = PeerState.PARTSIZE;
            try {
                byte[] tmp;
                if (len == bufsize) {
                    ba = PeerState.blockCache(bufsize).acquire();
                    tmp = ba.getData();
                } else {
                    tmp = new byte[len];
                }
                int bytesRead = 0;
                while (bytesRead < len) {
                    int n = din.read(tmp, bytesRead, len - bytesRead);
                    if (n < 0) throw new EOFException();
                    bytesRead += n;
                    bwl.downloaded(n);
                }
                synchronized (this) {
                    if (raf == null) createTemp();
                    raf.seek(offset);
                    raf.write(tmp);
                    handleChunkReception(subBlock, offset, len);
                }
            } finally {
                if (ba != null) {
                    PeerState.blockCache(bufsize).release(ba, false);
                }
            }
        }
    }

    /**
     * <p>Handles updating the bitfield and offset when a chunk is received. Logs warnings if
     * out-of-order chunks or holes are detected. Caller must synchronize before calling.
     *
     * @param subBlock first sub-block index received (may span several)
     * @param offset byte offset in the piece corresponding to the sub-block
     * @param len length of data in bytes
     */
    private void handleChunkReception(int subBlock, int offset, int len) {
        piece.setActive();
        int end = (offset + len + SUB_PARTSIZE - 1) / SUB_PARTSIZE;
        for (int i = subBlock; i < end; i++) {
            if (bitfield.get(i)) {
                debug("Sub-block " + i + " of piece " + piece.getId()
                      + " arrived twice -> Kept the copy already held");
            } else {
                bitfield.set(i);
            }
            // the claim on these bytes is paid for, whoever made it
            _requested.clear(i);
        }
        if (this.off == offset) {
            this.off += len;
            // Advance offset if holes filled
            int sz = bitfield.size();
            for (int i = subBlock + 1; i < sz; i++) {
                if (!bitfield.get(i)) break;
                // log only the first contiguous fill - the rest follow by
                // definition and the per-sub-block lines are pure spam
                if (i == subBlock + 1)
                    debug("Holes filled in for piece " + piece.getId()
                          + " -> Now holding sub-blocks " + subBlock + " through " + i);
                if (i == sz - 1) off = pclen;
                else off += SUB_PARTSIZE;
            }
        }
        // no log line for a block that lands away from the current offset - with
        // several requests in flight that is the normal arrival order, not an
        // anomaly, and it fired for some 3,000 blocks a day for no finding
    }

    /**
     * <p>
     * Writes piece data from the given offset and length to the output. Caller must synchronize on
     * the output stream and piece for thread safety.
     *
     * @param out destination output to write data to
     * @param offset offset in this piece to start writing from
     * @param len length of data to write
     * @throws IOException on I/O failure
     * @since 0.9.1
     */
    public void write(DataOutput out, int offset, int len) throws IOException {
        if (bs != null) {
            out.write(bs, offset, len);
        } else {
            int read = 0;
            // the pool is found by the chunk size in use now, held here so the release matches
            int bufsize = PeerState.PARTSIZE;
            int buflen = Math.min(len, bufsize);
            ByteArray ba = (buflen == bufsize) ? PeerState.blockCache(bufsize).acquire() : null;
            try {
                byte[] buf = (ba != null) ? ba.getData() : new byte[buflen];
                synchronized (this) {
                    if (raf == null) throw new IOException("Piece data not available");
                    raf.seek(offset);
                    while (read < len) {
                        int rd = Math.min(buf.length, len - read);
                        raf.readFully(buf, 0, rd);
                        out.write(buf, 0, rd);
                        read += rd;
                    }
                }
            } finally {
                if (ba != null) PeerState.blockCache(bufsize).release(ba, false);
            }
        }
    }

    /**
     * <p>Releases temporary file and resources associated with this piece. Safe to call multiple
     * times. Does nothing while the piece is shared, see {@link #setShared(boolean)}.
     *
     * @since 0.9.1
     */
    public void release() {
        if (_shared) {
            return;
        }
        if (bs == null) {
            synchronized (this) {
                if (raf != null) {
                    try {
                        raf.close();
                    } catch (IOException ignored) { /* ignored */ }
                    tempfile.delete();
                    raf = null;
                }
            }
        }
    }

    /**
     * <p>Marks this piece as registered in {@link PeerCoordinator} as being downloaded, which
     * makes it shared: the peers pulling its blocks hold non-owning references to it and
     * their {@link #release()} is a no-op. Set before the piece is handed to a second peer
     * and cleared by the coordinator just before it frees the piece or hands sole ownership
     * back to a single holder, so the piece is never freed while another peer is still
     * reading or writing it.
     *
     * @param shared true to make the coordinator the sole owner
     * @since 0.9.72+
     */
    void setShared(boolean shared) {
        _shared = shared;
    }

    /**
     * <p>True while the coordinator owns this piece and release() is a no-op.
     *
     * @return true if shared
     * @since 0.9.72+
     */
    boolean isShared() {
        return _shared;
    }

    /**
     * <p>Compares this piece with another by piece number, highest priority first, then by highest
     * downloaded first.
     *
     * @param other the other PartialPiece to compare to
     * @return negative if this piece has higher priority, positive if lower, zero if equal
     */
    @Override
    public int compareTo(PartialPiece other) {
        int diff = this.piece.compareTo(other.piece);
        if (diff != 0) return diff;
        // Reverse order by downloaded bytes (more downloaded prioritized)
        return Integer.compare(other.getDownloaded(), this.getDownloaded());
    }

    @Override
    public int hashCode() {
        return 7777 * piece.getId();
    }

    /**
     * <p>Equality based on piece ID only.
     *
     * @param o Object to compare
     * @return true if representing the same piece ID, else false
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PartialPiece)) return false;
        PartialPiece other = (PartialPiece) o;
        return this.piece.getId() == other.piece.getId();
    }

    @Override
    public String toString() {
        return "Partial(" + piece.getId() + ',' + off + ',' + getDownloaded() + ',' + pclen + ')';
    }

    /**
     * <p>Logs a warning message for this class.
     *
     * @param s warning message string
     * @since 0.9.62
     */
    public static void warn(String s) {
        if (_log.shouldWarn())
            _log.warn(s);
    }

    /**
     * <p>Logs a debug message for this class.
     *
     * @param s debug message string
     * @since 0.9.71+
     */
    public static void debug(String s) {
        if (_log.shouldDebug())
            _log.debug(s);
    }

    /**
     * <p>Logs an info message for this class.
     *
     * @param s info message string
     * @since 0.9.68+
     */
    public static void info(String s) {
        if (_log.shouldInfo())
            _log.info(s);
    }
}
