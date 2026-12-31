package net.i2p.router.naming;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how the hosts importer names a value it could not parse.
 *
 * <p>The importer writes one WARN row for every line of a hosts file whose
 * destination will not decode, and the row carried the whole base64 value. A
 * Destination is 516 base64 characters, so one malformed file spent the ring on
 * text nobody can read in a log line, and the row repeated it per bad line.
 *
 * @since 0.9.72+
 */
public class HostsImportRowTest {

    /** <p>A base64 value of the given length, the shape a hosts file holds. */
    private static String b64(int len) {
        StringBuilder buf = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            buf.append("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+"
                        .charAt(i % 63));
        }
        return buf.toString();
    }

    /** <p>A whole Destination is not written; its first characters are.</p> */
    @Test
    public void aFullDestinationIsNotWritten() {
        String dest = b64(516);
        String shown = BlockfileNamingService.b64Prefix(dest);
        assertFalse(shown, shown.equals(dest));
        assertTrue(shown, shown.startsWith(dest.substring(0, 12)));
    }

    /** <p>The length is named, so the reader can tell a truncated value from a short one.</p> */
    @Test
    public void theLengthIsNamed() {
        String shown = BlockfileNamingService.b64Prefix(b64(516));
        assertTrue(shown, shown.contains("(516 characters)"));
    }

    /** <p>A value at or under the bound is written as sent - nothing was dropped.</p> */
    @Test
    public void aShortValueIsUnchanged() {
        assertEquals("abc", BlockfileNamingService.b64Prefix("abc"));
        assertEquals(b64(12), BlockfileNamingService.b64Prefix(b64(12)));
    }

    /** <p>The value never starts a row of its own.</p> */
    @Test
    public void theValueIsOneLine() {
        String shown = BlockfileNamingService.b64Prefix(b64(8192));
        assertEquals(shown, 1, shown.split("\n").length);
        assertEquals(shown, shown, shown.trim());
    }
}
