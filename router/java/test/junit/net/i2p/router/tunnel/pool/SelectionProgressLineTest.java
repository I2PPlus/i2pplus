package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>How the peer selection passes describe themselves as they run.
 *
 * <p>One pass per hop role is logged at info, and the role names were written by
 * hand at each site: {@code InboundGateway} and {@code OutboundEndpoint} as
 * camel-cased compounds, {@code the closest Inbound} with the noun cut short,
 * {@code (hidden)} in a parenthetical, {@code fast/non-failing} with a slash, and
 * {@code Selecting first hop for Inbound...} ending in an ellipsis - which was
 * also a second record for a pass the role line had already announced, 549 of
 * them in eleven minutes beside the 549 role lines they duplicated.
 *
 * @since 0.9.72+
 */
public class SelectionProgressLineTest {

    /**
     * <p>Runs the cases. The line builder is static and takes the role, the
     * preference and the exclusion set directly, so no selector or pool is needed.
     */
    public SelectionProgressLineTest() {
    }

    /** <p>The role and preference pairs the selection passes use, as the call sites name them. */
    private static final String[][] PASSES = {
        {"the inbound gateway", null},
        {"the outbound gateway", null},
        {"the outbound gateway", "the peer closest to us"},
        {"the closest hop of an inbound tunnel", "a fast peer"},
        {"the outbound endpoint", "a fast peer"},
        {"the hidden inbound tunnel's closest hop", "a fast, non-failing peer"},
        {"the hidden outbound tunnel's endpoint", "a non-failing peer"},
        {"the middle hops of a client tunnel", null},
    };

    /** <p>A peer hash with predictable bytes. */
    private static Hash peerHash(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i + b);}
        return new Hash(data);
    }

    /**
     * <p>Every pass names its hop role in words: no camel-cased compound, no noun cut
     * short, no parenthetical, no slash, and no ellipsis standing in for the rest
     * of the sentence.
     */
    @Test
    public void everyPassNamesItsRoleInWords() {
        for (String[] pass : PASSES) {
            String s = ClientPeerSelector.selectingLine(pass[0], pass[1], Collections.<Hash>emptySet());
            String first = s.split("\n")[0];
            assertFalse("camel-case compound: " + first, first.matches(".*[a-z][A-Z].*"));
            assertFalse("ellipsis: " + first, first.contains("..."));
            assertFalse("parenthetical: " + first, first.contains("(") || first.contains(")"));
            assertFalse("slash jargon: " + first, first.contains("/"));
            assertTrue(first, first.startsWith("Selecting " + pass[0]));
        }
    }

    /**
     * <p>A pass that prefers something says so in prose; a pass that does not carries
     * no dangling comma where the preference would have been.
     */
    @Test
    public void thePreferenceIsStatedOrAbsent() {
        String with = ClientPeerSelector.selectingLine("the outbound endpoint", "a fast peer",
                                                       Collections.<Hash>emptySet());
        assertTrue(with, with.startsWith("Selecting the outbound endpoint, preferring a fast peer"));
        String without = ClientPeerSelector.selectingLine("the inbound gateway", null,
                                                          Collections.<Hash>emptySet());
        assertEquals("Selecting the inbound gateway", without.split("\n")[0]);
        assertFalse(without, without.contains(", preferring"));
        assertFalse("dangling comma: " + without.split("\n")[0], without.split("\n")[0].endsWith(","));
    }

    /**
     * <p>The exclusions are a breakdown of the pass, so they go below it on the
     * formatter's own lines rather than on the subject line - and an empty set
     * still reports the count instead of ending the line on a colon.
     */
    @Test
    public void theExclusionsRideOnContinuationLines() {
        Set<Hash> peers = new HashSet<>();
        peers.add(peerHash(1));
        peers.add(peerHash(2));
        String s = ClientPeerSelector.selectingLine("the inbound gateway", null, peers);
        String[] parts = s.split("\n");
        assertEquals("Selecting the inbound gateway", parts[0]);
        assertTrue(parts[1], parts[1].startsWith("* Excluding (2):"));
        assertEquals("both peers named as hashes", 2, s.chars().filter(c -> c == '[').count());
        String empty = ClientPeerSelector.selectingLine("the inbound gateway", null,
                                                        Collections.<Hash>emptySet());
        assertTrue(empty, empty.endsWith("\n* Excluding 0 peers"));
    }

    /**
     * <p>The subject line of every pass fits the log budget, so the record stays
     * readable at a glance and the exclusion breakdown starts on its own line.
     */
    @Test
    public void theSubjectLineFitsTheBudget() {
        for (String[] pass : PASSES) {
            String s = ClientPeerSelector.selectingLine(pass[0], pass[1], Collections.<Hash>emptySet());
            String first = s.split("\n")[0];
            assertTrue(first + " (" + first.length() + ')', first.length() <= 90);
        }
    }

    /**
     * <p>The two outbound-gateway passes differ only by the closest-hop preference, so
     * the role must stay identical - a reader grepping one finds both.
     */
    @Test
    public void theSameRoleReadsTheSameInBothPasses() {
        String plain = ClientPeerSelector.selectingLine("the outbound gateway", null,
                                                        Collections.<Hash>emptySet());
        String closest = ClientPeerSelector.selectingLine("the outbound gateway", "the peer closest to us",
                                                          Collections.<Hash>emptySet());
        assertTrue(closest, closest.split("\n")[0].startsWith(plain.split("\n")[0]));
    }
}
