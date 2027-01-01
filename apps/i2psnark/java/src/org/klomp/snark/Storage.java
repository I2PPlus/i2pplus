/* Storage - Class used to store and retrieve pieces.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import gnu.getopt.Getopt;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.StringTokenizer;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.crypto.SHA1;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.util.FileUtil;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.SecureFile;
import net.i2p.util.SystemVersion;
import net.i2p.util.ThreadNames;

/**
 * <p>Storage manages torrent data files on disk for I2PSnark.
 *
 * <p>This class handles all aspects of storing and retrieving torrent pieces:
 * <ul>
 * <li>Creating and managing files/directories for torrent data</li>
 * <li>Reading and writing piece data to disk</li>
 * <li>Tracking downloaded pieces via {@link BitField}</li>
 * <li>Validating downloaded pieces against piece hashes</li>
 * <li>File pre-allocation for sparse file support</li>
 * <li>Priority-based file selection for partial downloads</li>
 * <li>File checking and rechecking for data integrity</li>
 * </ul>
 *
 * <p>Storage implements Closeable and should be properly closed after use.
 * The storage must be checked via {@link #check} before reading or writing pieces.
 *
 * <p>Thread safety: This class uses synchronized methods and concurrent collections
 * for thread-safe access to file handles and metadata.
 *
 * @see MetaInfo
 * @see BitField
 * @see StorageListener
 */
public class Storage implements Closeable {
    /** <p>The torrent's metadata. */
    private final MetaInfo metainfo;
    /** <p>The torrent's files, in piece order. */
    private final List<TorrentFile> _torrentFiles;
    /** <p>Directory the torrent's files live under. */
    private final File _base;
    /** <p>Notified of progress and errors. */
    private final StorageListener listener;
    /** <p>The webapp's configuration helper. */
    private final I2PSnarkUtil _util;
    /** <p>Logger for file and piece operations. */
    private static final Log _log = new Log(Storage.class);

    /** <p>Which pieces are verified as present. */
    private /* FIXME final FIXME */ BitField bitfield; // BitField to represent the pieces
    /**
     * <p>Guards every read-modify-write of {@link #bitfield} and {@link #needed}.
     * The bitfield reference itself is swapped by the recheck path, so
     * synchronizing on the bitfield object (the old "bogus synch") let a
     * putPiece and a recheck lock different objects and lose set-bits or
     * corrupt the needed count.
     *
     * @since 0.9.72+
     */
    private final Object _bitfieldLock = new Object();
    /** <p>Pieces still missing from the torrent. */
    private int needed; // Number of pieces needed
    /** <p>Whether files may be opened read-only. */
    private boolean _probablyComplete; // use this to decide whether to open files RO

    /** <p>Piece size in bytes. */
    private final int piece_size;
    /** <p>Number of pieces in the torrent. */
    private final int pieces;
    /** <p>Total bytes across all files. */
    private final long total_length;
    /** <p>Whether the torrent's file names are kept as-is. */
    private final boolean _preserveFileNames;
    /** <p>Whether the verified-piece state changed since saving. */
    private boolean changed;
    /** <p>Whether a hash check is running. */
    private volatile boolean _isChecking;
    /** <p>Files whose allocation is in progress. */
    private final AtomicInteger _allocateCount = new AtomicInteger();
    /** <p>Pieces verified by the running hash check. */
    private final AtomicInteger _checkProgress = new AtomicInteger();
    /** <p>When storage was last read or written. */
    private final AtomicLong _activity = new AtomicLong();
    /** <p>File names excluded from the download. */
    private List<String> _filesExcluded = new ArrayList<>();
    /** <p>Files or folders that exist but could not be read (e.g. permissions). */
    private List<String> _unreadableFiles = new ArrayList<>();

    /**
     * <p>Directory where incomplete files are written while downloading, when the
     * {@code i2psnark.tempDir} property is configured. Files are moved to the
     * data directory only when complete. Null when the feature is disabled.
     */
    private final File _stagingBase;

    /**
     * <p>Files currently being copied from the staging directory to the data
     * directory, to prevent concurrent duplicate copies (putPiece may be
     * called concurrently).
     */
    private final Set<TorrentFile> _copying = Collections.newSetFromMap(new ConcurrentHashMap<>());

    /**
     * <p>Runs the staging copies, bounded, so a torrent with many files completing
     * at once queues them instead of starting a thread per file. Null when the
     * staging feature is disabled, which includes every torrent created for
     * seeding, since those are written straight to the data directory. Shut down
     * by {@link #close()}.
     */
    private final ExecutorService _copyExecutor;

    /**
     * <p>Copy buffer, one per copy-pool thread, so a torrent with many files
     * completing allocates a buffer per thread rather than per file.
     */
    private static final ThreadLocal<byte[]> _copyBuf = new ThreadLocal<>();

    /** <p>BEP 47 directory holding synthetic padding files; skipped when walking a source dir. */
    static final String PAD_DIR = ".pad";

    /**
     * <p>Maximum permitted piece size.
     * Torrents with pieces larger than this will be rejected.
     */
    public static final int MAX_PIECE_SIZE = 64 * 1024 * 1024;

    /** <p>The maximum number of pieces allowed in a single torrent. */
    public static final int MAX_PIECES = 64 * 1024;

    /** <p>Maximum total torrent size (MAX_PIECE_SIZE * MAX_PIECES). */
    public static final long MAX_TOTAL_SIZE = MAX_PIECE_SIZE * (long) MAX_PIECES;

    /** <p>Priority value indicating a file should be skipped during download. */
    public static final int PRIORITY_SKIP = -9;

    /** <p>Default priority value for files. */
    public static final int PRIORITY_NORMAL = 0;

    /** <p>Cached sanitized file names. */
    private static final Map<String, String> _filterNameCache =
            new ConcurrentHashMap<>();

    /** <p>True when running on Windows. */
    private static final boolean _isWindows = SystemVersion.isWindows();
    /** <p>True when running on ARM. */
    private static final boolean _isARM = SystemVersion.isARM();

    /**
     * <p>Kernel record of this process's mounts, one per line, each naming the block device
     * behind it as <code>major:minor</code>.
     *
     * @since 0.9.72+
     */
    static final String MOUNTINFO = "/proc/self/mountinfo";

    /**
     * <p>Sysfs directory a block device's attributes live under, suffixed with its
     * <code>major:minor</code> number. The rotational flag is under
     * <code>queue/rotational</code>, or one level up for a partition, which has no queue of
     * its own.
     *
     * @since 0.9.72+
     */
    static final String SYS_BLOCK = "/sys/dev/block/";

    /** <p>A block device number, as the mount table and sysfs name one. */
    private static final Pattern _devNumber = Pattern.compile("\\d+:\\d+");

    /** <p>Cap on the buffer used for piece verification during a full recheck; checking never
     * allocates a whole piece-sized buffer (piece_size can be 64MB+ on large-piece torrents). */
    private static final int VERIFY_BUFSIZE = 256 * 1024;

    /** <p>Number of worker threads that verify pieces in parallel during a full recheck;
     * scaled to the CPU count, at least 4. Override with the i2psnark.verifyThreads property. */
    private static final int DEFAULT_VERIFY_THREADS = Math.max(SystemVersion.getCores() / 4, 4);

    /**
     * <p>
     * Cap on simultaneous storage checks across all torrents; prevents a disk I/O storm when many
     * torrents start or are rechecked at the same time. Override with the
     * i2psnark.maxConcurrentChecks property (read once at class load; restart to change).
     */
    private static final int MAX_CONCURRENT_CHECKS = Math.max(1,
            I2PAppContext.getGlobalContext().getProperty("i2psnark.maxConcurrentChecks", 4));

    /** <p>Limits how many torrents hash-check at once. */
    private static final Semaphore _checkSemaphore = new Semaphore(MAX_CONCURRENT_CHECKS, true);

    /** <p>The default piece size for new torrents. */
    private static final int DEFAULT_PIECE_SIZE = 256 * 1024;

    /** <p>Number of attempts to copy a completed file out of the staging directory. */
    private static final int MAX_COPY_RETRIES = 5;

    /**
     * <p>Ceiling on how many files one torrent copies out of the staging directory
     * at once. A many-file torrent finishing used to start one thread per file,
     * and they all competed for the same disk, so the torrent stalled at the
     * point it should have been finishing fastest.
     */
    private static final int MAX_COPY_THREADS = 3;

    /** <p>Delay in milliseconds between copy attempts. */
    private static final long COPY_RETRY_DELAY = 30 * 1000;

    /**
     * <p>Creates a new storage based on the supplied MetaInfo.
     *
     * <p>Does not check storage. Caller MUST call {@link #check()}, which will try to create and/or check
     * all needed files in the MetaInfo.
     *
     * @param util the wrapper for general configuration and torrent filtering
     * @param baseFile the torrent data file or dir
     * @param metainfo the parsed metainfo describing the torrent's pieces and files
     * @param listener notified of storage events such as completion, may be null
     * @param preserveFileNames if true, do not remap names to a 'safe' charset
     */
    public Storage(
            I2PSnarkUtil util,
            File baseFile,
            MetaInfo metainfo,
            StorageListener listener,
            boolean preserveFileNames) {
        _util = util;
        _base = baseFile;
        this.metainfo = metainfo;
        this.listener = listener;
        needed = metainfo.getPieces();
        bitfield = new BitField(needed);
        piece_size = metainfo.getPieceLength(0);
        pieces = needed;
        total_length = metainfo.getTotalLength();
        List<List<String>> files = metainfo.getFiles();
        int sz = files != null ? files.size() : 1;
        _torrentFiles = new ArrayList<>(sz);
        _preserveFileNames = preserveFileNames;
        _stagingBase = getStagingBase(_util.getTempDirProp(), getBaseName(), metainfo);
        _copyExecutor = _stagingBase == null ? null : newCopyExecutor(copyThreads(sz));
    }

    /**
     * <p>
     * Creates a storage from the existing file or directory. Creates an in-memory metainfo but does
     * not save it to a file, caller must do that.
     *
     * <p>Creates the metainfo, this may take a LONG time. BLOCKING.
     *
     * @param util the wrapper for general configuration and torrent filtering
     * @param baseFile the torrent data file or dir
     * @param announce the announce URL to record in the metainfo, may be null
     * @param announce_list additional announce URLs, may be null
     * @param created_by the metainfo's "created by" string, may be null
     * @param privateTorrent if true, set the metainfo private flag
     * @param listener notified of storage events such as completion, may be null
     * @param filters the filters selecting which files are stored, may be null
     * @throws IOException when creating and/or checking files fails.
     */
    public Storage(
            I2PSnarkUtil util,
            File baseFile,
            String announce,
            List<List<String>> announce_list,
            String created_by,
            boolean privateTorrent,
            StorageListener listener,
            List<TorrentCreateFilter> filters)
            throws IOException {
        this(
                util,
                baseFile,
                announce,
                announce_list,
                created_by,
                privateTorrent,
                null,
                null,
                listener,
                filters);
    }

    /**
     * <p>
     * Creates a storage from the existing file or directory. Creates an in-memory metainfo but does
     * not save it to a file, caller must do that.
     *
     * <p>Creates the metainfo, this may take a LONG time. BLOCKING.
     *
     * @param util the wrapper for general configuration and torrent filtering
     * @param baseFile the torrent data file or dir
     * @param announce the announce URL to record in the metainfo, may be null
     * @param announce_list additional announce URLs, may be null
     * @param created_by the metainfo's "created by" string, may be null
     * @param privateTorrent if true, set the metainfo private flag
     * @param url_list web seed URLs, may be null
     * @param comment the metainfo comment, may be null
     * @param listener notified of storage events such as completion, may be null
     * @param filters the filters selecting which files are stored, may be null
     * @throws IOException when creating and/or checking files fails.
     * @since 0.9.48
     */
    public Storage(
            I2PSnarkUtil util,
            File baseFile,
            String announce,
            List<List<String>> announce_list,
            String created_by,
            boolean privateTorrent,
            List<String> url_list,
            String comment,
            StorageListener listener,
            List<TorrentCreateFilter> filters)
            throws IOException {
        _util = util;
        _base = baseFile;
        this.listener = listener;
        _preserveFileNames = true;
        // New torrents are created directly in the data directory, no staging.
        _stagingBase = null;
        _copyExecutor = null;
        // Create names, rafs and lengths arrays.
        _torrentFiles = getFiles(baseFile, filters);

        long total = 0;
        ArrayList<Long> lengthsList = new ArrayList<>(_torrentFiles.size());
        for (TorrentFile tf : _torrentFiles) {
            long length = tf.length;
            total += length;
            lengthsList.add(Long.valueOf(length));
        }

        if (total <= 0) {
            throw new IOException(noDataMessage(baseFile, _unreadableFiles));
        }
        if (total > MAX_TOTAL_SIZE) {
            throw new IOException(
                    "Torrent too big ("
                            + total
                            + " bytes), maximum permitted is "
                            + MAX_TOTAL_SIZE);
        }

        int pc_size;
        if (total <= 5 * 1024 * 1024) {
            pc_size = DEFAULT_PIECE_SIZE / 4;
        } else if (total <= 10 * 1024 * 1024) {
            pc_size = DEFAULT_PIECE_SIZE / 2;
        } else {
            pc_size = DEFAULT_PIECE_SIZE;
        }
        int pcs = (int) ((total - 1) / pc_size) + 1;
        while (pcs > (MAX_PIECES / 3) && pc_size < MAX_PIECE_SIZE) {
            pc_size *= 2;
            pcs = (int) ((total - 1) / pc_size) + 1;
        }

        // BEP 47 padding: insert zero-fill files so each file except the last ends on a piece
        // boundary. Multi-file torrents only; single-file torrents have no file list to pad.
        // The piece growth loop above ran on the real total, so pc_size is final; padding adds
        // at most one piece per file, which the 3x headroom of that guard absorbs.
        List<String> attributes = null;
        if (_util.getShouldPadFiles() && _torrentFiles.size() > 1) {
            attributes = new ArrayList<>(_torrentFiles.size());
            List<TorrentFile> realFiles = new ArrayList<>(_torrentFiles);
            Map<Long, Integer> padNames = new HashMap<>(4);
            int idx = 0;
            for (int i = 0; i < realFiles.size(); i++) {
                TorrentFile tf = realFiles.get(i);
                attributes.add("");
                idx++;
                long rem = tf.length % pc_size;
                if (rem != 0 && i < realFiles.size() - 1) {
                    long padLen = pc_size - rem;
                    // Recommended name is the length in base 10; suffix duplicates
                    Integer n = padNames.get(Long.valueOf(padLen));
                    String padName;
                    if (n == null) {
                        padNames.put(Long.valueOf(padLen), Integer.valueOf(2));
                        padName = Long.toString(padLen);
                    } else {
                        padNames.put(Long.valueOf(padLen), Integer.valueOf(n.intValue() + 1));
                        padName = Long.toString(padLen) + '-' + n;
                    }
                    _torrentFiles.add(
                            idx,
                            new TorrentFile(
                                    baseFile,
                                    new File(baseFile, PAD_DIR + File.separator + padName),
                                    padLen,
                                    true));
                    lengthsList.add(idx, Long.valueOf(padLen));
                    attributes.add(idx, "p");
                    total += padLen;
                    idx++;
                }
            }
            if (total > MAX_TOTAL_SIZE) {
                throw new IOException(
                        "Torrent too big ("
                                + total
                                + " bytes), maximum permitted is "
                                + MAX_TOTAL_SIZE);
            }
        }
        pcs = (int) ((total - 1) / pc_size) + 1;
        piece_size = pc_size;
        pieces = pcs;
        total_length = total;

        bitfield = new BitField(pieces);
        needed = 0;

        List<List<String>> files = new ArrayList<>(_torrentFiles.size());
        for (TorrentFile tf : _torrentFiles) {
            List<String> file = new ArrayList<>();
            StringTokenizer st = new StringTokenizer(tf.name, File.separator);
            while (st.hasMoreTokens()) {
                String part = st.nextToken();
                file.add(part);
            }
            files.add(file);
        }

        if (files.size() == 1 && !baseFile.isDirectory()) {
            files = null;
            lengthsList = null;
        }

        // TODO thread this so we can return and show something on the UI
        byte[] piece_hashes = fast_digestCreate();
        metainfo =
                new MetaInfo(
                        announce,
                        baseFile.getName(),
                        null,
                        files,
                        lengthsList,
                        attributes,
                        piece_size,
                        piece_hashes,
                        total,
                        privateTorrent,
                        announce_list,
                        created_by,
                        url_list,
                        comment);
    }

    /**
     * <p>The staging directory for a torrent: the configured temp dir plus a
     * subdirectory unique to the torrent. Null when the feature is disabled
     * or the infohash is unavailable.
     *
     * @param tempDir the configured staging directory, or null
     * @param baseName the torrent's base name
     * @param metainfo the torrent supplying the info hash that names the subdirectory
     * @return the per-torrent staging dir, or null
     * @since 0.9.71+
     */
    static File getStagingBase(String tempDir, String baseName, MetaInfo metainfo) {
        if (tempDir == null) {
            return null;
        }
        byte[] hash = metainfo.getInfoHash();
        if (hash == null) {
            return null;
        }
        String hash8 = DataHelper.toString(hash);
        if (hash8.length() > 8) {
            hash8 = hash8.substring(0, 8);
        }
        return new File(tempDir, baseName + '-' + hash8);
    }

    /**
     * <p>
     * Creates piece hashes for a new storage. This does NOT create the files, just the hashes. Also
     * sets all the bitfield bits.
     *
     * <p>Hashing walks the torrent from end to end, so a file handle is closed as soon as the
     * piece that read it is done, rather than held until {@link #cleanRAFs}: leaving every
     * handle open for the duration exhausts the process file descriptor limit on torrents
     * with many files, and there is no periodic sweep running yet because the Storage has not
     * been handed to a PeerCheckerTask.
     *
     * <p>Each piece is hashed in windows capped at {@link #VERIFY_BUFSIZE}, the
     * same window the verify pass uses: a whole-piece buffer is up to
     * {@link #MAX_PIECE_SIZE}, 64 MB, and allocating one here is an out-of-memory
     * error on a small heap at the moment a torrent is added.
     *
     * @return the concatenated 20-byte SHA-1 hash of every piece
     * @throws IOException if a file cannot be read while hashing
     */
    private byte[] fast_digestCreate() throws IOException {
        // Calculate piece_hashes
        MessageDigest digest = SHA1.getInstance();

        byte[] piece_hashes = new byte[20 * pieces];

        byte[] buf = new byte[Math.min(piece_size, VERIFY_BUFSIZE)];
        try {
            for (int i = 0; i < pieces; i++) {
                digestPiece(digest, this::readWindow, i, getPieceLength(i), buf, piece_hashes,
                            20 * i);
                bitfield.set(i);
            }
        } catch (DigestException de) {
            throw new IOException(de);
        } finally {
            // nothing is left open, but a failed piece may have left a handle
            // behind on a file it read before throwing
            closeAllRAFs();
        }
        return piece_hashes;
    }

    /**
     * <p>Reads one window of a piece for the creation-time hash pass, closing the
     * file handle behind it so no handle outlives the window that read it.
     *
     * @param piece the piece to read from
     * @param buf the destination buffer, filled from index 0
     * @param begin the offset within the piece to start reading at
     * @param length the number of bytes to read
     * @return the number of bytes read
     * @throws IOException if the window cannot be read
     * @since 0.9.72+
     */
    private int readWindow(int piece, byte[] buf, int begin, int length) throws IOException {
        return getUncheckedPiece(piece, buf, begin, length, true);
    }

    /**
     * <p>Supplies the bytes of one piece window, so {@link #digestPiece} can be
     * tested against an in-memory source as well as against disk.
     *
     * @since 0.9.72+
     */
    interface PieceWindowReader {
        /**
         * <p>Fill buf[0] through buf[length - 1] with the piece's bytes starting at
         * begin.
         *
         * @param piece the piece to read from
         * @param buf the destination buffer, filled from index 0
         * @param begin the offset within the piece to start reading at
         * @param length the number of bytes to read
         * @return the number of bytes read
         * @throws IOException if the window cannot be read
         */
        int read(int piece, byte[] buf, int begin, int length) throws IOException;
    }

    /**
     * <p>Hash one piece into the digest and write its 20-byte hash into hashes at
     * offset, reading the piece in windows of at most buf.length bytes.
     * <p>
     * The windows must tile the piece exactly, in order, with a short final
     * window: a window skipped, repeated, or read out of order hashes the wrong
     * bytes, and every file of the torrent is then re-downloaded as the hash
     * check rejects it.
     *
     * @param digest the digest fed with the piece's bytes; it is reset by the
     *               write of the hash
     * @param reader the source of the piece's bytes
     * @param piece the piece to hash
     * @param pieceLength the number of bytes in this piece
     * @param buf the window buffer; its length is the window size
     * @param hashes where to write the 20-byte hash
     * @param offset the byte offset in hashes to write at
     * @throws IOException if a window cannot be read, or is read short
     * @throws DigestException if the digest cannot write its output
     * @since 0.9.72+
     */
    static void digestPiece(MessageDigest digest, PieceWindowReader reader, int piece,
                            int pieceLength, byte[] buf, byte[] hashes, int offset)
                            throws IOException, DigestException {
        for (int begin = 0; begin < pieceLength; begin += buf.length) {
            int length = Math.min(buf.length, pieceLength - begin);
            int read = reader.read(piece, buf, begin, length);
            if (read != length) {
                throw new IOException(
                        "Short read hashing piece "
                                + piece
                                + ": "
                                + read
                                + " of "
                                + length
                                + " bytes at "
                                + begin);
            }
            digest.update(buf, 0, length);
        }
        digest.digest(hashes, offset, 20);
    }

    /**
     * <p>Close every open file handle, whatever its last-use time. Used by the creation-time
     * hash pass, which runs before any periodic {@link #cleanRAFs} exists.
     */
    private void closeAllRAFs() {
        for (TorrentFile tf : _torrentFiles) {
            try {
                tf.closeRAF();
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Flush every open file handle to stable storage. Called when a download
     * completes, so the piece data is durable before the complete state is
     * recorded and trusted by the resume bitfile.
     *
     * @since 0.9.72+
     */
    private void syncAllRAFs() {
        for (TorrentFile tf : _torrentFiles) {
            try {
                tf.syncRAF();
            } catch (IOException ioe) {
                if (_log.shouldWarn())
                    _log.warn(fileSyncFailRow(tf.name, Log.errorSegment(ioe)));
            }
        }
    }

    /**
     * <p>The row for a torrent file that could not be flushed to disk - which file, and
     * what the operating system said when it refused.
     * <p>The file path is the long value here, so it gets the line to itself and the
     * failure rides below it; the finding stays short enough to read on the first line.
     *
     * @param file the torrent file that failed to sync
     * @param errorWords the failure as one bare segment, from {@link Log#errorSegment}
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String fileSyncFailRow(String file, String errorWords) {
        return Log.packRow("[Snark] Syncing a torrent file failed -> " +
                           "Pieces may need re-check after a crash",
                           "File: " + file, errorWords);
    }

    /**
     * <p>Lists the files on disk matching the torrent.
     *
     * @param base the base directory
     * @param filters the filters selecting the files
     * @return the matching files
     * @throws IOException if the directory cannot be read
     */
    private List<TorrentFile> getFiles(File base, List<TorrentCreateFilter> filters)
            throws IOException {
        if (base.getAbsolutePath().equals("/")) {
            throw new IOException("Don't seed root");
        }
        List<File> files = new ArrayList<>();
        addFiles(files, base, filters);

        int size = files.size();
        List<TorrentFile> rv = new ArrayList<>(size);

        for (File f : files) {
            rv.add(new TorrentFile(base, f));
        }
        // Sort to prevent exposing OS type, and to make it more likely
        // the same torrent created twice will have the same infohash.
        Collections.sort(rv);
        return rv;
    }

    /**
     * <p>Record a file or folder that exists but could not be read, and warn.
     * The creation proceeds with the readable data; if there is none, the
     * caller fails with {@link #noDataMessage(File, List)} naming the unreadable paths.
     *
     * @param f the unreadable file or folder
     * @param reason a short human-readable reason
     * @since 0.9.71+
     */
    private void addUnreadable(File f, String reason) {
        _unreadableFiles.add(f.getPath());
        if (_log.shouldWarn()) {
            _log.warn("[Snark] Skipping '" + f + "' -> " + reason);
        }
    }

    /**
     * <p>The message for a failed torrent creation with no readable data, so a
     * permission problem is reported as such rather than as an empty folder.
     *
     * @param base the data folder or file
     * @param unreadable paths that exist but could not be read, may be empty
     * @return a user-facing error string; names the unreadable paths when there are any
     * @since 0.9.71+
     */
    static String noDataMessage(File base, List<String> unreadable) {
        if (!unreadable.isEmpty()) {
            return "Cannot read "
                    + unreadable.size()
                    + " file(s) or folder(s) under \""
                    + base
                    + "\", first: \""
                    + unreadable.get(0)
                    + "\"";
        }
        return "Torrent contains no data";
    }

    /**
     * <p>The excluded files.
     *
     * @param base the torrent data dir the excluded paths are reported relative to
     * @return comma-separated names of excluded files and directories
     * @since 0.9.62+
     */
    public List<String> getExcludedFiles(File base) {
        List<String> excludedNames = new ArrayList<>();
        for (String filePath : _filesExcluded) {
            Path path = Paths.get(filePath);
            String folderHierarchy = getFolderHierarchy(path, base.toPath());
            excludedNames.add(folderHierarchy + "/" + path.getFileName().toString());
        }
        return excludedNames;
    }

    /**
     * <p>Returns a file's path relative to the base directory.
     *
     * @param path the file path
     * @param base the base directory
     * @return the folder path with forward slashes
     */
    private String getFolderHierarchy(Path path, Path base) {
        Path relativePath = base.relativize(path);
        Path parent = relativePath.getParent();

        if (parent == null) {
            return "";
        } // Excluded file is directly under the base folder

        return parent.toString();
    }

    /**
     * <p>Is this a padding directory (BEP 47 ".pad" or a parse-renamed "_pad")?
     * Padding entries hold only synthetic zero files: they must not count
     * toward the max files per torrent limit, nor be included as data when
     * creating a torrent.
     *
     * @param name directory name
     * @return true if it is a padding directory
     */
    static boolean isPadDir(String name) {
        return PAD_DIR.equals(name) || "_pad".equals(name);
    }

    /**
     * <p>Count the entries in a directory listing for the max files per torrent
     * check, excluding padding directories.
     *
     * @param files directory listing, may be null
     * @return the number of non-padding entries
     */
    static int countNonPad(File[] files) {
        if (files == null) {
            return 0;
        }
        int count = files.length;
        for (File f : files) {
            if (f.isDirectory() && isPadDir(f.getName())) {
                count--;
            }
        }
        return count;
    }

    /**
     * <p>Count the files in the torrent.
     *
     * @param l the list the discovered files are added to
     * @param f the file or directory to walk
     * @param filters the torrent-create filters applied to each name
     * @throws IOException if too many total files
     */
    private void addFiles(List<File> l, File f, List<TorrentCreateFilter> filters)
            throws IOException {
        int max = _util.getMaxFilesPerTorrent();

        // main()'s torrent creation passes null for "no filters"
        for (int i = 0; filters != null && i < filters.size(); i++) {
            TorrentCreateFilter filter = filters.get(i);

            switch (filter.filterType) {
                case "starts_with":
                    if (f.getName().startsWith(filter.filterPattern)) {
                        _filesExcluded.add(f.getPath());
                        return;
                    }
                    break;

                case "ends_with":
                    if (f.getName().endsWith(filter.filterPattern)) {
                        _filesExcluded.add(f.getPath());
                        return;
                    }
                    break;

                default:
                    if (f.getName().contains(filter.filterPattern)) {
                        _filesExcluded.add(f.getPath());
                        return;
                    }
            }
        }

        if (!f.isDirectory()) {
            if (!f.exists()) {
                addUnreadable(f, "does not exist");
                return;
            }
            if (!f.canRead()) {
                addUnreadable(f, "cannot be read, check permissions");
                return;
            }
            int sz = l.size() + 1;
            if (sz > max) {
                throw new IOException(
                        _util.getString(
                                        "Too many files in \"{0}\" ({1})!",
                                        (metainfo != null ? metainfo.getName() : _base.toString()),
                                        sz)
                                + " - limit is "
                                + max
                                + ", zip them or set "
                                + SnarkManager.PROP_MAX_FILES_PER_TORRENT
                                + '='
                                + sz
                                + " in "
                                + SnarkManager.CONFIG_FILE
                                + " and restart");
            }
            l.add(f);
        } else {
            if (!f.exists()) {
                addUnreadable(f, "does not exist");
                return;
            }
            if (!f.canRead()) {
                addUnreadable(f, "cannot be read, check permissions");
                return;
            }
            File[] files = f.listFiles();
            if (files == null) {
                if (_log.shouldWarn()) {
                    _log.warn("[Snark] WARNING: Skipping '" + f + "' -> Not a normal file!");
                }
                return;
            }
            int sz = l.size() + countNonPad(files);
            if (sz > max) {
                throw new IOException(
                        _util.getString(
                                        "Too many files in \"{0}\" ({1})!",
                                        (metainfo != null ? metainfo.getName() : _base.toString()),
                                        sz)
                                + " - limit is "
                                + max
                                + ", zip them or set "
                                + SnarkManager.PROP_MAX_FILES_PER_TORRENT
                                + '='
                                + sz
                                + " in "
                                + SnarkManager.CONFIG_FILE
                                + " and restart");
            }
            for (int i = 0; i < files.length; i++) {
                // Skip BEP 47 padding directories so re-creating a padded torrent does not
                // include the synthetic zero files as data; parse renames dotfiles to _pad
                if (files[i].isDirectory() && isPadDir(files[i].getName())) {
                    continue;
                }
                addFiles(l, files[i], filters);
            }
        }
    }

    /**
     * <p>Returns the MetaInfo associated with this Storage.
     *
     * @return the metainfo describing this torrent
     */
    public MetaInfo getMetaInfo() {
        return metainfo;
    }

    /**
     * <p>How many pieces are still missing from this storage.
     *
     * @return the count of pieces not yet present on disk
     */
    public int needed() {
        return needed;
    }

    /**
     * <p>Whether or not this storage contains all pieces if the MetaInfo.
     *
     * @return true if no pieces are still needed
     */
    public boolean complete() {
        return needed == 0;
    }

    /**
     * <p>Has the storage changed since instantiation?
     *
     * @return true once any setter has flagged the storage as needing a save
     * @since 0.8.5
     */
    public boolean isChanged() {
        return changed;
    }

    /**
     * <p>Clear the storage changed variable.
     *
     * @since 0.9.30
     */
    void clearChanged() {
        changed = false;
    }

    /**
     * <p>The last activity timestamp.
     *
     * @return timestamp in milliseconds since epoch, or 0 if never set
     * @since 0.9.42
     */
    public long getActivity() {
        return _activity.get();
    }

    /**
     * <p>Mark the activity timestamp as now.
     *
     * @since 0.9.42
     */
    private void setActivity() {
        setActivity(I2PAppContext.getGlobalContext().clock().now());
    }

    /**
     * <p>Store the activity timestamp.
     *
     * @param time timestamp in milliseconds since epoch
     * @since 0.9.42
     */
    public void setActivity(long time) {
        _activity.set(time);
        changed = true;
    }

    /**
     * <p>File checking in progress.
     *
     * @return true while {@link #checkCreateFiles} holds the check, cleared in a finally
     * @since 0.9.3
     */
    public boolean isChecking() {
        return _isChecking;
    }

    /**
     * <p>If checking is in progress, return completion 0.0 ... 1.0, else return 1.0.
     *
     * @return the checking progress
     * @since 0.9.23
     */
    public double getCheckingProgress() {
        if (_isChecking) {
            return _checkProgress.get() / (double) pieces;
        } else {
            return 1.0d;
        }
    }

    /**
     * <p>Disk allocation (ballooning) in progress. Always false on Windows.
     *
     * @return true while at least one file is still ballooned
     * @since 0.9.3
     */
    public boolean isAllocating() {
        return _allocateCount.get() > 0;
    }

    /**
     * <p>The block of zeros a ballooning pass writes at a time: 32 KB, or the
     * whole file when the file is smaller than that.
     *
     * <p>The pass takes the file's monitor once per block rather than once for
     * the file, so this is also the granularity at which other readers and
     * writers of the file get to run.
     *
     * @param length the file's length in bytes, 0 or more
     * @return the block size in bytes, 0 for an empty file
     * @since 0.9.72+
     */
    static int balloonBlockSize(long length) {
        return (int) Math.min(length, 32L * 1024);
    }

    /**
     * <p>How many zero blocks a ballooning pass writes for a file of this length.
     * The last block is short when the length is not a multiple of the block
     * size, so the blocks cover the file exactly.
     *
     * @param length the file's length in bytes, 0 or more
     * @return the block count, 0 for an empty file
     * @since 0.9.72+
     */
    static int balloonBlockCount(long length) {
        int size = balloonBlockSize(length);
        return size <= 0 ? 0 : (int) ((length + size - 1) / size);
    }

    /**
     * <p>Whether a ballooning pass over a file of this length is published as an
     * in-flight allocation. A pass over a small file finishes before anyone can
     * notice, and the counter is what {@link #isAllocating()} reads.
     *
     * @param length the file's length in bytes
     * @return true when the pass is long enough to report
     * @since 0.9.72+
     */
    static boolean tracksAllocation(long length) {
        return length > 20L * 1024 * 1024;
    }

    /**
     * <p>Index to pass to {@link #remaining()}, getPriority(), setPriority().
     *
     * @param file non-canonical path (non-directory)
     * @return internal index of file; -1 if unknown file
     * @since 0.9.15
     */
    public int indexOf(File file) {
        for (int i = 0; i < _torrentFiles.size(); i++) {
            TorrentFile tf = _torrentFiles.get(i);
            // Match the physical file (staging while incomplete, data dir
            // after the move) or the final data-directory location
            if (tf.finalFile.equals(file) || tf.RAFfile.equals(file)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * <p>Precompute the file-to-index mapping for a whole listing: indexOf()
     * scans linearly, so building n entries cost O(n^2) on torrents with
     * thousands of files. Keys are absolute path strings, matching both the
     * active and the final location like indexOf() does.
     *
     * @return map from absolute path to storage index, never null
     * @since 0.9.72+
     */
    public Map<String, Integer> indexMap() {
        Map<String, Integer> rv = new HashMap<>(_torrentFiles.size() * 2);
        for (int i = 0; i < _torrentFiles.size(); i++) {
            TorrentFile tf = _torrentFiles.get(i);
            // _pathKey is the cached absolute path hashCode/equals already
            // use - recomputing it here would be a second source of truth
            rv.put(tf._pathKey, Integer.valueOf(i));
            String rafPath = tf.RAFfile.getAbsolutePath();
            rv.putIfAbsent(rafPath, Integer.valueOf(i));
        }
        return rv;
    }

    /**
     * <p>For efficiency, calculate remaining bytes for all files at once.
     *
     * @return number of bytes remaining for each file, use {@link #indexOf} to get index for a file
     * @since 0.9.23
     */
    public long[] remaining() {
        return remaining2()[0];
    }

    /**
     * <p>The torrent-relative paths of every file in the torrent, index-aligned with the arrays
     * returned by {@link #remaining2}.
     *
     * <p>BEP 47 padding files are included, as the synthetic name (a number, optionally
     * "-n", under the .pad directory) the metainfo gives them, so that element i of this
     * list describes the same file as element i of the remaining/preview arrays. Callers
     * that must skip padding entries test the name for the .pad directory prefix, or use
     * {@link #indexOf(File)} and the metainfo attribute list.
     *
     * @return a new list with one entry per torrent file, never null
     * @since 0.9.71+
     */
    public List<String> getFileNames() {
        List<String> rv = new ArrayList<>(_torrentFiles.size());
        for (TorrentFile tf : _torrentFiles) {
            rv.add(tf.name);
        }
        return rv;
    }

    /**
     * <p>The length in bytes every file in the torrent is declared to have,
     * index-aligned with the arrays returned by {@link #remaining2} and with
     * the names from {@link #getFileNames}.
     * <p>These are the metainfo lengths, not the sizes on disk. A file staged
     * in the temp directory is written in place and stays short of its declared
     * length, and a file that has not been checked yet, or has been deleted
     * since, is not there at all, where {@link #remaining2} counts its missing
     * bytes against this total. A caller showing progress, or a size for a file
     * that is not finished, needs this value and not {@link File#length()},
     * which is 0 for a file that does not exist. {@link #check} pre-allocates a
     * data-directory file to this length, so for a download in the data
     * directory the two agree from the first check onward.
     *
     * @return a new array with one entry per torrent file, never null
     * @since 0.9.72+
     */
    public long[] getFileLengths() {
        long[] rv = new long[_torrentFiles.size()];
        for (int i = 0; i < _torrentFiles.size(); i++) {
            rv[i] = _torrentFiles.get(i).length;
        }
        return rv;
    }

    /**
     * <p>For efficiency, calculate remaining bytes for all files at once. Remaining bytes is rv[0].
     * Preview bytes is rv[1].
     *
     * @return number of bytes remaining and number of bytes available for a preview for each file,
     *         use indexOf() to get index for a file
     * @since 0.9.45
     */
    public long[][] remaining2() {
        long[] rv = new long[_torrentFiles.size()];
        long[] pv = new long[_torrentFiles.size()];
        long[][] rva = new long[][] {rv, pv};
        if (complete()) {
            return rva;
        }
        long bytes = 0;
        for (int i = 0; i < _torrentFiles.size(); i++) {
            TorrentFile tf = _torrentFiles.get(i);
            long start = bytes;
            long end = start + tf.length;
            int pc = (int) (bytes / piece_size);
            long rvi = 0;
            long pvi = 0;
            long first = Math.min(piece_size - (start % piece_size), tf.length);
            if (bitfield.get(pc)) pvi = first;
            else rvi = first;
            boolean preview = true;
            for (int j = pc + 1; (((long) j) * piece_size) < end && j < pieces; j++) {
                if (bitfield.get(j)) {
                    if (preview) {
                        if (((long) (j + 1)) * piece_size < end) pvi += piece_size;
                        else pvi += end - (((long) j) * piece_size);
                    }
                } else {
                    preview = false;
                    if (((long) (j + 1)) * piece_size < end) rvi += piece_size;
                    else rvi += end - (((long) j) * piece_size);
                }
            }
            rv[i] = rvi;
            pv[i] = pvi;
            bytes += tf.length;
        }
        return rva;
    }

    /**
     * <p>The priority of the file at the index.
     *
     * @param fileIndex as obtained from indexOf
     * @return a PRIORITY_* constant, or normal when the torrent is complete or
     *         the index is out of range
     * @since 0.8.1
     */
    public int getPriority(int fileIndex) {
        if (complete() || metainfo.getFiles() == null) {
            return PRIORITY_NORMAL;
        }
        if (fileIndex < 0 || fileIndex >= _torrentFiles.size()) {
            return PRIORITY_NORMAL;
        }
        return _torrentFiles.get(fileIndex).priority;
    }

    /**
     * <p>
     * Must call {@link org.klomp.snark.Snark#updatePiecePriorities} (which calls getPiecePriorities()) after calling
     * this.
     *
     * @param fileIndex as obtained from indexOf
     * @param pri default 0; &lt;0 to disable
     * @since 0.8.1
     */
    public void setPriority(int fileIndex, int pri) {
        if (complete() || metainfo.getFiles() == null) {
            return;
        }
        if (fileIndex < 0 || fileIndex >= _torrentFiles.size()) {
            return;
        }
        _torrentFiles.get(fileIndex).priority = pri;
    }

    /**
     * <p>The file priorities array.
     *
     * @return null on error, if complete, or if only one file
     * @since 0.8.1
     */
    public int[] getFilePriorities() {
        if (complete()) {
            return null;
        }
        int sz = _torrentFiles.size();
        if (sz <= 1) {
            return null;
        }
        int[] priorities = new int[sz];
        for (int i = 0; i < sz; i++) {
            priorities[i] = _torrentFiles.get(i).priority;
        }
        return priorities;
    }

    /**
     * <p>The file priorities array. Only call this when stopped, but after check().
     *
     * @param p may be null
     * @since 0.8.1
     */
    void setFilePriorities(int[] p) {
        if (p == null) {
            for (TorrentFile tf : _torrentFiles) {
                tf.priority = PRIORITY_NORMAL;
            }
        } else {
            int sz = _torrentFiles.size();
            if (p.length != sz) {
                throw new IllegalArgumentException();
            }
            for (int i = 0; i < sz; i++) {
                _torrentFiles.get(i).priority = p[i];
            }
        }
    }

    /**
     * <p>
     * Call {@link #setPriority} for all changed files first, then call this. Set the piece priority to the
     * highest priority of all files spanning the piece. Caller must pass array to the
     * PeerCoordinator.
     *
     * @return null on error, if complete, or if only one file and inOrder not set.
     * @since 0.8.1
     */
    public int[] getPiecePriorities() {
        if (complete() || metainfo.getFiles() == null) {
            return null;
        }
        int[] rv = new int[metainfo.getPieces()];
        int file = 0;
        long pcEnd = -1;
        long fileEnd = _torrentFiles.get(0).length - 1;
        for (int i = 0; i < rv.length; i++) {
            pcEnd += piece_size;
            int pri = _torrentFiles.get(file).priority;
            while (fileEnd <= pcEnd && file < _torrentFiles.size() - 1) {
                file++;
                TorrentFile tf = _torrentFiles.get(file);
                long oldFileEnd = fileEnd;
                fileEnd += tf.length;
                if (tf.priority > pri && oldFileEnd < pcEnd) {
                    pri = tf.priority;
                }
            }
            rv[i] = pri;
        }
        return rv;
    }

    /**
     * <p>
     * Call setPriority() for all changed files first, then call this. The length of all the pieces
     * that are not yet downloaded, and are set to skipped. This is not the same as the total of all
     * skipped files, since pieces may span multiple files.
     *
     * @return 0 on error, if complete, or if only one file
     * @since 0.9.24
     */
    public long getSkippedLength() {
        int[] pri = getPiecePriorities();
        if (pri == null) {
            return 0;
        }
        long rv = 0;
        final int end = pri.length - 1;
        for (int i = 0; i <= end; i++) {
            if (pri[i] <= PRIORITY_SKIP && !bitfield.get(i)) {
                rv += (i != end) ? piece_size : metainfo.getPieceLength(i);
            }
        }
        return rv;
    }

    /**
     * <p>
     * The BitField that tells which pieces this storage contains. Do not change this since this is
     * the current state of the storage.
     * @return the bit field
     */
    public BitField getBitField() {
        return bitfield;
    }

    /**
     * <p>
     * The base file or directory name of the data, as specified in the .torrent file, but filtered
     * to remove illegal characters. This is where the data actually is, relative to the snark base
     * dir.
     *
     * @return the base name
     * @since 0.7.14
     */
    public String getBaseName() {
        return optFilterName(metainfo.getName());
    }

    /**
     * <p>Whether original file names are being preserved, false if filtered.
     *
     * @return true if original file names are being preserved, false if filtered
     * @since 0.9.15
     */
    public boolean getPreserveFileNames() {
        return _preserveFileNames;
    }

    /**
     * <p>
     * Creates (and/or checks) all files from the metainfo file list. Only call this once, and only
     * after the constructor with the metainfo. Use {@link #recheck()} to check again later.
     *
     * @throws IllegalStateException if called more than once
     * @throws IOException if a required file or directory cannot be created or deleted
     */
    public void check() throws IOException {
        check(0, null);
    }

    /**
     * <p>Creates (and/or checks) all files from the metainfo file list. Use a saved bitfield and
     * timestamp from the metadata file. Only call this once, and only after the constructor with the
     * metainfo. Use recheck() to check again later.
     *
     * @param savedTime the creation time of the metadata file in milliseconds, or 0 to ignore
     * @param savedBitField the completion state loaded from the metadata file, or null to ignore
     * @throws IllegalStateException if called more than once
     * @throws IOException if a required file or directory cannot be created or deleted, or the
     *                     on-disk file lengths do not sum to the length in the metainfo
     */
    public void check(long savedTime, BitField savedBitField) throws IOException {
        boolean areFilesPublic = _util.getFilesPublic();
        boolean useSavedBitField = savedTime > 0 && savedBitField != null;

        if (!_torrentFiles.isEmpty()) {
            throw new IllegalStateException();
        }
        List<List<String>> files = metainfo.getFiles();
        List<Boolean> trusted = null;
        if (files == null) {
            // Create base as file.
            if (_log.shouldInfo()) {
                // the path is one indivisible value, so it may run past the width
                // limit rather than be cut - it is the finding of this line
                _log.info("Creating the data file -> Path: " + _base);
            }
            File active = _base;
            File workFile = null;
            if (_stagingBase != null) {
                // Incomplete downloads go to the staging dir; only a file whose
                // full length is already in the data directory stays there.
                workFile = new File(_stagingBase, _base.getName());
                if (_base.exists() && _base.length() == metainfo.getTotalLength()) {
                    // Only warn when the delete genuinely failed. File.delete()
                    // returns false for a path that is not there, and the staging
                    // copy is normally removed when it is moved to the data dir, so
                    // the common case here is "already gone" - one startup logged 17
                    // of these for files that did not exist.
                    if (workFile.exists() && !workFile.delete() && _log.shouldWarn()) {
                        _log.warn("[Snark] Unable to delete stale file: " + workFile);
                    }
                    // already in the data dir; the movedToDataDir flag must reflect that
                    workFile = null;
                } else {
                    if (!_stagingBase.mkdir() && !_stagingBase.isDirectory()) {
                        throw new IOException("Could not create directory " + _stagingBase);
                    }
                    if (_base.exists()) {
                        // Salvage the partial data like the multi-file branch
                        // does - deleting outright re-downloads from zero.
                        // (rename may fail across filesystems; then the data
                        // dir copy stays put and the staging file starts fresh)
                        if (!_base.renameTo(workFile)
                                && !workFile.exists()
                                && !workFile.createNewFile()) {
                            throw new IOException("Could not create file " + workFile);
                        }
                    } else if (!workFile.exists() && !workFile.createNewFile()) {
                        throw new IOException("Could not create file " + workFile);
                    }
                    active = workFile;
                }
            } else if (!_base.exists() && !_base.createNewFile()) {
                // test for existence first: createNewFile() answers false for a file that
                // is already there, but on some filesystems it throws a permission IOE
                // for one instead, which would abort a check of an existing torrent
                throw new IOException("Could not create file " + _base);
            }
            _torrentFiles.add(
                    new TorrentFile(
                            _base, active, _base, workFile, metainfo.getTotalLength(), false));
            if (useSavedBitField) {
                long lm = active.lastModified();
                if (lm <= 0 || lm > savedTime) {
                    useSavedBitField = false;
                } else if (active.length() != metainfo.getTotalLength()) {
                    useSavedBitField = false;
                }
            }
        } else {
            // Create base as dir.
            if (_log.shouldInfo()) {
                // the path is one indivisible value, so it may run past the width
                // limit rather than be cut - it is the finding of this line
                _log.info("Creating the data directory -> Path: " + _base);
            }
            if (!_base.mkdir() && !_base.isDirectory()) {
                throw new IOException("Could not create directory " + _base);
            }
            List<Long> ls = metainfo.getLengths();
            int size = files.size();
            long total = 0;
            trusted = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                List<String> path = files.get(i);
                boolean isPad = metainfo.isPaddingFile(i);
                File finalFile = buildFilePath(_base, path);
                // dup file name check after filtering
                for (int j = 0; j < i; j++) {
                    if (finalFile.equals(_torrentFiles.get(j).finalFile)) {
                        // Rename and start the check over again
                        // Copy path since metainfo list is unmodifiable
                        path = new ArrayList<>(path);
                        int last = path.size() - 1;
                        String lastPath = path.get(last);
                        int dot = lastPath.lastIndexOf('.');
                        // foo.mp3 -> foo_.mp3; foo -> _foo
                        if (dot >= 0) {
                            lastPath = lastPath.substring(0, dot) + '_' + lastPath.substring(dot);
                        } else {
                            lastPath = '_' + lastPath;
                        }
                        path.set(last, lastPath);
                        finalFile = buildFilePath(_base, path);
                        j = 0;
                    }
                }
                long len = ls.get(i).longValue();
                File active = finalFile;
                File workFile = null;
                if (!isPad && _stagingBase != null) {
                    // Incomplete downloads go to the staging dir. A file whose
                    // full length is already in the data directory stays there;
                    // otherwise download into staging, salvaging any partial
                    // data found in the data directory.
                    File stagingFile = buildFilePath(_stagingBase, path);
                    if (finalFile.exists() && finalFile.length() == len) {
                        // As above: a false return usually means the staging copy is
                        // already gone, and this loop runs once per file in the
                        // torrent, so one absent torrent produced most of the 17.
                        if (stagingFile.exists() && !stagingFile.delete() && _log.shouldWarn()) {
                            _log.warn("[Snark] Unable to delete stale file: " + stagingFile);
                        }
                    } else {
                        if (!_stagingBase.mkdir() && !_stagingBase.isDirectory()) {
                            throw new IOException("Could not create directory " + _stagingBase);
                        }
                        workFile = createFileFromNames(_stagingBase, path, areFilesPublic);
                        active = workFile;
                        if (finalFile.exists()) {
                            // Salvage the partial data (rename may fail across filesystems)
                            if (!finalFile.renameTo(workFile)) {
                                if (!workFile.delete() && workFile.exists()) {
                                    throw new IOException("Could not delete file " + workFile);
                                }
                                if (!workFile.createNewFile()) {
                                    throw new IOException("Could not create file " + workFile);
                                }
                            }
                        }
                    }
                } else if (!isPad) {
                    active = createFileFromNames(_base, path, areFilesPublic);
                }
                _torrentFiles.add(new TorrentFile(_base, active, finalFile, workFile, len, isPad));
                total += len;
                if (useSavedBitField && !isPad) {
                    long lm = active.lastModified();
                    trusted.add(Boolean.valueOf(lm > 0 && lm <= savedTime && active.length() == len));
                } else {
                    // Padding never touches disk, so its hashes can never go stale
                    trusted.add(isPad ? Boolean.TRUE : Boolean.FALSE);
                }
            }

            // Sanity check for metainfo file.
            long metalength = metainfo.getTotalLength();
            if (total != metalength) {
                throw new IOException("File lengths do not add up " + total + " != " + metalength);
            }
        }
        if (useSavedBitField) {
            if (files == null || !trusted.contains(Boolean.FALSE)) {
                bitfield = savedBitField;
                needed = metainfo.getPieces() - bitfield.count();
                _probablyComplete = complete();
                if (_log.shouldInfo())
                    _log.info("[Snark] Found saved state and files unchanged, skipping integrity"
                              + " check");
            } else {
                // Some files changed since the save: re-verify only the pieces overlapping those
                // files, keeping the saved bits for pieces that lie entirely within unchanged files
                changed = true;
                if (_log.shouldInfo()) {
                    _log.info("[Snark] Found saved state, rechecking "
                              + (trusted.size() - Collections.frequency(trusted, Boolean.TRUE))
                              + " of " + trusted.size() + " files");
                }
                boolean[] pieceTrusted = computeTrustedPieces(trusted);
                bitfield = new BitField(savedBitField.getFieldBytes(), metainfo.getPieces());
                for (int i = 0; i < pieces; i++) {
                    if (!pieceTrusted[i]) {
                        bitfield.clear(i);
                    }
                }
                checkCreateFiles(false, pieceTrusted);
            }
        } else {
            // the following sets the needed variable
            changed = true;
            if (_log.shouldInfo()) {
                _log.info("[Snark] Forcing an integrity check");
            }
            checkCreateFiles(false);
        }
        // Move any file whose pieces are all downloaded out of the staging dir;
        // needed e.g. after a restart where the torrent was already complete
        checkFileCompletions();
        if (complete()) {
            if (_log.shouldInfo()) {
                _log.info("[Snark] Torrent is complete");
            }
        } else {
            // fixme saved priorities
            if (_log.shouldInfo()) {
                _log.info("[Snark] Still need " + needed + " out of " + metainfo.getPieces()
                          + " pieces");
            }
        }
    }

    /**
     * <p>For a multi-file torrent with some files trusted from a saved state, marks the pieces that
     * lie entirely within a trusted file. A piece overlapping any changed file must be re-verified.
     *
     * @param fileTrusted one entry per file, in metainfo order
     * @return array indexed by piece, true if the piece may be trusted without re-hashing
     */
    private boolean[] computeTrustedPieces(List<Boolean> fileTrusted) {
        boolean[] rv = new boolean[pieces];
        int file = 0;
        long fileEnd = _torrentFiles.get(0).length;
        long pieceEnd = 0;
        for (int i = 0; i < pieces; i++) {
            long pieceStart = pieceEnd;
            pieceEnd = Math.min(pieceStart + piece_size, total_length);
            // Stop while file cursor covers the piece start; file may be to the
            // right of the piece start if the piece begins inside a file
            while (fileEnd <= pieceStart && file + 1 < _torrentFiles.size()) {
                file++;
                fileEnd += _torrentFiles.get(file).length;
            }
            // A piece is trusted only if every file it overlaps is trusted;
            // padding files are always trusted (they hash as zeros and never
            // touch disk, so their bytes cannot go stale)
            boolean ok = true;
            int f = file;
            long fEnd = fileEnd;
            while (true) {
                if (!fileTrusted.get(f).booleanValue()) {
                    ok = false;
                    break;
                }
                if (fEnd >= pieceEnd || f + 1 >= _torrentFiles.size()) {
                    break;
                }
                f++;
                fEnd += _torrentFiles.get(f).length;
            }
            rv[i] = ok && fEnd >= pieceEnd;
        }
        return rv;
    }

    /**
     * <p>
     * Doesn't really reopen the file descriptors for a restart. Just does an existence check but no
     * length check or data reverification.
     *
     * @throws IOException if the storage was never checked, or a vanished data
     * file cannot be recreated
     */
    public void reopen() throws IOException {
        if (_torrentFiles.isEmpty()) {
            throw new IOException("Storage not checked yet");
        }
        // Files lost since the last run are counted, then reported once
        int deletedFiles = 0;
        long deletedBytes = 0;
        for (int i = 0; i < _torrentFiles.size(); i++) {
            TorrentFile tf = _torrentFiles.get(i);
            if (tf.isPadding) {
                continue;
            }
            if (!tf.RAFfile.exists()) {
                // File should exist when we get here, but could have vanished.
                // Recreate at the active location (staging dir while incomplete,
                // data dir otherwise).
                recreateFile(tf);
                synchronized (tf) {
                    tf.allocateFile();
                    // close as we go so we don't run out of file descriptors
                    try {
                        tf.closeRAF();
                    } catch (IOException ioe) { /* ignored */ }
                }
                // The recreated file is zero-filled; any piece that overlaps
                // it lost its data, so clear those bits or a "complete"
                // torrent would serve zeros forever with no recheck scheduled.
                // Pieces spanning the file boundary are cleared too - they
                // keep the intact bytes in the neighbouring file but must be
                // re-verified by re-download.
                long start = 0;
                for (int j = 0; j < i; j++) {
                    start += _torrentFiles.get(j).length;
                }
                long end = start + tf.length;
                int firstPiece = (int) (start / piece_size);
                int lastPiece = (int) Math.min(pieces - 1, (end - 1) / piece_size);
                synchronized (_bitfieldLock) {
                    for (int p = firstPiece; p <= lastPiece; p++) {
                        if (bitfield.get(p)) {
                            bitfield.clear(p);
                            needed++;
                        }
                    }
                }
                _probablyComplete = false;
                deletedFiles++;
                deletedBytes += tf.length;
                if (_log.shouldDebug()) {
                    _log.debug("Reopening: file " + tf.name + " was deleted -> recreated empty");
                }
            }
        }
        // One line for the whole restart, not one per file: a staging dir on
        // tmpfs is wiped by a reboot, which takes every in-progress file with it.
        if (deletedFiles > 0) {
            reportCheckFinding(
                    resetSummary(_base.getName(), 0, deletedFiles, deletedBytes, _stagingBase));
        }
    }

    /** <p>Characters illegal in file names. */
    private static final char[] ILLEGAL =
            new char[] {
                '<',
                '>',
                ':',
                '"',
                '/',
                '\\',
                '|',
                '?',
                '*',
                0,
                1,
                2,
                3,
                4,
                5,
                6,
                7,
                8,
                9,
                10,
                11,
                12,
                13,
                14,
                15,
                16,
                17,
                18,
                19,
                20,
                21,
                22,
                23,
                24,
                25,
                26,
                27,
                28,
                29,
                30,
                31,
                0x7f,
                0x80,
                0x81,
                0x82,
                0x83,
                0x84,
                0x85,
                0x86,
                0x87,
                0x88,
                0x89,
                0x8a,
                0x8b,
                0x8c,
                0x8d,
                0x8e,
                0x8f,
                0x90,
                0x91,
                0x92,
                0x93,
                0x94,
                0x95,
                0x96,
                0x97,
                0x98,
                0x99,
                0x9a,
                0x9b,
                0x9c,
                0x9d,
                0x9e,
                0x9f,
                // unicode newlines
                0x2028,
                0x2029,
                // LTR/RTL
                // https://security.stackexchange.com/questions/158802/how-can-this-executable-have-an-avi-extension
                0x202a,
                0x202b,
                0x202c,
                0x202d,
                0x202e,
                0x200e,
                0x200f
            };

    /**
     * <p>Names Windows reserves for devices.
     * See also: <a href="https://docs.microsoft.com/en-us/windows/desktop/FileIO/naming-a-file">Windows file naming</a>
     */
    private static final String[] WIN_ILLEGAL =
            new String[] {
                "con", "prn", "aux", "nul", "com1", "com2", "com3", "com4", "com5", "com6", "com7",
                "com8", "com9", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8",
                "lpt9"
            };

    /**
     * <p>Filter the name, but only if configured to do so. We will do so on torrents received from
     * others, but not on those we created ourselves, so we do not lose track of files.
     *
     * @param name one unfiltered path element
     * @return the filtered name, or name unchanged when file-name filtering is off
     * @since 0.9.15
     */
     private String optFilterName(String name) {
         if (name.equals(".") || name.equals("..") || name.equals(" ") || name.length() == 0)
             return "_";
         if (_preserveFileNames) {
             return name;
         }
         return filterName(name);
     }

    /**
     * <p>Removes 'suspicious' characters from the given file name.
     * http://msdn.microsoft.com/en-us/library/aa365247%28VS.85%29.aspx Then replace chars not
     * supported in the charset.
     *
     * <p>This is called frequently and it can be pretty slow so cache the result.
     *
     * will blow up. Check at torrent creation?
     *
     * @param name the file name as listed in the torrent's metainfo
     * @return the name with suspicious characters replaced by underscores
    */
    public static String filterName(String name) {
        String rv = _filterNameCache.get(name);
        if (rv != null) {
            return rv;
        }
         if (name.equals(".") || name.equals("..") || name.equals(" ") || name.length() == 0) {
            rv = "_";
        } else {
            rv = name;
            if (rv.startsWith(".")) {
                rv = '_' + rv.substring(1);
            } else if (SystemVersion.isWindows()) {
                // https://docs.microsoft.com/en-us/windows/desktop/FileIO/naming-a-file
                String iname = name.toLowerCase(Locale.US);
                StringBuilder rvBuf = new StringBuilder(rv);
                for (int i = 0; i < WIN_ILLEGAL.length; i++) {
                    String w = WIN_ILLEGAL[i];
                    if (iname.equals(w)
                            // the old form tested w.indexOf('.', w.length() + 1),
                            // always -1 (fromIndex past the end); test the NAME
                            // for a dot at or after the reserved-word prefix
                            || (iname.startsWith(w + '.'))) {
                        rvBuf.insert(0, '_');
                    }
                }
                rv = rvBuf.toString();
            }
            if (rv.endsWith(".") || rv.endsWith(" ")) {
                rv = rv.substring(0, rv.length() - 1) + '_';
            }
            for (int i = 0; i < ILLEGAL.length; i++) {
                if (rv.indexOf(ILLEGAL[i]) >= 0) {
                    rv = rv.replace(ILLEGAL[i], '_');
                }
            }

            // Replace characters not supported in the charset
            if (!Charset.defaultCharset().name().equals("UTF-8")) {
                try {
                    CharsetEncoder enc = Charset.defaultCharset().newEncoder();
                    if (!enc.canEncode(rv)) {
                        String repl = rv;
                        for (int i = 0; i < rv.length(); i++) {
                            char c = rv.charAt(i);
                            if (!enc.canEncode(c)) {
                                repl = repl.replace(c, '_');
                            }
                        }
                        rv = repl;
                    }
                } catch (RuntimeException ex) {
                    _log.log(Log.WARN, "Error encoding charset", ex);
                }
            }
        }
        _filterNameCache.put(name, rv);
        return rv;
    }

    /**
     * <p>Note that filtering each path element individually may lead to things going in the wrong
     * place if there are duplicates in intermediate path elements after filtering.
     *
     * @param base the directory the path is created under
     * @param names the unfiltered path elements, each passed through the name
     *              filter in turn
     * @param areFilesPublic whether to create plain files, readable by other users,
     *                       rather than private ones
     * @return the file at the end of the created path
     * @throws IOException if a directory or file in the path cannot be created
     */
    private File createFileFromNames(File base, List<String> names, boolean areFilesPublic)
            throws IOException {
        File f = null;
        Iterator<String> it = names.iterator();
        while (it.hasNext()) {
            String origName = it.next();
            String name = optFilterName(origName);
            if (it.hasNext()) {
                // Another dir in the hierarchy.
                if (areFilesPublic) {
                    f = new File(base, name);
                } else {
                    f = new SecureFile(base, name);
                }
                if (!f.mkdir() && !f.isDirectory()) {
                    throw new IOException("Could not create directory " + f);
                }
                base = f;
            } else {
                // The final element (file) in the hierarchy.
                if (areFilesPublic) {
                    f = new File(base, name);
                } else {
                    f = new SecureFile(base, name);
                }
                if (!f.exists() && !f.createNewFile()) {
                    throw new IOException("Could not create file " + f);
                }
                // If preserveFileNames is on and the original name differed from the filtered
                // name, the file was created with the safe fallback name above. Log a warning.
                if (_preserveFileNames && !origName.equals(name)) {
                    String msg = "[Snark] Filename contained illegal characters, using safe fallback: " + origName + " -> " + name;
                    if (_log.shouldWarn())
                        _log.warn(msg);
                    if (listener != null) {
                        listener.addMessage(msg);
                    }
                }
            }
        }
        return f;
    }

    /**
     * <p>Builds a file path under the given base from filtered path elements,
     * without creating anything on disk.
     *
     * @param base the directory the path is built under
     * @param names the unfiltered path elements, each passed through the name
     *              filter in turn
     * @return the composed File, which does not exist on disk
     * @since 0.9.71+
     */
    private File buildFilePath(File base, List<String> names) {
        File f = base;
        for (String name : names) {
            f = new File(f, optFilterName(name));
        }
        return f;
    }

    /**
     * <p>Recreates a missing file at its active location (the staging dir while
     * incomplete, the data dir otherwise).
     *
     * @param tf the file to recreate
     * @throws IOException if the file cannot be created
     * @since 0.9.71+
     */
    private void recreateFile(TorrentFile tf) throws IOException {
        File f = tf.RAFfile;
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not create directory " + parent);
        }
        // test for existence first: createNewFile() answers false for a file that is
        // already there, but on some filesystems it throws a permission IOE for one
        // instead, which would abort a recheck of an existing file
        if (!f.exists() && !f.createNewFile()) {
            throw new IOException("Could not create file " + f);
        }
    }

    /**
     * <p>The base file or directory.
     *
     * @return the base this storage was opened with
     * @since 0.9.15
     */
    public File getBase() {
        return _base;
    }

    /**
     * <p>The directory this torrent's incomplete files are staged in while
     * downloading, or null when the staging feature is disabled. Paths
     * inside it mirror the data-directory layout of the torrent.
     *
     * @return the staging base directory, or null when staging is disabled
     * @since 0.9.71+
     */
    public File getStagingDir() {
        return _stagingBase;
    }

    /**
     * <p>Lists a directory within the torrent, merging the staging tree while
     * the download is incomplete, so completed files already moved to the
     * data directory and files still staged in the temp dir both appear.
     * Entries are deduplicated by name, data-directory entries first.
     *
     * @param pathInTorrent the directory path within the torrent, "/" or empty for the root
     * @return the merged children, or null if neither tree contains the directory
     * @since 0.9.71+
     */
    public File[] listMerged(String pathInTorrent) {
        boolean root = pathInTorrent.equals("/") || pathInTorrent.isEmpty();
        File dataDir = root ? _base : new File(_base, pathInTorrent);
        File[] data = dataDir.isDirectory() ? dataDir.listFiles() : null;
        if (_stagingBase == null || complete()) {
            return data;
        }
        File stagingDir = root ? _stagingBase : new File(_stagingBase, pathInTorrent);
        File[] staging = stagingDir.isDirectory() ? stagingDir.listFiles() : null;
        if (staging == null || staging.length == 0) {
            return data;
        }
        if (data == null || data.length == 0) {
            return staging;
        }
        Set<String> names = new HashSet<>(data.length);
        for (File f : data) {
            names.add(f.getName());
        }
        List<File> merged = new ArrayList<>(data.length + staging.length);
        for (File f : data) {
            merged.add(f);
        }
        for (File f : staging) {
            if (names.add(f.getName())) {
                merged.add(f);
            }
        }
        return merged.toArray(new File[merged.size()]);
    }

    /**
     * <p>Does not include directories. Unsorted.
     *
     * <p>In staging mode, returns the final data-directory location of each
     * file, even while the data is still being written to the staging dir.
     *
     * @return a new List
     * @since 0.9.15
     */
    public List<File> getFiles() {
        List<File> rv = new ArrayList<>(_torrentFiles.size());
        for (TorrentFile tf : _torrentFiles) {
            rv.add(tf.finalFile);
        }
        return rv;
    }

    /**
     * <p>Does not include directories.
     *
     * @return the file count
     * @since 0.9.23
     */
    public int getFileCount() {
        return _torrentFiles.size();
    }

    /**
     * <p>
     * Includes the base for a multi-file torrent. Sorted bottom-up for easy deletion. Slow. Use for
     * deletion only.
     *
     * @return a new Set or null for a single-file torrent
     * @since 0.9.15
     */
    public SortedSet<File> getDirectories() {
        if (!_base.isDirectory()) return null;
        SortedSet<File> rv = new TreeSet<>(Collections.reverseOrder());
        rv.add(_base);
        for (TorrentFile tf : _torrentFiles) {
            File f = tf.finalFile;
            do {
                f = f.getParentFile();
            } while (f != null && rv.add(f));
        }
        return rv;
    }

    /**
     * <p>Removes all partially downloaded data from the staging directory for
     * this torrent. No-op when the staging feature is disabled.
     *
     * @since 0.9.71+
     */
    public void deleteStagingData() {
        if (_stagingBase == null) {
            return;
        }
        // remove any empty dirs too; only the torrent's own subdir is touched
        if (FileUtil.rmdir(_stagingBase, false)) {
            if (_log.shouldInfo()) {
                _log.info("[Snark] Deleted staging data: " + _stagingBase);
            }
        } else if (_log.shouldWarn()) {
            _log.warn("[Snark] Unable to delete staging data: " + _stagingBase);
        }
    }

    /**
     * <p>Delete the staging directories a completed file left behind, working up from
     * the directory the file used to sit in and stopping at the torrent's staging
     * root, which the caller removes with {@link #deleteIfEmpty(File)}.
     *
     * <p>A multi-file torrent's staging tree mirrors the torrent's directory
     * layout, so copying the last file out of a subdirectory leaves that
     * subdirectory, and every one above it, sitting in the staging folder for the
     * life of the router. Only empty directories are removed, so a subdirectory
     * still holding an unfinished file is left alone.
     *
     * @param dir the directory to start at - the parent of the file just moved out
     * @param root the torrent's staging root, never deleted here
     * @return how many directories were removed, 0 if none were
     * @since 0.9.72+
     */
    static int pruneEmptyDirs(File dir, File root) {
        int removed = 0;
        File current = dir;
        while (current != null && !current.equals(root) &&
               current.toPath().startsWith(root.toPath())) {
            if (!deleteIfEmpty(current)) {
                break;
            }
            removed++;
            current = current.getParentFile();
        }
        return removed;
    }

    /**
     * <p>Remove the staging folders a completed file left behind: the folders that
     * held it, then the torrent's own staging folder once nothing is staged in it.
     * This is what {@code copyOnce()} calls after it deletes the staging copy of a
     * file it has moved to the data directory.
     *
     * @param workFile the staging file that was just deleted
     * @param base the torrent's staging root
     * @return true if the torrent's staging folder itself was removed
     * @since 0.9.72+
     */
    static boolean pruneStagingTree(File workFile, File base) {
        pruneEmptyDirs(workFile.getParentFile(), base);
        return deleteIfEmpty(base);
    }

    /**
     * <p>Delete a directory, but only when it holds nothing. A directory that is
     * missing, unreadable, or still holds an entry is left in place, which is what
     * makes this safe to call from several copy threads over the same tree.
     *
     * @param dir the directory to remove
     * @return true if the directory is gone
     * @since 0.9.72+
     */
    static boolean deleteIfEmpty(File dir) {
        String[] entries = dir.list();
        return entries != null && entries.length == 0 && dir.delete();
    }

    /**
     * <p>Blocking. Holds lock. Recommend running only when stopped. Caller should thread. Calls
     * listener.setWantedPieces() on completion if anything changed.
     *
     * @return true if anything changed, false otherwise
     * @throws IOException if the recheck cannot read or create the torrent's files
     * @since 0.9.23
     */
    public boolean recheck() throws IOException {
        boolean changed = checkCreateFiles(true);
        // files may have been recreated in the staging dir; move any complete ones
        checkFileCompletions();
        if (listener != null && changed) listener.setWantedPieces(this);
        return changed;
    }

    /**
     * <p>
     * This is called at the beginning, and at presumed completion, so we have to be careful about
     * locking.
     *
     * @param recheck if true, this is a check after we downloaded the last piece, and we don't
     *                modify the global bitfield unless the check fails.
     * @return true if changed (only valid if recheck == true)
     * @throws IOException if a file cannot be read, or the wait to check is interrupted
     */
    private boolean checkCreateFiles(boolean recheck) throws IOException {
        return checkCreateFiles(recheck, null);
    }

    /**
     * <p>Worker threads for a parallel piece verification: the i2psnark.verifyThreads property
     * when set, otherwise scaled to the CPU count (at least 4).
     *
     * @param ctx the context supplying the i2psnark.verifyThreads property
     * @return the configured thread count, or the CPU-derived default when the property is unset
     */
    static int getVerifyThreads(I2PAppContext ctx) {
        int configured = ctx.getProperty("i2psnark.verifyThreads", 0);
        return configured > 0 ? configured : DEFAULT_VERIFY_THREADS;
    }

    /**
     * <p>Variant that skips hashing pieces marked trusted, for resuming with a partially trusted
     * saved state.
     *
     * @param recheck if true, this is a check after we downloaded the last piece, and we don't
     *                modify the global bitfield unless the check fails
     * @param pieceTrusted array indexed by piece, or null to hash everything
     * @return true if changed (only valid if recheck == true)
     * @throws IOException if a file cannot be read, or the wait to check is interrupted
     */
    private boolean checkCreateFiles(boolean recheck, boolean[] pieceTrusted) throws IOException {
        try {
            _checkSemaphore.acquire();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting to check storage", ie);
        }
        try {
            synchronized (this) {
                _isChecking = true;
                try {
                    return locked_checkCreateFiles(recheck, pieceTrusted);
                } finally {
                    _isChecking = false;
                }
            }
        } finally {
            _checkSemaphore.release();
        }
    }

    /**
     * <p>Check the pieces, reporting whether anything changed.
     *
     * @param recheck if true, this is a check after we downloaded the last piece, and we don't
     *                modify the global bitfield unless the check fails
     * @param pieceTrusted array indexed by piece, or null to hash everything
     * @return true if changed (only valid if recheck == true)
     * @throws IOException if a file cannot be read while hashing
     */
    private boolean locked_checkCreateFiles(boolean recheck, boolean[] pieceTrusted) throws IOException {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        _checkProgress.set(0);
        // Whether we are resuming or not,
        // if any of the files already exists we assume we are resuming.
        boolean resume = false;

        _probablyComplete = true;
        // use local variables during the check
        int need = metainfo.getPieces();
        if (pieceTrusted != null) {
            for (boolean trusted : pieceTrusted) {
                if (trusted) {
                    need--;
                }
            }
        }
        BitField bfield;
        if (recheck) {
            bfield = new BitField(need);
        } else {
            bfield = bitfield;
        }

        // Make sure all files are available and of correct length
        // The files should all exist as they have been created with zero length by
        // createFilesFromNames()
        long lengthProgress = 0;
        // Files with nothing on disk are counted and reported once after the loop.
        // A zero-length file is the normal state of a file the download has not
        // written yet, and of a staging dir a restart cleared (a tmpfs temp dir
        // does not survive a reboot), so one error per file was noise: a torrent
        // with hundreds of files buried the log in "repairing corruption".
        int emptyFiles = 0;
        int deletedFiles = 0;
        long resetBytes = 0;
        int repairedFiles = 0;
        long repairedBytes = 0;
        for (int i = 0; i < _torrentFiles.size(); i++) {
            TorrentFile tf = _torrentFiles.get(i);
            if (tf.isPadding) {
                // Padding is never on disk; skip the length check and allocation
                lengthProgress += tf.length;
                continue;
            }
            long length = tf.RAFfile.length();
            lengthProgress += tf.length;
            boolean exists = tf.RAFfile.exists();
            if (exists && length == tf.length) {
                // no storageAllocated here - the shared path below calls
                // allocateFile(), which reports the allocation; firing it
                // in both places double-counted every full-length file
                _checkProgress.set(0);
                // a file that is already at its full length is assumed to hold the data
                // its piece hashes describe, so it is hashed but not reallocated
                resume = true;
            } else if (length == 0) {
                if (!exists) {
                    // File should exist when we get here, but could have vanished
                    // and we're now doing a recheck. Recreate at the active
                    // location (staging dir while incomplete, data dir otherwise).
                    recreateFile(tf);
                    deletedFiles++;
                    resetBytes += tf.length;
                    if (_log.shouldDebug()) {
                        _log.debug("Recreating vanished file " + tf.name + " -> zero length");
                    }
                } else {
                    emptyFiles++;
                    resetBytes += tf.length;
                }
            }
            changed = true;
            synchronized (tf) {
                allocateFile(tf);
                // close as we go so we don't run out of file descriptors
                try {
                    tf.closeRAF();
                } catch (IOException ioe) { /* ignored */ }
            }
            if (!resume) {
                _checkProgress.set((int) (pieces * lengthProgress / total_length));
            } else {
                if (tf.length != length) {
                    // Only a file with some bytes in it, short of (or longer than)
                    // its declared length, is a partial write worth reporting; a
                    // zero-length file is already counted above as empty.
                    if (length > 0) {
                        repairedFiles++;
                        repairedBytes += Math.abs(tf.length - length);
                    }
                    if (_log.shouldDebug()) {
                        _log.debug("Resizing file " + tf.name + " -> expected: " + tf.length
                                   + " found: " + length);
                    }
                }
                changed = true;
                resume = true;
                _checkProgress.set(0);
                _probablyComplete = false; // to force RW
                synchronized (tf) {
                    RandomAccessFile raf = tf.checkRAF();
                    raf.setLength(tf.length);
                    try {
                        tf.closeRAF();
                    } catch (IOException ioe) { /* ignored */ }
                }
            }
        }

        // One line for the whole pass, not one per file. Only when resuming: for
        // a new download every file is empty, and that is not worth reporting.
        if (resume && (emptyFiles > 0 || deletedFiles > 0)) {
            reportCheckFinding(
                    resetSummary(
                            _base.getName(), emptyFiles, deletedFiles, resetBytes, _stagingBase));
        }
        if (repairedFiles > 0) {
            reportCheckFinding(repairSummary(_base.getName(), repairedFiles, repairedBytes));
        }

        // Check which pieces match and which don't
        if (resume) {
            // verify in windows capped at VERIFY_BUFSIZE, never allocating a whole
            // piece-sized buffer (piece_size can be 64MB+ on large-piece torrents);
            // hash pieces on verify-thread workers in parallel, but apply results
            // in piece order so bitfield, progress and callbacks stay deterministic
            boolean[] padOnly = new boolean[pieces];
            int[] lengths = new int[pieces];
            for (int i = 0; i < pieces; i++) {
                long pieceStart = (long) i * piece_size;
                lengths[i] = (int) Math.min(piece_size, total_length - pieceStart);
                if (pieceTrusted == null) {
                    // pad-only pieces hash as zeros (BEP 47), never on disk: skip hashing
                    padOnly[i] = isPaddingPiece(pieceStart);
                }
            }
            final Object lock = new Object();
            final boolean[] verified = new boolean[pieces];
            final boolean[] done = new boolean[pieces];
            final AtomicInteger nextPiece = new AtomicInteger();
            final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
            int threads = Math.min(pieces, getVerifyThreads(ctx));
            Thread[] workers = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                final byte[] buf = new byte[Math.min(piece_size, VERIFY_BUFSIZE)];
                workers[t] =
                        new I2PAppThread(
                                new Runnable() {
                                    public void run() {
                                        while (err.get() == null) {
                                            int i = nextPiece.getAndIncrement();
                                            if (i >= pieces) {
                                                break;
                                            }
                                            if (padOnly[i]
                                                    || (pieceTrusted != null && pieceTrusted[i])) {
                                                continue;
                                            }
                                            boolean ok;
                                            try {
                                                ok = checkPieceHash(i, buf, lengths[i]);
                                            } catch (Throwable t) {
                                                err.compareAndSet(null, t);
                                                synchronized (lock) {
                                                    lock.notifyAll();
                                                }
                                                break;
                                            }
                                            synchronized (lock) {
                                                verified[i] = ok;
                                                done[i] = true;
                                                lock.notifyAll();
                                            }
                                        }
                                    }
                                },
                                "SnarkVerify",
                                true);
                workers[t].start();
            }
            int next = 0;
            while (next < pieces) {
                if (pieceTrusted != null && pieceTrusted[next]) {
                    // trusted: saved state says complete, no callback
                    _checkProgress.set(next);
                    next++;
                    continue;
                }
                if (!padOnly[next]) {
                    synchronized (lock) {
                        // wait for the worker's result; a false result (bad hash) is still a
                        // completion, so track "done" separately from the verified value
                        while (!done[next] && err.get() == null) {
                            try {
                                lock.wait();
                            } catch (InterruptedException ie) {
                                // ignore: checks run to completion, like the old serial loop
                            }
                        }
                    }
                }
                if (err.get() != null) {
                    break;
                }
                if (padOnly[next] || verified[next]) {
                    bfield.set(next);
                    need--;
                    if (listener != null) {
                        listener.storageChecked(this, next, true);
                    }
                } else {
                    bfield.clear(next);
                    if (listener != null) {
                        listener.storageChecked(this, next, false);
                    }
                }
                _checkProgress.set(next);
                next++;
            }
            for (Thread worker : workers) {
                try {
                    worker.join();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            if (err.get() != null) {
                Throwable t = err.get();
                if (t instanceof IOException) {
                    throw (IOException) t;
                }
                throw new IOException("Error checking storage", t);
            }
            // close as we go was order-dependent; close all now that the parallel check is done
            for (TorrentFile tf : _torrentFiles) {
                try {
                    tf.closeRAF();
                } catch (IOException ioe) { /* ignored */ }
            }
        }

        _checkProgress.set(pieces);
        _probablyComplete = complete();

        boolean rv = false;
        if (recheck) {
            // do this here so we don't confuse the user during checking;
            // needed and the bitfield swap move together under one lock
            synchronized (_bitfieldLock) {
                needed = need;
                rv = !bfield.equals(bitfield);
                bitfield = bfield;
            }
        } else {
            needed = need;
        }

        if (listener != null) {
            listener.storageAllChecked(this);
            if (needed <= 0) {
                listener.storageCompleted(this);
            }
        }
        return rv;
    }

    /**
     * <p>Reports one finding from a check pass to the UI, to stdout for a
     * standalone run, and to the log at warning level. A pass reports once for
     * the whole torrent, never once per file, so a torrent with hundreds of
     * files cannot bury the log in per-file noise.
     *
     * @param msg the finding to report
     * @since 0.9.72+
     */
    private void reportCheckFinding(String msg) {
        if (listener != null) {
            listener.addMessage(msg);
        }
        if (!I2PAppContext.getGlobalContext().isRouterContext()) {
            System.out.println(" • " + msg);
        }
        if (_log.shouldWarn())
            _log.warn(msg);
    }

    /**
     * <p>Builds the single line a check pass reports for files that have no data
     * on disk. This is not corruption: a zero-length file is the normal state
     * of a file the download has not written yet, and of a staging directory a
     * restart cleared, as a tmpfs temp dir does not survive a reboot. The files
     * are re-allocated and their pieces re-downloaded.
     *
     * @param baseName the torrent's base name, so the reader knows which torrent
     * @param emptyFiles files present at zero length
     * @param deletedFiles files that were missing and have been recreated
     * @param bytes total declared length of the files being reset
     * @param stagingDir the staging dir, or null when staging is disabled
     * @return the summary line, with the staging dir on a continuation line
     * @since 0.9.72+
     */
    static String resetSummary(
            String baseName, int emptyFiles, int deletedFiles, long bytes, File stagingDir) {
        int files = emptyFiles + deletedFiles;
        StringBuilder buf = new StringBuilder(192);
        buf.append("Resuming \"")
                .append(baseName)
                .append("\" -> ")
                .append(files)
                .append(files == 1 ? " file" : " files")
                .append(" (")
                .append(DataHelper.formatSize2(bytes))
                .append(") ")
                .append(files == 1 ? "has" : "have")
                .append(" no data on disk");
        if (deletedFiles > 0) {
            buf.append(" * Deleted: ").append(deletedFiles);
        }
        buf.append(" * They will be downloaded again")
                // The staging dir names its path, a single value that cannot be
                // split, so it takes a continuation line of its own rather than
                // joining the tally and pushing the line past the log width.
                .append("\n* ")
                .append(stagingState(stagingDir));
        return buf.toString();
    }

    /**
     * <p>How the staging directory looks to a check pass, so a reader can tell a
     * wiped tmpfs temp dir from a plain partial download.
     *
     * @param stagingDir the staging dir, or null when staging is disabled
     * @return a prose key: value segment naming the directory and its state
     */
    private static String stagingState(File stagingDir) {
        if (stagingDir == null) {
            return "Staging: disabled";
        }
        if (!stagingDir.isDirectory()) {
            return "Staging: " + stagingDir + " (missing, a tmpfs temp dir is cleared at restart)";
        }
        String[] children = stagingDir.list();
        if (children == null) {
            return "Staging: " + stagingDir + " (unreadable)";
        }
        if (children.length == 0) {
            return "Staging: " + stagingDir + " (empty)";
        }
        return "Staging: " + stagingDir;
    }

    /**
     * <p>Builds the single line a check pass reports for files that hold some
     * bytes but are short of, or longer than, the length the torrent declares.
     * Those are real partial writes, resized back to the declared length so
     * their pieces can be re-verified and re-downloaded.
     *
     * @param baseName the torrent's base name
     * @param files how many files were resized
     * @param bytes total bytes added or removed by the resize
     * @return the summary line
     * @since 0.9.72+
     */
    static String repairSummary(String baseName, int files, long bytes) {
        return "Repairing \""
                + baseName
                + "\" -> "
                + files
                + (files == 1 ? " file" : " files")
                + " with a partial length ("
                + DataHelper.formatSize2(bytes)
                + ") resized to the declared length";
    }

    /**
     * <p>BEP 47: true if the piece lies entirely within padding files, so it hashes as zeros.
     *
     * @param pieceStart the byte offset the piece begins at
     * @return true if the whole piece range is padding
     */
    private boolean isPaddingPiece(long pieceStart) {
        return metainfo.isRangePadding(
                pieceStart, (int) Math.min(piece_size, total_length - pieceStart));
    }

    /**
     * <p>Whether the device this storage writes to is known to be solid state, null until
     * something asks. Asked once per torrent: the read is cheap, but it is still a read, and
     * every file of one torrent sits on the same device.
     */
    private volatile Boolean _solidState;

    /**
     * <p>Whether the storage device is solid state, where a fragmented file costs nothing and the
     * zero-fill that un-sparses one costs the file's whole length in writes.
     *
     * <p>ARM is taken as a proxy for solid state, as it always has been - those boards run
     * eMMC or an SSD, and real SSD detection is nearly impossible. On anything else the kernel
     * is asked directly: the mount holding our data directory names its block device, and that
     * device publishes whether it spins. Whatever the kernel does not answer - a network
     * mount, a tmpfs, a system without sysfs - counts as spinning, so a host we cannot read
     * keeps the defragmenting behaviour it has always had.
     *
     * @return true when the device is known not to spin
     * @since 0.9.72+
     */
    boolean isSolidState() {
        if (_isARM) return true;
        Boolean cached = _solidState;
        if (cached != null) return cached.booleanValue();
        boolean solid = false;
        try {
            List<String> mounts =
                    Files.readAllLines(Paths.get(MOUNTINFO), StandardCharsets.UTF_8);
            solid = rotationalFlag(blockDevice(_base.getCanonicalPath(), mounts)) == 0;
        } catch (IOException ioe) {
            // no mount table to read, so treat the device as spinning
        }
        _solidState = Boolean.valueOf(solid);
        return solid;
    }

    /**
     * <p>The block device the mount holding a path sits on, which is the device whose queue
     * publishes whether it spins.
     *
     * @param path the absolute and resolved path to look up
     * @param mountinfo the lines of the kernel's mount table
     * @return the device as <code>major:minor</code>, or null if no listed mount holds the path
     * @since 0.9.72+
     */
    static String blockDevice(String path, List<String> mountinfo) {
        String dev = null;
        int best = -1;
        for (String line : mountinfo) {
            // mountID parentID major:minor root mountpoint options ... - fstype source superopts
            String[] f = line.split(" ");
            if (f.length < 5 || !_devNumber.matcher(f[2]).matches()) continue;
            String mount = f[4];
            if (mount.length() > best && covers(mount, path)) {
                best = mount.length();
                dev = f[2];
            }
        }
        return dev;
    }

    /**
     * <p>Whether a mount point holds a path: the path is the mount itself or something below it,
     * never a longer name that merely starts with the same letters.
     *
     * @param mount the mount point as the kernel lists it
     * @param path the path to test
     * @return true if the mount holds the path
     */
    private static boolean covers(String mount, String path) {
        if ("/".equals(mount)) return true;
        if (!path.startsWith(mount)) return false;
        return path.length() == mount.length() || path.charAt(mount.length()) == '/';
    }

    /**
     * <p>Whether the kernel says a block device spins.
     *
     * @param dev the device as <code>major:minor</code>, or null
     * @return 0 for solid state, 1 for a spinning disk, -1 when there is no answer
     * @since 0.9.72+
     */
    static int rotationalFlag(String dev) {
        if (dev == null || !_devNumber.matcher(dev).matches()) return -1;
        int flag = readFlag(SYS_BLOCK + dev + "/queue/rotational");
        if (flag < 0) {
            // a partition has no queue of its own, the disk underneath it does
            flag = readFlag(SYS_BLOCK + dev + "/../queue/rotational");
        }
        return flag;
    }

    /**
     * <p>Reads one sysfs flag file.
     *
     * @param file the file to read
     * @return the parsed flag, -1 if the file is not there or does not hold one
     */
    private static int readFlag(String file) {
        try {
            return parseRotationalFlag(
                    new String(Files.readAllBytes(Paths.get(file)), StandardCharsets.UTF_8));
        } catch (IOException ioe) {
            return -1;
        }
    }

    /**
     * <p>The rotational flag as the kernel writes it.
     *
     * @param text the contents of the flag file
     * @return 1 for a spinning disk, 0 for solid state, -1 for anything else
     * @since 0.9.72+
     */
    static int parseRotationalFlag(String text) {
        String t = text.trim();
        if ("1".equals(t)) return 1;
        if ("0".equals(t)) return 0;
        return -1;
    }

    /**
     * <p>Whether a file gets un-sparsed by being written full of zeros: only a file that was
     * empty before we extended it, only when preallocation is configured on, and only on a
     * device where fragmentation is a cost worth paying to avoid.
     *
     * @param wasEmpty true if the file held nothing before being extended to its full length
     * @param preallocate true if preallocation is configured on
     * @param windows true if running on Windows, which zero-fills as it writes anyway
     * @param solidState true if the device is known not to spin
     * @return true if the file should be ballooned with zeros
     * @since 0.9.72+
     */
    static boolean shouldBalloon(boolean wasEmpty, boolean preallocate, boolean windows,
                                 boolean solidState) {
        return wasEmpty && preallocate && !windows && !solidState;
    }

    /**
     * <p>Extend one torrent file to its full length and report it to the listener, so that reads
     * don't fail with an IOE before the piece arrives.
     *
     * @param tf the file to extend
     * @throws IOException on allocation failure
     */
    private void allocateFile(TorrentFile tf) throws IOException {
        tf.allocateFile();
        if (listener != null) {
            listener.storageCreateFile(this, tf.name, tf.length);
            listener.storageAllocated(this, tf.length);
        }
    }

    /**
     * <p>Closes the Storage and makes sure that all RandomAccessFiles are closed. The Storage is
     * unusable after this. Queued staging copies are dropped, and the copy pool
     * is stopped, before the handles go away.
     */
    @Override
    public void close() throws IOException {
        ExecutorService executor = _copyExecutor;
        if (executor != null) {
            // Stop the copies first: a copy reads the file's open RAF, so a
            // queued copy starting after the handles are closed would fail, and
            // shutdownNow() drops what is still queued.
            executor.shutdownNow();
        }
        for (TorrentFile tf : _torrentFiles) {
            try {
                tf.closeRAF();
            } catch (IOException ioe) {
                _log.error("[Snark] Error closing " + tf, ioe);
            }
        }
        changed = false;
    }

    /**
     * <p>Returns a byte array containing a portion of the requested piece or null if the storage
     * doesn't contain the piece yet.
     *
     * @param piece the zero-based index of the piece
     * @param off the offset within the piece where the returned data starts, in bytes
     * @param len the number of piece bytes to return
     * @return the requested bytes, or null when the piece is not held yet
     * @throws IOException if the piece cannot be read from storage
     */
    public ByteArray getPiece(int piece, int off, int len) throws IOException {
        if (!bitfield.get(piece)) {
            return null;
        }

        I2PAppContext ctx = I2PAppContext.getGlobalContext();

        // Catch a common place for OOMs esp. on 1MB pieces
        ByteArray rv;
        byte[] bs;
        // The chunk size can change while we run, so the size is taken once here; the
        // buffer's own length is what decides the release, so a change between the two
        // drops the buffer instead of putting it in a pool of a different size. The
        // pool itself is only asked for when the request is a whole chunk - resolving
        // it takes a global lock, and this is the per-request path.
        int partsize = PeerState.PARTSIZE;
        try {
            // Will be restored to cache in Message.sendMessage()
            if (len == partsize) {
                rv = PeerState.blockCache(partsize).acquire();
            } else {
                rv = new ByteArray(new byte[len]);
            }
        } catch (OutOfMemoryError oom) {
            String msg = "Out of memory, can't honor request for piece " + piece;
            if (!ctx.isRouterContext()) {
                System.out.println(" • " + msg);
            }
            if (_log.shouldWarn()) {
                // No trace: the allocation site is this method, and the piece request
                // it could not honor is what a reader needs.
                _log.warn(pieceBufferFailRow(piece, Log.errorSegment(oom)));
            }
            return null;
        }
        bs = rv.getData();
        try {
            getUncheckedPiece(piece, bs, off, len);
        } catch (IOException ioe) {
            // the buffer is only handed back to the cache by
            // Message.sendMessage() on success; a failed read must release
            // it here or every error permanently drains the static cache
            if (bs.length == partsize) {
                PeerState.blockCache(partsize).release(rv);
            }
            throw ioe;
        }
        setActivity();
        return rv;
    }

    /**
     * <p>The row for a piece buffer the heap could not provide - which piece the request
     * was for, and the error's own words. No stack trace is worth a row here: the
     * allocation site is this method, and the piece that went unserved is what a reader
     * needs to know what the download does next.
     * <p>The finding and the piece number fit one line for any piece count a torrent
     * actually reaches, with the error below when its words are longer than that.
     *
     * @param piece the piece whose buffer could not be allocated
     * @param errorWords the failure as one bare segment, from {@link Log#errorSegment}
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String pieceBufferFailRow(int piece, String errorWords) {
        return Log.packRow("[Snark] Piece buffer allocation failed -> Dropping the request",
                           "Piece: " + piece, errorWords);
    }

    /**
     * <p>Write a (hash-verified) partial piece to the data files.
     *
     * @param pp the verified partial piece to write
     * @param piece the piece number
     * @param shouldPreallocate whether to balloon sparse files
     * @param forceRW if true, open the data files read-write even when the
     *                storage thinks they are complete, and try to make them writable
     *                if permissions deny it.  Without this, {@link TorrentFile#checkRAF()} opens files
     *                read-only for a complete torrent, and the write (or the
     *                pre-allocation ballooning) then fails with EBADF on a healthy
     *                disk.
     * @throws IOException when some storage related error occurs.
     * @since 0.9.71+
     */
    private void writePiece(
            PartialPiece pp, int piece, boolean shouldPreallocate, boolean forceRW) throws IOException {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        // Early typecast, avoid possibly overflowing a temp integer
        FileCursor fc = new FileCursor((long) piece * (long) piece_size);
        int written = 0;
        int length = metainfo.getPieceLength(piece);
        while (written < length) {
            int need = length - written;
            int len = fc.chunk(need);
            TorrentFile tf = fc.getFile();
            if (tf.isPadding) {
                // Padding never touches disk; the piece hash already verified it as zeros
                written += len;
                fc.advance(len, need);
                continue;
            }
            // Decide under the file monitor, then balloon outside it. The pass
            // takes the monitor once per block; holding it here across the
            // whole file would stall every other read and write of the file for
            // the length of the pass.
            boolean balloon = false;
            boolean awaitPass = false;
            synchronized (tf) {
                if (tf.isSparse && shouldPreallocate) {
                    /*
                     * If the file is a newly created sparse file, AND we aren't skipping it,
                     * balloon it with all zeros to un-sparse it by allocating the space.
                     * Obviously this could take a while. Once we have written to it,
                     * it isn't empty/sparse any more.
                     */
                    if (tf.priority >= 0) {
                        // Claim the pass before releasing the monitor: a second
                        // pass over the same file would zero over data the
                        // first one's writer had already put in.
                        if (tf._ballooning) {
                            awaitPass = true;
                        } else {
                            tf._ballooning = true;
                            balloon = true;
                        }
                    } else {
                        tf.isSparse = false;
                    }
                } else if (_log.shouldInfo() && !tf._preallocNoticeLogged) {
                    // once per file, not once per piece written through it
                    tf._preallocNoticeLogged = true;
                    String msg = "Not pre-allocating file: " + tf
                                 + (shouldPreallocate ? " -> File is not sparse"
                                                      : " -> Disabled by configuration");
                    _log.info("[Snark] " + msg);
                    if (!ctx.isRouterContext()) {
                        System.out.println(" • " + msg);
                    }
                }
            }
            if (balloon) {
                if (_log.shouldInfo()) {
                    String msg = "Pre-allocating file: " + tf;
                    _log.info("[Snark] " + msg);
                    if (!ctx.isRouterContext()) {
                        System.out.println(" • " + msg);
                    }
                }
                try {
                    tf.balloonFile();
                } catch (IOException ioe) {
                    closeAfterFailure(tf, ioe);
                }
            } else if (awaitPass) {
                // Another writer's pass is running on this file; the write
                // below must not race its zero-fill.
                tf.awaitBalloon();
            }
            synchronized (tf) {
                try {
                    RandomAccessFile raf = tf.checkRAF(forceRW);
                    raf.seek(fc.getOffset());
                    pp.write(raf, written, len);
                } catch (IOException ioe) {
                    closeAfterFailure(tf, ioe);
                }
            }
            written += len;
            fc.advance(len, need);
        }
    }

    /**
     * <p>Closes the file's handle after a failed write or a failed pre-allocation,
     * then rethrows with the file named. The original exception rarely carries
     * the path, and both the log and the caller's recovery need it.
     *
     * @param tf the file whose handle is to be closed
     * @param ioe the failure to report as the cause
     * @throws IOException always, naming the file and caused by ioe
     * @since 0.9.72+
     */
    private static void closeAfterFailure(TorrentFile tf, IOException ioe) throws IOException {
        try {
            tf.closeRAF();
        } catch (IOException ioe2) { /* ignored */ }
        // get the file name in the logs
        IOException ioe2 = new IOException("Error writing " + tf.RAFfile.getAbsolutePath());
        ioe2.initCause(ioe);
        throw ioe2;
    }

    /**
     * <p>
     * Put the piece in the Storage if it is correct. Warning - takes a LONG time if complete as it.
     *
     * @param pp the received piece data, which is hashed against the metainfo to verify it
     * @return true if the piece was correct (sha metainfo hash matches), otherwise false.
     * @throws IOException when some storage related error occurs.
    */
    public boolean putPiece(PartialPiece pp) throws IOException {
        int piece = pp.getPiece();
        boolean shouldPreallocate = _util.getPreallocateFiles();
        try {
            synchronized (_bitfieldLock) {
                if (bitfield.get(piece)) return true; // No need to store twice.
            }

            // TODO alternative - check hash on the fly as we write to the file,
            // to save another I/O pass
            boolean correctHash = metainfo.checkPiece(pp);
            if (!correctHash) {
                if (listener != null) {
                    listener.storageChecked(this, piece, false);
                }
                return false;
            }

            try {
                writePiece(pp, piece, shouldPreallocate, true);
            } catch (IOException ioe) {
                // Rectify before giving up.  The failure is often a stale
                // read-only handle: when the storage thinks the file is
                // complete, checkRAF() opens it "r", and any write (piece data
                // or pre-allocation ballooning) then fails with EBADF on a
                // perfectly healthy disk.  Close, try to make the file
                // writable, and retry the whole write once with a forced RW
                // reopen.
                if (_log.shouldWarn()) {
                    _log.warn("[Snark] Write failed on piece " + piece + " for "
                              + metainfo.getName() + " - retrying with forced RW reopen: " + ioe);
                }
                writePiece(pp, piece, shouldPreallocate, true);
            }
        } finally {
            pp.release();
        }

        setActivity();

        // Do this after the write, so we know it succeeded, and we don't set the
        // needed count to zero, which would cause checkRAF() to open the file readonly.
        boolean complete = false;
        synchronized (_bitfieldLock) {
            if (!bitfield.get(piece)) {
                bitfield.set(piece);
                needed--;
                complete = needed == 0;
            }
        }
        // tell listener after counts are updated
        if (listener != null) {
            listener.storageChecked(this, piece, true);
        }

        if (complete) {
            // do we also need to close all of the files and reopen
            // them readonly?

            // Make the piece data durable before the "complete" state (and
            // the resume bitfile trusted on restart) is recorded, so a power
            // loss cannot leave a trusted-complete torrent with unflushed
            // pieces
            syncAllRAFs();

            // Do a complete check to be sure.
            // Temporarily resets the 'needed' variable and 'bitfield', then call
            // checkCreateFiles() which will set 'needed' and 'bitfield'
            // and also call listener.storageCompleted() if the double-check
            // was successful.
            checkCreateFiles(true);
            if (needed > 0) {
                if (listener != null) listener.setWantedPieces(this);
                if (_log.shouldWarn()) {
                    _log.warn("[Snark] WARNING: Not really done, missing " + needed + " pieces");
                }
            }
        }
        // Move any file whose pieces are all downloaded out of the staging dir
        checkFileCompletions();
        return true;
    }

    /**
     * <p>Moves any file whose pieces are all downloaded out of the staging
     * directory into the data directory. No-op when the staging feature is
     * disabled.
     *
     * <p>Called after every piece write and after checks/rechecks. The move
     * itself happens on a background thread; this method only starts it.
     *
     * @since 0.9.71+
     */
    private void checkFileCompletions() {
        if (_stagingBase == null) {
            return;
        }
        long[] ends = metainfo.fileEnds();
        long start = 0;
        boolean complete = false;
        if (ends == null) {
            // single-file torrent
            complete = complete();
        }
        for (int i = 0; i < _torrentFiles.size(); i++) {
            TorrentFile tf = _torrentFiles.get(i);
            if (tf.isPadding || tf.movedToDataDir) {
                start += tf.length;
                continue;
            }
            boolean done;
            if (ends == null) {
                done = complete;
            } else {
                long end = start + tf.length;
                done = fileComplete(start, end);
            }
            start += tf.length;
            if (done) {
                startCopy(tf);
            }
        }
    }

    /**
     * <p>Whether all pieces overlapping the byte range [start, end) are set in the bitfield.
     *
     * @param start first byte offset of the file in the torrent
     * @param end one past the last byte of the file
     * @return true if the file's pieces are all downloaded
     * @since 0.9.71+
     */
    private boolean fileComplete(long start, long end) {
        int startPiece = (int) (start / piece_size);
        int endPiece = (int) ((end - 1) / piece_size);
        if (endPiece >= pieces) {
            endPiece = pieces - 1;
        }
        // piece may span a file boundary; require every piece it overlaps to be set
        for (int i = startPiece; i <= endPiece; i++) {
            if (!bitfield.get(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * <p>Queues copying a completed file from the staging directory to the data
     * directory on the bounded copy pool, unless a copy for the file is already
     * running or queued.
     *
     * <p>The staging file is read with its open RAF handle; the handle is
     * closed before the file is renamed away, so a concurrent write to the
     * same file (which would be a hash failure anyway) is not a concern.
     *
     * @param tf the completed file, still located in the staging directory
     * @since 0.9.71+
     */
    private void startCopy(TorrentFile tf) {
        // serialize with any concurrent checkFileCompletions() caller
        synchronized (tf) {
            if (tf.movedToDataDir || !_copying.add(tf)) {
                return;
            }
        }
        ExecutorService executor = _copyExecutor;
        if (executor == null) {
            // staging is disabled for this storage; checkFileCompletions()
            // checks too, and the claim must not be left behind
            _copying.remove(tf);
            return;
        }
        try {
            executor.execute(new CopyTask(tf));
        } catch (RejectedExecutionException ree) {
            // close() ran while this copy was queued. Release the claim so a
            // later pass can try the file again, and keep the exception out of
            // the piece-write path that called us.
            _copying.remove(tf);
            if (_log.shouldWarn()) {
                _log.warn("[Snark] Not copying " + tf.name
                          + " to the data directory -> The torrent is closing");
            }
        }
    }

    /**
     * <p>How many staging-copy threads a torrent with fileCount files needs. One
     * file needs one thread; past a handful of files the disk, not the thread
     * count, is the limit, so the pool stays at {@link #MAX_COPY_THREADS}.
     *
     * @param fileCount the number of files in the torrent
     * @return the pool size, at least 1, at most {@link #MAX_COPY_THREADS}
     * @since 0.9.72+
     */
    static int copyThreads(int fileCount) {
        return Math.max(1, Math.min(MAX_COPY_THREADS, fileCount));
    }

    /**
     * <p>The pool that runs the staging copies. The queue is unbounded, and that is
     * safe here: {@link #_copying} admits one task per file, so the queue can
     * never exceed the torrent's file count, and a queued copy is never dropped
     * on its way to a completed file's destination.
     *
     * @param threads the pool size, from {@link #copyThreads(int)}
     * @return a pool of daemon threads, to be shut down by {@link #close()}
     * @since 0.9.72+
     */
    static ExecutorService newCopyExecutor(int threads) {
        return Executors.newFixedThreadPool(threads, new CopyThreadFactory());
    }

    /**
     * <p>Take this thread's staging-copy buffer, allocating it on first use. It is
     * scratch for a chunked file copy, so its size only sets how much is copied per
     * pass - a chunk size changed later leaves it a different size, not a problem.
     *
     * @return a buffer of the chunk size as it is now, reused for every copy this
     *         thread runs
     * @since 0.9.72+
     */
    private static byte[] copyBuffer() {
        byte[] buf = _copyBuf.get();
        if (buf == null) {
            buf = new byte[PeerState.PARTSIZE];
            _copyBuf.set(buf);
        }
        return buf;
    }

    /**
     * <p>Names and daemonizes the staging-copy threads, so a copy never keeps the
     * JVM up on exit and the thread is identifiable in the logs.
     *
     * @since 0.9.72+
     */
    static class CopyThreadFactory implements ThreadFactory {
        /**
         * <p>A factory whose thread names count up from 1.
         */
        CopyThreadFactory() {}

        /** <p>Sequence appended to the thread name, one per thread created. */
        private final AtomicInteger _seq = new AtomicInteger();

        /**
         * <p>Create the next copy thread.
         *
         * @param r the copy work to run
         * @return a daemon {@link I2PAppThread} with a unique name
         */
        @Override
        public Thread newThread(Runnable r) {
            return new I2PAppThread(r, "SnarkCopy" + ThreadNames.seq(_seq.incrementAndGet()), true);
        }
    }

    /**
     * <p>One staging copy, queued on {@link #_copyExecutor}.
     *
     * @since 0.9.72+
     */
    private class CopyTask implements Runnable {
        /** <p>The completed file to move out of the staging directory. */
        private final TorrentFile _tf;

        /**
         * <p>Name the file this task copies.
         *
         * @param tf the completed file to copy
         */
        CopyTask(TorrentFile tf) {
            _tf = tf;
        }

        /**
         * <p>Copy the file with this thread's buffer, releasing the file's claim on
         * the way out so a later pass can retry it.
         */
        @Override
        public void run() {
            copyToFinal(_tf, copyBuffer());
        }
    }

    /**
     * <p>Copies the file to the data directory with a bounded number of retries
     * in case the destination is temporarily unavailable. Always runs on a
     * copy-pool thread.
     *
     * @param tf the completed file
     * @param buf the calling thread's copy buffer
     * @since 0.9.71+
     */
    private void copyToFinal(TorrentFile tf, byte[] buf) {
        try {
            for (int i = 0; i < MAX_COPY_RETRIES; i++) {
                if (copyOnce(tf, buf)) {
                    return;
                }
                sleep();
            }
            if (_log.shouldWarn()) {
                _log.warn("[Snark] Giving up copying " + tf.name
                          + " to the data directory after " + MAX_COPY_RETRIES + " attempts");
            }
        } finally {
            _copying.remove(tf);
        }
    }

    /**
     * <p>Copies the file from the staging directory to the data directory once.
     *
     * @param tf the completed file
     * @param buf the copy buffer, from {@link #copyBuffer()}
     * @return true if the file was moved, false if it must be retried
     * @since 0.9.71+
     */
    private boolean copyOnce(TorrentFile tf, byte[] buf) {
        File finalFile = tf.finalFile;
        File workFile = tf.RAFfile;
        File tmp;
        try {
            // close the read handle so the file can be renamed; any piece write
            // after this point would be a hash mismatch and is lost
            synchronized (tf) {
                try {
                    tf.closeRAF();
                } catch (IOException ioe) { /* ignored */ }
            }
            File parent = finalFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Could not create directory " + parent);
            }
            // a previous failed attempt may have left a temp file
            tmp = new File(finalFile.getParentFile(), finalFile.getName() + ".part");
            if (tmp.exists() && !tmp.delete()) {
                throw new IOException("Could not delete stale temp file " + tmp);
            }
            if (!copyFile(workFile, tmp, buf)) {
                return false;
            }
            if (!tmp.renameTo(finalFile)) {
                return false;
            }
            boolean deleted;
            synchronized (tf) {
                deleted = workFile.delete();
                if (!deleted) {
                    if (_log.shouldWarn())
                        _log.warn("[Snark] Unable to delete staging file: " + workFile);
                }
                tf.RAFfile = finalFile;
                tf.isSparse = false;
                tf.movedToDataDir = true;
            }
            // The staging tree mirrors the torrent's folders, so the folders the last
            // file copied out of are pruned here, and the torrent's own staging folder
            // with them once nothing is left staged in it.
            if (deleted && _stagingBase != null && pruneStagingTree(workFile, _stagingBase) &&
                _log.shouldInfo()) {
                _log.info("[Snark] Deleted the empty staging folder: " + _stagingBase);
            }
            if (_log.shouldInfo()) {
                _log.info("[Snark] Moved " + tf.name + " to " + finalFile);
            }
            return true;
        } catch (IOException ioe) {
            if (_log.shouldWarn()) {
                _log.warn("[Snark] Error copying " + tf.name + " to the data directory: " + ioe);
            }
            return false;
        }
    }

    /**
     * <p>Copies a file's contents to the destination, truncating the destination
     * first.
     *
     * @param src the file to read
     * @param dst the file overwritten with the copy
     * @param buf the copy buffer, from {@link #copyBuffer()}, so a torrent with
     *            many files completing allocates a buffer per thread, not per file
     * @return true on success, false on transient failure (e.g. disk full)
     * @since 0.9.71+
     */
    private boolean copyFile(File src, File dst, byte[] buf) {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            int read;
            while ((read = in.read(buf)) >= 0) {
                out.write(buf, 0, read);
            }
            return true;
        } catch (IOException ioe) {
            if (_log.shouldWarn()) {
                _log.warn("[Snark] Error copying " + src + " to " + dst + ": " + ioe);
            }
            return false;
        } finally {
            try {
                if (in != null) in.close();
            } catch (IOException ioe) { /* ignored */ }
            try {
                if (out != null) out.close();
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /** <p>Delays between copy attempts; returns immediately on interruption. */
    private void sleep() {
        try {
            Thread.sleep(COPY_RETRY_DELAY);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>This is a dup of {@link org.klomp.snark.MetaInfo#getPieceLength} but we need it before the
     * MetaInfo is created in our second constructor.
     *
     * @param piece the piece number whose length is wanted
     * @return the number of bytes in that piece, less than piece_size for the last piece
     * @since 0.8.5
     */
    private int getPieceLength(int piece) {
        if (piece >= 0 && piece < pieces - 1) {
            return piece_size;
        } else if (piece == pieces - 1) {
            return (int) (total_length - ((long) piece * piece_size));
        } else {
            throw new IndexOutOfBoundsException("no piece: " + piece);
        }
    }

    /**
     * <p>Verify a piece's hash without a whole piece-sized buffer: reads the piece
     * in windows no larger than the supplied buffer, feeding each window to the
     * SHA1 digest before comparing against the stored hash. Padding regions
     * hash as zeros (BEP 47) via getUncheckedPiece, which never touches disk
     * for them.
     *
     * @param piece the piece index
     * @param buf the reusable read buffer, also the window size cap
     * @param length the piece length
     * @return true if the computed SHA1 matches the stored piece hash
     * @throws IOException on read failure
     */
    private boolean checkPieceHash(int piece, byte[] buf, int length) throws IOException {
        if (length <= 0 || buf.length <= 0) {
            return false;
        }
        MessageDigest sha1 = SHA1.getInstance();
        for (int off = 0; off < length; off += buf.length) {
            int len = Math.min(buf.length, length - off);
            getUncheckedPiece(piece, buf, off, len);
            sha1.update(buf, 0, len);
        }
        byte[] hash = sha1.digest();
        byte[] hashes = metainfo.getPieceHashes();
        for (int i = 0; i < 20; i++) {
            if (hash[i] != hashes[20 * piece + i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * <p>Reads part of a piece without checking its hash.
     *
     * @param piece the piece number
     * @param bs the array to fill
     * @param off the offset in the array
     * @param length the bytes to read
     * @return the bytes read
     * @throws IOException if a file read fails
     */
    private int getUncheckedPiece(int piece, byte[] bs, int off, int length) throws IOException {
        return getUncheckedPiece(piece, bs, off, length, false);
    }

    /**
     * <p>Read a piece, or part of one, into the buffer.
     *
     * @param piece the piece index
     * @param bs the destination the piece bytes are copied into
     * @param off the offset within the piece
     * @param length the number of bytes to read
     * @param closeAfterRead if true, close each file handle as soon as the read that used it
     *                       completes. The creation-time hash pass walks the whole torrent and would otherwise
     *                       hold one handle per file until it finished.
     * @return the number of bytes read
     * @throws IOException on read failure
     */
    private int getUncheckedPiece(int piece, byte[] bs, int off, int length, boolean closeAfterRead)
            throws IOException {
        // Early typecast, avoid possibly overflowing a temp integer
        FileCursor fc = new FileCursor(((long) piece * (long) piece_size) + off);
        int read = 0;
        while (read < length) {
            int need = length - read;
            int len = fc.chunk(need);
            TorrentFile tf = fc.getFile();
            if (tf.isPadding) {
                // BEP 47: padding regions hash as zeros, never touch disk
                Arrays.fill(bs, read, read + len, (byte) 0);
            } else {
                synchronized (tf) {
                    try {
                        RandomAccessFile raf = tf.checkRAF();
                        raf.seek(fc.getOffset());
                        raf.readFully(bs, read, len);
                        if (closeAfterRead) {
                            tf.closeRAF();
                        }
                    } catch (IOException ioe) {
                        try {
                            tf.closeRAF();
                        } catch (IOException ioe2) { /* ignored */ }
                        // get the file name in the logs
                        IOException ioe2 =
                                new IOException("Error reading " + tf.RAFfile.getAbsolutePath());
                        ioe2.initCause(ioe);
                        throw ioe2;
                    }
                }
            }
            read += len;
            fc.advance(len, need);
        }
        return length;
    }

    /**
     * <p>Cursor over the torrent's files, mapping an absolute byte position in the torrent to the
     * containing file and the offset within it. Used for sequential reads and writes across file
     * boundaries.
     *
     * @since 0.9.71+
     */
    private final class FileCursor {
        /** <p>Index of the file holding the piece. */
        private int i;
        /** <p>Length of the file being read. */
        private long raflen;
        /** <p>Offset where the piece starts in the file. */
        private long start;

        /**
         * <p>Position the cursor at the given absolute byte offset in the torrent.
         *
         * @param pos the byte position in the torrent
         */
        FileCursor(long pos) {
            long[] ends = metainfo != null ? metainfo.fileEnds() : null;
            if (ends != null) {
                i = metainfo.fileIndex(pos);
                start = pos - (i == 0 ? 0 : ends[i - 1]);
            } else {
                // torrent creation path: metainfo is not built yet, walk the file list
                i = 0;
                start = pos;
                // >= : a position exactly at a file's end belongs to the
                // next file, not a zero-length chunk of this one
                while (start >= _torrentFiles.get(i).length) {
                    start -= _torrentFiles.get(i).length;
                    i++;
                }
            }
            raflen = _torrentFiles.get(i).length;
        }

        /**
         * <p>The file containing the cursor position.
         *
         * @return the file the cursor currently sits in
         */
        TorrentFile getFile() {
            return _torrentFiles.get(i);
        }

        /**
         * <p>The offset of the cursor within the current file.
         *
         * @return the byte offset inside that file
         */
        long getOffset() {
            return start;
        }

        /**
         * <p>The chunk length from the cursor position to the end of the current file, or need,
         * whichever is smaller.
         *
         * @param need the number of bytes wanted
         * @return the chunk length
         */
        int chunk(int need) {
            return (start + need < raflen) ? need : (int) (raflen - start);
        }

        /**
         * <p>
         * Advance the cursor past a consumed chunk, moving to the next file when the chunk ended at
         * a file boundary.
         *
         * @param len the chunk length just consumed
         * @param need the number of bytes wanted before the chunk was taken
         */
        void advance(int len, int need) {
            if (need - len > 0) {
                i++;
                raflen = _torrentFiles.get(i).length;
                start = 0;
            }
        }
    }

    /** <p>A file handle is closed after 4 minutes idle. */
    private static final long RAF_CLOSE_DELAY = 4 * (long) 60 * 1000;

    /** <p>Close unused RAFs - call periodically. */
    public void cleanRAFs() {
        long cutoff = System.currentTimeMillis() - RAF_CLOSE_DELAY;
        for (TorrentFile tf : _torrentFiles) {
            tf.closeRAF(cutoff);
        }
    }

    /**
     * <p>A single file in a torrent.
     *
     * @since 0.9.9
     */
    private class TorrentFile implements Comparable<TorrentFile> {
        /** <p>The file's length in bytes. */
        public final long length;
        /** <p>The file's path relative to the base directory. */
        public final String name;

        /**
         * <p>The active file: the staging-dir file while the file is incomplete,
         * the data-dir file after it has been moved. Never null. Not final:
         * replaced by the final file when the move completes. Locking: this;
         * volatile so the unsynchronized readers (UI, file matching) see
         * the new path after a move.
         */
        public volatile File RAFfile;

        /**
         * <p>The final data-directory location of the file. Constant even while
         * the data is still being written to the staging dir, so paths shown
         * in the UI and used for file matching never change. Locking: none.
         */
        public final File finalFile;

        /**
         * <p>Absolute path of {@link #finalFile}, computed once: hashCode and
         * equals run inside the checkFileCompletions loops, and allocating a
         * path string per call was measurable there.
         */
        private final String _pathKey;

        /**
         * <p>Whether the "not pre-allocating this file" notice has been logged.
         * {@code writePiece()} runs once per piece written and one file spans
         * many pieces, so without this the same notice is emitted once per
         * piece. Locking: this.
         */
        private boolean _preallocNoticeLogged;

        /**
         * <p>The staging-dir location while the file is incomplete, null once the
         * file lives in the data directory (or when staging is disabled).
         * Locking: none.
         */
        public final File workFile;

        /**
         * <p>Whether the file lives in the data directory; set when the copy out
         * of the staging dir completes. Locking: this.
         */
        public volatile boolean movedToDataDir;

        /** <p>When the RAF was last accessed, or 0 if closed; locking: this. */
        private long RAFtime;

        /** <p>Null when closed; locking: this. */
        private RandomAccessFile raf;

        /** <p>Whether the file is empty and sparse; locking: this. */
        public boolean isSparse;

        /**
         * <p>Whether a pre-allocation zero-fill is running on this file. Locking:
         * this, and a second caller waits on this monitor while it is set - the
         * pass writes zeros over the file's whole length, so a second pass
         * running alongside the first would zero over data already written.
         */
        private boolean _ballooning;

        /** <p>BEP 47 padding placeholder; hashes as zeros and is never read from or written to disk. */
        public final boolean isPadding;

        /** <p>Priority by file; default 0. */
        public volatile int priority;

        /** <p>For new metainfo from files; use base == f for single-file torrent.
         *
         * @param base the data dir, or the base file for a single-file torrent
         * @param f the file to track
         */
        public TorrentFile(File base, File f) {
            this(base, f, f.length());
        }

        /**
         * <p>
         * For existing metainfo with specified file length; use base == f for single-file torrent.
         *
         * @param base the data dir, or the base file for a single-file torrent
         * @param f the file to track
         * @param len the file length from the metainfo, in bytes
         */
        public TorrentFile(File base, File f, long len) {
            this(base, f, len, false);
        }

        /**
         * <p>
         * For existing metainfo; a padding file is a synthetic BEP 47 zero-fill entry whose pieces
         * hash as zeros. The runtime never creates, allocates, or writes it to disk.
         *
         * @param base the data dir, or the base file for a single-file torrent
         * @param f the file to track
         * @param len the file length from the metainfo, in bytes
         * @param padding true for a synthetic BEP 47 padding file
         */
        public TorrentFile(File base, File f, long len, boolean padding) {
            this(base, f, f, null, len, padding);
        }

        /**
         * <p>Full constructor supporting the staging feature.
         *
         * @param base the data dir (or the base file for a single-file torrent)
         * @param active the file to read and write now (staging or data dir)
         * @param finalFile the data-directory location
         * @param workFile the staging-dir location, or null when the file is
         *                 already in the data directory
         * @param len the file's byte length, which maps pieces onto it
         * @param padding whether this is a BEP 47 padding placeholder
         * @since 0.9.71+
         */
        public TorrentFile(
                File base,
                File active,
                File finalFile,
                File workFile,
                long len,
                boolean padding) {
            String n = finalFile.getPath();
            if (base.isDirectory() && n.startsWith(base.getPath())) {
                n = n.substring(base.getPath().length() + 1);
            }
            name = n;
            length = len;
            RAFfile = active;
            this.finalFile = finalFile;
            _pathKey = finalFile.getAbsolutePath();
            this.workFile = workFile;
            isPadding = padding;
            movedToDataDir = workFile == null;
        }


        /** <p>This must be called before using the RAF to ensure it is open locking: this.
         *
         * @return the open handle, null only if the open failed
         * @throws IOException if the file cannot be opened
         */
        public synchronized RandomAccessFile checkRAF() throws IOException {
            if (raf != null) {
                RAFtime = System.currentTimeMillis();
            } else {
                openRAF();
            }
            return raf;
        }

        /**
         * <p>Like checkRAF(), but force a read-write open.  When the storage is
         * thought complete the files are opened read-only, and any write through
         * such a handle fails with EBADF on a perfectly healthy disk.  The write
         * path calls this to force a true RW handle, closing any existing
         * read-only one first, and attempts to make the file writable if
         * permissions deny it.
         *
         * @param forceRW true to force a read-write handle
         * @return the read-write handle
         * @throws IOException if the file cannot be opened read-write
         * @since 0.9.71+
         */
        public synchronized RandomAccessFile checkRAF(boolean forceRW) throws IOException {
            if (raf != null && !forceRW) {
                RAFtime = System.currentTimeMillis();
            } else {
                if (raf != null) {
                    closeRAF();
                }
                if (forceRW && !RAFfile.canWrite() && !RAFfile.setWritable(true)) {
                    if (_log.shouldWarn()) {
                        _log.warn("[Snark] Unable to make file writable: " + RAFfile.getAbsolutePath());
                    }
                }
                openRAF(false, forceRW);
            }
            return raf;
        }

        /** <p>Locking: this.
         *
         * @throws IOException if the file cannot be opened
         */
        private synchronized void openRAF() throws IOException {
            openRAF(_probablyComplete);
        }

        /** <p>Locking: this.
         *
         * @param readonly true to open the file read-only
         * @throws IOException if the file cannot be opened
         */
        private synchronized void openRAF(boolean readonly) throws IOException {
            openRAF(readonly, false);
        }

        /** <p>Locking: this.
         *
         * @param readonly true to prefer a read-only open
         * @param forceRW true to force a read-write open regardless of writability
         * @throws IOException if the file cannot be opened
         */
        private synchronized void openRAF(boolean readonly, boolean forceRW) throws IOException {
            raf = new RandomAccessFile(RAFfile, forceRW ? "rw" : (readonly || !RAFfile.canWrite()) ? "r" : "rw");
            RAFtime = System.currentTimeMillis();
        }

        /** <p>Close if last used time older than cutoff. locking: this.
         *
         * @param cutoff the time to compare against, in ms since epoch
         */
        public synchronized void closeRAF(long cutoff) {
            if (RAFtime > 0 && RAFtime < cutoff) {
                try {
                    closeRAF();
                } catch (IOException ioe) { /* ignored */ }
            }
        }

        /**
         * <p>Flush this file's buffered writes to stable storage. No-op when the
         * handle is not open (the data is already in the file).
         *
         * @throws IOException if the flush fails
         * @since 0.9.72+
         */
        public synchronized void syncRAF() throws IOException {
            if (raf != null) {
                raf.getFD().sync();
            }
        }

        /** <p>Can be called even if not open locking: this.
         *
         * @throws IOException if the handle cannot be closed
         */
        public synchronized void closeRAF() throws IOException {
            RAFtime = 0;
            if (raf == null) {
                return;
            }
            raf.close();
            raf = null;
        }

        /**
         * <p>Extend the file to its full length so reads don't fail with an IOE, and record
         * whether the file is still sparse.
         *
         * <p>The file MUST already exist or this throws an IOE. A sparse file is defragged
         * later by {@link #balloonFile()}, when the caller that is checking the storage gets there.
         *
         * <p>Opens the file read-write through checkRAF(true); the caller must synchronize
         * and call {@link #closeRAF()}.
         *
         * @throws IOException if the file does not exist or cannot be extended
         */
        public synchronized void allocateFile() throws IOException {
            // caller synchronized
            // force RW via checkRAF(true): openRAF(false) still falls back to
            // "r" when the file is not writable, and setLength() then fails
            // with EINVAL (or the open fails with EACCES)
            checkRAF(true); // RW
            // A resumed download re-allocates files that are already full
            // length and already hold verified data; marking those sparse
            // made the first piece write balloon (zero-fill) the whole file
            // and destroy it. Only a file that was empty before extending
            // is a sparse hole worth ballooning later.
            boolean wasEmpty = raf.length() == 0;
            raf.setLength(length);
            boolean shouldPreallocate = _util.getPreallocateFiles();
            boolean solidState = isSolidState();
            /*
             * Don't bother ballooning later on Windows: no sparse file support there, and
             * Windows zero-fills up to the point of the write, which leaves the file fairly
             * unfragmented on average - at least until near the end, where it gets
             * exponentially more fragmented. RAF seeks/writes do not create sparse files.
             *
             * Also don't balloon on solid state storage, where fragmentation costs nothing and
             * the zero-fill costs the file's whole length in writes. ARM is used as a proxy for
             * that, and on other hosts the kernel is asked which device the data sits on.
             */
            if (shouldBalloon(wasEmpty, shouldPreallocate, _isWindows, solidState)) {
                isSparse = true;
            } else if (_log.shouldInfo()) {
                if (!shouldPreallocate) {
                    _log.info("[Snark] Not pre-allocating files -> Disabled by configuration");
                } else if (_isWindows) {
                    _log.info("[Snark] Not pre-allocating files -> Windows OS detected");
                } else if (_isARM) {
                    _log.info("[Snark] Not pre-allocating files -> ARM processor detected,"
                              + " assuming solid state storage");
                } else if (solidState) {
                    _log.info("[Snark] Not pre-allocating files -> Solid state storage detected");
                }
            }
        }

        /**
         * <p>This "balloons" the file with zeros to eliminate disk fragmentation.
         * Overwrites the entire file with zeros, then clears isSparse.
         *
         * <p>Takes the file's monitor once per {@link #balloonBlockSize(long)}
         * block, so the caller must NOT hold it: a 2 GB preallocation is 65,536
         * writes, and the monitor is what serializes every read and write
         * against this file's single RandomAccessFile. Holding it for the whole
         * pass stalls every serving read for the length of the pass - minutes
         * on a slow disk. The handle is re-checked per block because another
         * thread may close it between blocks.
         *
         * <p>One pass at a time per file: the caller claims the pass by setting
         * the in-flight flag under the file monitor, and anyone else waits in
         * {@link #awaitBalloon()}, because a second pass would zero over data
         * the first one's writer had already put in.
         *
         * @throws IOException if the file cannot be written
         * @since 0.9.1
         */
        private void balloonFile() throws IOException {
            long remaining = length;
            int blockSize = balloonBlockSize(length);
            // don't bother setting the flag for small files
            boolean tracked = tracksAllocation(length);
            if (tracked) {
                _allocateCount.incrementAndGet();
            }
            try {
                // Allocated inside the try: the caller has already claimed the
                // pass, and this method's finally is what releases it.
                byte[] zeros = new byte[blockSize];
                long offset = 0;
                for (int blocks = balloonBlockCount(length); blocks > 0; blocks--) {
                    int size = (int) Math.min(remaining, blockSize);
                    synchronized (this) {
                        RandomAccessFile r = checkRAF(true);
                        r.seek(offset);
                        r.write(zeros, 0, size);
                    }
                    offset += size;
                    remaining -= size;
                }
                synchronized (this) {
                    isSparse = false;
                }
            } finally {
                synchronized (this) {
                    _ballooning = false;
                    notifyAll();
                }
                if (tracked) {
                    _allocateCount.decrementAndGet();
                }
            }
        }

        /**
         * <p>Waits while another thread's pre-allocation pass runs on this file.
         * The pass releases the file monitor once per block, so a waiter gets
         * in between blocks and this returns as soon as the pass clears the
         * flag, not after some fixed delay.
         *
         * @since 0.9.72+
         */
        private void awaitBalloon() {
            synchronized (this) {
                while (_ballooning) {
                    try {
                        wait(1000L);
                    } catch (InterruptedException ie) {
                        // Stop waiting and let the write go ahead: the file
                        // stays sparse and fragmented, which costs nothing but
                        // the disk layout.
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }

        public int compareTo(TorrentFile tf) {
            return name.compareTo(tf.name);
        }

        /**
         * <p>Whether hash code is present.
         *
         * <p>Keyed on the final data-directory path, which is constant while
         * the file is moved from staging to the data dir.
         *
         * @return whether h code is present
         */
        @Override
        public int hashCode() {
            return _pathKey.hashCode();
        }

        /**
         * <p>Whether this equals the other.
         */
        @Override
        public boolean equals(Object o) {
            return (o instanceof TorrentFile)
                    && _pathKey.equals(((TorrentFile) o)._pathKey);
        }

        /**
         * <p>String form of the storage.
         */
        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * <p>Create a metainfo. Used in the installer build process; do not comment out.
     *
     * @param args the command line, with -a announce, -c created-by, -m comment and -w web seed options
     * @since 0.9.4
     */
    public static void main(String[] args) {
        boolean error = false;
        String created_by = null;
        String announce = null;
        List<String> url_list = null;
        String comment = null;
        Getopt g = new Getopt("Storage", args, "a:c:m:w:");
        try {
            int c;
            while ((c = g.getopt()) != -1) {
                switch (c) {
                    case 'a':
                        announce = g.getOptarg();
                        break;

                    case 'c':
                        created_by = g.getOptarg();
                        break;

                    case 'm':
                        comment = g.getOptarg();
                        break;

                    case 'w':
                        if (url_list == null) url_list = new ArrayList<>();
                        url_list.add(g.getOptarg());
                        break;

                    case '?':
                    case ':':
                    default:
                        error = true;
                        break;
                } // switch
            } // while
        } catch (RuntimeException e) {
            e.printStackTrace();
            error = true;
        }
        if (error || args.length - g.getOptind() != 1) {
            System.err.println("Usage: Storage [-a announceURL] [-c created-by] [-m comment] [-w webseed-url]*"
                               + " file-or-dir");
            System.exit(1);
        }
        File base = new File(args[g.getOptind()]);
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        I2PSnarkUtil util = new I2PSnarkUtil(ctx);
        File file = null;
        try {
            Storage storage =
                    new Storage(
                            util,
                            base,
                            announce,
                            null,
                            created_by,
                            false,
                            url_list,
                            comment,
                            null,
                            null);
            MetaInfo meta = storage.getMetaInfo();
            file = new File(storage.getBaseName() + ".torrent");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(meta.getTorrentData());
            }
            String hex = DataHelper.toString(meta.getInfoHash());
            System.out.println("Created: " + file);
            System.out.println("InfoHash: " + hex);
            String basename = base.getName().replace(" ", "%20");
            String magnet = MagnetURI.MAGNET_FULL + hex + "&dn=" + basename;
            if (announce != null) {
                magnet += "&tr=" + announce;
            }
            System.out.println("Magnet: " + magnet);
        } catch (IOException ioe) {
            if (file != null) {
                file.delete();
            }
            ioe.printStackTrace();
            System.exit(1);
        }
    }
}
