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
 * Tests how {@link FileUtil#extractZip} lands an entry on disk: an entry is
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
     * Runs the extraction cases; it holds no state.
     */
    public FileUtilExtractZipTest() {}

    /**
     * Holds the zip being extracted and the directory it is extracted into.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * A zip with one entry per map key, in insertion order.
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
     * Reads a file as text, or null if it does not exist.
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
     * An extracted entry ends up at its target path, and the file it was written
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
     * An entry that replaces an existing file is replaced whole. The jar an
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
     * The mode of the file being replaced survives the move: a rename installs a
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
     * Whether the filesystem behind a path carries POSIX permissions.
     *
     * @param path a path on the filesystem in question
     * @return true when its permission view is the POSIX one
     */
    private static boolean isPosix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /**
     * A move that cannot happen - the temporary file is not there to move - is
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
