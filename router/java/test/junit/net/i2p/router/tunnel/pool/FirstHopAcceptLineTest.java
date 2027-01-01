package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Locale;

import org.junit.Test;

/**
 * <p>What the router says about the first hop a build actually took.
 *
 * <p>The record is rate limited to one row per rung per minute, and the counter that was
 * meant to make the hidden volume visible was written and never read - so a reader saw one
 * accept a minute whether the quality loop had accepted one gateway or forty. Its ratio was
 * formatted through the default locale in a tree that pins {@code Locale.ROOT} everywhere
 * else, its measurements were joined by hand with a fixed break that put 103 characters on
 * the second line, and it named the rung it was accepted on - "at tier 1" - which is
 * jargon, and two of its three values mean the same thing to a reader anyway.
 *
 * @since 0.9.72+
 */
public class FirstHopAcceptLineTest {

    /**
     * <p>Runs the cases. The row builder is static and takes the tag and the counts
     * directly, so no selector, pool or router is needed.
     */
    public FirstHopAcceptLineTest() {
    }

    /** <p>The gateway tag the selector passes in, as the log viewer renders it. */
    private static final String GATEWAY = "[hn3m0h]";

    /**
     * <p>The tally of accepts the rate limit hides is on the row, and it is the value
     * passed in rather than a constant - one accept and forty read differently.
     */
    @Test
    public void theRowCarriesTheHiddenAcceptCount() {
        String one = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, true, false, 3, 7, 2,
                                                             0.83d, 1);
        String many = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, true, false, 3, 7, 2,
                                                              0.83d, 40);
        assertTrue(one, one.endsWith(" * Accepts since last row: 1"));
        assertTrue(many, many.endsWith(" * Accepts since last row: 40"));
    }

    /**
     * <p>Whether we can reach the gateway is spelled out in plain words for all three
     * states - connected, connecting, not connected. The tier-2 accept that has no session
     * at all is the case the row exists for: it is the only way to tell a gateway we never
     * had a session with from one that went silent, after the fact.
     */
    @Test
    public void theConnectionStateIsSpelledOutThreeWays() {
        String up = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, true, true, 1, 1, 4,
                                                            0.9d, 1);
        String building = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, false, true, 4, 4, 3,
                                                                  0.7d, 1);
        String none = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, false, false, 6, 6, 0,
                                                              0.4d, 1);
        assertTrue(up, up.startsWith("Accepted a first hop we are already connected to -> " +
                                     "Gateway " + GATEWAY));
        assertTrue(building, building.startsWith("Accepted a first hop we are connecting to -> " +
                                                 "Gateway " + GATEWAY));
        assertTrue(none, none.startsWith("Accepted a first hop we are not connected to -> " +
                                         "Gateway " + GATEWAY));
    }

    /**
     * <p>The rung number is gone. "at tier 1" named an internal rung of the quality ladder
     * that a reader cannot decode without the source, and tiers 0 and 1 apply the same bar
     * - only the last rung relaxes it - so the number carried no information the words
     * above do not carry already.
     */
    @Test
    public void theRowNeverNamesTheRungNumber() {
        for (boolean[] state : new boolean[][] {{true, false}, {false, true},
                                                {false, false}}) {
            String s = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, state[0], state[1],
                                                               3, 7, 2, 0.83d, 12);
            assertFalse("jargon left in the row: " + s, s.toLowerCase(Locale.ROOT).contains("tier"));
        }
    }

    /**
     * <p>The ratio is formatted with a decimal point whatever the default locale is, so the
     * value a reader greps for is the same on every install.
     */
    @Test
    public void theRatioIsLocaleIndependent() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("de", "DE"));
            String s = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, true, false, 2, 4, 1,
                                                               0.83d, 3);
            assertTrue(s, s.contains(" * Build success: 0.83"));
            assertFalse(s, s.contains("0,83"));
        } finally {
            Locale.setDefault(saved);
        }
    }

    /**
     * <p>Every measured value carries its name, the attempt count says what it is counted
     * against, and the candidates segment names the candidates that are left rather than
     * leaving the reader to guess.
     */
    @Test
    public void everyValueIsNamed() {
        String s = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, true, false, 3, 7, 2,
                                                           0.83d, 12);
        assertTrue(s, s.contains("Attempts: 3 of 7"));
        assertTrue(s, s.contains("Candidates: 2"));
        assertTrue(s, s.contains("Build success: "));
        assertTrue(s, s.contains("Accepts since last row: 12"));
        assertEquals("one arrow", 1, s.split("->", -1).length - 1);
    }

    /**
     * <p>The gateway tag is the only bracketed value - it is the one value the console log
     * viewer resolves.
     */
    @Test
    public void onlyTheGatewayTagIsBracketed() {
        String s = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, false, false, 3, 7, 2,
                                                           0.83d, 12);
        assertEquals(s, 1, s.chars().filter(c -> c == '[').count());
        assertEquals(s, 1, s.chars().filter(c -> c == ']').count());
    }

    /**
     * <p>The packer takes as many measurements onto the finding's line as the page holds
     * and moves the rest down - two lines, and the widest one is inside the column, where
     * the hand-placed break put 103 characters on the second line.
     */
    @Test
    public void theMeasurementsPackUnderTheFinding() {
        String s = ClientPeerSelector.acceptedFirstHopLine(GATEWAY, false, false, 3, 7, 2,
                                                           0.83d, 12);
        String[] parts = s.split("\n");
        assertEquals(s, 2, parts.length);
        assertEquals("Accepted a first hop we are not connected to -> Gateway " + GATEWAY +
                     " * Attempts: 3 of 7 * Candidates: 2", parts[0]);
        assertEquals("* Build success: 0.83 * Accepts since last row: 12", parts[1]);
    }

    /**
     * <p>Both rendered lines fit the log budget and no arrow dangles at the end of a line,
     * with the widest values the fields can carry.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String s = ClientPeerSelector.acceptedFirstHopLine("[9pTGYTj]", false, false, 16, 16,
                                                           384, 1.0d, 1234567L);
        String[] parts = s.split("\n");
        assertEquals("two lines", 2, parts.length);
        for (String part : parts) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
            assertFalse("dangling arrow: " + part, part.endsWith("->"));
        }
    }
}
