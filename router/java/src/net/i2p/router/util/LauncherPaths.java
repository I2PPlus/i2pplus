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
import net.i2p.util.Log;

/**
 * Points the command-line launchers shipped in the install directory at that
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
 * @since 0.9.72+
 */
public class LauncherPaths {

    /**
     * Set to false to leave the launchers alone, for a distribution that owns
     * these files.
     */
    public static final String PROP_ENABLED = "i2p.router.fillLauncherPaths";

    /**
     * The launchers an update ships with an empty install path.
     * {@code i2prouter} and {@code runplain.sh} are not listed: the installer
     * substitutes their path when it installs them, and an update does not
     * re-stage them.
     */
    static final String[] LAUNCHERS = {"eepget", "eephead", "i2ping", "hostping"};

    /**
     * The placeholder line as shipped - the variable assigned to nothing. A
     * launcher whose variable holds anything else needs no change.
     */
    private static final String EMPTY_ASSIGNMENT = "I2P=\"\"";

    /**
     * The start of the assignment, used to tell a real assignment from a comment
     * or a mention of the variable further into a line.
     */
    private static final String ASSIGNMENT = "I2P=";

    private final I2PAppContext _context;
    private final Log _log;

    /**
     * @param ctx the context, for the install directory and the log
     */
    public LauncherPaths(I2PAppContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(LauncherPaths.class);
    }

    /**
     * Fills the install directory into every launcher that still carries the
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
        if (!isQuotable(path)) {
            if (_log.shouldWarn()) {
                _log.warn("Install path cannot be written into the launchers -> It holds a character " +
                          "the shell would expand * Path: " + path);
            }
            return done;
        }
        for (String name : LAUNCHERS) {
            File launcher = new File(base, name);
            if (!launcher.isFile()) {continue;}
            try {
                byte[] raw = Files.readAllBytes(launcher.toPath());
                String updated = rewrite(new String(raw, StandardCharsets.UTF_8), path);
                if (updated == null) {continue;}
                write(launcher, updated.getBytes(StandardCharsets.UTF_8));
                done.add(name);
            } catch (IOException e) {
                if (_log.shouldWarn()) {
                    _log.warn("Pointing the launcher at this install failed for " + name, e);
                }
            }
        }
        if (!done.isEmpty() && _log.shouldInfo()) {
            _log.info("Command-line launchers pointed at this install -> Rewrote " + done.size() +
                      " of " + LAUNCHERS.length +
                      "\n* Scripts: " + String.join(", ", done) + " * Path: " + path);
        }
        return done;
    }

    /**
     * Pure: fill the install path into one launcher's text, replacing only the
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
     * Whether the path can go between double quotes in a shell script without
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
     * Replaces the launcher in one step, keeping the mode bits so the file stays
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
     * Log marker class for this helper - it names the rows above and carries no
     * behaviour of its own.
     */
    private static class RouterPathsMarker {
    }
}
