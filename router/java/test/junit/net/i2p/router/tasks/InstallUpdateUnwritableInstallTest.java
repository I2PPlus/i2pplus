package net.i2p.router.tasks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;

import net.i2p.router.Router;
import net.i2p.util.SystemVersion;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * <p>Tests for what happens to a staged update an install cannot write.
 *
 * <p>The production symptom this pins down: an install whose directory is not
 * writable by the account running the router - a package install under /usr/share,
 * say - printed "No write permissions" to the wrapper log and left the staged file
 * exactly where it was. The gate for fetching another update is "no update file is
 * staged", so that one leftover file stopped every later update from being offered
 * at all, with nothing in the console to say why.
 *
 * <p>Everything under test is static and free of a running router.
 *
 * @since 0.9.72+
 */
public class InstallUpdateUnwritableInstallTest {

    /**
     * <p>The name a staged update file is renamed to, as the startup path builds it.
     */
    private static final String BAD_NAME = "BAD-" + Router.UPDATE_FILE;

    /**
     * <p>Holds the fake install and config directories the update file sits in.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>Runs the cases; the class holds nothing between them.
     */
    public InstallUpdateUnwritableInstallTest() {}

    /**
     * <p>A writable install with a writable file in it takes the update.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void testWritableInstallTakesTheUpdate() throws Exception {
        File base = _tmp.newFolder("install");
        File history = new File(base, "history.txt");
        assertTrue(history.createNewFile());
        assertTrue(InstallUpdate.canWriteInstallDir(history, base));
    }

    /**
     * <p>An install directory the account cannot write blocks the update even when
     * the file inside it is writable - the directory is what has to accept the
     * extracted jars.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void testUnwritableDirectoryBlocksTheUpdate() throws Exception {
        Assume.assumeFalse("windows has no write bit to take away", SystemVersion.isWindows());
        Assume.assumeFalse("root ignores the mode being taken away", new File("/").canWrite());
        File base = _tmp.newFolder("read-only-install");
        File history = new File(base, "history.txt");
        assertTrue(history.createNewFile());
        Assume.assumeTrue("the filesystem will not honour the mode", base.setWritable(false));
        try {
            assertFalse(InstallUpdate.canWriteInstallDir(history, base));
        } finally {
            base.setWritable(true);
        }
    }

    /**
     * <p>A file that cannot be written blocks the update even when its directory
     * can be: that is an install whose files are owned by someone else, and an
     * update replacing one of them fails the same way.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void testUnwritableFileBlocksTheUpdate() throws Exception {
        Assume.assumeFalse("windows has no write bit to take away", SystemVersion.isWindows());
        Assume.assumeFalse("root ignores the mode being taken away", new File("/").canWrite());
        File base = _tmp.newFolder("install");
        File history = new File(base, "history.txt");
        assertTrue(history.createNewFile());
        Assume.assumeTrue("the filesystem will not honour the mode", history.setWritable(false));
        try {
            assertFalse(InstallUpdate.canWriteInstallDir(history, base));
        } finally {
            history.setWritable(true);
        }
    }

    /**
     * <p>An install with no history.txt is judged on its directory alone, so an
     * older install that never carried the file is not refused on that account.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void testMissingFileIsJudgedOnTheDirectory() throws Exception {
        File base = _tmp.newFolder("install");
        assertTrue(InstallUpdate.canWriteInstallDir(new File(base, "history.txt"), base));
    }

    /**
     * <p>A staged file nothing can install is moved out from under the update
     * gate, under the name the failed-extract path already uses, so the next
     * release is offered again.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void testPendingFileIsMovedOutOfTheWay() throws Exception {
        File config = _tmp.newFolder("config");
        File staged = new File(config, Router.UPDATE_FILE);
        assertTrue(staged.createNewFile());
        File bad = new File(config, BAD_NAME);
        String what = InstallUpdate.discardUnwritableUpdate(staged, bad);
        assertFalse("the staged file has to stop being staged", staged.exists());
        assertTrue("the file has to stay readable under the new name: " + bad, bad.exists());
        assertTrue("the line names where it went: " + what, what.contains(bad.getPath()));
    }

    /**
     * <p>A staged file that cannot be moved is named in the report rather than
     * reported as moved, so the startup line does not point at a file that is not
     * there.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void testUnmovablePendingFileIsNamed() throws Exception {
        File config = _tmp.newFolder("config");
        File staged = new File(config, Router.UPDATE_FILE);
        File bad = new File(config, BAD_NAME);
        String what = InstallUpdate.discardUnwritableUpdate(staged, bad);
        assertFalse(bad.exists());
        assertEquals("the pending file is still at " + staged, what);
    }
}
