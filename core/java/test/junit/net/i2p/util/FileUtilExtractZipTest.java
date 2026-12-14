package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * <p>Tests how {@link FileUtil#extractZip} lands an entry on disk: an entry is
 * written beside its target and moved in only once it is complete, so an entry
 * that fails halfway leaves the file it was replacing exactly as it was, and a
 * successful run leaves no temporary file behind.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class FileUtilExtractZipTest {

    /**
     * <p>Runs the extraction cases; it holds no state.
     */
    public FileUtilExtractZipTest() {}

    /**
     * <p>Holds the zip being extracted and the directory it is extracted into.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>A zip with one entry per map key, in insertion order.
     *
     * @param path the file to write the archive to
     * @param entries entry name to entry bytes
     * @throws IOException if the archive cannot be written
     */
    private static void makeZip(File path, Map<String, byte[]> entries) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(path))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
    }

    /**
     * <p>Reads a file as text, or null if it does not exist.
     *
     * @param file the file to read
     * @return its contents, or null
     * @throws IOException if the file cannot be read
     */
    private static String text(File file) throws IOException {
        if (!file.exists()) {return null;}
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /**
     * <p>An extracted entry ends up at its target path, and the file it was written
     * through is gone: nothing extra is left in the install directory.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void entryLandsAtItsTargetAndLeavesNoTemporaryFile() throws Exception {
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("lib/", new byte[0]);
        entries.put("lib/i2p.jar", "new jar".getBytes(StandardCharsets.UTF_8));
        entries.put("history.txt", "one line\n".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        File dir = _tmp.newFolder("install");
        assertTrue("extract refused", FileUtil.extractZip(zip, dir));
        assertEquals("new jar", text(new File(dir, "lib/i2p.jar")));
        assertEquals("one line\n", text(new File(dir, "history.txt")));
        assertFalse("temporary file left behind", new File(dir, "lib/i2p.jar.tmp").exists());
        assertFalse("temporary file left behind", new File(dir, "history.txt.tmp").exists());
    }

    /**
     * <p>An entry that replaces an existing file is replaced whole. The jar an
     * update ships is the file the next boot loads classes from, so a run that
     * stops partway through must leave the old jar readable rather than a
     * truncated one - the shape a failed update takes when the router comes back
     * with NoClassDefFoundError.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void aFailingEntryLeavesTheJarItWasReplacingAlone() throws Exception {
        File dir = _tmp.newFolder("install");
        File lib = new File(dir, "lib");
        assertTrue("could not create lib", lib.mkdirs());
        File jar = new File(lib, "i2p.jar");
        try (OutputStream out = new FileOutputStream(jar)) {out.write("old jar".getBytes(StandardCharsets.UTF_8));}
        // A .pack entry whose payload is not a pack at all: the unpack fails
        // after the output file has been opened and written through.
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("lib/", new byte[0]);
        entries.put("lib/i2p.jar.pack", "not a pack".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        assertFalse("a broken .pack entry reported success", FileUtil.extractZip(zip, dir));
        assertEquals("the old jar was truncated by the failed entry", "old jar", text(jar));
        assertFalse("temporary file left behind", new File(lib, "i2p.jar.tmp").exists());
    }

    /**
     * <p>The mode of the file being replaced survives the move: a rename installs a
     * new inode, and an install's scripts keep their execute bit only if it is
     * carried across.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void replaceFileCarriesTheExecuteBitOfTheFileItReplaces() throws Exception {
        Assume.assumeTrue("POSIX permissions required",
                          isPosix(_tmp.getRoot().toPath()));
        File dir = _tmp.newFolder("scripts");
        File target = new File(dir, "wrapper");
        try (OutputStream out = new FileOutputStream(target)) {out.write("old".getBytes(StandardCharsets.UTF_8));}
        Set<PosixFilePermission> exec = EnumSet.of(PosixFilePermission.OWNER_READ,
                                                   PosixFilePermission.OWNER_WRITE,
                                                   PosixFilePermission.OWNER_EXECUTE);
        Files.setPosixFilePermissions(target.toPath(), exec);
        File tmp = new File(dir, "wrapper.tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {out.write("new".getBytes(StandardCharsets.UTF_8));}
        assertTrue("the move refused", FileUtil.replaceFile(target, tmp));
        assertEquals("new", text(target));
        assertFalse("temporary file left behind", tmp.exists());
        assertTrue("the execute bit was lost", target.canExecute());
    }

    /**
     * <p>A file an update installs is writable by the group that owns the install,
     * not only by the service account that wrote it. An install is administered
     * by an account in the install's group, and an entry written by the JVM
     * lands at the process umask - 0644 under the usual 022 - so without this
     * every theme file, config and script the update ships is read-only to the
     * people who have to edit it afterwards.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void extractedFilesAreWritableByTheGroup() throws Exception {
        Assume.assumeTrue("POSIX permissions required",
                          isPosix(_tmp.getRoot().toPath()));
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("docs/", new byte[0]);
        entries.put("docs/themes/console.css", "body {}".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        File dir = _tmp.newFolder("install");
        assertTrue("extract refused", FileUtil.extractZip(zip, dir));
        Set<PosixFilePermission> perms = perms(new File(dir, "docs/themes/console.css"));
        assertTrue("the group cannot write the file the update installed",
                   perms.contains(PosixFilePermission.GROUP_WRITE));
        assertTrue("the group cannot read the file the update installed",
                   perms.contains(PosixFilePermission.GROUP_READ));
    }

    /**
     * <p>A directory the extraction creates is group-writable too, so a file may be
     * added to a directory the update installed - the theme directory a new
     * theme lands in is created by the update, not by the operator.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void aDirectoryCreatedByTheExtractionIsWritableByTheGroup() throws Exception {
        Assume.assumeTrue("POSIX permissions required",
                          isPosix(_tmp.getRoot().toPath()));
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("docs/", new byte[0]);
        entries.put("docs/themes/console.css", "body {}".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        File dir = _tmp.newFolder("install");
        assertTrue("extract refused", FileUtil.extractZip(zip, dir));
        // docs/ is an entry of its own; docs/themes/ is only implied by the file
        // path, and both are created here.
        for (String path : new String[] {"docs", "docs/themes"}) {
            Set<PosixFilePermission> perms = perms(new File(dir, path));
            assertTrue(path + " is not group-writable", perms.contains(PosixFilePermission.GROUP_WRITE));
            assertTrue(path + " is not group-traversable", perms.contains(PosixFilePermission.GROUP_EXECUTE));
        }
    }

    /**
     * <p>The group is given what the owner has, not a fixed mode: a file the owner
     * may run is runnable by the group as well, so an update that replaces a
     * script does not leave it executable to one account only.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void groupExecuteFollowsOwnerExecute() throws Exception {
        Assume.assumeTrue("POSIX permissions required",
                          isPosix(_tmp.getRoot().toPath()));
        File dir = _tmp.newFolder("install");
        File script = new File(dir, "eepget");
        try (OutputStream out = new FileOutputStream(script)) {out.write("old".getBytes(StandardCharsets.UTF_8));}
        Files.setPosixFilePermissions(script.toPath(),
                                      EnumSet.of(PosixFilePermission.OWNER_READ,
                                                 PosixFilePermission.OWNER_WRITE,
                                                 PosixFilePermission.OWNER_EXECUTE));
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("eepget", "new".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        assertTrue("extract refused", FileUtil.extractZip(zip, dir));
        Set<PosixFilePermission> perms = perms(script);
        assertTrue("the owner's execute bit was lost", perms.contains(PosixFilePermission.OWNER_EXECUTE));
        assertTrue("the group cannot run the script the update replaced",
                   perms.contains(PosixFilePermission.GROUP_EXECUTE));
        assertTrue("the group cannot write the script the update replaced",
                   perms.contains(PosixFilePermission.GROUP_WRITE));
    }

    /**
     * <p>A file the owner may only read is not made executable: the rule adds the
     * group where the owner has access, it does not invent permissions the
     * archive never had.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void aFileTheOwnerCannotRunIsNotMadeExecutable() throws Exception {
        Assume.assumeTrue("POSIX permissions required",
                          isPosix(_tmp.getRoot().toPath()));
        File dir = _tmp.newFolder("install");
        File data = new File(dir, "blocklist.txt");
        try (OutputStream out = new FileOutputStream(data)) {out.write("old".getBytes(StandardCharsets.UTF_8));}
        Files.setPosixFilePermissions(data.toPath(),
                                      EnumSet.of(PosixFilePermission.OWNER_READ,
                                                 PosixFilePermission.OWNER_WRITE));
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("blocklist.txt", "new".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        assertTrue("extract refused", FileUtil.extractZip(zip, dir));
        Set<PosixFilePermission> perms = perms(data);
        assertTrue("the group cannot write the file the update replaced",
                   perms.contains(PosixFilePermission.GROUP_WRITE));
        assertFalse("execute was invented for a file that never had it",
                    perms.contains(PosixFilePermission.GROUP_EXECUTE));
    }

    /**
     * <p>Widening is additive and narrow. A file the group can already write is
     * left at that mode rather than opened to the world, and a directory that
     * already exists keeps the mode it was given - including a setgid directory,
     * which the permission API would clear if it rewrote the mode.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void anExistingPathKeepsEveryBitItAlreadyHad() throws Exception {
        Assume.assumeTrue("POSIX permissions required",
                          isPosix(_tmp.getRoot().toPath()));
        File dir = _tmp.newFolder("install");
        File group = new File(dir, "group");
        assertTrue("could not create the group-writable fixture", group.mkdirs());
        Files.setPosixFilePermissions(group.toPath(),
                                      EnumSet.of(PosixFilePermission.OWNER_READ,
                                                 PosixFilePermission.OWNER_WRITE,
                                                 PosixFilePermission.OWNER_EXECUTE,
                                                 PosixFilePermission.GROUP_READ,
                                                 PosixFilePermission.GROUP_WRITE,
                                                 PosixFilePermission.GROUP_EXECUTE));
        File privateDir = new File(dir, "private");
        assertTrue("could not create the private fixture", privateDir.mkdirs());
        Files.setPosixFilePermissions(privateDir.toPath(),
                                      EnumSet.of(PosixFilePermission.OWNER_READ,
                                                 PosixFilePermission.OWNER_WRITE,
                                                 PosixFilePermission.OWNER_EXECUTE));
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("group/keep.txt", "kept".getBytes(StandardCharsets.UTF_8));
        entries.put("private/keep.txt", "kept".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        assertTrue("extract refused", FileUtil.extractZip(zip, dir));
        assertFalse("the world was given write access it did not have",
                    perms(group).contains(PosixFilePermission.OTHERS_WRITE));
        assertEquals("a directory that already existed was rewritten",
                     EnumSet.of(PosixFilePermission.OWNER_READ,
                                PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.OWNER_EXECUTE),
                     perms(privateDir));
    }

    /**
     * <p>An entry that reaches above the directory being extracted into is refused,
     * and nothing is written beside it. The archive an update ships is unpacked into
     * the install directory, so an entry like {@code ../../escaped.txt} would leave a
     * file the update can neither see nor undo, one level up and named for whatever
     * the archive chose.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void anEntryAboveTheTargetDirIsRefusedAndWritesNothing() throws Exception {
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("../escaped.txt", "escaped".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        File dir = _tmp.newFolder("install");
        assertFalse("a traversal entry reported success", FileUtil.extractZip(zip, dir));
        assertFalse("the entry was written above the install",
                    new File(_tmp.getRoot(), "escaped.txt").exists());
    }

    /**
     * <p>The same traversal written with a backslash is refused too: {@code \} is a
     * separator on every JVM that runs an install on Windows, and the substring test
     * this replaced only looked for {@code ..} anywhere in the name, so it caught
     * this entry by accident while also refusing ordinary filenames.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void anEntryUsingTheWindowsSeparatorIsRefused() throws Exception {
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("..\\..\\escaped.txt", "escaped".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        File dir = _tmp.newFolder("install");
        assertFalse("a backslash traversal entry reported success", FileUtil.extractZip(zip, dir));
        assertFalse("the entry was written above the install",
                    new File(_tmp.getRoot(), "escaped.txt").exists());
    }

    /**
     * <p>A name that only carries two dots inside a filename is an ordinary entry,
     * and a path that walks back and returns inside the target lands where it
     * resolves to. The substring guard refused both shapes, so an archive holding a
     * file named a..b.jar failed the whole update over a name that never left the
     * install directory.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void anOrdinaryNameCarryingTwoDotsIsExtracted() throws Exception {
        File zip = _tmp.newFile("update.zip");
        java.util.Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        entries.put("lib/a..b.jar", "two dots".getBytes(StandardCharsets.UTF_8));
        entries.put("lib/../lib/back.jar", "walked back".getBytes(StandardCharsets.UTF_8));
        entries.put("docs/x..y/note.txt", "a note".getBytes(StandardCharsets.UTF_8));
        makeZip(zip, entries);
        File dir = _tmp.newFolder("install");
        assertTrue("extract refused", FileUtil.extractZip(zip, dir));
        assertEquals("two dots", text(new File(dir, "lib/a..b.jar")));
        assertEquals("walked back", text(new File(dir, "lib/back.jar")));
        assertEquals("a note", text(new File(dir, "docs/x..y/note.txt")));
    }

    /**
     * <p>The permission set of a path.
     *
     * @param path the file or directory to read
     * @return its nine owner, group and other bits
     * @throws IOException if the path is gone or carries no POSIX permissions
     */
    private static Set<PosixFilePermission> perms(File path) throws IOException {
        return Files.getPosixFilePermissions(path.toPath());
    }

    /**
     * <p>Whether the filesystem behind a path carries POSIX permissions.
     *
     * @param path a path on the filesystem in question
     * @return true when its permission view is the POSIX one
     */
    private static boolean isPosix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /**
     * <p>A move that cannot happen - the temporary file is not there to move - is
     * reported as a failure and leaves the target holding what it held before.
     *
     * @throws Exception on a temporary folder or write failure
     */
    @Test
    public void replaceFileReportsAMoveThatCannotHappen() throws Exception {
        File dir = _tmp.newFolder("nowhere");
        File target = new File(dir, "i2p.jar");
        try (OutputStream out = new FileOutputStream(target)) {out.write("old jar".getBytes(StandardCharsets.UTF_8));}
        File tmp = new File(dir, "i2p.jar.tmp");
        assertFalse("a missing temporary file moved", FileUtil.replaceFile(target, tmp));
        assertEquals("old jar", text(target));
    }
}
