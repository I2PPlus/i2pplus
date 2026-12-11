package net.i2p.router.transport.udp;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.security.GeneralSecurityException;

import org.junit.Test;

import net.i2p.router.networkdb.kademlia.RouterInfoPolicyException;

/**
 * <p>Telling a netdb policy rejection apart from a malformed SessionConfirmed.
 *
 * <p>Both arrive at the same catch, and the catch charges the peer a bad packet
 * and logs it as corrupt. A live router held 54,511 suppressed rows behind that
 * catch, and half of the rows sampled across the ring were rejections the netdb
 * made about well-formed RouterInfos: LU Router 127 times, PU Router 33, OUG 20,
 * XfU 13, OU 8, XU 6, then PUG, XG and NU once each. None of those is something
 * the peer did, and each one was striking the peer's address toward a blocklist
 * ban.
 *
 * <p>The classification is by exception type, not by message text, because the
 * reasons are built in eight places in the netdb and most are prefixed with the
 * peer's own capability letters. An allowlist naming two of the nine reasons
 * seen behind that catch left 39% of the events still striking.
 *
 * @since 0.9.72+
 */
public class PolicyRejectClassificationTest {

    /** <p>Holds no state; each case builds its own exception chain. */
    public PolicyRejectClassificationTest() {}

    /**
     * <p>The chain a store rejection actually travels: the netdb throws it, gotRI()
     * wraps it in an RIException, processPayload() wraps that in a
     * GeneralSecurityException after sending the termination, and the inbound
     * state wraps that in the RuntimeException this catch sees.
     *
     * @param reason the reason the netdb gave for declining the RouterInfo
     * @return the failure as the establishment manager receives it
     */
    private static RuntimeException asSeenByTheManager(String reason) {
        RouterInfoPolicyException store =
                new RouterInfoPolicyException("Invalid NetDbStore attempt - " + reason);
        InboundEstablishState2.RIException rie =
                new InboundEstablishState2.RIException("RouterInfo store fail", 5, store);
        GeneralSecurityException gse = new GeneralSecurityException("IES2 Payload Error", rie);
        return new RuntimeException(gse);
    }

    /** <p>A rejection the netdb raises directly is recognised. */
    @Test
    public void directPolicyRejectionIsRecognized() {
        assertTrue(EstablishmentManager.isLocalPolicyReject(
                new RouterInfoPolicyException("Invalid NetDbStore attempt - LU Router")));
    }

    /**
     * <p>The real four-deep chain is recognised. The rejection is two wraps down
     * from the exception the catch holds, so a check that only looked at the
     * thrown type would miss every one of them.
     */
    @Test
    public void wrappedPolicyRejectionIsRecognized() {
        assertTrue(EstablishmentManager.isLocalPolicyReject(asSeenByTheManager("LU Router")));
    }

    /**
     * <p>Every reason seen in one router's log is covered, and the wider set the
     * netdb can return beside them. The nine behind the corrupt-confirm catch
     * were LU 127, PU 33, OUG 20, XfU 13, OU 8, XU 6, PUG, XG and NU; an
     * allowlist naming two of those covered 128 of the 211 events.
     */
    @Test
    public void everyReasonSeenInALiveLogIsCovered() {
        String[] reasons = {
            "Router is banlisted", "LU Router", "XG Router", "Country blocked", "Router is stale",
            "PUG Router", "PUE Router", "OfU Router", "OUE Router",
            "PU Router [abc123] -> Slow and published over 1h ago",
            "XfU Router [abc123] -> Unreachable and published over 54m ago",
            "XU Router [abc123] -> Published 3h ago",
            "NU Router [abc123] -> Published 2h ago",
            "XUE Router [abc123] -> Published 4h ago",
            "XRD Router [abc123] -> Published 1h ago",
            "NUE Router [abc123] -> Published 5h ago",
            "OUG Router [abc123] -> No addresses and published over 54m ago",
            "OU Router [abc123] -> SSU Introducers and published over 54m ago",
        };
        for (String reason : reasons) {
            assertTrue("not covered: " + reason,
                       EstablishmentManager.isLocalPolicyReject(asSeenByTheManager(reason)));
        }
    }

    /**
     * <p>The same words in a plain IllegalArgumentException are not a policy
     * rejection. Matching text was the alternative, and it reads a defect the
     * netdb reported without the policy marker as if it were policy.
     */
    @Test
    public void messageTextAloneIsNotEnough() {
        assertFalse(EstablishmentManager.isLocalPolicyReject(
                new IllegalArgumentException("Invalid NetDbStore attempt - LU Router")));
    }

    /**
     * <p>A defect in the RouterInfo the peer sent - a signature that does not
     * verify - is still the peer's fault and still gets its strike.
     */
    @Test
    public void wireFaultIsNotAPolicyRejection() {
        assertFalse(EstablishmentManager.isLocalPolicyReject(new IllegalArgumentException(
                "Invalid NetDbStore attempt - Invalid RouterInfo signature")));
        assertFalse(EstablishmentManager.isLocalPolicyReject(
                new IllegalArgumentException("RouterInfo Hash collision")));
    }

    /** <p>A handshake failure with no netdb in it is not a policy rejection. */
    @Test
    public void ordinaryHandshakeFailureIsNotAPolicyRejection() {
        assertFalse(EstablishmentManager.isLocalPolicyReject(
                new IllegalStateException("BAD state for SessionConfirmed: IB_STATE_FAILED")));
        assertFalse(EstablishmentManager.isLocalPolicyReject(
                new RuntimeException(new GeneralSecurityException("Connection ID mismatch"))));
    }

    /** <p>No exception at all is not a policy rejection. */
    @Test
    public void nullIsNotAPolicyRejection() {
        assertFalse(EstablishmentManager.isLocalPolicyReject(null));
    }

    /**
     * <p>A Throwable is its own cause until one is set, so the walk must stop
     * instead of spinning. This one terminates, which is the whole assertion.
     */
    @Test
    public void selfCausedThrowableTerminates() {
        RuntimeException loop = new RuntimeException("loop") {
            @Override
            public synchronized Throwable getCause() {return this;}
        };
        assertFalse(EstablishmentManager.isLocalPolicyReject(loop));
    }

    /** <p>The rejection can sit under any number of wrappers. */
    @Test
    public void deeplyNestedPolicyRejectionIsRecognized() {
        Throwable t = new RouterInfoPolicyException("Invalid NetDbStore attempt - XG Router");
        for (int i = 0; i < 12; i++) {
            t = new RuntimeException("wrapper " + i, t);
        }
        assertTrue(EstablishmentManager.isLocalPolicyReject(t));
    }
}
