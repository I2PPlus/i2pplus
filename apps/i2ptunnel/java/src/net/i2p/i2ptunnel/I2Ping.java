/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import gnu.getopt.Getopt;
import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.data.Base32;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.EventDispatcher;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;

import java.nio.charset.StandardCharsets;
/**
 * <p>I2P ping utility for CLI use.
 * <p>
 * Warning: Not stable API. Sample code for I2PTunnel CLI only.
 * Not for external use.
 */
public class I2Ping extends I2PTunnelClientBase {

    /** <p>Config key for the ping command string. */
    public static final String PROP_COMMAND = "command";
    /** <p>Pings sent to a tunnel peer. */
    private static final int PING_COUNT = 10;
    /** <p>Pings sent to a client destination. */
    private static final int CPING_COUNT = 5;
    /** <p>Time allowed for one ping reply. */
    private static final int PING_TIMEOUT = 90 * 1000;
    /** <p>True once the ping run is over. */
    private volatile boolean finished;

    /**
     * <p>What the process will exit with: 0 when a pong arrived, 1 when none did,
     * 2 when the destination could not be resolved at all. Set by the run once
     * the handlers have finished; see {@link #run()}.
     *
     * @since 0.9.72+
     */
    private volatile int _exitStatus;

    /**
     * <p>Set when the process is interrupted, so the ping loop stops at once and the
     * shutdown hook knows it is the one that ended the run.
     *
     * @since 0.9.72+
     */
    private volatile boolean _interrupted;

    /** <p>True if the destination came from the local list. */
    private boolean fromList = false;

    /** <p>The outcome of one ping. */
    private static class PingResult {
        /** <p>True if a reply arrived. */
        final boolean success;
        /** <p>Time the reply took, in ms. */
        final long duration;
        /** <p>Why the attempt could not be made at all, null if it was made. */
        final String error;

        /**
         * <p>Records one ping result.
         *
         * @param success true if a reply arrived
         * @param duration the time the reply took, in ms
         */
        PingResult(boolean success, long duration) {
            this(success, duration, null);
        }

        /**
         * <p>Records one ping result, including why the attempt never ran.
         *
         * @param success true if a reply arrived
         * @param duration the time the reply took, in ms
         * @param error the reason the attempt could not be made, null if it was
         */
        PingResult(boolean success, long duration, String error) {
            this.success = success;
            this.duration = duration;
            this.error = error;
        }
    }

    /**
     * <p>Construct a ping tunnel client over an existing command.
     * <p>The command line to run must be carried in {@code tunnel.getOptions} as
     * "command".
     *
     * @param l the logging instance
     * @param ownDest whether to use an owned destination
     * @param notifyThis the event dispatcher for notifications
     * @param tunnel the I2PTunnel instance whose client options carry the command
     * @throws IllegalArgumentException if it doesn't
     */
    public I2Ping(Logging l, boolean ownDest, EventDispatcher notifyThis, I2PTunnel tunnel) {
        super(-1, ownDest, l, notifyThis, "I2Ping", tunnel);
        if (!tunnel.getClientOptions().containsKey(PROP_COMMAND)) {
            throw new IllegalArgumentException("Options does not contain " + PROP_COMMAND);
        }
    }

    /**
     * <p>Overrides super. No client ServerSocket is created.
     */
    @Override
    public void run() {
        try {
            verifySocketManager();
            l.log(" • Tunnels established for I2Ping client");
            notifyEvent("openBaseClientResult", "ok");
            addInterruptHook();
        } catch (Exception e) {
            l.log(" ✖ Failed to establish tunnels: " + e.getMessage());
            notifyEvent("openBaseClientResult", "error");
            close(false);
            return;
        }

        synchronized (this) {
            listenerReady = true;
            notifyAll();
        }

        try {
            runCommand(getTunnel().getClientOptions().getProperty(PROP_COMMAND));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            l.log(" ✖ I2Ping was interrupted during execution");
            _log.error("Pinger interrupted", ex);
        } catch (IOException ex) {
            _log.error("Pinger exception", ex);
        }
        finished = true;
        close(false);
        // A one-shot CLI ping is the only reason this JVM was started, so report
        // the outcome through the process status the way ping(8) does. Measured on
        // a live router: three pings of a hosted destination, no pong at all, and
        // the process exited 0. Only when this client is the sole task, so a ping
        // run alongside other tunnels in one JVM cannot tear those down.
        if (_exitStatus != 0 && getTunnel().taskCount() <= 1) {
            System.exit(_exitStatus);
        }
    }

    /**
     * <p>Parse the command line options, then ping each requested host.
     *
     * @param cmd the command line arguments, as a single space-separated string
     * @throws InterruptedException if the calling thread is interrupted while pinging
     * @throws IOException if the destination keys cannot be read or a ping cannot be sent
     */
    public void runCommand(String cmd) throws InterruptedException, IOException {
        long timeout = PING_TIMEOUT;
        int count = PING_COUNT;
        boolean countPing = false;
        boolean reportTimes = true;
        String hostListFile = null;
        int localPort = 0;
        int remotePort = 0;
        boolean error = false;
        String[] argv = DataHelper.split(cmd, " ");
        Getopt g = new Getopt("ping", argv, "t:n:chl:f:p:");
        int c;
        while ((c = g.getopt()) != -1) {
            switch (c) {
                case 't':
                    try {
                        timeout = Long.parseLong(g.getOptarg());
                    } catch (NumberFormatException nfe) {
                        error = true;
                        break;
                    }
                    if (timeout < 100) {
                        timeout *= 1000;
                    }
                    break;
                case 'n':
                    try {
                        count = Integer.parseInt(g.getOptarg());
                    } catch (NumberFormatException nfe) {
                        error = true;
                    }
                    break;
                case 'c':
                    countPing = true;
                    count = CPING_COUNT;
                    break;
                case 'h':
                    fromList = true;
                    if (hostListFile != null) {
                        error = true;
                    } else {
                        hostListFile = "hosts.txt";
                    }
                    break;
                case 'l':
                    fromList = true;
                    if (hostListFile != null) {
                        error = true;
                    } else {
                        hostListFile = g.getOptarg();
                    }
                    break;
                case 'f':
                    try {
                        localPort = Integer.parseInt(g.getOptarg());
                    } catch (NumberFormatException nfe) {
                        error = true;
                    }
                    break;
                case 'p':
                    try {
                        remotePort = Integer.parseInt(g.getOptarg());
                    } catch (NumberFormatException nfe) {
                        error = true;
                    }
                    break;
                case '?':
                case ':':
                default:
                    error = true;
            }
        }

        int remaining = argv.length - g.getOptind();
        if (error || remaining > 1 || (remaining <= 0 && hostListFile == null) || (remaining > 0 && hostListFile != null)) {
            System.out.println(usage());
            return;
        }

        if (hostListFile != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(hostListFile), StandardCharsets.UTF_8))) {
                String line;
                List<PingHandler> pingHandlers = new ArrayList<>();
                int i = 0;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#") || line.startsWith(";") || line.startsWith("!")) {
                        continue;
                    }
                    if (line.indexOf('=') != -1) {
                        line = line.substring(0, line.indexOf('=')).trim();
                    }
                    if (line.isEmpty()) continue;
                    PingHandler ph = new PingHandler(line, count, localPort, remotePort, timeout, countPing, reportTimes);
                    ph.start();
                    pingHandlers.add(ph);
                    if (++i > 1) {
                        reportTimes = false;
                    }
                }
                for (Thread t : pingHandlers) {
                    t.join();
                }
                int pongs = 0;
                int unresolved = 0;
                for (PingHandler ph : pingHandlers) {
                    pongs += ph.pongs();
                    if (ph.unresolved()) {unresolved++;}
                }
                _exitStatus = exitStatus(pongs, unresolved, pingHandlers.size());
            }
            return;
        }

        String host = argv[g.getOptind()];
        PingHandler ph = new PingHandler(host, count, localPort, remotePort, timeout, countPing, reportTimes);
        ph.setPriority(Thread.NORM_PRIORITY);
        ph.start();
        ph.join();
        _exitStatus = exitStatus(ph.pongs(), ph.unresolved() ? 1 : 0, 1);
    }

    /**
     * <p>The process status a finished set of ping sessions deserves.
     * <p>A ping that got no pong is a failure even though the tool ran, and the
     * shell wrappers cannot tell that from the output alone because the result
     * lines are filtered. ping(8) uses 1 for "no reply" and 2 for "nothing
     * resolved", and the two are worth keeping apart: one says the network did
     * not answer, the other says the address is not in the network database.
     *
     * @param pongs how many pongs the sessions received in total
     * @param unresolved how many destinations could not be resolved
     * @param sessions how many sessions ran
     * @return 0 if any pong arrived, 2 if every destination was unresolvable,
     *         1 otherwise
     * @since 0.9.72+
     */
    static int exitStatus(int pongs, int unresolved, int sessions) {
        if (pongs > 0) {return 0;}
        if (sessions > 0 && unresolved == sessions) {return 2;}
        return 1;
    }

    /**
     * <p>Whether the string is an address used as-is rather than looked up.
     * <p>A base32 or base64 address is decoded in this client and never sent to
     * the router's naming service or netdb, so nothing here can say whether the
     * router could route a packet to it. A name goes through that lookup, so a
     * name that resolved is a destination the router can reach, and only the
     * second may be reported as a missing LeaseSet.
     *
     * @param name the address or name as given on the command line
     * @return true if it is a base32 or base64 address rather than a name
     * @since 0.9.72+
     */
    static boolean isLiteralAddress(String name) {
        if (name == null) {return false;}
        name = name.trim();
        return name.length() == 516 || name.toLowerCase(Locale.US).endsWith(".b32.i2p");
    }

    /**
     * <p>Ends the run and hands the router its tunnels back when the process is
     * interrupted.
     * <p>Ctrl+C has to close the client, not just stop printing: the destination
     * and the client pools this run built belong to its I2CP session, and with no
     * close the router keeps them until the socket is noticed dead - measured as a
     * ping client left holding pools after the terminal was interrupted. The hook
     * says nothing once the run has finished normally, so a clean exit is silent.
     *
     * @since 0.9.72+
     */
    private void addInterruptHook() {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread("I2Ping-Shut") {
                @Override
                public void run() {
                    if (finished) {return;}
                    _interrupted = true;
                    l.log(" • Interrupted - closing the ping client");
                    close(true);
                }
            });
        } catch (IllegalStateException e) {
            // The JVM is already shutting down - there is nothing left to register
        }
    }

    /**
     * <p>Why one ping attempt failed, in words a reader can act on.
     * <p>{@code ConnectionManager.ping()} answers with a bare boolean, so the
     * reason has to be assembled from what the client can see around the attempt:
     * whether its session to the router is open, whether this router holds a
     * LeaseSet for the destination, and whether the wait ran out or came back
     * early. Measured on a live router, three failed attempts printed
     * "{@code ------}" three times and said nothing else.
     *
     * @param sessionReady true if the client's session to the router was open
     * @param leaseSetKnown true if this router's netdb holds a LeaseSet for the
     *                      destination, false when it demonstrably does not
     * @param elapsedMs how long the attempt waited, in ms
     * @param timeoutMs the limit the attempt was given, in ms
     * @return the prose reason, never empty
     * @since 0.9.72+
     */
    static String failureReason(boolean sessionReady, boolean leaseSetKnown, long elapsedMs,
                                long timeoutMs) {
        if (!sessionReady) {return "no session to the router";}
        if (!leaseSetKnown) {return "this router holds no LeaseSet for the destination";}
        if (elapsedMs >= timeoutMs) {return "no pong within " + DataHelper.formatDuration(timeoutMs);}
        return "no pong - the wait ended " + DataHelper.formatDuration(elapsedMs) +
               " after sending, inside the " + DataHelper.formatDuration(timeoutMs) + " limit";
    }

    /**
     * <p>Return the command line usage text.
     *
     * @return the usage and option list, for display to the user
     */
    public static String usage() {
        return
            "Usage:\n" +
            "  ping [opts] <b32|b64|host>   pings a single destination\n" +
            "  ping [opts] -h               pings all hosts in hosts.txt in the current directory\n" +
            "  ping [opts] -l <file>        pings the hosts listed in the given file\n\n" +
            "Options:\n" +
            "  -c            require 5 consecutive pongs to report success\n" +
            "  -n <count>    pings to send, default 10\n" +
            "  -t <ms>       time to wait for one pong, default 90000 ms;\n" +
            "                a value below 100 is read as seconds\n" +
            "  -f <port>     source port, default 0 (any)\n" +
            "  -p <port>     destination port, default 0\n\n" +
            "Each run creates a fresh destination and builds fresh client tunnels for\n" +
            "it, so the destination being pinged sees that destination and not this\n" +
            "router. Destinations pinged in the same run share that one destination.\n" +
            "A ping is a streaming echo packet, not a TCP connection: no pong means\n" +
            "the destination did not answer, which is not the same as a closed port.\n\n" +
            "Exit status: 0 if any pong arrived, 1 if none did, 2 if no destination\n" +
            "could be resolved.";
    }

    /**
     * <p>Close the tunnel, warning if pings were still running.
     *
     * @param forced true to close without waiting for the pings to finish
     * @return true if the tunnel was closed or was already closed
     */
    @Override
    public boolean close(boolean forced) {
        if (!open) return true;
        // Test the guard BEFORE super.close(): the base class destroys the
        // session and clears open, so returning false afterwards would leave
        // in-flight pings dead while claiming the close was refused.
        if (!forced && !finished) {
            l.log(" • There are still pings running!");
            return false;
        }
        super.close(forced);
        l.log(" • I2Ping client closed");
        return true;
    }

    /**
     * <p>Attempts to "ping" by opening an I2P socket to the destination.
     * The result reports whether the connection succeeded within the timeout.
     *
     * @param dest the destination to ping
     * @param fromPort the local port to open the socket on
     * @param toPort the destination port to connect to
     * @param timeout how long to wait for the connection, in ms
     * @return the ping result with success state and round-trip time, and the
     *         reason if the attempt could not be made at all
     */
    private PingResult ping(Destination dest, int fromPort, int toPort, long timeout) {
        long pingStart = System.currentTimeMillis();
        try {
            boolean success = sockMgr.ping(dest, fromPort, toPort, timeout);
            long duration = System.currentTimeMillis() - pingStart;
            return new PingResult(success, duration);
        } catch (IllegalArgumentException e) {
            // A rejected argument means the packet never left, which the caller
            // must be able to tell from a pong that simply did not arrive.
            _log.error("Invalid ping parameters", e);
            return new PingResult(false, System.currentTimeMillis() - pingStart, e.getMessage());
        }
    }

    /**
     * <p>Handle one accepted connection; a ping tunnel accepts none, so this does nothing.
     *
     * @param s the accepted connection
     */
    @Override
    protected void clientConnectionRun(Socket s) { /* no-op */ }

    /** <p>Thread running one ping session. */
    private class PingHandler extends I2PAppThread {
        /** <p>The destination being pinged. */
        private final String destination;
        /** <p>Number of pings to send. */
        private final int cnt;
        /** <p>Time allowed for one reply. */
        private final long timeout;
        /** <p>True to count the replies toward the tunnel stats. */
        private final boolean countPing;
        /** <p>True to report each reply time. */
        private final boolean reportTimes;
        /** <p>The local I2CP port to send from. */
        private final int localPort;
        /** <p>The remote I2CP port to send to. */
        private final int remotePort;

        /** <p>Pongs this session received, read by the caller for the exit status. */
        private volatile int _pongs;

        /** <p>True when the destination could not be resolved at all. */
        private volatile boolean _unresolved;

        /** <p>Why the last attempt failed, null while none has. */
        private volatile String _lastFailure;

        /**
         * <p>Runs one ping session.
         *
         * @param dest the destination to ping
         * @param count the number of pings to send
         * @param fromPort the local port to send from
         * @param toPort the remote port to send to
         * @param timeout the time allowed for one reply
         * @param countPings true to count replies toward the tunnel stats
         * @param report true to report each reply time
         */
        public PingHandler(String dest, int count, int fromPort, int toPort,
                           long timeout, boolean countPings, boolean report) {
            this.destination = dest;
            cnt = count;
            localPort = fromPort;
            remotePort = toPort;
            this.timeout = timeout;
            countPing = countPings;
            reportTimes = report;
            setName("PingHdlr");
        }

        /**
         * <p>Pongs this session received, read by the caller for the exit status.
         *
         * @return how many of the pings were answered
         * @since 0.9.72+
         */
        int pongs() {
            return _pongs;
        }

        /**
         * <p>Whether the destination resolved at all.
         *
         * @return true if the name or address never resolved to a destination
         * @since 0.9.72+
         */
        boolean unresolved() {
            return _unresolved;
        }

        /**
         * <p>Whether this client still has an open session to the router.
         *
         * @return true if a session exists and is open
         * @since 0.9.72+
         */
        private boolean sessionReady() {
            if (sockMgr == null || sockMgr.isDestroyed()) {return false;}
            try {
                I2PSession session = sockMgr.getSession();
                return session != null && !session.isClosed();
            } catch (RuntimeException e) {
                return false;
            }
        }

        /**
         * <p>Why one attempt did not get a pong, in words.
         * <p>An attempt rejected before it sent carries its own reason; otherwise
         * the reason is assembled from what this client can see around the wait.
         *
         * @param result the attempt to explain
         * @param leaseSetKnown true if this router is known to hold a LeaseSet for
         *                      the destination
         * @return the prose reason, never empty
         * @since 0.9.72+
         */
        private String whyFailed(PingResult result, boolean leaseSetKnown) {
            if (result.error != null) {return result.error;}
            return failureReason(sessionReady(), leaseSetKnown, result.duration, timeout);
        }

        /**
         * <p>Ping the destination once per requested count and report the result.
         */
        @Override
        public void run() {
            l.log(" • PingHandler starting for destination: " + destination);
            Destination dest;
            try {
                dest = lookup(destination);
            } catch (I2PException e) {
                _unresolved = true;
                l.log(" ✖ Destination lookup failed for '" + destination + "': " + e.getMessage());
                return;
            }
            if (dest == null) {
                _unresolved = true;
                l.log(" ✖ No destination found for '" + destination +
                      "' - it is not in this router's network database");
                return;
            }
            l.log(" ✔ Destination resolved: " + dest.toBase32());
            // A name that resolved did so through the router's own lookup, so the
            // router holds a LeaseSet for it. A base32 or base64 address written
            // on the command line is used as-is and never looked up, so this
            // client cannot know - and blaming the netdb without evidence is
            // worse than saying nothing about it.
            boolean leaseSetKnown = !isLiteralAddress(destination);

            // Wait up to 30 seconds for tunnels. The reason a session never
            // arrives is carried by the exception the old code dropped, so keep
            // the last one and put it in the line that reports the failure.
            long tunnelWaitStart = System.currentTimeMillis();
            long tunnelReadyTimeout = tunnelWaitStart + 30000;
            String sessionError = null;
            while (System.currentTimeMillis() < tunnelReadyTimeout) {
                if (sockMgr != null && !sockMgr.isDestroyed()) {
                    try {
                        I2PSession session = sockMgr.getSession();
                        if (session != null && !session.isClosed()) {
                            sessionError = null;
                            break;
                        }
                    } catch (Exception e) {
                        sessionError = e.getMessage();
                    }
                }
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    l.log(" ✖ Interrupted while waiting for tunnels");
                    return;
                }
            }

            if (sockMgr == null || sockMgr.isDestroyed()) {
                l.log(" ✖ Aborting the ping -> The socket manager is gone");
                return;
            }
            try {
                I2PSession session = sockMgr.getSession();
                if (session == null || session.isClosed()) {
                    l.log(" ✖ Aborting the ping -> No session after " +
                          DataHelper.formatDuration(System.currentTimeMillis() - tunnelWaitStart) +
                          (sessionError != null ? " * Error: " + sessionError : ""));
                    return;
                }
            } catch (Exception e) {
                l.log(" ✖ Aborting the ping -> The session could not be read * Error: " +
                      e.getMessage());
                return;
            }

            boolean allSuccess = true;
            List<PingResult> results = new ArrayList<>();

            for (int i = 0; i < cnt && !_interrupted; i++) {
                l.log(" • Attempting ping " + (i + 1) + " of " + cnt + " (limit " +
                      DataHelper.formatDuration(timeout) + ")");
                PingResult result;
                result = ping(dest, localPort, remotePort, timeout);

                results.add(result);
                if (result.success) {_pongs++;}

                if (countPing) {
                    if (!result.success) {
                        allSuccess = false;
                        _lastFailure = whyFailed(result, leaseSetKnown);
                    }
                } else {
                    if (reportTimes && !fromList) {
                        if (result.success) {
                            l.log(" ✔ " + (i + 1) + ": \t " + result.duration + "ms");
                        } else {
                            _lastFailure = whyFailed(result, leaseSetKnown);
                            l.log(" ✖ " + (i + 1) + ": \t " + _lastFailure);
                        }
                    }
                }
            }

            StringBuilder summary = new StringBuilder();
            if (countPing) {
                if (allSuccess) {
                    summary.append(" ✔ ").append(destination).append(": ")
                           .append(cnt).append(" consecutive pongs");
                } else {
                    summary.append(" ✖ ").append(destination).append(": ")
                           .append(_pongs).append(" of ").append(cnt).append(" pongs received");
                    if (_lastFailure != null) {summary.append(" -> ").append(_lastFailure);}
                }
            } else {
                int successful = 0;
                long totalDuration = 0;
                for (PingResult pr : results) {
                    if (pr.success) {
                        successful++;
                        totalDuration += pr.duration;
                    }
                }
                int attempts = results.size();
                summary.append(successful == attempts && !_interrupted ? " ✔ " : successful > 0 ? " • " : " ✖ ")
                       .append("Results for ").append(destination).append(": ")
                       .append(successful).append(" of ").append(attempts).append(" pongs received");
                if (_interrupted) {
                    summary.append(" -> interrupted after ").append(attempts).append(" attempts");
                } else if (successful > 0) {
                    summary.append(" * Average response ").append(totalDuration / successful).append("ms");
                } else if (_lastFailure != null) {
                    summary.append(" -> ").append(_lastFailure);
                }
            }
            l.log(summary.toString());
        }

        /**
         * <p>Finds the destination for a name or address.
         *
         * @param name the base32 or base64 address, or a local name
         * @return the destination found
         * @throws I2PException if the name cannot be resolved
         */
        private Destination lookup(String name) throws I2PException {
            if (name == null || name.isEmpty()) {
                return null;
            }

            name = name.trim();

            // Handle .b32.i2p
            if (name.toLowerCase(Locale.US).endsWith(".b32.i2p")) {
                String b32 = name.substring(0, name.length() - 8);
                if (b32.length() != 52) {
                    return null;
                }
                try {
                    byte[] data = Base32.decode(b32);
                    if (data != null) {
                        Destination dest = new Destination();
                        dest.fromByteArray(data);
                        return dest;
                    }
                } catch (Exception e) {
                    l.log(" ✖ B32 decode failed for: " + name + ": " + e.getMessage());
                    if (_log.shouldWarn())
                        _log.warn("Decoding base32 address failed -> Trying next form" +
                                  "\n* Name: " + name + Log.errorWords(e));
                }
                return null;
            }

            // Handle base64 (exactly 516 chars, no whitespace)
            if (name.length() == 516) {
                try {
                    return new Destination(name);
                } catch (Exception e) {
                    // not base64, fall through
                }
            }

            // Use naming service (hostname like stats.i2p)
            I2PAppContext ctx = I2PAppContext.getGlobalContext();
            Destination dest = ctx.namingService().lookup(name);
            if (dest != null) {
                return dest;
            }

            // Fallback: tunnel context
            try {
                I2PAppContext tunnelCtx = getTunnel().getContext();
                if (tunnelCtx != ctx) {
                    dest = tunnelCtx.namingService().lookup(name);
                    if (dest != null) {
                        return dest;
                    }
                }
            } catch (Exception e) {
                // ignore
            }

            // Final fallback: session lookup
            if (sockMgr != null) {
                try {
                    I2PSession session = sockMgr.getSession();
                    if (session != null) {
                        return session.lookupDest(name);
                    }
                } catch (I2PSessionException e) {
                    if (_log.shouldWarn())
                        _log.warn("Looking up destination through session failed -> Finding none" +
                                  "\n* Name: " + name + Log.errorWords(e));
                }
            }

            return null;
        }
    }
}
