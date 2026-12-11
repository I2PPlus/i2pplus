package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;

/**
 * <p>A log filename is a name, not a path. The log directory is the directory of
 * logs, so a configured pattern that carries a directory of its own - the
 * {@code logs/log-router-@.txt} spelling shipped for years, when the log
 * directory was the config directory - must not bury the logs in
 * {@code <logdir>/logs/}. An absolute pattern is the one case where a directory
 * means something, and it is kept as given.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class LogFileNameTest {

    /**
     * <p>Runs the filename cases; it holds no state.
     */
    public LogFileNameTest() {}

    /**
     * <p>Holds the context's config and log directories.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>The default names a file, so the log directory is what decides where the
     * logs live. A default carrying a directory would put that directory inside
     * whatever the log directory is.
     */
    @Test
    public void defaultIsANameNotAPath() {
        assertFalse("the default log filename must not carry a directory: " +
                    LogManager.DEFAULT_FILENAME, LogManager.DEFAULT_FILENAME.contains("/"));
        assertTrue("the default must still hold the rotation marker",
                   LogManager.DEFAULT_FILENAME.contains("@"));
    }

    /**
     * <p>The old shipped spelling, with its directory, resolves to the same name the
     * new spelling does: an install that still passes
     * {@code -DloggerFilenameOverride=logs/log-router-@.txt} from its own
     * {@code wrapper.config} keeps writing into the log directory.
     */
    @Test
    public void relativeDirectoryPartIsDropped() {
        assertEquals("log-router-@.txt", LogManager.logFileName("logs/log-router-@.txt"));
        assertEquals("log-router-@.txt", LogManager.logFileName("log-router-@.txt"));
        assertEquals("log-@.txt", LogManager.logFileName("logs/log-@.txt"));
    }

    /**
     * <p>An absolute pattern names its own directory and is left alone - the Debian
     * package points the logs at {@code /var/log/i2p}, and that has to keep
     * working.
     */
    @Test
    public void absolutePatternKeepsItsDirectory() {
        File abs = new File("/var/log/i2p/log-router-@.txt").getAbsoluteFile();
        assertEquals(abs.getPath(), LogManager.logFileName(abs.getPath()));
    }

    /**
     * <p>The setter applies the same rule, so a value typed into the logging config
     * page lands where the log directory says, and the {@code #} to {@code @}
     * substitution - {@code #} is a comment character in the config file - still
     * happens.
     */
    @Test
    public void setterNormalisesTheNameAndSwapsTheCommentCharacter() {
        I2PAppContext ctx = context();
        LogManager mgr = new LogManager(ctx);
        mgr.setBaseLogfilename("logs/log-router-#.txt");
        assertEquals("log-router-@.txt", mgr.getBaseLogfilename());
        File resolved = new File(ctx.getLogDir(), mgr.getBaseLogfilename());
        assertEquals("the log file must sit directly in the log dir",
                     new File(_tmp.getRoot(), "logs/log-router-@.txt"), resolved);
    }

    /**
     * <p>A context whose config dir, and therefore whose log dir, is under the
     * temporary folder, with no {@code logger.config} to read.
     *
     * @return a fresh context with its directories under the temporary folder
     */
    private I2PAppContext context() {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("loggerConfigLocation", new File(_tmp.getRoot(), "no-logger.config").getPath());
        return new I2PAppContext(props);
    }
}
