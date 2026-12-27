package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * <p>Which RouterInfo store rejections are the peer's fault and which are ours.
 *
 * <p>One catch block in the SSU2 establishment manager decides whether to charge
 * a peer a bad packet for a RouterInfo the netdb refused, and it can only decide
 * from what the store threw. The store used to raise one unchecked type for
 * every reason, so the caller had no way to tell "this router's policy declines
 * that capability mix" from "that RouterInfo signature does not verify". A live
 * router charged 54,511 strikes for rejections of the first kind.
 *
 * <p>The store now raises {@link RouterInfoPolicyException} for its own policy,
 * and the plain exception for a defect in the entry as sent. These cases pin the
 * line between the two, and that the new type is still an IllegalArgumentException
 * so every existing caller keeps catching it.
 *
 * @since 0.9.72+
 */
public class RouterInfoStoreReasonTest {

    /** <p>Holds no state; each case names one reason string. */
    public RouterInfoStoreReasonTest() {}

    /**
     * <p>The four reasons {@code validate(Hash, RouterInfo)} raises about the entry
     * itself. This list is the complete set, and it is what keeps a peer that
     * sent us a bad signature from going unstruck.
     */
    @Test
    public void entryDefectsAreWireFaults() {
        String[] defects = {
            "Key does not match routerInfo.identity",
            "Invalid RouterInfo signature",
            "Not in our network",
            "BAD Family INVALID_SIG abc123",
        };
        for (String defect : defects) {
            assertTrue("wire fault not recognized: " + defect,
                       KademliaNetworkDatabaseFacade.isWireFault(defect));
        }
    }

    /**
     * <p>The reasons {@code validate(RouterInfo)} returns are all decisions this
     * router makes about an entry that verified, whatever wording they carry -
     * including the ones prefixed with the peer's own capability letters, which
     * is why no text allowlist upstream ever covered them all.
     */
    @Test
    public void policyReasonsAreNotWireFaults() {
        String[] policy = {
            "Router is banlisted", "XG Router", "LU Router", "Country blocked",
            "Invalid NTCP address", "Null RouterInfo hash",
            "PU Router [abc123] -> Slow and published over 1h ago",
            "XfU Router [abc123] -> Unreachable and published over 54m ago",
            "OU Router [abc123] -> SSU Introducers and published over 54m ago",
            "NU Router [abc123] -> Published 3h ago",
            "XU Router [abc123]\n* Unreachable on any transport * Published over 15m ago",
            "Router [abc123] -> Published 2h in the future",
            "Router [abc123] -> Too old (0.9.29) - banned until restart",
        };
        for (String reason : policy) {
            assertFalse("policy read as a wire fault: " + reason,
                        KademliaNetworkDatabaseFacade.isWireFault(reason));
        }
    }

    /**
     * <p>The stale-RouterInfo reasons are recognized as stale, in both the arrow form
     * and the bulleted form the short-expiration check writes, so the store and search
     * callers keep them out of the peer's bad-reply count. An entry refused for any
     * other policy reason is not stale and does count against the peer.
     */
    @Test
    public void staleRouterInfoReasonsAreRecognized() {
        String[] stale = {
            "PU Router [abc123] -> Slow and published over 1h ago",
            "XfU Router [abc123] -> Unreachable and published over 54m ago",
            "OU Router [abc123] -> SSU Introducers and published over 54m ago",
            "XU Router [abc123]\n* SSU only without Introducers * Published over 15m ago",
            "XU Router [abc123]\n* Unreachable on any transport * Published over 15m ago",
        };
        for (String reason : stale) {
            assertTrue("stale entry not recognized: " + reason,
                       KademliaNetworkDatabaseFacade.isStaleRouterInfo(reason));
        }
        assertFalse("a future-dated entry read as stale",
                    KademliaNetworkDatabaseFacade.isStaleRouterInfo(
                        "NU Router [abc123] -> Published 3h ago"));
        String wireFault = "Invalid RouterInfo signature";
        assertFalse("a wire fault read as stale",
                    KademliaNetworkDatabaseFacade.isStaleRouterInfo(wireFault));
        assertFalse(KademliaNetworkDatabaseFacade.isStaleRouterInfo(null));
        assertFalse(KademliaNetworkDatabaseFacade.isStaleRouterInfo(""));
    }

    /**
     * <p>A reason added to {@code validate()} reads as policy, which is the
     * direction that cannot get an innocent peer banned.
     */
    @Test
    public void unknownReasonDefaultsToPolicy() {
        assertFalse(KademliaNetworkDatabaseFacade.isWireFault("Something nobody has written yet"));
        assertFalse(KademliaNetworkDatabaseFacade.isWireFault(""));
    }

    /**
     * <p>"BAD Family" carries the family result and the router hash after it, so it
     * is matched by prefix - and only that exact prefix, not any reason that
     * merely mentions a family.
     */
    @Test
    public void badFamilyIsMatchedByItsPrefixOnly() {
        assertTrue(KademliaNetworkDatabaseFacade.isWireFault("BAD Family NO_SIG abcdef"));
        assertFalse(KademliaNetworkDatabaseFacade.isWireFault("Family member is stale"));
    }

    /**
     * <p>The new type is still an IllegalArgumentException, so every caller that
     * catches that - the SSU2 and NTCP handshake paths, PeerTestManager, the
     * netdb's own callers - keeps working unchanged.
     */
    @Test
    public void policyExceptionIsStillAnIllegalArgumentException() {
        try {
            throw new RouterInfoPolicyException("Invalid NetDbStore attempt - LU Router");
        } catch (IllegalArgumentException iae) {
            assertTrue(iae instanceof RouterInfoPolicyException);
        }
    }

    /**
     * <p>The message keeps the "Invalid NetDbStore attempt - " wrapper. Three log
     * renderers strip that prefix to print the bare cause, and the console
     * linkifier reads the {@code Router [id]} it leaves behind.
     */
    @Test
    public void policyExceptionKeepsTheWrapper() {
        RouterInfoPolicyException e =
                new RouterInfoPolicyException("Invalid NetDbStore attempt - LU Router");
        assertTrue(e.getMessage().startsWith("Invalid NetDbStore attempt - "));
        try {
            throw e;
        } catch (IllegalArgumentException iae) {
            // what the transport log lines print
            String cause = KademliaNetworkDatabaseFacade.stripStoreWrapper(iae.getMessage());
            if (!"LU Router".equals(cause)) {
                fail("wrapper no longer strips to the bare cause, got: " + cause);
            }
        }
    }

    /** <p>A policy rejection can carry the failure that made the entry unacceptable. */
    @Test
    public void policyExceptionCarriesACause() {
        Exception inner = new IllegalStateException("signature type unavailable");
        RouterInfoPolicyException e =
                new RouterInfoPolicyException("Invalid NetDbStore attempt - X", inner);
        assertSame(inner, e.getCause());
    }
}
