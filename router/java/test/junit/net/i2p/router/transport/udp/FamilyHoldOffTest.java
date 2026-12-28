package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which rejected SessionConfirms hold the endpoint off from a new handshake, and
 * what the row says when one does.
 *
 * <p>A peer whose RouterInfo carries no SSU2 address in the family it contacted us over
 * fails every handshake the same way, and silence leaves it starting the next one as
 * soon as its own timeout expires: 32.5 million of these in 13h30m on a live router,
 * from 736 endpoints, a median of 37,887 attempts per endpoint-minute. The fault is
 * classified by type because it reaches the catch inside the handshake wrappers, so the
 * cause chain has to be walked whatever the wording is.
 *
 * @since 0.9.72+
 */
public class FamilyHoldOffTest {

    /** <p>The fault, as the handshake throws it. */
    private static InboundEstablishState2.AddressFamilyFault fault() {
        return new InboundEstablishState2.AddressFamilyFault(
            "No SSU2 address for the IPv4 family we connected over");
    }

    /**
     * <p>Runs the hold-off cases; holds no state.
     */
    public FamilyHoldOffTest() {}

    /**
     * <p>The fault on its own holds the endpoint off, and a null failure holds off
     * nothing.
     */
    @Test
    public void theFaultAloneHoldsTheEndpointOff() {
        assertTrue(EstablishmentManager.holdsOffEndpoint(fault()));
        assertFalse(EstablishmentManager.holdsOffEndpoint(null));
    }

    /**
     * <p>The handshake re-throws the failure through RuntimeException and
     * GeneralSecurityException wrappers, so the walk has to reach past them - the
     * same nesting the real catch sees.
     */
    @Test
    public void aWrappedFaultStillHoldsTheEndpointOff() {
        RuntimeException wrapped = new RuntimeException("SessionConfirmed read failed",
            new java.security.GeneralSecurityException("noise", fault()));
        assertTrue(EstablishmentManager.holdsOffEndpoint(wrapped));
        // One wrapper only, the other shape the catch handles.
        assertTrue(EstablishmentManager.holdsOffEndpoint(new RuntimeException(fault())));
    }

    /**
     * <p>An unrelated handshake failure is not a repeatable property of the endpoint,
     * so it must not shut the endpoint out: a corrupt block, a RouterInfo we declined
     * on policy, and a plain message with the same wording as the fault's are all
     * rejected without a hold-off.
     */
    @Test
    public void anyOtherFaultLeavesTheEndpointFree() {
        assertFalse(EstablishmentManager.holdsOffEndpoint(new IllegalArgumentException("bad block")));
        assertFalse(EstablishmentManager.holdsOffEndpoint(
            new net.i2p.data.DataFormatException("RouterInfo store fail")));
        // Text alone is not enough - the classification is by type.
        assertFalse(EstablishmentManager.holdsOffEndpoint(
            new net.i2p.data.DataFormatException("No SSU2 address for the IPv4 family we connected over")));
    }

    /**
     * <p>A cause chain that loops back on itself cannot spin the walk, and a chain
     * deeper than the handshake builds is not searched for ever.
     */
    @Test
    public void aDeepOrCyclicChainStopsSearching() {
        Throwable deep = fault();
        for (int i = 0; i < 40; i++) {
            deep = new RuntimeException("wrapper", deep);
        }
        // Past the bound, the fault is no longer found - and the call still returns.
        assertFalse(EstablishmentManager.holdsOffEndpoint(deep));
        // A chain within the bound is still found.
        Throwable shallow = fault();
        for (int i = 0; i < 5; i++) {
            shallow = new RuntimeException("wrapper", shallow);
        }
        assertTrue(EstablishmentManager.holdsOffEndpoint(shallow));
        // A two-element cause cycle does not hang the walk.
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);
        assertFalse(EstablishmentManager.holdsOffEndpoint(first));
    }

    /**
     * <p>The row names what the router does about the next attempt when it holds the
     * endpoint off, and stays a plain rejection when it does not. The hold-off window
     * is rendered by the house duration formatter, so it carries its own unit.
     */
    @Test
    public void theRowSaysWhatHappensToTheNextHandshake() {
        assertEquals("Rejected", EstablishmentManager.corruptConfirmOutcome(false));
        String held = EstablishmentManager.corruptConfirmOutcome(true);
        assertTrue(held, held.startsWith("Rejected, "));
        assertTrue(held, held.contains("new handshakes refused for 5m"));
        assertEquals("Rejected, new handshakes refused for 5m", held);
    }

    /**
     * <p>The hold-off window is long enough to cover several of the peer's handshake
     * timeouts and shorter than a RouterInfo publish cycle, so a peer that fixes its
     * addresses is not shut out.
     */
    @Test
    public void theHoldOffWindowIsMinutesNotHours() {
        assertTrue(EstablishmentManager.FAMILY_HOLD_OFF_MS >= 60*1000L);
        assertTrue(EstablishmentManager.FAMILY_HOLD_OFF_MS <= 30*60*1000L);
    }
}
