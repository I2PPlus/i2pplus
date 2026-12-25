package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.util.List;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.transport.udp.PeerTestState.Role;

/**
 * <p>The Charlies a Bob test has already tried, kept so the next pick does not
 * re-use one. The list is appended to on every Charlie change and nothing else
 * bounds it, so a test that keeps changing Charlie grows it for the life of the
 * test.
 */
public class CharlieHistoryTest {

    /**
     * <p>Holds the history cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public CharlieHistoryTest() {
    }

    /**
     * <p>A Bob state remembers at most the cap of previous Charlies, and the ones
     * it drops are the oldest: they are the least worth avoiding.
     *
     * @throws Exception on a bad test address
     */
    @Test
    public void testHistoryIsBoundedToTheCap() throws Exception {
        PeerTestState state = new PeerTestState(Role.BOB, null, false, 7L, 1_700_000_000_000L);
        int over = PeerTestState.MAX_PREVIOUS_CHARLIES + 4;
        for (int i = 1; i <= over; i++)
            state.setCharlie(localhost(), 1234 + i, hash((byte) i));
        List<Hash> previous = state.getPreviousCharlies();
        assertEquals(PeerTestState.MAX_PREVIOUS_CHARLIES, previous.size());
        // the first Charlies tried are gone, the most recent ones are kept, and
        // the Charlie we are on now is not in the history at all
        assertTrue(previous.contains(hash((byte) (over - 1))));
        assertTrue(previous.contains(hash((byte) (over - 2))));
        assertTrue(!previous.contains(hash((byte) over)));
        assertTrue(!previous.contains(hash((byte) 1)));
    }

    /**
     * <p>Re-reporting the same Charlie is not a change, so it adds nothing to the
     * history - otherwise a test that re-picks one Charlie over and over fills the
     * list with that one entry.
     *
     * @throws Exception on a bad test address
     */
    @Test
    public void testSameCharlieIsNotRecorded() throws Exception {
        PeerTestState state = new PeerTestState(Role.BOB, null, false, 8L, 1_700_000_000_000L);
        Hash first = hash((byte) 1);
        Hash second = hash((byte) 2);
        state.setCharlie(localhost(), 1234, first);
        state.setCharlie(localhost(), 1235, second);
        for (int i = 0; i < 5; i++)
            state.setCharlie(localhost(), 1235, second);
        assertEquals(1, state.getPreviousCharlies().size());
        assertEquals(first, state.getPreviousCharlies().get(0));
    }

    /**
     * <p>Alice and Charlie keep no history at all, and setting a Charlie on them
     * must not fail for the missing list.
     *
     * @throws Exception on a bad test address
     */
    @Test
    public void testNonBobRolesHaveNoHistory() throws Exception {
        PeerTestState state = new PeerTestState(Role.CHARLIE, null, false, 9L, 1_700_000_000_000L);
        state.setCharlie(localhost(), 1234, hash((byte) 1));
        state.setCharlie(localhost(), 1235, hash((byte) 2));
        assertNull(state.getPreviousCharlies());
    }

    /**
     * <p>An address for the Charlie fields, which are not read by these cases.
     *
     * @return a loopback address
     * @throws Exception on a bad test address
     */
    private static InetAddress localhost() throws Exception {
        return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    }

    /**
     * <p>A distinct router hash for a Charlie.
     *
     * @param b the byte identifying it
     * @return a 32-byte hash
     */
    private static Hash hash(byte b) {
        byte[] data = new byte[32];
        data[0] = b;
        return new Hash(data);
    }
}
