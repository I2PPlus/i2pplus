package net.i2p.router.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for the I2CP key password missing from the config.
 * <p>The two places that found it missing wrote two different rows for one condition - one
 * called it {@code "I2CP SSL error"}, the other {@code "No key password, set ..."} - and
 * both named the config file by its absolute path, spending forty columns of install
 * directory and the account that owns it on a row that reads in sixty.
 *
 * @since 0.9.72+
 */
public class KeystorePasswordRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>The config file as {@code FileUtil.displayPath()} renders it. */
    private static final String CFG = "router.config";

    /**
     * <p>Builds nothing - the row under test is a static of {@link SSLClientListenerRunner}
     * and its input is an argument.
     */
    public KeystorePasswordRowTest() {
    }

    /**
     * <p>The finding is a missing parameter, so the row names the parameter and the file it
     * belongs in, and says what to do about it.
     */
    @Test
    public void theRowNamesTheParameterAndTheFileToSetItIn() {
        String row = SSLClientListenerRunner.noKeyPasswordRow(CFG);
        assertEquals("No key password for I2CP SSL -> Set i2cp.keyPassword in " + CFG, row);
        assertEquals("one line: " + row, 1, row.split("\n").length);
        assertTrue(row + " runs " + row.length() + " chars", row.length() <= MAX_LINE);
    }

    /**
     * <p>"I2CP SSL error" described a condition the reader could not act on and collided
     * with every other SSL row; the row says what is absent instead.
     */
    @Test
    public void theRowSaysWhatIsAbsentRatherThanCallingItAnError() {
        String row = SSLClientListenerRunner.noKeyPasswordRow(CFG);
        assertFalse(row, row.contains("error"));
        assertTrue(row, row.startsWith("No key password"));
    }

    /**
     * <p>The path is the caller's to shorten - the row adds no separator of its own, so a
     * display path renders as given and an absolute one is not doubled up.
     */
    @Test
    public void theFileIsNamedAsGiven() {
        String row = SSLClientListenerRunner.noKeyPasswordRow("PrivateKeys/router.config");
        assertTrue(row, row.endsWith(" in PrivateKeys/router.config"));
        assertTrue(row + " runs " + row.length() + " chars", row.length() <= MAX_LINE);
    }
}
