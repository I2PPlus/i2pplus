package net.i2p.router.transport.udp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.Map;

import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Before;
import org.junit.Test;

/**
 * <p>Checks that a peer test message is only handled by the role it belongs to.
 * <p>The manager keeps the tests it is relaying in one map keyed by nonce, and a
 * nonce in a peer test message is the sender's choice, so a message can name a
 * test this router holds in a different role. The state built for the Charlie
 * role carries no Alice peer state at all, so handling a Bob-role message with
 * it dereferences what was never set.
 */
public class PeerTestRoleGuardTest {

    /** <p>Address the message is credited to. */
    private static final byte[] FROM_IP = {(byte) 203, 0, 113, 7};

    /** <p>Port the message is credited to. */
    private static final int FROM_PORT = 12345;

    /** <p>Context for the manager under test. */
    private RouterContext _ctx;

    /** <p>Transport the manager sends its relays through. */
    private UDPTransport _transport;

    /** <p>The manager whose message handling is under test. */
    private PeerTestManager _manager;

    /**
     * <p>Holds the role cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public PeerTestRoleGuardTest() {
    }

    /**
     * <p>Builds a manager over a mocked transport and builder, so a relay that
     * does get built needs no live transport.
     */
    @Before
    public void setUp() {
        _ctx = RouterTestHelper.getContext();
        _transport = mock(UDPTransport.class);
        when(_transport.getBuilder2()).thenReturn(mock(PacketBuilder2.class));
        _manager = new PeerTestManager(_ctx, _transport);
    }

    /**
     * <p>A message 3 for a test we hold as Charlie is dropped. Message 3 is the
     * Charlie-to-Bob leg, and the Bob path reads Alice's peer state to pick a new
     * Charlie and to send on - neither of which a Charlie-role state has. Before
     * the role was checked this ended in a null dereference partway through the
     * message, after the state had already been written to.
     */
    @Test
    public void testMessage3ForATestWeAreNotBobOnIsDropped() throws Exception {
        long nonce = 4242L;
        PeerTestState state = new PeerTestState(PeerTestState.Role.CHARLIE, null, false, nonce,
                                                _ctx.clock().now());
        activeTests().put(Long.valueOf(nonce), state);
        _manager.receiveTest(new RemoteHostId(FROM_IP, FROM_PORT), mock(PeerState2.class), 3,
                             SSU2Util.TEST_REJECT_BOB_UNSPEC, null, data(nonce));
        // dropped before any of the Bob-role state was touched
        assertEquals(0, state.getReceiveCharlieTime());
        assertEquals(0, state.getLastSendTime());
        // and the test we are actually relaying is left where it was
        assertSame(state, activeTests().get(Long.valueOf(nonce)));
    }

    /**
     * <p>The same message for a test we hold as Bob is still handled: the guard
     * rejects the wrong role, not message 3 itself.
     */
    @Test
    public void testMessage3ForABobRoleTestIsHandled() throws Exception {
        long nonce = 99L;
        PeerState2 fromPeer = mock(PeerState2.class);
        PeerTestState state = new PeerTestState(PeerTestState.Role.BOB, null, false, nonce,
                                                _ctx.clock().now());
        state.setAlice(fromPeer);
        activeTests().put(Long.valueOf(nonce), state);
        _manager.receiveTest(new RemoteHostId(FROM_IP, FROM_PORT), fromPeer, 3,
                             SSU2Util.TEST_REJECT_BOB_UNSPEC, null, data(nonce));
        assertTrue(state.getReceiveCharlieTime() > 0);
    }

    /**
     * <p>A peer test body with no address block, carrying the given nonce.
     *
     * @param nonce the nonce the manager looks its test up by
     * @return the signed-data part of the message, as receiveTest() takes it
     */
    private static byte[] data(long nonce) {
        byte[] data = new byte[PeerTestManager.PEERTEST_HEADER_LENGTH];
        data[0] = 2;
        DataHelper.toLong(data, 1, 4, nonce);
        DataHelper.toLong(data, 5, 4, System.currentTimeMillis() / 1000);
        data[9] = 0;
        return data;
    }

    /**
     * <p>The tests this manager is relaying, keyed by nonce.
     *
     * @return the manager's own map, live
     * @throws Exception if the manager has no such field
     */
    @SuppressWarnings("unchecked")
    private Map<Long, PeerTestState> activeTests() throws Exception {
        Field f = PeerTestManager.class.getDeclaredField("_activeTests");
        f.setAccessible(true);
        return (Map<Long, PeerTestState>) f.get(_manager);
    }
}
