package net.i2p.router.util;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>The nickname cap. A destination nickname is whatever the client asked for,
 * and a torrent client names its pool after the torrent - this router has seen
 * 70-character names, and a name that long leaves no room for the sentence the
 * pool is the subject of. These tests pin the cut and the rule that it leaves no
 * marker behind.
 */
public class PeerLogFormatterNicknameTest {

    private static String fill(int n, char c) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {sb.append(c);}
        return sb.toString();
    }

    /** <p>A name at or under the cap is returned as sent, character for character. */
    @Test
    public void testShortNameIsReturnedUnchanged() {
        assertEquals("ZzzOTtra", PeerLogFormatter.nickname("ZzzOTtra"));
        String at = fill(PeerLogFormatter.NICKNAME_MAX, 'a');
        assertEquals(at, PeerLogFormatter.nickname(at));
    }

    /** <p>No nickname at all stays null - the caller picks the hash form. */
    @Test
    public void testNullStaysNull() {
        assertNull(PeerLogFormatter.nickname(null));
    }

    /**
     * <p>A long name is cut to the cap, and the cap is short enough to sit at the
     * head of a log row and leave the rest of the line for the message.
     */
    @Test
    public void testLongNameIsCutToTheCap() {
        String cut = PeerLogFormatter.nickname(fill(200, 'b'));
        assertEquals(PeerLogFormatter.NICKNAME_MAX, cut.length());
        assertTrue("[" + cut.length() + "]", cut.length() <= 32);
    }

    /**
     * <p>The cut is silent: no ellipsis, no marker. The guide bans "..." in a log
     * message, and a fake word ending reads worse than a clean one.
     */
    @Test
    public void testCutCarriesNoMarker() {
        String cut = PeerLogFormatter.nickname("Young A., Yung M. Malicious cryptography - "
                                               + "Exposing cryptovirology's future threats");
        assertFalse("[" + cut + "]", cut.contains("..."));
        assertFalse("[" + cut + "]", cut.contains("\u2026"));
    }

    /**
     * <p>A name broken after a separator does not end on one - a trailing dash or
     * underscore reads as a value cut off mid-token, and the guide wants a row
     * that reads as prose.
     */
    @Test
    public void testTrailingSeparatorIsDroppedWithTheCut() {
        String keep = fill(PeerLogFormatter.NICKNAME_MAX - 1, 'k');
        assertEquals(keep, PeerLogFormatter.nickname(keep + " - extra"));
    }

    /**
     * <p>Every separator the torrent names actually use is dropped from the cut
     * end, and nothing else is touched - a name cut on a letter keeps it.
     */
    @Test
    public void testOnlySeparatorPunctuationIsDropped() {
        String keep = fill(PeerLogFormatter.NICKNAME_MAX - 1, 'k');
        for (char c : new char[] {'-', ',', '.', '_', ' '}) {
            String cut = PeerLogFormatter.nickname(keep + c + "more");
            assertEquals("[" + c + " " + cut + "]", keep, cut);
        }
        assertEquals(keep + 'x', PeerLogFormatter.nickname(keep + "x more"));
    }
}
