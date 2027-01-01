package net.i2p.crypto;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The two rows that report a key store's certificate reaching its end.
 * <p>Both ran off the page: the advice line was written out twice, at 112 and 118 columns
 * for a finding of 76 and 74, and the line above it - {@code "You should renew the
 * certificate soon."} - repeated the expiry beside it without adding anything the duration
 * did not already say.
 *
 * @since 0.9.72+
 */
public class CertificateExpiryRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A key store as {@code FileUtil.displayPath()} renders it, as a live router wrote. */
    private static final String PATH = "PrivateKeys/keystore/console.ks";

    /** <p>The remaining life of a certificate, in the words the duration formatter gives. */
    private static final String IN = "168 days";

    /**
     * <p>Builds nothing - both rows under test are statics of {@link KeyStoreUtil} and
     * their inputs are arguments.
     */
    public CertificateExpiryRowTest() {
    }

    /**
     * <p>The row a live router wrote at three lines and 112 columns: the finding with the
     * action after the arrow, then the advice, and nothing over the column.
     */
    @Test
    public void theWarningRowHoldsTwoLinesInsideTheColumn() {
        String row = KeyStoreUtil.expiringCertRow(PATH, IN);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the advice: " + row, 2, lines.length);
        assertEquals(lines[0], "Certificate in key store " + PATH + " expires in " + IN +
                               " -> Renew it soon", lines[0]);
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>The expired case is the same event past the line, so it opens the same way - one
     * search finds both rows - and says what to do rather than restating that it expired.
     */
    @Test
    public void theExpiredRowOpensLikeTheWarningRow() {
        String row = KeyStoreUtil.expiredCertRow(PATH);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the advice: " + row, 2, lines.length);
        assertEquals(lines[0], "Certificate in key store " + PATH + " expired -> Renew it now",
                     lines[0]);
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>The advice is one sentence in one place. It used to be typed twice and the two
     * copies had already drifted - one said "you may delete", the other "you may simply
     * delete" - which is how a row ends up over the column in only one of its two arms.
     */
    @Test
    public void bothRowsCarryTheSameAdvice() {
        String warning = KeyStoreUtil.expiringCertRow(PATH, IN);
        String expired = KeyStoreUtil.expiredCertRow(PATH);
        assertEquals("one advice line, two rows: " + warning + " / " + expired,
                     adviceOf(warning), adviceOf(expired));
        assertTrue(warning, warning.contains("delete the keystore and restart"));
        assertTrue(expired, expired.contains("ask for help"));
    }

    /**
     * <p>No line that only tells the reader to act: the head carries the action after the
     * arrow, and a sentence whose whole content is "you should renew" is the expiry said
     * twice.
     */
    @Test
    public void neitherRowRestatesTheExpiry() {
        String warning = KeyStoreUtil.expiringCertRow(PATH, IN);
        String expired = KeyStoreUtil.expiredCertRow(PATH);
        for (String row : new String[] {warning, expired}) {
            assertFalse(row, row.contains("You should"));
            assertFalse(row, row.contains("You must"));
            assertFalse(row, row.contains("soon."));
        }
    }

    /**
     * <p>The advice line is a constant, so its width does not depend on the path - it is
     * the head that has to leave room, and it does at the longest path the console names.
     */
    @Test
    public void theAdviceLineFitsWhateverThePathIs() {
        for (String path : new String[] {PATH, "PrivateKeys/keystore/sam.keystore"}) {
            for (String line : KeyStoreUtil.expiredCertRow(path).split("\n")) {
                assertInsideTheColumn(path, new String[] {line});
            }
        }
    }

    /**
     * <p>The advice line of a row - everything below the finding.
     *
     * @param row the row to read
     * @return its continuation text, without the leading marker
     */
    private static String adviceOf(String row) {
        String[] lines = row.split("\n");
        return lines[lines.length - 1].substring(2);
    }

    /**
     * <p>Every rendered line of the row sits inside the column - the defect being fixed was
     * a single line of 112 and 118 characters.
     *
     * @param row the row under test, for the failure message
     * @param lines its rendered lines
     */
    private static void assertInsideTheColumn(String row, String[] lines) {
        for (String line : lines) {
            assertTrue(row + "\nline runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}
