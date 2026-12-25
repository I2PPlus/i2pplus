package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.util.RandomSource;

/**
 * <p>The padding a data packet gets, and the two bounds it has to stay inside:
 * the padding cap, and the room left in the peer's MTU. A packet with no payload
 * of its own - a ping - takes a small bump to clear the 40 byte minimum, and the
 * bump used to be added after the cap was applied, so a ping's padding ran past
 * both bounds by the size of the bump.
 */
public class PaddingCapTest {

    /** <p>The padding cap the data packet path uses, in bytes. */
    private static final int PADDING_MAX = 32;

    /** <p>A generous MTU to draw against, in bytes. */
    private static final int MTU = 1280;

    /** <p>A payload block's header, in bytes. */
    private static final int BLOCK_HEADER = 3;

    private static RandomSource rand;

    /**
     * <p>Builds the context the padding draw comes from.
     */
    @BeforeClass
    public static void setUp() {
        rand = RouterTestHelper.newContext().random();
    }

    /**
     * <p>Holds the padding cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public PaddingCapTest() {
    }

    /**
     * <p>A ping's padding stays inside the cap. The old code capped first and added
     * the minimum-packet bump afterwards, so the draw could come out at cap + 5.
     */
    @Test
    public void testPingPaddingStaysInsideTheCap() {
        for (int i = 0; i < 2000; i++) {
            int padlen = PacketBuilder2.paddingLength(0, MTU, PADDING_MAX, rand);
            assertTrue("padding " + padlen + " past the cap", padlen <= PADDING_MAX);
            // the bump is still there - a ping is not allowed to come out bare
            assertTrue("ping padding " + padlen + " lost its bump", padlen >= 5);
        }
    }

    /**
     * <p>Padding plus its 3-byte block header never exceeds the room left in the
     * MTU, at every fill level from an empty packet to one with a single block of
     * room left.
     */
    @Test
    public void testPaddingFitsTheRoomInTheMtu() {
        for (int len = 0; len <= MTU; len++) {
            int padlen = PacketBuilder2.paddingLength(len, MTU, PADDING_MAX, rand);
            if (padlen < 0)
                continue;
            int room = MTU - len;
            String what = "block of " + (padlen + BLOCK_HEADER) + " in " + room +
                          " bytes of room at len " + len;
            assertTrue(what, padlen + BLOCK_HEADER <= room);
            assertTrue("padding " + padlen + " past the cap at len " + len, padlen <= PADDING_MAX);
        }
    }

    /**
     * <p>No room for even the block header means no padding block at all, and a
     * packet with exactly the header's worth of room gets no padding payload.
     */
    @Test
    public void testNoRoomMeansNoPadding() {
        int tight = MTU - BLOCK_HEADER + 1;
        assertEquals(-1, PacketBuilder2.paddingLength(tight, MTU, PADDING_MAX, rand));
        int padlen = PacketBuilder2.paddingLength(MTU - BLOCK_HEADER, MTU, PADDING_MAX, rand);
        assertEquals(0, padlen);
    }

    /**
     * <p>A ping in a packet with barely any room takes no minimum-packet bump -
     * the bump is only taken when the padding block can hold it, so the block
     * never overruns the space the caller has.
     */
    @Test
    public void testAPingTakesTheBumpOnlyWhenThereIsRoomForIt() {
        // max 4 bytes means one byte of padding payload after the block header
        for (int i = 0; i < 200; i++) {
            int padlen = PacketBuilder2.paddingLength(0, 4, PADDING_MAX, rand);
            assertTrue("padding " + padlen + " in a 4 byte packet", padlen + BLOCK_HEADER <= 4);
        }
    }

    /**
     * <p>A packet with payload of its own takes no bump, and its padding is drawn
     * from the same range it was before - the change is only that the bump can no
     * longer push a ping past the cap.
     */
    @Test
    public void testPayloadPacketsAreUnchanged() {
        // room = min(1280 - 1000, 32) - 3 = 29
        for (int i = 0; i < 2000; i++) {
            int padlen = PacketBuilder2.paddingLength(1000, MTU, PADDING_MAX, rand);
            assertTrue(padlen >= 0);
            assertTrue(padlen <= 29);
        }
    }
}
