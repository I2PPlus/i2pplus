package net.i2p.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>IPv4-mapped IPv6 addresses, {@code ::ffff:a.b.c.d}.
 *
 * <p>Two producers, one shape. A dual-stack socket hands us an IPv4 peer as a 16-byte
 * IPv4-mapped address, and i2pd up to 0.9.64 publishes that same value as the text
 * {@code ::ffff:a.b.c.d} in a RouterAddress host option. Left alone, the two forms are
 * read as IPv6 by every length and colon test in the tree while the same peer is read as
 * IPv4 by the dot test, so one peer is presented as both families at once — and
 * {@code getIPOnly()} answers null for the text form, which makes the peer unreachable.
 *
 * <p>RFC 4291 sec. 2.5.5.2 defines the form, so collapsing it is not a guess at intent.
 * The deprecated IPv4-compatible form {@code ::a.b.c.d} is a different address and stays
 * IPv6.
 *
 * @since 0.9.72+
 */
public class AddressesMappedTest {

    /** <p>{@code ::ffff:122.250.183.87} as raw bytes. */
    private static final byte[] MAPPED =
        {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 122, (byte) 250, (byte) 183, 87};

    /** <p>{@code 122.250.183.87} as raw bytes. */
    private static final byte[] V4 = {122, (byte) 250, (byte) 183, 87};

    /** <p>{@code ::122.250.183.87}, the deprecated IPv4-compatible form — a real IPv6 address. */
    private static final byte[] COMPAT =
        {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 122, (byte) 250, (byte) 183, 87};

    /** <p>A global IPv6 address, 16 bytes, nothing to collapse. */
    private static final byte[] V6 =
        {0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};

    @Test
    public void isIPv4MappedRecognizesTheMappedForm() {
        assertTrue(Addresses.isIPv4Mapped(MAPPED));
    }

    @Test
    public void isIPv4MappedRejectsEverythingElse() {
        assertFalse("IPv4-compatible ::a.b.c.d is IPv6", Addresses.isIPv4Mapped(COMPAT));
        assertFalse(Addresses.isIPv4Mapped(V6));
        assertFalse(Addresses.isIPv4Mapped(V4));
        assertFalse(Addresses.isIPv4Mapped(null));
        assertFalse(Addresses.isIPv4Mapped(new byte[0]));
        byte[] eleven = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff};
        assertFalse(Addresses.isIPv4Mapped(eleven));
        // one zero byte where 0xff belongs: ::ff:ffff:a.b.c.d is not the mapped form
        byte[] notQuite = MAPPED.clone();
        notQuite[10] = 0;
        assertFalse(Addresses.isIPv4Mapped(notQuite));
    }

    @Test
    public void normalizeCollapsesTheMappedForm() {
        assertArrayEquals(V4, Addresses.normalize(MAPPED));
    }

    @Test
    public void normalizeLeavesEverythingElseAlone() {
        assertSame(V4, Addresses.normalize(V4));
        assertSame(V6, Addresses.normalize(V6));
        assertSame(COMPAT, Addresses.normalize(COMPAT));
        assertNull(Addresses.normalize(null));
    }

    @Test
    public void normalizeHostCollapsesTheTextForm() {
        assertEquals("122.250.183.87", Addresses.normalizeHost("::ffff:122.250.183.87"));
        assertEquals("1.2.3.4", Addresses.normalizeHost("::FFFF:1.2.3.4"));
    }

    @Test
    public void normalizeHostLeavesEverythingElseAlone() {
        String[] keep = {"122.250.183.87", "2001:db8::1", "::1", "::1.2.3.4",
                         "ffff::1", "ffff:2001:db8::1", "example.org", "example.i2p",
                         "::ffff:", "::ffff:1.2.3", "::ffff:1.2.3.4.5", "::ffff:0:1.2.3.4", ""};
        for (String host : keep) {
            assertEquals(host, Addresses.normalizeHost(host));
        }
        assertNull(Addresses.normalizeHost(null));
    }

    /**
     * <p>The regression this whole change exists for: the text form used to parse as
     * null, so {@code RouterAddress.getIP()} was null and the address was unusable for
     * every transport, silently.
     */
    @Test
    public void getIPOnlyParsesTheMappedFormAsIPv4() {
        assertArrayEquals(V4, Addresses.getIPOnly("::ffff:122.250.183.87"));
        assertArrayEquals(Addresses.getIPOnly("122.250.183.87"),
                          Addresses.getIPOnly("::ffff:122.250.183.87"));
    }

    @Test
    public void getIPOnlyStillParsesPlainAddresses() {
        assertArrayEquals(V4, Addresses.getIPOnly("122.250.183.87"));
        // uncompressed only: getIPv6() has no handling for "::", so a compressed IPv6
        // literal has parsed as null here all along and still does
        byte[] v6 = Addresses.getIPOnly("2001:0db8:0000:0000:0000:0000:0000:0001");
        assertEquals(16, v6.length);
        assertNull(Addresses.getIPOnly("example.org"));
        assertNull(Addresses.getIPOnly("not an address"));
    }

    /**
     * <p>An out-of-range quad is still out of range after the prefix is dropped —
     * collapsing the shape must not make garbage parse.
     */
    @Test
    public void getIPOnlyStillRejectsOutOfRangeQuads() {
        assertNull(Addresses.getIPOnly("999.1.1.1"));
        assertNull(Addresses.getIPOnly("::ffff:999.1.1.1"));
    }

    /**
     * <p>Why the byte-array renderers were never the problem: the JVM itself collapses a
     * mapped array, so {@code Addresses.toString(byte[])} already printed IPv4 while
     * {@code Inet6Address.getHostAddress()} printed the mapped form. Pinned so a future
     * JDK that stops doing this shows up here rather than in the logs.
     */
    @Test
    public void toStringAlreadyRendersTheMappedFormAsIPv4() {
        assertEquals("122.250.183.87", Addresses.toString(MAPPED));
        assertEquals("122.250.183.87", Addresses.toString(V4));
    }
}
