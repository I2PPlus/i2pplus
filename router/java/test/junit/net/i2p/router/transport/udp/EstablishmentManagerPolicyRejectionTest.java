package net.i2p.router.transport.udp;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Tests classification of local NetDb capability-policy rejection separately
 * from corrupt SessionConfirmed traffic.
 */
public class EstablishmentManagerPolicyRejectionTest {

    @Test
    public void directLUArrowFormIsPolicyRejection() {
        RuntimeException failure = new RuntimeException(
            "Invalid NetDbStore attempt -> LU Router");
        assertTrue(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void directLUHyphenFormIsPolicyRejection() {
        RuntimeException failure = new RuntimeException(
            "Invalid NetDbStore attempt - LU Router");
        assertTrue(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void wrappedXGArrowFormIsPolicyRejection() {
        IllegalArgumentException cause = new IllegalArgumentException(
            "Invalid NetDbStore attempt -> XG Router");
        RuntimeException failure = new RuntimeException(
            "RouterInfo store fail", cause);

        assertTrue(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void wrappedXGHyphenFormIsPolicyRejection() {
        IllegalArgumentException cause = new IllegalArgumentException(
            "Invalid NetDbStore attempt - XG Router");
        RuntimeException failure = new RuntimeException(
            "RouterInfo store fail", cause);

        assertTrue(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void deeplyWrappedLURejectionIsRecognized() {
        IllegalArgumentException cause = new IllegalArgumentException(
            "Invalid NetDbStore attempt - LU Router");
        RuntimeException middle = new RuntimeException(
            "RouterInfo store fail", cause);
        RuntimeException failure = new RuntimeException(
            "IES2 Payload Error", middle);

        assertTrue(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void unrelatedStoreRejectionIsNotPolicyRejection() {
        RuntimeException failure = new RuntimeException(
            "Invalid NetDbStore attempt -> Invalid publication date");

        assertFalse(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void capabilityReasonWithoutStoreWrapperIsNotPolicyRejection() {
        RuntimeException failure = new RuntimeException("LU Router");

        assertFalse(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void genericRouterInfoStoreFailureIsNotPolicyRejection() {
        IllegalArgumentException cause = new IllegalArgumentException(
            "RouterInfo expired");
        RuntimeException failure = new RuntimeException(
            "RouterInfo store fail", cause);

        assertFalse(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void nullMessageIsNotPolicyRejection() {
        RuntimeException failure = new RuntimeException((String) null);

        assertFalse(EstablishmentManager.isCapabilityPolicyRejection(failure));
    }

    @Test
    public void nullThrowableIsNotPolicyRejection() {
        assertFalse(EstablishmentManager.isCapabilityPolicyRejection(null));
    }
}
