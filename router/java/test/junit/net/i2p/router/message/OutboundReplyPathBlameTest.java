package net.i2p.router.message;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collections;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.tunnel.pool.TunnelPool;

/**
 * <p>Which pool the rotation consults before it blames an outbound tunnel.
 *
 * <p>A stall mark says a destination stopped making progress. It does not say which
 * half of the path is sick: the request leaves on an outbound tunnel of the sending
 * pool, and the reply comes back on an inbound tunnel a peer picked from the LeaseSet
 * <b>we</b> published. When that set is materially short, moving the stream to another
 * outbound tunnel cannot repair the reply, and the rotation only reorders a stream that
 * may already be receiving data. Measured on a live router: 11 rotations of one
 * destination in the 52s of a fetch that ended in a 504, while that pool advertised
 * {@code Have 3 of 8, need 4}.
 *
 * <p>The lookup itself is the seam under test - the sending destination's hash, the
 * manager, and the pool's own verdict - because the rest of the decision is a
 * three-line gate.
 *
 * @since 0.9.72+
 */
public class OutboundReplyPathBlameTest {

    /**
     * <p>JUnit fixture object; every case builds its own mocks, so the instance
     * carries no state.
     */
    public OutboundReplyPathBlameTest() {
    }

    /** <p>A destination hash to look a pool up by. */
    private static final Hash LOCAL = hash(1);
    /** <p>A second destination hash, to pin that only the sender's pool is consulted. */
    private static final Hash OTHER = hash(2);

    /**
     * <p>A 32-byte hash whose first byte is {@code b32}, so two calls differ.
     *
     * @param b32 the byte written at index 0
     * @return a hash, never null
     */
    private static Hash hash(int b32) {
        byte[] data = new byte[32];
        data[0] = (byte) b32;
        return new Hash(data);
    }

    /**
     * <p>A manager whose inbound pool for {@link #LOCAL} reports the given verdict.
     *
     * @param shortSet whether that pool's published LeaseSet is materially short
     * @return a manager mock, never null
     */
    private static TunnelManagerFacade managerWithPool(boolean shortSet) {
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.isReplyPathShort()).thenReturn(shortSet);
        TunnelManagerFacade manager = mock(TunnelManagerFacade.class);
        when(manager.getInboundPool(LOCAL)).thenReturn(pool);
        return manager;
    }

    /**
     * <p>The case the fix exists for: the sending destination cannot be reached, so
     * the mark does not condemn the tunnel.
     */
    @Test
    public void shortInboundPoolHoldsTheBlame() {
        assertTrue(OutboundClientMessageOneShotJob.replyPathShort(managerWithPool(true), LOCAL));
    }

    /**
     * <p>A pool that filled its LeaseSet is a working reply path, so the mark keeps
     * its full force - the fix must not turn rotation off.
     */
    @Test
    public void fullLeaseSetStillBlames() {
        assertFalse(OutboundClientMessageOneShotJob.replyPathShort(managerWithPool(false), LOCAL));
    }

    /**
     * <p>No pool for this destination means nothing to consult: a destination with no
     * inbound tunnels of its own has no advertised set to be short, and the rotation
     * keeps the behaviour it had before.
     */
    @Test
    public void noPoolDoesNotHoldTheBlame() {
        TunnelManagerFacade manager = mock(TunnelManagerFacade.class);
        assertFalse(OutboundClientMessageOneShotJob.replyPathShort(manager, LOCAL));
    }

    /**
     * <p>The sending destination is unknown for a message with no source, and an
     * unknown source cannot be blamed on a pool.
     */
    @Test
    public void unknownSourceDoesNotHoldTheBlame() {
        assertFalse(OutboundClientMessageOneShotJob.replyPathShort(managerWithPool(true), null));
    }

    /**
     * <p>A router with no tunnel manager cannot answer the question, and a missing
     * answer must not suppress a rotation that may be correct.
     */
    @Test
    public void noManagerDoesNotHoldTheBlame() {
        assertFalse(OutboundClientMessageOneShotJob.replyPathShort(null, LOCAL));
    }

    /**
     * <p>Only the sender's pool is consulted by this step. The loopback case - the
     * destination is one this router hosts - is a separate lookup with the
     * destination's own hash, and pinning the split here keeps a short pool for an
     * unrelated destination from holding every send back.
     */
    @Test
    public void anotherDestinationIsNotConsulted() {
        TunnelManagerFacade manager = managerWithPool(true);
        when(manager.getInboundPool(OTHER)).thenReturn(null);
        assertFalse(OutboundClientMessageOneShotJob.replyPathShort(manager, OTHER));
    }

    /**
     * <p>The manager's pool map is read, not copied: the facade method that returns a
     * whole {@code Map} allocates per call, and this runs on the send path.
     */
    @Test
    public void lookupUsesTheDirectPoolAccessor() {
        TunnelManagerFacade manager = mock(TunnelManagerFacade.class);
        when(manager.getInboundPool(LOCAL)).thenReturn(null);
        when(manager.getInboundClientPools()).thenReturn(
                Collections.<Hash, TunnelPool>emptyMap());
        OutboundClientMessageOneShotJob.replyPathShort(manager, LOCAL);
        org.mockito.Mockito.verify(manager).getInboundPool(LOCAL);
        org.mockito.Mockito.verify(manager, org.mockito.Mockito.never()).getInboundClientPools();
    }
}
