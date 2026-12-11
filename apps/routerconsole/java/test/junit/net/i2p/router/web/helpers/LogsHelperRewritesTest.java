package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import java.util.regex.Pattern;
import net.i2p.util.HexDump;
import org.junit.Test;

/**
 * <p>Differential test for {@link LogsHelper#applyRewrites(String, String[][])}: the table-driven
 * rewrite has to reproduce the {@code String.replace} chains it replaced exactly, order included,
 * because the console renders the result to the user.
 *
 * <p>The reference chains below are verbatim copies of the code as it stood before the
 * optimization, so a reordering mistake fails here instead of corrupting a log line.
 */
public class LogsHelperRewritesTest {

    /** <p>Representative escaped log lines: levels, thread columns, arrows, ticks, stack frames. */
    private static final String[] LINES = {
        "",
        "2024-01-02 03:04:05.678 INFO  | net.i2p.router.transport.Foo: message text",
        "| INFO   | net.i2p.router.transport.Foo: sending -> peer",
        "| WARN   | lamport: 0 false positives in 3  tries",
        "| INFO   | accept=true reject=false allowed=true",
        "| ERROR  | java.lang.IllegalStateException: bad state\n\tat net.i2p.A.b(A.java:1)\n\tat java.base/C.d(C.java:2)\n* and more",
        "| INFO   | [DBWriter   ] flushed | [UDPSender] x | [BWRefiller] y",
        "| INFO   | [NTCPRead.2 ] ..st.Net.Connectio: truncated class",
        "| INFO   | […ueue Pumper] and …obQueue and [NTCP Pumper ok",
        "| INFO   | [..ueue Pumper] and ..obQueue and [NTCP Pumper ok",
        "| INFO   | [Addressbook] [Thread-3] [Timestamper] [DHT Explore] [HostChecker]",
        "| INFO   | IRC Client] Inbound message & IRC Client] Outbound message",
        "a:  b:  c:  d  e",
        "dots ... and ]] brackets [[&#10004;]] [[&#10008;]]",
        "| INFO   | publish: not publishing old one: RouterInfo: foo",
        "| INFO   | Publishing our RouterInfo after delay: RouterInfo: bar",
        "&amp;darr;&amp;uarr;&amp;#10140;&amp;hellip; --&gt; -&gt; -&gt;  &#10140;  tail",
        "| INFO   | &lt;b&gt;bold&lt;/b&gt; and <b>bold</b><br>: x",
        "line one\r\n\r\nline two",
        "| INFO   | true false truely falsehood",
        "| ERROR  | [[&#10004;]]=[[&#10004;]] and [[&#10008;]]=[[&#10008;]]",
        "<a href=\"/x?a=1&amp;b=2\">click</a> and &lt;a href=x&gt;esc&lt;/a&gt;",
        "| INFO   | " + repeat("padding", 50),
        "truefalse" + "]]" + ":  " + "false positives",
        "| INFO   | Inbound states [abc123] * Outbound states [def456] -> Queued: 2 * Intros: 1",
        "| INFO   | no separator here, just a * and ** and a trailing * "
    };

    /**
     * <p>{@code String.repeat} is Java 11 and this module compiles at release 8.
     *
     * @param s the string to repeat
     * @param n how many copies
     * @return s repeated n times
     */
    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) {sb.append(s);}
        return sb.toString();
    }

    /**
     * <p>{@code formatMessages} rewrites A: escaped entities through the yes/no tick.
     *
     * @param msg the log message to rewrite, with its HTML entities still escaped
     * @return the message after group A's replacements, applied in the original order
     */
    private static String referenceRewritesA(String msg) {
        msg = msg.replace("&amp;darr;", "&darr;");
        msg = msg.replace("&amp;uarr;", "&uarr;");
        msg = msg.replace("&amp;#10140;", "&#10140;");
        msg = msg.replace("--&gt;", " &#10140; ");
        msg = msg.replace(" -&gt;", " &#10140;");
        msg = msg.replace("-&gt;", " &#10140; ");
        msg = msg.replace("  &#10140;  ", " &#10140; ");
        msg = msg.replace("&amp;hellip;", "...");
        msg = msg.replace("…obQueue", "JobQueue");
        msg = msg.replace("..obQueue", "JobQueue");
        msg = msg.replace("[DBWriter   ]", "[NetDB Writer]");
        msg = msg.replace("[NTCP Pumper", "[ NTCP Pumper");
        msg = msg.replace("[…ueue Pumper", "[Queue Pumper");
        msg = msg.replace("[..ueue Pumper", "[Queue Pumper");
        msg = msg.replace("[UDPSender", "[UDP Sender");
        msg = msg.replace("[BWRefiller", "[BW Refiller");
        msg = msg.replace("[Addressbook]", "[Addressbook ]");
        msg = msg.replace("[Thread-", "[ Thread-");
        msg = msg.replace("[Timestamper]", "[Timestamper ]");
        msg = msg.replace("[DHT Explore]", "[DHT Explore ]");
        msg = msg.replace("[HostChecker]", "[HostChecker ]");
        msg = msg.replace("false", "[&#10008;]"); // no (cross)
        msg = msg.replace("[&#10008;] positives", "false positives");
        msg = msg.replace("true", "[&#10004;]"); // yes (tick)
        return msg;
    }

    /**
     * <p>{@code formatMessages} rewrites B: the un-ticking of "=true" / "=false" and IRC labels.
     *
     * @param msg the message already rewritten by group A
     * @return the message after group B's replacements, ending with the bullet separator
     */
    private static String referenceRewritesB(String msg) {
        msg = msg.replace("=[&#10004;]", "=true");
        msg = msg.replace("=[&#10008;]", "=false");
        msg = msg.replace("[IRC Client] Inbound message", "[IRC Client] &#11167;");
        msg = msg.replace("[IRC Client] Outbound message", "[IRC Client] &#11165;");
        msg = msg.replace("not publishing old one: RouterInfo:", "not publishing old one:");
        msg = msg.replace("Publishing our RouterInfo after delay: RouterInfo:", "Publishing our RouterInfo after delay:");
        msg = msg.replace(":  ", ": ");
        msg = msg.replace(" * ", " \u2022 "); // inline file-log separator -> console bullet
        return msg;
    }

    /**
     * <p>{@code formatMessages} rewrites C: markup stripping, the ellipsis, and the double bracket.
     *
     * @param msg the message already rewritten by groups A and B
     * @return the message after group C's replacements, with the inline markup removed
     */
    private static String referenceRewritesC(String msg) {
        msg = msg.replace("\r\n\r\n", "");
        msg = msg.replace("<br>:", " ");
        msg = msg.replace("<b>", "");
        msg = msg.replace("</b>", "");
        msg = msg.replace("&lt;b&gt;", "");
        msg = msg.replace("&lt;/b&gt;", "");
        msg = msg.replace("...", "&hellip;");
        msg = msg.replace("]]", "]");
        return msg;
    }

    /**
     * <p>{@code getServiceLogs} rewrites: the wrapper-log column fixups, in their original order.
     *
     * @param str one wrapper-log line, as read from the wrapper log file
     * @return the line with its level column and thread-name padding corrected
     */
    private static String referenceWrapperRewrites(String str) {
        str = str.replace("| |", "|");
        str = str.replace("| INFO   | INFO:", "| INFO   |");
        str = str.replace("| INFO   | CRIT ", "| CRIT   |");
        str = str.replace("| INFO   | ERROR", "| ERROR  |");
        str = str.replace("| INFO   | Error", "| ERROR  | Error");
        str = str.replace("| INFO   | java.lang", "| ERROR  | java.lang");
        str = str.replace("| INFO   | \tat", "| ERROR  | \tat");
        str = str.replace("| ERROR  | [Reseed     ] ....reseed.Reseeder:", "| WARN   |");
        str = str.replace(" |[", " | [");
        str = str.replace("INFO   | WARN:", "WARN   |");
        str = str.replace("INFO   | WARNING:", "WARN   |");
        str = str.replace("   |", " |");
        str = str.replace("| ERROR  |", "| ERR  |");
        str = str.replace("| INFO | # V  [", "| INFO | # Source: [");
        str = str.replace("->", "➜");
        str = str.replace("| LOCAL LeaseSet for", "| WARN | LOCAL LeaseSet for");
        str = str.replace("| Initiating graceful restart", "| INFO | Initiating graceful restart");
        str = str.replace("| Graceful shutdown", "| INFO | Graceful shutdown");
        str = str.replace("| I2P+ update downloaded", "| INFO | I2P+ update downloaded");
        return str;
    }

    /**
     * <p>The message rewrite tables are private, so drive them through the shared engine.
     *
     * @param msg the log message to rewrite
     * @return the message after rewrite groups A, B and C, applied in that order
     */
    private static String messageRewrites(String msg) {
        msg = LogsHelper.applyRewrites(msg, logsRewrites("MSG_REWRITES_A"));
        msg = LogsHelper.applyRewrites(msg, logsRewrites("MSG_REWRITES_B"));
        return LogsHelper.applyRewrites(msg, logsRewrites("MSG_REWRITES_C"));
    }

    /**
     * <p>Reads a private rewrite table or pattern reflectively so the test cannot
     * drift from the source.
     *
     * @param name the {@code LogsHelper} field to read, e.g. {@code MSG_REWRITES_A}
     * @return the field's value as a rewrite table, each row an old-new replacement pair
     */
    private static String[][] logsRewrites(String name) {
        return (String[][]) logsField(name);
    }

    /**
     * <p>Fetches a static {@code LogsHelper} field without recompiling against it, so a
     * renamed or retyped field fails here with a named assertion instead of a cast error.
     *
     * @param name the field's simple name, e.g. {@code LOG_HUTD}
     * @return the field's current value, a rewrite table or a compiled {@link Pattern}
     */
    private static Object logsField(String name) {
        try {
            java.lang.reflect.Field f = LogsHelper.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (ReflectiveOperationException roe) {
            throw new AssertionError("missing LogsHelper field " + name, roe);
        }
    }

    /**
     * <p>The four hoisted anchor-strip patterns must match the old inline regexes exactly; a
     * hand-edited pattern here would silently change rendered log lines.
     */
    @Test
    public void testAnchorStripPatternsMatchReference() {
        assertEquals("&lt;a[^&]*&gt;", ((Pattern) logsField("ANCHOR_ESCAPED")).pattern());
        assertEquals("&lt;/a&gt;", ((Pattern) logsField("ANCHOR_CLOSE_ESCAPED")).pattern());
        assertEquals("<a[^>]*>", ((Pattern) logsField("ANCHOR")).pattern());
        assertEquals("</a>", ((Pattern) logsField("ANCHOR_CLOSE")).pattern());
    }

    /**
     * <p>The seven wrapper-log patterns must match the old inline regexes exactly; a narrowed
     * pattern would stop rewriting a log line that used to be rewritten.
     */
    @Test
    public void testWrapperLogPatternsMatchReference() {
        String[] names = { "LOG_HUTD", "LOG_DATE", "LOG_CONNECTION", "LOG_RESTART",
                           "LOG_READ", "LOG_DIRMON", "LOG_QUEUE" };
        for (String name : names) {
            assertEquals(name, ((Pattern) logsField(name)).pattern(),
                         referenceWrapperPattern(name).pattern());
        }
        // "-Connection" in particular must keep its leading ".*", or "|...[bar-Connection]:" stops matching
        assertEquals("\\|.*\\[.*-Connection].*?:", ((Pattern) logsField("LOG_CONNECTION")).pattern());
    }

    /**
     * <p>The wrapper-log pattern for a name, as declared before the hoisting.
     *
     * @param name one of the {@code LOG_*} wrapper-log field names; anything else
     *             falls through to the queue pattern, as in the original switch
     * @return the compiled pattern the hoisted {@code LogsHelper} field must equal
     */
    private static Pattern referenceWrapperPattern(String name) {
        switch (name) {
            case "LOG_HUTD": return Pattern.compile("\\|.*\\[.*hutd.*\\].*?:");
            case "LOG_DATE": return Pattern.compile("\\|.*\\[.*date.*\\].*?:");
            case "LOG_CONNECTION": return Pattern.compile("\\|.*\\[.*-Connection].*?:");
            case "LOG_RESTART": return Pattern.compile("\\|.*\\[.*Restart].*?:");
            case "LOG_READ": return Pattern.compile("\\|.*\\[.*Read.*\\].*?:");
            case "LOG_DIRMON": return Pattern.compile("\\|.*\\[.*DirMon.*\\].*?:");
            default: return Pattern.compile("\\|.*\\[.*Queue.*\\].*?:");
        }
    }

    /** <p>The message rewrite chain must match the pre-optimization chain line for line. */
    @Test
    public void testMessageRewritesMatchReference() {
        for (String line : LINES) {
            String expected = referenceRewritesC(referenceRewritesB(referenceRewritesA(line)));
            assertEquals(line, expected, messageRewrites(line));
        }
    }

    /** <p>The wrapper-log rewrite chain must match too, including the "| ERR  |" ordering trap. */
    @Test
    public void testWrapperRewritesMatchReference() {
        String[] wrappers = {
            "", "| |", "| INFO   | INFO: starting", "| INFO   | ERROR broken",
            "| INFO   | Error broken", "| INFO   | java.lang.Exception: x",
            "| INFO   | \tat net.i2p.A.b(A.java:1)", "| ERROR  | [Reseed     ] ....reseed.Reseeder: y",
            " |[", "INFO   | WARN: x", "INFO   | WARNING: x", "   | sep", "| INFO | # V  [",
            "a->b->c", "| LOCAL LeaseSet for x", "| Initiating graceful restart", "| Graceful shutdown",
            "| I2P+ update downloaded", "| | | INFO   | ERROR java.lang |"
        };
        for (String line : wrappers) {
            assertEquals(line, referenceWrapperRewrites(line),
                         LogsHelper.applyRewrites(line, logsRewrites("WRAPPER_LOG_REWRITES")));
        }
    }

    /**
     * <p>
     * The two guarded regex passes must be no-ops when their necessary precondition is absent, so
     * skipping them cannot change a line that has no double bracket or no newline.
     */
    @Test
    public void testGuardedPassesAreNoOpsWhenPreconditionAbsent() {
        Pattern bracketCleanup = Pattern.compile("\\[\\[(&#10004;|&#10008;)\\]\\]");
        Pattern newlineStar = Pattern.compile("\n(\\t)?\\* ");
        for (String line : LINES) {
            if (line.indexOf("[[") < 0) {
                assertEquals(line, line, bracketCleanup.matcher(line).replaceAll("[$1]"));
            }
            if (line.indexOf('\n') < 0) {
                assertEquals(line, line, newlineStar.matcher(line).replaceAll("\n$1&bullet; "));
            }
        }
    }

    /** <p>The patterns must also be no-ops on every line that does hit their precondition. */
    @Test
    public void testGuardedPassesStillApplyWhenPreconditionPresent() {
        Pattern bracketCleanup = Pattern.compile("\\[\\[(&#10004;|&#10008;)\\]\\]");
        for (String line : LINES) {
            String cleaned = bracketCleanup.matcher(line).replaceAll("[$1]");
            if (line.indexOf("[[") < 0) {
                assertSame("an absent double bracket must leave the line identical", line, cleaned);
            }
        }
        assertEquals("[[&#10004;]]", "[&#10004;]",
                     bracketCleanup.matcher("[[&#10004;]]").replaceAll("[$1]"));
    }

    /**
     * <p>The thread column as the page renders it: the rewrite chain that
     * {@code formatMessages} applies, then the padding pass, with every entity
     * counted as the single character the browser draws for it.
     *
     * @param line one raw log line, as the formatter wrote it
     * @return the text between the thread column's brackets, as rendered
     */
    private static String threadColumn(String line) {
        String msg = LogsHelper.padThreadColumn(messageRewrites(line));
        int lb = msg.indexOf(" [");
        int rb = lb >= 0 ? msg.indexOf("] ", lb + 2) : -1;
        org.junit.Assert.assertTrue("no thread column in " + msg, lb >= 0 && rb > lb);
        return msg.substring(lb + 2, rb).replace("&hellip;", "\u2026").replace("&nbsp;", " ");
    }

    /**
     * <p>Every form of the thread column renders at the 12 characters the formatter
     * wrote: padded, truncated to the tail, and the forms the rewrite tables
     * lengthen by a space or by widening the name. HTML collapses a plain space,
     * so a column padded with spaces is short on the page until the padding pass
     * writes it as &nbsp;. A truncated column is the one form the server leaves
     * short: the tail rewrite folds the two-character marker and a leading dot of
     * the tail into a one-cell ellipsis, and refreshLogs.js puts the cell back.
     */
    @Test
    public void testThreadColumnRendersAtItsWrittenWidth() {
        String[] columns = {
            "| INFO   | [NTCPRead.2  ] x",   // padded by the formatter
            "| INFO   | [SAM-PWkr.2  ] x",   // padded by the formatter
            "| INFO   | [Addressbook] x",    // padded by a rewrite
            "| INFO   | [Timestamper] x",    // padded by a rewrite
            "| INFO   | [UDPSender  ] x",    // widened by a rewrite
            "| INFO   | [BWRefiller ] x",    // widened by a rewrite
            "| INFO   | [NTCP Pumper] x",    // widened by a rewrite
            "| INFO   | [Thread-3   ] x",    // widened by a rewrite
            "| INFO   | [DBWriter   ] x",    // replaced wholesale by a rewrite
            "| INFO   | [..ueue Pumper] x"   // truncated, then widened by a rewrite
        };
        for (String line : columns) {
            assertEquals(line, 12, threadColumn(line).length());
        }
    }

    /**
     * <p>A truncated thread column is the one column the server hands to the page a
     * cell short: the formatter writes a two-character marker plus a 10-character
     * tail, and the tail rewrite folds the marker and the tail's leading dot into
     * a single ellipsis. The page pass in refreshLogs.js restores the cell; this
     * pins what the server is responsible for.
     */
    @Test
    public void testTruncatedThreadColumnIsOneCellShortForThePageToFill() {
        String rendered = messageRewrites("| INFO   | [...j:er:Dj66.] x");
        int lb = rendered.indexOf(" [");
        int rb = rendered.indexOf("] ", lb + 2);
        String column = rendered.substring(lb + 2, rb)
                              .replace("&hellip;", "\u2026").replace("&nbsp;", " ");
        assertEquals("\u2026j:er:Dj66.", column);
        assertEquals(11, column.length());
    }

    /**
     * <p>The widths the console assumes for the two framed columns have to be the
     * widths the formatter actually writes, or the page pass that renders the
     * truncation marker looks at the wrong offsets.
     *
     * @throws Exception if the formatter class or one of its constants cannot be read
     */
    @Test
    public void testColumnWidthsMatchTheFormatter() throws Exception {
        Class<?> fmt = Class.forName("net.i2p.util.LogRecordFormatter");
        assertEquals(LogsHelper.MAX_THREAD_LENGTH, intField(fmt, "MAX_THREAD_LENGTH"));
        assertEquals(LogsHelper.MAX_WHERE_LENGTH, intField(fmt, "MAX_WHERE_LENGTH"));
    }

    /**
     * <p>Reads a private int constant reflectively so the check above cannot drift.
     *
     * @param cls the class holding the constant
     * @param name the field's name
     * @return the constant's value
     * @throws Exception if the class declares no such field or it cannot be read
     */
    private static int intField(Class<?> cls, String name) throws Exception {
        java.lang.reflect.Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(null);
    }

    /**
     * <p>A truncated class column keeps the last 14 characters of the name behind
     * the two-character marker, so the column stays 16 wide on the page.
     */
    @Test
    public void testClassColumnRendersAtItsWrittenWidth() {
        String rendered = messageRewrites("| INFO   | [NTCPRead.2 ] ..st.Net.Connect: x");
        int from = rendered.indexOf("] ") + 2;
        int to = rendered.indexOf(":", from);
        String column = rendered.substring(from, to)
                              .replace("&hellip;", "\u2026").replace("&nbsp;", " ");
        assertEquals("..st.Net.Connect", column);
        assertEquals(16, column.length());
    }

    /**
     * <p>Nothing in the server's chain touches a ".." in the message body - a path,
     * an elided quote - because the only ellipsis rewrite there needs three
     * consecutive dots. Rendering the formatter's marker as an ellipsis is the
     * page pass in refreshLogs.js, which locates it by the column framing.
     */
    @Test
    public void testDotsInAMessageBodyAreLeftAlone() {
        String line = "| INFO   | [NTCPRead.2 ] net.i2p.Foo : opened /home/../../etc/passwd x";
        String rendered = messageRewrites(line);
        assertEquals(line, rendered.replace("&hellip;", "\u2026").replace("&nbsp;", " "));
    }

    /**
     * <p>A line whose only bracket sits in the message body is unchanged where it
     * matters: the pass writes &nbsp; for a space in it, and that renders as the
     * space that was there.
     */
    @Test
    public void testPadThreadColumnRendersTheSameWithoutAColumn() {
        String line = "no column here, just [a bracket] of text";
        assertEquals(line, LogsHelper.padThreadColumn(line).replace("&nbsp;", " "));
    }

    /**
     * <p>A hex dump's lines are padded, and round-trip back to exactly what
     * {@link HexDump} wrote once &nbsp; is read back as a space. The padding is
     * what keeps the ASCII column in one column on the page; HTML collapses a
     * run of plain spaces, and the dump reads ragged.
     */
    @Test
    public void testHexDumpLinesArePadded() {
        byte[] data = new byte[40];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i * 7);}
        String dump = HexDump.dump(data, 0, data.length);
        String padded = LogsHelper.padHexDump(dump);
        org.junit.Assert.assertTrue("no padding applied", padded.contains("&nbsp;"));
        assertEquals(dump, padded.replace("&nbsp;", " "));
    }

    /**
     * <p>The last line of a dump is short and padded out to the full width, which
     * is the line that reads ragged: "58" followed by the ASCII column, with
     * nothing between them once the spaces collapse.
     */
    @Test
    public void testShortLastDumpLineIsPadded() {
        String last = "00000410  58                                                |X               |\n";
        String padded = LogsHelper.padHexDump(last);
        org.junit.Assert.assertTrue("short dump line not padded", padded.contains("&nbsp;"));
        assertEquals(last, padded.replace("&nbsp;", " "));
    }

    /**
     * <p>Only dump lines are touched. A message with ordinary spacing, and a line
     * that starts with eight hex digits without being a dump, come back
     * unchanged - the pass must not reflow the log it is handed.
     */
    @Test
    public void testOrdinaryMessagesAreNotPadded() {
        String plain = "| WARN   | pool.TunnelPool: Client pool [I2PSnark] -> Pool empty";
        assertSame(plain, LogsHelper.padHexDump(plain));
        String near = "deadbeef  not a dump line\n";
        assertSame(near, LogsHelper.padHexDump(near));
    }

    /**
     * <p>An ASCII column holding a pipe - a 0x7c byte renders as "|D.|" - is still
     * one line, so the pattern has to end at the last pipe, not the first.
     */
    @Test
    public void testDumpLineWithAPipeInItsAsciiColumnIsPadded() {
        String line = "000002f0  a2 10 9c 5c f1 78 29 db  8b 43 5e a1 11 7c 44 fa  |...\\.x)..C^..|D.|\n";
        String padded = LogsHelper.padHexDump(line);
        org.junit.Assert.assertTrue("pipe-bearing dump line not padded", padded.contains("&nbsp;"));
        assertEquals(line, padded.replace("&nbsp;", " "));
    }
}
