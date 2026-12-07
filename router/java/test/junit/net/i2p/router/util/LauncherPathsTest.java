package net.i2p.router.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Filling the install directory into the shipped launchers.
 *
 * <p>Pins {@link LauncherPaths#rewrite(String, String)} against the lines as the
 * update payload ships them, and {@link LauncherPaths#write(File, byte[])}
 * against the mode bits. The rewrite has to be a no-op on every other form of
 * the variable, because an operator's own path and a distribution package's path
 * both live in the same line.
 *
 * @since 0.9.72+
 */
public class LauncherPathsTest {

    /** The directory to fill in, a documentation value, not this install's. */
    private static final String PATH = "/opt/i2p";

    @Rule
    public final TemporaryFolder _dir = new TemporaryFolder();

    /**
     * Builds nothing - the decisions under test are static, the rule makes the
     * temp folder for the file test.
     */
    public LauncherPathsTest() {
    }

    /** The eepget line as shipped, trailing comment and all. */
    @Test
    public void testTheShippedLineIsFilledAndItsCommentKept() {
        String shipped = "#!/bin/sh\n" +
                         "# This is the location of ./i2prouter\n" +
                         "I2P=\"\" # If lib/i2p.jar not found please specifiy location, " +
                         "example: I2P=\"/home/user/apps/i2p\"\n";
        String out = LauncherPaths.rewrite(shipped, PATH);
        assertNotNull("the placeholder went unfilled", out);
        assertTrue(out,
                   out.contains("I2P=\"" + PATH + "\" # If lib/i2p.jar not found please specifiy location, " +
                                "example: I2P=\"/home/user/apps/i2p\""));
        assertEquals("one line changed, nothing else", shipped.length() + PATH.length(), out.length());
    }

    /** The hostping form: the placeholder on its own line, then the guard. */
    @Test
    public void testAPlaceholderOnItsOwnLineIsFilled() {
        String shipped = "#!/bin/sh\nI2P=\"\"\n\nif [ -z \"$I2P\" ]; then\n";
        String out = LauncherPaths.rewrite(shipped, PATH);
        assertNotNull(out);
        assertEquals("#!/bin/sh\nI2P=\"" + PATH + "\"\n\nif [ -z \"$I2P\" ]; then\n", out);
    }

    /** Indentation is not a reason to skip the assignment. */
    @Test
    public void testAnIndentedPlaceholderIsFilled() {
        String out = LauncherPaths.rewrite("    I2P=\"\"\n", PATH);
        assertNotNull(out);
        assertEquals("    I2P=\"" + PATH + "\"\n", out);
        out = LauncherPaths.rewrite("\tI2P=\"\"\n", PATH);
        assertEquals("\tI2P=\"" + PATH + "\"\n", out);
    }

    /**
     * A variable that already holds a value is left alone - the operator's edit,
     * the distribution package's path, and the second pass over a file this
     * router already filled.
     */
    @Test
    public void testAFilledVariableIsLeftAlone() {
        assertNull(LauncherPaths.rewrite("I2P=\"/home/i2p/i2p\" # edited by hand\n", PATH));
        assertNull(LauncherPaths.rewrite("I2P=\"$(cd \"$(dirname \"$0\")\" && pwd)\"\n", PATH));
        assertNull(LauncherPaths.rewrite("I2P=\"%INSTALL_PATH\"\n", PATH));
        String once = LauncherPaths.rewrite("I2P=\"\"\n", PATH);
        assertNotNull(once);
        assertNull("and the pass is idempotent", LauncherPaths.rewrite(once, PATH));
    }

    /** A commented-out or quoted mention of the placeholder is not the assignment. */
    @Test
    public void testACommentOrQuotedMentionIsNotFilled() {
        assertNull(LauncherPaths.rewrite("#I2P=\"\"\n", PATH));
        assertNull(LauncherPaths.rewrite("    # I2P=\"\" is what the shipped file has\n", PATH));
        assertNull(LauncherPaths.rewrite("    echo 'I2P=\"\" means unset'\n", PATH));
    }

    /** A script with no such variable at all is not edited. */
    @Test
    public void testAScriptWithoutTheVariableIsNotTouched() {
        assertNull(LauncherPaths.rewrite("#!/bin/sh\njava -jar lib/i2p.jar\n", PATH));
    }

    /** Only the assignment line changes - a later mention keeps its text. */
    @Test
    public void testOnlyTheFirstAssignmentLineChanges() {
        String out = LauncherPaths.rewrite("I2P=\"\"\nexample: I2P=\"\"\n", PATH);
        assertNotNull(out);
        assertEquals("I2P=\"" + PATH + "\"\nexample: I2P=\"\"\n", out);
    }

    /** CRLF line endings survive the rewrite. */
    @Test
    public void testWindowsLineEndingsSurvive() {
        String out = LauncherPaths.rewrite("#!/bin/sh\r\nI2P=\"\"\r\nexit 0\r\n", PATH);
        assertNotNull(out);
        assertEquals("#!/bin/sh\r\nI2P=\"" + PATH + "\"\r\nexit 0\r\n", out);
    }

    /** A path the shell would expand or end early on is refused, not written. */
    @Test
    public void testAnUnquotablePathIsRefused() {
        String shipped = "I2P=\"\"\n";
        assertNull(LauncherPaths.rewrite(shipped, "/opt/$HOME/i2p"));
        assertNull(LauncherPaths.rewrite(shipped, "/opt/`id`/i2p"));
        assertNull(LauncherPaths.rewrite(shipped, "/opt/i2\"p"));
        assertNull(LauncherPaths.rewrite(shipped, "/opt/i2\\p"));
        assertNull(LauncherPaths.rewrite(shipped, "/opt/i2\np"));
        assertNull(LauncherPaths.rewrite(shipped, ""));
        assertNull(LauncherPaths.rewrite(shipped, null));
        assertTrue(LauncherPaths.isQuotable("/home/a user/apps/i2p"));
    }

    /**
     * The replacement keeps the file executable: a launcher written back with the
     * default mode is a script no one can run until the next update.
     */
    @Test
    public void testTheReplacementKeepsTheModeBits() throws IOException {
        File launcher = _dir.newFile("eepget");
        Files.write(launcher.toPath(), "I2P=\"\"\n".getBytes(StandardCharsets.UTF_8));
        Set<PosixFilePermission> before = Files.getPosixFilePermissions(launcher.toPath());
        before.add(PosixFilePermission.OWNER_EXECUTE);
        before.add(PosixFilePermission.GROUP_EXECUTE);
        before.add(PosixFilePermission.OTHERS_EXECUTE);
        Files.setPosixFilePermissions(launcher.toPath(), before);
        String out = LauncherPaths.rewrite(new String(Files.readAllBytes(launcher.toPath()),
                                                      StandardCharsets.UTF_8), PATH);
        assertNotNull(out);
        LauncherPaths.write(launcher, out.getBytes(StandardCharsets.UTF_8));
        assertEquals(out, new String(Files.readAllBytes(launcher.toPath()), StandardCharsets.UTF_8));
        assertEquals(before, Files.getPosixFilePermissions(launcher.toPath()));
        assertFalse("no scratch file left behind", new File(launcher.getParentFile(), "eepget.tmp").exists());
    }
}
