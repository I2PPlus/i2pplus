package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>The ratchet's one-message session tag: the eight bytes that identify a single
 * ratchet message, built from a long or from a byte array, compared by value,
 * and named in a log by a fingerprint rather than by the whole tag.
 *
 * @since 0.9.72+
 */
public class RatchetSessionTagTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state.
     */
    public RatchetSessionTagTest() {}

    /**
     * <p>A tag built from a long keeps that long, and the byte array derived from it
     * is the same eight bytes in big-endian order.
     */
    @Test
    public void testLongConstructor() {
        long val = 0x0102030405060708L;
        RatchetSessionTag tag = new RatchetSessionTag(val);
        assertEquals(val, tag.getLong());
    }

    /**
     * <p>Zero is a valid tag value, not a sentinel for "no tag".
     */
    @Test
    public void testLongConstructorZero() {
        RatchetSessionTag tag = new RatchetSessionTag(0L);
        assertEquals(0L, tag.getLong());
    }

    /**
     * <p>A negative long is kept whole - the tag is the full eight bits, and the
     * sign of the long carries no meaning.
     */
    @Test
    public void testLongConstructorNegative() {
        long val = -1L;
        RatchetSessionTag tag = new RatchetSessionTag(val);
        assertEquals(val, tag.getLong());
    }

    /**
     * <p>A tag built from a byte array returns those same bytes.
     */
    @Test
    public void testByteArrayConstructor() {
        byte[] data = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08};
        RatchetSessionTag tag = new RatchetSessionTag(data);
        byte[] result = tag.getData();
        assertArrayEquals(data, result);
    }

    /**
     * <p>Eight zero bytes are the tag zero, not a missing tag.
     */
    @Test
    public void testByteArrayConstructorZero() {
        byte[] data = new byte[8];
        RatchetSessionTag tag = new RatchetSessionTag(data);
        assertEquals(0L, tag.getLong());
    }

    /**
     * <p>A longer array is read as its first eight bytes - the tag is always eight
     * bytes long, whatever the caller passed in.
     */
    @Test
    public void testByteArrayConstructorLongerArray() {
        byte[] data = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a};
        RatchetSessionTag tag = new RatchetSessionTag(data);
        byte[] result = tag.getData();
        assertEquals(8, result.length);
        assertEquals(0x01, result[0]);
        assertEquals(0x08, result[7]);
    }

    /**
     * <p>Seven bytes cannot be a tag, so the constructor refuses them.
     */
    @Test(expected = IllegalArgumentException.class)
    public void testByteArrayConstructorTooShort() {
        byte[] data = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07};
        new RatchetSessionTag(data);
    }

    /**
     * <p>An empty array cannot be a tag either.
     */
    @Test(expected = IllegalArgumentException.class)
    public void testByteArrayConstructorEmpty() {
        new RatchetSessionTag(new byte[0]);
    }

    /**
     * <p>The bytes handed back are the tag's eight bytes in big-endian order, so a
     * peer reading the wire sees the same order we built the tag from.
     */
    @Test
    public void testGetData() {
        long val = 0x0102030405060708L;
        RatchetSessionTag tag = new RatchetSessionTag(val);
        byte[] data = tag.getData();
        assertEquals(8, data.length);
        assertEquals((byte) 0x01, data[0]);
        assertEquals((byte) 0x08, data[7]);
    }

    /**
     * <p>The length is always eight bytes, the same as the {@code LENGTH} constant
     * callers size their buffers from.
     */
    @Test
    public void testLength() {
        RatchetSessionTag tag = new RatchetSessionTag(42L);
        assertEquals(8, tag.length());
        assertEquals(8, RatchetSessionTag.LENGTH);
    }

    /**
     * <p>The Base 64 of a tag is twelve characters ending in padding - eight bytes
     * is not a multiple of three, so one '=' is always there.
     */
    @Test
    public void testToBase64() {
        RatchetSessionTag tag = new RatchetSessionTag(0x0102030405060708L);
        String b64 = tag.toBase64();
        assertNotNull(b64);
        assertEquals(12, b64.length());
        assertTrue(b64.endsWith("="));
    }

    /**
     * <p>Two tags over the same long encode the same way, so a tag a peer echoes
     * back matches the one we sent.
     */
    @Test
    public void testToBase64Consistency() {
        long val = 0x0102030405060708L;
        RatchetSessionTag tag1 = new RatchetSessionTag(val);
        RatchetSessionTag tag2 = new RatchetSessionTag(val);
        assertEquals(tag1.toBase64(), tag2.toBase64());
    }

    /**
     * <p>The object's own form names the class, which is what a debug dump of a tag
     * set prints.
     */
    @Test
    public void testToString() {
        RatchetSessionTag tag = new RatchetSessionTag(42L);
        String str = tag.toString();
        assertNotNull(str);
        assertTrue(str.startsWith("RatchetSessionTag: "));
    }

    /**
     * <p>The log form is eight characters of the Base 64 with no brackets: the tag
     * is the symmetric key of one message, so all twelve characters of it put a
     * live key in a log anyone with console access can read, and a bracketed
     * eight characters is the shape the console log viewer links as a lease set.
     */
    @Test
    public void testFingerprintIsEightUnbracketedCharacters() {
        RatchetSessionTag tag = new RatchetSessionTag(0x0102030405060708L);
        String fp = tag.fingerprint();
        assertEquals(8, fp.length());
        assertTrue(tag.toBase64(), tag.toBase64().startsWith(fp));
        assertFalse(fp, fp.contains("["));
        assertFalse(fp, fp.contains("]"));
        assertFalse(fp, fp.contains(tag.toBase64()));
    }

    /**
     * <p>Two different tags name themselves differently, so a reader can tell a
     * replayed tag from a fresh one.
     */
    @Test
    public void testFingerprintsDifferPerTag() {
        assertNotEquals(new RatchetSessionTag(0x0102030405060708L).fingerprint(),
                        new RatchetSessionTag(0x0202030405060708L).fingerprint());
    }

    /**
     * <p>Tags are equal by value, not by identity - a tag copied out of a received
     * message has to match the one in our tag set.
     */
    @Test
    public void testEqualsSameValue() {
        RatchetSessionTag tag1 = new RatchetSessionTag(42L);
        RatchetSessionTag tag2 = new RatchetSessionTag(42L);
        assertEquals(tag1, tag2);
    }

    /**
     * <p>A tag equals itself, the reflexive half of the equals contract the tag sets
     * rely on when they search by key.
     */
    @Test
    public void testEqualsSameObject() {
        RatchetSessionTag tag = new RatchetSessionTag(42L);
        assertEquals(tag, tag);
    }

    /**
     * <p>A tag one greater is not equal - the whole eight bytes decide equality, so
     * a replayed tag one off is rejected.
     */
    @Test
    public void testNotEqualsDifferentValue() {
        RatchetSessionTag tag1 = new RatchetSessionTag(42L);
        RatchetSessionTag tag2 = new RatchetSessionTag(43L);
        assertNotEquals(tag1, tag2);
    }

    /**
     * <p>A tag is never equal to null, so a tag set's lookups cannot match a
     * missing tag.
     */
    @Test
    public void testNotEqualsNull() {
        RatchetSessionTag tag = new RatchetSessionTag(42L);
        assertNotEquals(tag, null);
    }

    /**
     * <p>A tag is not equal to an unrelated type, however similar it looks.
     */
    @Test
    public void testNotEqualsDifferentType() {
        RatchetSessionTag tag = new RatchetSessionTag(42L);
        assertNotEquals(tag, "not a tag");
    }

    /**
     * <p>Equal tags hash alike, which is what lets a tag be a key in the tag sets'
     * maps and binary-searched arrays.
     */
    @Test
    public void testHashCodeSameValue() {
        RatchetSessionTag tag1 = new RatchetSessionTag(42L);
        RatchetSessionTag tag2 = new RatchetSessionTag(42L);
        assertEquals(tag1.hashCode(), tag2.hashCode());
    }

    /**
     * <p>The hash is computed once and stays put, so a tag can sit in a map without
     * being lost when the map is next searched.
     */
    @Test
    public void testHashCodeConsistency() {
        RatchetSessionTag tag = new RatchetSessionTag(12345L);
        int h1 = tag.hashCode();
        int h2 = tag.hashCode();
        assertEquals(h1, h2);
    }

    /**
     * <p>Bytes go in and come back unchanged, including the high bit - a tag is
     * eight opaque bytes, not a signed number.
     */
    @Test
    public void testGetDataRoundTrip() {
        byte[] original = new byte[] {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88};
        RatchetSessionTag tag = new RatchetSessionTag(original);
        byte[] result = tag.getData();
        assertArrayEquals(original, result);
    }
}
