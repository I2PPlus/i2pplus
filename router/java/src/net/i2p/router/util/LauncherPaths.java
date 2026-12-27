package net.i2p.router.util;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import net.i2p.I2PAppContext;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;

/**
 * <p>Points the command-line launchers shipped in the install directory at that
 * directory.
 *
 * <p>Every update payload stages {@code eepget}, {@code eephead},
 * {@code i2ping} and {@code hostping} with the install path left empty, so an
 * operator who edits the path in - which is what the script's own error message
 * tells them to do - has it undone by the next update. Filling it in at startup
 * makes the edit unnecessary and the update harmless: the value written is the
 * directory this router is actually running from.
 *
 * <p>Only the empty placeholder is touched. A launcher whose variable already
 * holds a value is left exactly as it is, so a hand-edited path, a distribution
 * package's path and a second fill-in pass are all no-ops.
 *
 * <p>An update also extracts these scripts readable and not runnable, so the
 * execute bit is given back here too - the same payload that undid the
 * operator's path edit left {@code ./hostping} unrunnable until someone
 * chmodded it by hand.
 *
 * @since 0.9.72+
 */
public class LauncherPaths {

    /**
     * <p>Set to false to leave the launchers alone, for a distribution that owns
     * these files.
     */
    public static final String PROP_ENABLED = "i2p.router.fillLauncherPaths";

    /**
     * <p>The launchers an update ships with an empty install path.
     * {@code i2prouter} and {@code runplain.sh} are not listed: the installer
     * substitutes their path when it installs them, and an update does not
     * re-stage them.
     */
    static final String[] LAUNCHERS = {"eepget", "eephead", "i2ping", "hostping"};

    /**
     * <p>The unix scripts an update payload copies into the install directory.
     * A zip carries no mode information, so extracting one writes these files
     * readable and not runnable: a launcher the operator could run before the
     * update fails with "Permission denied" after it. These are the five the
     * update zips stage, from the {@code prepupdate*} targets of build.xml.
     * {@code i2prouter} and {@code runplain.sh} are not listed - only the
     * installer stages those, and it sets the mode.
     */
    static final String[] UPDATE_SCRIPTS = {"eepget", "eephead", "i2ping", "hostping",
                                            "graceful_update"};

    /**
     * <p>The Windows launchers an update ships with the installer's placeholder still
     * in them. {@code i2prouter.bat} is not listed: the installer substitutes its
     * path when it installs it, and an update does not re-stage it.
     * <p>An update payload copies these three straight into the install directory,
     * and it is izpack that expands {@code %INSTALL_PATH%}, so the literal
     * placeholder is what lands on disk and the launcher runs against no install.
     */
    static final String[] WIN_LAUNCHERS = {"eepget.bat", "eephead.bat", "i2ping.bat"};

    /**
     * <p>The placeholder a shipped {@code .bat} launcher assigns to nothing - the same
     * defect as {@link #EMPTY_ASSIGNMENT}, in the other platform's form.
     */
    private static final String WIN_PLACEHOLDER = "%INSTALL_PATH%";

    /**
     * <p>The placeholder line as shipped - the variable assigned to nothing. A
     * launcher whose variable holds anything else needs no change.
     */
    private static final String EMPTY_ASSIGNMENT = "I2P=\"\"";

    /**
     * <p>The start of the assignment, used to tell a real assignment from a comment
     * or a mention of the variable further into a line.
     */
    private static final String ASSIGNMENT = "I2P=";

    /** <p>Context the install directory and the log come from. */
    private final I2PAppContext _context;

    /** <p>Logger for the rows this helper writes. */
    private final Log _log;

    /**
     * <p>Find and repair the launcher scripts for this install.
     *
     * @param ctx the context, for the install directory and the log
     */
    public LauncherPaths(I2PAppContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(LauncherPaths.class);
    }

    /**
     * <p>Fills the install directory into every launcher that still carries the
     * shipped placeholder.
     *
     * @return the launcher names this call rewrote, empty if none needed it
     */
    public List<String> fillIn() {
        List<String> done = new ArrayList<>(LAUNCHERS.length);
        File base = _context.getBaseDir();
        // A launcher is only worth editing in a real install, and getBaseDir()
        // falls back to the working directory, which is not always one.
        if (base == null || !new File(base, "lib" + File.separatorChar + "i2p.jar").isFile()) {
            return done;
        }
        String path = base.getAbsolutePath();
        if (!isQuotable(path) && _log.shouldWarn()) {
            _log.warn("Install path cannot be written into the shell launchers -> " +
                      "A character would be expanded" +
                      "\n* Path: " + path);
        }
        if (isQuotable(path)) {
            fill(base, LAUNCHERS, done, path, false);
        }
        // A Windows path is full of backslashes, which isQuotable() rejects for the
        // shell's sake; a .bat assignment takes them as they come.
        fill(base, WIN_LAUNCHERS, done, path, true);
        if (!done.isEmpty() && _log.shouldInfo()) {
            _log.info("Command-line launchers pointed at this install -> Rewrote " + done.size() +
                      " of " + (LAUNCHERS.length + WIN_LAUNCHERS.length) +
                      "\n* Scripts: " + String.join(", ", done) + " * Path: " + path);
        }
        restoreExecuteBit(base);
        return done;
    }

    /**
     * <p>Gives the execute bit back to every staged script that lost it, and says
     * so in one row.
     *
     * @param base the install directory holding the staged scripts
     */
    private void restoreExecuteBit(File base) {
        List<String> fixed = restoreExecuteBits(base);
        if (!fixed.isEmpty() && _log.shouldInfo()) {
            _log.info("Command-line launchers were not runnable -> Restored the execute bit" +
                      "\n* Scripts: " + String.join(", ", fixed));
        }
    }

    /**
     * <p>Pure decision: put the execute bit back on every staged script that is
     * missing it, and name the ones that changed.
     *
     * @param base the install directory holding the staged scripts
     * @return the script names this call made executable, empty if none needed it
     * @since 0.9.72+
     */
    static List<String> restoreExecuteBits(File base) {
        List<String> fixed = new ArrayList<>(UPDATE_SCRIPTS.length);
        for (String name : UPDATE_SCRIPTS) {
            File script = new File(base, name);
            if (needsExecuteBit(script) && FileUtil.setExecutable(script)) {fixed.add(name);}
        }
        return fixed;
    }

    /**
     * <p>Pure decision: does this staged script need its execute bit back?
     * <p>A script an update extracted is present and not runnable, which is the
     * case this exists for. An operator who took the bit off on purpose cannot be
     * told apart from an update that took it off, and running these scripts is
     * what the install documents, so putting it back is the reading that leaves a
     * working install.
     *
     * @param script a staged script, may be missing from the install
     * @return true when the file is there and cannot be executed
     * @since 0.9.72+
     */
    static boolean needsExecuteBit(File script) {
        return script.isFile() && !script.canExecute();
    }

    /**
     * <p>Rewrites the launchers of one platform that still carry their placeholder.
     *
     * @param base the install directory
     * @param names the launcher file names to try
     * @param done filled with the names this call rewrote
     * @param path the install directory as text
     * @param windows true to look for the {@code .bat} placeholder, false for the
     *                shell one
     */
    private void fill(File base, String[] names, List<String> done, String path, boolean windows) {
        for (String name : names) {
            File launcher = new File(base, name);
            if (!launcher.isFile()) {continue;}
            try {
                byte[] raw = Files.readAllBytes(launcher.toPath());
                String text = new String(raw, StandardCharsets.UTF_8);
                String updated = windows ? rewriteWindows(text, path) : rewrite(text, path);
                if (updated == null) {continue;}
                write(launcher, updated.getBytes(StandardCharsets.UTF_8));
                done.add(name);
            } catch (IOException e) {
                if (_log.shouldWarn()) {
                    _log.warn("Pointing launcher at this install failed -> Leaving it unchanged" +
                              " * File: " + name + Log.errorWords(e));
                }
            }
        }
    }

    /**
     * <p>Pure: fill the install path into one {@code .bat} launcher, replacing only
     * the assignment that still holds the installer's placeholder.
     *
     * @param text the launcher's contents, CRLF or LF
     * @param installPath the absolute directory to write
     * @return the new text, or null when the launcher needs no change
     * @since 0.9.72+
     */
    static String rewriteWindows(String text, String installPath) {
        if (installPath == null || installPath.isEmpty()) {return null;}
        String[] lines = text.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int at = line.indexOf(WIN_PLACEHOLDER);
            if (at < 0) {continue;}
            // Only the assignment, and only where the placeholder is its whole
            // value: an echo of the variable further down the script, or a line
            // already pointing somewhere, is not the placeholder.
            String head = line.substring(0, at).trim();
            if (!head.equals("set _I2PHOME=")) {continue;}
            String tail = line.substring(at + WIN_PLACEHOLDER.length()).trim();
            if (!tail.isEmpty()) {continue;}
            lines[i] = "set _I2PHOME=" + installPath +
                       (line.endsWith("\r") ? "\r" : "");
            changed = true;
            break;
        }
        return changed ? String.join("\n", lines) : null;
    }

    /**
     * <p>Pure: fill the install path into one launcher's text, replacing only the
     * empty placeholder assignment.
     *
     * @param text the script's contents
     * @param installPath the absolute directory to write, of a form
     *                    {@link #isQuotable(String)} accepts
     * @return the new text, or null when the script needs no change
     */
    static String rewrite(String text, String installPath) {
        if (installPath == null || !isQuotable(installPath)) {return null;}
        String[] lines = text.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int at = line.indexOf(EMPTY_ASSIGNMENT);
            if (at < 0) {continue;}
            // Only an assignment at the start of a line, ignoring indentation: a
            // commented-out example or a mention mid-line is not the placeholder.
            if (!line.substring(0, at).trim().isEmpty()) {continue;}
            lines[i] = line.substring(0, at) + ASSIGNMENT + '"' + installPath + '"' +
                       line.substring(at + EMPTY_ASSIGNMENT.length());
            changed = true;
            break;
        }
        return changed ? String.join("\n", lines) : null;
    }

    /**
     * <p>Whether the path can go between double quotes in a shell script without
     * being expanded or ending the string early.
     *
     * @param path the directory to check
     * @return true if writing it is safe
     */
    static boolean isQuotable(String path) {
        if (path == null || path.isEmpty()) {return false;}
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '"' || c == '$' || c == '`' || c == '\\' || c == '\n' || c == '\r') {return false;}
        }
        return true;
    }

    /**
     * <p>Replaces the launcher in one step, keeping the mode bits so the file stays
     * executable, and leaving the original in place if the write fails partway.
     *
     * @param launcher the file to replace
     * @param data the new contents
     * @throws IOException on any failure to read, write or rename
     */
    static void write(File launcher, byte[] data) throws IOException {
        Path target = launcher.toPath();
        Set<PosixFilePermission> perms = null;
        try {
            perms = Files.getPosixFilePermissions(target);
        } catch (IOException | UnsupportedOperationException e) {
            // not a posix filesystem - the file keeps whatever mode the rename gives it
        }
        Path tmp = target.resolveSibling(launcher.getName() + ".tmp");
        Files.write(tmp, data);
        if (perms != null) {
            try {
                Files.setPosixFilePermissions(tmp, perms);
            } catch (IOException | UnsupportedOperationException e) {
                // best effort - the caller's next pass sees the placeholder again
            }
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * <p>Log marker class for this helper - it names the rows above and carries no
     * behaviour of its own.
     */
    private static class RouterPathsMarker {

        /**
         * <p>The object a log row from this helper is attributed to; nothing about
         * it varies, and nothing constructs it.
         */
        private RouterPathsMarker() {
        }
    }
}
