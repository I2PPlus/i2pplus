package net.metanotion.io.block.index;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.io.File;

import net.metanotion.io.RAIFile;
import net.metanotion.io.block.BlockFile;
import net.metanotion.io.data.StringBytes;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * An entry the blockfile cannot serialize takes only itself down with it.
 *
 * <p>A span writes its entry count into the header before it writes the entries,
 * and an entry whose key or value cannot be serialized is dropped rather than
 * failing the flush. The drop then decremented the count and stepped the loop
 * back, which did nothing to the count already on disk and re-ran the same bad
 * entry until the shrunken loop bound was reached - so every entry after the
 * first dropped one was never written at all, and a host's remaining
 * destinations disappeared from the naming database.
 *
 * @since 0.9.72+
 */
public class BSkipSpanDropTest {

    /** <p>Index name used by every case. */
    private static final String INDEX = "test";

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
