package net.i2p.util;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
/**
 * <p>General helper methods for messing with files
 * <p>
 * These are static methods that do NOT convert arguments
 * to absolute paths for a particular context and directory.
 * <p>
 * Callers should ALWAYS provide absolute paths as arguments,
 * and should NEVER assume files are in the current working directory.
 */
public class FileUtil {
    /**
     * <p>Constructor. Every operation here is a static function of the paths passed
     * to it, so an instance carries no state.
     */
    public FileUtil() {}

    /**
     * <p>Suffix of the file an extracted zip entry is written to before it is
     * renamed onto its target, so an entry that fails halfway never leaves a
     * half-written jar at the target path.
     */
    private static final String TMP_SUFFIX = ".tmp";

    /**
     * <p>Delete the path as well as any files or directories underneath it.
     *
     * @param path path to the directory being deleted
     * @param failIfNotEmpty if true, do not delete anything if the directory
     *                       is not empty (and return false)
     *
     * @return true if the path no longer exists (aka was removed),
     *         false if it remains
     */
    public static final boolean rmdir(String path, boolean failIfNotEmpty) {
        return rmdir(new File(path), failIfNotEmpty);
    }

    /**
     * <p>Delete the path as well as any files or directories underneath it.
     * A symbolic link is removed as a link, never followed, so whatever is on
     * the other side of it stays where it is.
     *
     * @param target the file or directory being deleted
     * @param failIfNotEmpty if true, do not delete anything if the directory
     *                       is not empty (and return false)
     *
     * @return true if the path no longer exists (aka was removed),
     *         false if it remains
     */
    public static final boolean rmdir(File target, boolean failIfNotEmpty) {
        if (Files.isSymbolicLink(target.toPath())) {
            // Remove the link itself. Following it would delete what is on the
            // other side - a directory the caller has no claim on, and one that
            // may belong to another user in a world-writable parent.
            return target.delete();
        }
        if (!target.exists()) {
            return true;
        }
        if (!target.isDirectory()) {
            return target.delete();
        } else {
            File[] children = target.listFiles();
            if (children == null) {
                return false;
            }
            if ((failIfNotEmpty) && (children.length > 0)) {
                return false;
            }
            for (int i = 0; i < children.length; i++) {
                if (!rmdir(children[i], failIfNotEmpty)) return false;

            }
            return target.delete();
        }
    }

    /**
     * <p>Whether a zip entry name stays inside the directory it is extracted to.
     * <p>
     * The name is walked segment by segment, on both separators a JVM may honour,
     * and a {@code ..} segment is refused once it would step above the extraction
     * directory itself - the shape of a zip-slip archive, in which an entry like
     * {@code ../../../../etc/cron.d/x} writes outside an install. A {@code .} or an
     * empty segment is dropped, as File resolves it to the same directory, and a
     * name that only carries two dots inside a filename (a..b.jar) is accepted,
     * which the substring test this replaces refused outright. Nothing is resolved
     * against the filesystem, so a symlinked directory in an install extracts into
     * its target exactly as it always has.
     *
     * @param name the entry name as stored in the archive
     * @return true if the entry may be written under the extraction directory
     * @since 0.9.72+
     */
    static boolean isEntryInsideTarget(String name) {
        int depth = 0;
        int start = 0;
        int len = name.length();
        while (start <= len) {
            int end = start;
            while (end < len && name.charAt(end) != '/' && name.charAt(end) != '\\') {
                end++;
            }
            String segment = name.substring(start, end);
            if (segment.equals("..")) {
                depth--;
                if (depth < 0) {return false;}
            } else if (!segment.isEmpty() && !segment.equals(".")) {
                depth++;
            }
            start = end + 1;
        }
        return true;
    }

    /**
     * <p>Extract every entry of the zip archive into targetDir, creating missing
     * parent directories as needed.
     * <p>
     * Since 0.7.12, any files inside the zip that have a .jar.pack or .war.pack suffix
     * are transparently unpacked to a .jar or .war file using unpack200.
     * Logs at WARN level to wrapper.log.
     *
     * @param zipfile the zip archive to extract
     * @param targetDir the directory the entries are written under, with any
     * missing parent directories created as needed
     * @return true if every entry was extracted, false if any entry was refused
     * or could not be read or written
     */
    public static boolean extractZip(File zipfile, File targetDir) {
        return extractZip(zipfile, targetDir, Log.WARN);
    }

    /**
     * <p>Warning - do not call any new classes from here, or
     * update will crash the JVM.
     *
     * @param zipfile the zip archive to extract
     * @param targetDir the directory the entries are written under, with any
     *                  missing parent directories created as needed
     * @param logLevel severity threshold for extraction progress messages;
     *                 messages at or below this level are printed
     * @return true if it was copied successfully
     * @since 0.9.7
     */
    public static boolean extractZip(File zipfile, File targetDir, int logLevel) {
        try (ZipFile zip = new ZipFile(zipfile)) {
            final byte[] buf = new byte[8192];
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry =  entries.nextElement();
                if (!isEntryInsideTarget(entry.getName())) {
                    System.err.println("Refusing to extract a zip entry above the target dir [" +
                                       entry.getName() + "]");
                    return false;
                }
                if (entry.getName().indexOf(0) >= 0) {
                    System.err.println("Refusing to extract a zip entry with null in it [" +
                                       entry.getName() + "]");
                    return false;
                }
                File target = new File(targetDir, entry.getName());
                File parent = target.getParentFile();
                if ((parent != null) && (!parent.exists())) {
                    boolean parentsOk = parent.mkdirs();
                    if (!parentsOk) {
                        if (logLevel <= Log.ERROR) {
                            System.err.println("Unable to create the parent dir for " +
                                               entry.getName() + ": [" +
                                               parent.getAbsolutePath() + "]");
                        }
                        return false;
                    }
                    addGroupAccess(parent);
                }
                if (entry.isDirectory()) {
                    if (!target.exists()) {
                        boolean created = target.mkdirs();
                        if (!created) {
                            if (logLevel <= Log.ERROR) {
                                System.err.println("Unable to create the directory [" +
                                                   entry.getName() + "]");
                            }
                            return false;
                        }
                        addGroupAccess(target);
                        if (logLevel <= Log.INFO) {
                            System.err.println("Creating directory [" + entry.getName() + "]");
                        }
                    }
                } else {
                    // Write the entry next to its target and move it in only once
                    // the whole entry is on disk. Writing straight onto the target
                    // truncates it first, so an entry that fails halfway - a full
                    // disk, a JVM killed mid-update, a .pack that will not unpack -
                    // leaves a zero-length or half-written jar in lib/, which is how
                    // a failed update ends up booting a router into
                    // NoClassDefFoundError. A rename is also the only form that is
                    // safe for a jar this same JVM still holds open: its descriptor
                    // keeps pointing at the old inode.
                    File tmp = new File(target.getParentFile(), target.getName() + TMP_SUFFIX);
                    try (InputStream in = zip.getInputStream(entry)) {
                        if (entry.getName().endsWith(".jar.pack") || entry.getName().endsWith(".war.pack")) {
                            target = new File(targetDir, entry.getName().substring(0, entry.getName().length() - ".pack".length()));
                            tmp = new File(target.getParentFile(), target.getName() + TMP_SUFFIX);
                            try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(tmp))) {
                                unpack(in, jos);
                            }
                            if (logLevel <= Log.INFO) {
                                System.err.println("File [" + entry.getName() +
                                                   "] extracted and unpacked");
                            }
                        } else {
                            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                                // We do NOT use DataHelper.copy() because it loads new classes
                                // and causes the update to crash.
                                // DataHelper.copy(in, fos);
                                int read;
                                while ((read = in.read(buf)) != -1) {
                                    fos.write(buf, 0, read);
                                }
                                if (logLevel == Log.DEBUG) {
                                    System.err.println("File [" + entry.getName() +
                                                       "] extracted");
                                }
                            }
                        }
                        if (!replaceFile(target, tmp)) {
                            if (logLevel <= Log.ERROR) {
                                System.err.println("Unable to move the extracted file into place [" +
                                                   entry.getName() + "]");
                            }
                            return false;
                        }
                        addGroupAccess(target);
                    } catch (IOException ioe) {
                        tmp.delete();
                        if (logLevel <= Log.ERROR) {
                            System.err.println("Error extracting the zip entry (" +
                                               entry.getName() + ')');
                            if (ioe.getMessage() != null && ioe.getMessage().indexOf("CAFED00D") >= 0) System.err.println("This may be caused by a packed library that requires Java 1.6" +
                                               "\n* Your Java version is: " + System.getProperty("java.version"));
                            ioe.printStackTrace();
                        }
                        return false;
                    } catch (Exception e) {
                        tmp.delete();
                        // Oracle unpack() should throw an IOE but other problems can happen, e.g:
                        // java.lang.reflect.InvocationTargetException
                        // Caused by: java.util.zip.ZipException: duplicate entry: xxxxx
                        if (logLevel <= Log.ERROR) {
                            System.err.println("Error extracting the zip entry (" +
                                               entry.getName() + ')');
                            e.printStackTrace();
                        }
                        return false;
                    }
                }
            }
            return true;
        } catch (IOException ioe) {
            if (logLevel <= Log.ERROR) {
                System.err.println("Unable to extract the zip file");
                ioe.printStackTrace();
            }
            return false;
        }
    }

    /**
     * <p>Move a fully written file onto its target path, replacing whatever is
     * already there.
     * <p>
     * A rename, and not a write onto the target, is what keeps a failed or
     * interrupted update from leaving a truncated jar at a path the next boot
     * will load classes from. It is also safe for a jar this JVM already has
     * open: the open descriptor keeps the old file's inode. The rename is atomic
     * where POSIX rename semantics hold; Windows refuses to rename onto an
     * existing file, so there the old one is removed first - the JVM opens the
     * jars it has loaded with delete sharing, so removing one is allowed.
     * <p>
     * A rename replaces the inode, so the mode of the file that was there is
     * carried over by hand: the update ships scripts such as lib/wrapper, and
     * they would otherwise lose their execute bit.
     *
     * @param target the path the entry ends up at
     * @param tmp the fully written temporary file sitting beside it
     * @return true if the target now holds the temporary file's bytes; the
     *         temporary file is gone either way. A temporary file that is not
     *         there is reported as false with the target left exactly as it was.
     * @since 0.9.72+
     */
    static boolean replaceFile(File target, File tmp) {
        if (!tmp.isFile()) {return false;}
        boolean wasExecutable = target.canExecute();
        boolean ok = tmp.renameTo(target);
        if (!ok && target.exists()) {
            // Windows only: make room, then move in
            if (target.delete()) {ok = tmp.renameTo(target);}
        }
        if (ok) {
            if (wasExecutable) {target.setExecutable(true);}
        } else {
            tmp.delete();
        }
        return ok;
    }

    /**
     * <p>Gives the group the access the owner has on a path an extraction just
     * created or replaced: read and write, plus execute where the owner has
     * execute. An install runs as a service account and is administered by an
     * account in that group, but an entry written by the JVM lands at the
     * process umask - 0644 with the usual 022 - so every file an update
     * installs is read-only to the group that has to edit it afterwards.
     * <p>
     * Additive, never subtractive: bits already set are kept, so a mode someone
     * chose by hand stays as chosen, and a path that already has the group bits
     * is left alone without a syscall. Only paths this extraction made or
     * replaced are touched - the permission API rewrites the mode from the nine
     * owner/group/other bits alone and so would clear a setgid directory, and a
     * directory that already exists was set up by someone else.
     * <p>
     * The permission classes are JDK classes, not I2P classes, so calling this
     * from the update path is safe after the jars have been replaced.
     *
     * @param path the file or directory to open up to the group
     * @since 0.9.72+
     */
    static void addGroupAccess(File path) {
        try {
            Set<PosixFilePermission> current = Files.getPosixFilePermissions(path.toPath());
            EnumSet<PosixFilePermission> wanted = EnumSet.copyOf(current);
            wanted.add(PosixFilePermission.GROUP_READ);
            wanted.add(PosixFilePermission.GROUP_WRITE);
            if (current.contains(PosixFilePermission.OWNER_EXECUTE)) {
                wanted.add(PosixFilePermission.GROUP_EXECUTE);
            }
            if (wanted.equals(current)) {return;}
            Files.setPosixFilePermissions(path.toPath(), wanted);
        } catch (IOException ioe) {
            // the path is gone or the filesystem has no permission support
        } catch (UnsupportedOperationException uoe) {
            // not a POSIX filesystem (e.g. Windows), ignore
        }
    }

    /**
     * <p>Verify the integrity of a zipfile.
     * There doesn't seem to be any library function to do this,
     * so we basically go through all the motions of {@link #extractZip} above,
     * unzipping everything but throwing away the data.
     * <p>
     * Todo: verify zip header? Although this would break the undocumented
     * practice of renaming the i2pupdate.sud file to i2pupdate.zip and
     * letting the unzip method skip over the leading 56 bytes of
     * "junk" (sig and version).
     *
     * @param zipfile the zip archive to check, whose entries are decompressed
     * and discarded rather than written out
     * @return true if ok
     */
    public static boolean verifyZip(File zipfile) {
        try (ZipFile zip = new ZipFile(zipfile)) {
            byte[] buf = new byte[16 * 1024];
            Enumeration<? extends ZipEntry> entries = zip.entries();
            boolean p200TestRequired = true;
            while (entries.hasMoreElements()) {
                ZipEntry entry =  entries.nextElement();
                if (entry.getName().indexOf("..") != -1) {
                    System.err.println("Refusing to extract a zip entry with '..' in the name [" +
                                       entry.getName() + "]");
                    return false;
                }
                if (entry.isDirectory()) {
                    // noop
                } else {
                    if (p200TestRequired && (entry.getName().endsWith(".jar.pack") || entry.getName().endsWith(".war.pack"))) {
                        if (!isPack200Supported()) {
                            System.err.println("Zip verify failed, your JVM does not" +
                                               " support unpack200");
                            return false;
                        }
                        p200TestRequired = false;
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        while ((in.read(buf)) != -1) {
                            // throw the data away
                        }
                    } catch (IOException ioe) {
                        System.err.println("Error extracting the zip entry (" +
                                           entry.getName() + "]");
                        ioe.printStackTrace();
                        return false;
                    }
                }
            }
            return true;
        } catch (IOException ioe) {
            System.err.println("Unable to extract the zip file");
            ioe.printStackTrace();
            return false;
        }
    }

    /**
     * <p>Public since 0.8.3.
     *
     * @return whether pack200 supported
     * @since 0.8.1
     */
    public static boolean isPack200Supported() {
        return P200 != null || findPack200Class() != null;
    }

    /**
     * <p>The unpacker implementation class, resolved once by {@link #findPack200Class}.
     * <p>
     * Set to null permanently when no unpacker is on the classpath, so we do not
     * retry the (failing) class lookup on every .pack entry in an update zip.
     */
    private static volatile Class<?> P200;

    /**
     * <p>Locate a Pack200 unpacker.
     * <p>
     * The JDK's own java.util.jar.Pack200 was removed in Java 14, so on every
     * Java we support the only implementation is the io.pack200 fork, shipped as
     * lib/pack200.jar in the update payload itself. Loading it reflectively keeps
     * it off the compile classpath, so the router still starts without it.
     *
     * @return the Pack200 class, or null if unavailable
     */
    private static Class<?> findPack200Class() {
        Class<?> p200 = P200;
        if (p200 != null) return p200;
        synchronized (FileUtil.class) {
            if (P200 == null) {
                try {
                    // https://github.com/pack200/pack200
                    P200 = Class.forName("io.pack200.Pack200", true, ClassLoader.getSystemClassLoader());
                } catch (ClassNotFoundException e) {
                    // leave P200 null; callers report "unsupported"
                }
            }
        }
        return P200;
    }

    /**
     * <p>Unpack a .pack stream with the io.pack200 fork, discovered at runtime so the
     * jar is not required at compile time.
     * <p>
     * Caller must close streams.
     *
     * @param in the .pack format input stream to read from
     * @param out the jar output stream the unpacked entries are written to
     * @throws IOException on unpack error or if the library is unavailable.
     * Will not throw ClassNotFoundException.
     * @throws java.lang.reflect.InvocationTargetException on duplicate zip entries in the packed jar
     * @since 0.8.1
     */
    private static void unpack(InputStream in, JarOutputStream out) throws Exception {
        Class<?> p200 = findPack200Class();
        if (p200 == null)
            throw new IOException("Unpack200 not supported");
        Method newUnpacker = p200.getMethod("newUnpacker");
        Object unpacker = newUnpacker.invoke(null, (Object[]) null);
        Method unpack = unpacker.getClass().getMethod("unpack", InputStream.class, JarOutputStream.class);
        // throws IOException
        unpack.invoke(unpacker, new Object[] {in, out});
    }

    /**
     * <p>Read in the last few lines of a (newline delimited) textfile, or null if
     * the file doesn't exist.
     * <p>
     * Warning - this inefficiently allocates a StringBuilder of size maxNumLines*80,
     * so don't make it too big.
     * Warning - converts \r\n to \n
     * Warning - inefficient if startAtBeginning is false, see console LogsHelper for better version.
     *
     * @param filename the path of the newline-delimited text file to read
     * @param maxNumLines max number of lines (or -1 for unlimited)
     * @param startAtBeginning if true, read the first maxNumLines, otherwise read
     * the last maxNumLines
     *
     * @return string or null; does not throw IOException.
     */
    public static String readTextFile(String filename, int maxNumLines, boolean startAtBeginning) {
        File f = new File(filename);
        if (!f.exists()) return null;
        try (FileInputStream fis = new FileInputStream(f);
             BufferedInputStream bis = new BufferedInputStream(fis);
             BufferedReader in = new BufferedReader(new InputStreamReader(bis, StandardCharsets.UTF_8))) {
            List<String> lines = new ArrayList<>(maxNumLines > 0 ? maxNumLines : 64);
            String line = null;
            while ((line = in.readLine()) != null) {
                lines.add(line);
                if ((maxNumLines > 0) && (lines.size() >= maxNumLines)) {
                    if (startAtBeginning) break;
                    else lines.remove(0);
                }
            }
            StringBuilder buf = new StringBuilder(lines.size() * 80);
            for (int i = 0; i < lines.size(); i++) {
                buf.append(lines.get(i)).append('\n');
            }
            return buf.toString();
        } catch (IOException ioe) {
            return null;
        }
    }

    /**
     * <p>Dump the contents of the given path (relative to the root) to the output
     * stream.  The path must not go above the root, either - if it does, it will
     * throw a FileNotFoundException
     * <p>
     * Closes the OutputStream out on successful completion
     * but leaves it open when throwing IOE.
     *
     * @param path the file to dump, relative to the root, which may not escape
     *             the root directory
     * @param root the directory that path is resolved against
     * @param out the stream the file is copied to; closed on successful
     *            completion but left open when an IOException is thrown
     * @throws FileNotFoundException if path is empty, does not exist, or
     *                               resolves outside the root directory
     */
    public static void readFile(String path, String root, OutputStream out) throws IOException {
        File rootDir = new File(root);
        while (path.startsWith("/") && (!path.isEmpty())) path = path.substring(1);
        if (path.length() <= 0) throw new FileNotFoundException("Not serving up the root dir");
        File target = new File(rootDir, path);
        if (!target.exists()) throw new FileNotFoundException("Requested file does not exist: " + path);
        String targetStr = target.getCanonicalPath();
        String rootDirStr = rootDir.getCanonicalPath();
        // Require a path-separator boundary so that a sibling directory whose name
        // shares the root's prefix (e.g. "docs" vs. "docs-old") cannot pass the check.
        String rootPrefix = rootDirStr.endsWith(File.separator)
                          ? rootDirStr
                          : rootDirStr + File.separator;
        if (!targetStr.startsWith(rootPrefix))
            throw new FileNotFoundException("Requested file is outside the root dir: " + path);

        try (FileInputStream in = new FileInputStream(target)) {
            DataHelper.copy(in, out);
            try {
                out.close();
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Copy the file, optionally overwriting the destination.
     *
     * @param source the path of the file to copy
     * @param dest the path of the copy to create
     * @param overwriteExisting if true, replace dest when it already exists
     * @return true if it was copied successfully
     */
    public static boolean copy(String source, String dest, boolean overwriteExisting) {
        return copy(source, dest, overwriteExisting, false);
    }

    /**
     * <p>Copy the file, optionally overwriting the destination, optionally logging failures.
     *
     * @param source the path of the file to copy
     * @param dest the path of the copy to create
     * @param overwriteExisting if true, replace dest when it already exists
     * @param quiet don't log fails to wrapper log if true
     * @return true if it was copied successfully
     */
    public static boolean copy(String source, String dest, boolean overwriteExisting, boolean quiet) {
        File src = new File(source);
        File dst = new File(dest);
        return copy(src, dst, overwriteExisting, quiet);
    }

    /**
     * <p>Copy the file, optionally overwriting the destination, optionally logging failures.
     *
     * @param src the existing file to copy
     * @param dst the destination, which is treated as a directory when one
     *            already exists at that path
     * @param overwriteExisting if true, replace dst when it already exists
     * @param quiet don't log fails to wrapper log if true
     * @return true if it was copied successfully
     * @since 0.8.8
     */
    public static boolean copy(File src, File dst, boolean overwriteExisting, boolean quiet) {
        if (dst.exists() && dst.isDirectory()) dst = new File(dst, src.getName());

        if (!src.exists()) return false;
        if (dst.exists() && !overwriteExisting) return false;

        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            // We do NOT use DataHelper.copy() because it's used in installer.jar
            // which does not contain DataHelper
            // DataHelper.copy(in, out);
            int read;
            byte[] buf = new byte[4096];
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
            }
            return true;
        } catch (IOException ioe) {
            if (!quiet) ioe.printStackTrace();
            return false;
        }
    }

    /**
     * <p>Try to rename, if it doesn't work then copy and delete the old.
     * Always overwrites any existing "to" file.
     * Method moved from SingleFileNamingService.
     *
     * @param from the existing file to rename or move
     * @param to the destination path, which is replaced if it already exists
     * @return true if it was renamed / copied successfully
     * @since 0.8.8
     */
    public static boolean rename(File from, File to) {
        if (!from.exists()) return false;
        boolean success = false;
        boolean isWindows = SystemVersion.isWindows();
        // overwrite fails on windows
        boolean exists = to.exists();
        if (!isWindows || !exists) success = from.renameTo(to);
        if (!success) {
            if (exists && to.delete()) success = from.renameTo(to);
            if (!success) {
                // hard way
                success = copy(from, to, true, true);
                if (success) from.delete();
            }
        }
        return success;
    }

    /**
     * <p>A file's location as a log row names it - the path relative to the config
     * directory when the file is under that directory, the path relative to the
     * install directory when it is under that one, and the absolute path anywhere
     * else.
     * <p>A row that prints {@link File#getAbsolutePath()} puts the install
     * directory, and with it the account that owns it, into a log the operator
     * pastes into a help ticket - a fact about one machine and nothing about the
     * file, and one that pins every example written from such a log to that
     * install. The relative form is what the advice on those rows acts on: "delete
     * that file and restart" is answered by a reader who knows where their own
     * config directory is, and a list the packager installed is found the same way
     * from the install directory. The config directory is tried first because the
     * reader's own files are the ones that row is usually about, and a file under
     * both directories is named from it.
     *
     * @param f the file to name, not null
     * @return the location to log, never null
     * @since 0.9.72+
     */
    public static String displayPath(File f) {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        File cfg = ctx.getConfigDir();
        File inst = ctx.getBaseDir();
        return displayPath(f, cfg != null ? cfg.getAbsolutePath() : null,
                           inst != null ? inst.getAbsolutePath() : null);
    }

    /**
     * <p>The same choice with one base named, so the rule can be checked without a
     * context.
     *
     * @param f the file to name, not null
     * @param configDir the directory to make the path relative to, null or empty to
     *                  keep the absolute path
     * @return the location to log, never null
     * @since 0.9.72+
     */
    static String displayPath(File f, String configDir) {
        return displayPath(f, configDir, null);
    }

    /**
     * <p>The same choice with both bases named, tried in order: the first directory
     * the file is under wins, and a file under neither keeps its absolute path.
     *
     * @param f the file to name, not null
     * @param configDir the reader's config directory, tried first, null or empty to
     *                  skip it
     * @param installDir the directory the router was installed into, tried second,
     *                   null or empty to skip it
     * @return the location to log, never null
     * @since 0.9.72+
     */
    static String displayPath(File f, String configDir, String installDir) {
        String abs = f.getAbsolutePath();
        String rel = relativize(abs, configDir);
        if (rel == null) {rel = relativize(abs, installDir);}
        return rel != null ? rel : abs;
    }

    /**
     * <p>{@code abs} with the directory's own prefix cut off, or null when the file
     * is not under that directory. A directory written with a trailing separator
     * names the same directory and a sibling whose name merely begins with it does
     * not hold the file, so the separator is required at the cut - cutting without
     * it renders a location that looks relative and resolves to nothing.
     *
     * @param abs the absolute path to shorten
     * @param dir the directory to cut, null or empty for none
     * @return the path from that directory down, or null when it does not hold the
     *         file
     * @since 0.9.72+
     */
    private static String relativize(String abs, String dir) {
        if (dir == null || dir.isEmpty()) {return null;}
        String p = dir.endsWith(File.separator) ? dir : dir + File.separator;
        return abs.startsWith(p) ? abs.substring(p.length()) : null;
    }

    /**
     * <p>Adds the execute bit to a file, leaving its other permissions alone. Any
     * code that puts a script in place from an archive should call it: extracting
     * a zip writes each file with this process' umask, so a script an update
     * delivers arrives not runnable however it was stored in the archive. A file
     * that is already executable is left untouched, since setting the bit again
     * widens it to every account on the machine. Windows has no execute bit, so
     * the call reports success without changing anything.
     *
     * @param file the file to make runnable
     * @return true if the file is now executable by this process, false if it is
     *         missing or the bit could not be set
     * @since 0.9.72+
     */
    public static boolean setExecutable(File file) {
        if (file.canExecute())
            return true;
        return file.setExecutable(true, false) && file.canExecute();
    }

    /**
     * <p>Usage: FileUtil (delete path | copy source dest | rename from to | unzip path.zip).
     *
     * @param args the subcommand and its operands: delete path | copy source
     * dest | rename from to | unzip path.zip
     */
    public static void main(String[] args) {
        if ((args == null) || (args.length < 2)) {
            System.err.println("Usage: delete path | copy source dest | rename from to | unzip path.zip");
        } else if ("delete".equals(args[0])) {
            boolean deleted = FileUtil.rmdir(args[1], false);
            if (!deleted) System.err.println("Error deleting [" + args[1] + "]");
        } else if ("copy".equals(args[0])) {
            boolean copied = FileUtil.copy(args[1], args[2], false);
            if (!copied) System.err.println("Error copying [" + args[1] + "] to [" + args[2] + "]");
        } else if ("unzip".equals(args[0])) {
            File f = new File(args[1]);
            File to = new File("tmp");
            to.mkdir();
            boolean copied = verifyZip(f);
            if (!copied) System.err.println("Error verifying " + args[1]);
            copied = extractZip(f, to);
            if (copied) System.err.println("Unzipped [" + args[1] + "] to [" + to + "]");
            else System.err.println("Error unzipping [" + args[1] + "] to [" + to + "]");
        } else if ("rename".equals(args[0])) {
            boolean success = rename(new File(args[1]), new File(args[2]));
            if (!success) System.err.println("Error renaming [" + args[1] + "] to [" + args[2] + "]");
        } else {
            System.err.println("Usage: delete path | copy source dest | rename from to | unzip path.zip");
        }
    }

}
