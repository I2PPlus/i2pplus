package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Checks the key the IP throttle counts on. IPv6 is counted on the /64 an
 * ISP hands out, used whole: folding those eight bytes into an int with 4-bit
 * shifts put unrelated tenants on one counter, and one tenant's traffic then
 * throttled another's peer tests. An address of an unexpected length has no key
 * at all rather than an out-of-bounds read.
 */
public class IPThrottlerKeyTest {

    /**
     * <p>Holds the key cases - JUnit builds one instance per test method, and the
     * cases read no state from it.
     */
    public IPThrottlerKeyTest() {
    }

    /**
     * <p>An IPv4 address keys on itself, big-endian and unsigned, so two
     * addresses that differ by one byte cannot share a counter.
     */
    @Test
    public void testIPv4KeysOnTheAddress() {
        byte[] loopback = new byte[] {127, 0, 0, 1};
        byte[] dns = new byte[] {(byte) 8, 8, 8, 8};
        assertEquals(Integer.valueOf(0x7f000001), IPThrottler.throttleKey(loopback));
        assertEquals(Integer.valueOf(0x08080808), IPThrottler.throttleKey(dns));
        assertNotEquals(IPThrottler.throttleKey(new byte[] {10, 0, 0, 1}),
                        IPThrottler.throttleKey(new byte[] {10, 0, 0, 2}));
    }

    /**
     * <p>Two /64s that differ only in a low nibble - the case the 4-bit fold
     * aliased, since each byte contributed only four of its eight bits - must
     * not share a counter.
     */
    @Test
    public void testIPv6LowNibbleIsNotDiscarded() {
        byte[] a = v6(0x20, 0x01, 0x0d, 0xb8, 0x00, 0x00, 0x00, 0x01);
        byte[] b = v6(0x20, 0x01, 0x0d, 0xb8, 0x00, 0x00, 0x00, 0x02);
        assertNotEquals(IPThrottler.throttleKey(a), IPThrottler.throttleKey(b));
        byte[] c = v6(0x20, 0x01, 0x0d, 0xb9, 0x00, 0x00, 0x00, 0x01);
        assertNotEquals(IPThrottler.throttleKey(a), IPThrottler.throttleKey(c));
    }

    /**
     * <p>Hosts past the /64 share one counter on purpose - that is the block the
     * tenant was handed - and bytes below the eighth are ignored entirely.
     */
    @Test
    public void testIPv6CountsThePrefix() {
        byte[] a = v6(0x20, 0x01, 0x0d, 0xb8, 0x00, 0x00, 0x00, 0x01);
        byte[] b = v6(0x20, 0x01, 0x0d, 0xb8, 0x00, 0x00, 0x00, 0x01);
        b[8] = (byte) 0xff;
        b[15] = (byte) 0xff;
        assertEquals(IPThrottler.throttleKey(a), IPThrottler.throttleKey(b));
    }

    /**
     * <p>No key, not an exception, for an address that is not an address: null
     * (a hash-only remote host) and any length that is neither 4 nor 16 bytes.
     */
    @Test
    public void testNoKeyForAnUnexpectedLength() {
        assertNull(IPThrottler.throttleKey(null));
        assertNull(IPThrottler.throttleKey(new byte[0]));
        assertNull(IPThrottler.throttleKey(new byte[8]));
        assertNull(IPThrottler.throttleKey(new byte[17]));
    }

    /**
     * <p>An address with no key is not throttled, and does not throw, so a
     * hash-only source cannot end the peer-test handler.
     */
    @Test
    public void testNoKeyIsNotThrottled() {
        IPThrottler throttle = new IPThrottler(1, 60 * 1000L);
        assertFalse(throttle.shouldThrottle(null));
        assertFalse(throttle.shouldThrottle(new byte[8]));
        byte[] ip = new byte[] {10, 0, 0, 1};
        assertFalse(throttle.shouldThrottle(ip));
        assertTrue(throttle.shouldThrottle(ip));
    }

    /**
     * <p>An IPv6 address from its first eight bytes, the rest zero.
     *
     * @param b0 first byte
     * @param b1 second byte
     * @param b2 third byte
     * @param b3 fourth byte
     * @param b4 fifth byte
     * @param b5 sixth byte
     * @param b6 seventh byte
     * @param b7 eighth byte
     * @return a 16-byte address
     */
    private static byte[] v6(int b0, int b1, int b2, int b3, int b4, int b5, int b6, int b7) {
        return new byte[] {(byte) b0, (byte) b1, (byte) b2, (byte) b3,
                           (byte) b4, (byte) b5, (byte) b6, (byte) b7,
                           0, 0, 0, 0, 0, 0, 0, 0};
    }
}
