package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How many next-key blocks one ratchet frame may carry.
 *
 * <p>The payload callback appended every NEXTKEY block it was handed, with no ceiling.
 * The spec allows two - one forward, one reverse - and each block that is kept turns
 * into a pending inbound session in the session key manager, so a peer could pad a
 * single frame with as many next keys as it liked and each one cost the receiver a
 * pending session, a tag-set entry and a timer.
 *
 * @since 0.9.72+
 */
public class RatchetNextKeyLimitTest {

    /**
     * <p>Builds nothing - the limit is a static taking the count collected so far.
     */
    public RatchetNextKeyLimitTest() {
    }

    /**
     * <p>The spec's two blocks: a forward and a reverse. Anything below two is room.
     */
    @Test
    public void aFrameMayCarryTwoNextKeys() {
        assertEquals(2, ECIESAEADEngine.MAX_NEXT_KEYS);
        assertTrue(ECIESAEADEngine.hasRoomForNextKey(0));
        assertTrue(ECIESAEADEngine.hasRoomForNextKey(1));
    }

    /**
     * <p>The third block and every one after it is excess. A frame that keeps sending
     * them must not grow the receiver's pending-session count without bound.
     */
    @Test
    public void aThirdBlockIsExcess() {
        assertFalse(ECIESAEADEngine.hasRoomForNextKey(2));
        assertFalse(ECIESAEADEngine.hasRoomForNextKey(3));
        assertFalse(ECIESAEADEngine.hasRoomForNextKey(Integer.MAX_VALUE));
    }
}
