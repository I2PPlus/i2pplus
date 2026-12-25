package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.DataFormatException;
import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

/**
 * <p>The fragment number is one attacker-chosen byte, and fragment numbers are
 * zero-based, so 31 is the last one a message of {@code MAX_FRAGMENTS} (32)
 * fragments can carry. A constructor that tested {@code > MAX_FRAGMENTS} accepted
 * 32, sized the array at 32, and left {@code receiveFragment()} to reject it - so
 * the same bad fragment was rejected twice, by two different rules, and the
 * message died as "corrupt" rather than as what it was.
 */
public class InboundFragmentNumberTest {

    private static RouterContext ctx;

    /**
     * <p>Holds the fragment-number cases - JUnit builds one instance per test
     * method, and the cases read no state from it.
     */
    public InboundFragmentNumberTest() {
    }

    /**
     * <p>Builds the context an inbound message state needs for its clock, log and
     * fragment cache.
     */
    @BeforeClass
    public static void setUp() {
        ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>The highest fragment number a message may carry is one below the cap, and
     * it is stored, not rejected.
     *
     * @throws Exception if the constructor rejects a fragment it should accept
     */
    @Test
    public void testHighestFragmentNumberIsAccepted() throws Exception {
        int last = InboundMessageState.MAX_FRAGMENTS - 1;
        InboundMessageState st = new InboundMessageState(ctx, 1L, new Hash(), new byte[8], 0, 8,
                                                         last, true);
        assertNotNull(st);
        // the count is the number the message declares, one past the highest
        // fragment number, and the slot for that number is filled
        assertEquals(InboundMessageState.MAX_FRAGMENTS, st.getFragmentCount());
        assertEquals(8, st.getFragments()[last].getValid());
    }

    /**
     * <p>One past the cap fails the constructor, as a last fragment and as a
     * follow-on one, and fails it once - the constructor's own bound, not a
     * second rejection from the fragment store.
     *
     * @throws Exception if the constructor rejects a fragment it should accept
     */
    @Test
    public void testOnePastTheCapIsRejected() throws Exception {
        int over = InboundMessageState.MAX_FRAGMENTS;
        try {
            new InboundMessageState(ctx, 2L, new Hash(), new byte[8], 0, 8, over, true);
            fail("a last fragment past the cap must not be accepted");
        } catch (DataFormatException dfe) {
            // expected
        }
        try {
            new InboundMessageState(ctx, 3L, new Hash(), new byte[8], 0, 8, over, false);
            fail("a follow-on fragment past the cap must not be accepted");
        } catch (DataFormatException dfe) {
            // expected
        }
    }
}
