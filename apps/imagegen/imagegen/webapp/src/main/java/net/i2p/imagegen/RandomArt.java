package net.i2p.imagegen;

// License: BSD-2-Clause. See docs/LICENSES.md

import net.i2p.data.DataHelper;

/**
 * <p>Draw an ASCII-Art representing the fingerprint so human brain can
 * profit from its built-in pattern recognition ability.
 * This technique is called "random art" and can be found in some
 * scientific publications like this original paper.
 *
 * "Hash Visualization: a New Technique to improve Real-World Security",
 * Perrig A. and Song D., 1999, International Workshop on Cryptographic
 * Techniques and E-Commerce (CrypTEC '99)
 * sparrow.ece.cmu.edu/~adrian/projects/validation/validation.pdf
 *
 * The subject came up in a talk by Dan Kaminsky, too.
 *
 * If you see the picture is different, the key is different.
 * If the picture looks the same, you still know nothing.
 *
 * The algorithm used here is a worm crawling over a discrete plane,
 * leaving a trace (augmenting the field) everywhere it goes.
 * Movement is taken from dgst_raw 2bit-wise.  Bumping into walls
 * makes the respective movement vector be ignored for this turn.
 * Graphs are not unambiguous, because circles in graphs can be
 * walked in either direction.
 *
 * @since 0.9.25
 */
public class RandomArt {

    /**
     * <p>The field geometry, the glyph strings and the render() entry points are all
     * static, so an instance carries no state of its own.
     */
    public RandomArt() {}

    /** <p>Base of the symbol field values. */
    private static final int    FLDBASE     = 11;
    /** <p>Height of the symbol field. */
    private static final int    FLDSIZE_Y   = FLDBASE;
    /** <p>Width of the symbol field. */
    private static final int    FLDSIZE_X   = FLDBASE;
    /** <p>Characters of the ASCII symbol field. */
    private static final String A_augmentation_string = " .o+=*BOX@%&#/^SE";
    /** <p>Characters of the Unicode symbol field. */
    private static final String U_augmentation_string = " \u265a\u265e\u265c\u2618" +
                                                         "\u2665\u2605\u2622\u265f" +
                                                         "\u2666\u2685\u262f\u263b" +
                                                         "\u2691\u265b\u2663\u2660";

    /** <p>ASCII box border, top. */
    private static final char A_BOX_TOP = ' ';
    /** <p>ASCII box border, bottom. */
    private static final char A_BOX_BOTTOM = ' ';
    /** <p>ASCII box border, left. */
    private static final char A_BOX_LEFT = ' ';
    /** <p>ASCII box border, right. */
    private static final char A_BOX_RIGHT = ' ';
    /** <p>ASCII box border, top left. */
    private static final char A_BOX_TL = ' ';
    /** <p>ASCII box border, top right. */
    private static final char A_BOX_TR = ' ';
    /** <p>ASCII box border, bottom left. */
    private static final char A_BOX_BL = ' ';
    /** <p>ASCII box border, bottom right. */
    private static final char A_BOX_BR = ' ';

    /** <p>Unicode box border, top. */
    private static final char U_BOX_TOP = '\u0020';
    /** <p>Unicode box border, bottom. */
    private static final char U_BOX_BOTTOM = '\u0020';
    /** <p>Unicode box border, left. */
    private static final char U_BOX_LEFT = '\u0020';
    /** <p>Unicode box border, right. */
    private static final char U_BOX_RIGHT = '\u0020';
    /** <p>Unicode box border, top left. */
    private static final char U_BOX_TL = '\u0020';
    /** <p>Unicode box border, top right. */
    private static final char U_BOX_TR = '\u0020';
    /** <p>Unicode box border, bottom left. */
    private static final char U_BOX_BL = '\u0020';
    /** <p>Unicode box border, bottom right. */
    private static final char U_BOX_BR = '\u0020';

    /**
     * <p>Render a digest as the dr randomness "random art" block.
     *
     * @param dgst_raw the data to be visualized, recommend 64 bytes or less
     * @param key_type output in the first line, recommend 6 chars or less
     * @param key_size output in the first line
     * @param prefix if non-null, prepend to every line
     * @param unicode true to draw with Unicode box characters, not ASCII ones
     * @param html true to emit coloured div/pre HTML with a span per cell
     * @return the rendered random art, HTML when html is true, else plain text
     */
    public static String gnutls_key_fingerprint_randomart(final byte[] dgst_raw,
                    final String key_type,
                    final int key_size,
                    final String prefix,
                    final boolean unicode,
                    final boolean html)
    {
        final String augmentation_string = unicode ? U_augmentation_string : A_augmentation_string;
        final char BOX_TOP = unicode ? U_BOX_TOP : A_BOX_TOP;
        final char BOX_BOTTOM = unicode ? U_BOX_BOTTOM : A_BOX_BOTTOM;
        final char BOX_LEFT = unicode ? U_BOX_LEFT : A_BOX_LEFT;
        final char BOX_RIGHT = unicode ? U_BOX_RIGHT : A_BOX_RIGHT;
        final char BOX_TL = unicode ? U_BOX_TL : A_BOX_TL;
        final char BOX_TR = unicode ? U_BOX_TR : A_BOX_TR;
        final char BOX_BL = unicode ? U_BOX_BL : A_BOX_BL;
        final char BOX_BR = unicode ? U_BOX_BR : A_BOX_BR;
        final String NL = System.getProperty("line.separator");

        final int dgst_raw_len = dgst_raw.length;
        final byte[][] field = new byte[FLDSIZE_X][FLDSIZE_Y];
        final byte[][] color = new byte[FLDSIZE_X][FLDSIZE_Y];
        final int len = augmentation_string.length() - 1;
        int prefix_len = 0;

        if (prefix != null)
            prefix_len = prefix.length();

        int x = FLDSIZE_X / 2;
        int y = FLDSIZE_Y / 2;

        /* process raw key */
        for (int i = 0; i < dgst_raw_len; i++) {
            int input;
            /* each byte conveys four 2-bit move commands */
            input = dgst_raw[i];
            for (int b = 0; b < 4; b++) {
                /* evaluate 2 bit, rest is shifted later */
                x += ((input & 0x1) != 0) ? 1 : -1;
                y += ((input & 0x2) != 0) ? 1 : -1;

                /* assure we are still in bounds */
                x = Math.max(x, 0);
                y = Math.max(y, 0);
                x = Math.min(x, FLDSIZE_X - 1);
                y = Math.min(y, FLDSIZE_Y - 1);

                /* augment the field */
                if ((field[x][y] & 0xff) < len - 2)
                    field[x][y]++;
                color[x][y] = (byte) i;
                input = input >> 2;
            }
        }

        /* mark starting point and end point */
        field[FLDSIZE_X / 2][FLDSIZE_Y / 2] = (byte) (len - 1);
        field[x][y] = (byte) len;

        final String size_txt;
        if (key_size > 0 && !html)
            size_txt = String.format("%4d", key_size);
        else
            size_txt = "";

        /* fill in retval */
        StringBuilder retval = new StringBuilder(1024);
        long base = 0;
        if (html) {
            // Pick a color base. We use the first 3 bytes of the data,
            // but normalize by 75% since we're designed for a white background.
            int clen = Math.min(3, dgst_raw_len);
            byte[] cbase = new byte[clen];
            for (int i = 0; i < clen; i++) {
                cbase[i] = (byte) ((dgst_raw[i] & 0xff) * 5 / 8);
            }
            base = DataHelper.fromLong(cbase, 0, clen);
            retval.append("<div id=container style=\"color:#").append(getColor(base, 0)).append("\"><pre>\n");
        }
        if (prefix_len > 0 && !html)
            retval.append(String.format("%s" + BOX_TL + BOX_TOP + BOX_TOP + "[%4s%s ]", prefix, key_type, size_txt));
        else if (prefix_len > 0)
            retval.append(String.format("%s" + BOX_TL + BOX_TOP + BOX_TOP + "<span id=title>[%4s%s ]</span>", prefix, key_type, size_txt));
        else if (!html)
            retval.append(String.format("" + BOX_TL + BOX_TOP + BOX_TOP + "[%4s%s ]", key_type, size_txt));
        else
            retval.append(String.format("" + BOX_TL + BOX_TOP + BOX_TOP + "<span id=title>[%4s%s ]</span>", key_type, size_txt));
        /* output upper border */
        for (int i = 0; i < FLDSIZE_X - Math.max(key_type.length(), 4) - 9; i++)
        retval.append(BOX_TOP);
        retval.append(BOX_TR);
        if (html)
            retval.append("\n");
        else
            retval.append(NL);

        if (prefix_len > 0) {
            retval.append(prefix);
        }

        /* output content */
        for (y = 0; y < FLDSIZE_Y; y++) {
            retval.append(BOX_LEFT);
            for (x = 0; x < FLDSIZE_X; x++) {
                int idx = Math.min(field[x][y], len);
                if (html && idx != 0)
                    retval.append("<span style=\"color: #").append(getColor(base, color[x][y] & 0xff)).append("\">");
                else if (html)
                    retval.append("<span class=spacer>");
                retval.append(augmentation_string.charAt(idx));
                if (html)
                    retval.append("</span>");
            }
            retval.append(BOX_RIGHT);
            retval.append(NL);

            if (prefix_len > 0) {
                retval.append(prefix);
            }
        }

        /* output lower border */
        retval.append(BOX_BL);
        for (int i = 0; i < FLDSIZE_X; i++)
        retval.append(BOX_BOTTOM);
        retval.append(BOX_BR);
        retval.append(NL);
        if (html)
            retval.append("</pre>\n</div>\n");
        return retval.toString();
    }

    /**
     * <p>Chooses the color for a value.
     *
     * @param base the value to color
     * @param mod the modulus applied first
     * @return the color name
     */
    private static String getColor(long base, int mod) {
        if (mod != 0) {
            base += mod * (5 * 256 * 256L);
        }
        if (base > 0xffffff || base < 0)
            base &= 0xffffff;
        return String.format("%06x", base);
        }

        /**
         * <p>Print a sample random art rendering, as an HTML page.
         *
         * @param args ignored; the sample digest is fixed in the body
         */
        public static void main(String[] args) {
            try {
                boolean uni = true;
                boolean html = true;
                if (html) {
                    System.out.println("<!DOCTYPE html>\n<html lang=en>\n<head>");
                    System.out.println("<meta http-equiv=\"Content-Type\" content=\"text/html; charset=utf-8\">");
                    System.out.println("<meta name=viewport content=\"width=device-width, initial-scale=1\">");
                    System.out.println("<title>Random Art</title>");
                    System.out.println("</head>\n<body>\n");
                }
                byte[] b = new byte[16];
                net.i2p.util.RandomSource.getInstance().nextBytes(b);
                String art = gnutls_key_fingerprint_randomart(b, "SHA", 128, null, uni, html);
                System.out.println(art);
                System.out.println("");
                b = new byte[32];
                for (int i = 0; i < 5; i++) {
                    net.i2p.util.RandomSource.getInstance().nextBytes(b);
                    art = gnutls_key_fingerprint_randomart(b, "XSHA", 256, null, uni, html);
                    System.out.println(art);
                    System.out.println("");
                }
                b = new byte[48];
                net.i2p.util.RandomSource.getInstance().nextBytes(b);
                art = gnutls_key_fingerprint_randomart(b, "XXSHA", 384, null, uni, html);
                System.out.println(art);
                System.out.println("");
                b = new byte[64];
                net.i2p.util.RandomSource.getInstance().nextBytes(b);
                art = gnutls_key_fingerprint_randomart(b, "XXXSHA", 512, null, uni, html);
                System.out.println(art);
                if (html)
                    System.out.println("\n</body>\n</html>");
            } catch (RuntimeException e) {
                e.printStackTrace();
            }
        }
}
