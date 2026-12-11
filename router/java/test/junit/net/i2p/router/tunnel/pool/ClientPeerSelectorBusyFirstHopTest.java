package net.i2p.router.tunnel.pool;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import net.i2p.data.Hash;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The first-hop busy guard in {@link ClientPeerSelector#isBusyFirstHop}.
 *
 * <p>The executor will not dispatch two build requests onto one first hop, so
 * it asks the pool for the same tunnel behind a different gateway. Until the
 * exclusion reached the candidate ladder, that request was answered by
 * re-rolling the whole selection and testing the result, which handed the same
 * peer back 804 times in a 12-minute window against 2,184 that differed - each
 * repeat costs a full selection pass and ends with the build dropped.
 *
 * @since 0.9.72+
 */
public class ClientPeerSelectorBusyFirstHopTest {

    /**
     * <p>Runs the checks on the guard that keeps a peer already carrying a build
     * out of gateway selection.
     */
    public ClientPeerSelectorBusyFirstHopTest() {
    }

    /**
     * <p>A distinct, well-formed Hash per index; the content is never inspected.
     *
     * @param i index identifying the peer, written into the last four bytes so
     *          each index gives a different key
     * @return a 32-byte Hash whose other bytes are zero
     */
    private static Hash peer(int i) {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(32);
        buf.position(24);
        buf.putInt(i);
        return Hash.create(buf.array());
    }

    /** <p>Nothing was reported busy, so every candidate stays eligible. */
    @Test
    public void nullBusySetRejectsNobody() {
        assertFalse(ClientPeerSelector.isBusyFirstHop(null, peer(1)));
    }

    /** <p>An empty set is the same answer, reached without a lookup. */
    @Test
    public void emptyBusySetRejectsNobody() {
        Set<Hash> none = Collections.emptySet();
        assertFalse(ClientPeerSelector.isBusyFirstHop(none, peer(1)));
    }

    /**
     * <p>The peer the executor is building to is the one peer that is rejected.
     */
    @Test
    public void busyPeerIsRejected() {
        Set<Hash> busy = new HashSet<>(2);
        busy.add(peer(7));
        assertTrue(ClientPeerSelector.isBusyFirstHop(busy, peer(7)));
    }

    /**
     * <p>The guard is about the first hop, not the peer: a peer busy as a gateway
     * is still eligible for a middle slot, so only the reported peer is
     * rejected and its neighbours are untouched.
     */
    @Test
    public void onlyTheReportedPeerIsRejected() {
        Set<Hash> busy = new HashSet<>(2);
        busy.add(peer(7));
        assertFalse(ClientPeerSelector.isBusyFirstHop(busy, peer(8)));
        assertFalse(ClientPeerSelector.isBusyFirstHop(busy, peer(0)));
    }
}
