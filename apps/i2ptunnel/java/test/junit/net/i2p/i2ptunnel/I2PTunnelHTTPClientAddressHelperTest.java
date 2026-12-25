package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;

/**
 * <p>The per-connection cache of address helpers the HTTP proxy collects from eepsites.
 *
 * <p>An eepsite hands us a helper in the {@code i2paddresshelper} query parameter of
 * every link on a page, and we cache it against the host name for the life of the
 * connection. The map used to be unbounded in both directions: the helper itself was
 * stored at whatever length the peer chose, and the number of host names grew until a
 * wholesale clear() threw away every helper the connection had collected, including the
 * ones its current page was linking to.
 *
 * @since 0.9.72+
 */
public class I2PTunnelHTTPClientAddressHelperTest {

    /**
     * <p>Builds nothing - the cache and the length rule are both statics needing no
     * connection.
     */
    public I2PTunnelHTTPClientAddressHelperTest() {
    }

    /**
     * <p>The ceiling is the address book's own maximum length for a base64 destination,
     * so a real destination with its padding is always cacheable.
     */
    @Test
    public void aDestinationSizedHelperIsCacheable() {
        assertTrue(I2PTunnelHTTPClient.cacheableAddressHelper(
                repeat('a', I2PTunnelHTTPClient.MAX_AHELPER_LENGTH)));
        assertTrue(I2PTunnelHTTPClient.cacheableAddressHelper("a.b32.i2p"));
        assertTrue(I2PTunnelHTTPClient.cacheableAddressHelper(""));
    }

    /**
     * <p>One character past the destination ceiling is not a destination at all, it is
     * filler the peer chose, and holding it costs the connection memory for as long as
     * the connection lives.
     */
    @Test
    public void aHelperPastTheDestinationCeilingIsNotCacheable() {
        assertFalse(I2PTunnelHTTPClient.cacheableAddressHelper(
                repeat('a', I2PTunnelHTTPClient.MAX_AHELPER_LENGTH + 1)));
        assertFalse(I2PTunnelHTTPClient.cacheableAddressHelper(repeat('a', 64 * 1024)));
    }

    /**
     * <p>The map stops growing at the cap instead of holding every host name a peer
     * invents, and what goes is the oldest entry, not the whole cache.
     */
    @Test
    public void theCacheIsBoundedAndKeepsTheNewestEntries() {
        Map<String, String> cache = I2PTunnelHTTPClient.newAddressHelperCache();
        int max = I2PTunnelHTTPClient.MAX_AHELPER_ENTRIES;
        for (int i = 0; i <= max; i++)
            cache.put("host" + i, "helper" + i);
        assertEquals(max, cache.size());
        assertNull(cache.get("host0"));
        assertNotNull(cache.get("host1"));
        assertNotNull(cache.get("host" + max));
    }

    /**
     * <p>Least-recently-used, not insertion order: a helper the connection has just used
     * stays while one it has not touches goes, so the helpers a page keeps linking to
     * survive a burst of new ones.
     */
    @Test
    public void aUsedHelperOutlivesAnUnusedOne() {
        Map<String, String> cache = I2PTunnelHTTPClient.newAddressHelperCache();
        int max = I2PTunnelHTTPClient.MAX_AHELPER_ENTRIES;
        for (int i = 0; i < max; i++)
            cache.put("host" + i, "helper" + i);
        assertNotNull(cache.get("host0"));
        cache.put("host" + max, "helper" + max);
        assertNotNull(cache.get("host0"));
        assertNull(cache.get("host1"));
    }

    /**
     * <p>The first helper a host name gets is the one kept - a later one from the same
     * eepsite is reported as a conflict, not stored over the trusted value - and the
     * call is atomic, so two threads collecting the same name cannot both believe they
     * were first.
     */
    @Test
    public void theFirstHelperForAHostNameWins() {
        Map<String, String> cache = I2PTunnelHTTPClient.newAddressHelperCache();
        assertNull(cache.putIfAbsent("host", "first"));
        assertEquals("first", cache.putIfAbsent("host", "second"));
        assertEquals("first", cache.get("host"));
    }

    /**
     * <p>Repeats a character into a string of the given length.
     *
     * @param c the character to repeat
     * @param count number of characters in the result
     * @return a string {@code count} characters long
     */
    private static String repeat(char c, int count) {
        StringBuilder buf = new StringBuilder(count);
        for (int i = 0; i < count; i++)
            buf.append(c);
        return buf.toString();
    }
}
