package net.i2p;

import java.io.File;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * <p>Pins how a filter file named by bare file name is located: in the filter
 * directory under the log directory, with the old directory beside the data
 * directory still found, and a path used exactly as written.
 */
public class FilterFileTest {

    /**
     * <p>Resolves filter file names against a temporary data directory.
     */
    public FilterFileTest() {}

    /** <p>A data directory to work in, removed afterwards. */
    @Rule
    public final TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>A name with no path data in it is a file in the filter directory under the log
     * directory, which is created on demand and not at startup.
     */
    @Test
    public void bareNameIsInLogDirFilterDir() {
        I2PAppContext ctx = context(_tmp.getRoot());
        File expected = new File(new File(ctx.getLogDir(), I2PAppContext.FILTER_DIR_NAME), "visitors.txt");
        assertEquals(expected, ctx.filterFile("visitors.txt"));
        assertEquals(new File(ctx.getLogDir(), I2PAppContext.FILTER_DIR_NAME), ctx.getFilterDir());
        assertTrue("the filter directory is created when first asked for", ctx.getFilterDir().isDirectory());
    }

    /**
     * <p>A name with path data in it is used as given, so a filter file the operator
     * keeps somewhere else stays there.
     */
    @Test
    public void pathIsUsedAsGiven() {
        I2PAppContext ctx = context(_tmp.getRoot());
        assertEquals(new File("/opt/i2p/filters/webserver.txt"),
                     ctx.filterFile("/opt/i2p/filters/webserver.txt"));
        assertNull(ctx.filterFile(null));
        assertNull(ctx.filterFile("  "));
    }

    /**
     * <p>An installation that still has the file in the <code>filter</code> directory
     * beside the data directory keeps using it - the new location wins only where it
     * actually holds the file.
     */
    @Test
    public void oldLocationIsStillFound() {
        File data = _tmp.getRoot();
        File oldDir = new File(data, I2PAppContext.FILTER_DIR_NAME);
        assertTrue(oldDir.mkdirs());
        File old = new File(oldDir, "webserver.txt");
        try {
            assertTrue(old.createNewFile());
        } catch (java.io.IOException e) {
            fail("could not create the fixture: " + e);
        }
        I2PAppContext ctx = context(data);
        assertEquals("the file that exists is the one that is used", old, ctx.filterFile("webserver.txt"));

        File cur = new File(ctx.getFilterDir(), "webserver.txt");
        try {
            assertTrue(cur.createNewFile());
        } catch (java.io.IOException e) {
            fail("could not create the fixture: " + e);
        }
        assertEquals("the log directory wins once it holds the file", cur, ctx.filterFile("webserver.txt"));
    }

    /**
     * <p>A context whose data directory is the given folder.
     *
     * @param data the folder to use as the data directory
     * @return a context over that folder
     */
    private I2PAppContext context(File data) {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", data.getAbsolutePath());
        props.setProperty("loggerConfigLocation", new File(data, "no-logger.config").getPath());
        return new I2PAppContext(props);
    }
}
