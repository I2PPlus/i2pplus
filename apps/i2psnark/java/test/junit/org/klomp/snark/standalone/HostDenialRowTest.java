package org.klomp.snark.standalone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins the message standalone Snark writes when it refuses a Host header.
 *
 * <p>The Host header is text the client writes, and Jetty caps only the size of
 * the header, not what the handler does with it. The old denial echoed it twice
 * with no length limit, named the config file by its absolute path - the install
 * directory, and with it the account owning it - and wrote the whole thing
 * through {@code logAlways} with no throttle.
 *
 * @since 0.9.72+
 */
public class HostDenialRowTest {

    /** <p>A host of the given length, the shape a client can send. */
    private static String host(int len) {
        StringBuilder buf = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            buf.append((char) ('a' + i % 26));
        }
        return buf.toString();
    }

    /** <p>How many times the needle appears in the haystack.</p> */
    private static int occurrences(String haystack, String needle) {
        return haystack.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }

    /** <p>The header is the subject of the row, so it is named once, not twice.</p> */
    @Test
    public void theHostIsNamedOnce() {
        String msg = HostCheckHandler.hostDenialMessage("evil.example.com");
        assertEquals(msg, 1, occurrences(msg, "evil.example.com"));
    }

    /** <p>The port is not part of the host the operator has to configure.</p> */
    @Test
    public void thePortIsDropped() {
        String msg = HostCheckHandler.hostDenialMessage("evil.example.com:7657");
        assertTrue(msg, msg.contains("evil.example.com"));
        assertFalse(msg, msg.contains(":7657"));
    }

    /**
     * <p>A client-supplied value is cut to what the line budget leaves, so the
     * widest row this path can write is knowable.
     */
    @Test
    public void aLongHostIsCutToTheBound() {
        String msg = HostCheckHandler.hostDenialMessage(host(4096));
        assertEquals(msg, 1, occurrences(msg, host(HostCheckHandler.HOST_MAX)));
        assertFalse(msg, msg.contains(host(HostCheckHandler.HOST_MAX + 1)));
    }

    /**
     * <p>Every emitted line fits the budget even at the widest host the bound
     * allows - the old row ran past 135 columns on its advice line.
     */
    @Test
    public void everyLineFitsTheBudget() {
        String msg = HostCheckHandler.hostDenialMessage(host(4096));
        for (String line : msg.split("\n", -1)) {
            assertEquals(line, line, line.trim());
            assertTrue(line + " is " + line.length() + " columns",
                       line.length() <= HostCheckHandler.DENIAL_LINE_BUDGET);
        }
    }

    /**
     * <p>The advice has to stay copy-pasteable: the config key and the host sit
     * together on one line.
     */
    @Test
    public void theAdviceCarriesTheConfigLine() {
        String msg = HostCheckHandler.hostDenialMessage("mail.example.org");
        assertTrue(msg, msg.contains("i2psnark.allowedHosts=mail.example.org"));
    }

    /**
     * <p>The config file is named, not located. The file is relative to the
     * directory Snark was started from, so its absolute path was the install
     * directory - and the account owning it - in every log pasted for help.
     */
    @Test
    public void theConfigFileIsNamedNotLocated() {
        String msg = HostCheckHandler.hostDenialMessage("mail.example.org");
        assertTrue(msg, msg.contains("i2psnark-appctx.config"));
        assertFalse(msg, msg.contains(System.getProperty("user.dir")));
        assertFalse(msg, msg.contains("/home/"));
    }

    /** <p>Markup in the header does not reach the row.</p> */
    @Test
    public void markupIsStripped() {
        String msg = HostCheckHandler.hostDenialMessage("<script>alert(1)</script>.example.com");
        assertFalse(msg, msg.contains("<"));
    }
}
