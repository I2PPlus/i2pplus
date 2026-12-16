package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import net.i2p.data.Certificate;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import org.junit.Test;

/**
 * <p>Tests for the NetDb router hash-prefix filter, {@link NetDbRenderer#matchesHashPrefix}
 * and its use in {@link NetDbRenderer#filterRouters}.
 *
 * <p>The console prints a router as six base64 characters everywhere - log rows, peer
 * lists, the floodfill lists in a search failure - and that is what a reader pastes into
 * the Hash Prefix box. The filter used to decode the prefix and compare bytes, and
 * {@code Base64.decode()} returns null for anything that is not a multiple of four
 * characters, so six characters decoded to nothing and the search answered "no routers
 * found" for a router sitting in the NetDb. Matching the base64 text takes a prefix of
 * any length.
 */
public class NetDbRendererHashPrefixTest {

    /** <p>Runs the prefix filter; the renderer holds no state to set up. */
    public NetDbRendererHashPrefixTest() {}

    /** <p>Three routers, each with its own identity hash. */
    private static List<RouterInfo> routers() {
        List<RouterInfo> rv = new ArrayList<>(3);
        rv.add(router(1));
        rv.add(router(2));
        rv.add(router(3));
        return rv;
    }

    /**
     * <p>Router with a hash determined by the seed.
     *
     * @param seed varies the last public-key byte and the first two signing-key
     *             bytes, so each router gets its own hash
     * @return a RouterInfo with that identity and no addresses
     */
    private static RouterInfo router(int seed) {
        RouterIdentity ident = new RouterIdentity();
        byte[] pk = new byte[PublicKey.KEYSIZE_BYTES];
        pk[pk.length - 1] = (byte) seed;
        ident.setCertificate(new Certificate(Certificate.CERTIFICATE_TYPE_NULL, null));
        ident.setPublicKey(new PublicKey(pk));
        byte[] spk = new byte[SigningPublicKey.KEYSIZE_BYTES];
        spk[0] = (byte) seed;
        spk[1] = (byte) (seed >> 8);
        ident.setSigningPublicKey(new SigningPublicKey(spk));
        RouterInfo info = new RouterInfo();
        info.setIdentity(ident);
        return info;
    }

    /**
     * <p>Filters with every other criterion unset.
     *
     * @param routers the routers to filter
     * @param prefix the Hash Prefix box contents
     * @return the matching routers
     */
    private static List<RouterInfo> byPrefix(List<RouterInfo> routers, String prefix) {
        return NetDbRenderer.filterRouters(routers, prefix, null, null, null, null, null,
                                           null, null, null, 0, 0, ri -> null);
    }
    }

    /**
     * <p>The routers whose base64 hash begins with the prefix, computed the way the
     * test expects the filter to behave.
     *
     * @param routers the routers to check
     * @param prefix the prefix to compare
     * @return the expected matches, in the order they were given
     */
    private static List<RouterInfo> expected(List<RouterInfo> routers, String prefix) {
        List<RouterInfo> rv = new ArrayList<>(routers.size());
        for (RouterInfo ri : routers) {
            if (ri.getIdentity().getHash().toBase64().startsWith(prefix)) {rv.add(ri);}
        }
        return rv;
    }

    /**
     * <p>The regression: the six-character form the console prints, and the form a
     * reader copies out of a log row, has to find the router.
     */
    @Test
    public void sixCharacterPrefixFindsTheRouter() {
        List<RouterInfo> routers = routers();
        RouterInfo want = routers.get(1);
        String short6 = want.getIdentity().getHash().toBase64().substring(0, 6);
        assertEquals(6, short6.length());
        List<RouterInfo> hits = byPrefix(routers, short6);
        assertEquals("[" + short6 + "] matched " + hits.size() + " routers", 1, hits.size());
        assertEquals(want, hits.get(0));
    }

    /**
     * <p>Every prefix length from one character to the whole hash selects exactly the
     * routers beginning with it - the old byte comparison silently selected none below
     * four characters and all of them when the decode failed.
     */
    @Test
    public void everyPrefixLengthSelectsExactlyTheRoutersBeginningWithIt() {
        List<RouterInfo> routers = routers();
        String b64 = routers.get(0).getIdentity().getHash().toBase64();
        for (int len = 1; len <= b64.length(); len++) {
            String prefix = b64.substring(0, len);
            assertEquals("[" + prefix + "]", expected(routers, prefix), byPrefix(routers, prefix));
        }
    }

    /**
     * <p>The whole hash, padding and all, is what a peer profile file name and a
     * profile-page link carry.
     */
    @Test
    public void wholeHashWithPaddingFindsTheRouter() {
        List<RouterInfo> routers = routers();
        RouterInfo want = routers.get(2);
        String full = want.getIdentity().getHash().toBase64();
        assertTrue(full.endsWith("="));
        List<RouterInfo> hits = byPrefix(routers, full);
        assertEquals(1, hits.size());
        assertEquals(want, hits.get(0));
    }

    /**
     * <p>A prefix no router we hold begins with matches nothing. It must not fall back
     * to "everything", which is what the old code did once the prefix decoded to a
     * zero-length array.
     */
    @Test
    public void unmatchedPrefixMatchesNothing() {
        List<RouterInfo> routers = routers();
        String base = routers.get(0).getIdentity().getHash().toBase64().substring(0, 5);
        String prefix = null;
        for (char c = 'A'; c <= 'Z'; c++) {
            if (expected(routers, base + c).isEmpty()) {
                prefix = base + c;
                break;
            }
        }
        assertTrue("no unmatched 6-character prefix found", prefix != null);
        assertEquals(0, byPrefix(routers, prefix).size());
    }

    /**
     * <p>Text that is not base64 at all is a search for a hash that cannot exist, so it
     * matches nothing rather than everything.
     */
    @Test
    public void nonBase64PrefixMatchesNothing() {
        assertEquals(0, byPrefix(routers(), "!!!").size());
        assertEquals(0, byPrefix(routers(), "0x1234").size());
    }

    /**
     * <p>No prefix, an empty prefix and a blank prefix all mean "no filter", so the
     * caller gets every router. Space from a paste is trimmed and does not break a
     * matching prefix.
     */
    @Test
    public void blankPrefixMatchesEveryRouter() {
        List<RouterInfo> routers = routers();
        assertEquals(3, byPrefix(routers, null).size());
        assertEquals(3, byPrefix(routers, "").size());
        assertEquals(3, byPrefix(routers, "   ").size());
        String short6 = routers.get(0).getIdentity().getHash().toBase64().substring(0, 6);
        assertEquals(1, byPrefix(routers, " " + short6 + " ").size());
    }

    /**
     * <p>Base64 is case-sensitive and so is the prefix: a hash typed in the wrong case
     * is a different hash, and folding the case would report a router the bytes do not
     * belong to.
     */
    @Test
    public void prefixMatchingIsCaseSensitive() {
        Hash hash = router(7).getIdentity().getHash();
        String b64 = hash.toBase64();
        int at = -1;
        for (int i = 0; i < b64.length(); i++) {
            if (Character.isLetter(b64.charAt(i))) {
                at = i;
                break;
            }
        }
        assertTrue("no alphabetic character in [" + b64 + "]", at >= 0);
        char c = b64.charAt(at);
        char flip = Character.isLowerCase(c) ? Character.toUpperCase(c) : Character.toLowerCase(c);
        int end = Math.min(b64.length(), at + 6);
        String flipped = b64.substring(0, at) + flip + b64.substring(at + 1, end);
        assertFalse(NetDbRenderer.matchesHashPrefix(hash, flipped));
    }

    /**
     * <p>A router with no hash matches nothing but a blank prefix, and a blank prefix
     * matches even that router.
     */
    @Test
    public void hashlessRouterMatchesOnlyABlankPrefix() {
        assertTrue(NetDbRenderer.matchesHashPrefix(null, ""));
        assertTrue(NetDbRenderer.matchesHashPrefix(null, null));
        assertFalse(NetDbRenderer.matchesHashPrefix(null, "Amw~2k"));
        Hash hash = router(9).getIdentity().getHash();
        assertTrue(NetDbRenderer.matchesHashPrefix(hash, hash.toBase64().substring(0, 6)));
        assertFalse(NetDbRenderer.matchesHashPrefix(hash, "zzzzzz"));
    }

    /**
     * <p>The prefix is compared against the base64 form the console uses, not the
     * base32 form a destination address uses, so a b32 prefix finds no router.
     */
    @Test
    public void base32PrefixIsNotAMatch() {
        Hash hash = router(11).getIdentity().getHash();
        String b32 = hash.toBase32().substring(0, 8);
        assertFalse(NetDbRenderer.matchesHashPrefix(hash, b32));
    }
}
