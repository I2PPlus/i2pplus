package net.i2p.addressbook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.io.File;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;

/**
 * Where the addressbook's log goes. It used to be written into the addressbook
 * directory, among the host files, while the daemon's own logger wrote beside the
 * router's data files - two files, and the console page read the first of them.
 * Both now name one file in the log directory, and the configured value is a name,
 * not a path, so the log directory decides where it lives.
 *
 * <p>All fixtures are built under the JVM's scratch directory, never the source
 * tree.
 *
 * @since 0.9.72+
 */
public class AddressbookLogLocationTest {

    /**
     * Runs the location cases; it holds no state.
     */
    public AddressbookLogLocationTest() {}

    /**
     * Stands in for the data directory.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * A context whose config dir, and therefore whose log dir, is the scratch
     * folder.
     *
     * @return a context with its directories under the scratch folder
     */
    private I2PAppContext context() {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("loggerConfigLocation",
                          new File(_tmp.getRoot(), "no-logger.config").getPath());
        return new I2PAppContext(props);
    }

    /**
     * The default is a name, so the log directory is what places the file.
     */
    @Test
    public void defaultIsANameNotAPath() {
        assertFalse("the default log name must not carry a directory: " + Daemon.DEFAULT_LOG_FILE,
                    Daemon.DEFAULT_LOG_FILE.contains("/"));
    }

    /**
     * The log lands in the log directory, not the addressbook directory.
     */
    @Test
    public void logIsInTheLogDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "logs/addressbook.log"),
                     Daemon.logFile(ctx, Daemon.DEFAULT_LOG_FILE));
    }

    /**
     * A configured value that carries a directory - the <code>log.txt</code> an
     * older install has stored in its addressbook config - is reduced to its name,
     * so the writer and the console page still agree on one file.
     */
    @Test
    public void configuredDirectoryIsDropped() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "logs/log.txt"), Daemon.logFile(ctx, "log.txt"));
        assertEquals(new File(_tmp.getRoot(), "logs/log.txt"),
                     Daemon.logFile(ctx, "addressbook/log.txt"));
    }
}
