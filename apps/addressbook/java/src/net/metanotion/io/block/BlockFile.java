package net.metanotion.io.block;
// License: BSD-3-Clause. See docs/LICENSES.md

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.NoSuchElementException;
import net.i2p.I2PAppContext;
import net.i2p.util.Log;
import net.metanotion.io.RAIFile;
import net.metanotion.io.RandomAccessInterface;
import net.metanotion.io.Serializer;
import net.metanotion.io.block.index.BSkipList;
import net.metanotion.io.block.index.BSkipSpan;
import net.metanotion.io.data.IdentityBytes;
import net.metanotion.io.data.IntBytes;
import net.metanotion.io.data.StringBytes;
import net.metanotion.io.data.UTF8StringBytes;
import net.metanotion.util.skiplist.SkipIterator;

/**
 * <p>Block-based file storage system with indexed access.
 *
 * <p>Provides paged file storage with skiplist indexes for efficient
 * key-value data retrieval. Supports multiple named indexes within a single file.</p>
 *
 * <p>On-disk format:</p>
 * <pre>
 *    Magic number (6 bytes)
 *    Version major/minor (2 bytes)
 *    file length (long)
 *    free list start (unsigned int)
 *    is mounted (unsigned short) 0 = no, 1 = yes
 *    span size (unsigned short)
 *    block size (unsigned int)
 * </pre>
 *
 * <p>Metaindex skiplist is on page 2. Pages are 1 KB and are numbered starting from 1.</p>
 */
public class BlockFile implements Closeable {
    /** <p>Page size in bytes for block file pages */
    public static final int PAGESIZE = 1024;
    /** <p>File offset where the mounted flag is stored */
    public static final long OFFSET_MOUNTED = 20;
    /** <p>Logger instance for this BlockFile */
    public final Log log = I2PAppContext.getGlobalContext().logManager().getLog(BlockFile.class);

    /** <p>The underlying file interface for this block file */
    public final RandomAccessInterface file;

    /** <p>Major version of the file format written. */
    private static final int MAJOR = 0x01;
    /** <p>Minor version of the file format written. */
    private static final int MINOR = 0x02;
    /** <p>Oldest major version that can be read. */
    private static final int MIN_MAJOR = 0x01;
    /** <p>Oldest minor version that can be read. */
    private static final int MIN_MINOR = 0x01;
    /**
     * <p>The magic number with the version bits cleared. I2P changed the
     * magic number and the format, the magic numbers are now on all pages.
     */
    private static final long MAGIC_BASE = 0x3141de4932500000L;   // 0x3141de I 2 P 00 00
    /** <p>The magic number of the current format, version included. */
    private static final long MAGIC = MAGIC_BASE | (MAJOR << 8) | MINOR;
    /** <p>The magic number read from or written to the file. */
    private long magicBytes = MAGIC;
    /** <p>Magic number for continuation pages ("CONT") */
    public static final int MAGIC_CONT = 0x434f4e54;   // "CONT"
    /** <p>Page number for the metaindex */
    public static final int METAINDEX_PAGE = 2;
    /** <p>new BlockFile length, containing a superblock page and a metaindex page. */
    private long fileLen = PAGESIZE * 2;
    /** <p>First block of the free block list. */
    private int freeListStart = 0;
    /** <p>True once the file header was read. */
    private int mounted = 0;
    /** <p>Default span size for new skiplists */
    public int spanSize = 16;

    /** <p>I2P was the file locked when we opened it? */
    private final boolean _wasMounted;

    /** <p>Index of the metadata records. */
    private final BSkipList<String, Integer> metaIndex;
    /** <p>True once the file is closed. */
    private boolean _isClosed;
    /** <p>cached list of free pages, only valid if freListStart &gt; 0 */
    private FreeListBlock flb;
    /** <p>The indices kept open, by name. */
    private final HashMap<String, BSkipList> openIndices = new HashMap<>();

    /**
     * <p>Reads the file header or writes a new one.
     *
     * @throws IOException if the header cannot be read
     */
    private void mount() throws IOException {
        file.seek(BlockFile.OFFSET_MOUNTED);
        mounted = 1;
        file.writeShort(mounted);
    }

    /**
     * <p>Writes the file header block.
     *
     * @throws IOException if the header cannot be written
     */
    private void writeSuperBlock() throws IOException {
        file.seek(0);
        file.writeLong( magicBytes);
        file.writeLong( fileLen);
        file.writeInt(  freeListStart);
        file.writeShort(mounted);
        file.writeShort(spanSize);
        // added in version 1.2
        file.writeInt(PAGESIZE);
    }

    /**
     * <p>Reads and validates the file header block.
     *
     * @throws IOException if the header is missing, short, or from a newer version
     */
    private void readSuperBlock() throws IOException {
        file.seek(0);
        magicBytes      = file.readLong();
        fileLen         = file.readLong();
        freeListStart   = file.readUnsignedInt();
        mounted         = file.readUnsignedShort();
        spanSize        = file.readUnsignedShort();
        // assume 1024 page size
    }

    /**
     * <p>Run an integrity check on the blockfile and all the skiplists in it.
     *
     * WARNING:
     * This only works on skiplists using {@link UTF8StringBytes} as a key
     * serializer, unless the exception has been coded in bfck below.
     * Will CORRUPT other skiplists.
     *
     * @param args command line arguments (file path)
     */
    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: BlockFile file");
            return;
        }
        boolean init = !(new File(args[0])).exists();
        RAIFile raif = null;
        BlockFile bf = null;
        try {
            raif = new RAIFile(new File(args[0]), true, true);
            bf = new BlockFile(raif, init);
            bf.bfck(true);
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            if (bf != null) try { bf.close(); } catch (IOException ioe) { /* ignored */ }
            if (raif != null) try { raif.close(); } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Write bytes to multiple pages.
     * This will allocate additional continuation pages as necessary.
     *
     * @param data data to write
     * @param page index of the page to start writing at
     * @param curPageOff in (current) and out (new) parameter at index 0
     * @param nextPage in (current) and out (new) parameter at index 0
     * @return index of the page the write finished on
     * @throws IOException if an I/O error occurs
     */
    public int writeMultiPageData(byte[] data, int page, int[] curPageOff, int[] nextPage) throws IOException {
        int pageCounter = curPageOff[0];
        int curNextPage = nextPage[0];
        int curPage = page;
        int dct = 0;
        while(dct < data.length) {
            int len = PAGESIZE - pageCounter;
            if(len <= 0) {
                if(curNextPage==0) {
                    curNextPage = this.allocPage();
                    BlockFile.pageSeek(this.file, curNextPage);
                    this.file.writeInt(MAGIC_CONT);
                    this.file.writeInt(0);
                    BlockFile.pageSeek(this.file, curPage);
                    this.file.skipBytes(4);   // skip magic
                    this.file.writeInt(curNextPage);
                }
                BlockFile.pageSeek(this.file, curNextPage);
                curPage = curNextPage;
                int magic = this.file.readInt();
                if (magic != MAGIC_CONT)
                    throw new IOException("Bad SkipSpan continuation magic number 0x" + Integer.toHexString(magic) + " on page " + curNextPage);
                curNextPage = this.file.readUnsignedInt();
                pageCounter = BSkipSpan.CONT_HEADER_LEN;
                len = PAGESIZE - pageCounter;
            }
            this.file.write(data, dct, Math.min(len, data.length - dct));
            pageCounter += Math.min(len, data.length - dct);
            dct += Math.min(len, data.length - dct);
        }
        nextPage[0] = curNextPage;
        curPageOff[0] = pageCounter;
        return curPage;
    }

    /**
     * <p>Read bytes from multiple pages.
     *
     * @param arr fill this array fully with data
     * @param page index of the page to start reading at
     * @param curPageOff in (current) and out (new) parameter at index 0
     * @param nextPage in (current) and out (new) parameter at index 0
     * @return index of the page the read finished on
     * @throws IOException if an I/O error occurs or not enough pages to read
     */
    public int readMultiPageData(byte[] arr, int page, int[] curPageOff, int[] nextPage) throws IOException {
        int pageCounter = curPageOff[0];
        int curNextPage = nextPage[0];
        int curPage = page;
        int dct = 0;
        while(dct < arr.length) {
            int len = PAGESIZE - pageCounter;
            if(len <= 0) {
                if (curNextPage <= 0)
                    throw new IOException("Not enough pages to read data still need " + (arr.length - dct));
                BlockFile.pageSeek(this.file, curNextPage);
                int magic = this.file.readInt();
                if (magic != MAGIC_CONT)
                    throw new IOException("Bad SkipSpan continuation magic number 0x" + Integer.toHexString(magic) + " on page " + curNextPage);
                curPage = curNextPage;
                curNextPage = this.file.readUnsignedInt();
                pageCounter = BSkipSpan.CONT_HEADER_LEN;
                len = PAGESIZE - pageCounter;
            }
            int res = this.file.read(arr, dct, Math.min(len, arr.length - dct));
            if(res == -1) { throw new IOException(); }
            pageCounter += Math.min(len, arr.length - dct);
            dct += res;
        }
        nextPage[0] = curNextPage;
        curPageOff[0] = pageCounter;
        return curPage;
    }

    /**
     * <p>Skip length bytes across multiple pages.
     * The same as {@link #readMultiPageData} without returning a result
     *
     * @param length number of bytes to skip
     * @param page index of the page the skip starts at
     * @param curPageOff in (current) and out (new) parameter at index 0
     * @param nextPage in (current) and out (new) parameter at index 0
     * @return index of the page the skip finished on
     * @throws IOException if an I/O error occurs or not enough pages to skip
     */
    public int skipMultiPageBytes(int length, int page, int[] curPageOff, int[] nextPage) throws IOException {
        int pageCounter = curPageOff[0];
        int curNextPage = nextPage[0];
        int curPage = page;
        int dct = 0;
        while(dct < length) {
            int len = PAGESIZE - pageCounter;
            if(len <= 0) {
                if (curNextPage <= 0)
                    throw new IOException("not enough pages to skip");
                BlockFile.pageSeek(this.file, curNextPage);
                int magic = this.file.readInt();
                if (magic != MAGIC_CONT)
                    throw new IOException("Bad SkipSpan continuation magic number 0x" + Integer.toHexString(magic) + " on page " + curNextPage);
                curPage = curNextPage;
                curNextPage = this.file.readUnsignedInt();
                pageCounter = BSkipSpan.CONT_HEADER_LEN;
                len = PAGESIZE - pageCounter;
            }
            int res = Math.min(len, length - dct);
            this.file.skipBytes(res);
            pageCounter += res;
            dct += res;
        }
        nextPage[0] = curNextPage;
        curPageOff[0] = pageCounter;
        return curPage;
    }

    /**
     * <p>Use this constructor with a readonly RAI for a readonly blockfile.
     * @param rai the RandomAccessInterface to use
     * @throws IOException if an I/O error occurs
     */
    public BlockFile(RandomAccessInterface rai) throws IOException { this(rai, false); }

    /**
     * <p>Create a BlockFile from a RandomAccessFile.
     * RAF must be writable.
     * @param raf the RandomAccessFile to use
     * @throws IOException if an I/O error occurs
     */
    public BlockFile(RandomAccessFile raf) throws IOException { this(new RAIFile(raf), false); }

    /**
     * <p>Create a BlockFile from a RandomAccessFile with optional initialization.
     * RAF must be writable.
     * @param raf the RandomAccessFile to use
     * @param init if true, initialize the file with a new block structure
     * @throws IOException if an I/O error occurs
     */
    public BlockFile(RandomAccessFile raf, boolean init) throws IOException { this(new RAIFile(raf), init); }

    /**
     * <p>Create a BlockFile from a File with optional initialization.
     * File must be writable.
     * @param f the File to use
     * @param init if true, initialize the file with a new block structure
     * @throws IOException if an I/O error occurs
     */
    public BlockFile(File f, boolean init) throws IOException { this(new RAIFile(f, true, true), init); }

    /**
     * <p>Create a BlockFile from a RandomAccessInterface with optional initialization.
     * Use this constructor with a readonly RAI and init = false for a readonly blockfile.
     * @param rai the RandomAccessInterface to use
     * @param init if true, initialize the file with a new block structure
     * @throws IOException if an I/O error occurs
     */
    public BlockFile(RandomAccessInterface rai, boolean init) throws IOException {
        if(rai==null) { throw new NullPointerException(); }

        file = rai;

        if(init) {
            file.setLength(fileLen);
            writeSuperBlock();
            BSkipList.init(this, METAINDEX_PAGE, spanSize);
        }

        readSuperBlock();
        if(magicBytes != MAGIC) {
            if ((magicBytes & MAGIC_BASE) == MAGIC_BASE) {
                long major = (magicBytes >> 8) & 0xff;
                long minor = magicBytes & 0xff;
                if (major < MIN_MAJOR ||
                    (major == MIN_MAJOR && minor < MIN_MINOR))
                    throw new IOException("Expected " + MAJOR + '.' + MINOR +
                                          " but got " + major + '.' + minor);
            } else {
                throw new IOException("Bad magic number");
            }
        }
        _wasMounted = mounted != 0;
        if (_wasMounted && log.shouldWarn())
            log.warn("Warning - file was not previously closed");
        if(fileLen != file.length())
            throw new IOException("Expected file length " + fileLen +
                                      " but actually " + file.length());
        if (rai.canWrite())
            mount();

        metaIndex = new BSkipList<>(spanSize, this, METAINDEX_PAGE, new StringBytes(), new IntBytes());
    }

    /**
     * <p>Check if the file was locked when opened.
     *
     * @return true if the file was mounted
     * @since 0.8.8
     */
    public boolean wasMounted() {
        return _wasMounted;
    }

    /**
     * <p>Go to any page but the superblock.
     * Page 1 is the superblock, must use file.seek(0) to get there.
     * @param file the RandomAccessInterface to seek in
     * @param page the page number (&gt;= 2)
     * @throws IOException if page is invalid
     */
    public static void pageSeek(RandomAccessInterface file, int page) throws IOException {
        if (page < METAINDEX_PAGE)
            throw new IOException("Negative page or superblock access attempt: " + page);
        file.seek((page - 1L) * PAGESIZE );
    }

    /**
     * <p>Allocate a new page from the free list or extend the file.
     * @return the page number of the newly allocated page
     * @throws IOException if an I/O error occurs
     */
    public int allocPage() throws IOException {
        if(freeListStart != 0) {
            try {
                if (flb == null)
                    flb = new FreeListBlock(file, freeListStart);
                if(!flb.isEmpty()) {
                    if (log.shouldDebug())
                        log.debug("Alloc from " + flb);
                    return flb.takePage();
                } else {
                    if (log.shouldDebug())
                        log.debug("Alloc returning empty " + flb);
                    freeListStart = flb.getNextPage();
                    writeSuperBlock();
                    int rv = flb.page;
                    flb = null;
                    return rv;
                }
            } catch (IOException ioe) {
                log.error("Discarding corrupt free list block page " + freeListStart, ioe);
                freeListStart = 0;
            }
        }
        long offset = file.length();
        fileLen = offset + PAGESIZE;
        file.setLength(fileLen);
        writeSuperBlock();
        return (int) ((offset / PAGESIZE) + 1);
    }

    /**
     * <p>Add the page to the free list. The file is never shrunk.
     * Does not throw exceptions; logs on failure.
     *
     * @param page the page number to free
     */
    public void freePage(int page) {
        // TODO: Reclaim free pages at end of file, or even do a full compaction.
        if (page <= METAINDEX_PAGE) {
            log.error("Bad page free attempt: " + page);
            return;
        }
        try {
            if(freeListStart == 0) {
                freeListStart = page;
                FreeListBlock.initPage(file, page);
                writeSuperBlock();
                if (log.shouldDebug())
                    log.debug("Freed page " + page + " as new FLB");
                return;
            }
            try {
                if (flb == null)
                    flb = new FreeListBlock(file, freeListStart);
                if(flb.isFull()) {
                    // Make the free page a new FLB
                    if (log.shouldDebug())
                        log.debug("Full: " + flb);
                    FreeListBlock.initPage(file, page);
                    if(flb.getNextPage() == 0) {
                        // Put it at the tail.
                        // Next free will make a new FLB at the head,
                        // so we have one more FLB than we need.
                        flb.setNextPage(page);
                    } else {
                        // Put it at the head
                        flb = new FreeListBlock(file, page);
                        flb.setNextPage(freeListStart);
                        freeListStart = page;
                        writeSuperBlock();
                    }
                    if (log.shouldDebug())
                        log.debug("Freed page " + page + " to full " + flb);
                    return;
                }
                flb.addPage(page);
                if (log.shouldDebug())
                    log.debug("Freed page " + page + " to " + flb);
            } catch (IOException ioe) {
                log.error("Discarding corrupt free list block page " + freeListStart, ioe);
                freeListStart = page;
                FreeListBlock.initPage(file, page);
                writeSuperBlock();
                flb = null;
            }
        } catch (IOException ioe) {
            log.error("Error freeing page: " + page, ioe);
        }
    }

    /**
     * <p>Open a skiplist if it exists.
     * Returns null if the skiplist does not exist.
     * Empty skiplists are not preserved after close.
     *
     * If the file is writable, this runs an integrity check and repair
     * on first open.
     *
     * @param <K> the type of keys in the skiplist
     * @param <V> the type of values in the skiplist
     * @param name the skiplist's name within this blockfile
     * @param key the Serializer for keys
     * @param val the Serializer for values
     * @return the BSkipList, or null if not found
     * @throws IOException if an I/O error occurs
     */
    @SuppressWarnings("unchecked")
    public <K extends Comparable<? super K>, V> BSkipList<K, V> getIndex(String name, Serializer<K> key, Serializer<V> val) throws IOException {
        // added I2P
        BSkipList<K, V> bsl = (BSkipList<K, V>) openIndices.get(name);
        if (bsl != null)
            return bsl;

        Integer page = metaIndex.get(name);
        if (page == null) { return null; }
        bsl = new BSkipList<>(spanSize, this, page.intValue(), key, val, true);
        if (file.canWrite()) {
            if (log.shouldInfo())
                log.info("Checking skiplist " + name + " in blockfile " + file);
            if (bsl.bslck(true, false))
                log.logAlways(Log.WARN, "Repaired skiplist " + name + " in blockfile " + file);
            else if (log.shouldInfo())
                log.info("No errors in skiplist " + name + " in blockfile " + file);
        }
        openIndices.put(name, bsl);
        return bsl;
    }

    /**
     * <p>Create and open a new skiplist if it does not exist.
     * Throws IOException if it already exists.
     *
     * @param <K> the type of keys in the skiplist
     * @param <V> the type of values in the skiplist
     * @param name the skiplist's name within this blockfile
     * @param key the Serializer for keys
     * @param val the Serializer for values
     * @return the newly created BSkipList
     * @throws IOException if already exists or other errors
     */
    public <K extends Comparable<? super K>, V> BSkipList<K, V> makeIndex(String name, Serializer<K> key, Serializer<V> val) throws IOException {
        if(metaIndex.get(name) != null) { throw new IOException("Index already exists"); }
        int page = allocPage();
        metaIndex.put(name, Integer.valueOf(page));
        BSkipList.init(this, page, spanSize);
        BSkipList<K, V> bsl = new BSkipList<>(spanSize, this, page, key, val, true);
        openIndices.put(name, bsl);
        return bsl;
    }

    /**
     * <p>Delete a skiplist if it exists.
     * Must be open. Throws IOException if exists but is closed.
     * Broken before 0.9.26.
     *
     * @param name the skiplist's name within this blockfile
     * @throws IOException if it is closed.
     */
    public void delIndex(String name) throws IOException {
        if (metaIndex.get(name) == null)
                    return;
        BSkipList bsl = openIndices.get(name);
        if (bsl == null)
            throw new IOException("Cannot delete closed skiplist, open it first: " + name);
        bsl.delete();
        openIndices.remove(name);
        metaIndex.remove(name);
    }

    /**
     * <p>Close a skiplist if it is open.
     *
     * @param name the skiplist's name within this blockfile
     */
    public void closeIndex(String name) {
        BSkipList bsl = openIndices.remove(name);
        if (bsl != null)
            bsl.flush();
    }

    /**
     * <p>Reformat a skiplist with new Serializers if it exists.
     * The skiplist must be closed.
     * Throws IOException if the skiplist is open.
     * The skiplist will remain closed after completion.
     *
     * @param <K> the type of keys in the skiplist
     * @param <V> the type of values in the skiplist
     * @param name the skiplist's name within this blockfile
     * @param oldKey the current Serializer for keys
     * @param oldVal the current Serializer for values
     * @param newKey the new Serializer for keys
     * @param newVal the new Serializer for values
     * @throws IOException if it is open or on errors
     * @since 0.9.26
     */
    public <K extends Comparable<? super K>, V> void reformatIndex(String name, Serializer<K> oldKey, Serializer<V> oldVal,
                              Serializer<K> newKey, Serializer<V> newVal) throws IOException {
        if (openIndices.containsKey(name))
            throw new IOException("Cannot reformat open skiplist " + name);
        BSkipList<K, V> old = getIndex(name, oldKey, oldVal);
        if (old == null)
            return;
        long start = System.currentTimeMillis();
        String tmpName = "---tmp---" + name + "---tmp---";
        BSkipList<K, V> tmp = getIndex(tmpName, newKey, newVal);
        if (tmp != null) {
            log.logAlways(Log.WARN, "Continuing on aborted reformat of list " + name);
        } else {
            tmp = makeIndex(tmpName, newKey, newVal);
        }

        // It could be much more efficient to do this at the
        // SkipSpan layer but that's way too hard.
        final int loop = 32;
        List<K> keys = new ArrayList<>(loop);
        List<V> vals = new ArrayList<>(loop);
        while (true) {
            SkipIterator<K, V> iter = old.iterator();
            for (int i = 0; iter.hasNext() && i < loop; i++) {
                try {
                    keys.add(iter.nextKey());
                    vals.add(iter.next());
                } catch (NoSuchElementException nsee) {
                    throw new IOException("Unable to reformat corrupt list " + name, nsee);
                }
            }
            // save state, as deleting corrupts the iterator
            boolean done = !iter.hasNext();
            for (int i = 0; i < keys.size(); i++) {
                tmp.put(keys.get(i), vals.get(i));
            }
            for (int i = keys.size() - 1; i >= 0; i--) {
                old.remove(keys.get(i));
            }
            if (done)
                break;
            keys.clear();
            vals.clear();
        }

        delIndex(name);
        closeIndex(name);
        closeIndex(tmpName);
        Integer page = metaIndex.get(tmpName);
        metaIndex.put(name, page);
        metaIndex.remove(tmpName);
        if (log.shouldWarn())
            log.warn("reformatted list: " + name + " in " +
                     (System.currentTimeMillis() - start) + "ms");
    }

    /**
     * <p>Closes all open skiplists and then the blockfile itself.
     *
     * Note (I2P)
     * Does NOT close the RAF / RAI.
     */
    public void close() throws IOException {
        // added I2P
        if (_isClosed)
            return;
        _isClosed = true;
        metaIndex.close();

        for (BSkipList bsl : openIndices.values()) {
            bsl.close();
        }

        // Unmount.
        if (file.canWrite()) {
            file.seek(BlockFile.OFFSET_MOUNTED);
            file.writeShort(0);
        }
    }

    /**
     * <p>Run an integrity check on the blockfile and all the skiplists in it.
     *
     * @param fix if true, attempt to fix any corruption found
     * @return true if the levels were modified.
     */
    public boolean bfck(boolean fix) {
        if (log.shouldInfo()) {
            log.info(Log.packRow("Checking the block file -> Reading the header",
                                 "File: " + file,
                                 "Magic: 0x" + Long.toHexString(magicBytes),
                                 "Length: " + fileLen + " bytes",
                                 "Free list page: " + freeListStart,
                                 "Mounted flag: " + mounted,
                                 "Span size: " + spanSize + " entries"));
            log.info("Checking the meta index in the block file");
        }
        boolean rv = metaIndex.bslck(fix, true);
        if (rv) {
            if (log.shouldWarn())
                log.warn("Repaired meta index in blockfile " + file);
        } else {
            if (log.shouldInfo())
                log.info("No errors in meta index in blockfile " + file);
        }
        int items = 0;
        for (SkipIterator iter = metaIndex.iterator(); iter.hasNext(); ) {
            String slname = (String) iter.nextKey();
            Integer page = (Integer) iter.next();
            if (log.shouldInfo())
                log.info("List " + slname + " page " + page);
            try {
                // This uses IdentityBytes, so the value class won't be right, but at least
                // it won't fail the out-of-order check
                boolean fail;
                if (slname.equals("%%__REVERSE__%%")) {
                    Serializer<Integer> keyser = new IntBytes();
                    fail = getIndex(slname, keyser, new IdentityBytes()) == null;
                } else {
                    Serializer<String> keyser = new UTF8StringBytes();
                    fail = getIndex(slname, keyser, new IdentityBytes()) == null;
                }
                if (fail) {
                    log.error(Log.packRow("Skip list named in the meta index did not open -> Skipped",
                                          "List: " + slname));
                    continue;
                }
                // The check is now done in getIndex(), no need to do here...
                // but we can't get the return value of the check here.
                items++;
            } catch (IOException ioe) {
                log.error("Error with list " + slname, ioe);
            }
        }
        if (log.shouldInfo())
            log.info("Checked meta index and " + items + " skiplists");
        if(freeListStart != 0) {
            try {
                   if (flb == null)
                    flb = new FreeListBlock(file, freeListStart);
                flb.flbck(true);
            } catch (IOException ioe) {
                log.error("Free list error", ioe);
            }
        } else {
            if (log.shouldInfo())
                log.info("No freelist");
        }
        return rv;
    }
}
