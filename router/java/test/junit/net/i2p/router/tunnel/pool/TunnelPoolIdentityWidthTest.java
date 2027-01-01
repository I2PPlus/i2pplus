package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import net.i2p.router.util.PeerLogFormatter;

/**
 * <p>The width of a pool or tunnel identity. A torrent client names its pool after
 * the torrent, and that name is the subject of every pool row, so an unbounded
 * nickname pushes the row off the end of the line - the widest row in a live
 * ring was 183 characters, and the nickname was all but the last few of them.
 * These tests pin the cap on both identity forms and the rule that only the
 * hash is bracketed, since the console linkifier reads a bracketed token as a
 * lease set.
 */
public class TunnelPoolIdentityWidthTest {

    /**
     * <p>Runs the identity-width cases; every form under test is a static function of
     * the nickname and the destination, so the instance carries no state.
     */
    public TunnelPoolIdentityWidthTest() {}

    /** <p>A destination all the cases share; its short base32 form is stable. */
    private static final Hash DEST = new Hash(new byte[32]);

    /**
     * <p>A nickname of {@code n} copies of {@code c}, longer than any cap allows.
     *
     * @param n how many characters to build
     * @param c the character to fill with
     * @return the name to hand to the formatter
     */
    private static String fill(int n, char c) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {sb.append(c);}
        return sb.toString();
    }

    /**
     * <p>A pool prefix is "Client pool " plus the name, and the name is capped, so
     * the prefix leaves room on the line for the sentence it heads. The cap is the
     * log page less the arrow and the widest finding a pool writes - not the 32
     * characters the formatter alone allows, which left 44 columns of subject before
     * a single word of the finding.
     */
    @Test
    public void testPoolPrefixCapsTheNickname() {
        String prefix = TunnelPool.poolPrefix(fill(70, 'n'), DEST);
        assertTrue("[" + prefix + "]", prefix.startsWith("Client pool "));
        assertTrue("[" + prefix.length() + "]", prefix.length() <= TunnelPool.POOL_LABEL_LIMIT);
        // the cut is marked, so a reader sees the name was shortened
        assertTrue("[" + prefix + "]", prefix.endsWith("..."));
        // and the head it leads still fits the page beside the widest finding
        String head = prefix + " -> Pruned 9999 stale untested tunnels the test queue never reached";
        assertTrue("[" + head.length() + "]", head.length() <= 100);
    }

    /** <p>A short nickname is shown as the client sent it, and no hash is added. */
    @Test
    public void testPoolPrefixKeepsAShortNickname() {
        assertEquals("Client pool ZzzOTtra", TunnelPool.poolPrefix("ZzzOTtra", DEST));
    }

    /**
     * <p>With no nickname the prefix names the destination, bracketed, because
     * there the console link is the right one.
     */
    @Test
    public void testPoolPrefixFallsBackToTheHash() {
        String want = "Client pool [" + DEST.toShortBase32() + "]";
        assertEquals(want, TunnelPool.poolPrefix(null, DEST));
    }

    /**
     * <p>The tunnel's own name brackets the hash alone. A pair holding a nickname
     * and a hash is read by the linkifier as one lease set that does not exist,
     * which is the shape the old form used.
     */
    @Test
    public void testTunnelNameBracketsOnlyTheHash() {
        TunnelCreatorConfig cfg = new TunnelCreatorConfig(null, 3, true, DEST) {};
        cfg.setDestinationNickname("Cryptography Collection");
        String name = cfg.toShortName();
        String want = " Cryptography Collection [" + DEST.toShortBase32() + "]";
        assertEquals(want, name);
        assertFalse("[" + name + "]", name.contains(" / "));
    }

    /**
     * <p>A long nickname in a tunnel name is capped too, and the hash still fits
     * beside it - the identity a reader greps for survives the cut.
     */
    @Test
    public void testTunnelNameCapsALongNickname() {
        TunnelCreatorConfig cfg = new TunnelCreatorConfig(null, 3, false, DEST) {};
        cfg.setDestinationNickname(fill(70, 'n'));
        String name = cfg.toShortName();
        // a leading space, the cap, then " [hash]" - the identity a reader greps
        // for, kept whole
        int bound = 1 + PeerLogFormatter.NICKNAME_MAX + " [abcdefgh]".length();
        assertTrue("[" + name.length() + "]", name.length() <= bound);
        assertTrue("[" + name + "]", name.endsWith("[" + DEST.toShortBase32() + "]"));
    }

    /** <p>An exploratory tunnel has no destination to name, so it says nothing. */
    @Test
    public void testExploratoryTunnelNamesNothing() {
        assertEquals("", new TunnelCreatorConfig(null, 3, false, null) {}.toShortName());
    }

    /**
     * <p>The prefixed form carries the same name, so the two cannot drift apart,
     * and it stays inside the guide's width with a 70-character nickname.
     */
    @Test
    public void testShortStringUsesTheSameCappedName() {
        TunnelCreatorConfig cfg = new TunnelCreatorConfig(null, 3, true, DEST) {};
        cfg.setDestinationNickname(fill(70, 'n'));
        String line = cfg.toShortString();
        assertTrue("[" + line + "]", line.startsWith("Inbound Client tunnel "));
        assertTrue("[" + line + "]", line.endsWith("[" + DEST.toShortBase32() + "]"));
        assertTrue("[" + line.length() + "]", line.length() <= 90);
    }

    /**
     * <p>The settings form the pool prefix is built from carries the nickname as
     * sent - the cap belongs to the formatter, not to the stored setting, so a
     * client's own name is never rewritten.
     */
    @Test
    public void testSettingsKeepTheFullName() {
        String long_ = fill(70, 'n');
        TunnelPoolSettings s = new TunnelPoolSettings(DEST, false);
        s.setDestinationNickname(long_);
        assertEquals(long_, s.getDestinationNickname());
    }
}
