package net.i2p.util;

import net.i2p.I2PAppContext;

import java.io.File;

/**
 * <p>Prevent systemd from deleting our temp dir or any dirs or files in it.
 * Scheduled by {@link I2PAppContext} when the temp dir is created.
 * <p>
 * To configure/test systemd: Edit file /usr/lib/tmpfiles.d/tmp.conf,
 * change line
 * D /tmp 1777 root root -
 * to
 * D /tmp 1777 root root 24h
 * <p>
 * Ref: https://lwn.net/Articles/975565/
 * Ref: https://systemd.io/TEMPORARY_DIRECTORIES/
 * Ref: man systemd-tmpfiles; man tmpfiles.d.
 *
 * @since 0.9.64
 */
public class TempDirScanner extends SimpleTimer2.TimedEvent {
    /** <p>Context whose temp directory is scanned. */
    private final I2PAppContext ctx;

    /**
     * <p>Milliseconds between scans, a little under a day. systemd's default for
     * /tmp is 10 days, distro dependent, so scan sooner to be safe. Anything
     * that has to decide whether a temp directory is still in use uses this: a
     * running JVM re-touches everything in its own temp dir once an interval.
     *
     * @since 0.9.72+
     */
    public static final long KEEPALIVE_INTERVAL = 23 * 60 * 60 * 1000L;

    /**
     * <p>Schedules itself.
     *
     * @param context the app context whose temp dir is kept alive and whose timer scans it
     */
    public TempDirScanner(I2PAppContext context) {
        super(context.simpleTimer2());
        ctx = context;
        schedule(KEEPALIVE_INTERVAL);
    }

    @Override
    public void timeReached() {
        scan(ctx.getTempDir());
        schedule(KEEPALIVE_INTERVAL);
    }

    /**
     * <p>Recursively timestamp all files and empty dirs
     * We can't count on the filesystem updating access time.
     * This should not affect any known usage of our temp dir.
     *
     * @param f the file or directory to scan
     */
    @SuppressWarnings("PMD.AvoidInfiniteRecursion")
    private static void scan(File f) {
        if (f.isDirectory()) {
            File[] files = f.listFiles();
            if (files != null) {
                if (files.length > 0) {
                    for (File ff : files) {
                        scan(ff);
                    }
                } else {
                    // Update last mod time on empty directories
                    f.setLastModified(System.currentTimeMillis());
                }
            }
        } else if (f.isFile()) {
            f.setLastModified(System.currentTimeMillis());
        }
    }
}
