package net.i2p.router;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;

/**
 * <p>Where the router's own log files land. The event log and the ban log used to be
 * written under the router's data directory, beside the netDb and the peer
 * profiles; both belong with the logs, and the console's ban page has to read the
 * same path the logger writes rather than a second copy of the recipe.
 *
 * <p>All fixtures are built under the JVM's scratch directory, never the source
 * tree.
 *
 * @since 0.9.72+
 */
public class LogLocationTest {

    /**
     * <p>Runs the location cases; it holds no state.
     */
    public LogLocationTest() {}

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
     * <p>The event log is in the log directory, not the data directory.
     */
    @Test
    public void eventLogIsInTheLogDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "logs/eventlog.txt"), Router.eventLogFile(ctx));
    }

    /**
     * <p>The ban log is in the log directory, and its directory name and file name
     * are the ones the ban page expects.
     */
    @Test
    public void banLogIsInTheLogDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "logs/sessionbans/sessionbans.txt"),
                     BanLogger.banLogFile(ctx));
    }
}
