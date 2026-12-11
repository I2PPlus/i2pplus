package net.i2p.router;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * <p>Simple command line access to various utilities.
 * Not a public API. Subject to change.
 * Apps and plugins should use specific classes.
 *
 * @since 0.9.25
 */
public class RouterCommandLine extends net.i2p.util.CommandLine {

    /**
     * <p>Classes the router scans at startup to see whether to load them.
     */
    protected static final List<String> RCLASSES = Collections.unmodifiableList(Arrays.asList(new String[] { // NOSONAR S3878
        "com.maxmind.geoip2.DatabaseReader",
        "net.i2p.data.router.RouterInfo",
        "net.i2p.data.router.RouterKeyGenerator",
        "net.i2p.router.MultiRouter",
        "net.i2p.router.Router",
        "net.i2p.router.RouterLaunch",
        "net.i2p.router.RouterVersion",
        "net.i2p.router.crypto.FamilyKeyCrypto",
        "net.i2p.router.naming.BlockfileNamingService",
        "net.i2p.router.networkdb.reseed.Reseeder",
        "net.i2p.router.peermanager.ProfileOrganizer",
        "net.i2p.router.tasks.CryptoChecker",
        "net.i2p.router.time.NtpClient",
        "net.i2p.router.transport.GeoIP",
        "net.i2p.router.transport.GeoIPv6",
        "net.i2p.router.transport.udp.MTU",
        "net.i2p.router.transport.UPnP"
    }));

    /**
     * <p>Instances do nothing; the entry point is the static main.
     */
    protected RouterCommandLine() {}

    /**
     * <p>Parse the command line and execute the requested command.
     *
     * @param args the command line arguments
     */
    public static void main(String[] args) {
        List<String> classes = new ArrayList<>(RCLASSES.size() + CLASSES.size());
        classes.addAll(RCLASSES);
        classes.addAll(CLASSES);
        if (args.length > 0) {
            exec(args, classes);
        }
        usage(classes);
        System.exit(1);
    }

    /**
     * <p>Print usage information and the list of available commands.
     *
     * @param classes the command classes
     */
    public static void usage(List<String> classes) {
        System.err.println("I2P Router version " + RouterVersion.FULL_VERSION + '\n' +
                           "USAGE: java -jar /path/to/router.jar command [args]"); // NOSONAR CLI tool
        printCommands(classes);
    }
}
