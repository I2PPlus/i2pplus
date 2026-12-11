package net.i2p.router.tunnel.pool;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Tests for per-hop expiry attribution.
 *
 * <p>The failure these guard against is silent misattribution in both directions:
 * counting a hop that cannot explain the expiry (this router, a hop that was never
 * assigned, a hop the request was never sent to), and refusing a hop that can. The
 * second half matters as much as the first — an inbound build is dispatched to its
 * remote gateway at Hop0, and a position filter that skipped Hop0 left the majority
 * of this router's builds unattributed while charging its middle hops instead.
 *
 * @since 0.9.71+
 */
public class BuildHopAttributionTest {

    /**
     * <p>Hop0 is this router only for an outbound build. For an inbound one it is the
     * remote gateway we asked, so the classification, not the index, decides.
     */
    @Test
    public void hop0IsAPeerFailureWhenItHeldTheSilentGateway() {
        assertTrue(BuildHopAttribution.isPeerFailure(0, BuildExecutor.HOP_ESTABLISHED_SILENT));
        assertTrue(BuildHopAttribution.isPeerFailure(0, BuildExecutor.HOP_UNREACHABLE));
    }

    @Test
    public void selfExpectedIsNotAFailure() {
        // Reached when the gateway is us (length-1 builds); expected, not a fault.
        assertFalse(BuildHopAttribution.isPeerFailure(1, BuildExecutor.HOP_SELF_EXPECTED));
    }

    @Test
    public void neverAssignedIsNotAFailure() {
        assertFalse(BuildHopAttribution.isPeerFailure(2, BuildExecutor.HOP_NEVER_ASSIGNED));
    }

    @Test
    public void establishedSilentIsAPeerFailure() {
        assertTrue(BuildHopAttribution.isPeerFailure(1, BuildExecutor.HOP_ESTABLISHED_SILENT));
    }

    @Test
    public void unreachableIsAPeerFailure() {
        assertTrue(BuildHopAttribution.isPeerFailure(1, BuildExecutor.HOP_UNREACHABLE));
        assertTrue(BuildHopAttribution.isPeerFailure(3, BuildExecutor.HOP_REACHABLE));
    }

    @Test
    public void nullClassificationIsSafe() {
        assertFalse(BuildHopAttribution.isPeerFailure(1, null));
        assertFalse(BuildHopAttribution.isPeerFailure(0, null));
        assertEquals("", BuildHopAttribution.normalise(null));
    }

    @Test
    public void statNameHasNoSpacesOrCommas() {
        // "established, silent" must still yield a registerable stat name.
        String name = BuildHopAttribution.statName(1, BuildExecutor.HOP_ESTABLISHED_SILENT);
        assertEquals("tunnel.buildExpired.Hop1.establishedsilent", name);
        assertFalse("stat names cannot contain spaces", name.contains(" "));
        assertFalse("stat names cannot contain commas", name.contains(","));
    }

    @Test
    public void statNameIsUniquePerPositionAndClassification() {
        String hop1 = BuildHopAttribution.statName(1, BuildExecutor.HOP_ESTABLISHED_SILENT);
        String hop2 = BuildHopAttribution.statName(2, BuildExecutor.HOP_ESTABLISHED_SILENT);
        String unreach = BuildHopAttribution.statName(1, BuildExecutor.HOP_UNREACHABLE);
        assertNotEquals("positions must not collide", hop1, hop2);
        assertNotEquals("classifications must not collide", hop1, unreach);
    }

    @Test
    public void establishedSilentIsDistinguishedFromUnreachable() {
        // The two warrant opposite responses; conflating them hides the distinction
        // the whole measurement exists to draw.
        assertTrue(BuildHopAttribution.isEstablishedSilent(BuildExecutor.HOP_ESTABLISHED_SILENT));
        assertFalse(BuildHopAttribution.isEstablishedSilent(BuildExecutor.HOP_UNREACHABLE));
        assertFalse(BuildHopAttribution.isEstablishedSilent(BuildExecutor.HOP_REACHABLE));
    }

    @Test
    public void normaliseLowerCases() {
        assertEquals("this router (expected)",
                     BuildHopAttribution.normalise(BuildExecutor.HOP_SELF_EXPECTED));
        assertEquals("established, silent",
                     BuildHopAttribution.normalise(BuildExecutor.HOP_ESTABLISHED_SILENT));
    }

    /**
     * <p>Every classification the generator can emit must yield a legal stat name.
     *
     * <p>addRateData drops unregistered names silently, so a classification the
     * registration set forgot would record nothing with no error at all -- which
     * is exactly what happened before the set existed.
     */
    @Test
    public void everyRegisteredClassificationYieldsALegalStatName() {
        for (String c : BuildHopAttribution.registeredClassifications()) {
            String name = BuildHopAttribution.statName(1, c);
            assertFalse("no spaces: " + name, name.contains(" "));
            assertFalse("no commas: " + name, name.contains(","));
            assertTrue("starts with tunnel.: " + name, name.startsWith("tunnel."));
        }
    }

    /**
     * <p>A registered classification that {@code isPeerFailure} rejects would register
     * a stat that can never fire.
     */
    @Test
    public void everyRegisteredClassificationIsAPeerFailure() {
        for (String c : BuildHopAttribution.registeredClassifications()) {
            assertTrue("registered but never counted: " + c,
                BuildHopAttribution.isPeerFailure(1, c));
        }
    }

    /**
     * <p>A hop the request was never sent to explains nothing about this build, whatever
     * its connection state, so it must not be counted as a peer failure.
     */
    @Test
    public void hopNeverContactedIsNotAPeerFailure() {
        assertFalse(BuildHopAttribution.isPeerFailure(2, BuildExecutor.HOP_NOT_CONTACTED));
    }

    /**
     * <p>Our own placement at a non-gateway index is a selection fault, not a peer
     * failure, and belongs in the log report rather than in a peer stat.
     */
    @Test
    public void ourOwnPlacementIsNeverAPeerFailure() {
        assertFalse(BuildHopAttribution.isPeerFailure(1, BuildExecutor.HOP_SELF_UNEXPECTED));
        assertFalse(BuildHopAttribution.isPeerFailure(2, BuildExecutor.HOP_SELF_UNEXPECTED));
    }

    /**
     * <p>Both positions a build is ever dispatched to must be registered: Hop0 is the
     * contacted gateway of an inbound build, Hop1 the contacted next hop of an
     * outbound one. Registering only Hop1 left every inbound expiry unrecorded.
     */
    @Test
    public void registeredHopIndexesCoverBothDispatchPositions() {
        java.util.List<Integer> hops = java.util.Arrays
            .asList(BuildHopAttribution.registeredHopIndexes()[0],
                    BuildHopAttribution.registeredHopIndexes()[1]);
        assertTrue("Hop0 is the contacted hop of an inbound build", hops.contains(0));
        assertTrue("Hop1 is the contacted hop of an outbound build", hops.contains(1));
    }

    /**
     * <p>The registration set must cover every classification a remote hop can be
     * counted as, so no attributable state goes unrecorded. It must not register
     * the states {@code isPeerFailure} rejects, or it registers a stat that can
     * never fire.
     */
    @Test
    public void registrationCoversEveryCountedRemoteClassification() {
        java.util.List<String> reg = java.util.Arrays.asList(
            BuildHopAttribution.registeredClassifications());
        String[] remote = {
            BuildExecutor.HOP_ESTABLISHED_SILENT, BuildExecutor.HOP_REACHABLE,
            BuildExecutor.HOP_UNREACHABLE, BuildExecutor.HOP_HANDSHAKE_UNFINISHED
        };
        for (String c : remote) {
            assertTrue("classifyExpiredHop can return '" + c + "' but it is not registered",
                reg.contains(c));
        }
        for (String c : reg) {
            assertTrue("registered but never counted: " + c,
                       BuildHopAttribution.isPeerFailure(0, c));
        }
    }
}
