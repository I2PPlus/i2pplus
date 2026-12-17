package net.i2p.addressbook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.client.naming.HostTxtEntry;

/**
 * <p>What {@link HostTxtIterator#close()} leaves the iterator able to do. A caller
 * that stops part-way through a subscription file closes it, and the iterator used
 * to keep the stream it had just closed: the next {@code hasNext()} read from that
 * closed stream, the read failed, the failure was logged as an error reading the
 * host file, and the entry already read ahead of the current position was still
 * handed back as if the file were open. Closing now ends the iteration - no read,
 * no error, no further entries - and it is idempotent.
 *
 * <p>All fixtures are built under the JVM's scratch directory, never the source
 * tree.
 *
 * @since 0.9.72+
 */
public class HostTxtIteratorCloseTest {

    /** <p>Scratch directory the subscription fixtures are written into. */
    @Rule
    public TemporaryFolder _folder = new TemporaryFolder();

    /**
     * <p>Runs the close cases; it holds no state.
     */
    public HostTxtIteratorCloseTest() {
        // Default constructor
    }

    /**
     * <p>Writes a subscription file of three entries, one per line.
     *
     * @param name the file name to create under the scratch directory, unique per
     *             caller so two files in one test do not collide
     * @return the file that was written
     * @throws IOException if the file cannot be created or written
     */
    private File writeHosts(String name) throws IOException {
        File file = _folder.newFile(name);
        Files.write(file.toPath(),
                    ("alpha.i2p=" + dest('A') + "\n"
                     + "beta.i2p=" + dest('B') + "\n"
                     + "gamma.i2p=" + dest('C') + "\n").getBytes(StandardCharsets.UTF_8));
        return file;
    }

    /**
     * <p>A destination-shaped value the parser accepts - a run of one letter, which
     * is all an entry needs to be returned, since the parser only checks that the
     * destination is not empty.
     *
     * @param c the letter to repeat
     * @return 55 characters of that letter
     */
    private static String dest(char c) {
        StringBuilder buf = new StringBuilder(55);
        for (int i = 0; i < 55; i++) {
            buf.append(c);
        }
        return buf.toString();
    }

    /**
     * <p>An iterator over a file it never opens reads nothing at all, so the dummy
     * constructor's contract holds: no next entry, before or after a close.
     */
    @Test
    public void testDummyIteratorHasNothing() {
        HostTxtIterator iter = new HostTxtIterator();
        assertFalse(iter.hasNext());
        iter.close();
        assertFalse(iter.hasNext());
    }

    /**
     * <p>Iterating to the end returns every entry, in file order, and the end of the
     * file is a stable answer rather than a re-read.
     *
     * @throws IOException if the fixture cannot be written
     */
    @Test
    public void testFullIterationReturnsEveryEntry() throws IOException {
        HostTxtIterator iter = new HostTxtIterator(writeHosts("all.txt"));
        StringBuilder names = new StringBuilder();
        while (iter.hasNext()) {
            Map.Entry<String, HostTxtEntry> e = iter.next();
            names.append(e.getKey()).append(' ');
        }
        assertEquals("alpha.i2p beta.i2p gamma.i2p ", names.toString());
        assertFalse(iter.hasNext());
        iter.close();
        assertFalse(iter.hasNext());
    }

    /**
     * <p>The defect: an iterator closed part-way through the file reports no further
     * entries. Before the fix it returned true here, because the entry it had read
     * ahead was still held and the stream it had just closed was still non-null, so
     * the caller that closed early went on being handed entries from a closed file.
     *
     * @throws IOException if the fixture cannot be written
     */
    @Test
    public void testCloseEndsTheIteration() throws IOException {
        HostTxtIterator iter = new HostTxtIterator(writeHosts("early.txt"));
        assertTrue(iter.hasNext());
        assertEquals("alpha.i2p", iter.next().getKey());
        iter.close();
        assertFalse(iter.hasNext());
    }

    /**
     * <p>Closing before the read-ahead entry is taken drops that entry too - the
     * iteration is over, and nothing is read from the closed stream to find out
     * whether another entry follows it.
     *
     * @throws IOException if the fixture cannot be written
     */
    @Test
    public void testCloseDiscardsTheReadAheadEntry() throws IOException {
        HostTxtIterator iter = new HostTxtIterator(writeHosts("ahead.txt"));
        assertTrue(iter.hasNext());
        iter.close();
        assertFalse(iter.hasNext());
    }

    /**
     * <p>Closing twice is safe, and closing after the file has already been read to
     * the end - which closes the stream itself - is safe too.
     *
     * @throws IOException if a fixture cannot be written
     */
    @Test
    public void testCloseIsIdempotent() throws IOException {
        HostTxtIterator iter = new HostTxtIterator(writeHosts("twice.txt"));
        iter.close();
        iter.close();
        assertFalse(iter.hasNext());
        HostTxtIterator eof = new HostTxtIterator(writeHosts("eof.txt"));
        while (eof.hasNext()) {
            eof.next();
        }
        eof.close();
        eof.close();
        assertFalse(eof.hasNext());
    }
}
