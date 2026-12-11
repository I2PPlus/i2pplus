package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import net.i2p.data.Base64;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.util.OrderedProperties;

import org.junit.Test;

/**
 * <p>How the introducer slots of a published address are read.
 *
 * <p>A slot is usable only if it names the introducer by router hash - we relay
 * over SSU2, so a slot carrying a host, a port and a key but no hash names
 * nothing we can ask to relay for us. Tags, expirations and hashes are parallel
 * arrays and the array length is the introducer count, so a peer that numbers
 * its slots with a gap has to be compacted with every array shifted: otherwise a
 * tag ends up paired with a different introducer's hash and we ask the wrong
 * router to relay.
 *
 * @since 0.9.72+
 */
public class UDPAddressIntroducerTest {

    /**
     * <p>JUnit builds one instance per test method; every address under test is
     * built inside the method that checks it.
     */
    public UDPAddressIntroducerTest() {
    }

    /**
     * <p>One introducer slot named by hash, with its expiration read as seconds
     * and held as ms since epoch.
     */
    @Test
    public void aSlotNamedByHashIsParsed() {
        Hash h = hash(1);
        UDPAddress addr = new UDPAddress(address("SSU2", "iexp0", "1700000000",
                                                 "ih0", b64(h.getData()), "itag0", "77"));
        assertEquals(1, addr.getIntroducerCount());
        assertEquals(77, addr.getIntroducerTag(0));
        assertEquals(h, addr.getIntroducerHash(0));
        assertEquals(1700000000000L, addr.getIntroducerExpiration(0));
    }

    /**
     * <p>A slot that names an introducer only by host, port and key is not a
     * slot we can relay through, so it is not counted.
     */
    @Test
    public void aSlotWithNoHashIsNotAnIntroducer() {
        UDPAddress addr = new UDPAddress(address("SSU", "ihost0", "1.2.3.4",
                                                 "ikey0", b64(new byte[32]),
                                                 "iport0", "8888", "itag0", "55"));
        assertEquals(0, addr.getIntroducerCount());
    }

    /**
     * <p>A peer that numbers its slots with a gap leaves a hole in the middle of
     * the arrays. Compaction has to shift the hash and the expiration with the
     * tag, or the second slot is asked to relay under the first slot's hash.
     */
    @Test
    public void aGapInTheNumberingKeepsTagsAndHashesAligned() {
        Hash h0 = hash(2);
        Hash h2 = hash(3);
        RouterAddress ra = address("SSU2", "ih0", b64(h0.getData()), "ih2", b64(h2.getData()),
                                   "itag0", "11", "itag2", "33");
        UDPAddress addr = new UDPAddress(ra);
        assertEquals(2, addr.getIntroducerCount());
        assertEquals(33, addr.getIntroducerTag(1));
        assertEquals(h2, addr.getIntroducerHash(1));
    }

    /**
     * <p>A hash with no relay tag beside it is not an active slot.
     */
    @Test
    public void aHashWithoutATagIsNotAnIntroducer() {
        UDPAddress addr = new UDPAddress(address("SSU2", "ih0", b64(hash(4).getData())));
        assertEquals(0, addr.getIntroducerCount());
    }

    /**
     * <p>A slot whose hash will not decode is dropped rather than counted with a
     * null hash.
     */
    @Test
    public void aMalformedHashIsDropped() {
        UDPAddress addr = new UDPAddress(address("SSU2", "ih0", "!!!not base64!!!",
                                                 "itag0", "9"));
        assertEquals(0, addr.getIntroducerCount());
    }

    /**
     * <p>An SSU2 peer published under the older address style name is parsed the
     * same way, so long as its slots carry hashes.
     */
    @Test
    public void anAddressUnderTheOlderStyleIsParsedWhenItCarriesHashes() {
        OrderedProperties props = new OrderedProperties();
        props.setProperty("ih0", b64(hash(5).getData()));
        props.setProperty("itag0", "21");
        props.setProperty("v", "2");
        UDPAddress addr = new UDPAddress(new RouterAddress("SSU", props, 7));
        assertEquals(1, addr.getIntroducerCount());
        assertEquals(21, addr.getIntroducerTag(0));
    }

    /**
     * <p>An invalid address has no introducers and says so in its own words.
     */
    @Test
    public void anInvalidAddressHasNoIntroducers() {
        UDPAddress addr = new UDPAddress(null);
        assertEquals(0, addr.getIntroducerCount());
        assertTrue(addr.toString(), addr.toString().contains("autodetect"));
    }

    /**
     * <p>A published address in the given style carrying the given options.
     *
     * @param style the transport style name, SSU or SSU2
     * @param kv alternating option key and value, in sorted key order
     * @return the address, with no host or port
     */
    private static RouterAddress address(String style, String... kv) {
        OrderedProperties props = new OrderedProperties();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            props.setProperty(kv[i], kv[i + 1]);
        }
        return new RouterAddress(style, props, 7);
    }

    /**
     * <p>A router hash filled with one byte, so two calls with different values
     * give different hashes.
     *
     * @param b the fill byte
     * @return a 32-byte hash
     */
    private static Hash hash(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) b;
        data[Hash.HASH_LENGTH - 1] = (byte) b;
        return Hash.create(data);
    }

    /**
     * <p>A hash or key as it appears in an address option.
     *
     * @param data the bytes to encode
     * @return the base-64 form
     */
    private static String b64(byte[] data) {
        return Base64.encode(data);
    }
}
