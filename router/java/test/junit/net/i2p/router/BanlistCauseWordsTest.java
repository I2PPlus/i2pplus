package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The words a stored ban cause is reported as. A cause arrives from twenty-odd
 * subsystems, some of them embedding line breaks and tabs from a peer's own
 * strings, and every consumer - the log line, the banlist page, the tally row and
 * the ban log file - needs the same single-line form. The normalization was inline
 * in the method, which recompiled the pattern on each of the roughly four calls a
 * second a busy router makes.
 *
 * @since 0.9.72+
 */
public class BanlistCauseWordsTest {

    /** <p>Runs the cases; each passes its own cause string. */
    public BanlistCauseWordsTest() {}

    /** <p>Runs of whitespace collapse to one space, and the ends are trimmed.</p> */
    @Test
    public void testWhitespaceRunsCollapse() {
        assertEquals("Form nonce rejected Not in the * session queue",
                     Banlist.banCauseWords("Form nonce rejected    Not in the\n*\tsession queue   "));
    }

    /** <p>A cause that is already one line is returned unchanged.</p> */
    @Test
    public void testSingleLineCauseIsUnchanged() {
        assertEquals("Bandwidth exceeded Share: 90%",
                     Banlist.banCauseWords("Bandwidth exceeded Share: 90%"));
    }

    /**
     * <p>Nothing to say is named, never an empty string: a null cause, an empty one,
     * and a cause that is only whitespace all answer the same way.
     */
    @Test
    public void testNoCauseIsNamed() {
        assertEquals("No cause recorded", Banlist.banCauseWords(null));
        assertEquals("No cause recorded", Banlist.banCauseWords(""));
        assertEquals("No cause recorded", Banlist.banCauseWords("   \t\n\t  "));
    }
}
