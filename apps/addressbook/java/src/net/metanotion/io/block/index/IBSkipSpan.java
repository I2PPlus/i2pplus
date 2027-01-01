package net.metanotion.io.block.index;
// License: BSD-3-Clause. See docs/LICENSES.md

import java.io.IOException;
import net.i2p.util.Log;
import net.metanotion.io.Serializer;
import net.metanotion.io.block.BlockFile;
import net.metanotion.util.skiplist.SkipList;
import net.metanotion.util.skiplist.SkipSpan;

/**
 * <p>Memory-efficient SkipList span implementation (I2P version).
 *
 * <p>Stores only first key in memory to reduce memory usage.
 * Loads keys and values from disk on-demand during operations.</p>
 *
 * <p>Comparison with {@link BSkipSpan}:</p>
 * <ul>
 * <li>BSkipSpan stores all keys and values in-memory, backed by file</li>
 * <li>IBSkipSpan stores only first key, and no values, in-memory</li>
 * </ul>
 *
 * <p>For get(): performs linear search through span in file and loads only found value
 * (super() does binary search in-memory).</p>
 *
 * <p>For put() or {@link #remove}: loads all keys and values for span from file,
 * makes modification, flushes out keys and values, and nulls out keys and values in-memory.</p>
 *
 * <p>Recommended span size is 16.</p>
 *
 * @param <K> type of keys maintained by this skip span
 * @param <V> type of values stored in this skip span
 */
public class IBSkipSpan<K extends Comparable<? super K>, V> extends BSkipSpan<K, V> {

    /** <p>Smallest key held in this span. */
    private K firstKey;

    /**
     * <p>Create a new span instance for a page split.
     *
     * @param sl the parent skip list
     * @return the new span
     */
    @Override
    @SuppressWarnings("unchecked")
    public SkipSpan<K, V> newInstance(SkipList<K, V> sl) {
        if (bf.log.shouldDebug())
            bf.log.debug("Splitting page " + this.page + " containing " + this.nKeys + '/' + this.spanSize);
        try {
            int newPage = bf.allocPage();
            init(bf, newPage, bf.spanSize);
            SkipSpan<K, V> rv = new IBSkipSpan<>(bf, (BSkipList<K, V>) sl, newPage, keySer, valSer);
            // this is called after a split, so we need the data arrays initialized
            rv.keys = (K[]) new Comparable[bf.spanSize];
            rv.vals = (V[]) new Object[bf.spanSize];
            return rv;
        } catch (IOException ioe) { throw new RuntimeException("Error creating database page", ioe); }
    }

    /**
     * <p>Flush to disk and null out in-memory keys and values, saving only the first key
     */
    @Override
    public void flush() {
        super.flush();
        if (nKeys <= 0)
            this.firstKey = null;
        if (keys != null) {
            if (nKeys > 0)
                this.firstKey = keys[0];
            this.keys = null;
            this.vals = null;
            if (bf.log.shouldDebug())
                bf.log.debug("Flushed data for page " + this.page + " containing " + this.nKeys + '/' + this.spanSize);
        } else if (bf.log.shouldDebug()) {
            // if keys is null, we are (hopefully) just updating the prev/next pages on an unloaded span
            bf.log.debug("Flushed pointers for for unloaded page " + this.page + " containing " + this.nKeys + '/' + this.spanSize);
        }
    }

    /**
     * <p>I2P - second half of load()
     * Load the whole span's keys and values into memory
     */
    @Override
    protected void loadData() throws IOException {
        super.loadData();
        if (this.nKeys > 0)
            this.firstKey = this.keys[0];
        if (bf.log.shouldDebug())
            bf.log.debug("Loaded data for page " + this.page + " containing " + this.nKeys + '/' + this.spanSize + " first key: " + this.firstKey);
    }

    /**
     * <p>Must already be seeked to the end of the span header
     * via loadInit() or {@link #seekData()}
     *
     * @throws IOException if the span's data pages cannot be read
     */
    private void loadFirstKey() throws IOException {
        if (this.nKeys <= 0)
            return;
        int ksz;
        int curPage = this.page;
        int[] curNextPage = new int[1];
        curNextPage[0] = this.overflowPage;
        int[] pageCounter = new int[1];
        pageCounter[0] = HEADER_LEN;
        ksz = this.bf.file.readUnsignedShort();
        this.bf.file.skipBytes(2);  //vsz
        pageCounter[0] +=4;
        byte[] k = new byte[ksz];
        curPage = this.bf.readMultiPageData(k, curPage, pageCounter, curNextPage);
        this.firstKey = this.keySer.construct(k);
        if (this.firstKey == null) {
            bf.log.error("Null deserialized first key in page " + curPage);
            repair();
        }
        if (bf.log.shouldDebug())
            bf.log.debug("Loaded header for page " + this.page + " containing " + this.nKeys + '/' + this.spanSize + " first key: " + this.firstKey);
    }

    /**
     * <p>Seek past the span header
     *
     * @throws IOException if the span was killed or its magic number is wrong
     */
    private void seekData() throws IOException {
        if (isKilled)
            throw new IOException("Already killed! " + this);
        BlockFile.pageSeek(this.bf.file, this.page);
        int magic = bf.file.readInt();
        if (magic != MAGIC)
            throw new IOException("Bad SkipSpan magic number 0x" + Integer.toHexString(magic) + " on page " + this.page);
        // 3 ints and 2 shorts
        this.bf.file.skipBytes(HEADER_LEN - 4);
    }

    /**
     * <p>Seek to the start of the span and load the data
     * Package private so BSkipIterator can call it
     * @throws IOException if the span was killed, its magic is wrong, or a record page cannot be read
     */
    void seekAndLoadData() throws IOException {
        seekData();
        loadData();
    }

    /**
     * <p>Linear search through the span in the file for the value.
     *
     * @param key the key to search for
     * @return the value stored under {@code key}, or null if not found
     * @throws IOException if the span was killed, its magic is wrong, or a record page cannot be read
     */
    private V getData(K key) throws IOException {
        seekData();
        int curPage = this.page;
        int[] curNextPage = new int[1];
        curNextPage[0] = this.overflowPage;
        int[] pageCounter = new int[1];
        pageCounter[0] = HEADER_LEN;
        int fail = 0;
        for(int i=0;i<this.nKeys;i++) {
            if((pageCounter[0] + 4) > BlockFile.PAGESIZE) {
                BlockFile.pageSeek(this.bf.file, curNextPage[0]);
                int magic = bf.file.readInt();
                if (magic != BlockFile.MAGIC_CONT) {
                    bf.log.error("Lost " + (this.nKeys - i) + " entries - Bad SkipSpan magic number 0x" + Integer.toHexString(magic) + " on page " + curNextPage[0]);
                    lostEntries(i, curPage);
                    break;
                }
                curPage = curNextPage[0];
                curNextPage[0] = this.bf.file.readUnsignedInt();
                pageCounter[0] = CONT_HEADER_LEN;
            }
            int ksz = this.bf.file.readUnsignedShort();
            int vsz = this.bf.file.readUnsignedShort();
            pageCounter[0] +=4;
            byte[] k = new byte[ksz];
            try {
                curPage = this.bf.readMultiPageData(k, curPage, pageCounter, curNextPage);
            } catch (IOException ioe) {
                bf.log.error("Lost " + (this.nKeys - i) + " entries - Error loading [" + this + "] on page " + curPage, ioe);
                lostEntries(i, curPage);
                break;
            }
            K ckey = this.keySer.construct(k);
            if (ckey == null) {
                // skip the value and keep going
                curPage = this.bf.skipMultiPageBytes(vsz, curPage, pageCounter, curNextPage);
                bf.log.error("Null deserialized key in entry " + i + " page " + curPage);
                fail++;
                continue;
            }
            int diff = ckey.compareTo(key);
            if (diff == 0) {
                byte[] v = new byte[vsz];
                try {
                    curPage = this.bf.readMultiPageData(v, curPage, pageCounter, curNextPage);
                } catch (IOException ioe) {
                    bf.log.error("Lost " + (this.nKeys - i) + " entries - Error loading [" + this + "] on page " + curPage, ioe);
                    lostEntries(i, curPage);
                    break;
                }
                V rv = this.valSer.construct(v);
                if (rv == null) {
                    bf.log.error(Log.packRow("Deserialized entry with no value -> Dropped from the span",
                                             "Entry: " + i,
                                             "Page: " + curPage,
                                             "Key: " + ckey));
                    fail++;
                }
                if (fail > 0)
                    repair();
                return rv;
            }
            if (diff > 0) {
                if (fail > 0)
                    repair();
                return null;
            }
            // skip the value and keep going
            curPage = this.bf.skipMultiPageBytes(vsz, curPage, pageCounter, curNextPage);
        }
        if (fail > 0)
            repair();
        return null;
    }

        /** <p>Nothing to repair in a B-skip span. */
        private void repair() {
    /* no-op */
    }

    /**
     * <p>Recreates a span from the file.
     *
     * @param bf the block file
     * @param bsl the B-skip list
     */
    private IBSkipSpan(BlockFile bf, BSkipList<K, V> bsl) {
        super(bf, bsl);
    }

    /**
     * <p>Opens the span on the given page and chains the remaining span pages of the list.
     *
     * @param bf the block file
     * @param bsl the B-skip list
     * @param spanPage page number of the span
     * @param key key serializer
     * @param val value serializer
     * @throws IOException on I/O error
     */
    public IBSkipSpan(BlockFile bf, BSkipList<K, V> bsl, int spanPage, Serializer<K> key, Serializer<V> val) throws IOException {
        super(bf, bsl);
        if (bf.log.shouldDebug())
            bf.log.debug("New ibss page " + spanPage);
        BSkipSpan.loadInit(this, bf, bsl, spanPage, key, val);
        loadFirstKey();
        this.next = null;
        this.prev = null;

        IBSkipSpan<K, V> bss = this;
        IBSkipSpan<K, V> temp;
        int np = nextPage;
        while(np != 0) {
            temp = (IBSkipSpan<K, V>) bsl.spanHash.get(Integer.valueOf(np));
            if(temp != null) {
                bss.next = temp;
                break;
            }
            bss.next = new IBSkipSpan<>(bf, bsl);
            bss.next.next = null;
            bss.next.prev = bss;
            K previousFirstKey = bss.firstKey;
            bss = (IBSkipSpan<K, V>) bss.next;

            BSkipSpan.loadInit(bss, bf, bsl, np, key, val);
            bss.loadFirstKey();
            K nextFirstKey = bss.firstKey;
            if (previousFirstKey == null || nextFirstKey == null ||
                previousFirstKey.compareTo(nextFirstKey) >= 0) {
                // TODO remove, but if we are at the bottom of a level
                // we have to remove the level too, which is a mess
                bf.log.errorThrottled("ibss-span-out-of-order",
                                      Log.packRow("Span pages out of order walking forward "
                                                  + "through the chain -> Left as read",
                                                  "Page: " + ((BSkipSpan) bss.prev).page,
                                                  "First key: " + previousFirstKey,
                                                  "Next page: " + bss.page,
                                                  "Next first key: " + nextFirstKey));
            }
            np = bss.nextPage;
        }

        // Go backwards to fill in the rest. This never happens.
        bss = this;
        np = prevPage;
        while(np != 0) {
            temp = (IBSkipSpan<K, V>) bsl.spanHash.get(Integer.valueOf(np));
            if(temp != null) {
                bss.prev = temp;
                break;
            }
            bss.prev = new IBSkipSpan<>(bf, bsl);
            bss.prev.next = bss;
            bss.prev.prev = null;
            K nextFirstKey = bss.firstKey;
            bss = (IBSkipSpan<K, V>) bss.prev;

            BSkipSpan.loadInit(bss, bf, bsl, np, key, val);
            bss.loadFirstKey();
            K previousFirstKey = bss.firstKey;
            if (previousFirstKey == null || nextFirstKey == null ||
                previousFirstKey.compareTo(nextFirstKey) >= 0) {
                // TODO remove, but if we are at the bottom of a level
                // we have to remove the level too, which is a mess
                bf.log.errorThrottled("ibss-span-out-of-order",
                                      Log.packRow("Span pages out of order walking back "
                                                  + "through the chain -> Left as read",
                                                  "Page: " + bss.page,
                                                  "First key: " + previousFirstKey,
                                                  "Next page: " + ((BSkipSpan) bss.next).page,
                                                  "Next first key: " + nextFirstKey));
            }
            np = bss.prevPage;
        }
    }

    /**
     * <p>Does not call super, we always store first key here
     */
    @Override
    public K firstKey() {
        return this.firstKey;
    }

    /**
     * <p>
     * Load whole span from file, do the operation, flush out, then null out in-memory data again.
     * This is called only via {@link SkipList}.find()
     * @return the span carrying the matching key, with search[0] set to its
     *         index, or the empty span if the key is absent
     */
    @Override
    public SkipSpan<K, V> getSpan(K key, int[] search) {
        try {
            seekAndLoadData();
        } catch (IOException ioe) {
            throw new RuntimeException("Error reading database", ioe);
        }
        SkipSpan<K, V> rv = super.getSpan(key, search);
        this.keys = null;
        this.vals = null;
        return rv;
    }

    /**
     * <p>Linear search if in file, Binary search if in memory
     */
    @Override
    public V get(K key) {
        try {
            if (nKeys == 0) { return null; }
            if (this.next != null && this.next.firstKey().compareTo(key) <= 0)
                return next.get(key);
            return getData(key);
        } catch (IOException ioe) {
            throw new RuntimeException("Error reading database", ioe);
        }
    }

    /**
     * <p>
     * Load whole span from file, do the operation, flush out, then null out in-memory data again.
     */
    @Override
    public SkipSpan<K, V> put(K key, V val, SkipList<K, V> sl)  {
        try {
            seekAndLoadData();
        } catch (IOException ioe) {
            throw new RuntimeException("Error reading database", ioe);
        }
        SkipSpan<K, V> rv = super.put(key, val, sl);
        // flush() nulls out the data
        return rv;
    }

    /**
     * <p>
     * Load whole span from file, do the operation, flush out, then null out in-memory data again.
     */
    @Override
    public Object[] remove(K key, SkipList<K, V> sl) {
        if (bf.log.shouldDebug())
            bf.log.debug("Remove " + key + " in " + this);
        if (nKeys <= 0)
            return null;
        try {
            seekAndLoadData();
            if (this.nKeys == 1 && this.prev == null && this.next != null && this.next.keys == null) {
                // fix for NPE in SkipSpan if next is not loaded
                if (bf.log.shouldInfo())
                    bf.log.info("Loading next data for remove");
                ((IBSkipSpan)this.next).seekAndLoadData();
            }
        } catch (IOException ioe) {
            throw new RuntimeException("Error reading database attempting to remove " + key, ioe);
        }
        Object[] rv = super.remove(key, sl);
        // flush() nulls out the data
        return rv;
    }
}
