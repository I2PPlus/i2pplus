package net.i2p.crypto;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows for a key store created - or not created - on the reader's behalf.
 * <p>All three subsystems that make a key store wrote these rows in their own words and
 * named the file by its absolute path, so the install directory and the account that owns
 * it went into every log file on the machine. The warning under the created row ran to 134
 * columns and the advice under the failed row to 127, both past the end of the log page.
 *
 * @since 0.9.72+
 */
public class KeystoreRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A key store, as {@code FileUtil.displayPath()} renders it. */
    private static final String KS = "PrivateKeys/keystore/console.ks";

    /** <p>The config file, likewise. */
    private static final String CFG = "router.config";

    /** <p>Two parameter names, at the width the I2CP ones reach. */
    private static final String PARAMS = "i2cp.keystorePassword and i2cp.keyPassword";

    /** <p>The note one subsystem adds and the others do not. */
    private static final String NOTE = "This is for the Sun/Oracle keytool, others may be incompatible";

    /**
     * <p>Builds nothing - every row under test is a static of {@link KeyStoreUtil} and its
     * inputs are arguments.
     */
    public KeystoreRowTest() {
    }

    /**
     * <p>The row a live router wrote at three lines with a 134-column warning under it: the
     * name the certificate was made for, where it went, and what it does not promise.
     */
    @Test
    public void theCreatedRowHoldsTwoLinesInsideTheColumn() {
        String row = KeyStoreUtil.createdCertRow("localhost", KS);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the warning: " + row, 2, lines.length);
        assertEquals(lines[0], "Created self-signed certificate for localhost -> Stored in " + KS,
                     lines[0]);
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>The warning is the reason the row exists - a reader who trusts that certificate
     * needs to know it binds nothing - so it survives the rewrite whole.
     */
    @Test
    public void theCreatedRowStillSaysWhatTheCertificateIsNot() {
        String row = KeyStoreUtil.createdCertRow("localhost", KS);
        assertTrue(row, row.contains("not associated with your IP address, host name, " +
                                     "router identity, or destination keys"));
        assertFalse("the absolute path is the caller's to pass: " + row, row.contains(":/"));
    }

    /**
     * <p>The failed row's job is to tell the reader what to do instead, and where to write
     * it: the parameters and the file they belong in, named from the data directory.
     */
    @Test
    public void theFailedRowNamesTheParametersAndTheirFile() {
        String row = KeyStoreUtil.keystoreFailedRow("the I2CP SSL keystore", PARAMS, CFG, NOTE);
        String[] lines = row.split("\n");
        assertEquals("the finding, the note, then the instruction: " + row, 3, lines.length);
        assertEquals(lines[0], "Failed to create the I2CP SSL keystore -> No certificate was stored",
                     lines[0]);
        assertTrue(row, row.contains("set " + PARAMS + " in " + CFG));
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>The note belongs to one subsystem only, and an empty line under the finding reads
     * as a value that went missing.
     */
    @Test
    public void noNoteLeavesNoEmptyLine() {
        String row = KeyStoreUtil.keystoreFailedRow("the SAM SSL keystore",
                                                    "sam.keystorePassword and sam.keyPassword",
                                                    "sam.conf", null);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the instruction: " + row, 2, lines.length);
        assertFalse(row, lines[1].equals("*"));
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>Every rendered line sits inside the column - the defects being fixed were single
     * lines of 134 and 127 characters.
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
