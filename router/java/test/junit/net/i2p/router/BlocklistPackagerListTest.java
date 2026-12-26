package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Which blocklist file the router blames the packager for when it is missing.
 *
 * <p>The system list is the one the packager installs next to the router, so a
 * missing or empty copy is a packaging defect and is logged ungated. Every other
 * list is fetched or written at run time, and a gap there is ordinary: a feed
 * that has not been downloaded yet, a country list nobody asked for. Warning
 * about those on every reload, ungated, would be noise.
 *
 * @since 0.9.72+
 */
public class BlocklistPackagerListTest {

    /**
     * <p>Runs the blocklist-source cases; JUnit instantiates one of these per
     * test.
     */
    public BlocklistPackagerListTest() {}

    /**
     * The list shipped with the router is the packager's.
     */
    @Test
    public void testSystemListIsThePackagers() {
        assertTrue(Blocklist.isPackagerList("system"));
    }

    /**
     * A downloaded or locally maintained list is not the packager's, whatever
     * its state on disk.
     */
    @Test
    public void testOtherListsAreNotThePackagers() {
        String[] others = {Blocklist.ID_FEED, Blocklist.ID_SYBIL, Blocklist.ID_TOR,
                           "local", "country", "user", ""};
        for (String id : others)
            assertFalse("blamed the packager for " + id, Blocklist.isPackagerList(id));
    }

    /**
     * A list with no identifier at all is not the packager's either, and the
     * check does not fail on it.
     */
    @Test
    public void testNoIdentifierIsNotThePackagers() {
        assertFalse(Blocklist.isPackagerList(null));
    }
}
