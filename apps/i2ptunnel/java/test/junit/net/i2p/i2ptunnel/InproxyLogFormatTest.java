package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * <p>Tests the inproxy refusal's rendering of the forwarding headers a client
 * sent: {@link I2PTunnelHTTPServer#forwardedSegments(Map)}.
 *
 * <p>The refusal used to append each header on its own line, unbounded. An
 * {@code X-Forwarded-For} chain is the client's own claim and can run to
 * hundreds of characters, so one request could spend a dozen rendered lines on
 * values nobody can act on. These tests pin that the values are cut, that the
 * lines are packed to the same budget the request dump uses, and that headers
 * the client did not send are not printed as absent.
 *
 * @since 0.9.72+
 */
public class InproxyLogFormatTest {

    /**
     * <p>Groups the forwarding-header formatting checks; the class holds no state,
     * each test calls the static formatter directly.
     */
    public InproxyLogFormatTest() {}

    /**
     * <p>Adds one header with one value.
     *
     * @param headers the map to add to
     * @param name the header name as the client wrote it
     * @param values the values for that header
     * @return the map, for chaining
     */
    private static Map<String, List<String>> put(Map<String, List<String>> headers,
                                                 String name, String... values) {
        headers.put(name, new ArrayList<String>(Arrays.asList(values)));
        return headers;
    }

    /** <p>A request with no forwarding headers renders no segments at all. */
    @Test
    public void noForwardingHeadersRendersNothing() {
        Map<String, List<String>> h = new LinkedHashMap<String, List<String>>();
        put(h, "Host", "en.wikipedia.org");
        put(h, "User-Agent", "Firefox");
        assertEquals("", I2PTunnelHTTPServer.forwardedSegments(h));
    }

    /**
     * <p>Only the headers that were sent appear, and in the order the refusal
     * checks them, so the same request always renders the same lines.
     */
    @Test
    public void onlySentHeadersAppearInAFixedOrder() {
        Map<String, List<String>> h = new LinkedHashMap<String, List<String>>();
        put(h, "X-Forwarded-Host", "proxy.example");
        put(h, "X-Forwarded-For", "203.0.113.7");
        String segs = I2PTunnelHTTPServer.forwardedSegments(h);
        assertEquals("\n* X-Forwarded-For: 203.0.113.7 * X-Forwarded-Host: proxy.example", segs);
        assertFalse("X-Forwarded-Server was not sent", segs.contains("X-Forwarded-Server"));
    }

    /**
     * <p>A chain the client controls is cut to the same length the request dump
     * cuts a header to, and reports how much was hidden rather than pretending
     * the value ended there.
     */
    @Test
    public void overLongChainIsCutAndItsLengthReported() {
        StringBuilder chain = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            chain.append("203.0.113.").append(i % 254 + 1).append(", ");
        }
        Map<String, List<String>> h = new LinkedHashMap<String, List<String>>();
        put(h, "X-Forwarded-For", chain.toString());
        String segs = I2PTunnelHTTPServer.forwardedSegments(h);
        // The value is trimmed before it is cut, so the length reported is the
        // trimmed chain's, not the raw header's.
        int len = chain.toString().trim().length();
        assertTrue(segs.contains("... [" + len + " chars]"));
        assertTrue("the value is cut to the dump's budget",
                   segs.length() <=
                   "\n* X-Forwarded-For: ".length() + HttpHeaderFormatter.MAX_VALUE + 20);
    }

    /**
     * <p>Short pairs share lines rather than spending one each: four of them fit on
     * two lines, where the old refusal spent four.
     */
    @Test
    public void shortPairsPackOntoFewLines() {
        Map<String, List<String>> h = new LinkedHashMap<String, List<String>>();
        put(h, "X-Forwarded-For", "203.0.113.7");
        put(h, "X-Forwarded-Server", "proxy1");
        put(h, "X-Forwarded-Host", "proxy2");
        put(h, "Forwarded", "for=203.0.113.7");
        String segs = I2PTunnelHTTPServer.forwardedSegments(h);
        int lines = 0;
        for (String line : segs.split("\n")) {
            if (!line.isEmpty()) {lines++;}
        }
        assertEquals("all four pairs pack onto two lines", 2, lines);
        assertTrue(segs.contains(" * "));
    }

    /**
     * <p>A long chain forces a new line, and every line stays within the budget
     * plus the one segment that cannot be split.
     */
    @Test
    public void everyRenderedLineStaysWithinTheBudget() {
        StringBuilder chain = new StringBuilder("203.0.113.");
        for (int i = 0; i < 60; i++) {chain.append('7');}
        Map<String, List<String>> h = new LinkedHashMap<String, List<String>>();
        put(h, "X-Forwarded-For", chain.toString());
        put(h, "X-Forwarded-Server", "proxy-one.example.internal");
        put(h, "X-Forwarded-Host", "proxy-two.example.internal");
        String segs = I2PTunnelHTTPServer.forwardedSegments(h);
        for (String line : segs.split("\n")) {
            assertTrue("line over the house limit: " + line.length(),
                       line.length() <= HttpHeaderFormatter.LINE_BUDGET + 12);
        }
    }
}
