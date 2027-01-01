package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how {@link RepublishLeaseSetJob} lays out the rows that name a lease set.
 *
 * <p>The nickname is the long half of every one of these rows: the old wording spliced
 * <code>" for 'nickname'"</code> into the middle of the sentence, so at the 32-character
 * nickname cap the first line ran past the log page before a single measurement was
 * added. The lease set is now the subject and the measurements are segments, so the
 * packer decides where the line breaks and no line leaves the page.
 *
 * @since 0.9.72+
 */
public class RepublishLeaseSetRowTest {

    /**
     * <p>Runs the cases. Every row under test is a static of the job that takes strings,
     * so no lease set, pool or router context is needed.
     */
    public RepublishLeaseSetRowTest() {
    }

    /** <p>An unnamed lease set is named by its hash alone. */
    private static final String PLAIN = RepublishLeaseSetJob.leaseSetIdentity("", "abcdefgh");

    /** <p>A named lease set carries the nickname the operator chose. */
    private static final String NAMED =
            RepublishLeaseSetJob.leaseSetIdentity("skank.i2p", "abcdefgh");

    /** <p>The longest nickname the identity producers allow, 32 characters. */
    private static final String LONG =
            RepublishLeaseSetJob.leaseSetIdentity("The-Complete-Humble-Bundle-Cyber", "abcdefgh");

    /**
     * <p>The identity always carries the eight base32 characters in brackets - the one
     * form the console log viewer resolves as a lease set - and the nickname only when
     * there is one.
     */
    @Test
    public void theIdentityAlwaysCarriesTheHashTag() {
        assertEquals("[abcdefgh]", PLAIN);
        assertEquals("'skank.i2p' [abcdefgh]", NAMED);
        assertEquals("[abcdefgh]", RepublishLeaseSetJob.leaseSetIdentity(null, "abcdefgh"));
        assertTrue(LONG, LONG.endsWith("[abcdefgh]") && LONG.length() == 45);
    }

    /**
     * <p>A row that fits the page is one line - an unnamed lease set carries both
     * measurements under its head and spends no continuation.
     */
    @Test
    public void aRowThatFitsStaysOnOneLine() {
        String row = RepublishLeaseSetJob.supplyWaitRow(PLAIN, "5h", 2, 6);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith("LeaseSet [abcdefgh] -> " +
                                      "The pool is not stocked for a mint"));
        assertTrue(row, row.contains(" * Expires in: 5h * Attempt: 2 of 6"));
    }

    /**
     * <p>At the nickname cap every row this job writes keeps every line inside the page.
     * Named inside the sentence, the emergency row's first line ran 108 columns.
     */
    @Test
    public void everyRowKeepsThePageAtTheNicknameCap() {
        String[] rows = {
            RepublishLeaseSetJob.supplyWaitRow(LONG, "24h", 6, 6),
            RepublishLeaseSetJob.heldRemintRow(LONG, 4, "92s", "1h 30m"),
            RepublishLeaseSetJob.emergencyRemintRow(LONG, "4m", 1, 4),
            RepublishLeaseSetJob.extendRemintRow(LONG, "6h", "61h", 4, 4, 12),
        };
        for (String row : rows) {
            for (String part : row.split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse("trailing space: [" + part + "] ", part.endsWith(" "));
            }
        }
    }

    /**
     * <p>The deferral row numbers the attempt in the run, so a reader can tell a
     * one-off gap from the job about to give up on the mint.
     */
    @Test
    public void theDeferralRowNumbersTheAttempt() {
        String row = RepublishLeaseSetJob.supplyWaitRow(NAMED, "5h", 2, 6);
        assertTrue(row, row.startsWith("LeaseSet 'skank.i2p' [abcdefgh] -> " +
                                      "The pool is not stocked for a mint"));
        assertTrue(row, row.contains("Expires in: 5h"));
        assertTrue(row, row.contains("Attempt: 2 of 6"));
    }

    /**
     * <p>The held-off row says what will not change - the same leases, the same expiry -
     * and when the next attempt is, as a duration rather than a stamp.
     */
    @Test
    public void theHeldRowNamesWhatStaysTheSameAndWhenNext() {
        String row = RepublishLeaseSetJob.heldRemintRow(PLAIN, 3, "92s", "45s");
        assertTrue(row, row.contains("-> Ineffective re-mint held off"));
        assertTrue(row, row.contains("Leases: 3"));
        assertTrue(row, row.contains("Expires in: 92s"));
        assertTrue(row, row.contains("Next attempt: 45s"));
        assertFalse("no key=value pairs: " + row, row.matches("(?s).*\\w+=\\w.*"));
    }

    /**
     * <p>The re-mint row only mentions dead leases when there are any - a
     * "Replacing 0 dead leases" segment is clutter on a row written every republish.
     */
    @Test
    public void deadLeasesAreOnlyNamedWhenThereAreAny() {
        String with = RepublishLeaseSetJob.extendRemintRow(PLAIN, "6h", "61h", 4, 4, 2);
        String without = RepublishLeaseSetJob.extendRemintRow(PLAIN, "6h", "61h", 4, 4, 0);
        assertTrue(with, with.contains("Replacing 2 dead leases"));
        assertFalse(without, without.contains("Replacing"));
        for (String part : without.split("\n")) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
        }
    }

    /** <p>Exactly one arrow per row, and it never dangles at the end of a line. */
    @Test
    public void oneArrowPerRow() {
        String[] rows = {
            RepublishLeaseSetJob.supplyWaitRow(LONG, "24h", 6, 6),
            RepublishLeaseSetJob.heldRemintRow(LONG, 4, "92s", "1h 30m"),
            RepublishLeaseSetJob.emergencyRemintRow(LONG, "4m", 1, 4),
            RepublishLeaseSetJob.extendRemintRow(LONG, "6h", "61h", 4, 4, 12),
        };
        for (String row : rows) {
            assertEquals(row, 1, row.split("->", -1).length - 1);
            for (String part : row.split("\n")) {
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }
}
