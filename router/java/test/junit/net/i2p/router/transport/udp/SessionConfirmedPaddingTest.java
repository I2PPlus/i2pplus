package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Checks the padding that keeps the last fragment of a fragmented
 * SessionConfirmed large enough to decrypt.
 * <p>A short header cannot be decrypted at all, so a fragment below the builder's
 * 24-byte floor is a handshake that dies on the way in. The padding is sized
 * against the payload of a follow-on packet, which is smaller than the payload of
 * the first one, and that difference is what the sizing has to get right.
 */
public class SessionConfirmedPaddingTest {

    /** <p>Smallest fragment the builder accepts, in bytes of data. */
    private static final int MIN_FRAGMENT = 24;

    /** <p>Payload of one follow-on packet at MTU 1280 over IPv4. */
    private static final int ADDL_V4_1280 = 1280 - 20 - 8 - 16;

    /** <p>Payload of one follow-on packet at MTU 1484 over IPv4. */
    private static final int ADDL_V4_1484 = 1484 - 20 - 8 - 16;

    /** <p>Payload of one follow-on packet at MTU 1484 over IPv6. */
    private static final int ADDL_V6_1484 = 1484 - 40 - 8 - 16;

    /**
     * <p>Holds the padding cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public SessionConfirmedPaddingTest() {
    }

    /**
     * <p>Whatever the amount left to send, the padding leaves the last fragment
     * either full or at least decipherable. This is the property the build loop
     * relies on when it treats a short fragment as an error.
     */
    @Test
    public void testTheLastFragmentIsAlwaysDecipherable() {
        for (int maxAddl : new int[] {ADDL_V4_1280, ADDL_V4_1484, ADDL_V6_1484}) {
            for (int remaining = 1; remaining <= maxAddl * 5; remaining++) {
                int pad = PacketBuilder2.sessionConfirmedPadding(remaining, maxAddl);
                int left = (remaining + pad) % maxAddl;
                assertTrue("remaining " + remaining + " maxAddl " + maxAddl + " -> last " + left,
                           left == 0 || left >= MIN_FRAGMENT);
            }
        }
    }

    /**
     * <p>The case the sizing used to miss. With 1,445 bytes left and 1,440 bytes
     * of payload per follow-on packet, the last fragment carries 5 bytes - far
     * below the floor - but measured against the larger first-packet payload the
     * remainder reads as 1,445 and looks comfortable, so no padding was added.
     */
    @Test
    public void testAShortFinalFragmentIsPaddedUp() {
        for (int extra = 1; extra < MIN_FRAGMENT; extra++) {
            int remaining = ADDL_V4_1484 + extra;
            int pad = PacketBuilder2.sessionConfirmedPadding(remaining, ADDL_V4_1484);
            assertTrue("extra " + extra, pad > 0);
            int last = (remaining + pad) % ADDL_V4_1484;
            assertTrue("extra " + extra + " -> last " + last, last >= MIN_FRAGMENT);
        }
    }

    /**
     * <p>An exact multiple of the follow-on payload ends on a full fragment, not
     * an empty one, so it needs no padding - padding here would add a whole extra
     * packet to the handshake.
     */
    @Test
    public void testAFullLastFragmentNeedsNoPadding() {
        for (int maxAddl : new int[] {ADDL_V4_1280, ADDL_V4_1484, ADDL_V6_1484}) {
            for (int packets = 1; packets <= 5; packets++) {
                int remaining = maxAddl * packets;
                assertEquals("packets " + packets + " maxAddl " + maxAddl, 0,
                             PacketBuilder2.sessionConfirmedPadding(remaining, maxAddl));
            }
        }
    }

    /**
     * <p>A final fragment with plenty of data in it needs no padding either.
     */
    @Test
    public void testALargeFinalFragmentNeedsNoPadding() {
        assertEquals(0, PacketBuilder2.sessionConfirmedPadding(ADDL_V4_1484 + 500, ADDL_V4_1484));
        int roomy = 2 * ADDL_V4_1484 + MIN_FRAGMENT;
        assertEquals(0, PacketBuilder2.sessionConfirmedPadding(roomy, ADDL_V4_1484));
        assertEquals(0, PacketBuilder2.sessionConfirmedPadding(MIN_FRAGMENT, ADDL_V4_1484));
    }

    /**
     * <p>Padding is a padding block, so when there is any it carries its own
     * 3-byte header on top of the bytes it exists to add, and it never runs away:
     * one floor-sized fragment is the most it can need.
     */
    @Test
    public void testPaddingIsABlockAndNeverLarge() {
        for (int maxAddl : new int[] {ADDL_V4_1280, ADDL_V4_1484, ADDL_V6_1484}) {
            for (int remaining = 1; remaining <= maxAddl * 3; remaining++) {
                int pad = PacketBuilder2.sessionConfirmedPadding(remaining, maxAddl);
                assertTrue("pad " + pad + " for " + remaining, pad == 0 || pad >= 4);
                assertTrue("pad " + pad + " for " + remaining, pad <= 3 + MIN_FRAGMENT);
            }
        }
    }
}
