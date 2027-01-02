package net.i2p.i2ptunnel;

import gnu.getopt.Getopt;
import gnu.getopt.LongOpt;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSimpleClient;
import net.i2p.client.naming.NamingService;
import net.i2p.crypto.Blinding;
import net.i2p.crypto.EncType;
import net.i2p.data.Base64;
import net.i2p.data.BlindData;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKey;
import net.i2p.i2ptunnel.socks.I2PSOCKSIRCTunnel;
import net.i2p.i2ptunnel.socks.I2PSOCKSTunnel;
import net.i2p.i2ptunnel.streamr.StreamrConsumer;
import net.i2p.i2ptunnel.streamr.StreamrProducer;
import net.i2p.util.EventDispatcherImpl;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;

/**
 * <p>Manages I2PTunnelTasks and I2PSessions.
 * Typically one of each.
 */
public class I2PTunnel extends EventDispatcherImpl implements Logging {
    /** <p>Logger for the tunnel. */
    private final Log _log;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Sequence number of the created tunnels. */
    private static final AtomicLong __tunnelId = new AtomicLong();
    /** <p>This tunnel's position in that sequence. */
    private final long _tunnelId;
    /** <p>The I2CP options of the tunnel. */
    private final Properties _clientOptions;
    /** <p>The sessions the tunnel holds open. */
    private final Set<I2PSession> _sessions;
    /** <p>The controller that started the tunnel. */
    private final TunnelController _controller;
    /** <p>Packet processing delay in milliseconds. */
    public static final int PACKET_DELAY = 80;

    /** <p>Whether to use own destination. */
    public volatile boolean ownDest = false;

    /** <p>The I2CP port, non-null. */
    public String port = System.getProperty(I2PClient.PROP_TCP_PORT, Integer.toString(I2PClient.DEFAULT_LISTEN_PORT));
    /** <p>The I2CP host, non-null. */
    public String host = System.getProperty(I2PClient.PROP_TCP_HOST, "127.0.0.1");
    /** <p>The listen-on host. Sadly the listen-on port does not have a field. */
    public String listenHost = host;

    /** <p>Default read timeout for tunnel connections (-1 = no timeout). Volatile: written by the CLI/console thread, read by connection threads. */
    public volatile long readTimeout = -1;

    /**
     * <p>Absolute path to filter definition file.
     * @since 0.9.40
     */
    public String filterDefinition;

    /** <p>Arguments hidden from the command line help. */
    private static final String[] nocli_args = { "-nocli", "-die"};

    /** <p>The tasks serving the connections. */
    private final List<I2PTunnelTask> tasks = new CopyOnWriteArrayList<>();
    /** <p>Id given to the next task. Atomic: tasks are added from console and delayed-startup threads. */
    private final AtomicInteger next_task_id = new AtomicInteger(1);

    /** <p>Listeners of the connection events. */
    private final Set<ConnectionEventListener> listeners = new CopyOnWriteArraySet<>();

    /** <p>Port meaning the standalone app has no console. */
    private static final int NOGUI = 99999;
    /** <p>The command line options of the standalone app. */
    private static final LongOpt[] longopts = new LongOpt[] {
        new LongOpt("cli", LongOpt.NO_ARGUMENT, null, 'c'),
        new LongOpt("die", LongOpt.NO_ARGUMENT, null, 'd'),
        new LongOpt("gui", LongOpt.NO_ARGUMENT, null, 'g'),
        new LongOpt("help", LongOpt.NO_ARGUMENT, null, 'h'),
        new LongOpt("nocli", LongOpt.NO_ARGUMENT, null, 'w'),
        new LongOpt("nogui", LongOpt.NO_ARGUMENT, null, NOGUI),
        new LongOpt("wait", LongOpt.NO_ARGUMENT, null, 'w')
    };

    /**
     * <p>How the tunnel is closed by the console or command line.
     *
     * @since 0.9.17
     */
    private enum CloseMode {
        /** <p>Close the tunnel, waiting for the connections to end. */
        NORMAL,
        /** <p>Close the tunnel, dropping the active connections. */
        FORCED,
        /** <p>Close the tunnel and remove its configuration. */
        DESTROY,
    }

    /**
     * <p>Command-line entry point.
     *
     * @param args the command-line arguments parsed by the I2PTunnel constructor
     */
    public static void main(String[] args) {
        try {
            new I2PTunnel(args);
        } catch (IllegalArgumentException iae) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(I2PTunnel.class);
            log.error("Invalid argument", iae);
            System.exit(1);
        }
    }

    /**
     * <p>Standard constructor for embedded, uses args "-nocli -die" to return immediately.
     */
    public I2PTunnel() {
        this(nocli_args);
    }

    /**
     * <p>New standard constructor in router, with back ref to tc.
     *
     * @param tc may be null
     * @throws IllegalArgumentException if the arguments are unparseable, name
     * more than one command, or the trailing
     * command file does not exist
     * @since 0.9.48
     */
    public I2PTunnel(TunnelController tc) {
        this(nocli_args, null, tc);
    }

    /**
     * <p>See {@link #usage()} for options.
     *
     * @param args the CLI arguments, parsed per usage()
     * @throws IllegalArgumentException if the arguments are unparseable, name
     * more than one command, or the trailing
     * command file does not exist
     */
    public I2PTunnel(String[] args) {
        this(args, null);
    }

    /**
     * <p>See usage() for options.
     *
     * @param args the CLI arguments, parsed per usage()
     * @param lsnr may be null
     * @throws IllegalArgumentException if the arguments are unparseable, name
     * more than one command, or the trailing
     * command file does not exist
     */
    public I2PTunnel(String[] args, ConnectionEventListener lsnr) {
        this(args, lsnr, null);
    }

    /**
     * <p>Creates the tunnel with its listener and controller.
     *
     * @param args the command-line arguments, parsed for the option letters and a trailing
     *             command file
     * @param lsnr may be null
     * @param tc may be null
     * @throws IllegalArgumentException if the options are unparseable, or the command file named
     *                                  at the end of the arguments does not exist
     * @since 0.9.48
     */
    private I2PTunnel(String[] args, ConnectionEventListener lsnr, TunnelController tc) {
        super();
        _context = I2PAppContext.getGlobalContext();
        _tunnelId = __tunnelId.incrementAndGet();
        _log = _context.logManager().getLog(I2PTunnel.class);
        _controller = tc;
        // as of 0.8.4, include context properties. Clone, do not alias:
        // I2PAppContext.getProperties() returns the cached merged props shared
        // process-wide, and clientoptions -c / setClientOptions / per-connection
        // option overrides would clear or pollute the router's global view.
        Properties p = (Properties) _context.getProperties().clone();
        _clientOptions = p;
        _sessions = new CopyOnWriteArraySet<>();

        addConnectionEventListener(lsnr);
        boolean gui = true;
        boolean checkRunByE = true;
        boolean cli = true;
        boolean dontDie = true;
        boolean error = false;
        List<String> eargs = null;
        Getopt g = new Getopt("i2ptunnel", args, "d::n:c::w::e:h::", longopts);
        int c;
        while ((c = g.getopt()) != -1) {
          switch (c) {
            case 'd':  // -d, -die, --die
                dontDie = false;
                gui = false;
                cli = false;
                checkRunByE = false;
                break;

            case 'n':  // -noc, -nog, -nocli, -nogui
                String a = g.getOptarg();
                if (a == null) {
                    // -n with no argument: nothing to match
                    error = true;
                    break;
                }
                if (a.startsWith("oc")) {
                    gui = false;
                    cli = false;
                    checkRunByE = false;
                    break;
                } else if (a.startsWith("og")) {
                    // fall thru
                } else {
                    error = true;
                    break;
                }
                // fall thru for -nogui only

            case NOGUI:  // --nogui
                gui = false;
                if (_log.shouldWarn())
                    _log.warn(getPrefix() + "The `-nogui' option of I2PTunnel is deprecated"
                          + " -> Use one of these instead"
                          + "\n* `-cli', `-nocli' (aka `-wait') or `-die'");

            // fall through
            case 'c':  // -c, -cli, --cli
                gui = false;
                cli = true;
                checkRunByE = false;
                break;

            case 'w':  // -w, -wait, --nocli
                gui = false;
                cli = false;
                checkRunByE = false;
                break;

            case 'e':
                if (eargs == null)
                    eargs = new ArrayList<>(4);
                eargs.add(g.getOptarg());
                if (checkRunByE) {
                    checkRunByE = false;
                    cli = false;
                }
                break;

            case 'h':
            case '?':
            case ':':
            default:
              error = true;
          }
        }

        int remaining = args.length - g.getOptind();

        if (error || remaining > 1) {
            System.err.println(usage());
            throw new IllegalArgumentException();
        }

        if (eargs != null) {
            for (String arg : eargs) {
                runCommand(arg, this);
            }
        }

        if (remaining == 1) {
            String f = args[g.getOptind()];
            File file = new File(f);
            // This is probably just a problem with the options, so throw from here
            if (!file.exists()) {
                System.err.println(usage());
                throw new IllegalArgumentException("Command file does not exist: " + f);
            }
            runCommand("run " + f, this);
        }

        if (gui) {
            runGUI();
        } else if (cli) {
            runCLI();
        } else if (eargs == null && remaining == 0 && dontDie) {
            System.err.println(usage());
            System.err.println(" • Waiting for nothing! Specify cli, command, command file, or die");
            System.exit(1);
        }

        while (dontDie) {
            synchronized (this) {
                try {wait();}
                catch (InterruptedException ie) {Thread.currentThread().interrupt(); break;}
            }
        }
    }

    /**
     * <p>Launch the GUI, exiting if it is not available.
     */
    private void runGUI() {
        try {
            Class<?> cls = Class.forName("net.i2p.i2ptunnel.I2PTunnelGUI");
            Constructor<?> con = cls.getConstructor(I2PTunnel.class);
            con.newInstance(this);
        } catch (Throwable t) {
            System.err.println(" • GUI is not available, run with -cli");
            System.exit(1);
        }
    }

    /**
     * <p>Run an interactive command-line interface on stdin.
     */
    private void runCLI() {
        try {
            System.out.println("Enter 'help' for help.");
            BufferedReader r = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            while (true) {
                System.out.print("I2PTunnel> ");
                String cmd = r.readLine();
                if (cmd == null) break;
                if (cmd.length() <= 0) continue;
                try {runCommand(cmd, this);}
                catch (Throwable t) {System.err.println("Error: " + t);}
            }
        } catch (IOException ex) {System.err.println("Error: " + ex);}
    }

    /**
     * <p>The command-line usage text, one option per line.
     *
     * @return the usage text, with newlines except for last line
     */
    private static String usage() {
        // Hand-maintained mirror of the Getopt spec in the constructor;
        // option letters here must match longopts and the short option string.
        return
            "Usage: i2ptunnel [options] [commandFile]\n" +
            "  Default is to run the GUI.\n" +
            "  commandFile: run all commands in this file\n" +
            "  Options:\n" +
            "    -c, -cli, --cli     :  run the command line interface\n" +
            "    -d, -die, --die     :  exit immediately, do not wait for commands to finish\n" +
            "    -e 'command [args]' :  run the command\n" +
            "    -h, --help          :  display this help\n" +
            "    -nocli, --nocli     :  do not run the command line interface or GUI\n" +
            "    -nogui, --nogui     :  do not run the GUI\n" +
            "    -w, -wait, --wait   :  do not run the command line interface or GUI";
    }

    /**
     * <p>Snapshot of the running tasks.
     *
     * @return an unmodifiable snapshot, non-null; changes to the tunnel's task
     *         list are not reflected in an already-returned list
     */
    public List<I2PTunnelTask> getTasks() {
        return Collections.unmodifiableList(new ArrayList<>(tasks));
    }

    /**
     * <p>How many tunnel tasks this instance is still running, after dropping the
     * ones that have already closed.
     * <p>A one-shot command run from the command line needs to know whether it is
     * the only thing in this JVM before it ends the process with its own exit
     * status - a ping that exits non-zero must not tear down tunnels the same
     * invocation also started.
     *
     * @return the number of tasks still open
     * @since 0.9.72+
     */
    int taskCount() {
        purgetasks();
        return tasks.size();
    }

    /**
     * <p>Snapshot of the primary sessions in use by this tunnel's tasks.
     * Subsessions are not tracked here; a task's own getSocketManager()
     * remains the way to reach them.
     *
     * @return an unmodifiable snapshot, non-null; changes to the tunnel's session
     *         set are not reflected in an already-returned list. The iteration
     *         order follows the underlying set and is not specified.
     */
    public List<I2PSession> getSessions() {
        if (_sessions.isEmpty()) {return Collections.emptyList();}
        return Collections.unmodifiableList(new ArrayList<>(_sessions));
    }

    /**
     * <p>Add a session to the tunnel.
     *
     * @param session null ok
     */
    void addSession(I2PSession session) {
        if (session == null) return;
        boolean added = _sessions.add(session);
        if (added && _log.shouldInfo()) {_log.info("Session added: " + session);}
    }

    /**
     * <p>Remove a session from the tunnel.
     *
     * @param session null ok
     */
    void removeSession(I2PSession session) {
        if (session == null) return;
        boolean removed = _sessions.remove(session);
        if (removed && _log.shouldInfo()) {_log.info("Session removed: " + session);}
    }

    /**
     * <p>Generic options used for clients and servers.
     * NOT a copy, Do NOT modify for per-connection options, make a copy.
     * @return non-null, NOT a copy, do NOT modify for per-connection options
     */
    public Properties getClientOptions() { return _clientOptions; }

    /**
     * <p>TunnelController that constructed this, or null.
     * @return controller or null
     * @since 0.9.48
     */
    TunnelController getController() { return _controller; }

    /**
     * <p>Adds a task serving the connections.
     *
     * @param tsk the task to add
     */
    private void addtask(I2PTunnelTask tsk) {
        tsk.setTunnel(this);
        if (tsk.isOpen()) {
            tsk.setId(next_task_id.getAndIncrement());
            tasks.add(tsk);
            if (_log.shouldInfo()) {_log.info("Adding task: " + tsk);}
        } else {
            if (_log.shouldInfo()) {_log.info("Not adding task that isn't open: " + tsk);}
        }
    }

    /**
     * <p>Java 1.3 vs 1.4 :).
     *
     * @param src the string to break into tokens
     * @param delim the characters that separate tokens, any one of which splits, and runs of
     *              them produce no empty tokens
     * @return the tokens in order, an empty array when there are none
     */
    private static String[] split(String src, String delim) {
        StringTokenizer tok = new StringTokenizer(src, delim);
        String[] vals = new String[tok.countTokens()];
        for (int i = 0; i < vals.length; i++) {vals[i] = tok.nextToken();}
        return vals;
    }

    /**
     * <p>Parses and executes a tunnel management command.
     * <p>
     * This method is the command dispatcher for tunnel management operations.
     * It parses the command string into command name and arguments, then
     * dispatches to the appropriate handler method.
     * </p>
     * <p>
     * <b>Supported Commands:</b>
     * <ul>
     * <li>help - Display available commands</li>
     * <li>client/server - Create tunnel instances</li>
     * <li>list - List active tunnels</li>
     * <li>close - Close tunnels</li>
     * <li>config - Configure I2CP connection</li>
     * <li>genkeys - Generate destination keys</li>
     * </ul>
     *
     * @param cmd the command string to execute, format: "commandName arg1 arg2 ..."
     * @param l the Logging instance for command output
     * @see #runHelp(Logging)
     */
    public void runCommand(String cmd, Logging l) {
        if (cmd.indexOf(' ') == -1) cmd += ' ';
        int iii = cmd.indexOf(' ');
        String cmdname = cmd.substring(0, iii).toLowerCase(Locale.US);
        String allargs = cmd.substring(iii + 1);
        String[] args = split(allargs, " "); // .split(" "); // java 1.4

        if ("help".equals(cmdname)) {runHelp(l);}
        else if ("clientoptions".equals(cmdname)) {runClientOptions(args, l);}
        else if ("server".equals(cmdname)) {runServer(args, l);}
        else if ("httpserver".equals(cmdname)) {runHttpServer(args, l);}
        else if ("httpbidirserver".equals(cmdname)) {runHttpBidirServer(args, l);}
        else if ("ircserver".equals(cmdname)) {runIrcServer(args, l);}
        else if ("textserver".equals(cmdname)) {runTextServer(args, l);}
        else if ("client".equals(cmdname)) {runClient(args, l);}
        else if ("httpclient".equals(cmdname)) {runHttpClient(args, l);}
        else if ("ircclient".equals(cmdname)) {runIrcClient(args, l);}
        else if ("sockstunnel".equals(cmdname)) {runSOCKSTunnel(args, l);}
        else if ("socksirctunnel".equals(cmdname)) {runSOCKSIRCTunnel(args, l);}
        else if ("connectclient".equals(cmdname)) {runConnectClient(args, l);}
        else if ("streamrclient".equals(cmdname)) {runStreamrClient(args, l);}
        else if ("streamrserver".equals(cmdname)) {runStreamrServer(args, l);}
        else if ("config".equals(cmdname)) {runConfig(args, l);}
        else if ("listen_on".equals(cmdname)) {runListenOn(args, l);}
        else if ("read_timeout".equals(cmdname)) {runReadTimeout(args, l);}
        else if ("genkeys".equals(cmdname)) {runGenKeys(args, l);}
        else if ("gentextkeys".equals(cmdname)) {runGenTextKeys(l);}
        else if (cmdname.equals("quit")) {runQuit(l);}
        else if (cmdname.equals("list")) {runList(l);}
        else if (cmdname.equals("close")) {runClose(args, l);}
        else if (cmdname.equals("run")) {runRun(args, l);}
        else if (cmdname.equals("lookup")) {runLookup(args, l);}
        else if (cmdname.equals("ping")) {runPing(allargs, l);}
        else if (cmdname.equals("owndest")) {runOwnDest(args, l);}
        else if (cmdname.equals("auth")) {runAuth(args, l);}
        else if (cmdname.equals("blinding")) {runBlinding(args);}
        else {l.log("Unknown command [" + cmdname + "]");}
    }

    /**
     * <p>Log a failed client tunnel configuration and propagate the error.
     *
     * @param msg the error message
     * @param taskId the event name for the failed tunnel type
     * @param l logger to receive events and output
     * @param iae the configuration error
     */
    private void clientRunError(String msg, String taskId, Logging l, IllegalArgumentException iae) {
        _log.error(getPrefix() + msg, iae);
        l.log(msg);
        notifyEvent(taskId, Integer.valueOf(-1));
        // Since nothing listens to TaskID events, use this to propagate the error to TunnelController
        // Otherwise, the tunnel stays up even though the port is down
        // This doesn't work for CLI though... and the tunnel doesn't close itself after error,
        // so this probably leaves the tunnel open if called from the CLI
        throw iae;
    }

    /**
     * <p>Resolve a server host argument.
     *
     * @param hostArg the hostname argument
     * @param l logger to receive events and output
     * @return the resolved address
     * @throws IllegalArgumentException if the host cannot be resolved
     */
    private InetAddress parseServerHost(String hostArg, Logging l) {
        try {
            return InetAddress.getByName(hostArg);
        } catch (UnknownHostException uhe) {
            l.log("Unknown host");
            _log.error(getPrefix() + "Error resolving " + hostArg, uhe);
            notifyEvent("serverTaskId", Integer.valueOf(-1));
            throw new IllegalArgumentException(getPrefix() + "Error resolving " + hostArg + uhe.getMessage());
        }
    }

    /**
     * <p>Parse a server port argument.
     *
     * @param portArg the port argument
     * @param l logger to receive events and output
     * @return the parsed port
     * @throws IllegalArgumentException if the port is not a valid positive integer
     */
    private int parseServerPort(String portArg, Logging l) {
        int portNum;
        try {
            portNum = Integer.parseInt(portArg);
        } catch (NumberFormatException nfe) {
            l.log("Invalid port");
            _log.error(getPrefix() + "Port specified is not valid: " + portArg, nfe);
            notifyEvent("serverTaskId", Integer.valueOf(-1));
            return -1;
        }
        if (portNum <= 0)
            throw new IllegalArgumentException(getPrefix() + "Bad port " + portArg);
        return portNum;
    }

    /**
     * <p>Resolve a private key file argument - a name in the key directory, or an
     * absolute path.
     *
     * @param fileArg the key file argument
     * @param l logger to receive events and output
     * @return the readable key file
     * @throws IllegalArgumentException if the file does not exist or is not readable
     */
    private File getPrivKeyFile(String fileArg, Logging l) {
        File privKeyFile = TunnelController.filenameToFile(fileArg);
        if (!privKeyFile.canRead()) {
            l.log(getPrefix() + "Private key file does not exist or is not readable: " + fileArg);
            _log.error(getPrefix() + "Private key file does not exist or is not readable: " + fileArg);
            notifyEvent("serverTaskId", Integer.valueOf(-1));
            throw new IllegalArgumentException(getPrefix() + "Cannot open private key file " + fileArg);
        }
        return privKeyFile;
    }

    /**
     * <p>Say what is wrong with a key file that would not load. The session layer
     * only reports that it could not read the stream; the reason - a short read,
     * an unsupported key or signature type, a bad offline block - is carried by
     * the innermost cause, and that is the only part an operator can act on.
     * Without it the tunnel page and the log both say only that a socket manager
     * could not be built.
     *
     * @param finding what was attempted, in prose, e.g. Cannot read the private
     *                key file foo.dat
     * @param failure what the session layer threw, cause chain intact
     * @return the finding, the arrow, and the innermost reason, for the log and
     *         for the tunnel page
     * @since 0.9.72+
     */
    static String keyFileFailure(String finding, Throwable failure) {
        Throwable why = failure;
        while (why.getCause() != null) {
            why = why.getCause();
        }
        String reason = why.getMessage();
        if (reason == null || reason.isEmpty()) {
            reason = why.getClass().getSimpleName();
        }
        return finding + " -> " + reason;
    }

    /**
     * <p>Display help information through the given logger.
     * <p>
     * Does not fire any events to the logger.
     *
     * @param l logger to receive events and output
     */
    private static void runHelp(Logging l) {
        l.log("Command list:\n" +
        // alphabetical please...
              "  auth <username> <password>\n" +
              "  blinding [-d|p] [-k key] [-s password] [-e expires] xxx.b32.i2p\n" +
              "  client <port> <pubkey>[,<pubkey,...]|file:<pubkeyfile> [<sharedClient>]\n" +
              "  clientoptions [-acx] [key=value ]*\n" +
              "  close [forced|destroy] <jobnumber>|all\n" +
              "  config [-s] <I2CPhost> <I2CPport>\n" +
              "  connectclient <port> [<sharedClient>] [<proxy>]\n" +
              "  genkeys <privkeyfile> [<pubkeyfile>]\n" +
              "  gentextkeys\n" +
              "  httpbidirserver <host> <port> <proxyport> <spoofedhost> <privkeyfile>\n" +
              "  httpclient <port> [<sharedClient>] [<proxy>]\n" +
              "  httpserver <host> <port> <spoofedhost> <privkeyfile>\n" +
              "  ircclient <port> <pubkey>[,<pubkey,...]|file:<pubkeyfile> [<sharedClient>]\n" +
              "  list\n" +
              "  listen_on <ip>\n" +
              "  lookup <name>\n" +
              "  owndest yes|no\n" +
              "  ping <args>\n" +
              "  quit\n" +
              "  read_timeout <msecs>\n" +
              "  run <commandfile>\n" +
              "  server <host> <port> <privkeyfile>\n" +
              "  socksirctunnel <port> [<sharedClient> [<privKeyFile>]]\n" +
              "  sockstunnel <port>\n" +
              "  streamrclient <host> <port> <destination>\n" +
              "  streamrserver <port> <privkeyfile>\n" +
              "  textserver <host> <port> <privkey>\n");
    }

    /**
     * <p>Configure the extra I2CP options to use in any subsequent I2CP sessions.
     * Generic options used for clients and servers
     * Usage: "clientoptions[ key=value]*" .
     * <p>
     * Event "clientoptions_onResult" = "ok" on completion.
     * <p>
     * Deprecated To be made private, use {@link #setClientOptions}.
     * This does NOT update a running TunnelTask.
     *
     * @param args each args[i] is a key=value pair to add to the options
     * @param l logger to receive events and output
     */
    public void runClientOptions(String[] args, Logging l) {
        if (args != null && args.length > 0) {
            int i = 0;
            if (args[0].equals("-a")) {i++;}
            else if (args[0].equals("-c")) {
                _clientOptions.clear();
                l.log("Client options cleared");
                return;
            } else if (args[0].equals("-x")) {
                i++;
                for (; i < args.length; i++) {
                     if (_clientOptions.remove(args[i]) != null) {l.log("Removed " + args[i]);}
                }
                return;
            } else {_clientOptions.clear();}
            for (; i < args.length; i++) {
                int index = args[i].indexOf('=');
                if (index <= 0) continue;
                String key = args[i].substring(0, index);
                String val = args[i].substring(index+1);
                _clientOptions.setProperty(key, val);
            }
        } else {
            l.log("Usage:\n" +
                  "  clientoptions                   // show help and list current options\n" +
                  "  clientoptions [key=value ]*     // sets current options\n" +
                  "  clientoptions -a [key=value ]*  // adds to current options\n" +
                  "  clientoptions -c                // clears current options\n" +
                  "  clientoptions -x [key ]*        // removes listed options\n" +
                  "\nCurrent options:");
            Properties p = new OrderedProperties();
            p.putAll(_clientOptions);
            for (Map.Entry<Object, Object> e : p.entrySet()) {
                l.log("  [" + e.getKey() + "] = [" + e.getValue() + ']');
            }
        }
        notifyEvent("clientoptions_onResult", "ok");
    }

    /**
     * <p>Generic options used for clients and servers.
     * This DOES update a running TunnelTask, but NOT the session.
     * A more efficient {@link #runClientOptions}.
     * <p>
     * Defaults in opts properties are not recommended, they may or may not be honored.
     *
     * @param opts non-null
     * @since 0.9.1
     */
    public void setClientOptions(Properties opts) {
        for (Iterator<Object> iter = _clientOptions.keySet().iterator(); iter.hasNext();) {
            Object key = iter.next();
            if (!opts.containsKey(key)) {iter.remove();}
        }
        _clientOptions.putAll(opts);
        for (I2PTunnelTask task : tasks) {task.optionsUpdated(this);}
        notifyEvent("clientoptions_onResult", "ok");
    }

    /**
     * <p>Run the server pointing at the host and port specified using the private i2p
     * destination loaded from the specified file. <p>
     * Event "serverTaskId" = Integer(taskId) after the tunnel has been started (or -1 on error)
     * Also sets the event "openServerResult" = "ok" or "error" (displaying "Ready!" on the logger after
     * 'ok').  So, success = serverTaskId != -1 and openServerResult = ok.
     *
     * @param args {hostname, portNumber, privKeyFilename}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runServer(String[] args, Logging l) {
        if (args.length == 3) {
            InetAddress serverHost = parseServerHost(args[0], l);
            int portNum = parseServerPort(args[1], l);
            if (portNum < 0) {return;}
            File privKeyFile = getPrivKeyFile(args[2], l);
            I2PTunnelServer serv = new I2PTunnelServer(serverHost, portNum, privKeyFile, args[2], l, this, this);
            serv.setReadTimeout(readTimeout);
            serv.startRunning();
            addtask(serv);
            notifyEvent("serverTaskId", Integer.valueOf(serv.getId()));
            return;
        } else {
            l.log("server <host> <port> <privkeyfile>\n" +
                  "  Creates a server that sends all incoming data\n" +
                  "  of its destination to host:port.");
            notifyEvent("serverTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Same args as runServer
     * (we should stop duplicating all this code...).
     *
     * @param args host, port and privkeyfile, exactly as runServer takes them
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runIrcServer(String[] args, Logging l) {
        if (args.length == 3) {
            InetAddress serverHost = parseServerHost(args[0], l);
            int portNum = parseServerPort(args[1], l);
            if (portNum < 0) {return;}
            File privKeyFile = getPrivKeyFile(args[2], l);
            I2PTunnelServer serv = new I2PTunnelIRCServer(serverHost, portNum, privKeyFile, args[2], l, this, this);
            serv.setReadTimeout(readTimeout);
            serv.startRunning();
            addtask(serv);
            notifyEvent("serverTaskId", Integer.valueOf(serv.getId()));
            return;
        } else {
            l.log("server <host> <port> <privkeyfile>\n" +
                  "  Creates a server that sends all incoming data\n" +
                  "  of its destination to host:port.");
            notifyEvent("serverTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Run the HTTP server pointing at the host and port specified using the private i2p
     * destination loaded from the specified file, replacing the HTTP headers
     * so that the Host: specified is the one spoofed. <p>
     * Event "serverTaskId" = Integer(taskId) after the tunnel has been started (or -1 on error)
     * Also sets the event "openServerResult" = "ok" or "error" (displaying "Ready!" on the logger after
     * 'ok').  So, success = serverTaskId != -1 and openServerResult = ok.
     *
     * @param args {hostname, portNumber, spoofedHost, privKeyFilename}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runHttpServer(String[] args, Logging l) {
        if (args.length == 4) {
            InetAddress serverHost = parseServerHost(args[0], l);
            int portNum = parseServerPort(args[1], l);
            if (portNum < 0) {return;}

            String spoofedHost = args[2];

            File privKeyFile = getPrivKeyFile(args[3], l);
            I2PTunnelHTTPServer serv = new I2PTunnelHTTPServer(serverHost, portNum, privKeyFile, args[3], spoofedHost, l, this, this);
            serv.setReadTimeout(readTimeout);
            serv.startRunning();
            addtask(serv);
            notifyEvent("serverTaskId", Integer.valueOf(serv.getId()));
            return;
        } else {
            l.log("httpserver <host> <port> <spoofedhost> <privkeyfile>\n" +
                  "  Creates an HTTP server that sends all incoming data\n"
                  + "  of its destination to host:port., filtering the HTTP\n"
                  + "  headers so it looks like the request is to the spoofed host.");
            notifyEvent("serverTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Run the HTTP server pointing at the host and port specified using the private i2p
     * destination loaded from the specified file, replacing the HTTP headers
     * so that the Host: specified is the one spoofed. Also runs an HTTP proxy for
     * bidirectional communications on the same tunnel destination.<p>
     * Event "serverTaskId" = Integer(taskId) after the tunnel has been started (or -1 on error)
     * Also sets the event "openServerResult" = "ok" or "error" (displaying "Ready!" on the logger after
     * 'ok').  So, success = serverTaskId != -1 and openServerResult = ok.
     *
     * @param args {hostname, portNumber, proxyPortNumber, spoofedHost, privKeyFilename}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runHttpBidirServer(String[] args, Logging l) {
        if (args.length == 5) {
            InetAddress serverHost = parseServerHost(args[0], l);
            int portNum = parseServerPort(args[1], l);
            int port2Num = parseServerPort(args[2], l);
            if (portNum < 0 || port2Num < 0) {return;}

            String spoofedHost = args[3];

            File privKeyFile = getPrivKeyFile(args[4], l);
            I2PTunnelHTTPBidirServer serv = new I2PTunnelHTTPBidirServer(serverHost, portNum, port2Num, privKeyFile, args[3], spoofedHost, l, this, this);
            serv.setReadTimeout(readTimeout);
            serv.startRunning();
            addtask(serv);
            notifyEvent("serverTaskId", Integer.valueOf(serv.getId()));
            return;
        } else {
            l.log("httpserver <host> <port> <proxyport> <spoofedhost> <privkeyfile>\n" +
                  "  creates a bidirectional HTTP server that sends all incoming data\n"
                  + "  of its destination to host:port., filtering the HTTP\n"
                  + "  headers so it looks like the request is to the spoofed host,"
                  + "  and listens to host:proxyport to proxy HTTP requests.");
            notifyEvent("serverTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Run the server pointing at the host and port specified using the private i2p
     * destination loaded from the given base64 stream. <p>
     * Deprecated? Why run a server with a private destination?
     * Not available from the war GUI
     * <p>
     * Event "serverTaskId" = Integer(taskId) after the tunnel has been started (or -1 on error)
     * Also sets the event "openServerResult" = "ok" or "error" (displaying "Ready!" on the logger after
     * 'ok').  So, success = serverTaskId != -1 and openServerResult = ok.
     *
     * @param args {hostname, portNumber, privKeyBase64}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runTextServer(String[] args, Logging l) {
        if (args.length == 3) {
            InetAddress serverHost = parseServerHost(args[0], l);
            int portNum = parseServerPort(args[1], l);
            if (portNum < 0) {return;}

            I2PTunnelServer serv = new I2PTunnelServer(serverHost, portNum, args[2], l, this, this);
            serv.setReadTimeout(readTimeout);
            serv.startRunning();
            addtask(serv);
            notifyEvent("serverTaskId", Integer.valueOf(serv.getId()));
        } else {
            l.log("textserver <host> <port> <privkey>\n" +
                  "  creates a server that sends all incoming data\n" + "  of its destination to host:port.");
            notifyEvent("textserverTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Run the client on the given port number pointing at the specified destination
     * (either the base64 of the destination or file:fileNameContainingDestination).
     * <p>
     * Event "clientTaskId" = Integer(taskId) after the tunnel has been started (or -1 on error)
     * Also sets the event "openClientResult" = "error" or "ok" (before setting the value to "ok" it also
     * adds "Ready! Port #" to the logger as well).  In addition, it will also set "clientLocalPort" =
     * Integer port number if the client is listening
     * sharedClient parameter is a String "true" or "false".
     *
     * @param args {portNumber, destinationBase64 or "file:filename"[, sharedClient [, privKeyFile]]}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runClient(String[] args, Logging l) {
        boolean isShared = true;
        if (args.length >= 3)
            isShared = Boolean.parseBoolean(args[2].trim());
        if (args.length >= 2) {
            int portNum = -1;
            try {
                portNum = Integer.parseInt(args[0]);
            } catch (NumberFormatException nfe) {
                l.log("Invalid port");
                _log.error(getPrefix() + "Port specified is not valid: " + args[0], nfe);
                notifyEvent("clientTaskId", Integer.valueOf(-1));
            }
            if (portNum <= 0)
                throw new IllegalArgumentException(getPrefix() + "Bad port " + args[0]);

            ownDest = !isShared;
            try {
                String privateKeyFile = null;
                if (args.length >= 4)
                    privateKeyFile = args[3];
                I2PTunnelClientBase task = new I2PTunnelClient(portNum, args[1], l, ownDest, this, this, privateKeyFile);
                task.startRunning();
                addtask(task);
                notifyEvent("clientTaskId", Integer.valueOf(task.getId()));
            } catch (IllegalArgumentException iae) {
                clientRunError("Invalid I2PTunnel configuration to create a standard client tunnel connecting to the router at " + host + ':'+ port +
                             " and listening on " + listenHost + ':' + portNum, "clientTaskId", l, iae);
            }
        } else {
            l.log("client <port> <pubkey>[,<pubkey>]|file:<pubkeyfile>[ <sharedClient>] [<privKeyFile>]\n" +
                    "  Creates a standard client that listens on the port and forwards to the pubkey.\n"
                  + "  With a comma delimited list of pubkeys, it will rotate among them randomly.\n"
                  + "  sharedClient indicates if this client shares tunnels with other clients (true or false)");
            notifyEvent("clientTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Run an HTTP client on the given port number
     * <p>
     * Event "httpclientTaskId" = Integer(taskId) after the tunnel has been started (or -1 on error).
     * Also sets "httpclientStatus" = "ok" or "error" after the client tunnel has started.
     * parameter sharedClient is a String, either "true" or "false".
     *
     * @param args {portNumber[, sharedClient][, proxy to be used for the WWW]}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runHttpClient(String[] args, Logging l) {
        if (args.length >= 1 && args.length <= 3) {
            int clientPort = -1;
            try {
                clientPort = Integer.parseInt(args[0]);
            } catch (NumberFormatException nfe) {
                l.log("Invalid port");
                _log.error(getPrefix() + "Port specified is not valid: " + args[0], nfe);
                notifyEvent("httpclientTaskId", Integer.valueOf(-1));
            }
            if (clientPort <= 0)
                throw new IllegalArgumentException(getPrefix() + "Bad port " + args[0]);

            String proxy = "";
            boolean isShared = true;
            if (args.length > 1) {
                if (Boolean.parseBoolean(args[1].trim())) {
                    isShared = true;
                    if (args.length == 3)
                        proxy = args[2];
                } else if ("false".equalsIgnoreCase(args[1].trim())) {
                    isShared = false;
                    if (args.length == 3)
                        proxy = args[2];
                } else if (args.length == 3) {
                    isShared = false; // not "true"
                    proxy = args[2];
                } else {
                    // isShared not specified, default to true
                    isShared = true;
                    proxy = args[1];
                }
            }

            ownDest = !isShared;
            try {
                I2PTunnelClientBase task = new I2PTunnelHTTPClient(clientPort, l, ownDest, proxy, this, this);
                task.startRunning();
                addtask(task);
                notifyEvent("httpclientTaskId", Integer.valueOf(task.getId()));
            } catch (IllegalArgumentException iae) {
                clientRunError("Invalid I2PTunnel configuration to create an HTTP Proxy connecting to the router at " + host + ':'+ port +
                             " and listening on " + listenHost + ':' + clientPort, "httpclientTaskId", l, iae);
            }
        } else {
            l.log("httpclient <port> [<sharedClient>] [<proxy>]\n" +
                  "  Creates a HTTP client proxy on the specified port.\n" +
                  "  <sharedClient> (optional) Indicates if this client shares tunnels with other clients (true or false)\n" +
                  "  <proxy> (optional) Indicates a proxy server to be used\n" +
                  "  when trying to access an address out of the .i2p domain");
            notifyEvent("httpclientTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Run a CONNECT client on the given port number
     * <p>
     * Event "connectclientTaskId" = Integer(taskId) after the tunnel has
     * been started (or -1 on error).
     *
     * @param args {portNumber[, sharedClient][, proxy to be used for the WWW]}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runConnectClient(String[] args, Logging l) {
        if (args.length >= 1 && args.length <= 3) {
            int portNum = -1;
            try {
                portNum = Integer.parseInt(args[0]);
            } catch (NumberFormatException nfe) {
                _log.error(getPrefix() + "Port specified is not valid: " + args[0], nfe);
            }
            if (portNum <= 0)
                throw new IllegalArgumentException(getPrefix() + "Bad port " + args[0]);

            String proxy = "";
            boolean isShared = true;
            if (args.length > 1) {
                if (Boolean.parseBoolean(args[1].trim())) {
                    isShared = true;
                    if (args.length == 3)
                        proxy = args[2];
                } else if ("false".equalsIgnoreCase(args[1].trim())) {
                    isShared = false;
                    if (args.length == 3)
                        proxy = args[2];
                } else if (args.length == 3) {
                    isShared = false; // not "true"
                    proxy = args[2];
                } else {
                    // isShared not specified, default to true
                    isShared = true;
                    proxy = args[1];
                }
            }

            ownDest = !isShared;
            try {
                I2PTunnelClientBase task = new I2PTunnelConnectClient(portNum, l, ownDest, proxy, this, this);
                task.startRunning();
                addtask(task);
                notifyEvent("connectclientTaskId", Integer.valueOf(task.getId()));
            } catch (IllegalArgumentException iae) {
                clientRunError("Invalid I2PTunnel configuration to create a CONNECT client connecting to the router at " + host + ':' + port +
                             " and listening on " + listenHost + ':' + portNum, "connectclientTaskId", l, iae);
            }
        } else {
            l.log("connectclient <port> [<sharedClient>] [<proxy>]\n" +
                  "  creates a client that for SSL/HTTPS requests.\n" +
                  "  <sharedClient> (optional) indicates if this client shares tunnels with other clients (true or false)\n" +
                  "  <proxy> (optional) indicates a proxy server to be used\n" +
                  "  when trying to access an address out of the .i2p domain\n");
        }
    }

    /**
     * <p>Run an IRC client on the given port number
     * <p>
     * Event "ircclientTaskId" = Integer(taskId) after the tunnel has been started (or -1 on error).
     * Also sets "ircclientStatus" = "ok" or "error" after the client tunnel has started.
     * parameter sharedClient is a String, either "true" or "false".
     *
     * @param args {portNumber,destinationBase64 or "file:filename" [, sharedClient [, privKeyFile]]}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runIrcClient(String[] args, Logging l) {
        if (args.length >= 2) {
            int portNum = -1;
            try {
                portNum = Integer.parseInt(args[0]);
            } catch (NumberFormatException nfe) {
                l.log("Invalid port");
                _log.error(getPrefix() + "Port specified is not valid: " + args[0], nfe);
                notifyEvent("ircclientTaskId", Integer.valueOf(-1));
            }
            if (portNum <= 0)
                throw new IllegalArgumentException(getPrefix() + "Bad port " + args[0]);

            boolean isShared = true;
            if (args.length > 2) {
                if (Boolean.parseBoolean(args[2].trim())) {
                    isShared = true;
                } else if ("false".equalsIgnoreCase(args[2].trim())) {
                    isShared = false;
                } else {
                    // isShared not specified, default to true
                    isShared = true;
                }
            }

            ownDest = !isShared;
            try {
                String privateKeyFile = null;
                if (args.length >= 4)
                    privateKeyFile = args[3];
                I2PTunnelClientBase task = new I2PTunnelIRCClient(portNum, args[1], l, ownDest, this, this, privateKeyFile);
                task.startRunning();
                addtask(task);
                notifyEvent("ircclientTaskId", Integer.valueOf(task.getId()));
            } catch (IllegalArgumentException iae) {
                clientRunError("Invalid I2PTunnel configuration to create an IRC client connecting to the router at " + host + ':'+ port +
                             " and listening on " + listenHost + ':' + portNum, "ircclientTaskId", l, iae);
            }
        } else {
            l.log("ircclient <port> [<sharedClient> [<privKeyFile>]]\n" +
                  "  Creates an IRC client proxy on the specified port.\n" +
                  "  <sharedClient> (optional) Indicates if this client shares tunnels with other clients (true or false)\n");
            notifyEvent("ircclientTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Run an SOCKS tunnel on the given port number
     * <p>
     * Event "sockstunnelTaskId" = Integer(taskId) after the
     * tunnel has been started (or -1 on error).  Also sets
     * "openSOCKSTunnelResult" = "ok" or "error" after the client tunnel has
     * started.
     *
     * @param args {portNumber [, sharedClient]} or (portNumber, ignored (false), privKeyFile)
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runSOCKSTunnel(String[] args, Logging l) {
        if (args.length >= 1 && args.length <= 3) {
            int portNum = -1;
            try {
                portNum = Integer.parseInt(args[0]);
            } catch (NumberFormatException nfe) {
                l.log("Invalid port");
                _log.error(getPrefix() + "Port specified is not valid: " + args[0], nfe);
                notifyEvent("sockstunnelTaskId", Integer.valueOf(-1));
            }
            if (portNum <= 0)
                throw new IllegalArgumentException(getPrefix() + "Bad port " + args[0]);

            boolean isShared = false;
            if (args.length == 2)
                isShared = Boolean.parseBoolean(args[1].trim());

            ownDest = !isShared;
            String privateKeyFile = null;
            if (args.length == 3)
                privateKeyFile = args[2];
            try {
                I2PTunnelClientBase task = new I2PSOCKSTunnel(portNum, l, ownDest, this, this, privateKeyFile);
                task.startRunning();
                addtask(task);
                notifyEvent("sockstunnelTaskId", Integer.valueOf(task.getId()));
            } catch (IllegalArgumentException iae) {
                clientRunError("Invalid I2PTunnel configuration to create a SOCKS Proxy connecting to the router at " + host + ':'+ port +
                             " and listening on " + listenHost + ':' + portNum, "sockstunnelTaskId", l, iae);
            }
        } else {
            l.log("sockstunnel <port>\n" +
                  "  Creates a SOCKS proxy on the specified port.");
            notifyEvent("sockstunnelTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Run an SOCKS IRC tunnel on the given port number
     * <p>
     * Event "socksirctunnelTaskId" = Integer(taskId) after the
     * tunnel has been started (or -1 on error).
     *
     * @param args {portNumber [, sharedClient]} or (portNumber, ignored (false), privKeyFile)
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     * @since 0.7.12
     */
    public void runSOCKSIRCTunnel(String[] args, Logging l) {
        if (args.length >= 1 && args.length <= 3) {
            int portNum = -1;
            try {
                portNum = Integer.parseInt(args[0]);
            } catch (NumberFormatException nfe) {
                l.log("Invalid port");
                _log.error(getPrefix() + "Port specified is not valid: " + args[0], nfe);
                notifyEvent("socksirctunnelTaskId", Integer.valueOf(-1));
            }
            if (portNum <= 0)
                throw new IllegalArgumentException(getPrefix() + "Bad port " + args[0]);

            boolean isShared = false;
            if (args.length == 2)
                isShared = Boolean.parseBoolean(args[1].trim());

            ownDest = !isShared;
            String privateKeyFile = null;
            if (args.length == 3)
                privateKeyFile = args[2];
            try {
                I2PTunnelClientBase task = new I2PSOCKSIRCTunnel(portNum, l, ownDest, this, this, privateKeyFile);
                task.startRunning();
                addtask(task);
                notifyEvent("socksirctunnelTaskId", Integer.valueOf(task.getId()));
            } catch (IllegalArgumentException iae) {
                clientRunError("Invalid I2PTunnel configuration to create a SOCKS IRC Proxy connecting to the router at " + host + ':'+ port +
                             " and listening on " + listenHost + ':' + portNum, "socksirctunnelTaskId", l, iae);
            }
        } else {
            l.log("socksirctunnel <port> [<sharedClient> [<privKeyFile>]]\n" +
                  "  Creates a SOCKS IRC proxy on the specified port.");
            notifyEvent("socksirctunnelTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Streamr client.
     *
     * @param args {targethost, targetport, destinationString}
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runStreamrClient(String[] args, Logging l) {
        if (args.length == 3) {
            InetAddress hostAddr;
            try {
                hostAddr = InetAddress.getByName(args[0]);
            } catch (UnknownHostException uhe) {
                l.log("Unknown host");
                _log.error(getPrefix() + "Error resolving " + args[0], uhe);
                notifyEvent("streamrtunnelTaskId", Integer.valueOf(-1));
                return;
            }

            int portNum = -1;
            try {
                portNum = Integer.parseInt(args[1]);
            } catch (NumberFormatException nfe) {
                l.log("Invalid port");
                _log.error(getPrefix() + "Port specified is not valid: " + args[0], nfe);
                notifyEvent("streamrtunnelTaskId", Integer.valueOf(-1));
            }
            if (portNum <= 0)
                throw new IllegalArgumentException(getPrefix() + "Bad port " + args[0]);

            try {
                StreamrConsumer task = new StreamrConsumer(hostAddr, portNum, args[2], l, this, this);
                task.startRunning();
                addtask(task);
                notifyEvent("streamrtunnelTaskId", Integer.valueOf(task.getId()));
            } catch (IllegalArgumentException iae) {
                clientRunError("Invalid I2PTunnel configuration to create a Streamr Client connecting to the router at " + host + ':'+ port +
                             " and sending to " + hostAddr + ':' + portNum, "streamrtunnelTaskId", l, iae);
            }
        } else {
            l.log("streamrclient <host> <port> <destination>\n" +
                  "  creates a tunnel that receives streaming data.");
            notifyEvent("streamrtunnelTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Streamr server.
     *
     * @param args exactly two: the port and the private key file, which is
     * resolved against the config dir when not absolute
     * @param l logger to receive events and output
     * @throws IllegalArgumentException on config problem
     */
    public void runStreamrServer(String[] args, Logging l) {
        if (args.length == 2) {
            int portNum = -1;
            try {
                portNum = Integer.parseInt(args[0]);
            } catch (NumberFormatException nfe) {
                l.log("Invalid port");
                _log.error(getPrefix() + "Port specified is not valid: " + args[0], nfe);
                notifyEvent("streamrtunnelTaskId", Integer.valueOf(-1));
            }
            if (portNum <= 0)
                throw new IllegalArgumentException(getPrefix() + "Bad port " + args[0]);

            File privKeyFile = TunnelController.filenameToFile(args[1]);
            if (!privKeyFile.canRead()) {
                l.log("Private key file does not exist");
                _log.error(getPrefix() + "Private key file does not exist or is not readable: " + args[1]);
                notifyEvent("serverTaskId", Integer.valueOf(-1));
                return;
            }

            StreamrProducer task = new StreamrProducer(portNum, privKeyFile, args[1], l, this, this);
            task.startRunning();
            addtask(task);
            notifyEvent("streamrtunnelTaskId", Integer.valueOf(task.getId()));
        } else {
            l.log("streamrserver <port> <privkeyfile>\n" +
                  "  creates a tunnel that sends streaming data.");
            notifyEvent("streamrtunnelTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Specify the i2cp host and port
     * Deprecated - only used by CLI
     * <p>
     * Event "configResult" = "ok" or "error" after the configuration has been specified.
     *
     * @param args an optional leading -s for SSL, then the I2CP host and port
     * @param l logger to receive events and output
     */
    private void runConfig(String[] args, Logging l) {
        if (args.length >= 1) {
            int i = 0;
            boolean ssl = args[0].equals("-s");
            if (ssl) {
                _clientOptions.setProperty("i2cp.SSL", "true");
                i++;
            } else {
                _clientOptions.remove("i2cp.SSL");
            }
            if (i < args.length) {
                host = args[i++];
            }
            if (i < args.length)
                port = args[i];
            l.log("New I2CP settings: " + host + ' ' + port + (ssl ? " SSL" : " non-SSL"));
            notifyEvent("configResult", "ok");
        } else {
            boolean ssl = Boolean.parseBoolean(_clientOptions.getProperty("i2cp.SSL"));
            l.log("Usage:\n" +
                  "  config [-s] [<i2phost>] [<i2pport>]\n" +
                  "  Sets the address and port of the I2P router.\n" +
                  "  Use -s for SSL.\n" +
                  "Current I2CP settings: " + host + ' ' + port + (ssl ? " SSL" : " non-SSL"));
            notifyEvent("configResult", "error");
        }
    }

    /**
     * <p>Specify the i2cp username and password.
     *
     * @param args exactly two: the I2CP username and password
     * @param l logger to receive events and output
     * @since 0.9.11
     */
    private void runAuth(String[] args, Logging l) {
        if (args.length == 2) {
            _clientOptions.setProperty(I2PClient.PROP_USER, args[0]);
            _clientOptions.setProperty(I2PClient.PROP_PW, args[1]);
        } else {
            l.log("Usage:\n" +
                  "  auth <username> <password>\n" +
                  "  Sets the i2cp credentials");
        }
    }

    /**
     * <p>Specify whether to use its own destination for each outgoing tunnel
     * Deprecated - only used by CLI
     * <p>
     * Event "owndestResult" = "ok" or "error" after the configuration has been specified.
     *
     * @param args {yes or no}
     * @param l logger to receive events and output
     */
    private void runOwnDest(String[] args, Logging l) {
        if (args.length == 1 && (args[0].equalsIgnoreCase("yes") || args[0].equalsIgnoreCase("no"))) {
            ownDest = args[0].equalsIgnoreCase("yes");
            notifyEvent("owndestResult", "ok");
        } else {
            l.log("owndest yes|no\n" +
                  "  Specifies whether client should use its own destination for each outgoing tunnel\n" +
                  "Current setting: " + (ownDest ? "yes" : "no (shared client)"));
            notifyEvent("owndestResult", "error");
        }
    }

    /**
     * <p>Specify the hostname / IP address of the interface that the tunnels should bind to
     * <p>
     * Event "listen_onResult" = "ok" or "error" after the interface has been specified.
     *
     * @param args exactly one: the interface hostname or IP to bind to
     * @param l logger to receive events and output
     */
    public void runListenOn(String[] args, Logging l) {
        if (args.length == 1) {
            listenHost = args[0];
            notifyEvent("listen_onResult", "ok");
        } else {
            l.log("listen_on <ip>\n" +
                  "  Sets the interface to listen for the I2PClient.");
            notifyEvent("listen_onResult", "error");
        }
    }

    /**
     * <p>Specify the read timeout going to be used for newly-created I2PSockets
     * <p>
     * Event "read_timeoutResult" = "ok" or "error" after the interface has been specified.
     *
     * @param args exactly one: the read timeout in ms; negative waits forever
     * @param l logger to receive events and output
     */
    public void runReadTimeout(String[] args, Logging l) {
        if (args.length == 1) {
            try {
                readTimeout = Long.parseLong(args[0]);
            } catch (NumberFormatException e) {
                notifyEvent("read_timeoutResult", "error");
                return;
            }
            notifyEvent("read_timeoutResult", "ok");
        } else {
            l.log("read_timeout <msecs>\n" +
                  "  Sets the read timeout (in milliseconds) for I2P connections\n"
                  +"  Negative values will make the connections wait forever");
            notifyEvent("read_timeoutResult", "error");
        }
    }

    /**
     * <p>Generate a new keypair.
     * Does NOT support non-default sig types.
     * Deprecated - only used by CLI
     * <p>
     * Event "genkeysResult" = "ok" or "error" after the generation is complete.
     *
     * @param args {privateKeyFilename, publicKeyFilename} or {privateKeyFilename}
     * @param l logger to receive events and output
     */
    private static void runGenKeys(String[] args, Logging l) {
        OutputStream pubdest = null;
        if (args.length == 2) {
            try {
                pubdest = new FileOutputStream(args[1]);
            } catch (IOException ioe) {
                l.log("Error opening output stream");
                return;
            }
        } else if (args.length != 1) {
            l.log("genkeys <privkeyfile> [<pubkeyfile>]\n" +
                  "   Creates a new keypair and prints the public key.\n"
                  + "   if pubkeyfile is given, saves the public key there." + "\n"
                  + "   if the privkeyfile already exists, just print/save" + "the pubkey.");
        }
        try {
            File privKeyFile = new File(args[0]);
            if (privKeyFile.exists()) {
                l.log("File already exists.");
                try (InputStream in = new FileInputStream(privKeyFile)) {
                    showKey(in, pubdest, l);
                }
            } else {
                try (OutputStream out = new FileOutputStream(privKeyFile)) {
                    makeKey(out, pubdest, l);
                }
            }
        } catch (IOException ioe) {
            l.log("Error generating keys - " + ioe.getMessage());
        } finally {
            if(pubdest != null) try { pubdest.close(); } catch(IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Generate a new keypair.
     * Does NOT support non-default sig types.
     * Deprecated - only used by CLI
     * <p>
     * Event "privateKey" = base64 of the privateKey stream and
     * sets the event "publicDestination" = base64 of the destination.
     *
     * @param l logger to receive events and output
     */
    private static void runGenTextKeys(Logging l) {
        ByteArrayOutputStream privkey = new ByteArrayOutputStream(1024);
        ByteArrayOutputStream pubkey = new ByteArrayOutputStream(512);
        makeKey(privkey, pubkey, l);
        l.log("Private key: " + Base64.encode(privkey.toByteArray()));
    }

    /**
     * <p>Exit the JVM if there are no more tasks left running.  If there are tunnels
     * running, it returns.
     * Deprecated - only used by CLI
     * <p>
     * Event "quitResult" = "error" if there are tasks running (but if there
     * aren't, well, there's no point in setting the quitResult to "ok", now is there?).
     *
     * @param l logger to receive events and output
     */
    private void runQuit(Logging l) {
        purgetasks();
        if (tasks.isEmpty()) {
            System.exit(0);
        }
        l.log("There are running tasks. Try 'list' or 'close all'.");
    }

    /**
     * <p>Retrieve a list of currently running tasks
     * Deprecated - only used by CLI
     * <p>
     * Event "listDone" = "done" after dumping the tasks to
     * the logger.
     *
     * @param l logger to receive events and output
     */
    private void runList(Logging l) {
        purgetasks();
        for (I2PTunnelTask t : tasks) {
            l.log("[" + t.getId() + "] " + t.toString());
        }
        notifyEvent("listDone", "done");
    }

    /**
     * <p>Close the given task (or all tasks), optionally forcing them to die a hard
     * death
     * <p>
     * Event "closeResult" = "ok" after the closing is complete.
     *
     * @param args {jobNumber}, {"forced", jobNumber}, {"forced", "all"}, {"destroy", jobNumber}, {"destroy", "all"}
     * @param l logger to receive events and output
     */
    public void runClose(String[] args, Logging l) {
        if (args.length == 0 || args.length > 2) {
            l.log("close [forced|destroy] <jobnumber>|all\n" +
                  "   Stop running tasks. either only one or all.\n"
                  + "   use 'forced' to also stop tasks with active connections.\n"
                  + "   use the 'list' command to show the job numbers");
            notifyEvent("closeResult", "error");
        } else {
            int argindex = 0; // parse optional 'forced' keyword
            CloseMode mode = CloseMode.NORMAL;
            if (args[argindex].equalsIgnoreCase("forced")) {
                mode = CloseMode.FORCED;
                argindex++;
            } else if (args[argindex].equalsIgnoreCase("destroy")) {
                mode = CloseMode.DESTROY;
                argindex++;
            }
            if (args[argindex].equalsIgnoreCase("all")) {
                boolean error = false;
                if (tasks.isEmpty() && _log.shouldInfo())
                    _log.info(getPrefix() + " -> Closing all tunnels, no tasks");
                for (I2PTunnelTask t : tasks) {
                    if (!closetask(t, mode)) {
                        notifyEvent("closeResult", "error");
                        error = true;
                    } else if (!error) { // If there's an error, don't hide it
                        notifyEvent("closeResult", "ok");
                    }
                }
            } else {
                try {
                    if (!closetask(Integer.parseInt(args[argindex]), mode, l)) {
                        notifyEvent("closeResult", "error");
                    } else {
                        notifyEvent("closeResult", "ok");
                    }
                } catch (NumberFormatException ex) {
                    l.log("Incorrect job number: " + args[argindex]);
                    notifyEvent("closeResult", "error");
                }
            }
        }
    }

    /**
     * <p>Run all of the commands in the given file (one command per line)
     * Deprecated - only used by CLI
     * <p>
     * Event "runResult" = "ok" or "error" after the closing is complete.
     *
     * @param args exactly one: the path to a file of commands, one per line
     * @param l logger to receive events and output
     */
    private void runRun(String[] args, Logging l) {
        if (args.length == 1) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(args[0]), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("#"))
                        continue;
                    runCommand(line, l);
                }
                notifyEvent("runResult", "ok");
            } catch (IOException ioe) {
                l.log("IO error running the file");
                _log.error(getPrefix() + "Error running the file", ioe);
                notifyEvent("runResult", "error");
            }
        } else {
            l.log("run <commandfile>\n" +
                  "   Loads commandfile and runs each line in it. \n" +
                  "   You can also give the filename on the commandline.");
            notifyEvent("runResult", "error");
        }
    }

    /**
     * <p>Perform a lookup of the name specified
     * Deprecated - only used by CLI
     * <p>
     * Event "lookupResult" = base64 of the destination, or an error message.
     *
     * @param args {name}
     * @param l logger to receive events and output
     */
    private void runLookup(String[] args, Logging l) {
        if (args.length != 1) {
            l.log("lookup <name>\n" +
                  "   Try to resolve the name into a destination key");
            notifyEvent("lookupResult", "invalidUsage");
        } else {
            try {
                boolean ssl = Boolean.parseBoolean(_clientOptions.getProperty(I2PClient.PROP_ENABLE_SSL));
                String user = _clientOptions.getProperty(I2PClient.PROP_USER);
                String pw = _clientOptions.getProperty(I2PClient.PROP_PW);
                Destination dest = destFromName(args[0], host, port, ssl, user, pw);
                if (dest == null) {
                    l.log("Unknown host: " + args[0]);
                    notifyEvent("lookupResult", "unknown host");
                } else {
                    l.log(dest.toBase64());
                    notifyEvent("lookupResult", dest.toBase64());
                }
            } catch (DataFormatException dfe) {
                l.log("Unknown or INVALID host: " + args[0]);
                notifyEvent("lookupResult", "invalid host");
            }
        }
    }

    /**
     * <p>Start up a ping task with the specified args (currently supporting -ns, -h, -l)
     * Deprecated - only used by CLI
     * <p>
     * Event "pingTaskId" = Integer of the taskId, or -1.
     *
     * @param allargs arguments to pass to the I2Ping task
     * @param l logger to receive events and output
     */
    private void runPing(String allargs, Logging l) {
        if (!allargs.isEmpty()) {
            _clientOptions.setProperty(I2Ping.PROP_COMMAND, allargs);
            if (!_clientOptions.containsKey("inbound.nickname"))
                _clientOptions.setProperty("inbound.nickname", "I2Ping");
            if (!_clientOptions.containsKey("outbound.nickname"))
                _clientOptions.setProperty("outbound.nickname", "I2Ping");
            if (ownDest) {
                if (!_clientOptions.containsKey("inbound.quantity"))
                    _clientOptions.setProperty("inbound.quantity", "1");
                if (!_clientOptions.containsKey("outbound.quantity"))
                    _clientOptions.setProperty("outbound.quantity", "1");
            }
            I2PTunnelClientBase task = new I2Ping(l, ownDest, this, this);
            task.startRunning();
            addtask(task);
            notifyEvent("pingTaskId", Integer.valueOf(task.getId()));
        } else {
            l.log(I2Ping.usage());
            notifyEvent("pingTaskId", Integer.valueOf(-1));
        }
    }

    /**
     * <p>Send a BlindingInfo message, just for testing.
     *
     * @param argv the arguments after the "blinding" command word, parsed for the option letters
     *             d, p, k, s and e
     * @since 0.9.43
     */
    private void runBlinding(String[] argv) {
        // blinding [-d|p] [-k key] [-s password] [-e expires] xxx.b32.i2p  // -d for DH; -p for PSK; expires in days
        Getopt g = new Getopt("blinding", argv, "dpk:s:e:");
        boolean error = false;
        boolean dh = false;
        boolean psk = false;
        String key = null;
        String pw = null;
        long expires = 0;
        int c;
        while ((c = g.getopt()) != -1) {
          switch (c) {
            case 'd':
              dh = true;
              break;

            case 'p':
              psk = true;
              break;

            case 'k':
              key = g.getOptarg();
              break;

            case 's':
              pw = g.getOptarg();
              break;

            case 'e':
              try {
                expires = Long.parseLong(g.getOptarg());
              } catch (NumberFormatException nfe) {
                error = true;
                break;
              }
              break;

            case '?':
            case ':':
            default:
              error = true;
          }
        }
        int remaining = argv.length - g.getOptind();
        if (error || remaining != 1 || (dh && psk) || ((dh || psk) && key == null)) {
            System.out.println("Usage: blinding [-d|p] [-k key] [-s password] [-e expires] xxx.b32.i2p  // -d for DH; -p for PSK; expires in days");
            return;
        }
        String name = argv[g.getOptind()];
        BlindData bd;
        try {
            int auth = BlindData.AUTH_NONE;
            PrivateKey pk = null;
            if (key != null) {
                byte[] data = Base64.decode(key);
                if (data == null || data.length != 32) {
                    System.out.println("Invalid private key");
                    return;
                }
                pk = new PrivateKey(EncType.ECIES_X25519, data);
                auth = dh ? BlindData.AUTH_DH : BlindData.AUTH_PSK;
            }
            // basic check and decode
            bd = Blinding.decode(_context, name);
            // fill in key and secret
            bd = new BlindData(_context, bd.getUnblindedPubKey(), bd.getBlindedSigType(), pw, auth, pk);
            long now = _context.clock().now();
            bd.setDate(now);
            if (expires > 0) {
                expires *= 24*60*60*1000L;
                expires += now;
                bd.setExpiration(expires);
            }
        } catch (IllegalArgumentException iae) {
            System.out.println("Invalid b32 " + name + " - " + iae);
            return;
        }
        boolean ssl = Boolean.parseBoolean(_clientOptions.getProperty(I2PClient.PROP_ENABLE_SSL));
        String user = _clientOptions.getProperty(I2PClient.PROP_USER);
        String ipw = _clientOptions.getProperty(I2PClient.PROP_PW);
        I2PClient client = new I2PSimpleClient();
        Properties opts = new Properties();
        opts.put(I2PClient.PROP_TCP_HOST, host);
        opts.put(I2PClient.PROP_TCP_PORT, port);
        opts.put(I2PClient.PROP_ENABLE_SSL, Boolean.toString(ssl));
        if (user != null)
            opts.put(I2PClient.PROP_USER, user);
        if (ipw != null)
            opts.put(I2PClient.PROP_PW, ipw);
        I2PSession session = null;
        try {
            session = client.createSession(null, opts);
            session.connect();
            System.out.println("Sending: " + bd);
            session.sendBlindingInfo(bd);
            try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
        } catch (I2PSessionException ise) {
            System.out.println("Send blinding info failed: " + ise);
        } finally {
            if (session != null) {
                try { session.destroySession(); } catch (I2PSessionException ise) { /* ignored */ }
            }
        }
    }

    /**
     * <p>Helper method to actually close the given task number (optionally forcing closure).
     *
     * @param num the task id to look for
     * @param mode how to close it: normal, forced, or destroy
     * @param l unused, the class logger is used instead
     * @return true if a task with that id was found and closed
     */
    private boolean closetask(int num, CloseMode mode, Logging l) {
        boolean closed = false;

        if (_log.shouldDebug())
            _log.debug(getPrefix() + "closetask(): looking for task " + num);
        for (I2PTunnelTask t : tasks) {
            int id = t.getId();
            if (_log.shouldDebug()) {
                _log.debug(getPrefix() + "closetask(): parsing task " + id + " (" + t.toString() + ")");
            }
            if (id == num) {
                closed = closetask(t, mode);
                break;
            }
        }
        return closed;
    }

    /**
     * <p>Helper method to actually close the given task (optionally forcing closure).
     *
     * @param t the task to close
     * @param mode how to close it: normal, forced, or destroy
     * @return true if the task reported it is closed
     */
    private boolean closetask(I2PTunnelTask t, CloseMode mode) {
        if (_log.shouldInfo()) {_log.info("Closing task " + t.getId() + " mode: " + mode);}
        boolean success;
        if (mode == CloseMode.NORMAL) {success = t.close(false);}
        else if (mode == CloseMode.FORCED) {success = t.close(true);}
        else {success = t.destroy();} // DESTROY
        if (success && _log.shouldInfo())
            _log.info("Task " + t.getId() + " closed.");
        return success;
    }

    /**
     * <p>Helper task to remove closed / completed tasks.
     */
    private void purgetasks() {
        List<I2PTunnelTask> removed = new ArrayList<>();
        for (I2PTunnelTask t : tasks) {
            if (!t.isOpen()) {
                if (_log.shouldDebug())
                    _log.debug(getPrefix() + "Purging inactive tunnel -> TunnelID: " + t.getId() +
                              " " + t.toString());
                removed.add(t);
            }
        }
        tasks.removeAll(removed);
    }

    /**
     * <p>Log the given message using the logging subsystem and standard output.
     *
     * @param s message to log
     */
    @Override
    public void log(String s) {
        System.out.println(s);
        if (_log.shouldInfo())
            _log.info(getPrefix() + "Display: " + s);
    }

    /**
     * <p>Create a new destination, storing the destination and its private keys where instructed.
     * Does NOT support non-default sig types.
     * Deprecated - only used by CLI.
     *
     * @param writeTo location to store the destination and private keys
     * @param pubDest location to store the destination
     * @param l logger to send messages to
     */
    private static void makeKey(OutputStream writeTo, OutputStream pubDest, Logging l) {
        try {
            l.log("Generating new keys...");
            I2PClient client = I2PClientFactory.createClient();
            Destination d = client.createDestination(writeTo);
            l.log("New destination: " + d.toBase32());
            writeTo.flush();
            writeTo.close();
            writePubKey(d, pubDest, l);
        } catch (I2PException ex) {l.log("Error: " + ex);}
        catch (IOException ex) {l.log("Error: " + ex);}
    }

    /**
     * <p>Read in the given destination, display it, and write it to the given location
     * Deprecated - only used by CLI.
     *
     * @param readFrom stream to read the destination from
     * @param pubDest stream to write the destination to
     * @param l logger to send messages to
     */
    private static void showKey(InputStream readFrom, OutputStream pubDest, Logging l) {
        try {
            Destination d = new Destination();
            d.readBytes(readFrom);
            l.log("Destination: " + d.toBase32());
            readFrom.close();
            writePubKey(d, pubDest, l);
        } catch (I2PException ex) {l.log("Error: " + ex);}
        catch (IOException ex) {l.log("Error: " + ex);}
    }

    /**
     * <p>Write out the destination to the stream
     * Deprecated - only used by CLI.
     *
     * @param d Destination to write
     * @param o stream to write the destination to, or null for noop
     * @param l logger to send messages to
     * @throws I2PException if the destination's key cannot be encoded, a DataFormatException
     * @throws IOException if the stream write fails
     */
    private static void writePubKey(Destination d, OutputStream o, Logging l) throws I2PException, IOException {
        if (o == null) {return;}
        d.writeBytes(o);
        l.log("Public key saved.");
    }

    /**
     * <p>Resolve a destination from a name or Base64 string.
     *
     * @param name the destination as a local name, a base32 or base64 string, or a "file:" path
     * @param i2cpHost may be null
     * @param i2cpPort may be null
     * @param isSSL true to reach the router's I2CP proxy over TLS instead of plain TCP
     * @param user may be null
     * @param pw may be null
     * @return the destination, or null if the name is unknown, the file cannot be read, or the
     *         lookup fails
     * @throws DataFormatException if name is null or blank
     * @since 0.9.11
     */
    private static Destination destFromName(String name, String i2cpHost,
                                            String i2cpPort, boolean isSSL,
                                            String user, String pw) throws DataFormatException {

        if ((name == null) || (name.trim().length() <= 0)) throw new DataFormatException("Empty destination provided");

        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        Log log = ctx.logManager().getLog(I2PTunnel.class);

        if (name.startsWith("file:")) {
            Destination result = new Destination();
            byte[] content = null;
            try (FileInputStream in = new FileInputStream(name.substring("file:".length()))) {
                byte[] buf = new byte[1024];
                int read = DataHelper.read(in, buf);
                content = new byte[read];
                System.arraycopy(buf, 0, content, 0, read);
            } catch (IOException ioe) {
                if (log.shouldWarn())
                    log.warn("Reading destination file failed -> Returning no destination" +
                             "\n* File: " + name + Log.errorWords(ioe));
                return null;
            }
            try {
                result.fromByteArray(content);
                return result;
            } catch (RuntimeException ex) {
                if (log.shouldInfo())
                    log.info("File is not a binary destination - trying base64");
                try {
                    byte[] decoded = Base64.decode(new String(content, StandardCharsets.UTF_8));
                    result.fromByteArray(decoded);
                    return result;
                } catch (DataFormatException dfe) {
                    if (log.shouldWarn())
                        log.warn("File is not a base64 destination either -> Failing");
                    return null;
                }
            }
        } else {
            // ask naming service
            name = name.trim();
            NamingService inst = ctx.namingService();
            boolean b32 = name.length() == 60 && name.toLowerCase(Locale.US).endsWith(".b32.i2p");
            Destination d = null;
            if (ctx.isRouterContext() || !b32) {
                // Local lookup.
                // Even though we could do b32 outside router ctx here,
                // we do it below instead so we can set the host and port,
                // which we can't do with lookup()
                d = inst.lookup(name);
                if (d != null || ctx.isRouterContext() || name.length() >= 516)
                    return d;
            }
            // Outside router context only,
            // try simple session to ask the router.
            I2PClient client = new I2PSimpleClient();
            Properties opts = new Properties();
            if (i2cpHost != null)
                opts.put(I2PClient.PROP_TCP_HOST, i2cpHost);
            if (i2cpPort != null)
                opts.put(I2PClient.PROP_TCP_PORT, i2cpPort);
            opts.put(I2PClient.PROP_ENABLE_SSL, Boolean.toString(isSSL));
            if (user != null)
                opts.put(I2PClient.PROP_USER, user);
            if (pw != null)
                opts.put(I2PClient.PROP_PW, pw);
            I2PSession session = null;
            try {
                session = client.createSession(null, opts);
                session.connect();
                d = session.lookupDest(name);
            } catch (I2PSessionException ise) {
                if (log.shouldWarn())
                    log.warn(Log.packRow("Looking up destination through router failed" +
                                         " -> Returning none",
                                         "Destination: " + name,
                                         Log.errorSegment(ise)));
            } finally {
                if (session != null) {
                    try { session.destroySession(); } catch (I2PSessionException ise) { /* ignored */ }
                }
            }
            return d;
        }
    }

    /**
     * <p>Registers a listener for connection events.
     * <p>
     * The listener will be notified of router disconnection events.
     * </p>
     *
     * @param lsnr the listener to add; ignored if null
     */
    public void addConnectionEventListener(ConnectionEventListener lsnr) {
        if (lsnr == null) return;
        listeners.add(lsnr);
    }

    /**
     * <p>Unregisters a connection event listener.
     *
     * @param lsnr the listener to remove; ignored if null
     */
    public void removeConnectionEventListener(ConnectionEventListener lsnr) {
        if (lsnr == null) return;
        listeners.remove(lsnr);
    }

    /**
     * <p>Returns the log prefix naming the tunnel.
     *
     * @return the prefix with the tunnel id
     */
    private String getPrefix() { return "[" + _tunnelId + "]: "; }

    /**
     * <p>Gets the application context.
     *
     * @return the I2P application context
     */
    public I2PAppContext getContext() { return _context; }

    /**
     * <p>Called when the router disconnects unexpectedly.
     * <p>
     * This method notifies all registered ConnectionEventListeners
     * that the router connection has been lost.
     * </p>
     */
    void routerDisconnected() {
        _log.error(getPrefix() + "Router disconnected - firing notification events");
            for (ConnectionEventListener lsnr : listeners) {
                if (lsnr != null) lsnr.routerDisconnected();
            }
    }

    /**
     * <p>Callback routine to find out.
     */
    public interface ConnectionEventListener {
        /**
         * <p>Notified when the connection to the router is lost.
         */
        public void routerDisconnected();
    }
}
