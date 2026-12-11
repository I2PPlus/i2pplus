package org.klomp.snark;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.i2p.I2PAppContext;
import net.i2p.crypto.SHA1;
import net.i2p.util.SystemVersion;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>
 * Tests for {@link org.klomp.snark.Storage#check}savedTime, savedBitField), the fast-resume path.
 *
 * <p>Contract under test: on startup, the saved per-torrent bitfield and timestamp are trusted
 * only for files that are unchanged (mtime &lt;= savedTime and length matching). Files that were
 * modified after the last status save (e.g. a crash mid-download, or a user edit) must be
 * re-hashed piece by piece, while unchanged files keep their verified pieces without re-hashing.
 * Only pieces that intersect a changed file may be re-verified.
 *
 * <p>Tests 3-6 pin the per-file granularity behavior and FAIL against the current
 * all-or-nothing implementation (any changed file triggers a full recheck of every piece).
 *
 * @since 0.1.0
 */
public class StorageTest {

    private static final int PIECE_LENGTH = 4096;

    private File _baseDir;
    private File _dataDir;

    @Before
    public void setUp() throws Throwable {
        _baseDir = createTempDir("i2psnark-storage-test");
        _dataDir = new File(_baseDir, "data");
        assertTrue(_dataDir.mkdir());
    }

    @After
    public void tearDown() throws Throwable {
        deleteTree(_baseDir);
    }

    /** <p>A StorageListener that records every piece verification callback. */
    private static class RecordingListener implements StorageListener {
        final List<Integer> checked = new ArrayList<>();
        final List<Boolean> results = new ArrayList<>();

        @Override
        public void storageCreateFile(Storage storage, String name, long length) {}

        @Override
        public void storageAllocated(Storage storage, long length) {}

        @Override
        public void storageChecked(Storage storage, int num, boolean checked) {
            this.checked.add(Integer.valueOf(num));
            this.results.add(Boolean.valueOf(checked));
        }

        @Override
        public void storageAllChecked(Storage storage) {}

        @Override
        public void storageCompleted(Storage storage) {}

        @Override
        public void setWantedPieces(Storage storage) {}

        @Override
        public void addMessage(String message) {}
    }

    /**
     * <p>Writes two files "a.dat" (aSize) and "b.dat" (bSize) into dataDir with deterministic
     * content and returns a parsed multi-file MetaInfo whose piece hashes match that content.
     *
     * @param aSize length of "a.dat" in bytes
     * @param bSize length of "b.dat" in bytes
     * @return the parsed multi-file MetaInfo whose piece hashes match the written files
     * @throws Throwable on temp-dir write or metainfo parse failure
     */
    private MetaInfo buildTwoFileTorrent(long aSize, long bSize) throws Throwable {
        return buildTorrent(Arrays.asList("a.dat", "b.dat"), Arrays.asList(Long.valueOf(aSize), Long.valueOf(bSize)));
    }

    /**
     * <p>Writes the named files with deterministic content and returns a parsed MetaInfo.
     *
     * @param names file names, relative to the data dir
     * @param sizes file lengths in bytes, parallel to names
     * @return the parsed multi-file MetaInfo whose piece hashes match the written files
     * @throws Throwable on temp-dir write or metainfo parse failure
     */
    private MetaInfo buildTorrent(List<String> names, List<Long> sizes) throws Throwable {
        long total = 0;
        for (Long size : sizes) {
            total += size.longValue();
        }
        byte[] content = new byte[(int) total];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        long offset = 0;
        for (int i = 0; i < names.size(); i++) {
            File f = new File(_dataDir, names.get(i));
            long size = sizes.get(i).longValue();
            writeFile(f, content, (int) offset, (int) size);
            offset += size;
        }
        return new MetaInfo(new ByteArrayInputStream(buildTorrentBytes(names, sizes, computeHashes(content))));
    }

    /**
     * <p>Writes a single file (true single-file torrent bencode, no "files" key) and returns the
     * parsed MetaInfo. The file must already exist, so check() takes the single-file branch.
     *
     * @param file the data file to write and to name the torrent after
     * @param size length of the file in bytes
     * @return the parsed single-file MetaInfo whose piece hashes match the written file
     * @throws Throwable on temp-dir write or metainfo parse failure
     */
    private MetaInfo buildSingleFileTorrent(File file, long size) throws Throwable {
        byte[] content = new byte[(int) size];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        writeFile(file, content, 0, content.length);
        return buildSingleFileTorrent(file, content);
    }

    /**
     * <p>Same metainfo as {@link #buildSingleFileTorrent(File, long)}, without
     * writing the data file to disk, so check() can take the staging branch.
     *
     * @param file the data file path the torrent names, not written to disk
     * @param size length of the file in bytes
     * @return the parsed single-file MetaInfo, with no data file on disk
     * @throws Throwable on metainfo parse failure
     */
    private MetaInfo buildSingleFileTorrentNoData(File file, long size) throws Throwable {
        byte[] content = new byte[(int) size];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        return buildSingleFileTorrent(file, content);
    }

    /**
     * <p>Builds the single-file bencode for the given content and parses it.
     *
     * @param file the file whose name becomes the torrent's name field
     * @param content the torrent bytes to hash and bencode
     * @return the parsed single-file MetaInfo
     * @throws Throwable on metainfo parse failure
     */
    private MetaInfo buildSingleFileTorrent(File file, byte[] content) throws Throwable {
        byte[] hashes = computeHashes(content);
        StringBuilder sb = new StringBuilder(256);
        sb.append('d');
        sb.append("8:announce").append("19:http://tracker.test");
        sb.append("4:info").append('d');
        sb.append("6:length").append('i').append(content.length).append('e');
        sb.append("4:name");
        byte[] nb = file.getName().getBytes(StandardCharsets.ISO_8859_1);
        sb.append(nb.length).append(':').append(file.getName());
        sb.append("12:piece length").append('i').append(PIECE_LENGTH).append('e');
        sb.append("6:pieces").append(hashes.length).append(':');
        byte[] head = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] tail = "ee".getBytes(StandardCharsets.ISO_8859_1);
        byte[] rv = new byte[head.length + hashes.length + tail.length];
        System.arraycopy(head, 0, rv, 0, head.length);
        System.arraycopy(hashes, 0, rv, head.length, hashes.length);
        System.arraycopy(tail, 0, rv, head.length + hashes.length, tail.length);
        return new MetaInfo(new ByteArrayInputStream(rv));
    }

    /**
     * <p>Same metainfo as {@link #buildTorrent(List, List)}, without writing any
     * data files to disk, so check() can take the staging branch.
     *
     * @param names file names, relative to the data dir
     * @param sizes file lengths in bytes, parallel to names
     * @return the parsed multi-file MetaInfo, with no data files on disk
     * @throws Throwable on metainfo parse failure
     */
    private MetaInfo buildTorrentNoData(List<String> names, List<Long> sizes) throws Throwable {
        long total = 0;
        for (Long size : sizes) {
            total += size.longValue();
        }
        byte[] content = new byte[(int) total];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        return new MetaInfo(
                new ByteArrayInputStream(buildTorrentBytes(names, sizes, computeHashes(content))));
    }

    private static byte[] computeHashes(byte[] content) {
        return computeHashes(content, PIECE_LENGTH);
    }

    private static byte[] computeHashes(byte[] content, int pieceLength) {
        int pieceCount = (int) ((content.length + pieceLength - 1) / pieceLength);
        byte[] hashes = new byte[20 * pieceCount];
        MessageDigest md = SHA1.getInstance();
        for (int p = 0; p < pieceCount; p++) {
            int start = p * pieceLength;
            int len = Math.min(pieceLength, content.length - start);
            md.reset();
            md.update(content, start, len);
            System.arraycopy(md.digest(), 0, hashes, 20 * p, 20);
        }
        return hashes;
    }

    /**
     * <p>Builds a bencoded multi-file torrent byte stream.
     *
     * @param names file names, parallel to sizes
     * @param sizes file lengths in bytes, parallel to names
     * @param pieceHashes the concatenated 20-byte SHA-1 piece hashes
     * @return the bencoded torrent bytes
     */
    private static byte[] buildTorrentBytes(List<String> names, List<Long> sizes, byte[] pieceHashes) {
        return buildTorrentBytes(names, sizes, null, PIECE_LENGTH, pieceHashes);
    }

    /**
     * <p>
     * Builds a bencoded multi-file torrent byte stream with optional per-file BEP 47 attributes and
     * a custom piece length.
     *
     * @param names file names, parallel to sizes
     * @param sizes file lengths in bytes, parallel to names
     * @param attrs per-file attribute strings, or null for no attr keys
     * @param pieceLength the piece length in bytes
     * @param pieceHashes the concatenated 20-byte SHA-1 piece hashes
     * @return the bencoded torrent bytes
     */
    private static byte[] buildTorrentBytes(
            List<String> names, List<Long> sizes, List<String> attrs, int pieceLength, byte[] pieceHashes) {
        StringBuilder sb = new StringBuilder(512);
        sb.append('d');
        sb.append("8:announce").append("19:http://tracker.test");
        sb.append("4:info").append('d');
        sb.append("5:files").append('l');
        for (int i = 0; i < names.size(); i++) {
            sb.append('d');
            if (attrs != null) {
                String attr = attrs.get(i);
                sb.append("4:attr").append(attr.length()).append(':').append(attr);
            }
            sb.append("6:length").append('i').append(sizes.get(i)).append('e');
            sb.append("4:path").append('l');
            byte[] nb = names.get(i).getBytes(StandardCharsets.ISO_8859_1);
            sb.append(nb.length).append(':').append(names.get(i));
            sb.append('e');
            sb.append('e');
        }
        sb.append('e');
        sb.append("4:name").append("4:data");
        sb.append("12:piece length").append('i').append(pieceLength).append('e');
        sb.append("6:pieces").append(pieceHashes.length).append(':');
        byte[] head = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] tail = "ee".getBytes(StandardCharsets.ISO_8859_1);
        byte[] rv = new byte[head.length + pieceHashes.length + tail.length];
        System.arraycopy(head, 0, rv, 0, head.length);
        System.arraycopy(pieceHashes, 0, rv, head.length, pieceHashes.length);
        System.arraycopy(tail, 0, rv, head.length + pieceHashes.length, tail.length);
        return rv;
    }

    private static void writeFile(File f, byte[] content, int off, int len) throws IOException {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(content, off, len);
        } finally {
            fos.close();
        }
    }

    /**
     * <p>Flips one byte at the given offset so the file no longer matches its piece hashes.
     *
     * @param f the file to corrupt
     * @param offset byte position to flip, from the start of the file
     * @throws IOException on open, seek, or read/write failure
     */
    private static void corrupt(File f, long offset) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(f, "rw");
        try {
            raf.seek(offset);
            byte b = raf.readByte();
            raf.seek(offset);
            raf.writeByte(b ^ 0x55);
        } finally {
            raf.close();
        }
    }

    private Storage newStorage(MetaInfo mi, StorageListener listener) {
        return newStorage(mi, listener, new I2PSnarkUtil(I2PAppContext.getGlobalContext()));
    }

    private Storage newStorage(MetaInfo mi, StorageListener listener, I2PSnarkUtil util) {
        return new Storage(util, _dataDir, mi, listener, true);
    }

    private static File createTempDir(String prefix) throws IOException {
        File f = File.createTempFile(prefix, "");
        assertTrue(f.delete());
        assertTrue(f.mkdir());
        return f;
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File kid : kids) {
                deleteTree(kid);
            }
        }
        f.delete();
    }

    // ----- current behavior, must stay green -----

    /**
     * <p>No saved data: every piece must be hashed and verified.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or verify I/O failure
     */
    @Test
    public void testFullCheckWhenNoSavedData() throws Throwable {
        MetaInfo mi = buildTwoFileTorrent(PIECE_LENGTH * 2, PIECE_LENGTH * 2);
        RecordingListener l = new RecordingListener();
        Storage s = newStorage(mi, l);
        assertNull(s.getStagingDir());
        s.check(0, null);
        assertTrue(s.complete());
        assertEquals(0, s.needed());
        assertEquals(Arrays.asList(0, 1, 2, 3), l.checked);
    }

    /**
     * <p>Pieces larger than the verify window cap must still hash correctly: the full recheck reads
     * each piece in windows of at most VERIFY_BUFSIZE, so a correct piece passes and a corrupted
     * piece is detected across window boundaries.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or file I/O failure
     */
    @Test
    public void testFullCheckHashesPieceLargerThanVerifyWindow() throws Throwable {
        int pieceLength = 1024 * 1024; // > VERIFY_BUFSIZE: forces multi-window hashing
        // random, NOT linear: linear content is periodic with period 256KB, which would mask a
        // windowing bug (re-reading the first window in place of each window still hashes equal)
        java.util.Random rnd = new java.util.Random(42);
        byte[] content = new byte[2 * pieceLength];
        rnd.nextBytes(content);
        writeFile(new File(_dataDir, "a.dat"), content, 0, pieceLength);
        writeFile(new File(_dataDir, "b.dat"), content, pieceLength, pieceLength);
        MetaInfo mi =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        Arrays.asList("a.dat", "b.dat"),
                                        Arrays.asList(Long.valueOf(pieceLength), Long.valueOf(pieceLength)),
                                        null,
                                        pieceLength,
                                        computeHashes(content, pieceLength))));

        RecordingListener l = new RecordingListener();
        Storage s = newStorage(mi, l);
        s.check(0, null);
        assertTrue(s.complete());
        assertEquals(0, s.needed());
        assertEquals(Arrays.asList(0, 1), l.checked);

        corrupt(new File(_dataDir, "b.dat"), pieceLength / 2);
        RecordingListener l2 = new RecordingListener();
        Storage s2 = newStorage(mi, l2);
        s2.check(0, null);
        assertTrue(s2.getBitField().get(0));
        assertFalse(s2.getBitField().get(1));
        assertFalse(s2.complete());
    }

    /**
     * <p>Verification runs on multiple worker threads: with more pieces than verify threads, every
     * piece must still be checked, corrupted pieces detected, and callbacks delivered in order.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or file I/O failure
     */
    @Test
    public void testParallelRecheckVerifiesAllPieces() throws Throwable {
        int pieceLength = PIECE_LENGTH;
        int pieces = 8;
        byte[] content = new byte[pieces * pieceLength];
        java.util.Random rnd = new java.util.Random(7);
        rnd.nextBytes(content);
        writeFile(new File(_dataDir, "a.dat"), content, 0, pieces * pieceLength);
        MetaInfo mi =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        Arrays.asList("a.dat"),
                                        Arrays.asList(Long.valueOf(pieces * pieceLength)),
                                        null,
                                        pieceLength,
                                        computeHashes(content, pieceLength))));
        List<Integer> expected = new ArrayList<Integer>();
        for (int i = 0; i < pieces; i++) {
            expected.add(Integer.valueOf(i));
        }

        RecordingListener l = new RecordingListener();
        Storage s = newStorage(mi, l);
        s.check(0, null);
        assertTrue(s.complete());
        assertEquals(0, s.needed());
        assertEquals(expected, l.checked);

        corrupt(new File(_dataDir, "a.dat"), 3 * pieceLength + pieceLength / 2); // piece 3
        corrupt(new File(_dataDir, "a.dat"), 6 * pieceLength + 7); // piece 6
        RecordingListener l2 = new RecordingListener();
        Storage s2 = newStorage(mi, l2);
        s2.check(0, null);
        for (int i = 0; i < pieces; i++) {
            if (i == 3 || i == 6) {
                assertFalse("piece " + i + " should be bad", s2.getBitField().get(i));
            } else {
                assertTrue("piece " + i + " should be good", s2.getBitField().get(i));
            }
        }
        assertFalse(s2.complete());
        assertEquals(2, s2.needed());
        assertEquals(expected, l2.checked);
    }

    /** <p>i2psnark.verifyThreads overrides the CPU-scaled default; unset falls back to the formula. */
    @Test
    public void testVerifyThreadsProperty() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        System.setProperty("i2psnark.verifyThreads", "7");
        try {
            assertEquals(7, Storage.getVerifyThreads(ctx));
        } finally {
            System.clearProperty("i2psnark.verifyThreads");
        }
        int fallback = Math.max(SystemVersion.getCores() / 4, 4);
        assertEquals(fallback, Storage.getVerifyThreads(ctx));
    }

    /**
     * <p>BEP 47: a pad-only piece is counted complete on a full recheck without hashing.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or verify I/O failure
     */
    @Test
    public void testRecheckTrustsPadOnlyPiece() throws Throwable {
        // a.dat [0, 16K) real piece, pad [16K, 32K) pad-only piece
        int pieceLength = PIECE_LENGTH;
        List<String> names = Arrays.asList("a.dat", ".pad/16384");
        List<Long> sizes = Arrays.asList(Long.valueOf(pieceLength), Long.valueOf(pieceLength));
        List<String> attrs = Arrays.asList("", "p");
        byte[] content = new byte[2 * pieceLength];
        for (int i = 0; i < pieceLength; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        // a.dat must exist so the recheck hashes; pad bytes are zeros
        writeFile(new File(_dataDir, "a.dat"), content, 0, pieceLength);
        MetaInfo mi =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        names,
                                        sizes,
                                        attrs,
                                        pieceLength,
                                        computeHashes(content, pieceLength))));
        RecordingListener l = new RecordingListener();
        Storage s = newStorage(mi, l);
        s.check(0, null);
        assertTrue(s.complete());
        assertEquals(0, s.needed());
        assertTrue(s.getBitField().get(1)); // pad-only piece trusted without hashing
    }

    /**
     * <p>All files unchanged (mtime &lt;= savedTime, lengths match): no hashing at all,
     * bitfield trusted.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or file I/O failure
     */
    @Test
    public void testTrustPathSkipsHashingWhenFilesUnchanged() throws Throwable {
        MetaInfo mi = buildTwoFileTorrent(PIECE_LENGTH * 2, PIECE_LENGTH * 2);
        Storage s1 = newStorage(mi, new RecordingListener());
        s1.check(0, null);
        BitField full = new BitField(s1.getBitField().getFieldBytes(), mi.getPieces());
        long savedTime = System.currentTimeMillis();
        // corrupt b.dat but keep its mtime before the save time - the trust path must not detect it
        corrupt(new File(_dataDir, "b.dat"), 0);
        setMtime(new File(_dataDir, "a.dat"), savedTime - 60000);
        setMtime(new File(_dataDir, "b.dat"), savedTime - 60000);

        RecordingListener l2 = new RecordingListener();
        Storage s2 = newStorage(mi, l2);
        s2.check(savedTime, full);
        assertTrue(s2.complete());
        assertEquals(0, l2.checked.size());
    }

    /**
     * <p>Single-file variant of the trust path.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or verify I/O failure
     */
    @Test
    public void testSingleFileTrustPathSkipsHashing() throws Throwable {
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        File base = new File(_dataDir, "single.dat");
        MetaInfo mi = buildSingleFileTorrent(base, PIECE_LENGTH * 2);
        RecordingListener l1 = new RecordingListener();
        Storage s1 = new Storage(util, base, mi, l1, true);
        s1.check(0, null);
        BitField full = new BitField(s1.getBitField().getFieldBytes(), mi.getPieces());
        long savedTime = System.currentTimeMillis();
        setMtime(base, savedTime - 60000);

        RecordingListener l2 = new RecordingListener();
        Storage s2 = new Storage(util, base, mi, l2, true);
        s2.check(savedTime, full);
        assertTrue(s2.complete());
        assertEquals(0, l2.checked.size());
    }

    // ----- desired per-file granularity, FAIL on the current all-or-nothing implementation -----

    /**
     * <p>B.dat modified after the save: only b.dat's pieces (2, 3) may be re-verified; a.dat's
     * pieces (0, 1) must be trusted without re-hashing.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or file I/O failure
     */
    @Test
    public void testOnlyPiecesInChangedFileAreRechecked() throws Throwable {
        MetaInfo mi = buildTwoFileTorrent(PIECE_LENGTH * 2, PIECE_LENGTH * 2);
        Storage s1 = newStorage(mi, new RecordingListener());
        s1.check(0, null);
        BitField full = new BitField(s1.getBitField().getFieldBytes(), mi.getPieces());
        long savedTime = System.currentTimeMillis();
        File b = new File(_dataDir, "b.dat");
        corrupt(b, 0);
        corrupt(b, PIECE_LENGTH);
        setMtime(b, savedTime + 60000);

        RecordingListener l2 = new RecordingListener();
        Storage s2 = newStorage(mi, l2);
        s2.check(savedTime, full);
        assertEquals(Arrays.asList(2, 3), l2.checked);
        assertEquals(Arrays.asList(Boolean.FALSE, Boolean.FALSE), l2.results);
        assertTrue(s2.getBitField().get(0));
        assertTrue(s2.getBitField().get(1));
        assertFalse(s2.getBitField().get(2));
        assertFalse(s2.getBitField().get(3));
        assertFalse(s2.complete());
    }

    /**
     * <p>
     * Piece 1 spans a.dat and b.dat (a.dat = 5000 bytes). Only b.dat is modified: piece 1 must be
     * re-verified (it intersects the changed file) while piece 0 stays trusted. This guards the
     * piece-to-file boundary logic.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or file I/O failure
     */
    @Test
    public void testSpanningPieceRecheckedWhenAdjacentFileChanged() throws Throwable {
        MetaInfo mi = buildTwoFileTorrent(5000, 3000);
        assertEquals(2, mi.getPieces());
        Storage s1 = newStorage(mi, new RecordingListener());
        s1.check(0, null);
        BitField full = new BitField(s1.getBitField().getFieldBytes(), mi.getPieces());
        long savedTime = System.currentTimeMillis();
        corrupt(new File(_dataDir, "b.dat"), 0);
        setMtime(new File(_dataDir, "b.dat"), savedTime + 60000);

        RecordingListener l2 = new RecordingListener();
        Storage s2 = newStorage(mi, l2);
        s2.check(savedTime, full);
        assertEquals(Arrays.asList(1), l2.checked);
        assertTrue(s2.getBitField().get(0));
        assertFalse(s2.getBitField().get(1));
    }

    /**
     * <p>
     * Partial saved state (only a.dat verified, b.dat still missing) and b.dat modified after the
     * save: only b.dat's pieces may be re-verified; a.dat's verified pieces stay trusted.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or file I/O failure
     */
    @Test
    public void testPartialSavedStateRechecksOnlyChangedFilePieces() throws Throwable {
        MetaInfo mi = buildTwoFileTorrent(PIECE_LENGTH * 2, PIECE_LENGTH * 2);
        Storage s1 = newStorage(mi, new RecordingListener());
        s1.check(0, null);
        BitField partial = new BitField(mi.getPieces());
        partial.set(0);
        partial.set(1);
        long savedTime = System.currentTimeMillis();
        File b = new File(_dataDir, "b.dat");
        corrupt(b, 0);
        corrupt(b, PIECE_LENGTH);
        setMtime(b, savedTime + 60000);

        RecordingListener l2 = new RecordingListener();
        Storage s2 = newStorage(mi, l2);
        s2.check(savedTime, partial);
        assertEquals(Arrays.asList(2, 3), l2.checked);
        assertTrue(s2.getBitField().get(0));
        assertTrue(s2.getBitField().get(1));
        assertFalse(s2.getBitField().get(2));
        assertFalse(s2.getBitField().get(3));
    }

    /**
     * <p>B.dat has the wrong length even with an old mtime: only b.dat's pieces may be re-verified,
     * proving the length check is per-file and independent of the mtime check.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or file I/O failure
     */
    @Test
    public void testLengthMismatchRechecksOnlyThatFile() throws Throwable {
        MetaInfo mi = buildTwoFileTorrent(PIECE_LENGTH * 2, PIECE_LENGTH * 2);
        Storage s1 = newStorage(mi, new RecordingListener());
        s1.check(0, null);
        BitField full = new BitField(s1.getBitField().getFieldBytes(), mi.getPieces());
        long savedTime = System.currentTimeMillis();
        File b = new File(_dataDir, "b.dat");
        RandomAccessFile raf = new RandomAccessFile(b, "rw");
        try {
            raf.setLength(PIECE_LENGTH / 2);
        } finally {
            raf.close();
        }
        setMtime(b, savedTime - 60000);

        RecordingListener l2 = new RecordingListener();
        Storage s2 = newStorage(mi, l2);
        s2.check(savedTime, full);
        assertEquals(Arrays.asList(2, 3), l2.checked);
        assertTrue(s2.getBitField().get(0));
        assertTrue(s2.getBitField().get(1));
        assertFalse(s2.getBitField().get(2));
        assertFalse(s2.getBitField().get(3));
    }

    // ----- BEP 47 padding -----

    /**
     * <p>Deterministic content for the given size: byte i has value (i * 31 + 7).
     *
     * @param size number of bytes to generate
     * @return a byte array of size bytes filled with the pattern
     */
    private static byte[] content(int size) {
        byte[] content = new byte[size];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        return content;
    }

    /**
     * <p>Creates a torrent from _dataDir and returns the resulting metainfo.
     *
     * @return the MetaInfo of the newly created torrent
     * @throws Throwable on directory scan or torrent write failure
     */
    private MetaInfo createTorrent() throws Throwable {
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        util.setShouldPadFiles(true);
        Storage created =
                new Storage(
                        util,
                        _dataDir,
                        "http://tracker.test",
                        null,
                        null,
                        false,
                        null,
                        new ArrayList<>());
        return created.getMetaInfo();
    }

    /**
     * <p>Multi-file creation with unaligned files: a .pad entry is inserted after each file except
     * the last so files end on piece boundaries, pad content hashes as zeros, the serialized
     * .torrent file round-trips losslessly, and the torrent verifies end to end.
     *
     * @throws Throwable on temp-dir write, torrent creation, or verify I/O failure
     */
    @Test
    public void testCreationPadsUnalignedMultiFileTorrent() throws Throwable {
        byte[] c = content(2000);
        writeFile(new File(_dataDir, "a.dat"), c, 0, 1000);
        writeFile(new File(_dataDir, "b.dat"), c, 1000, 1000);
        MetaInfo mi = createTorrent();
        // 64 KiB pieces (256 KiB default / 4): a.dat pads 64536 bytes, b.dat is last and stays
        assertEquals(3, mi.getFiles().size());
        assertEquals(Long.valueOf(1000), mi.getLengths().get(0));
        assertEquals(Long.valueOf(64536), mi.getLengths().get(1));
        assertEquals(Long.valueOf(1000), mi.getLengths().get(2));
        assertEquals(Arrays.asList(".pad", "64536"), mi.getFiles().get(1));
        assertFalse(mi.isPaddingFile(0));
        assertTrue(mi.isPaddingFile(1));
        assertFalse(mi.isPaddingFile(2));
        assertEquals(2, mi.getPieces());
        assertEquals(66536, mi.getTotalLength());
        // The written .torrent file (same bytes locked_writeMetaInfo persists) must re-parse
        // with identical info hash, lengths, attributes, and piece hashes. Parse renames the
        // dotfile .pad to _pad (Storage.filterName), matching the on-disk layout
        byte[] torrentData = mi.getTorrentData();
        MetaInfo reparsed = new MetaInfo(new ByteArrayInputStream(torrentData));
        assertArrayEquals(mi.getInfoHash(), reparsed.getInfoHash());
        assertEquals(Arrays.asList("a.dat"), reparsed.getFiles().get(0));
        assertEquals(Arrays.asList("_pad", "64536"), reparsed.getFiles().get(1));
        assertEquals(Arrays.asList("b.dat"), reparsed.getFiles().get(2));
        assertEquals(mi.getLengths(), reparsed.getLengths());
        assertEquals(mi.getPieces(), reparsed.getPieces());
        assertEquals(mi.getTotalLength(), reparsed.getTotalLength());
        assertTrue(reparsed.isPaddingFile(1));
        assertFalse(reparsed.isPaddingFile(0));
        assertFalse(reparsed.isPaddingFile(2));
        // A fresh runtime open of the same dir must verify every piece: the pad hashes as zeros
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        RecordingListener l = new RecordingListener();
        Storage s = new Storage(util, _dataDir, reparsed, l, true);
        s.check(0, null);
        assertTrue(s.complete());
        assertEquals(0, s.needed());
        // Padding is never materialized on disk
        assertFalse(new File(new File(_dataDir, "_pad"), "64536").exists());
        assertFalse(new File(new File(_dataDir, ".pad"), "64536").exists());
    }

    /**
     * <p>Creation with already-aligned files adds no pads and no attributes.
     *
     * @throws Throwable on temp-dir write, torrent creation, or verify I/O failure
     */
    @Test
    public void testCreationSkipsPadsForAlignedFiles() throws Throwable {
        byte[] c = content(2 * 65536);
        writeFile(new File(_dataDir, "a.dat"), c, 0, 65536);
        writeFile(new File(_dataDir, "b.dat"), c, 65536, 65536);
        MetaInfo mi = createTorrent();
        assertEquals(2, mi.getFiles().size());
        assertFalse(mi.isPaddingFile(0));
        assertFalse(mi.isPaddingFile(1));
        assertEquals(131072, mi.getTotalLength());
        assertEquals(2, mi.getPieces());
        // Round-trip: no pad entries or attributes may appear for aligned files
        MetaInfo reparsed = new MetaInfo(new ByteArrayInputStream(mi.getTorrentData()));
        assertEquals(mi.getFiles(), reparsed.getFiles());
        assertArrayEquals(mi.getInfoHash(), reparsed.getInfoHash());
        assertFalse(reparsed.isPaddingFile(0));
        assertFalse(reparsed.isPaddingFile(1));
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        RecordingListener l = new RecordingListener();
        Storage s = new Storage(util, _dataDir, mi, l, true);
        s.check(0, null);
        assertTrue(s.complete());
    }

    /**
     * <p>Single-file creation is never padded (no file list, no root-level attr support).
     *
     * @throws Throwable on temp-dir write, torrent creation, or verify I/O failure
     */
    @Test
    public void testCreationNeverPadsSingleFile() throws Throwable {
        File f = new File(_dataDir, "single.dat");
        byte[] c = content(5000);
        writeFile(f, c, 0, 5000);
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        Storage created =
                new Storage(util, f, "http://tracker.test", null, null, false, null, new ArrayList<>());
        MetaInfo mi = created.getMetaInfo();
        assertNull(mi.getFiles());
        assertEquals(5000, mi.getTotalLength());
        assertEquals(1, mi.getPieces());
        RecordingListener l = new RecordingListener();
        Storage s = new Storage(util, f, mi, l, true);
        s.check(0, null);
        assertTrue(s.complete());
        assertFalse(new File(_dataDir, ".pad").exists());
    }

    /**
     * <p>Creation with padding disabled adds no pads even for unaligned files, and the
     * metainfo has no padding attributes.
     *
     * @throws Throwable on temp-dir write, torrent creation, or verify I/O failure
     */
    @Test
    public void testCreationNoPadsWhenDisabled() throws Throwable {
        byte[] c = content(2000);
        writeFile(new File(_dataDir, "a.dat"), c, 0, 1000);
        writeFile(new File(_dataDir, "b.dat"), c, 1000, 1000);
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        util.setShouldPadFiles(false);
        Storage created =
                new Storage(
                        util,
                        _dataDir,
                        "http://tracker.test",
                        null,
                        null,
                        false,
                        null,
                        new ArrayList<>());
        MetaInfo mi = created.getMetaInfo();
        assertEquals(2, mi.getFiles().size());
        assertEquals(Arrays.asList("a.dat"), mi.getFiles().get(0));
        assertEquals(Arrays.asList("b.dat"), mi.getFiles().get(1));
        assertEquals(Long.valueOf(1000), mi.getLengths().get(0));
        assertEquals(Long.valueOf(1000), mi.getLengths().get(1));
        assertEquals(2000, mi.getTotalLength());
        assertFalse(mi.isPaddingFile(0));
        assertFalse(mi.isPaddingFile(1));
        // Round-trip: no pad entries may appear
        MetaInfo reparsed = new MetaInfo(new ByteArrayInputStream(mi.getTorrentData()));
        assertEquals(mi.getFiles(), reparsed.getFiles());
        assertEquals(mi.getLengths(), reparsed.getLengths());
        assertFalse(reparsed.isPaddingFile(0));
        assertFalse(reparsed.isPaddingFile(1));
        // Padding disabled never touches disk
        assertFalse(new File(_dataDir, ".pad").exists());
        assertFalse(new File(_dataDir, "_pad").exists());
    }

    /**
     * <p>Re-creating a torrent from a directory that already holds materialized pad files (e.g. the
     * data dir of a torrent created by an older version or another client) must not absorb the
     * synthetic files, and must produce the same metainfo. Covers both the .pad and the
     * parse-renamed _pad layouts.
     *
     * @throws Throwable on temp-dir write or torrent creation failure
     */
    @Test
    public void testRecreateSkipsExistingPadDir() throws Throwable {
        byte[] c = content(2000);
        writeFile(new File(_dataDir, "a.dat"), c, 0, 1000);
        writeFile(new File(_dataDir, "b.dat"), c, 1000, 1000);
        MetaInfo first = createTorrent();
        // Materialize the pad file entry manually, as a foreign client would
        File pad = new File(new File(_dataDir, ".pad"), "64536");
        assertTrue(pad.getParentFile().mkdirs() || pad.getParentFile().isDirectory());
        writeFile(pad, new byte[64536], 0, 64536);
        MetaInfo second = createTorrent();
        assertEquals(first.getFiles(), second.getFiles());
        assertArrayEquals(first.getInfoHash(), second.getInfoHash());
        // Parse-renamed layout: a _pad directory must be skipped too
        assertTrue(new File(_dataDir, ".pad").renameTo(new File(_dataDir, "_pad")));
        MetaInfo third = createTorrent();
        assertEquals(first.getFiles(), third.getFiles());
        assertArrayEquals(first.getInfoHash(), third.getInfoHash());
    }

    /**
     * <p>Creation from a truly empty folder fails with the plain no-data message.
     *
     * @throws Throwable never thrown: the expected IOException is caught and checked inline
     */
    @Test
    public void testCreationEmptyDirThrowsNoData() throws Throwable {
        File empty = new File(_dataDir, "empty");
        assertTrue(empty.mkdir());
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        try {
            new Storage(
                    util,
                    empty,
                    "http://tracker.test",
                    null,
                    null,
                    false,
                    null,
                    new ArrayList<>());
            fail("expected IOException");
        } catch (IOException ioe) {
            assertEquals("Torrent contains no data", ioe.getMessage());
        }
    }

    /**
     * <p>Creation skips unreadable files with a warning; only readable data is torrented.
     *
     * @throws Throwable on temp-dir write or torrent creation failure
     */
    @Test
    public void testCreationSkipsUnreadableFile() throws Throwable {
        File sub = new File(_dataDir, "mixed");
        assertTrue(sub.mkdir());
        byte[] c = content(2000);
        writeFile(new File(sub, "good.dat"), c, 0, 1000);
        File bad = new File(sub, "bad.dat");
        writeFile(bad, c, 1000, 1000);
        assertTrue(bad.setReadable(false));
        org.junit.Assume.assumeFalse("running as root, cannot test permissions", bad.canRead());
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        MetaInfo mi =
                new Storage(
                                util,
                                sub,
                                "http://tracker.test",
                                null,
                                null,
                                false,
                                null,
                                new ArrayList<>())
                        .getMetaInfo();
        assertEquals(1, mi.getFiles().size());
        assertEquals(1000, mi.getTotalLength());
    }

    /** <p>The no-data message distinguishes a permission problem from an empty folder. */
    @Test
    public void testNoDataMessage() {
        assertEquals(
                "Torrent contains no data",
                Storage.noDataMessage(new File("/data"), new ArrayList<String>()));
        String msg =
                Storage.noDataMessage(
                        new File("/data"), Arrays.asList("/data/sub1", "/data/sub2"));
        assertTrue(msg, msg.contains("2 file(s)"));
        assertTrue(msg, msg.contains("/data/sub1"));
        assertFalse(msg, msg.contains("empty"));
    }

    private static void setMtime(File f, long time) {
        assertTrue("setLastModified failed for " + f, f.setLastModified(time));
    }

    // ----- putPiece rectification -----

    /** <p>A no-op bandwidth listener for filling PartialPieces. */
    private static class NullBandwidthListener implements BandwidthListener {
        @Override
        public long getUploadRate() { return 0; }

        @Override
        public long getDownloadRate() { return 0; }

        @Override
        public void uploaded(int size) {}

        @Override
        public void downloaded(int size) {}

        @Override
        public boolean shouldSend(int size) { return false; }

        @Override
        public boolean shouldRequest(Peer peer, int size) { return false; }

        @Override
        public long getUpBWLimit() { return 0; }

        @Override
        public long getDownBWLimit() { return 0; }

        @Override
        public boolean overUpBWLimit() { return false; }

        @Override
        public boolean overDownBWLimit() { return false; }
    }

    /**
     * <p>Builds a PartialPiece filled with the deterministic content of the given piece.
     *
     * @param mi the metainfo providing the piece length
     * @param piece the piece number to fill
     * @return a PartialPiece holding the complete piece data
     * @throws Throwable on piece read failure
     */
    private PartialPiece fullPiece(MetaInfo mi, int piece) throws Throwable {
        int len = mi.getPieceLength(piece);
        PartialPiece pp = new PartialPiece(new Piece(piece), len, null);
        byte[] data = new byte[len];
        long base = (long) piece * PIECE_LENGTH;
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) ((base + i) * 31 + 7 & 0xff);
        }
        pp.read(new DataInputStream(new ByteArrayInputStream(data)), 0, len, new NullBandwidthListener());
        return pp;
    }

    /**
     * <p>When the data file cannot be opened read-write (read-only storage state
     * or file permissions), checkRAF() opens it "r" and the write fails with
     * EBADF - the exact failure seen in the field ("Error writing to storage
     * [piece N]", "Caused by: Bad file descriptor"). putPiece must close the
     * handle, make the file writable, and retry with a forced RW reopen, so
     * the piece lands instead of the torrent stopping.
     *
     * @throws Throwable on torrent build, verify I/O, or piece write failure
     */
    @Test
    public void testPutPieceRetriesAfterReadOnlyHandle() throws Throwable {
        File f = new File(_dataDir, "single.dat");
        MetaInfo mi = buildSingleFileTorrent(f, PIECE_LENGTH * 3);
        corrupt(f, PIECE_LENGTH); // piece 1 no longer matches its hash, so it stays wanted
        assertTrue(f.setWritable(false));
        try {
            I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
            RecordingListener l = new RecordingListener();
            Storage s = new Storage(util, f, mi, l, true);
            // piece 1 is re-verified bad; the file handle stays open read-only
            s.check(0, null);
            assertFalse(s.getBitField().get(1));
            assertTrue(s.putPiece(fullPiece(mi, 1)));
            assertTrue(s.getBitField().get(1));
            // the retried write must have landed on disk, restoring the original byte
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                raf.seek(PIECE_LENGTH);
                assertEquals((byte) ((PIECE_LENGTH) * 31 + 7 & 0xff), raf.readByte());
            } finally {
                raf.close();
            }
        } finally {
            f.setWritable(true);
        }
    }

    /** <p>Classify maps OS errno text and typed NIO exceptions to classified errors. */
    @Test
    public void testClassifyStorageError() {
        // Unix errno text via plain java.io exceptions
        assertClassify(StorageError.NO_SPACE, new IOException("No space left on device"));
        assertClassify(StorageError.PERMISSION, new IOException("Permission denied"));
        assertClassify(StorageError.READ_ONLY, new IOException("Read-only file system"));
        assertClassify(StorageError.QUOTA, new IOException("Disk quota exceeded"));
        assertClassify(StorageError.IO_ERROR, new IOException("Input/output error"));
        assertClassify(StorageError.TOO_MANY_OPEN, new IOException("Too many open files"));
        assertClassify(StorageError.STALE_HANDLE, new IOException("Bad file descriptor"));
        assertClassify(StorageError.MISSING, new IOException("No such file or directory"));
        assertClassify(StorageError.IS_DIRECTORY, new IOException("Is a directory"));
        assertClassify(StorageError.NAME_TOO_LONG, new IOException("File name too long"));
        assertClassify(StorageError.OTHER, new IOException((String) null));
        assertClassify(StorageError.OTHER, new IOException("something odd"));
        // Windows canonical texts
        assertClassify(StorageError.NO_SPACE, new IOException("There is not enough space on the disk."));
        assertClassify(StorageError.MISSING, new IOException("The system cannot find the file specified"));
        assertClassify(StorageError.PERMISSION, new IOException("Access is denied"));
        assertClassify(StorageError.PERMISSION, new IOException("A required privilege is not held by the client"));
        assertClassify(StorageError.IO_ERROR, new IOException("The device is not ready"));
        assertClassify(StorageError.STALE_HANDLE, new IOException("The process cannot access the file because it is being used by another process"));
    }

    /** <p>Typed NIO exceptions classify without any message parsing. */
    @Test
    public void testClassifyTypedExceptions() {
        assertClassify(StorageError.MISSING, new NoSuchFileException("/data/torrent/file1"));
        assertClassify(StorageError.MISSING, new FileNotFoundException("/data/torrent/file1"));
        assertClassify(StorageError.PERMISSION, new AccessDeniedException("/data/torrent/file1"));
        assertClassify(StorageError.IS_DIRECTORY, new NotDirectoryException("/data/torrent/file1"));
        assertClassify(StorageError.READ_ONLY, new FileSystemException("/data/torrent/file1", null, "Read-only file system"));
        assertClassify(StorageError.STALE_HANDLE, new FileSystemException("/data/torrent/file1", null, "Bad file descriptor"));
        assertClassify(StorageError.MISSING, new FileSystemException("/data/torrent/file1", null, "No such file or directory"));
        // a path containing an errno phrase must not mislead the reason-only match
        assertClassify(StorageError.OTHER, new FileSystemException("/data/no space left on device/file1", null, "Something else went wrong"));
        assertClassify(StorageError.OTHER, new FileSystemException("/data/torrent/file1"));
    }

    /** <p>Describe preserves the raw text only for unclassified errors. */
    @Test
    public void testDescribe() {
        assertEquals("No space left on device", StorageError.describe(new IOException("No space left on device")));
        assertEquals("Permission denied", StorageError.describe(new AccessDeniedException("/x")));
        assertEquals("I/O error: something odd", StorageError.describe(new IOException("something odd")));
        assertEquals("I/O error", StorageError.describe(new IOException((String) null)));
    }

    /** <p>The fatal set is the deduplicated single source of truth for stopping a torrent. */
    @Test
    public void testFatalFlags() {
        StorageError[] fatal = {StorageError.NO_SPACE, StorageError.PERMISSION, StorageError.READ_ONLY,
                                StorageError.QUOTA, StorageError.IO_ERROR, StorageError.IS_DIRECTORY,
                                StorageError.NAME_TOO_LONG};
        for (StorageError e : fatal) {
            assertTrue(e.name(), e.isFatal());
        }
        StorageError[] transientErrors = {StorageError.TOO_MANY_OPEN, StorageError.STALE_HANDLE,
                                          StorageError.MISSING, StorageError.OTHER};
        for (StorageError e : transientErrors) {
            assertFalse(e.name(), e.isFatal());
        }
    }

    private static void assertClassify(StorageError expected, IOException ioe) {
        assertEquals(expected.name(), expected, StorageError.classify(ioe));
    }

    /**
     * <p>BEP 47: isRangePadding() maps byte ranges onto padding files.
     *
     * @throws Throwable on metainfo parse or temp-dir write failure
     */
    @Test
    public void testIsRangePadding() throws Throwable {
        // a.dat [0,1000), pad [1000,1500), b.dat [1500,2500) — one 4096-byte piece
        List<String> names = Arrays.asList("a.dat", ".pad/500", "b.dat");
        List<Long> sizes =
                Arrays.asList(Long.valueOf(1000), Long.valueOf(500), Long.valueOf(1000));
        List<String> attrs = Arrays.asList("", "p", "");
        byte[] content = new byte[2500];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        MetaInfo mi =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        names,
                                        sizes,
                                        attrs,
                                        PIECE_LENGTH,
                                        computeHashes(content, PIECE_LENGTH))));

        assertFalse(mi.isRangePadding(0, 999)); // inside a.dat
        assertFalse(mi.isRangePadding(0, 1));
        assertTrue(mi.isRangePadding(1000, 500)); // exactly the pad file
        assertTrue(mi.isRangePadding(1000, 1));
        assertTrue(mi.isRangePadding(1499, 1));
        assertFalse(mi.isRangePadding(999, 3)); // spans a.dat -> pad
        assertFalse(mi.isRangePadding(1000, 501)); // spans pad -> b.dat
        assertFalse(mi.isRangePadding(1500, 500)); // inside b.dat, exact pad boundary
        assertFalse(mi.isRangePadding(0, 2500)); // whole torrent
        assertFalse(mi.isRangePadding(1000, 0)); // zero length

        // single-file torrents have no padding
        MetaInfo single = buildSingleFileTorrent(new File(_dataDir, "s.dat"), 2048);
        assertFalse(single.isRangePadding(0, 100));
        assertFalse(single.isRangePadding(0, 2048));
    }

    /**
     * <p>BEP 47: getRequest() never requests padding-only sub-blocks and the piece still completes.
     *
     * @throws Throwable on metainfo parse failure
     */
    @Test
    public void testPartialPieceSkipsPaddingChunks() throws Throwable {
        int pieceLength = 2 * PeerState.PARTSIZE; // one piece, eight 4K sub-blocks
        // a.dat [0, 128K) real, pad [128K, 256K) padding
        List<String> names = Arrays.asList("a.dat", ".pad/131072");
        List<Long> sizes =
                Arrays.asList(
                        Long.valueOf(PeerState.PARTSIZE), Long.valueOf(PeerState.PARTSIZE));
        List<String> attrs = Arrays.asList("", "p");
        byte[] content = new byte[pieceLength];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        for (int i = PeerState.PARTSIZE; i < pieceLength; i++) {
            content[i] = 0; // pad bytes are zeros
        }
        MetaInfo mi =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        names,
                                        sizes,
                                        attrs,
                                        pieceLength,
                                        computeHashes(content, pieceLength))));
        assertFalse(mi.isRangePadding(0, PeerState.PARTSIZE));
        assertTrue(mi.isRangePadding(PeerState.PARTSIZE, PeerState.PARTSIZE));

        PartialPiece pp = new PartialPiece(new Piece(0), pieceLength, _dataDir, mi);
        Request r = pp.getRequest();
        assertNotNull(r);
        assertEquals(0, r.off);
        // the real sub-blocks merge into one full-size request
        assertEquals(PeerState.PARTSIZE, r.len);
        // chunk 0 arrives; the padding-only sub-blocks must never be requested
        markAll(pp, 0, 4);
        assertNull(pp.getRequest());
        assertTrue(pp.isComplete());

        // without metainfo nothing is padding, so the second half is requested in full
        PartialPiece noMeta = new PartialPiece(new Piece(0), pieceLength, _dataDir);
        Request r2 = noMeta.getRequest();
        assertNotNull(r2);
        assertEquals(0, r2.off);
        assertEquals(PeerState.PARTSIZE, r2.len);
        markAll(noMeta, 0, 4);
        Request r3 = noMeta.getRequest();
        assertNotNull(r3);
        assertEquals(PeerState.PARTSIZE, r3.off);
        assertEquals(PeerState.PARTSIZE, r3.len);
        assertFalse(noMeta.isComplete());

        // four chunks [pad, real, real, real]: out-of-order arrival of chunk 1 must not
        // corrupt the request offset (a bogus-offset or zero-length Request would be
        // generated otherwise)
        int pieceLength4 = 4 * PeerState.PARTSIZE;
        List<String> names4 = Arrays.asList(".pad/131072", "x.dat", "y.dat", "z.dat");
        List<Long> sizes4 =
                Arrays.asList(
                        Long.valueOf(PeerState.PARTSIZE),
                        Long.valueOf(PeerState.PARTSIZE),
                        Long.valueOf(PeerState.PARTSIZE),
                        Long.valueOf(PeerState.PARTSIZE));
        List<String> attrs4 = Arrays.asList("p", "", "", "");
        MetaInfo mi4 =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        names4,
                                        sizes4,
                                        attrs4,
                                        pieceLength4,
                                        computeHashes(new byte[pieceLength4], pieceLength4))));
        PartialPiece pp4 = new PartialPiece(new Piece(0), pieceLength4, _dataDir, mi4);
        markAll(pp4, 4, 4); // out-of-order arrival of chunk 1
        Request r4 = pp4.getRequest();
        assertNotNull(r4);
        assertEquals(2 * PeerState.PARTSIZE, r4.off);
        assertEquals(PeerState.PARTSIZE, r4.len);
        markAll(pp4, 8, 4);
        markAll(pp4, 12, 4);
        // chunk 0 was padding: skipped, no request, piece complete
        assertNull(pp4.getRequest());
        assertTrue(pp4.isComplete());
    }

    /**
     * <p>BEP 47: a chunk straddling a padding file is fetched at sub-block granularity, so the
     * fully-padding sub-block is never requested and at most one 4K sub-block of padding is
     * wasted.
     *
     * @throws Throwable on metainfo parse failure
     */
    @Test
    public void testPartialPieceCapsStraddlingPad() throws Throwable {
        // a.dat [0, 10K) real, pad [10K, 16K): sub-block 2 straddles, sub-block 3 is all padding
        int pieceLength = PeerState.PARTSIZE;
        List<String> names = Arrays.asList("a.dat", ".pad/6144");
        List<Long> sizes = Arrays.asList(Long.valueOf(10240), Long.valueOf(6144));
        List<String> attrs = Arrays.asList("", "p");
        byte[] content = new byte[pieceLength];
        for (int i = 0; i < pieceLength; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        for (int i = 10240; i < pieceLength; i++) {
            content[i] = 0; // pad bytes are zeros
        }
        MetaInfo mi =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        names,
                                        sizes,
                                        attrs,
                                        pieceLength,
                                        computeHashes(content, pieceLength))));
        assertTrue(mi.isRangePadding(12288, 4096)); // sub-block 3 fully padding
        assertFalse(mi.isRangePadding(8192, 4096)); // sub-block 2 straddles

        PartialPiece pp = new PartialPiece(new Piece(0), pieceLength, _dataDir, mi);
        // the real run [0, 12K) is one request; the all-padding sub-block [12K, 16K) is skipped
        Request r = pp.getRequest();
        assertNotNull(r);
        assertEquals(0, r.off);
        assertEquals(12288, r.len);
        // the three real sub-blocks arrive; the pad sub-block is marked as received, piece complete
        markAll(pp, 0, 3);
        assertNull(pp.getRequest());
        assertTrue(pp.isComplete());
    }

    /**
     * <p>BEP 47: a long padding tail leaves a single real sub-block; no padding is requested.
     *
     * @throws Throwable on metainfo parse failure
     */
    @Test
    public void testPartialPieceSkipsLongPadTail() throws Throwable {
        // a.dat [0, 4K) real, pad [4K, 16K)
        int pieceLength = PeerState.PARTSIZE;
        List<String> names = Arrays.asList("a.dat", ".pad/12288");
        List<Long> sizes = Arrays.asList(Long.valueOf(4096), Long.valueOf(12288));
        List<String> attrs = Arrays.asList("", "p");
        byte[] content = new byte[pieceLength];
        for (int i = 0; i < 4096; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        MetaInfo mi =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        names,
                                        sizes,
                                        attrs,
                                        pieceLength,
                                        computeHashes(content, pieceLength))));
        assertTrue(mi.isRangePadding(4096, 4096));

        PartialPiece pp = new PartialPiece(new Piece(0), pieceLength, _dataDir, mi);
        Request r = pp.getRequest();
        assertNotNull(r);
        assertEquals(0, r.off);
        assertEquals(4096, r.len); // only the real sub-block, no padding requested
        markAll(pp, 0, 1);
        assertNull(pp.getRequest());
        assertTrue(pp.isComplete());
    }

    /**
     * <p>getDownloaded() on an empty piece whose length is not a multiple of the 4K sub-block size
     * must return 0, not throw (the short-tail correction must not index the bitfield when
     * nothing is received).
     */
    @Test
    public void testPartialPieceGetDownloadedEmpty() {
        int pieceLength = PeerState.PARTSIZE + 2048; // not a multiple of 4096
        PartialPiece pp = new PartialPiece(new Piece(0), pieceLength, _dataDir);
        assertEquals(0, pp.getDownloaded());
        // one sub-block received: a full sub-block - the short tail is the
        // LAST sub-block, which is not present, so no correction applies
        // (the pre-fix code corrected by the set-bit count and returned 2048)
        pp.markSubBlock(0);
        assertEquals(4096, pp.getDownloaded());
        // the tail sub-block (the LAST one, index 4) alone credits its real
        // short length
        PartialPiece tail = new PartialPiece(new Piece(1), pieceLength, _dataDir);
        tail.markSubBlock(4);
        assertEquals(2048, tail.getDownloaded());
        // fully received: the full length, including the short tail
        markAll(pp, 1, 4);
        assertTrue(pp.isComplete());
        assertEquals(pieceLength, pp.getDownloaded());
    }

    /**
     * <p>A temp-file piece (piece length above MAX_IN_MEM) whose trailing sub-blocks are padding is
     * only written up to the last real sub-block, leaving the temp file shorter than the piece.
     * getHash() must still complete: the pad suffix reads back as zeros, not EOF.
     *
     * @throws Throwable on temp-file write or hashing failure
     */
    @Test
    public void testPartialPieceTempFilePadSuffixHash() throws Throwable {
        int pieceLength = 1024 * 1024 + 8192; // > MAX_IN_MEM: temp-file path
        PartialPiece pp = new PartialPiece(new Piece(0), pieceLength, _dataDir);
        byte[] data = new byte[1024 * 1024];
        pp.read(new DataInputStream(new ByteArrayInputStream(data)), 0, data.length, new StubBWL());
        int subBlocks = pieceLength / 4096;
        pp.markSubBlock(subBlocks - 2); // trailing pad sub-blocks, never written to disk
        pp.markSubBlock(subBlocks - 1);
        assertTrue(pp.isComplete());
        assertEquals(20, pp.getHash().length);
    }

    /** <p>Minimal BandwidthListener for partial piece read tests. */
    private static class StubBWL implements BandwidthListener {

        @Override
        public long getUploadRate() {
            return 0;
        }

        @Override
        public long getDownloadRate() {
            return 0;
        }

        @Override
        public void uploaded(int size) {}

        @Override
        public void downloaded(int size) {}

        @Override
        public boolean shouldSend(int size) {
            return true;
        }

        @Override
        public boolean shouldRequest(Peer peer, int size) {
            return true;
        }

        @Override
        public long getUpBWLimit() {
            return -1;
        }

        @Override
        public long getDownBWLimit() {
            return -1;
        }

        @Override
        public boolean overUpBWLimit() {
            return false;
        }

        @Override
        public boolean overDownBWLimit() {
            return false;
        }
    }

    /**
     * <p>Marks the given sub-blocks as received, simulating their arrival.
     *
     * @param pp the piece whose sub-blocks are marked
     * @param start the index of the first sub-block to mark
     * @param count the number of consecutive sub-blocks to mark
     */
    private static void markAll(PartialPiece pp, int start, int count) {
        for (int i = 0; i < count; i++) {
            pp.markSubBlock(start + i);
        }
    }

    /**
     * <p>Padding directory names are recognized by exact case-sensitive match.
     */
    @Test
    public void testIsPadDir() {
        assertTrue(Storage.isPadDir(".pad"));
        assertTrue(Storage.isPadDir("_pad"));
        assertFalse(Storage.isPadDir(".Pad"));
        assertFalse(Storage.isPadDir("_Pad"));
        assertFalse(Storage.isPadDir("pad"));
        assertFalse(Storage.isPadDir(".pads"));
        assertFalse(Storage.isPadDir(""));
        assertFalse(Storage.isPadDir(null));
    }

    /**
     * <p>CountNonPad excludes padding directories from a directory listing, so
     * they do not count toward the max files per torrent limit.
     *
     * @throws Throwable on temp-dir mkdir or file creation failure
     */
    @Test
    public void testCountNonPad() throws Throwable {
        File dir = new File(_dataDir, "src");
        assertTrue(dir.mkdir());
        File pad = new File(dir, ".pad");
        assertTrue(pad.mkdir());
        File pad2 = new File(dir, "_pad");
        assertTrue(pad2.mkdir());
        File real = new File(dir, "real");
        assertTrue(real.mkdir());
        File f1 = new File(dir, "a.bin");
        assertTrue(f1.createNewFile());
        File f2 = new File(dir, "b.bin");
        assertTrue(f2.createNewFile());
        File f3 = new File(dir, ".hidden");
        assertTrue(f3.createNewFile());
        assertEquals(6, dir.listFiles().length);
        assertEquals(4, Storage.countNonPad(dir.listFiles()));
        assertEquals(0, Storage.countNonPad(null));
    }

    // ----- i2psnark.tempDir staging -----

    /**
     * <p>Blocks until the background copy has moved the file to the data dir
     * (finalFile present, workFile gone).
     *
     * @param finalFile the data-dir file expected once the move completes
     * @param workFile the staging file that must disappear
     * @throws Throwable if the move is not seen within 30 seconds, or the sleep is interrupted
     */
    private static void waitForMove(File finalFile, File workFile) throws Throwable {
        long deadline = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < deadline) {
            if (finalFile.exists() && !workFile.exists()) {
                return;
            }
            Thread.sleep(50);
        }
        fail("file was not moved to " + finalFile);
    }

    /**
     * <p>Asserts that the file's bytes match the deterministic torrent content
     * (byte i of the torrent = (i * 31 + 7) &amp; 0xff). The file is a contiguous
     * run of the torrent starting at offset <code>start</code>.
     *
     * @param f the file to check
     * @param start the torrent offset where the file's content begins
     * @param len the expected file length in bytes
     * @throws IOException if the file cannot be opened or readFully hits EOF before len bytes
     */
    private static void assertContent(File f, long start, int len) throws IOException {
        assertEquals((long) len, f.length());
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            byte[] buf = new byte[len];
            raf.readFully(buf);
            for (int i = 0; i < len; i++) {
                assertEquals("byte " + (start + i), (byte) (((start + i) * 31 + 7) & 0xff), buf[i]);
            }
        } finally {
            raf.close();
        }
    }

    /**
     * <p>With i2psnark.tempDir set, check() writes incomplete files into the
     * per-torrent staging subdir, leaves the data dir empty, reports
     * data-dir paths through getFiles(), and deleteStagingData() removes the
     * staging data.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or staging I/O failure
     */
    @Test
    public void testStagingFilesCreatedInTempDir() throws Throwable {
        File tempDir = new File(_baseDir, "temp");
        assertTrue(tempDir.mkdir());
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        util.setTempDirProp(tempDir.getAbsolutePath());
        MetaInfo mi =
                buildTorrentNoData(
                        Arrays.asList("a.dat", "b.dat"),
                        Arrays.asList(Long.valueOf(PIECE_LENGTH * 2), Long.valueOf(PIECE_LENGTH * 2)));
        RecordingListener l = new RecordingListener();
        Storage s = newStorage(mi, l, util);
        s.check(0, null);
        File staging = Storage.getStagingBase(tempDir.getAbsolutePath(), s.getBaseName(), mi);
        assertTrue(staging.isDirectory());
        assertEquals(staging, s.getStagingDir());
        // zero-length work files in staging, nothing in the data dir
        assertFalse(new File(_dataDir, "a.dat").exists());
        assertFalse(new File(_dataDir, "b.dat").exists());
        assertTrue(new File(staging, "a.dat").isFile());
        assertTrue(new File(staging, "b.dat").isFile());
        // indexOf resolves the staging (physical) location as well as the
        // final data-dir path, so a staging-tree listing still shows status
        assertEquals(0, s.indexOf(new File(staging, "a.dat")));
        assertEquals(1, s.indexOf(new File(staging, "b.dat")));
        assertEquals(0, s.indexOf(new File(_dataDir, "a.dat")));
        assertEquals(1, s.indexOf(new File(_dataDir, "b.dat")));
        // the merged listing shows the staged files although the data dir is empty
        File[] merged = s.listMerged("/");
        assertEquals(2, merged.length);
        Set<String> mergedNames = new HashSet<>();
        for (File f : merged) {
            mergedNames.add(f.getName());
        }
        assertEquals(new HashSet<>(Arrays.asList("a.dat", "b.dat")), mergedNames);
        // zero-length files force a full recheck; nothing hashes, nothing completes
        assertEquals(0, l.checked.size());
        assertEquals(4, s.needed());
        // getFiles() exposes the final data-dir paths
        assertEquals(
                Arrays.asList(new File(_dataDir, "a.dat"), new File(_dataDir, "b.dat")),
                s.getFiles());
        // deleting the torrent clears the staging dir
        s.deleteStagingData();
        assertFalse(staging.exists());
    }

    /**
     * <p>A file whose pieces are all downloaded is copied into the data dir on a
     * background thread, with content intact; other files stay staged until
     * their pieces complete.
     *
     * @throws Throwable on staging I/O or interrupted move wait
     */
    @Test
    public void testStagingMovesFileOnCompletion() throws Throwable {
        File tempDir = new File(_baseDir, "temp");
        assertTrue(tempDir.mkdir());
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        util.setTempDirProp(tempDir.getAbsolutePath());
        MetaInfo mi =
                buildTorrentNoData(
                        Arrays.asList("a.dat", "b.dat"),
                        Arrays.asList(Long.valueOf(PIECE_LENGTH * 2), Long.valueOf(PIECE_LENGTH * 2)));
        Storage s = newStorage(mi, new RecordingListener(), util);
        s.check(0, null);
        File staging = Storage.getStagingBase(tempDir.getAbsolutePath(), s.getBaseName(), mi);
        File finalA = new File(_dataDir, "a.dat");
        File finalB = new File(_dataDir, "b.dat");
        // pieces 0 and 1 complete a.dat: it moves to the data dir
        assertTrue(s.putPiece(fullPiece(mi, 0)));
        assertTrue(s.putPiece(fullPiece(mi, 1)));
        waitForMove(finalA, new File(staging, "a.dat"));
        assertContent(finalA, 0, PIECE_LENGTH * 2);
        // b.dat is still staged
        assertTrue(new File(staging, "b.dat").exists());
        assertFalse(finalB.exists());
        // the merged listing shows the moved file and the staged one
        File[] merged = s.listMerged("/");
        assertEquals(2, merged.length);
        Set<String> mergedNames = new HashSet<>();
        for (File f : merged) {
            mergedNames.add(f.getName());
        }
        assertEquals(new HashSet<>(Arrays.asList("a.dat", "b.dat")), mergedNames);
        // the remaining pieces complete b.dat
        assertTrue(s.putPiece(fullPiece(mi, 2)));
        assertTrue(s.putPiece(fullPiece(mi, 3)));
        waitForMove(finalB, new File(staging, "b.dat"));
        assertTrue(s.complete());
        assertContent(finalB, PIECE_LENGTH * 2, PIECE_LENGTH * 2);
        assertFalse(new File(staging, "b.dat").exists());
    }

    /**
     * <p>After a restart (simulated with a saved bitfield), a data-dir file is
     * trusted from the saved state without re-hashing, and a staging file with
     * matching length and mtime is trusted too. Unfinished pieces keep their
     * saved clear bits and complete in place, moving out on completion.
     *
     * @throws Throwable on staging I/O or interrupted move wait
     */
    @Test
    public void testStagingResumeTrustsSavedState() throws Throwable {
        File tempDir = new File(_baseDir, "temp");
        assertTrue(tempDir.mkdir());
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        util.setTempDirProp(tempDir.getAbsolutePath());
        MetaInfo mi =
                buildTorrentNoData(
                        Arrays.asList("a.dat", "b.dat"),
                        Arrays.asList(Long.valueOf(PIECE_LENGTH * 2), Long.valueOf(PIECE_LENGTH * 2)));
        Storage s1 = newStorage(mi, new RecordingListener(), util);
        s1.check(0, null);
        assertTrue(s1.putPiece(fullPiece(mi, 0)));
        assertTrue(s1.putPiece(fullPiece(mi, 1)));
        File staging = Storage.getStagingBase(tempDir.getAbsolutePath(), s1.getBaseName(), mi);
        File finalA = new File(_dataDir, "a.dat");
        waitForMove(finalA, new File(staging, "a.dat"));
        // b.dat is still staged (ballooned to full length by check()):
        // a.dat lives in the data dir
        BitField partial = new BitField(mi.getPieces());
        partial.set(0);
        partial.set(1);
        long savedTime = System.currentTimeMillis();
        setMtime(finalA, savedTime - 60000);

        RecordingListener l2 = new RecordingListener();
        Storage s2 = newStorage(mi, l2, util);
        s2.check(savedTime, partial);
        // both files trusted: nothing re-hashed, saved bits kept
        assertTrue(l2.checked.isEmpty());
        assertTrue(l2.results.isEmpty());
        assertTrue(s2.getBitField().get(0));
        assertTrue(s2.getBitField().get(1));
        assertFalse(s2.getBitField().get(2));
        assertFalse(s2.getBitField().get(3));
        assertEquals(2, s2.needed());
        assertTrue(finalA.exists());
        // completing b.dat moves it into the data dir
        assertTrue(s2.putPiece(fullPiece(mi, 2)));
        assertTrue(s2.putPiece(fullPiece(mi, 3)));
        waitForMove(new File(_dataDir, "b.dat"), new File(staging, "b.dat"));
        assertTrue(s2.complete());
        assertContent(new File(_dataDir, "b.dat"), PIECE_LENGTH * 2, PIECE_LENGTH * 2);
    }

    /**
     * <p>Single-file torrents: check() creates the work file in staging (the data
     * file appears only once the torrent is complete).
     *
     * @throws Throwable on staging I/O or interrupted move wait
     */
    @Test
    public void testStagingSingleFileMovesOnCompletion() throws Throwable {
        File tempDir = new File(_baseDir, "temp");
        assertTrue(tempDir.mkdir());
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        util.setTempDirProp(tempDir.getAbsolutePath());
        File base = new File(_dataDir, "single.dat");
        MetaInfo mi = buildSingleFileTorrentNoData(base, PIECE_LENGTH * 2);
        RecordingListener l = new RecordingListener();
        Storage s = new Storage(util, base, mi, l, true);
        s.check(0, null);
        // work file in staging, nothing in the data dir, nothing hashed
        assertFalse(base.exists());
        File staging = Storage.getStagingBase(tempDir.getAbsolutePath(), s.getBaseName(), mi);
        File workFile = new File(staging, "single.dat");
        assertTrue(workFile.isFile());
        assertEquals(staging, s.getStagingDir());
        // indexOf resolves both the staging (physical) and final locations
        assertEquals(0, s.indexOf(workFile));
        assertEquals(0, s.indexOf(base));
        assertEquals(0, l.checked.size());
        assertEquals(2, s.needed());
        // completing the torrent moves the file into the data dir
        assertTrue(s.putPiece(fullPiece(mi, 0)));
        assertTrue(s.putPiece(fullPiece(mi, 1)));
        waitForMove(base, new File(Storage.getStagingBase(tempDir.getAbsolutePath(), s.getBaseName(), mi), "single.dat"));
        assertTrue(s.complete());
        assertContent(base, 0, PIECE_LENGTH * 2);
    }

    // ----- file name / remaining index alignment -----

    /**
     * <p>getFileNames() must be index-aligned with remaining2(): callers pair the two to ask
     * whether a given file is complete, so a list that skips an entry shifts every
     * remaining count onto the wrong file.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or verify I/O failure
     */
    @Test
    public void testFileNamesAlignedWithRemaining() throws Throwable {
        MetaInfo mi = buildTwoFileTorrent(PIECE_LENGTH, PIECE_LENGTH);
        Storage s = newStorage(mi, new RecordingListener());
        s.check(0, null);
        List<String> names = s.getFileNames();
        long[][] remaining = s.remaining2();
        assertEquals(remaining[0].length, names.size());
        assertEquals(remaining[1].length, names.size());
        assertEquals(2, names.size());
        // indexOf() is the other half of the contract: the same file, the same index
        assertEquals(0, s.indexOf(new File(_dataDir, names.get(0))));
        assertEquals(1, s.indexOf(new File(_dataDir, names.get(1))));
    }

    /**
     * <p>BEP 47: a padding file keeps its slot, so the alignment survives padding.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or verify I/O failure
     */
    @Test
    public void testFileNamesAlignedWithPadding() throws Throwable {
        int pieceLength = PIECE_LENGTH;
        List<String> names = Arrays.asList("a.dat", ".pad/16384");
        List<Long> sizes = Arrays.asList(Long.valueOf(pieceLength), Long.valueOf(pieceLength));
        List<String> attrs = Arrays.asList("", "p");
        byte[] content = new byte[2 * pieceLength];
        for (int i = 0; i < pieceLength; i++) {
            content[i] = (byte) ((i * 31 + 7) & 0xff);
        }
        writeFile(new File(_dataDir, "a.dat"), content, 0, pieceLength);
        MetaInfo mi =
                new MetaInfo(
                        new ByteArrayInputStream(
                                buildTorrentBytes(
                                        names,
                                        sizes,
                                        attrs,
                                        pieceLength,
                                        computeHashes(content, pieceLength))));
        Storage s = newStorage(mi, new RecordingListener());
        s.check(0, null);
        List<String> got = s.getFileNames();
        long[][] remaining = s.remaining2();
        assertEquals(remaining[0].length, got.size());
        assertEquals(2, got.size());
        // the pad entry keeps its slot, under the name the parsed metainfo gives it
        // (MetaInfo runs every path component through Storage.filterName on parse, which
        // rewrites the leading dot of ".pad")
        assertTrue("pad file missing from " + got, got.get(1).contains("16384"));
        assertTrue("pad file missing from " + got, got.get(1).contains("pad"));
        assertEquals(0, s.indexOf(new File(_dataDir, got.get(0))));
    }

    /**
     * <p>A partially downloaded torrent must report the missing bytes against the right file.
     *
     * @throws Throwable on temp-dir write, metainfo parse, or verify I/O failure
     */
    @Test
    public void testRemainingCountsMatchTheNameAtTheSameIndex() throws Throwable {
        MetaInfo mi = buildTwoFileTorrent(PIECE_LENGTH * 2, PIECE_LENGTH * 2);
        // resume with only piece 0 present: a.dat owes piece 1, b.dat owes pieces 2 and 3
        long savedTime = System.currentTimeMillis();
        BitField saved = new BitField(mi.getPieces());
        saved.set(0);
        Storage s = newStorage(mi, new RecordingListener());
        s.check(savedTime, saved);
        assertFalse(s.complete());
        assertEquals(3, s.needed());
        List<String> names = s.getFileNames();
        long[] remaining = s.remaining();
        assertEquals(PIECE_LENGTH, remaining[names.indexOf("a.dat")]);
        assertEquals(PIECE_LENGTH * 2, remaining[names.indexOf("b.dat")]);
    }
}
