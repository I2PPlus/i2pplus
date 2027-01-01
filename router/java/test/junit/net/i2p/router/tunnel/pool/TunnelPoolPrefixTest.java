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
     * <p>Runs the prefix cases; the prefix is a static function of the nickname and
     * the destination, so the instance carries no state.
     */
    public TunnelPoolPrefixTest() {}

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

    /**
     * <p>The prefix is the subject of the head's line and the head cannot be broken,
     * so a nickname at the limit the formatter allows - a torrent client naming its
     * pool after the torrent - is cut to what leaves room for the finding and its
     * measurements. The live row this caps measured 103 columns with the build-success
     * ratio off the end.
     */
    @Test
    public void thePrefixNeverOutgrowsTheHeadLine() {
        String torrent = "I2PSnark - Autodesk 3D Studio Service Pack 2";
        String prefix = TunnelPool.poolPrefix(torrent, null);
        assertTrue(prefix + " is " + prefix.length() + " cols",
                   prefix.length() <= TunnelPool.POOL_LABEL_LIMIT);
        assertTrue(prefix, prefix.endsWith("..."));
        // the widest label in a live ring, 29 columns, is cut to the budget too
        String live = TunnelPool.poolPrefix("I2PSnark - Autodesk 3D Studio", null);
        assertEquals("Client pool I2PSnark - Autodes...", live);
        assertTrue(live + " is " + live.length() + " cols",
                   live.length() <= TunnelPool.POOL_LABEL_LIMIT);
        // and the head it leads still fits the page with the widest finding beside it
        String row = live + " -> Pruned 9999 stale untested tunnels the test queue never reached";
        assertEquals(100, row.length());
    }

    /**
     * <p>A nickname that fits the budget is written whole - the cut is a bound on the
     * subject, not a licence to abbreviate every pool name.
     */
    @Test
    public void aNicknameInsideTheBudgetIsNotCut() {
        String prefix = TunnelPool.poolPrefix("I2PSnark", null);
        assertEquals("Client pool I2PSnark", prefix);
        assertFalse(prefix, prefix.contains("..."));
    }
}
