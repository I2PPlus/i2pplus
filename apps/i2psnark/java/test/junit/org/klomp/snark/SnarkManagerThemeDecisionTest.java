package org.klomp.snark;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests for SnarkManager.isAvailableTheme, the config-ingress gate that
 * keeps a theme name outside the available set out of the rendered pages.
 */
public class SnarkManagerThemeDecisionTest {

    private static final String[] THEMES = {"classic", "dark", "light", "ubergine"};

    /** <p>Names in the available set pass. */
    @Test
    public void testAvailableAccepted() {
        assertTrue(SnarkManager.isAvailableTheme("dark", THEMES));
        assertTrue(SnarkManager.isAvailableTheme("ubergine", THEMES));
    }

    /** <p>Null, empty, or unknown names are rejected. */
    @Test
    public void testUnknownRejected() {
        assertFalse(SnarkManager.isAvailableTheme(null, THEMES));
        assertFalse(SnarkManager.isAvailableTheme("", THEMES));
        assertFalse(SnarkManager.isAvailableTheme("neon", THEMES));
    }

    /** <p>Breakout attempts for the JS string and class attribute contexts fail. */
    @Test
    public void testInjectionRejected() {
        assertFalse(SnarkManager.isAvailableTheme("dark\";</script>", THEMES));
        assertFalse(SnarkManager.isAvailableTheme("dark new Theme()", THEMES));
        assertFalse(SnarkManager.isAvailableTheme("DARK", THEMES));
    }

    /** <p>An empty available set accepts nothing. */
    @Test
    public void testEmptySetRejects() {
        assertFalse(SnarkManager.isAvailableTheme("dark", new String[0]));
    }
}
