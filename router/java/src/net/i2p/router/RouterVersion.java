package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.CoreVersion;

/**
 * <p>Expose a version string.
 *
 */
public class RouterVersion {
    /**
     * <p>The version constants are static and the only method is {@link #main}, so an instance
     * carries nothing.
     */
    public RouterVersion() {}

    /** <p>Deprecated, do not use. */
    public static final String ID = "Git";
    /** <p>The router version number. */
    public static final String VERSION = CoreVersion.VERSION;
    /** <p>For example: "beta", "alpha", "rc". */
    public static final String STATUS = "";
    /** <p>The router build number. */
    public static final long BUILD = 15;

    /** <p>For example "-test". */
    public static final String EXTRA = "+";
    /** <p>The full version string, combining version, build, and extra. */
    public static final String FULL_VERSION = VERSION + "-" + BUILD + EXTRA;

    /**
     * <p>Print the router and core version strings.
     *
     * @param args ignored; this utility takes no command-line arguments
     */
    public static void main(String[] args) {
        System.out.println("I2P+ Router version: " + FULL_VERSION); // NOSONAR CLI tool
        System.out.println("I2P+ Core version: " + CoreVersion.VERSION + EXTRA); // NOSONAR CLI tool
    }
}
