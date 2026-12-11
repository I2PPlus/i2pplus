package net.i2p.addressbook;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

import net.i2p.I2PAppContext;
import net.i2p.client.naming.NamingService;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketManagerFactory;
import net.i2p.data.Destination;

/**
 * <p>Simple command-line ping tool
 * Provides I2PIng-compatible functionality with direct I2PSocketManager usage.
 */
public class HostPing {

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Resolver of the local destination names. */
    private final NamingService _namingService;

    /** <p>Pings sent by default. */
    private static final int DEFAULT_COUNT = 10;
    /** <p>Time allowed for one reply, in ms. */
    private static final int DEFAULT_TIMEOUT = 8000;
    /** <p>Default lease set encryption types to try. */
    private static final String DEFAULT_LEASESET_TYPE = "6,4";
    /** <p>Matches a full destination in a command line argument. */
    private static final Pattern DEST_PATTERN = Pattern.compile("^[A-Za-z0-9~\\-]+$");
    /** <p>Matches a base32 address in a command line argument. */
    private static final Pattern B32_PATTERN = Pattern.compile("^[a-z2-7]+$");
    /** <p>Matches a hostname to resolve in a command line argument. */
    private static final Pattern HOSTNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9\\-]+$");
    /** <p>Splits a command line argument on the equals sign. */
    private static final Pattern EQUALS_SPLIT = Pattern.compile("=");

    /** <p>Number of pings to send. */
    private int _count = DEFAULT_COUNT;
    /** <p>Time allowed for one reply, in ms. */
    private int _timeout = DEFAULT_TIMEOUT;
    /** <p>The lease set encryption types to try. */
    private String _leaseSetType = DEFAULT_LEASESET_TYPE;
    /** <p>True to send the pings one after another. */
    private boolean _consecutiveMode = false;
    /** <p>True to print the debug detail. */
    private boolean _debug = false;

    /**
     * <p>The client session every ping of one run shares, built on first use and
     * released when the run ends. Null between runs.
     *
     * @since 0.9.72+
     */
    private I2PSocketManager _manager;

    /**
     * <p>Default constructor, uses global context.
     */
    public HostPing() {
        _context = I2PAppContext.getGlobalContext();
        _namingService = _context.namingService();
    }

    /**
     * <p>Ping a single destination.
     * @param destination the .i2p hostname, b32, or b64 address
     * @return 0 if all pings succeeded, 1 otherwise
     */
    public int pingDestination(String destination) {
        System.out.println(" • Opening tunnel...");
        try {
            if (_consecutiveMode) {
                return pingConsecutive(destination);
            } else {
                return pingMultiple(destination);
            }
        } finally {
            // The session is the destination and the two client tunnels this run
            // built; leaving them behind makes the router hold them until the
            // socket is noticed dead.
            closeManager();
        }
    }

    /**
     * <p>Multiple ping mode like I2PIng's default behavior.
     *
     * @param destination the destination to ping, in any naming service format
     * @return 0 if at least one ping got a pong, 1 if all of them failed
     */
    private int pingMultiple(String destination) {
        List<Long> responseTimes = new ArrayList<>();
        int successCount = 0;

        for (int i = 1; i <= _count; i++) {
            long responseTime = pingSingle(destination);

            if (responseTime > 0) {
                responseTimes.add(responseTime);
                successCount++;
                System.out.println(" ✔ " + i + ": \t " + responseTime + "ms");
            } else {
                System.out.println(" ✖ " + i + ": \t no pong within " + _timeout + "ms");
            }

            // Small delay between pings if not the last one
            if (i < _count) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        // Print summary matching I2PIng format
        printSummary(destination, successCount, _count, responseTimes);
        return successCount > 0 ? 0 : 1;
    }

    /**
     * <p>Consecutive mode - requires 5 consecutive successes.
     *
     * @param destination the destination to ping, in any naming service format
     * @return 0 once 5 consecutive pings succeeded, 1 if the attempt budget ran out first
     */
    private int pingConsecutive(String destination) {
        int consecutiveSuccesses = 0;
        int attempts = 0;
        final int requiredConsecutive = 5;

        while (consecutiveSuccesses < requiredConsecutive && attempts < _count) {
            attempts++;
            long responseTime = pingSingle(destination);

            if (responseTime > 0) {
                consecutiveSuccesses++;
                System.out.println(" ✔ " + attempts + ": \t " + responseTime + "ms");
            } else {
                consecutiveSuccesses = 0;
                System.out.println(" ✖ " + attempts + ": \t no pong within " + _timeout + "ms");
            }

            if (consecutiveSuccesses < requiredConsecutive && attempts < _count) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        if (consecutiveSuccesses >= requiredConsecutive) {
            System.out.printf(" ✔ + (%d consecutive successes) ‣ %s%n", requiredConsecutive, destination);
            return 0;
        } else {
            System.out.printf(" ✖ Only %d/%d consecutive successes ‣ %s%n", consecutiveSuccesses, requiredConsecutive, destination);
            return 1;
        }
    }

    /**
     * <p>Single ping attempt using {@link I2PSocketManager}.
     *
     * @param hostname the destination to look up and ping
     * @return the response time in ms, or -1 if the lookup, connect or pong failed
     */
    private long pingSingle(String hostname) {
        try {
            // Get destination
            Destination destination = _namingService.lookup(hostname);
            if (destination == null) {
                if (_debug) {
                    System.out.println(" ✖ No destination found for '" + hostname +
                                       "' - it is not in this router's network database");
                }
                return -1;
            }

            I2PSocketManager socketManager = getManager(hostname);
            if (socketManager == null) {
                if (_debug) {
                    System.out.println(" ✖ Aborting the ping -> The client tunnels are unavailable");
                }
                return -1;
            }

            // Use I2PSocketManager ping method like I2Ping does
            long pingStart = System.currentTimeMillis();
            boolean reachable = socketManager.ping(destination, 0, 0, _timeout);
            long pingTime = System.currentTimeMillis() - pingStart;

            if (reachable) {
                return pingTime;
            } else {
                return -1;
            }

        } catch (Exception e) {
            if (_debug) {
                System.out.println(" ✖ Ping attempt failed -> " + e.getMessage());
            }
            return -1;
        }
    }

    /**
     * <p>The client session every ping of this run shares, built once on demand.
     * <p>Each attempt used to create its own and destroy it again, and a session
     * is a destination plus an inbound and an outbound tunnel: a 10-ping run
     * therefore asked the router for 20 tunnel builds and released 20, and a
     * host list multiplied that by its length. Reusing one session is what the
     * pings of a single run are - repeated sends from one place - and it keeps
     * the destination being pinged from seeing a new one per attempt.
     *
     * @param hostname the destination being pinged, used for the pool nickname
     * @return the shared manager, or null if the session could not be created
     * @since 0.9.72+
     */
    private I2PSocketManager getManager(String hostname) {
        if (_manager != null && !_manager.isDestroyed()) {return _manager;}
        long tunnelBuildStart = System.currentTimeMillis();
        Properties options = new Properties();
        options.setProperty("i2cp.host", "127.0.0.1");
        options.setProperty("inbound.nickname", "Ping [" + hostname.replace(".i2p", "") + "]");
        options.setProperty("outbound.nickname", "Ping [" + hostname.replace(".i2p", "") + "]");
        options.setProperty("inbound.quantity", "1");
        options.setProperty("outbound.quantity", "1");
        options.setProperty("inbound.backupQuantity", "0");
        options.setProperty("outbound.backupQuantity", "0");
        options.setProperty("i2cp.leaseSetType", "3");
        options.setProperty("i2cp.leaseSetEncType", _leaseSetType);
        options.setProperty("i2cp.dontPublishLeaseSet", "true");

        _manager = I2PSocketManagerFactory.createManager(options);
        if (_manager == null) {return null;}
        if (_debug) {
            System.out.println(" • Client tunnels ready in " +
                               (System.currentTimeMillis() - tunnelBuildStart) + "ms");
        }
        return _manager;
    }

    /**
     * <p>Releases the session and the tunnels this run built.
     */
    private void closeManager() {
        if (_manager == null) {return;}
        try {
            _manager.destroySocketManager();
        } catch (Exception e) {
            if (_debug) {
                System.out.println(" ✖ Releasing the ping client failed -> " + e.getMessage());
            }
        } finally {
            _manager = null;
        }
    }

    /**
     * <p>Print summary in I2PIng format.
     *
     * @param destination the destination name printed in the summary
     * @param successCount the number of pings that got a pong
     * @param totalCount the number of pings attempted
     * @param responseTimes the response times in ms of the successful pings
     */
    private void printSummary(String destination, int successCount, int totalCount, List<Long> responseTimes) {
        if (successCount > 0 && !responseTimes.isEmpty()) {
            long total = 0;
            long min = Long.MAX_VALUE;
            long max = 0;

            for (long time : responseTimes) {
                total += time;
                if (time < min) min = time;
                if (time > max) max = time;
            }

            long avg = total / responseTimes.size();
            System.out.println((successCount == totalCount ? " ✔ " : " • ") + "Results for " +
                               destination + ": " + successCount + " of " + totalCount +
                               " pongs received * Average response " + avg + "ms" +
                               " * Fastest " + min + "ms * Slowest " + max + "ms");
        } else {
            System.out.println(" ✖ Results for " + destination + ": 0 of " + totalCount +
                               " pongs received -> no pong within " + _timeout + "ms");
        }
    }

    /**
     * <p>Ping all destinations listed in a file (one per line).
     * @param filename path to the file
     * @return 0 if at least one destination was reachable, 1 otherwise
     */
    public int pingFromFile(String filename) {
        List<String> destinations = readDestinationsFromFile(filename);
        if (destinations.isEmpty()) {
            System.out.println(" ✖ No valid destinations found in file");
            return 1;
        }

        System.out.printf(" • Found %d destinations, initiating ping...%n", destinations.size());
        System.out.println(" • Trying to open tunnel(s)");

        int successCount = 0;
        for (String destination : destinations) {
            System.out.printf("Testing %s: ", destination);
            long responseTime = pingSingle(destination);
            if (responseTime > 0) {
                successCount++;
                System.out.printf(" ✔ %dms%n", responseTime);
            } else {
                System.out.println(" ✖ timeout");
            }
        }

        System.out.printf("%nBatch results: %d / %d destinations reachable%n",
            successCount, destinations.size());

        return successCount > 0 ? 0 : 1;
    }

    /**
     * <p>Read destinations from file.
     *
     * @param filename the file to read, one destination per line
     * @return the valid destinations extracted from the lines, empty if the file is
     *         missing; on a read error, only those read so far
     */
    private List<String> readDestinationsFromFile(String filename) {
        List<String> destinations = new ArrayList<>();
        File file = new File(filename);

        if (!file.exists()) {
            System.out.printf(" ✖ File %s not found%n", filename);
            return destinations;
        }

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(file)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#")) {
                    String destination = null;

                    // Handle multiple formats:
                    // 1. hostname.i2p=b64 - extract hostname
                    // 2. hostname.i2p - use as-is
                    // 3. xxx.b32.i2p - use as-is
                    // 4. full B64 destination - use as-is

                    if (line.contains("=")) {
                        // Format: hostname.i2p=b64 - extract hostname
                        String[] parts = EQUALS_SPLIT.split(line, 2);
                        if (parts.length >= 1) {
                            destination = parts[0].trim();
                        }
                    } else {
                        // Use the line as-is (hostname.i2p, b32.i2p, or B64)
                        destination = line;
                    }

                    if (isValidDestination(destination)) {
                        destinations.add(destination);
                        if (_debug) {
                            System.out.printf(" • Added destination: %s (from line: %s)%n", destination, line);
                        }
                    } else {
                        if (_debug) {
                            System.out.printf(" • Skipping invalid destination: %s (from line: %s)%n", destination, line);
                        }
                    }
                }
            }
        } catch (IOException e) {
            System.out.printf(" ✖ Error reading file %s: %s%n", filename, e.getMessage());
        }

        return destinations;
    }

    /**
     * <p>Validate destination format (B64, B32, or .i2p).
     *
     * @param dest the destination string to check, null or empty is invalid
     * @return whether valid destination
     */
    private boolean isValidDestination(String dest) {
        if (dest == null || dest.isEmpty()) {
            return false;
        }

        // B64 format (full destinations - can vary in length, usually 500+ chars)
        // Accept any long string without dots that looks like B64
        if (dest.length() >= 400 && dest.length() <= 800 && !dest.contains(".")) {
            // Basic check for Base64 characters only
            return DEST_PATTERN.matcher(dest).matches();
        }

        // B32 format (52 characters + .b32.i2p)
        if (dest.endsWith(".b32.i2p") && dest.length() >= 50 && dest.length() <= 70) {
            String b32Part = dest.substring(0, dest.length() - 8); // Remove .b32.i2p
            return B32_PATTERN.matcher(b32Part).matches(); // B32 uses a-z2-7
        }

        // .i2p hostname (can contain letters, numbers, hyphens)
        if (dest.endsWith(".i2p") && !dest.equals(".i2p")) {
            String hostname = dest.substring(0, dest.length() - 4); // Remove .i2p
            return hostname.length() >= 1 && HOSTNAME_PATTERN.matcher(hostname).matches();
        }

        return false;
    }

    /**
     * <p>Command line interface.
     * @param args the command line: -n count, -t timeoutMs, -ls leaseSetType, -c, -d, -h or -l hostsFile,
              --help, plus any bare .b32.i2p destinations to ping
     */
    public static void main(String[] args) {
        HostPing pingTool = new HostPing();
        List<String> destinations = new ArrayList<>();
        String listFile = null;
        boolean showHelp = false;
        int exitCode = 0;

        try {
            // Parse arguments
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];

                if (arg.equals("-n") && i + 1 < args.length) {
                    pingTool._count = Integer.parseInt(args[++i]);
                } else if (arg.equals("-t") && i + 1 < args.length) {
                    pingTool._timeout = Integer.parseInt(args[++i]);
                } else if (arg.equals("-ls") && i + 1 < args.length) {
                    pingTool._leaseSetType = args[++i];
                } else if (arg.equals("-c")) {
                    pingTool._consecutiveMode = true;
                } else if (arg.equals("-d")) {
                    pingTool._debug = true;
                } else if (arg.equals("-h")) {
                    listFile = "./hosts.txt";
                } else if (arg.equals("-l") && i + 1 < args.length) {
                    listFile = args[++i];
                } else if (arg.equals("--help")) {
                    showHelp = true;
                } else if (!arg.startsWith("-")) {
                    destinations.add(arg);
                }
            }

            if (showHelp || args.length == 0) {
                printHelp();
                return;
            }

            // Execute ping operations
            if (listFile != null) {
                if (!destinations.isEmpty()) {
                    System.out.println(" ✖ Cannot specify both file and destination arguments");
                    exitCode = 1;
                } else {
                    exitCode = pingTool.pingFromFile(listFile);
                }
            } else if (!destinations.isEmpty()) {
                for (String destination : destinations) {
                    if (!pingTool.isValidDestination(destination)) {
                        System.out.printf(" ✖ Invalid destination format: %s%n", destination);
                        exitCode = 1;
                        continue;
                    }

                    System.out.printf(" ➤ Initiating ping of %s%n", destination);
                    int result = pingTool.pingDestination(destination);
                    if (result != 0) {
                        exitCode = result;
                    }

                    System.out.println(); // Add spacing between multiple destinations
                }
            } else {
                System.out.println(" ✖ No destination specified");
                printHelp();
                exitCode = 1;
            }

        } catch (NumberFormatException e) {
            System.out.println(" ✖ Invalid number format in arguments");
            exitCode = 1;
        } catch (Exception e) {
            System.out.printf(" ✖ Error: %s%n", e.getMessage());
            if (pingTool._debug) {
                e.printStackTrace();
            }
            exitCode = 1;
        }

        System.exit(exitCode);
    }

    /**
     * <p>Print help message.
     */
    private static void printHelp() {
        System.out.println("HostPing - I2P destination ping tool using HostChecker");
        System.out.println();
        System.out.println("Usage: java net.i2p.addressbook.HostPing [options] destination");
        System.out.println("       java net.i2p.addressbook.HostPing [options] -h");
        System.out.println("       java net.i2p.addressbook.HostPing [options] -l <file>");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  -n <count>      Number of pings to send (default: 10)");
        System.out.println("  -t <timeout>    Timeout in milliseconds (default: 8000)");
        System.out.println("  -ls <type>      LeaseSet encryption types (default: 6,4)");
        System.out.println("  -c              Consecutive mode (require 5 consecutive successes)");
        System.out.println("  -d              Enable debug output");
        System.out.println("  -h              Ping all hosts in ./hosts.txt");
        System.out.println("  -l <file>       Ping all hosts in specified file");
        System.out.println("  --help          Show this help message");
        System.out.println();
        System.out.println("Each run builds one fresh destination with one inbound and one");
        System.out.println("outbound client tunnel, shared by every ping of the run, so the");
        System.out.println("destination being pinged sees that destination and not this router.");
        System.out.println("A ping is a streaming echo packet, not a TCP connection: no pong");
        System.out.println("means the destination did not answer, not that a port is closed.");
        System.out.println();
        System.out.println("Exit status: 0 if any pong arrived, 1 if none did.");
        System.out.println();
        System.out.println("Destination formats:");
        System.out.println("  B64 destination (full Base64 string)");
        System.out.println("  B32 address (xxx.b32.i2p)");
        System.out.println("  .i2p hostname");
        System.out.println();
        System.out.println("LeaseSet types:");
        System.out.println("  0     - ElGamal only");
        System.out.println("  4     - ECIES only");
        System.out.println("  5     - ML-KEM-512 only");
        System.out.println("  6     - ML-KEM-768 only");
        System.out.println("  7     - ML-KEM-1024 only");
        System.out.println("  0,4   - ElGamal and ECIES");
        System.out.println("  5,4   - ML-KEM-512 and ECIES");
        System.out.println("  6,4   - ML-KEM-768 and ECIES (default)");
        System.out.println("  7,4   - ML-KEM-1024 and ECIES");
        System.out.println();
        System.out.println("Hosts.txt formats supported:");
        System.out.println("  hostname.i2p");
        System.out.println("  hostname.i2p=b64...");
        System.out.println("  xxx.b32.i2p");
        System.out.println("  full B64 destination");
        System.out.println();
        System.out.println("Examples:");
        System.out.println("  java net.i2p.addressbook.HostPing notbob.i2p");
        System.out.println("  java net.i2p.addressbook.HostPing -n 5 -t 5000 notbob.i2p");
        System.out.println("  java net.i2p.addressbook.HostPing -ls 0 notbob.i2p");
        System.out.println("  java net.i2p.addressbook.HostPing -ls 0,4 notbob.i2p");
        System.out.println("  java net.i2p.addressbook.HostPing -ls 4 notbob.i2p");
        System.out.println("  java net.i2p.addressbook.HostPing -ls 5 notbob.i2p");
        System.out.println("  java net.i2p.addressbook.HostPing -ls 6 notbob.i2p");
        System.out.println("  java net.i2p.addressbook.HostPing -ls 7,4 -c notbob.i2p");
        System.out.println("  java net.i2p.addressbook.HostPing -h");
        System.out.println("  java net.i2p.addressbook.HostPing -l myhosts.txt");
    }
}
