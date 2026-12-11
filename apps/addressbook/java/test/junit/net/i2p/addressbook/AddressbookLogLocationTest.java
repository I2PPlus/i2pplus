package net.i2p.addressbook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;

/**
 * <p>Where the addressbook's files go. Its log used to be written into the addressbook
 * directory, among the host files, while the daemon's own logger wrote beside the
 * router's data files - two files, and the console page read the first of them. The
 * log now goes in the log directory under one name, the lifecycle lines the daemon
 * wrote are gone (the host checker logs through the router's log manager), and the
 * database and the address books go in the addressbook directory. Every one of those
 * is named by a name, not a path, so the directory decides where it lives.
 *
 * <p>All fixtures are built under the JVM's scratch directory, never the source
 * tree.
 *
 * @since 0.9.72+
 */
public class AddressbookLogLocationTest {

    /**
     * <p>Runs the location cases; it holds no state.
     */
    public AddressbookLogLocationTest() {}

    /**
     * <p>Stands in for the data directory.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>A context whose config dir, and therefore whose log dir, is the scratch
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
     * <p>The default is a name, so the log directory is what places the file.
     */
    @Test
    public void defaultIsANameNotAPath() {
        assertFalse("the default log name must not carry a directory: " + Daemon.DEFAULT_LOG_FILE,
                    Daemon.DEFAULT_LOG_FILE.contains("/"));
    }

    /**
     * <p>The log lands in the log directory, not the addressbook directory.
     */
    @Test
    public void logIsInTheLogDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "logs/addressbook.log"),
                     Daemon.logFile(ctx, Daemon.DEFAULT_LOG_FILE));
    }

    /**
     * <p>A configured value that carries a directory - the <code>log.txt</code> an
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

    /**
     * <p>The addressbook directory is a directory of its own under the data directory,
     * and it is created when something first asks for it - the addressbook app, or a
     * client reading a book.
     */
    @Test
    public void addressbookDirIsCreatedOnDemand() {
        I2PAppContext ctx = context();
        File dir = new File(_tmp.getRoot(), "addressbook");
        assertFalse("the directory must not exist until it is asked for", dir.exists());
        assertEquals(dir, ctx.getAddressbookDir());
        assertTrue("asking for it must create it", dir.isDirectory());
    }

    /**
     * <p>A bare book name - the database or one of the address books - resolves in the
     * addressbook directory, which is where they live now.
     */
    @Test
    public void booksResolveInTheAddressbookDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "addressbook/hostsdb.blockfile"),
                     ctx.addressbookFile("hostsdb.blockfile"));
        assertEquals(new File(_tmp.getRoot(), "addressbook/privatehosts.txt"),
                     ctx.addressbookFile("privatehosts.txt"));
    }

    /**
     * <p>A book still loose in the data directory - an install the layout pass has not
     * run on - keeps resolving where it is, and a value that carries a path of its
     * own is used as given, which is how the published book in the eepsite docroot
     * stays put.
     *
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void aLooseBookIsFoundWhereItIs() throws IOException {
        I2PAppContext ctx = context();
        File loose = new File(_tmp.getRoot(), "hosts.txt");
        assertTrue("the fixture must create the loose book", loose.createNewFile());
        assertEquals(loose, ctx.addressbookFile("hosts.txt"));
        assertEquals(new File("/srv/published/hosts.txt"),
                     ctx.addressbookFile("/srv/published/hosts.txt"));
        assertNull(ctx.addressbookFile(null));
        assertNull(ctx.addressbookFile("  "));
    }
}
