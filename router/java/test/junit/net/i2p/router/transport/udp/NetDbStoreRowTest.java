package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the row says when the netdb refuses to store a RouterInfo a peer sent us.
 *
 * <p>The rejection message is built inside the netdb for the netdb's own rows, and
 * pasted onto this one it repeated the finding: the wrapper said the store was invalid,
 * which the row's subject already said, and most reasons led with
 * "&lt;caps&gt; Router [id] -> finding", so one line named the same router twice and carried
 * two arrows, the second burying the finding behind the first. Measured over 13h30m on
 * a live router: 690 such rows, 220 of them naming one router twice.
 *
 * @since 0.9.72+
 */
public class NetDbStoreRowTest {

    /** <p>The router the row names, as the row renders it. */
    private static final String ID = "pKLJOe";

    /** <p>Every row opens with its own subject; the finding is what follows. */
    private static final String HEAD = "Failed NetDBStore of RouterInfo [" + ID + "] -> ";

    /**
     * <p>Runs the row cases; holds no state.
     */
    public NetDbStoreRowTest() {}

    /**
     * <p>The netdb's "Invalid NetDbStore attempt" wrapper is dropped: the subject of
     * this row already says the store failed, so the wrapper spends the line saying it
     * twice.
     */
    @Test
    public void theStoreWrapperIsNotRepeated() {
        String msg = "Invalid NetDbStore attempt - Router is banlisted";
        assertEquals(HEAD + "Router is banlisted", PeerState2.netDbStoreRow(ID, msg));
        // The other wrapper form the netdb throws from the store path.
        String other = "Invalid NetDbStore attempt -> Invalid NTCP address";
        assertEquals(HEAD + "Invalid NTCP address", PeerState2.netDbStoreRow(ID, other));
    }

    /**
     * <p>A reason that leads with the router it is about is collapsed: the row names
     * the router once, keeps one arrow, and keeps the capability letters as a segment
     * so the policy class stays greppable.
     */
    @Test
    public void aReasonNamingTheSameRouterTwiceIsCollapsed() {
        String msg = "Invalid NetDbStore attempt - PU Router [" + ID + "] -> " +
                     "Too old (0.9.59) - banned until restart";
        String row = PeerState2.netDbStoreRow(ID, msg);
        assertEquals(HEAD + "Too old (0.9.59) - banned until restart * Caps: PU", row);
        // One arrow only, and the hash only once - the two defects the collapse removes.
        assertEquals(1, row.split(" -> ").length - 1);
        assertEquals(1, row.split("\\[" + ID + "\\]", -1).length - 1);
    }

    /**
     * <p>A router with no capability letters still loses its duplicate name and arrow,
     * and gains no empty capability segment.
     */
    @Test
    public void aRouterWithNoCapabilityLettersGainsNoEmptySegment() {
        String msg = "Invalid NetDbStore attempt -  Router [" + ID + "] -> " +
                     "Published 3h in the future";
        String row = PeerState2.netDbStoreRow(ID, msg);
        assertEquals(HEAD + "Published 3h in the future", row);
        assertFalse(row, row.contains("Caps"));
    }

    /**
     * <p>The two bare capability class names name a check, not a finding, so they are
     * replaced with the words the ban row for the same rule already uses.
     */
    @Test
    public void aCapabilityClassNameBecomesWhatThatRuleFound() {
        String lu = PeerState2.netDbStoreRow(ID, "Invalid NetDbStore attempt - LU Router");
        assertEquals(HEAD + "Low bandwidth tier and unreachable * Caps: LU", lu);
        String xg = PeerState2.netDbStoreRow(ID, "Invalid NetDbStore attempt - XG Router");
        assertEquals(HEAD + "Unlimited bandwidth, no tunnels * Caps: XG", xg);
    }

    /**
     * <p>A reason about some other object is left alone: a family failure names a
     * different hash, and a wire fault names no hash at all, so neither is a repeat of
     * this row's subject.
     */
    @Test
    public void aReasonAboutSomethingElseIsLeftAlone() {
        String key = "Invalid NetDbStore attempt - Key does not match routerInfo.identity";
        String want = HEAD + "Key does not match routerInfo.identity";
        assertEquals(want, PeerState2.netDbStoreRow(ID, key));
        String fam = "Invalid NetDbStore attempt - BAD Family BAD_KEY otherHash";
        String row = PeerState2.netDbStoreRow(ID, fam);
        assertTrue(row, row.endsWith("BAD Family BAD_KEY otherHash"));
    }

    /**
     * <p>A null message still yields a row, and a message without the wrapper is used
     * as it stands.
     */
    @Test
    public void aMissingOrUnwrappedMessageStillYieldsARow() {
        assertEquals(HEAD + "Unknown", PeerState2.netDbStoreRow(ID, null));
        String bare = "Router is banlisted";
        assertEquals(HEAD + bare, PeerState2.netDbStoreRow(ID, bare));
    }

    /**
     * <p>No emitted row may end on a dangling arrow or carry a second one, whatever the
     * reason text - the spine is one arrow pointing at the finding.
     */
    @Test
    public void noReasonLeavesTheRowWithTwoArrows() {
        String[] reasons = {
            "Invalid NetDbStore attempt - Router is banlisted",
            "Invalid NetDbStore attempt - " + ID + " Router [" + ID + "] -> " +
                "Slow and published over 1h ago",
            "Invalid NetDbStore attempt - LU Router",
            "Invalid NetDbStore attempt - XG Router",
            "Invalid NetDbStore attempt - Country blocked",
            null
        };
        for (String r : reasons) {
            String row = PeerState2.netDbStoreRow(ID, r);
            assertTrue(row, row.split(" -> ").length - 1 <= 1);
            assertFalse(row, row.endsWith("->"));
        }
    }
}
