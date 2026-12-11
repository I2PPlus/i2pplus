package net.i2p.i2ptunnel.access;

import java.io.File;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

import net.i2p.I2PAppContext;

/**
 * <p>Pins where a definition line's file lands: a bare name is a file in the filter
 * directory under the log directory, a path is used as written, and a parse with
 * no context resolves nothing.
 */
public class DefinitionParserPathTest {

    /**
     * <p>Parses one-line filter definitions and checks where their files land.
     */
    public DefinitionParserPathTest() {}

    /** <p>A data directory to resolve against, removed afterwards. */
    @Rule
    public final TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>Reads the recorder out of a one-line definition.
     *
     * @param definition the definition lines
     * @param ctx the context to resolve names against, or null for none
     * @return the single recorder the definition declares
     * @throws Exception if the definition does not parse
     */
    private Recorder recorder(String[] definition, I2PAppContext ctx) throws Exception {
        Recorder[] recorders = DefinitionParser.parse(definition, ctx).getRecorders();
        assertEquals("the definition must declare one recorder", 1, recorders.length);
        return recorders[0];
    }

    /**
     * <p>A recorder named by bare file name writes into the filter directory under the
     * log directory, so <code>logs/filter/visitors.txt</code> is where a visitor log
     * turns up without the operator spelling out a path.
     *
     * @throws Exception if the definition does not parse
     */
    @Test
    public void bareNameIsInFilterDir() throws Exception {
        I2PAppContext ctx = context(_tmp.getRoot());
        Recorder rec = recorder(new String[] {"1/60 record visitors.txt"}, ctx);
        assertEquals(new File(ctx.getFilterDir(), "visitors.txt"), rec.getFile());
    }

    /**
     * <p>A recorder named by a path is used exactly as given, so a filter log the
     * operator keeps on another volume stays there.
     *
     * @throws Exception if the definition does not parse
     */
    @Test
    public void pathIsUsedAsGiven() throws Exception {
        I2PAppContext ctx = context(_tmp.getRoot());
        Recorder rec = recorder(new String[] {"1/60 record /mnt/logs/visitors.txt"}, ctx);
        assertEquals(new File("/mnt/logs/visitors.txt"), rec.getFile());
    }

    /**
     * <p>Without a context nothing is resolved - the name is used as written, which is
     * what a parse that only checks syntax needs.
     *
     * @throws Exception if the definition does not parse
     */
    @Test
    public void noContextResolvesNothing() throws Exception {
        Recorder rec = recorder(new String[] {"1/60 record visitors.txt"}, null);
        assertEquals(new File("visitors.txt"), rec.getFile());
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
