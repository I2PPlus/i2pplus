package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.southernstorm.noise.protocol.HandshakeState;

import net.i2p.crypto.EncType;
import net.i2p.crypto.HKDF;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

/**
 * <p>The two handshake states a New Session Reply runs on are torn down once the
 * reply has been consumed.
 *
 * <p>Alice keeps the handshake state of a session she started so the reply can be
 * matched to it, and the reply itself is completed on a clone of that state. Both
 * hold the keys the New Session Reply tag set derives from, so leaving them alive
 * leaves a captured reply replayable against them. They were commented out because
 * destroying one wiped a sibling handshake's keys as well - the two shared the same
 * key arrays, since HandshakeState.clone() handed the clone the same DHState arrays
 * - and that aliasing is what the DHState clone fix removed.
 *
 * <p>Tearing them down must not take anything the promoted session runs on with it:
 * the established-session tag sets are derived from the reply's split keys and carry
 * no handshake state at all.
 *
 * @since 0.9.72+
 */
public class NSRStateDestroyTest {

    /** <p>Context the key manager, tag sets and HKDF are built on. */
    private static RouterContext _ctx;

    /** <p>Builds the context once for the class. */
    @BeforeClass
    public static void makeContext() {
        _ctx = RouterTestHelper.getContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /** <p>Runs the teardown cases; it holds no state. */
    public NSRStateDestroyTest() {}

    /**
     * <p>The reply destroys both states: the handshake state the session was waiting
     * on, and the clone that completed the reply.
     */
    @Test
    public void theReplyDestroysBothHandshakeStates() {
        RatchetSKM skm = newRatchetSKM();
        RatchetSKM.OutboundSession sess = aliceSession(skm);
        HandshakeState saved = sess.getHandshakeState();
        assertNotNull("an outbound session does not keep the state its reply is matched to", saved);
        HandshakeState reply = state((byte) 2);
        sess.updateSession(reply, null, new SplitKeys(reply, new HKDF(_ctx)));
        verify(saved).destroy();
        verify(reply).destroy();
    }

    /**
     * <p>The promoted session keeps a live inbound window of its own while both
     * handshake states are torn down: the established-session tag set is built from
     * the reply's split keys and carries no handshake state, so the teardown takes
     * nothing the session runs on. The window is at least the 24 tags the inbound
     * established-session set starts with.
     */
    @Test
    public void thePromotedSessionKeepsItsInboundWindow() {
        RatchetSKM skm = newRatchetSKM();
        RatchetSKM.OutboundSession sess = aliceSession(skm);
        long before = skm.getDebugStats()[0];
        assertTrue("the pending session registered no tags to be matched by", before > 0);
        HandshakeState reply = state((byte) 3);
        sess.updateSession(reply, null, new SplitKeys(reply, new HKDF(_ctx)));
        long after = skm.getDebugStats()[0];
        assertTrue("the promoted session registered no inbound tags: " + before + " -> " + after,
                   after >= before + 24);
        for (RatchetTagSet ts : sess.getTagSets()) {
            assertNull("a tag set of the promoted session still carries the handshake state",
                       ts.getHandshakeState());
        }
    }

    /**
     * <p>A pending session for a handshake we started, as Alice holds it while the
     * reply is out: the outbound branch keeps the handshake state so the reply can
     * be matched to it.
     *
     * @param skm the key manager that owns the session
     * @return the pending session, in the initiator role
     */
    private RatchetSKM.OutboundSession aliceSession(RatchetSKM skm) {
        byte[] keyBytes = new byte[32];
        for (int i = 0; i < 32; i++) {
            keyBytes[i] = (byte) i;
        }
        PublicKey target = new PublicKey(EncType.ECIES_X25519, keyBytes);
        return skm.new OutboundSession(target, null, new SessionKey(keyBytes), state((byte) 1), null);
    }

    /**
     * <p>A completed handshake state in the initiator role, with a chaining key built
     * from one byte so that each state in the test derives different split keys.
     *
     * @param b the byte the chaining key is built from
     * @return the mock state
     */
    private static HandshakeState state(byte b) {
        byte[] ck = new byte[32];
        ck[0] = b;
        HandshakeState state = mock(HandshakeState.class);
        when(state.getRole()).thenReturn(HandshakeState.INITIATOR);
        when(state.getChainingKey()).thenReturn(ck);
        return state;
    }

    /**
     * <p>A key manager with nothing registered in it yet.
     *
     * @return a fresh ratchet key manager
     */
    private static RatchetSKM newRatchetSKM() {
        return new RatchetSKM(_ctx, null, EncType.ECIES_X25519);
    }
}
