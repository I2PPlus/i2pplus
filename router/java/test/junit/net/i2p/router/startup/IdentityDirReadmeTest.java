package net.i2p.router.startup;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

import net.i2p.I2PAppContext;

/**
 * <p>Pins the identity directory's readme: that it is written once and never over an
 * edited copy, that it names the two files the router actually reads and writes and
 * the directory the replaced identity is kept in, and that its lines stay readable in
 * a terminal.
 *
 * @since 0.9.72+
 */
public class IdentityDirReadmeTest {

    /**
     * <p>Reads the readme's text and the directory it is written into.
     */
    public IdentityDirReadmeTest() {}

    /** <p>A data directory to write into, removed afterwards. */
    @Rule
    public final TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>The readme is written on the first call and left alone afterwards, even when
     * the file has been edited - a reader's own notes are not overwritten.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void writtenOnceAndNeverOverAnEdit() throws Exception {
        File dir = _tmp.newFolder("routerId");
        assertTrue(IdentityDirReadme.ensure(dir));
        List<String> lines = read(new File(dir, IdentityDirReadme.README));
        assertEquals("the file must hold the readme's lines",
                     Arrays.asList(IdentityDirReadme.TEXT), lines);

        assertFalse("a second call must not rewrite the file", IdentityDirReadme.ensure(dir));

        File file = new File(dir, IdentityDirReadme.README);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write("my notes\n".getBytes(StandardCharsets.UTF_8));
        }
        assertFalse(IdentityDirReadme.ensure(dir));
        assertEquals("an edited readme must survive", Arrays.asList("my notes"), read(file));
    }

    /**
     * <p>The readme is written for a real context's identity directory, including one
     * moved out of the data directory by the i2p.dir.identity property.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void writtenForTheContextsIdentityDirectory() throws Exception {
        File data = _tmp.getRoot();
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", data.getAbsolutePath());
        props.setProperty(I2PAppContext.PROP_IDENTITY_DIR,
                          new File(data, "identity-here").getAbsolutePath());
        props.setProperty("loggerConfigLocation", new File(data, "no-logger.config").getPath());
        I2PAppContext ctx = new I2PAppContext(props);
        assertTrue(IdentityDirReadme.ensure(ctx));
        assertTrue(new File(ctx.getIdentityDir(), IdentityDirReadme.README).isFile());
        assertFalse("nothing belongs in the data directory itself",
                    new File(data, IdentityDirReadme.README).isFile());
    }

    /**
     * <p>The readme names the files the code names: the router-info job writes one pair
     * of names and the readme describes another, so a renamed identity file has to be
     * fixed in the readme as well.
     */
    @Test
    public void namesMatchTheCode() {
        String text = String.join("\n", IdentityDirReadme.TEXT);
        assertTrue("the readme must name the router's key file",
                   text.contains(CreateRouterInfoJob.KEYS2_FILENAME));
        assertTrue("the readme must name the published router info",
                   text.contains(CreateRouterInfoJob.INFO_FILENAME));
        assertTrue("the readme must name the directory the replaced identity is kept in",
                   text.contains(I2PAppContext.IDENTITY_BACKUP_DIR_NAME));
        assertTrue("the readme must name the key directory it points a reader at",
                   text.contains(I2PAppContext.KEYS_DIR_NAME));
        assertTrue("the readme must say how to move the directory",
                   text.contains(I2PAppContext.PROP_IDENTITY_DIR));
    }

    /**
     * <p>The readme is read in a terminal and in a file manager, so no line is wider
     * than a terminal and no line ends in a space.
     */
    @Test
    public void linesStayShort() {
        for (String line : IdentityDirReadme.TEXT) {
            assertTrue("line too long: " + line, line.length() <= 78);
            assertFalse("trailing space: " + line, line.endsWith(" "));
        }
    }

    /**
     * <p>An identity directory that does not exist gets no readme - the caller creates
     * the directory, and a failed creation should not leave a stray file behind.
     */
    @Test
    public void missingDirectoryGetsNothing() {
        assertFalse(IdentityDirReadme.ensure(new File(_tmp.getRoot(), "no-such-dir")));
    }

    /**
     * <p>Reads a file's lines.
     *
     * @param file the file to read
     * @return its lines, without terminators
     * @throws IOException if the file cannot be read
     */
    private List<String> read(File file) throws IOException {
        List<String> lines = new ArrayList<>(32);
        try (BufferedReader r = new BufferedReader(
                 new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {lines.add(line);}
        }
        return lines;
    }
}
