package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

/**
 * <p>How a log row names a file's location.
 *
 * <p>Rows that printed {@code File.getAbsolutePath()} put the install directory, and
 * with it the account that owns it, into a log an operator pastes into the console or
 * a help ticket - the console's keystore rows on a live router on 2026-12-30 read
 * {@code Certificate in key store /home/i2p/.i2p/PrivateKeys/keystore/console.ks
 * expires in 170 days}. That is a fact about one machine and nothing about the
 * certificate, and it pins every example written from such a log to that install.
 * Under the config directory the row names the path relative to it, which is the part
 * a reader can act on; under the install directory it names it from there, since a list
 * or a key the packager put next to the router is found the same way; anywhere else the
 * absolute path stays, because a file outside both is a fact about that install and the
 * row should say so.
 *
 * <p>The rule is one choice over two arguments, so these cases run it directly - no
 * context, no file on disk.
 *
 * @since 0.9.72+
 */
public class FileDisplayPathTest {

    /** <p>Runs the cases; each builds its own file and base directory. */
    public FileDisplayPathTest() {
        super();
    }

    /** <p>The config directory of a standard install, as the router sees it.</p> */
    private static final String CONFIG = File.separator + "home" + File.separator + "i2p" +
                                         File.separator + ".i2p";

    /**
     * <p>A file in the config directory is named from the config directory down: the
     * advice on the row is to delete or renew that file, and a reader who knows where
     * their own config directory is can find it without being told where someone else's
     * home directory is.
     */
    @Test
    public void aFileInTheConfigDirectoryIsNamedRelatively() {
        File ks = new File(CONFIG + File.separator + "PrivateKeys" + File.separator + "keystore" +
                           File.separator + "console.ks");
        assertEquals("PrivateKeys" + File.separator + "keystore" + File.separator + "console.ks",
                     FileUtil.displayPath(ks, CONFIG));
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
        String shown = FileUtil.displayPath(ks, CONFIG);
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
        assertEquals(FileUtil.displayPath(ks, CONFIG),
                     FileUtil.displayPath(ks, CONFIG + File.separator));
    }

    /**
     * <p>A sibling directory whose name starts with the config directory's name is not
     * inside it. Matching the bare prefix would render {@code 2/router.config} - a
     * location that looks relative and resolves to nothing.
     */
    @Test
    public void aSiblingSharingTheBaseNameStaysAbsolute() {
        File ks = new File(CONFIG + "2" + File.separator + "router.config");
        String shown = FileUtil.displayPath(ks, CONFIG);
        assertTrue("an absolute path for a file outside the base: " + shown,
                   shown.startsWith(File.separator));
        assertEquals(ks.getAbsolutePath(), shown);
    }

    /**
     * <p>A file somewhere else keeps its absolute path. The relative form would claim a
     * relationship to the config directory that does not exist, and the reader needs the
     * real location to find the file at all.
     */
    @Test
    public void aFileElsewhereKeepsItsAbsolutePath() {
        File ks = new File(File.separator + "etc" + File.separator + "i2p" + File.separator +
                           "console.ks");
        assertEquals(ks.getAbsolutePath(), FileUtil.displayPath(ks, CONFIG));
    }

    /**
     * <p>No base to be relative to is not a reason to print nothing: with a null or empty
     * config directory the absolute path is the only honest answer.
     */
    @Test
    public void noBaseStillNamesTheFile() {
        File ks = new File(CONFIG + File.separator + "router.config");
        assertEquals(ks.getAbsolutePath(), FileUtil.displayPath(ks, null));
        assertEquals(ks.getAbsolutePath(), FileUtil.displayPath(ks, ""));
    }

    /**
     * <p>The location is never empty - a row that ends on nothing after its label is dead
     * text, and every caller concatenates the value straight onto its segments.
     */
    @Test
    public void theLocationIsNeverEmpty() {
        for (String base : new String[] {CONFIG, CONFIG + File.separator, null, "" }) {
            String shown = FileUtil.displayPath(new File(CONFIG, "console.ks"), base);
            assertTrue("empty location for base " + base, shown.length() > 0);
        }
    }

    /** <p>An install directory of a standard install, as the router sees it. */
    private static final String INSTALL = File.separator + "home" + File.separator + "i2p" +
                                          File.separator + "i2p";

    /**
     * <p>A file the packager installed next to the router is named from the install
     * directory down. Its absolute path is the one form that leaks the account the router
     * runs as, and the reader finds the file by looking in their own install directory,
     * which is what the shortened form tells them to open.
     */
    @Test
    public void aFileInstalledWithTheRouterIsNamedFromTheInstall() {
        File bl = new File(INSTALL + File.separator + "blocklist.txt");
        assertEquals("blocklist.txt", FileUtil.displayPath(bl, CONFIG, INSTALL));
    }

    /**
     * <p>A file under both directories is named from the config directory: the reader's own
     * files are what those rows are about, and naming one file two ways in two rows is
     * worse than naming it one way.
     */
    @Test
    public void theConfigDirectoryIsTriedFirst() {
        File cfg = new File(CONFIG + File.separator + "router.config");
        assertEquals("router.config", FileUtil.displayPath(cfg, CONFIG, File.separator + "home"));
    }

    /**
     * <p>A file under neither directory keeps its absolute path - a relative form would
     * claim a relationship to one of them that does not exist, and the reader needs the
     * real location to find the file at all.
     */
    @Test
    public void aFileUnderNeitherDirectoryKeepsItsAbsolutePath() {
        File bl = new File(File.separator + "etc" + File.separator + "blocklist.txt");
        assertEquals(bl.getAbsolutePath(), FileUtil.displayPath(bl, CONFIG, INSTALL));
    }

    /**
     * <p>No install directory to fall back on is not a reason to print nothing: the config
     * directory is still tried, and a file outside it keeps its absolute path.
     */
    @Test
    public void noInstallDirectoryChangesNothingForOtherFiles() {
        File bl = new File(INSTALL + File.separator + "blocklist.txt");
        assertEquals(bl.getAbsolutePath(), FileUtil.displayPath(bl, CONFIG, null));
        assertEquals(bl.getAbsolutePath(), FileUtil.displayPath(bl, CONFIG, ""));
        File cfg = new File(CONFIG + File.separator + "router.config");
        assertEquals("router.config", FileUtil.displayPath(cfg, CONFIG, null));
    }
}
