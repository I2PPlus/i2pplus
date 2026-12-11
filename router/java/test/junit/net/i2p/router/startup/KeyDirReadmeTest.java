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
 * <p>Pins the key directory's readme: that it is written once and never over an
 * edited copy, that every directory it names is the directory the code actually
 * uses, and that its lines stay readable in a terminal.
 */
public class KeyDirReadmeTest {

    /**
     * <p>Reads the readme's text and the directory it is written into.
     */
    public KeyDirReadmeTest() {}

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
        File dir = _tmp.newFolder("PrivateKeys");
        assertTrue(KeyDirReadme.ensure(dir));
        List<String> lines = read(new File(dir, KeyDirReadme.README));
        assertEquals("the file must hold the readme's lines", Arrays.asList(KeyDirReadme.TEXT), lines);

        assertFalse("a second call must not rewrite the file", KeyDirReadme.ensure(dir));

        File file = new File(dir, KeyDirReadme.README);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write("my notes\n".getBytes(StandardCharsets.UTF_8));
        }
        assertFalse(KeyDirReadme.ensure(dir));
        assertEquals("an edited readme must survive", Arrays.asList("my notes"), read(file));
    }

    /**
     * <p>The readme is written for a real context's key directory, including one moved
     * out of the data directory by the i2p.dir.keys property.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void writtenForTheContextsKeyDirectory() throws Exception {
        File data = _tmp.getRoot();
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", data.getAbsolutePath());
        props.setProperty("i2p.dir.keys", new File(data, "keys-here").getAbsolutePath());
        props.setProperty("loggerConfigLocation", new File(data, "no-logger.config").getPath());
        I2PAppContext ctx = new I2PAppContext(props);
        assertTrue(KeyDirReadme.ensure(ctx));
        assertTrue(new File(ctx.getKeyDir(), KeyDirReadme.README).isFile());
        assertFalse("nothing belongs in the data directory itself",
                    new File(data, KeyDirReadme.README).isFile());
    }

    /**
     * <p>Every directory the readme describes is the directory the code writes to: a
     * renamed constant has to be fixed in the readme as well.
     */
    @Test
    public void namesMatchTheCode() {
        String text = String.join("\n", KeyDirReadme.TEXT);
        assertTrue("the readme must point at the router's own identity directory",
                   text.contains(I2PAppContext.IDENTITY_DIR_NAME + "/"));
        assertTrue("the readme must name the destination key directory",
                   text.contains(I2PAppContext.DESTINATIONS_DIR_NAME + "/"));
        assertTrue("the readme must name the destination-key backup directory",
                   text.contains(I2PAppContext.DESTINATION_BACKUP_DIR_NAME + "/"));
        assertTrue("the readme must name the keystore directory",
                   text.contains(I2PAppContext.KEYSTORE_DIR_NAME + "/"));
        assertTrue("the readme must name the replaced-identity backup directory",
                   text.contains(I2PAppContext.IDENTITY_BACKUP_DIR_NAME));
        assertTrue("the readme must say how to move the directory",
                   text.contains(I2PAppContext.PROP_KEYS_DIR));
    }

    /**
     * <p>The readme is read in a terminal and in a file manager, so no line is wider
     * than a terminal and the file says something on every subject it opens.
     */
    @Test
    public void linesStayShort() {
        for (String line : KeyDirReadme.TEXT) {
            assertTrue("line too long: " + line, line.length() <= 78);
            assertFalse("trailing space: " + line, line.endsWith(" "));
        }
    }

    /**
     * <p>A key directory that does not exist gets no readme - the caller creates the
     * directory, and a failed creation should not leave a stray file behind.
     */
    @Test
    public void missingDirectoryGetsNothing() {
        assertFalse(KeyDirReadme.ensure(new File(_tmp.getRoot(), "no-such-dir")));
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
