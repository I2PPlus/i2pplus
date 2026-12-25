package net.i2p.router.transport.udp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Before;
import org.junit.Test;

/**
 * <p>Checks how a finished peer test releases the single test slot the manager
 * keeps, and what a completion of some other test is allowed to touch.
 * <p>The slot matters because runTest() refuses to start a test while it is
 * held, and nothing else clears it, so a slot left behind by a completion
 * disables peer testing for the life of the transport.
 */
public class PeerTestCompletionTest {

    /** <p>Context for the manager under test. */
    private RouterContext _ctx;

    /** <p>Transport the manager reports its status to. */
    private UDPTransport _transport;

    /** <p>The manager whose completion paths are under test. */
    private PeerTestManager _manager;

    /**
     * <p>Holds the completion cases - JUnit builds one instance per test method,
     * and the cases read no state from it.
     */
    public PeerTestCompletionTest() {
    }

    /**
     * <p>Builds a manager over a mocked transport, so publishing a status is a
     * call we can inspect or make fail.
     */
    @Before
    public void setUp() {
        _ctx = RouterTestHelper.getContext();
        _transport = mock(UDPTransport.class);
        when(_transport.getBuilder2()).thenReturn(mock(PacketBuilder2.class));
        _manager = new PeerTestManager(_ctx, _transport);
    }

    /**
     * <p>Completing the test we are running releases the slot it holds and
     * clears the complete flag with it, so the next test can start.
     */
    @Test
    public void testCompletionReleasesTheTestItCompletes() throws Exception {
        PeerTestState test = test(false);
        setCurrentTest(test);
        complete(test);
        assertNull(currentTest());
        assertFalse(completeFlag());
        verify(_transport).setReachabilityStatus(Status.UNKNOWN, false);
    }

    /**
     * <p>A completion of an older test must leave the newer one alone. The
     * manager holds one test, and a late reply to a test that has already been
     * replaced arrives while its successor is running: clearing the slot here
     * dropped that successor, whose own timer then stopped working on it and
     * whose result was never published.
     */
    @Test
    public void testLateCompletionLeavesTheNewerTestInPlace() throws Exception {
        PeerTestState older = test(false);
        PeerTestState newer = test(false);
        setCurrentTest(newer);
        complete(older);
        assertSame(newer, currentTest());
        // and the successor is not marked complete, or its own timer would never
        // complete it either
        assertFalse(completeFlag());
        // the older test still gets its result published, as the caller asked
        verify(_transport).setReachabilityStatus(eq(Status.UNKNOWN), eq(false));
    }

    /**
     * <p>The complete flag is set before the status is published, so anything
     * the status handler starts can see that this test is finished.
     */
    @Test
    public void testFlagIsSetBeforeTheStatusIsPublished() throws Exception {
        final boolean[] flagAtPublish = {false};
        doAnswer(inv -> {
            flagAtPublish[0] = completeFlag();
            return null;
        }).when(_transport).setReachabilityStatus(any(Status.class), anyBoolean());
        PeerTestState test = test(false);
        setCurrentTest(test);
        complete(test);
        assertTrue(flagAtPublish[0]);
    }

    /**
     * <p>A status handler that throws must not leave the slot held. The release
     * happens whether or not publishing the status succeeded, or one failure
     * would end peer testing for good.
     */
    @Test
    public void testAStatusFailureStillReleasesTheTest() throws Exception {
        doThrow(new IllegalStateException("status refused"))
            .when(_transport).setReachabilityStatus(any(Status.class), anyBoolean());
        PeerTestState test = test(false);
        setCurrentTest(test);
        try {
            complete(test);
            fail("the status failure should reach the caller");
        } catch (IllegalStateException e) {
            assertEquals("status refused", e.getMessage());
        }
        assertNull(currentTest());
        assertFalse(completeFlag());
    }

    /**
     * <p>An IPv6 test publishes its status as IPv6, so the release path does not
     * change which family the result is reported against.
     */
    @Test
    public void testIPv6TestPublishesAnIPv6Status() throws Exception {
        PeerTestState test = test(true);
        setCurrentTest(test);
        complete(test);
        verify(_transport).setReachabilityStatus(any(Status.class), eq(true));
        assertNull(currentTest());
    }

    /**
     * <p>Completing with no test running publishes nothing and changes nothing -
     * the path a duplicate or late reply takes once the slot is already free.
     */
    @Test
    public void testCompletingNoTestPublishesNothing() throws Exception {
        Method m = PeerTestManager.class.getDeclaredMethod("testComplete");
        m.setAccessible(true);
        m.invoke(_manager);
        verify(_transport, never()).setReachabilityStatus(any(Status.class), anyBoolean());
        assertNull(currentTest());
    }

    /**
     * <p>A test with no replies yet, so the completion scores it UNKNOWN and
     * touches nothing but the slot.
     *
     * @param ipv6 whether this is an IPv6 test
     * @return a fresh test state
     */
    private static PeerTestState test(boolean ipv6) {
        return new PeerTestState(PeerTestState.Role.ALICE, null, ipv6, 1234L,
                                 System.currentTimeMillis());
    }

    /**
     * <p>Calls the manager's private completion for one test, unwrapping the
     * reflection wrapper so a failure inside it is the exception the test sees.
     *
     * @param test the test to complete
     * @throws Exception if the completion threw
     */
    private void complete(PeerTestState test) throws Exception {
        Method m = PeerTestManager.class.getDeclaredMethod("testComplete", PeerTestState.class);
        m.setAccessible(true);
        try {
            m.invoke(_manager, test);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception)
                throw (Exception) e.getCause();
            throw e;
        }
    }

    /**
     * <p>The test the manager is currently running.
     *
     * @return the test in the single slot, or null if the slot is free
     * @throws Exception if the manager has no such field
     */
    private PeerTestState currentTest() throws Exception {
        return (PeerTestState) field("_currentTest").get(_manager);
    }

    /**
     * <p>Puts a test in the single slot, as runTest() does.
     *
     * @param test the test to install
     * @throws Exception if the manager has no such field
     */
    private void setCurrentTest(PeerTestState test) throws Exception {
        field("_currentTest").set(_manager, test);
        field("_currentTestComplete").set(_manager, Boolean.FALSE);
    }

    /**
     * <p>Whether the manager has marked the test it holds complete.
     *
     * @return true while the finished test's completion is in progress
     * @throws Exception if the manager has no such field
     */
    private boolean completeFlag() throws Exception {
        return ((Boolean) field("_currentTestComplete").get(_manager)).booleanValue();
    }

    /**
     * <p>Reads one of the manager's private fields.
     *
     * @param name the field to read
     * @return the field, already accessible
     * @throws Exception if the manager has no field of that name
     */
    private Field field(String name) throws Exception {
        Field f = PeerTestManager.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
}
