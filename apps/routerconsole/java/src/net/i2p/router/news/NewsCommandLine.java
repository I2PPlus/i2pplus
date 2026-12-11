package net.i2p.router.news;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.i2p.router.RouterCommandLine;
import net.i2p.router.RouterVersion;

/**
 * <p>Command line interface for news and blocklist management utilities.
 * <p>
 * Provides access to various news processing and blocklist management
 * tools through a unified command interface. Not intended as
 * a public API - applications and plugins should use the
 * specific classes for direct integration.
 * <p>
 * Supports execution of news parsing, blocklist generation,
 * and XML processing utilities with proper argument handling
 * and usage documentation.
 *
 * @since 0.9.28
 */
public class NewsCommandLine extends RouterCommandLine {

    /** <p>Additional command classes for news and blocklist management. */
    protected static final List<String> NCLASSES = Arrays.asList(new String[] {
        "com.vuze.plugins.mlab.MLabRunner",
        "net.i2p.router.news.BlocklistEntries",
        "net.i2p.router.news.NewsXMLParser",
        "net.i2p.router.update.NewsHandler"
    });

    /** <p>Protected constructor to prevent instantiation. */
    protected NewsCommandLine() {}

    /**
     * <p>Main entry point.
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        List<String> classes = new ArrayList<>(NCLASSES.size() + RouterCommandLine.RCLASSES.size() + RouterCommandLine.CLASSES.size());
        classes.addAll(NCLASSES);
        classes.addAll(RouterCommandLine.RCLASSES);
        classes.addAll(RouterCommandLine.CLASSES);
        if (args.length > 0) {
            RouterCommandLine.exec(args, classes);
        }
        RouterCommandLine.usage(classes);
        System.exit(1);
    }

    /**
     * <p>Print usage information.
     *
     * @param classes the list of available command classes
     */
    public static void usage(List<String> classes) {
        System.err.println("I2P Router Console version " + RouterVersion.FULL_VERSION + '\n' +
                           "USAGE: java -jar /path/to/routerconsole.jar command [args]");
        printCommands(classes);
    }
}
