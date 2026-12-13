package net.i2p.router.web.helpers;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the search page is allowed to write to router.config. The engine name
 * arrives as a query parameter on a GET - no form, no nonce - so any page the
 * browser visits can point one at /search, and the page used to save whatever
 * string it was handed as the new default engine.
 *
 * @since 0.9.72+
 */
public class SearchHelperDefaultEngineTest {

    /** <p>Holds no state; each case passes its own facts.</p> */
    public SearchHelperDefaultEngineTest() {}

    /** <p>A real engine, different from the saved default, becomes the default.</p> */
    @Test
    public void testKnownEngineIsSaved() {
        assertTrue(SearchHelper.shouldSaveDefault("duckduckgo", "google", true));
    }

    /** <p>Asking for the engine that is already the default rewrites nothing.</p> */
    @Test
    public void testCurrentDefaultIsNotRewritten() {
        assertFalse(SearchHelper.shouldSaveDefault("google", "google", true));
    }

    /**
     * <p>A name the engine list does not hold is not saved, however different it is
     * from the current default - this is the cross-origin string that used to land
     * in router.config and come back as a menu entry.
     */
    @Test
    public void testUnknownEngineIsNotSaved() {
        assertFalse(SearchHelper.shouldSaveDefault("<script>alert(1)</script>", "google", false));
        assertFalse(SearchHelper.shouldSaveDefault("", "google", false));
    }

    /** <p>No engine asked for, nothing saved.</p> */
    @Test
    public void testNoEngineIsNotSaved() {
        assertFalse(SearchHelper.shouldSaveDefault(null, "google", true));
        assertFalse(SearchHelper.shouldSaveDefault(null, null, false));
    }
}
