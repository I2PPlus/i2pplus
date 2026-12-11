package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.TunnelId;

/**
 * <p>What the floodfill says about a lookup it accepted. The line put the reply
 * tunnel in square brackets - <code>[TunnelId 1234567890]</code> - squatting on
 * the one bracketed form the console log viewer parses as a hash, and it named
 * the outcome ("Replying to ...") without saying how the reply was going out,
 * which is the one thing that differs between the two branches.
 *
 * @since 0.9.72+
 */
public class FloodfillLookupLineTest {

    /**
     * <p>Runs the cases. The helper under test is static and takes the labels
     * directly, so no floodfill or lookup message is needed.
     */
    public FloodfillLookupLineTest() {
    }

    /** <p>Six characters, the form the log viewer links as a router. */
    private static final String PEER = "AbCdEf";

    /** <p>Eight characters, the form the log viewer links as a lease set. */
    private static final String KEY = "abcdefgh";

    /**
     * <p>The tunnel id is a bare segment, not a bracketed group: brackets are
     * reserved for the hashes the log viewer links, and a tunnel id is not one.
     */
    @Test
    public void theTunnelIdIsNotBracketed() {
        String line = FloodfillDatabaseLookupMessageHandler.acceptedLookupLine(
            "LeaseSet", PEER, KEY, 8, new TunnelId(1234567890L));
        assertTrue(line, line.contains("* Reply tunnel: 1234567890"));
        assertFalse(line, line.contains("[TunnelId"));
        assertFalse(line, line.contains("[1234567890"));
    }

    /**
     * <p>Both hashes stay bracketed and truncated to the lengths the log viewer
     * links - six for the router, eight for the lease set - so a reader can
     * click through to the netdb page for either.
     */
    @Test
    public void theHashesStayBracketedAtLinkableLengths() {
        String line = FloodfillDatabaseLookupMessageHandler.acceptedLookupLine(
            "LeaseSet", PEER + "ghij", KEY + "ijkl", 8, null);
        assertTrue(line, line.contains("* From: [" + PEER + "]"));
        assertTrue(line, line.contains("* Search key: [" + KEY + "]"));
    }

    /**
     * <p>A RouterInfo search shows six characters of the search key, the router
     * form, so the link it produces points at a router rather than a lease set.
     */
    @Test
    public void aRouterInfoSearchShowsSixCharactersOfTheKey() {
        String line = FloodfillDatabaseLookupMessageHandler.acceptedLookupLine(
            "RouterInfo", PEER, KEY + "ijkl", 6, null);
        assertTrue(line, line.contains("* Search key: [abcdef]"));
        assertFalse(line, line.contains("[abcdefgh]"));
    }

    /**
     * <p>Each branch says how the reply is going out - back on the tunnel the
     * lookup arrived on, or straight to the peer. The old line only said
     * "Replying", which is the same for both.
     */
    @Test
    public void eachBranchNamesHowTheReplyGoesOut() {
        String tunnel = FloodfillDatabaseLookupMessageHandler.acceptedLookupLine(
            "LeaseSet", PEER, KEY, 8, new TunnelId(7L));
        assertTrue(tunnel, tunnel.contains("-> Replying back on the tunnel it arrived on"));
        String direct = FloodfillDatabaseLookupMessageHandler.acceptedLookupLine(
            "LeaseSet", PEER, KEY, 8, null);
        assertTrue(direct, direct.startsWith("Accepted direct LeaseSet lookup -> Replying straight to the peer"));
        assertFalse(direct, direct.contains("Reply tunnel"));
    }

    /**
     * <p>One arrow, pointing at the outcome, with the values on a continuation
     * line under the house separator - and no trailing separator when there is
     * no tunnel.
     */
    @Test
    public void theArrowPointsAtTheOutcomeAndTheValuesFollow() {
        String[] lines = {FloodfillDatabaseLookupMessageHandler.acceptedLookupLine("LeaseSet", PEER, KEY, 8,
                                                                                  new TunnelId(7L)),
                          FloodfillDatabaseLookupMessageHandler.acceptedLookupLine("RouterInfo", PEER, KEY, 6, null)};
        for (String line : lines) {
            String[] parts = line.split("\n");
            assertEquals(line, 2, parts.length);
            assertEquals(line, 1, parts[0].split("->", -1).length - 1);
            assertTrue(parts[1], parts[1].startsWith("* "));
            assertFalse(line, line.endsWith(" "));
            assertFalse(line, line.endsWith("*"));
        }
    }

    /**
     * <p>Neither emitted line runs past the log budget.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String line = FloodfillDatabaseLookupMessageHandler.acceptedLookupLine(
            "Exploratory", PEER, KEY, 8, new TunnelId(TunnelId.MAX_ID_VALUE));
        for (String part : line.split("\n")) {
            assertTrue(part + " (" + part.length() + ")", part.length() <= 100);
        }
    }
}
