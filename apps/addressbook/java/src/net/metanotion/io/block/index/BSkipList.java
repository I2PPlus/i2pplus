package net.metanotion.io.block.index;
// License: BSD-3-Clause. See docs/LICENSES.md

import java.io.Closeable;
import java.io.IOException;
import java.util.HashMap;
import net.i2p.util.Log;
import net.metanotion.io.Serializer;
import net.metanotion.io.block.BlockFile;
import net.metanotion.util.skiplist.*;

/**
 * <p>On-disk SkipList implementation for persistent key-value storage.
 *
 * <p>Provides efficient indexed storage with logarithmic search performance.
 * Supports multiple spans and levels for scalable data organization.</p>
 *
 * <p>On-disk format:</p>
 * <pre>
 *    Magic number (long)
 *    first span page (unsigned int)
 *    first level page (unsigned int)
 *    size (unsigned int)
 *    spans (unsigned int)
 *    levels (unsigned int)
 * </pre>
 *
 * <p>Always fits on one page.</p>
 *
 * @param <K> type of keys maintained by this skip list
 * @param <V> type of mapped values
 */
public class BSkipList<K extends Comparable<? super K>, V> extends SkipList<K, V> implements Closeable {
    /**
     * <p>Written first in a persisted list, so a wrong file is
     * recognised
     */
    private static final long MAGIC = 0x536b69704c697374L;  // "SkipList"
    /** <p>Page number of the first span */
    public int firstSpanPage = 0;
    /** <p>Page number of the first level */
    public int firstLevelPage = 0;
    /** <p>Page number of this skiplist header */
    public int skipPage = 0;
    /** <p>Reference to the BlockFile */
    public final BlockFile bf;
    /** <p>Whether this skiplist is closed */
    private boolean isClosed;

    /** <p>Span cache */
    final HashMap<Integer, BSkipSpan<K, V>> spanHash = new HashMap<>();
    /** <p>Level cache */
    final HashMap<Integer, SkipLevels<K, V>> levelHash = new HashMap<>();

    /** <p>True when the list is stored entirely on disk. */
    private final boolean fileOnly;

    /**
     * <p>Create a BSkipList from a BlockFile.
     *
     * @param spanSize the size of spans
     * @param bf the backing file; the skiplist header and spans are read
     *           from and written to its pages
     * @param skipPage the page number of this skiplist
     * @param key the key serializer
     * @param val the value serializer
     * @throws IOException if an I/O error occurs
     */
    public BSkipList(int spanSize, BlockFile bf, int skipPage, Serializer<K> key, Serializer<V> val) throws IOException {
        this(spanSize, bf, skipPage, key, val, false);
    }

    /**
     * <p>Create a BSkipList from a BlockFile.
     *
     * @param spanSize the size of spans
     * @param bf the backing file; the skiplist header and spans are read
     *           from and written to its pages
     * @param skipPage the page number of this skiplist
     * @param key the key serializer
     * @param val the value serializer
     * @param fileOnly if true, only read from file (no caching)
     * @throws IOException if an I/O error occurs
     */
    public BSkipList(int spanSize, BlockFile bf, int skipPage, Serializer<K> key, Serializer<V> val, boolean fileOnly) throws IOException {
        if(spanSize < 1) { throw new RuntimeException("Span size too small"); }

        this.skipPage = skipPage;
        this.bf = bf;

        BlockFile.pageSeek(bf.file, skipPage);
        long magic = bf.file.readLong();
        if (magic != MAGIC)
            throw new IOException("Bad SkipList magic number 0x" + Long.toHexString(magic) + " on page " + skipPage);
        firstSpanPage = bf.file.readUnsignedInt();
        firstLevelPage = bf.file.readUnsignedInt();
        size = bf.file.readUnsignedInt();
        int spans = bf.file.readInt();
        int levelCount = bf.file.readInt();
                // two byte spansize as of version 1.2, ignore for now

        this.fileOnly = fileOnly;
        if (fileOnly)
            first = new IBSkipSpan<>(bf, this, firstSpanPage, key, val);
        else
            first = new BSkipSpan<>(bf, this, firstSpanPage, key, val);
        BSkipLevels<K, V> bstack = new BSkipLevels<>(bf, firstLevelPage, this);
        bstack.initializeLevels();
        stack = bstack;
        int total = 0;
        for (BSkipSpan ss : spanHash.values()) {
            total += ss.nKeys;
        }
        if (bf.log.shouldDebug())
            bf.log.debug("Loaded " + this + " cached " + levelHash.size() + " levels and " + spanHash.size() + " spans with " + total + " entries");
        if (bf.file.canWrite() &&
            (levelCount != levelHash.size() || spans != spanHash.size() || size != total)) {
            if (bf.log.shouldWarn())
                bf.log.warn("On-disk counts were " + levelCount + " levels / " + spans +
                            " spans / " +  size + " entries, correcting to " + total + " entries");
            size = total;
            flush();
        }
    }

    /**
     * <p>Close this skiplist and flush all data to disk.
     */
    public void close() {
        flush();
        spanHash.clear();
        levelHash.clear();
        isClosed = true;
    }

    /**
     * <p>Flush all data to disk.
     */
    @Override
    public void flush() {
                if (!bf.file.canWrite())
                    return;
        if (isClosed) {
            bf.log.error(Log.packRow("Flush of a closed skip list -> Skipped",
                                     "List page: " + skipPage));
            return;
        }
        try {
            BlockFile.pageSeek(bf.file, skipPage);
            bf.file.writeLong(MAGIC);
            bf.file.writeInt(firstSpanPage);
            bf.file.writeInt(firstLevelPage);
            bf.file.writeInt(Math.max(0, size));
            bf.file.writeInt(spanHash.size());
            bf.file.writeInt(levelHash.size());

        } catch (IOException ioe) { throw new RuntimeException("Error writing to database", ioe); }
    }

    /**
     * <p>Delete this skiplist and free all its pages.
     * Must be open (do not call {@link #close()} first).
     *
     * @throws IOException if an I/O error occurs
     */
    public void delete() throws IOException {
        if (isClosed) {
            bf.log.error(Log.packRow("Delete of a closed skip list -> Skipped",
                                     "List page: " + skipPage));
            return;
        }
        SkipLevels curLevel = stack;
        while(curLevel != null) {
            SkipLevels nextLevel = curLevel.levels[0];
            curLevel.killInstance();
            curLevel = nextLevel;
        }

        SkipSpan curSpan = first;
        while(curSpan != null) {
            SkipSpan nextSpan = curSpan.next;
            curSpan.killInstance();
            curSpan = nextSpan;
        }

        bf.freePage(skipPage);
        spanHash.clear();
        levelHash.clear();
        isClosed = true;
    }

    /**
     * <p>Initialize a new skiplist on disk.
     *
     * @param bf the backing file; the skiplist header and spans are read
     *           from and written to its pages
     * @param page the page number for the skiplist header
     * @param spanSize the span size to use
     * @throws IOException if an I/O error occurs
     */
    public static void init(BlockFile bf, int page, int spanSize) throws IOException {
        int firstSpan = bf.allocPage();
        int firstLevel = bf.allocPage();
        BlockFile.pageSeek(bf.file, page);
        bf.file.writeLong(MAGIC);
        bf.file.writeInt(firstSpan);
        bf.file.writeInt(firstLevel);
        bf.file.writeInt(0);
        bf.file.writeInt(1);
        bf.file.writeInt(1);
                // added in version 1.2
        bf.file.writeShort(spanSize);
        BSkipSpan.init(bf, firstSpan, spanSize);
        BSkipLevels.init(bf, firstLevel, firstSpan, 4);
    }

    /**
     * <p>Calculate the maximum number of levels for this skiplist.
     *
     * @return log2(span count), minimum 4
     */
    @Override
    public int maxLevels() {
        int hob = 0;
        int s = spanHash.size();
        while(s > 0) {
            hob++;
            s /= P;
        }
        int max = Math.max(hob, super.maxLevels());
        // 252
        return Math.min(BSkipLevels.MAX_SIZE, max);
    }

    /**
     * <p>Get an iterator over all entries in this skiplist.
     *
     * @return a cached iterator when {@code fileOnly} is false, otherwise an
     *         {@link IBSkipIterator} that reads spans from disk
     */
    @Override
    public SkipIterator<K, V> iterator() {
        if (!this.fileOnly)
            return super.iterator();
        return new IBSkipIterator<>(first, 0);
    }

    /**
     * <p>Find the entry with the given key.
     *
     * @param key the key to look up
     * @return a SkipIterator pointing to the entry, or end if not found
     */
    @Override
    public SkipIterator<K, V> find(K key) {
        if (!this.fileOnly)
            return super.find(key);
        int[] search = new int[1];
        SkipSpan<K, V> ss = stack.getSpan(stack.levels.length - 1, key, search);
        if(search[0] < 0) { search[0] = -1 * (search[0] + 1); }
        return new IBSkipIterator<>(ss, search[0]);
    }

    /**
     * <p>Run an integrity check on the skiplist and all the levels in it.
     *
     * @param fix if true, attempt to fix any corruption found
     * @param isMeta if true, this is a metaindex skiplist
     * @return true if the levels were modified.
     */
    public boolean bslck(boolean fix, boolean isMeta) {
        bf.log.info(Log.packRow("Checking a skip list -> Reading its header",
                                "Size: " + this.size + " entries",
                                "Spans: " + this.spanHash.size(),
                                "Levels: " + this.levelHash.size(),
                                "List page: " + this.skipPage,
                                "First span page: " + this.firstSpanPage,
                                "First level page: " + this.firstLevelPage,
                                "Max levels: " + this.maxLevels()));

        boolean rv = stack.blvlck(fix);
        return rv;
    }

    /**
     * <p>Get a string representation of this skiplist.
     *
     * @return a string representation
     */
    @Override
    public String toString() {
        String rv = getClass().getSimpleName() + " page " + skipPage;
        if (isClosed)
            rv += " CLOSED";
        return rv;
    }
}
