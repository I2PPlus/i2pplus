package net.i2p.crypto;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

/**
 * <p>How a log row names a keystore's location.
 *
 * <p>The keystore rows printed {@code File.getAbsolutePath()}, so the console's startup
 * rows on a live router on 2026-12-30 read {@code Certificate in key store
 * /home/i2p/.i2p/PrivateKeys/keystore/console.ks expires in 170 days} - the install
 * directory and the account that owns it, on a row whose advice is to delete that file.
 * A pasted log then carries one machine's layout, and every example written from it is
 * pinned to that install. Under the config directory the row names the path relative to
 * it, which is the part a reader can act on; anywhere else the absolute path stays,
 * because a keystore outside the config directory is a fact about that install and the
 * row should say so.
 *
 * <p>The rule is one choice over two arguments, so these cases run it directly - no
 * context, no keystore, no certificate.
 *
 * @since 0.9.72+
 */
public class KeyStoreDisplayPathTest {

    /** <p>Runs the cases; each builds its own file and base directory. */
    public KeyStoreDisplayPathTest() {
        super();
    }

    /** <p>The config directory of a standard install, as the router sees it.</p> */
    private static final String CONFIG = File.separator + "home" + File.separator + "i2p" +
                                         File.separator + ".i2p";

    /**
     * <p>A keystore in the config directory is named from the config directory down: the
     * advice on the row is to delete or renew that file, and a reader who knows where
     * their own config directory is can find it without being told where someone else's
     * home directory is.
     */
    @Test
    public void aKeystoreInTheConfigDirectoryIsNamedRelatively() {
        File ks = new File(CONFIG + File.separator + "PrivateKeys" + File.separator + "keystore" +
                           File.separator + "console.ks");
        assertEquals("PrivateKeys" + File.separator + "keystore" + File.separator + "console.ks",
                     KeyStoreUtil.displayPath(ks, CONFIG));
    }

    /**
     * <p>The rendered location carries no home directory and no account name - the whole
     * point of the choice. This is the regression: the live row put the account in the
     * log for a fact about a certificate.
     */
    @Test
    public void theLocationCarriesNoInstallPrefix() {
        File ks = new File(CONFIG + File.separator + "PrivateKeys" + File.separator + "keystore" +
                           File.separator + "console.ks");
        String shown = KeyStoreUtil.displayPath(ks, CONFIG);
        assertFalse("no absolute path: " + shown, shown.startsWith(File.separator));
        assertFalse("no home directory: " + shown, shown.contains("home"));
    }

    /**
     * <p>A config directory written with a trailing separator is the same directory, and
     * the location must not come back with a leading separator or an empty first
     * segment.
     */
    @Test
    public void aTrailingSeparatorOnTheBaseChangesNothing() {
        File ks = new File(CONFIG + File.separator + "router.config");
        assertEquals(KeyStoreUtil.displayPath(ks, CONFIG),
                     KeyStoreUtil.displayPath(ks, CONFIG + File.separator));
    }

    /**
     * <p>A sibling directory whose name starts with the config directory's name is not
     * inside it. Matching the bare prefix would render {@code 2/router.config} - a
     * location that looks relative and resolves to nothing.
     */
    @Test
    public void aSiblingSharingTheBaseNameStaysAbsolute() {
        File ks = new File(CONFIG + "2" + File.separator + "router.config");
        String shown = KeyStoreUtil.displayPath(ks, CONFIG);
        assertTrue("an absolute path for a file outside the base: " + shown,
                   shown.startsWith(File.separator));
        assertEquals(ks.getAbsolutePath(), shown);
    }

    /**
     * <p>A keystore somewhere else keeps its absolute path. The relative form would
     * claim a relationship to the config directory that does not exist, and the reader
     * needs the real location to find the file at all.
     */
    @Test
    public void aKeystoreElsewhereKeepsItsAbsolutePath() {
        File ks = new File(File.separator + "etc" + File.separator + "i2p" + File.separator +
                           "console.ks");
        assertEquals(ks.getAbsolutePath(), KeyStoreUtil.displayPath(ks, CONFIG));
    }

    /**
     * <p>No base to be relative to is not a reason to print nothing: with a null or empty
     * config directory the absolute path is the only honest answer.
     */
    @Test
    public void noBaseStillNamesTheFile() {
        File ks = new File(CONFIG + File.separator + "router.config");
        assertEquals(ks.getAbsolutePath(), KeyStoreUtil.displayPath(ks, null));
        assertEquals(ks.getAbsolutePath(), KeyStoreUtil.displayPath(ks, ""));
    }

    /**
     * <p>The location is never empty - a row that ends on nothing after "Keystore:" is
     * dead text, and every caller concatenates the value straight onto its segments.
     */
    @Test
    public void theLocationIsNeverEmpty() {
        for (String base : new String[] {CONFIG, CONFIG + File.separator, null, "" }) {
            String shown = KeyStoreUtil.displayPath(new File(CONFIG, "console.ks"), base);
            assertTrue("empty location for base " + base, shown.length() > 0);
        }
    }
}
