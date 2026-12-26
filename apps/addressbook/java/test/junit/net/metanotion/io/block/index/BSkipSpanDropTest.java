package net.metanotion.io.block.index;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

import net.metanotion.io.RAIFile;
import net.metanotion.io.block.BlockFile;
import net.metanotion.io.data.StringBytes;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>An entry the blockfile cannot serialize takes only itself down with it.
 *
 * <p>A span writes its entry count into the header before it writes the entries,
 * and an entry whose key or value cannot be serialized is dropped rather than
 * failing the flush. Dropping one used to decrement the count and step the loop
 * back, which left the count already on disk claiming an entry that was never
 * written and ended the loop before the entries that followed - so a reader ran
 * past the last record into whatever bytes followed it. The remaining entries
 * are written now and the header count is corrected to what the span actually
 * wrote. From internal report J-016.
 *
 * @since 0.9.72+
 */
public class BSkipSpanDropTest {

    /** <p>Index name used by every case. */
    private static final String INDEX = "test";

    /**
     * <p>Bytes between a span's magic and its entry count: the overflow,
     * previous and next page pointers, then the span size.
     */
    private static final int HEADER_SKIP = 12;

    /** <p>Database file, created fresh for each test. */
    private File _file;

    /**
     * <p>Runs the span-drop cases; JUnit instantiates one of these per test.
     */
    public BSkipSpanDropTest() {}

    /**
     * <p>An empty database file under the system temp directory.
     *
     * @throws Exception if the temp file cannot be created
     */
    @Before
    public void setUp() throws Exception {
        _file = File.createTempFile("bskipspan-", ".blockfile",
                                    new File(System.getProperty("java.io.tmpdir")));
    }

    /**
     * <p>Removes the database the test wrote.
     */
    @After
    public void tearDown() {
        if (_file != null)
            _file.delete();
    }

    /**
     * <p>A value too long for the 16-bit length the span writes is dropped, and
     * the entries stored beside it are still there when the database is opened
     * again.
     *
     * @throws Exception if the database cannot be written or reopened
     */
    @Test
    public void testEntriesBesideAnOversizedValueSurvive() throws Exception {
        write("alpha", "one", "bravo", huge('x'), "charlie", "two");

        BlockFile bf = open();
        try {
            BSkipList<String, String> idx = openIndex(bf);
            assertNotNull("the index did not reopen", idx);
            assertEquals("an entry before the dropped one was lost", "one", idx.get("alpha"));
            assertEquals("an entry after the dropped one was lost", "two", idx.get("charlie"));
            assertNull("the oversized value came back", idx.get("bravo"));
        } finally {
            bf.close();
        }
    }

    /**
     * <p>An oversized value is the first entry of the span: the entries written
     * after it are still there when the database is opened again.
     *
     * @throws Exception if the database cannot be written or reopened
     */
    @Test
    public void testEntriesAfterAnOversizedValueSurvive() throws Exception {
        write("alpha", huge('x'), "bravo", "one", "charlie", "two");

        BlockFile bf = open();
        try {
            BSkipList<String, String> idx = openIndex(bf);
            assertNotNull("the index did not reopen", idx);
            assertEquals("an entry after the dropped one was lost", "one", idx.get("bravo"));
            assertEquals("an entry after the dropped one was lost", "two", idx.get("charlie"));
        } finally {
            bf.close();
        }
    }

    /**
     * <p>A span whose every entry is oversized keeps a count of zero rather than
     * claiming entries it never wrote.
     *
     * @throws Exception if the database cannot be written or reopened
     */
    @Test
    public void testASpanOfOnlyOversizedValuesReadsEmpty() throws Exception {
        write("alpha", huge('y'), "bravo", huge('y'));

        BlockFile bf = open();
        try {
            BSkipList<String, String> idx = openIndex(bf);
            assertNotNull("the index did not reopen", idx);
            assertNull("a dropped entry read back", idx.get("alpha"));
            assertNull("a dropped entry read back", idx.get("bravo"));
        } finally {
            bf.close();
        }
    }

    /**
     * <p>The count in a span's header is corrected to the entries that flush
     * actually wrote, so a reader stopping at that count never reaches the bytes
     * after the last record.
     *
     * @throws Exception if the database cannot be written or read
     */
    @Test
    public void testTheHeaderCountsOnlyTheEntriesWritten() throws Exception {
        // Read the header while the writer is still open. A second flush would
        // rewrite the span from the compacted in-memory array and hide the count
        // the dropping flush left behind.
        BlockFile bf = new BlockFile(new RAIFile(_file, true, true), true);
        int counted;
        try {
            BSkipList<String, String> idx =
                    bf.makeIndex(INDEX, new StringBytes(), new StringBytes());
            idx.put("alpha", "one");
            idx.put("bravo", "two");
            idx.put("charlie", huge('x'));
            counted = headerEntryCount("alpha");
        } finally {
            bf.close();
        }
        assertEquals("the span header counted an entry it never wrote", 2, counted);
    }

    /**
     * <p>Reads the entry count out of the header of every span page whose first
     * record carries the given key, straight from the file.
     *
     * @param firstKey key of the first record of the span or spans to find
     * @return the largest count found, or -1 if no span starts with that key
     * @throws IOException if the file cannot be read
     */
    private int headerEntryCount(String firstKey) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(_file, "r");
        try {
            long pages = raf.length() / BlockFile.PAGESIZE;
            int found = -1;
            for (int page = BlockFile.METAINDEX_PAGE; page <= pages; page++) {
                raf.seek((page - 1L) * BlockFile.PAGESIZE);
                if (raf.readInt() != BSkipSpan.MAGIC)
                    continue;
                raf.skipBytes(HEADER_SKIP);
                raf.readUnsignedShort();               // span size
                int counted = raf.readUnsignedShort(); // entries the header claims
                // First record of the span: key length, value length, then the key.
                int keyLen = raf.readUnsignedShort();
                raf.readUnsignedShort();
                if (keyLen > BlockFile.PAGESIZE)
                    continue;
                byte[] key = new byte[keyLen];
                raf.readFully(key);
                String foundKey = new String(key, StandardCharsets.UTF_8);
                if (firstKey.equals(foundKey) && counted > found)
                    found = counted;
            }
            return found;
        } finally {
            raf.close();
        }
    }

    /**
     * <p>A string of one character, long enough that its serialized form passes
     * the 16-bit length a span writes.
     *
     * @param c the character to repeat
     * @return a 70,000 character string, never null
     */
    private static String huge(char c) {
        StringBuilder sb = new StringBuilder(70000);
        for (int i = 0; i < 70000; i++)
            sb.append(c);
        return sb.toString();
    }

    /**
     * <p>Writes key-value pairs into a fresh database and closes it.
     *
     * @param kv the keys and values to write, alternating, an even count
     * @throws Exception if the database cannot be created or written
     */
    private void write(String... kv) throws Exception {
        BlockFile bf = new BlockFile(new RAIFile(_file, true, true), true);
        try {
            BSkipList<String, String> idx =
                    bf.makeIndex(INDEX, new StringBytes(), new StringBytes());
            for (int i = 0; i + 1 < kv.length; i += 2)
                idx.put(kv[i], kv[i + 1]);
        } finally {
            bf.close();
        }
    }

    /**
     * <p>Reopens the database the previous call wrote.
     *
     * @return the open database, never null
     * @throws Exception if the database cannot be reopened
     */
    private BlockFile open() throws Exception {
        return new BlockFile(new RAIFile(_file, true, true), false);
    }

    /**
     * <p>The test index out of a reopened database.
     *
     * @param bf the open database
     * @return the index, null if the file has no such index
     * @throws Exception if the index cannot be read
     */
    private static BSkipList<String, String> openIndex(BlockFile bf) throws Exception {
        return bf.getIndex(INDEX, new StringBytes(), new StringBytes());
    }
}
