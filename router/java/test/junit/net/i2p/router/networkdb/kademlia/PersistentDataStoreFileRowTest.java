package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;

import org.junit.Test;

import net.i2p.data.DataFormatException;

/**
 * <p>The rows a netdb read job writes when a RouterInfo file on disk is unusable.
 * <p>Three catch arms wrote one of these rows and two of them wrote the same words, so a file
 * that could not be opened read exactly like a file whose contents made no sense. The rows also
 * printed the file itself - an absolute path, and with it the account that owns the install -
 * into a log the operator pastes into a help ticket.
 *
 * @since 0.9.72+
 */
public class PersistentDataStoreFileRowTest {

    /**
     * <p>A fixture group for the netdb file rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public PersistentDataStoreFileRowTest() {}

    /**
     * <p>An oversized file is named by the hash it is stored under, and the limit sits beside the
     * size so the row says how far over it is. The size carries its unit, which the old row
     * glued to the number.
     */
    @Test
    public void theOversizedRowPrintsTheSizeAndTheLimit() {
        String row = PersistentDataStore.tooLargeRouterInfoRow("wMroU3", 4097);
        assertEquals("RouterInfo file for [wMroU3] is too large -> Deleting it" +
                     " * Size: 4097 bytes * Limit: 4096 bytes", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>The reason a RouterInfo was refused is the finding, not a continuation line under a bare
     * bullet.
     */
    @Test
    public void theRejectedRowPointsAtTheReason() {
        String row = PersistentDataStore.rejectedRouterInfoRow("wMroU3",
                                                               new DataFormatException("Bad signature"));
        assertEquals("Rejected a RouterInfo read from disk [wMroU3] -> Bad signature", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>The three catch arms say three different things. Two of them used to write the same
     * sentence, which is the defect this pins: a reader cannot tell an unreadable file from a
     * file full of nonsense.
     */
    @Test
    public void eachCatchArmSaysSomethingDifferent() {
        String corrupt = PersistentDataStore.discardedFileRow("wMroU3", "The file is corrupt",
                                                              new DataFormatException("Truncated"));
        String unreadable = PersistentDataStore.discardedFileRow("wMroU3", "The file could not be read",
                                                                 new IOException("No such file"));
        String malformed = PersistentDataStore.discardedFileRow("wMroU3",
                                                                "A field in the file was unreadable",
                                                                new IllegalArgumentException("Bad key"));
        assertTrue(corrupt, corrupt.contains("-> The file is corrupt"));
        assertTrue(unreadable, unreadable.contains("-> The file could not be read"));
        assertTrue(malformed, malformed.contains("-> A field in the file was unreadable"));
        assertFalse(corrupt, corrupt.equals(unreadable));
        assertFalse(unreadable, unreadable.equals(malformed));
    }

    /**
     * <p>A discarded-file row names the file by the hash it is stored under, in the bracketed
     * form the log page links, and says Deleting - the delete happens after the row is written.
     */
    @Test
    public void theDiscardedRowNamesTheHashAndTheAction() {
        String row = PersistentDataStore.discardedFileRow("wMroU3", "The file is corrupt",
                                                          new DataFormatException("Truncated"));
        assertEquals("Deleting the RouterInfo file for [wMroU3] -> The file is corrupt" +
                     " * Error: Truncated", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>An exception with no message still leaves a readable row - its class says what failed -
     * and a missing exception is named rather than printed as {@code null}.
     */
    @Test
    public void aMessagelessExceptionStillLeavesAReason() {
        assertEquals("InterruptedIOException", PersistentDataStore.failureReason(new InterruptedIOException()));
        assertEquals("nothing reported", PersistentDataStore.failureReason(null));
        String row = PersistentDataStore.discardedFileRow("wMroU3", "The file is corrupt", null);
        assertTrue(row, row.endsWith("* Error: nothing reported"));
    }
}
