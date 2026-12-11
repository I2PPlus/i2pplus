package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.DataHelper;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.zip.GZIPOutputStream;

import java.nio.charset.StandardCharsets;
/**
 * <p>File-based log writer thread that pulls log records from the LogManager,
 * writes them to the current logfile, and rotates the logs as necessary.
 *
 * @since 0.9.26 moved from {@link LogWriter}
 */
class FileLogWriter extends LogWriter {
    /** <p>The writer for the current log file, volatile as it changes on rotation. */
    private volatile Writer _currentOut;
    /** <p>Number of the current rotation. */
    private int _rotationNum = -1;
    /** <p>The file being written now. */
    private File _currentFile;
    /** <p>Bytes written to the current file. */
    private long _numBytesInCurrentFile;
    /** <p>True to make the log files group readable. */
    private boolean _groupReadable;

    /** <p>Most disk full errors logged. */
    private static final int MAX_DISKFULL_MESSAGES = 8;
    /** <p>Disk full errors logged so far. */
    private int _diskFullMessageCount;

    /**
     * <p>Creates a writer that drains log records to rotating files on disk.
     * @param manager the LogManager this writer drains records from; its
     *                configuration supplies the log directory and rotation settings
     */
    public FileLogWriter(LogManager manager) {
        super(manager);
    }

    /**
     * <p>File may not exist or have old logs in it if not opened yet.
     *
     * @return non-null
     */
    @Override
    public synchronized String currentFile() {
        if (_currentFile != null) return _currentFile.getAbsolutePath();
        String rv = getNextFile().getAbsolutePath();
        // so it doesn't increment every time we call this
        _rotationNum = -1;
        return rv;
    }

    /**
     * <p>Whether the group can traverse (search) an existing directory. Group
     * execute on the directory is what allows a group-readable file inside it to
     * be opened, so this is the check that decides whether group-readable log
     * files are actually reachable.
     *
     * @param dir the directory to test
     * @return true if the group has execute/search permission, or if permissions
     *         cannot be determined
     */
    static boolean isGroupTraversable(File dir) {
        if (!SecureFileOutputStream.canSetPerms() || !SecureDirectory.isNotWindows)
            return true;    // cannot tell; do not emit a spurious warning
        try {
            java.nio.file.attribute.PosixFileAttributes attrs =
                java.nio.file.Files.readAttributes(dir.toPath(),
                    java.nio.file.attribute.PosixFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return attrs.permissions().contains(
                java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE);
        } catch (Exception e) {
            return true;    // cannot tell; do not emit a spurious warning
        }
    }

    /**
     * <p>Write the record and its formatted text, using the record's priority.
     */
    @Override
    protected synchronized void writeRecord(LogRecord rec, String formatted) {
        writeRecord(rec.getPriority(), formatted);
    }

    /**
     * <p>Write the formatted record text at the given priority.
     */
    @Override
    protected synchronized void writeRecord(int priority, String val) {
        if (val == null) return;
        if (_currentOut == null) {
            rotateFile();
            if (_currentOut == null) return; // hosed
        }

        try {
            _currentOut.write(val);
            // may be a little off if a lot of multi-byte chars, but unlikely
            _numBytesInCurrentFile += val.length();
        } catch (Throwable t) {
            if (!_write) return;
            if (++_diskFullMessageCount < MAX_DISKFULL_MESSAGES) System.err.println("Error writing log, disk full? " + t);
        }
        if (_numBytesInCurrentFile >= _manager.getFileSize() - 1024) {
            rotateFile();
        }
    }

    /**
     * <p>Flush the log file writer.
     *
     * @since 0.9.19
     */
    @Override
    protected void flushWriter() {
        try {
            if (_currentOut != null) _currentOut.flush();
        } catch (IOException ioe) {
            if (_write && ++_diskFullMessageCount < MAX_DISKFULL_MESSAGES) System.err.println("Error writing the router log - disk full? " + ioe);
        }
    }

    /**
     * <p>Close the log file writer.
     *
     * @since 0.9.19 renamed from closeFile()
     */
    @Override
    protected void closeWriter() {
        closeWriter(_currentFile, false);
    }

    /**
     * <p>Gzip the closed file.
     *
     * @param currentFile the log file just closed, gzipped if it is large enough
     * @param threadGzipper if true, spin off a thread
     * @since 0.9.55
     */
    private void closeWriter(File currentFile, boolean threadGzipper) {
        Writer out = _currentOut;
        if (out != null) {
            try {
                out.close();
            } catch (IOException ioe) { /* ignored */ }
        }
        if (_manager.shouldGzip() && currentFile != null && currentFile.length() >= _manager.getMinGzipSize()) {
            Gzipper gzipper = new Gzipper(currentFile, _groupReadable);
            if (threadGzipper) {
                gzipper.setPriority(Thread.MIN_PRIORITY);
                gzipper.start(); // rotate asynchronously
            } else {
                gzipper.compress(); // shutdown synchronously
            }
        }
    }

    /**
     * <p>Rotate to the next file (or the first file if this is the first call)
     * <p>
     * Caller must synch.
     */
    private void rotateFile() {
        File old = _currentFile;
        File f = getNextFile();
        _currentFile = f;
        _numBytesInCurrentFile = 0;
        // Read the group-readable setting BEFORE creating the parent directory:
        // the directory's mode is fixed at creation, so a setting read afterwards
        // could only ever reach the file, leaving the parent at 700 and the
        // group-readable file unreachable behind it (a group cannot read a file it
        // cannot traverse). Read once here and used for both parent and file.
        _groupReadable = _manager.getContext().getBooleanProperty(LogManager.PROP_GROUP_READABLE);
        File parent = f.getParentFile();
        if (parent != null) {
            if (!parent.exists()) {
                File sd = new SecureDirectory(parent.getAbsolutePath(), _groupReadable);
                boolean ok = sd.mkdirs();
                if (!ok) {
                    System.err.println("Unable to create the parent directory: " + parent.getAbsolutePath());
                }
            } else if (_groupReadable && !isGroupTraversable(parent)) {
                // Pre-existing directory that the router did not create. Widening
                // it here would silently change the mode of a directory the
                // operator owns (logger.logFileName may point anywhere), so report
                // the exact fix instead — otherwise group-readable logs look
                // configured but remain unreadable to the group.
                System.err.println("Group-readable logs requested (" + LogManager.PROP_GROUP_READABLE +
                    "=true) but the log directory is not group-traversable" +
                    "\n* Directory: " + parent.getAbsolutePath() +
                    "\n* Run: chmod g+x " + parent.getAbsolutePath());
            }
            if (!parent.isDirectory()) {
                System.err.println("Cannot put the logs in a subdirectory of a plain file: " + f.getAbsolutePath());
            }
        }
        closeWriter(old, true);
        if (_manager.shouldGzip()) (new File(f.getPath() + ".gz")).delete();
        try {
            _currentOut = new BufferedWriter(new OutputStreamWriter(new SecureFileOutputStream(f), StandardCharsets.UTF_8));
            if (_groupReadable) {
                SecureFileOutputStream.setGroupPerms(f);
            }
        } catch (IOException ioe) {
            if (++_diskFullMessageCount < MAX_DISKFULL_MESSAGES) System.err.println("Error creating log file [" + f.getAbsolutePath() + "]" + ioe);
        }
    }

    /**
     * <p>Next file in the rotation.
     * <p>
     * Caller must sync.
     *
     * @return the next file
     */
    private File getNextFile() {
        String pattern = _manager.getBaseLogfilename();
        File f = new File(pattern);
        File base = null;
        if (!f.isAbsolute()) base = _manager.getContext().getLogDir();

        if ((pattern.indexOf('#') < 0) && (pattern.indexOf('@') <= 0)) {
            if (base != null) return new File(base, pattern);
            else return f;
        }

        int max = _manager.getRotationLimit();
        if (_rotationNum == -1) {
            return getFirstFile(base, pattern, max);
        }

        // we're in rotation, just go to the next
        _rotationNum++;
        if (_rotationNum > max) _rotationNum = 0;

        String newf = replace(pattern, _rotationNum);
        if (base != null) return new File(base, newf);
        return new File(newf);
    }

    /**
     * <p>Retrieve the first file, updating the rotation number accordingly
     * <p>
     * Caller must synch.
     *
     * @param base the log directory the file name is resolved against, null if
     *             the pattern is a full path
     * @param pattern the file name pattern where each # or @ is replaced by the
     *                rotation number
     * @param max the maximum number of rotation files
     * @return the first rotation file that does not exist yet, or the oldest
     *         one if all of them exist
     */
    private File getFirstFile(File base, String pattern, int max) {
        for (int i = 0; i < max; i++) {
            File f;
            if (base != null) f = new File(base, replace(pattern, i));
            else f = new File(replace(pattern, i));
            // check for file or file.gz
            if (!f.exists() && !(_manager.shouldGzip() && (new File(f.getPath() + ".gz").exists()))) {
                _rotationNum = i;
                return f;
            }
        }

        // all exist, pick the oldest to replace
        File oldest = null;
        for (int i = 0; i < max; i++) {
            File f;
            if (base != null) f = new File(base, replace(pattern, i));
            else f = new File(replace(pattern, i));
            if (oldest == null) {
                oldest = f;
            } else {
                // set file or file.gz for last mod check
                File ff;
                File oo;
                if (!_manager.shouldGzip() || f.exists()) ff = f;
                else ff = new File(f.getPath() + ".gz");
                if (!_manager.shouldGzip() || oldest.exists()) oo = oldest;
                else oo = new File(oldest.getPath() + ".gz");

                if (ff.lastModified() < oo.lastModified()) {
                    _rotationNum = i;
                    oldest = f;
                }
            }
        }
        return oldest;
    }

    /**
     * <p>Puts the rotation number into the file name.
     *
     * @param pattern the name with a hash placeholder
     * @param num the rotation number
     * @return the file name
     */
    private static final String replace(String pattern, int num) {
        int len = pattern.length();
        StringBuilder buf = new StringBuilder(len + 1);
        for (int i = 0; i < len; i++) {
            char c = pattern.charAt(i);
            if ((c != '#') && (c != '@')) buf.append(c);
            else buf.append(num);
        }
        return buf.toString();
    }

    /**
     * <p>Gzips a rotated log file in the background.
     *
     * @since 0.9.55
     */
    private static class Gzipper extends I2PAppThread {
        /** <p>The file to compress. */
        private final File _f;
        /** <p>True to make the result group readable. */
        private final boolean _groupReadable;

        /**
         * <p>Creates a background thread that gzips one rotated log file.
         *
         * @param f the rotated log file to compress
         * @param groupReadable apply 660 perms to the compressed file
         */
        public Gzipper(File f, boolean groupReadable) {
            super("LogGzipper");
            _f = f;
            _groupReadable = groupReadable;
        }

        /**
         * <p>Compress the rotated log file.
         */
        @Override
        public void run() {
            compress();
        }

        /**
         * <p>Compress the log file to a .gz file.
         */
        public void compress() {
            File to = new File(_f.getPath() + ".gz");
            try (InputStream in = new BufferedInputStream(new FileInputStream(_f));
                 OutputStream out = new BufferedOutputStream(new GZIPOutputStream(new SecureFileOutputStream(to)))) {
                DataHelper.copy(in, out);
                if (_groupReadable) {
                    SecureFileOutputStream.setGroupPerms(to);
                }
            } catch (IOException ioe) {
                System.out.println("Error compressing log file " + _f);
            } finally {
                to.setLastModified(_f.lastModified());
                _f.delete();
            }
        }
    }
}
