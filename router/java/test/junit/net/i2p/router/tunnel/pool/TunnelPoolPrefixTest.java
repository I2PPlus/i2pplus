package net.i2p.router.tunnel.pool;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for {@link TunnelPool#poolPrefix(String, Hash)}, the prefix every
 * log message about a client pool leads with.
 * <p>Brackets in a log line are reserved for hashes: the console linkifier
 * ({@code refreshLogs.js}) turns any bracketed 8-character token into a lease
 * set link. A destination nickname is not a hash, so bracketing it produced a
 * link to a destination that does not exist - {@code Client pool [ZzzOT]}
 * rendered as a broken link on every shortfall row.
 */
public class TunnelPoolPrefixTest {

    /**
     * <p>A nickname is written bare, with no brackets around it.
     */
    @Test
    public void testNicknameIsNotBracketed() {
        assertEquals("Client pool ZzzOT", TunnelPool.poolPrefix("ZzzOT", null));
        assertEquals("Client pool IRC", TunnelPool.poolPrefix("IRC", null));
    }

    /**
     * <p>A nickname that happens to be 8 characters long is still not bracketed -
     * that is exactly the length the linkifier parses as a lease set.
     */
    @Test
    public void testEightCharacterNicknameStaysBare() {
        String line = TunnelPool.poolPrefix("ZzzOTtra", null);
        assertEquals("Client pool ZzzOTtra", line);
        assertFalse("no bracketed token for the linkifier to link: " + line,
                    line.contains("["));
    }

    /**
     * <p>With no nickname the destination hash is used, and there the brackets are
     * right: an 8-character base32 hash is a lease set, and the link goes to the
     * destination the row is about.
     */
    @Test
    public void testDestinationHashIsBracketed() {
        Hash h = hash("pool-destination");
        String line = TunnelPool.poolPrefix(null, h);
        assertEquals("Client pool [" + h.toShortBase32() + "]", line);
        assertEquals("eight characters of base32: " + line, 8, h.toShortBase32().length());
    }

    /**
     * <p>A nickname wins over the hash - it is what the operator typed and what
     * the tunnels page shows.
     */
    @Test
    public void testNicknameWinsOverTheHash() {
        Hash h = hash("another-destination");
        assertEquals("Client pool Proxy", TunnelPool.poolPrefix("Proxy", h));
    }

    /**
     * <p>A 32-byte destination hash built from a name, so each test has a hash
     * whose base32 form is stable.
     *
     * @param name the bytes to fill the hash from, padded or truncated to 32
     * @return a hash usable as a destination id
     */
    private static Hash hash(String name) {
        byte[] data = new byte[32];
        byte[] src = DataHelper.getASCII(name);
        System.arraycopy(src, 0, data, 0, Math.min(src.length, data.length));
        return new Hash(data);
    }

    /**
     * <p>A pool whose destination is not known yet still gets a prefix that says
     * so in words, rather than a bracketed "null" the linkifier would try to
     * resolve.
     */
    @Test
    public void testUnknownDestinationStillNamesThePool() {
        assertEquals("Client pool unknown destination", TunnelPool.poolPrefix(null, null));
        assertFalse(TunnelPool.poolPrefix(null, null).contains("["));
    }
}
