package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Locale;

import org.junit.Test;

/**
 * <p>What the router says about the first hop a build actually took.
 *
 * <p>The record is rate limited to one line per tier per minute, and the counter
 * that was meant to make the hidden volume visible was written and never read -
 * so a reader saw one accept a minute whether the quality loop had accepted one
 * gateway or forty. The line also carried no count at all, and its ratio was
 * formatted through the default locale in a tree that pins {@code Locale.ROOT}
 * everywhere else.
 *
 * @since 0.9.72+
 */
public class FirstHopAcceptLineTest {

    /**
     * <p>Runs the cases. The line builder is static and takes the tag and the counts
     * directly, so no selector, pool or router is needed.
     */
    public FirstHopAcceptLineTest() {
    }

    /** <p>The gateway tag the selector passes in, as the log viewer renders it. */
    private static final String GATEWAY = "[hn3m0h]";

    /**
     * <p>The tally of accepts the rate limit hides is on the line, and it is the
     * value passed in rather than a constant - one accept and forty read
     * differently.
     */
    @Test
    public void theLineCarriesTheHiddenAcceptCount() {
        String one = ClientPeerSelector.acceptedFirstHopLine(1, GATEWAY, true, 3, 7, 2, 0.83d, 1);
        String many = ClientPeerSelector.acceptedFirstHopLine(1, GATEWAY, true, 3, 7, 2, 0.83d, 40);
        assertTrue(one, one.endsWith(" * Accepts since last line: 1"));
        assertTrue(many, many.endsWith(" * Accepts since last line: 40"));
    }

    /**
     * <p>Whether we can actually reach the gateway is spelled out both ways - the
     * tier-2 accept that has no transport session is the case the line exists for.
     */
    @Test
    public void theSessionStateIsSpelledOutBothWays() {
        String with = ClientPeerSelector.acceptedFirstHopLine(0, GATEWAY, true, 1, 1, 4, 0.9d, 1);
        String without = ClientPeerSelector.acceptedFirstHopLine(2, GATEWAY, false, 6, 6, 0, 0.4d, 1);
        assertTrue(with, with.contains("-> Gateway " + GATEWAY + " has a transport session"));
        assertTrue(without, without.contains("-> Gateway " + GATEWAY + " has no transport session"));
        assertTrue(without, without.contains("accepted at tier 2"));
    }

    /**
     * <p>The ratio is formatted with a decimal point whatever the default locale is,
     * so the value a reader greps for is the same on every install.
     */
    @Test
    public void theRatioIsLocaleIndependent() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("de", "DE"));
            String s = ClientPeerSelector.acceptedFirstHopLine(1, GATEWAY, true, 2, 4, 1, 0.83d, 3);
            assertTrue(s, s.contains(" * Build success: 0.83"));
            assertFalse(s, s.contains("0,83"));
        } finally {
            Locale.setDefault(saved);
        }
    }

    /**
     * <p>Every measured value carries its name, the attempt count says what it is
     * counted against, and the candidates segment names the candidates that are
     * left rather than leaving the reader to guess.
     */
    @Test
    public void everyValueIsNamed() {
        String s = ClientPeerSelector.acceptedFirstHopLine(1, GATEWAY, true, 3, 7, 2, 0.83d, 12);
        String values = s.split("\n")[1];
        assertTrue(values, values.startsWith("* Attempts: 3 of 7"));
        assertTrue(values, values.contains(" * Candidates: 2"));
        assertTrue(values, values.contains(" * Build success: "));
        assertEquals("one arrow", 1, s.split("->", -1).length - 1);
    }

    /**
     * <p>The gateway tag is the only bracketed value - it is the one value the console
     * log viewer resolves.
     */
    @Test
    public void onlyTheGatewayTagIsBracketed() {
        String s = ClientPeerSelector.acceptedFirstHopLine(1, GATEWAY, false, 3, 7, 2, 0.83d, 12);
        assertEquals(s, 1, s.chars().filter(c -> c == '[').count());
        assertEquals(s, 1, s.chars().filter(c -> c == ']').count());
    }

    /**
     * <p>Both rendered lines fit the log budget and no arrow dangles at the end of a
     * line, with the widest values the fields can carry.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String s = ClientPeerSelector.acceptedFirstHopLine(2, "[9pTGYTj]", false, 16, 16, 384, 1.0d,
                                                           1234567L);
        String[] parts = s.split("\n");
        assertEquals("two lines", 2, parts.length);
        for (String part : parts) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
            assertFalse("dangling arrow: " + part, part.endsWith("->"));
        }
    }
}
