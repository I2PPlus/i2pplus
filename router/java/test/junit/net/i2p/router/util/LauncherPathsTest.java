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
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * <p>Filling the install directory into the shipped launchers.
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

    /** <p>The directory to fill in, a documentation value, not this install's. */
    private static final String PATH = "/opt/i2p";

    @Rule
    public final TemporaryFolder _dir = new TemporaryFolder();

    /**
     * <p>Builds nothing - the decisions under test are static, the rule makes the
     * temp folder for the file test.
     */
    public LauncherPathsTest() {
    }

    /** <p>The eepget line as shipped, trailing comment and all. */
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

    /** <p>The hostping form: the placeholder on its own line, then the guard. */
    @Test
    public void testAPlaceholderOnItsOwnLineIsFilled() {
        String shipped = "#!/bin/sh\nI2P=\"\"\n\nif [ -z \"$I2P\" ]; then\n";
        String out = LauncherPaths.rewrite(shipped, PATH);
        assertNotNull(out);
        assertEquals("#!/bin/sh\nI2P=\"" + PATH + "\"\n\nif [ -z \"$I2P\" ]; then\n", out);
    }

    /** <p>Indentation is not a reason to skip the assignment. */
    @Test
    public void testAnIndentedPlaceholderIsFilled() {
        String out = LauncherPaths.rewrite("    I2P=\"\"\n", PATH);
        assertNotNull(out);
        assertEquals("    I2P=\"" + PATH + "\"\n", out);
        out = LauncherPaths.rewrite("\tI2P=\"\"\n", PATH);
        assertEquals("\tI2P=\"" + PATH + "\"\n", out);
    }

    /**
     * <p>A variable that already holds a value is left alone - the operator's edit,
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

    /** <p>A commented-out or quoted mention of the placeholder is not the assignment. */
    @Test
    public void testACommentOrQuotedMentionIsNotFilled() {
        assertNull(LauncherPaths.rewrite("#I2P=\"\"\n", PATH));
        assertNull(LauncherPaths.rewrite("    # I2P=\"\" is what the shipped file has\n", PATH));
        assertNull(LauncherPaths.rewrite("    echo 'I2P=\"\" means unset'\n", PATH));
    }

    /** <p>A script with no such variable at all is not edited. */
    @Test
    public void testAScriptWithoutTheVariableIsNotTouched() {
        assertNull(LauncherPaths.rewrite("#!/bin/sh\njava -jar lib/i2p.jar\n", PATH));
    }

    /** <p>Only the assignment line changes - a later mention keeps its text. */
    @Test
    public void testOnlyTheFirstAssignmentLineChanges() {
        String out = LauncherPaths.rewrite("I2P=\"\"\nexample: I2P=\"\"\n", PATH);
        assertNotNull(out);
        assertEquals("I2P=\"" + PATH + "\"\nexample: I2P=\"\"\n", out);
    }

    /** <p>CRLF line endings survive the rewrite. */
    @Test
    public void testWindowsLineEndingsSurvive() {
        String out = LauncherPaths.rewrite("#!/bin/sh\r\nI2P=\"\"\r\nexit 0\r\n", PATH);
        assertNotNull(out);
        assertEquals("#!/bin/sh\r\nI2P=\"" + PATH + "\"\r\nexit 0\r\n", out);
    }

    /** <p>A path the shell would expand or end early on is refused, not written. */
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
     * <p>The replacement keeps the file executable: a launcher written back with the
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

    /**
     * <p>A {@code .bat} launcher re-staged by an update carries izpack's placeholder,
     * because it is izpack that expands it and an update payload copies the file
     * straight into the install directory.
     */
    @Test
    public void testTheWindowsPlaceholderIsFilled() {
        String out = LauncherPaths.rewriteWindows("set _I2PHOME=%INSTALL_PATH%\r\nrest\r\n",
                                                  "C:\\I2P");
        assertEquals("set _I2PHOME=C:\\I2P\r\nrest\r\n", out);
    }

    /** <p>A launcher that already points somewhere is not rewritten again. */
    @Test
    public void testAFilledWindowsLauncherIsLeftAlone() {
        assertNull(LauncherPaths.rewriteWindows("set _I2PHOME=C:\\I2P\r\n", "C:\\Other"));
    }

    /**
     * <p>Only the assignment is the placeholder. A script that echoes the variable, or
     * mentions it after other text on the line, is not a launcher pointing
     * nowhere, and rewriting it would corrupt the script.
     */
    @Test
    public void testAWindowsMentionOfThePlaceholderIsNotTheAssignment() {
        assertNull(LauncherPaths.rewriteWindows("    echo %INSTALL_PATH%\r\n", "C:\\I2P"));
        assertNull(LauncherPaths.rewriteWindows("set _I2PHOME=x %INSTALL_PATH%\r\n", "C:\\I2P"));
        assertNull(LauncherPaths.rewriteWindows("REM %INSTALL_PATH%\r\n", "C:\\I2P"));
    }

    /** <p>A launcher with no placeholder at all needs no change. */
    @Test
    public void testAWindowsLauncherWithoutAPlaceholderIsUntouched() {
        assertNull(LauncherPaths.rewriteWindows("@echo off\r\nset _I2PHOME=Q:\\i2p\r\n", "C:\\I2P"));
        assertNull(LauncherPaths.rewriteWindows("", "C:\\I2P"));
        assertNull(LauncherPaths.rewriteWindows("set _I2PHOME=%INSTALL_PATH%", null));
    }

    /** <p>The three Windows launchers an update re-stages are the ones filled in. */
    @Test
    public void testTheWindowsLauncherList() {
        assertEquals(3, LauncherPaths.WIN_LAUNCHERS.length);
        for (String name : LauncherPaths.WIN_LAUNCHERS) {
            assertTrue(name + " is a .bat", name.endsWith(".bat"));
        }
    }

    /**
     * <p>The unix scripts an update re-stages are the ones the execute bit is put
     * back on - the five the update payloads copy into the install directory.
     */
    @Test
    public void testTheUpdateScriptList() {
        assertEquals(5, LauncherPaths.UPDATE_SCRIPTS.length);
        for (String name : LauncherPaths.UPDATE_SCRIPTS) {
            assertTrue(name + " names a file in the install directory", name.indexOf('/') < 0);
        }
    }

    /**
     * <p>A script an update extracted is present and not runnable, which is the
     * state {@code ./hostping} is left in. A script that already runs, a script
     * the update did not ship, and a directory that happens to carry a launcher's
     * name are none of them a chmod candidate.
     */
    @Test
    public void testOnlyAMissingExecuteBitIsDetected() throws IOException {
        File dir = _dir.newFolder("install");
        File extracted = new File(dir, "hostping");
        Files.write(extracted.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(extracted.toPath(),
                                      EnumSet.of(PosixFilePermission.OWNER_READ,
                                                 PosixFilePermission.OWNER_WRITE));
        assertTrue(LauncherPaths.needsExecuteBit(extracted));
        File runnable = new File(dir, "eepget");
        Files.write(runnable.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(runnable.toPath(),
                                      EnumSet.of(PosixFilePermission.OWNER_READ,
                                                 PosixFilePermission.OWNER_WRITE,
                                                 PosixFilePermission.OWNER_EXECUTE));
        assertFalse(LauncherPaths.needsExecuteBit(runnable));
        assertFalse(LauncherPaths.needsExecuteBit(new File(dir, "i2ping")));
        assertFalse(LauncherPaths.needsExecuteBit(dir));
    }

    /**
     * <p>Putting the bit back changes the mode and names the script once; a second
     * pass over the same install finds nothing to do, so the row is not written on
     * every start.
     */
    @Test
    public void testTheExecuteBitIsRestoredOnce() throws IOException {
        File dir = _dir.newFolder("staged");
        File hostping = new File(dir, "hostping");
        Files.write(hostping.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(hostping.toPath(),
                                      EnumSet.of(PosixFilePermission.OWNER_READ,
                                                 PosixFilePermission.OWNER_WRITE));
        assertEquals(Collections.singletonList("hostping"), LauncherPaths.restoreExecuteBits(dir));
        assertTrue("hostping still cannot run", hostping.canExecute());
        assertTrue("a second pass changed something", LauncherPaths.restoreExecuteBits(dir).isEmpty());
    }
}
