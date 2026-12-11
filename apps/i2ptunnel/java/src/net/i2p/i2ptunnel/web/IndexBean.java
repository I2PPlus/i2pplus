package net.i2p.i2ptunnel.web;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2005 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.File;
import java.io.IOException;
import java.text.Collator;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;

import javax.servlet.http.HttpSession;

import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.app.ClientAppManager;
import net.i2p.app.Outproxy;
import net.i2p.crypto.Blinding;
import net.i2p.crypto.ChaCha20;
import net.i2p.data.Base64;
import net.i2p.data.Certificate;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKeyFile;
import net.i2p.data.SessionKey;
import net.i2p.i2ptunnel.I2PTunnelHTTPClientBase;
import net.i2p.i2ptunnel.TunnelController;
import net.i2p.i2ptunnel.TunnelControllerGroup;
import net.i2p.i2ptunnel.ui.GeneralHelper;
import net.i2p.i2ptunnel.ui.Messages;
import net.i2p.i2ptunnel.ui.TunnelConfig;
import net.i2p.util.Addresses;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.MigrationNotices;
import net.i2p.util.UIMessages;

/**
 * <p>Backend bean for I2P tunnel management web interface.
 * <p>Simple accessor for exposing tunnel info, but also an ugly form handler.</p>
 * <p>Warning - This class is not part of the i2ptunnel API,
 * it has been moved from the jar to the war.
 * Usage by classes outside of {@code i2ptunnel.war} is deprecated.</p>
 */
public class IndexBean {
    /** <p>App context, for properties, randomness and key generation. */
    protected final I2PAppContext _context;
    /** <p>Log for this bean. */
    protected final Log _log;
    /** <p>The configured tunnels, null if the group is not initialized. */
    protected final TunnelControllerGroup _group;
    /** <p>Reads tunnel properties, shared with subclasses. */
    protected final GeneralHelper _helper;
    /** <p>Fatal error message shown instead of the form. */
    private final String _fatalError;
    /** <p>Action requested by the form. */
    private String _action;
    /** <p>Tunnel number being edited. */
    private int _tunnel;
    /** <p>The current form nonce for this session. */
    private String _curNonce;
    /** <p>Message id to highlight on the page. */
    private int _msgID = -1;
    /** <p>The tunnel config being edited. */
    private final TunnelConfig _config;
    /** <p>True if tunnel removal was confirmed. */
    private boolean _removeConfirmed;

    /** <p>Certificate type to display. */
    private int _certType;
    /** <p>Certificate signer to display. */
    private String _certSigner;

    /** <p>Tunnel status: running. */
    public static final int RUNNING = GeneralHelper.RUNNING;
    /** <p>Tunnel status: starting. */
    public static final int STARTING = GeneralHelper.STARTING;
    /** <p>Tunnel status: not running. */
    public static final int NOT_RUNNING = GeneralHelper.NOT_RUNNING;
    /** <p>Tunnel status: standby. */
    public static final int STANDBY = GeneralHelper.STANDBY;
    /**
     * <p>
     * 3 wasn't enough for some browsers. They are reloading the page for some reason - maybe HEAD?
     *
     * @since 0.8.1
     */
    private static final int MAX_NONCES = 8;
    /**
     * <p>Store nonces in a static FIFO instead of in System Properties
     *
     * @since 0.8.1
     */
    private static final List<String> _nonces = new ArrayList<>(MAX_NONCES + 1);

    /**
     * <p>Session-bound nonce for CSRF protection, replaces static nonces
     *
     * @since 0.9.69
     */
    private static final String SESSION_NONCE = "__i2ptunnel.nonce.queue__";
    /** <p>Nonces kept per session. */
    private static final int SESSION_NONCE_QUEUE_SIZE = 10;

    /** <p>Form keys kept for the session. */
    private static final int MAX_FORM_KEYS = 100;
    /** <p>Form keys, keyed by a random per-form token echoed in the form. Insertion-order LinkedHashMap so eviction is genuinely FIFO — HashMap iteration order is unspecified. */
    private static final Map<String, SessionKey> _formKeys = new LinkedHashMap<>();
    /** <p>Messages shown on the page. */
    private static final UIMessages _messages = new UIMessages(100);
    /** <p>Messages with their timestamps. */
    private static final List<TimestampedMessage> _timestampedMessages = Collections.synchronizedList(new ArrayList<TimestampedMessage>(100));
    /** <p>Seen messages remembered to avoid repeats. */
    private static final int MAX_SEEN_MESSAGES = 500;
    /** <p>Texts of the messages already seen. */
    private static final Set<String> _seenMessages = new LinkedHashSet<>(MAX_SEEN_MESSAGES);
    /** <p>Config key for the console theme. */
    private static final String PROP_THEME_NAME = "routerconsole.theme";
    /** <p>Default console theme. */
    private static final String DEFAULT_THEME = "dark";
    /** <p>Config key enabling the Sora display font. */
    private static final String PROP_ENABLE_SORA_FONT = "routerconsole.displayFontSora";

    /**
     * <p>Create the IndexBean, initializing the tunnel controller group and helper.
     * Nonces are initialized for CSRF protection.
     */
    public IndexBean() {
        _context = I2PAppContext.getGlobalContext();
        _log = _context.logManager().getLog(IndexBean.class);
        TunnelControllerGroup tcg;
        String error;
        try {
            tcg = TunnelControllerGroup.getInstance();
            error = tcg == null ? "" : null;

        } catch (IllegalArgumentException iae) {
            tcg = null;
            error = iae.toString();
        }
        _group = tcg;
        _helper = new GeneralHelper(_context, _group);
        _fatalError = error;
        _tunnel = -1;
        _curNonce = "-1";
        addNonce();
        _config = new TunnelConfig();
    }

    /**
     * <p>Session for nonce storage.
     * @since 0.9.69
     */
    private HttpSession _session;

    /**
     * <p>Request method for P-R-G.
     * @since 0.9.69
     */
    private String _method;

    /**
     * <p>For session-bound nonce generation and validation.
     * @param session the HTTP session
     * @since 0.9.69
     */
    public void setSession(HttpSession session) { _session = session; }

    /**
     * <p>Store request method for P-R-G pattern.
     * @param method the request method
     * @since 0.9.69
     */
    public void storeMethod(String method) { _method = method; }

    /**
     * <p>Check if the tunnel group is initialized.
     *
     * @return true if initialized
     * @since 0.9.4
     */
    public boolean isInitialized() {return _group != null;}

    /**
     * <p>Get the next nonce from the queue.
     *
     * @return the next nonce
     */
    public static String getNextNonce() {
        synchronized (_nonces) {return _nonces.get(0);}
    }

    /**
     * <p>Set the current nonce.
     *
     * @param nonce the nonce to require of subsequent submissions; ignored if null or blank
     */
    public void setNonce(String nonce) {
        if ((nonce == null) || (nonce.trim().length() <= 0)) return;
        _curNonce = nonce;
    }

    /**
     * <p>Add a random nonce to the head of the queue
     *
     * @since 0.8.1
     */
    private void addNonce() {
        String nextNonce = Long.toString(_context.random().nextLong());
        synchronized (_nonces) {
            _nonces.add(0, nextNonce);
            int sz = _nonces.size();
            if (sz > MAX_NONCES) {_nonces.remove(sz - 1);}
        }
    }

    /**
     * <p>Whether we know this nonce.
     * @param nonce the nonce to check
     * @return true if the nonce is known
     * @since 0.8.1 public since 0.9.35
     */
    public static boolean haveNonce(String nonce) {
        synchronized (_nonces) {return _nonces.contains(nonce);}
    }

    /**
     * <p>Session-bound nonce generation - replaces static nonce when session available.
     *
     * @param session returns static nonce if null
     * @return a new nonce for each call
     * @since 0.9.69
     */
    @SuppressWarnings("unchecked")
    public static String getNextNonce(HttpSession session) {
        if (session == null) {
            return getNextNonce();
        }
        // add a prefix to distinguish from other nonces for debugging
        String rv = "HSM" + I2PAppContext.getGlobalContext().random().nextLong();
        synchronized(session) {
            LinkedList<String> nonces = (LinkedList<String>) session.getAttribute(SESSION_NONCE);
            if (nonces == null) {
                nonces = new LinkedList<>();
                session.setAttribute(SESSION_NONCE, nonces);
            }
            nonces.offer(rv);
            if (nonces.size() > SESSION_NONCE_QUEUE_SIZE)
                nonces.poll();
        }
        return rv;
    }

    /**
     * <p>Session-bound nonce validation.
     * @param nonce returns false if null
     * @param session returns static nonce check if null
     * @return true if valid
     * @since 0.9.69
     */
    @SuppressWarnings("unchecked")
    public static boolean haveNonce(String nonce, HttpSession session) {
        if (nonce == null) {
            return false;
        }
        if (session == null) {
            return haveNonce(nonce);
        }
        boolean rv;
        synchronized(session) {
            LinkedList<String> nonces = (LinkedList<String>) session.getAttribute(SESSION_NONCE);
            if (nonces != null) {
                rv = nonces.removeLastOccurrence(nonce);
            } else {
                rv = false;
            }
        }
        return rv;
    }

    /**
     * <p>Validate the current nonce from the session-bound queue.
     *
     * @return true if valid and removed from queue
     * @since 0.9.69
     */
    private boolean validateNonce() {
        return haveNonce(_curNonce, _session);
    }

    /**
     * <p>Set the action to process.
     *
     * @param action the action string
     */
    public void setAction(String action) {
        if ((action == null) || (action.trim().length() <= 0)) return;
        _action = action;
    }

    /**
     * <p>Set the tunnel number.
     *
     * @param tunnel the tunnel number to select, parsed as an integer; ignored if null or blank
     */
    public void setTunnel(String tunnel) {
        if ((tunnel == null) || (tunnel.trim().length() <= 0)) return;
        try {_tunnel = Integer.parseInt(tunnel);}
        catch (NumberFormatException nfe) {_tunnel = -1;}
    }

    /**
     * <p>Set the message ID for clearing messages.
     *
     * @param id the message ID
     * @since 0.9.33
     */
    public void setMsgid(String id) {
        if (id == null) return;
        try {_msgID = Integer.parseInt(id);}
        catch (NumberFormatException nfe) {_msgID = -1;}
    }

    /**
     * <p>Process the current action.
     *
     * @return non-null
     */
    private String processAction() {
        if ((_action == null) || (_action.trim().length() <= 0) || ("Cancel".equals(_action))) {return "";}
        if (_group == null) {return _t("Error - tunnels are not initialized yet");}

        // Enforce POST for P-R-G pattern, with backward compatibility fallback
        String nonceError = "• " + _t("Invalid form submission, probably because you used the 'back' or 'reload' button on your browser. Please resubmit.") +
                            ' ' + _t("If the problem persists, verify that you have cookies enabled in your browser.");
        boolean nonceValid;
        if ("POST".equals(_method)) {
            nonceValid = validateNonce();
        } else {
            // Backward compatibility: also accept GET but validate with session nonce
            nonceValid = haveNonce(_curNonce, _session);
        }
        if (!nonceValid)
            return nonceError;

        /* For any of these that call getMessage(msgs), we return "", as getMessage() will add them to the returned string. */
        if ("Stop all".equals(_action)) {stopAll();}
        else if ("Start all".equals(_action)) {startAll();}
        else if ("Restart all".equals(_action)) {restartAll();}
        else if ("Restart all clients".equals(_action)) {restartAllClients();}
        else if ("Restart all servers".equals(_action)) {restartAllServers();}
        else if ("Save changes".equals(_action)) {saveChanges();}
        else if ("Delete this tunnel".equals(_action)) {deleteTunnel();}
        else if ("Clear".equals(_action)) {_messages.clearThrough(_msgID);}
        else {
            if ("Reload configuration".equals(_action)) {return reloadConfig();}
            else if ("stop".equals(_action)) {return stop();}
            else if ("start".equals(_action)) {return start();}
            else if ("restart".equals(_action)) {return restart();}

            else if ("Modify".equals(_action)) {return modifyDestination();}
            else if ("Generate".equals(_action)) {return generateNewEncryptionKey();}
            else {return "Action " + _action + " unknown";}
        }
        return "";
    }

    /**
     * <p>Stop all tunnel controllers and queue the resulting messages for display.
     */
    private void stopAll() {
        List<String> msgs = _group.stopAllControllers();
        getMessages(msgs);
    }

    /**
     * <p>Start all tunnel controllers and queue the resulting messages for display.
     */
    private void startAll() {
        List<String> msgs = _group.startAllControllers();
        getMessages(msgs);
    }

    /**
     * <p>Restart all running tunnels only, stopped tunnels will remain stopped.
     *
     * @return empty string, or an error message if no services are configured
     * @since 0.9.67+
     */
    private String restartAll() {
        return restartTunnels(TunnelControllerGroup.RESTART_ALL,
                              _t("No services configured, cannot restart!"));
    }

    /**
     * <p>Restart the running tunnels in scope on one background thread.
     * <p>
     * The pass used to run on the request thread and slept a second between
     * stopping and starting each tunnel, so "Restart all" held the browser on a
     * spinner for a second per tunnel - twelve seconds for a dozen tunnels - and
     * the pending start of one tunnel could be overtaken by a stop or a delete
     * committed from another request during that second, which the start ignored.
     * The stops happen here, the delay and the starts happen on one thread, and
     * each start carries the generation its stop produced so a superseded start
     * is dropped. The progress strings go through the same message queue the
     * console polls, so the page still shows the pass going through the tunnels.
     *
     * @param scope which tunnels take part
     * @param noneMsg shown when there are no controllers at all
     * @return empty string, or an error message if no services are configured
     */
    private String restartTunnels(int scope, String noneMsg) {
        List<TunnelController> controllers = _group.getControllers();
        if (controllers == null) {return "✖ " + noneMsg;}
        List<TunnelController> selected = new ArrayList<>(controllers.size());
        for (TunnelController controller : controllers) {
            if (TunnelControllerGroup.isRestartable(controller, scope)) {selected.add(controller);}
        }
        if (!selected.isEmpty()) {
            new I2PAppThread(new Runnable() {
                public void run() { restartPass(selected, scope); }
            }, "Tunnel restart").start();
        }
        return "";
    }

    /**
     * <p>One restart pass: for each tunnel in the pass, stop it, wait for the
     * sockets to close, then start it again unless it has been taken down since.
     *
     * <p>One tunnel at a time. A stop drops every stream running over that
     * tunnel, so stopping the whole list before starting anything takes down
     * every live set of streams at once and rebuilds a dozen tunnels in
     * parallel; interleaved, at most one tunnel is ever down.
     *
     * @param controllers the tunnels in the pass, already narrowed to running
     *                    ones in scope
     * @param scope which kind of tunnel the pass covers, for the closing message
     */
    void restartPass(List<TunnelController> controllers, int scope) {
        int started = restartPass(controllers, TunnelController.RESTART_DELAY_MS,
                                  msg -> _timestampedMessages.add(new TimestampedMessage(msg)));
        if (started >= 1) {
            _timestampedMessages.add(new TimestampedMessage("✔ " + restartDoneMessage(scope, started)));
        }
    }

    /**
     * <p>The pass itself, with the delay and the message sink handed to it, so the
     * order the tunnels are touched in, and what counts as started, can be tested
     * without waiting a second per tunnel or reading the page's message list.
     *
     * @param controllers the tunnels in the pass, already narrowed to running
     *                    ones in scope
     * @param delayMs how long to wait after stopping a tunnel for its sockets to
     *                close before starting it again
     * @param sink where each line the operator sees goes
     * @return how many tunnels were handed a start, 0 if none of them was
     */
    int restartPass(List<TunnelController> controllers, long delayMs, Consumer<String> sink) {
        int started = 0;
        for (TunnelController controller : controllers) {
            String name = controller.getName();
            sink.accept("‣ " + _t("Stopping tunnel") + ": " + name + "...");
            try {
                controller.stopTunnel();
            } catch (RuntimeException e) {
                _log.error("Restarting the tunnel failed -> Could not stop it * Tunnel: " + name, e);
                sink.accept("✖ " + _t("Error restarting tunnel") + ": " + name);
            }
            long generation = controller.getLifecycleGeneration();
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            sink.accept("‣ " + _t("Starting tunnel") + ": " + name + "...");
            try {
                // Only a start that was actually handed off counts: a stale
                // generation or a tunnel that is no longer stopped starts nothing,
                // and the closing line must not claim it did.
                if (controller.startTunnelBackground(generation))
                    started++;
            } catch (RuntimeException e) {
                _log.error("Restarting the tunnel failed -> Could not start it * Tunnel: " + name, e);
                sink.accept("✖ " + _t("Error restarting tunnel") + ": " + name);
            }
        }
        return started;
    }

    /**
     * <p>The message a restart pass ends with.
     *
     * @param scope which kind of tunnel the pass covered
     * @param started how many tunnels the pass handed off a start for
     * @return the message text, without the leading mark
     */
    private String restartDoneMessage(int scope, int started) {
        switch (scope) {
            case TunnelControllerGroup.RESTART_CLIENTS: return _t("Restarted all running client tunnels");
            case TunnelControllerGroup.RESTART_SERVERS: return ngettext("Restarted {0} running server tunnel",
                                                                        "Restarted {0} running server tunnels",
                                                                        started);
            default: return _t("Restarted all running tunnels");
        }
    }

    /**
     * <p>Restart all running client tunnels only, stopped tunnels will remain stopped.
     *
     * @return empty string, or an error message if no clients are configured
     * @since 0.9.67+
     */
    private String restartAllClients() {
        return restartTunnels(TunnelControllerGroup.RESTART_CLIENTS,
                              _t("No clients configured, cannot restart!"));
    }

    /**
     * <p>Restart all running server tunnels only, stopped tunnels will remain stopped.
     *
     * @return empty string, or an error message if no servers are configured
     * @since 0.9.67+
     */
    private String restartAllServers() {
        return restartTunnels(TunnelControllerGroup.RESTART_SERVERS,
                              _t("No servers configured, cannot restart!"));
    }

    /**
     * <p>Reload the controller configuration from disk for all tunnels.
     *
     * @return a translated, check-marked confirmation for the message queue
     */
    private String reloadConfig() {
        _group.reloadControllers();
        return "✔ " + _t("Configuration reloaded for all tunnels");
    }

    /**
     * <p>Start the selected tunnel.
     *
     * @return empty string on success, error message on failure
     */
    private String start() {
        if (_tunnel < 0) {return "✖ " + _t("Error: Invalid tunnel");}
        List<TunnelController> controllers = _group.getControllers();
        if (_tunnel >= controllers.size()) {return "✖ " + _t("Error: Invalid tunnel");}

        TunnelController controller = controllers.get(_tunnel);
        controller.startTunnelBackground();
        String msg =  "✔ " + _t("Started tunnel") + ": " + getTunnelName(_tunnel);
        _timestampedMessages.add(new TimestampedMessage(msg));
        return "";
    }

    /**
     * <p>Stop the selected tunnel.
     *
     * @return empty string on success, error message on failure
     */
    private String stop() {
        if (_tunnel < 0) {return "✖ " + _t("Error: Invalid tunnel");}
        List<TunnelController> controllers = _group.getControllers();
        if (controllers == null || _tunnel >= controllers.size()) {return "✖ " + _t("Error: Invalid tunnel");}

        TunnelController controller = controllers.get(_tunnel);
        controller.stopTunnel();
        String msg = "✔ " + _t("Stopped tunnel") + ": " + getTunnelName(_tunnel);
        _timestampedMessages.add(new TimestampedMessage(msg));
        return "";
    }

    /**
     * <p>Restart the selected tunnel (stop then start).
     * <p>
     * The start is queued on a background thread rather than run inline, so the
     * request is not held for the tunnel's stop plus the whole blocking tunnel
     * build - up to ten seconds and more for a tunnel that is struggling to
     * come up. The queued start carries the generation this stop produced, so a
     * stop, edit or delete committed while it waits cancels it.
     *
     * @return empty string on success, error message on failure
     */
    private String restart() {
        if (_tunnel < 0) {return "✖ " + _t("Error: Invalid tunnel");}
        List<TunnelController> controllers = _group.getControllers();
        if (_tunnel >= controllers.size()) {return "✖ " + _t("Error: Invalid tunnel");}

        TunnelController controller = controllers.get(_tunnel);
        String msg = "‣ " + _t("Restarting tunnel") + ": " + getTunnelName(_tunnel) + "...";
        _timestampedMessages.add(new TimestampedMessage(msg));
        controller.suppressLog();
        controller.stopTunnel();
        final long generation = controller.getLifecycleGeneration();
        new I2PAppThread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(TunnelController.RESTART_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                controller.startTunnelBackground(generation);
                controller.restoreLog();
            }
        }, "Tunnel restart").start();
        return "";
    }

    /**
     * <p>Only call this ONCE! Or you will get duplicate tunnels on save.
     */
    private void saveChanges() {
        getMessages(_helper.saveTunnel(_tunnel, _config));
    }

    /**
     * <p>Stop the tunnel, delete from config,
     * rename the private key file if in the default directory.
     */
    private void deleteTunnel() {
        if (!_removeConfirmed) {return;}
        getMessages(_helper.deleteTunnel(_tunnel, _config.getPrivKeyFile()));
    }

    /**
     * <p>A message with an associated timestamp for display in the web UI.
     * Used to show ordered status updates with time information.
     */
    private static class TimestampedMessage {
        /** <p>Per-thread formatter for the message timestamps. */
        private static final ThreadLocal<DateFormat> _FORMAT = new ThreadLocal<DateFormat>() {
            @Override
            protected DateFormat initialValue() {
                return new SimpleDateFormat("dd/MM HH:mm:ss", Locale.US);
            }
        };
        /** <p>When the message was created. */
        final long timestamp;
        /** <p>The message text. */
        final String message;

        /**
         * <p>Create a timestamped message with the current time.
         *
         * @param message the message text to timestamp
         */
        public TimestampedMessage(String message) {
            this.message = message;
            this.timestamp = I2PAppContext.getGlobalContext().clock().now();
        }

        /**
         * <p>Format the timestamp as "dd/MM HH:mm:ss".
         *
         * @return the formatted timestamp string
         */
        public String getFormattedTimestamp() {
            return _FORMAT.get().format(new Date(timestamp));
        }
    }

    /**
     * <p>Executes any action requested (start/stop/etc) and dump out the messages.
     * Only call this ONCE! Or you will get duplicate tunnels on save.
     *
     * @return HTML escaped or "" if empty
     */
    public String getMessages() {
        if (_group == null) {return _fatalError;}

        StringBuilder buf = new StringBuilder(512);

        if (_action != null) {
            try {
                String result = processAction();
                if (!result.isEmpty()) {addUniqueMessage(result);}
            } catch (RuntimeException e) {
                _log.log(Log.CRIT, "Error processing " + _action, e);
                String msg = "✖ Error: " + e.toString();
                addUniqueMessage(msg);
            }
        }

        // A sigtype change rewrites the destination; deferred from the setter
        // so it runs after every form field is bound, not against a half-
        // updated config.
        if (_sigTypeChanged) {
            _sigTypeChanged = false;
            try {
                String result = modifyDestination();
                if (!result.isEmpty()) {addUniqueMessage(result);}
            } catch (RuntimeException e) {
                _log.log(Log.CRIT, "Error rewriting destination after sigtype change", e);
                String msg = "✖ Error: " + e.toString();
                addUniqueMessage(msg);
            }
        }

        List<UIMessages.Message> oldMessages = _messages.getMessages();
        if (!oldMessages.isEmpty()) {
            for (UIMessages.Message msg : oldMessages) {addUniqueMessage(msg.message);}
            _messages.clearThrough(_msgID); // Prevent duplication
        }

        List<String> groupMessages = _group.clearAllMessages();
        if (groupMessages != null && !groupMessages.isEmpty()) {
            for (String msg : groupMessages) {addUniqueMessage(msg);}
        }

        // One-time notices from the startup pass that reorganized the data
        // directory. It runs in the router, which cannot reach this page, so it
        // queues the lines in the core and this page drains them.
        for (String msg : MigrationNotices.drain()) {addUniqueMessage(msg);}

        // One monitor across copy-sort-trim-writeback: two concurrent console
        // renders interleaving clear()+addAll() would duplicate every message.
        synchronized (_timestampedMessages) {
            List<TimestampedMessage> stored = new ArrayList<>(_timestampedMessages);
            stored.sort((a, b) -> Long.compare(b.timestamp, a.timestamp));

            while (stored.size() > 100) {stored.remove(stored.size() - 1);}

            Set<String> addedMessages = new HashSet<>();
            for (TimestampedMessage tm : stored) {
                // Combine the message and the formatted timestamp to create a unique key
                String messageKey = tm.message + "|" + tm.getFormattedTimestamp();

                if (!addedMessages.contains(messageKey)) {
                    addedMessages.add(messageKey);
                    String escapedMessage = DataHelper.escapeHTML(tm.message.replace("->", "➜"));
                    String formattedMessage = "• " + tm.getFormattedTimestamp() + ' ' + escapedMessage;
                    String li = (tm.message.contains("Error") || tm.message.contains("✖") ? "<li class=error>" :
                                 tm.message.contains("Warn") || tm.message.contains("▲") ? "<li class=warn>" : "<li>");
                    buf.append(li).append(formattedMessage).append("</li>\n");
                }
            }

            _timestampedMessages.clear();
            _timestampedMessages.addAll(stored);
        }

        return buf.toString();
    }

    /**
     * <p>Add a message to the timestamped message list if it has not been seen before.
     * Maintains a bounded set of seen messages and removes oldest entries when full.
     *
     * @param message status line to display, skipped if already shown above
     * @since 0.9.67+
     */
    private void addUniqueMessage(String message) {
        synchronized (_seenMessages) {
            // Clean up old messages if we're approaching the limit
            if (_seenMessages.size() >= MAX_SEEN_MESSAGES) {
                // Remove half of the oldest entries
                Iterator<String> it = _seenMessages.iterator();
                int toRemove = _seenMessages.size() / 2;
                for (int i = 0; i < toRemove && it.hasNext(); i++) {
                    it.next();
                    it.remove();
                }
            }
            if (!_seenMessages.contains(message)) {
                _seenMessages.add(message);
                _timestampedMessages.add(new TimestampedMessage(message));
            }
        }
    }

    /**
     * <p>The last stored message ID.
     *
     * @return the last message ID
     * @since 0.9.33
     */
    public int getLastMessageID() {return _messages.getLastMessageID();}


    /**
     * <p>Get the theme path.
     *
     * @return the theme path
     */
    public String getTheme() {
        String theme = _context.getProperty(PROP_THEME_NAME, DEFAULT_THEME);
        return "/themes/console/" + theme + "/";
    }

    /**
     * <p>Get the theme name.
     *
     * @return the configured theme, never null
     * @since 0.9.67+
     */
    public String getThemeName() {
        String theme = _context.getProperty(PROP_THEME_NAME, DEFAULT_THEME);
        return theme;
    }

    /**
     * <p>Check if the Sora font is enabled.
     *
     * @return true if Sora font is enabled
     * @since 0.9.59+
     */
    public boolean useSoraFont() {
        return _context.getBooleanProperty(PROP_ENABLE_SORA_FONT);
    }

    /**
     * <p>Get the number of tunnels.
     *
     * @return the tunnel count
     */
    public int getTunnelCount() {
        if (_group == null) return 0;
        return _group.getControllers().size();
    }

    /**
     * <p>Return tunnel numbers of clients or servers only, sorted by tunnel name.
     * @param isClient true for clients, false for servers
     * @return non-null, may be empty
     * @since 0.9.57
     */
    public List<Integer> getControllerNumbers(boolean isClient) {
        if (_group == null) {return Collections.emptyList();}
        List<TunnelController> all = _group.getControllers();
        List<Integer> rv = new ArrayList<>(all.size());
        for (int i = 0; i < all.size(); i++) {
            TunnelController tc = all.get(i);
            if (tc.isClient() == isClient) {rv.add(Integer.valueOf(i));}
        }
        if (rv.size() > 1) {Collections.sort(rv, new TCComparator());}
        return rv;
    }

    /**
     * <p>Sort tunnel numbers by the name of the tunnel.
     * @since 0.9.57
     */
    private class TCComparator implements Comparator<Integer> {
         /** <p>Orders tunnel controllers for display. */
         private TCComparator() {}
         /** <p>Collator comparing the tunnel names. */
         private final Collator _comp = Collator.getInstance();
         /**
          * <p>Compare two tunnel numbers by tunnel name, then by number.
          */
         @Override
         public int compare(Integer l, Integer r) {
             int rv = _comp.compare(getTunnelName(l), getTunnelName(r));
             if (rv != 0) {return rv;}
             return l.compareTo(r);
        }
    }

    /**
     * <p>Is it a client or server in the UI and I2P side?
     * Note that a streamr client is a UI and I2P client but a server on the localhost side.
     * Note that a streamr server is a UI and I2P server but a client on the localhost side.
     *
     * @param tunnelNum the tunnel number
     * @return true if it is a client
     */
    public boolean isClient(int tunnelNum) {
        TunnelController cur = getController(tunnelNum);
        if (cur == null) return false;
        return cur.isClient();
    }

    /**
     * <p>Is it a client or server in the UI and I2P side?
     * Note that a streamr client is a UI and I2P client but a server on the localhost side.
     * Note that a streamr server is a UI and I2P server but a client on the localhost side.
     *
     * @param type the tunnel type
     * @return true if it is a client
     */
    public static boolean isClient(String type) {
        return TunnelController.isClient(type);
    }

    /**
     * <p>Check if the tunnel is a shared client.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return true if shared client
     * @since 0.9.46 moved from subclass
     */
    public boolean isSharedClient(int tunnel) {
        return _helper.isSharedClient(tunnel);
    }

    /**
     * <p>Get the tunnel name.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the name as configured, never null
     */
    public String getTunnelName(int tunnel) {
        String name = _helper.getTunnelName(tunnel);
        if (name != null && !name.isEmpty()) {return DataHelper.escapeHTML(name);}
        else {return _t("New Tunnel");}
    }

    /**
     * <p>No validation.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the client port
     */
    public String getClientPort(int tunnel) {
        int port = _helper.getClientPort(tunnel);
        return port > 0 ? Integer.toString(port) : "";
    }

    /**
     * <p>Returns error message if blank or invalid.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the client port or error message
     * @since 0.9.3
     */
    public String getClientPort2(int tunnel) {
        TunnelController tun = getController(tunnel);
        if (tun != null && tun.getListenPort() != null) {
            String port = tun.getListenPort();
            if (port.isEmpty()) {return "<span class=ink_warn>" + _t("Port not set") + "</span>";}
            int iport = Addresses.getPort(port);
            if (iport == 0) {return "<span class=ink_warn>" + _t("Invalid port") + ' ' + port + "</span>";}
            if (iport < 1024) {
                return "<span class=ink_warn title=\"" + _t("Warning - ports less than 1024 are not recommended") +
                       "\">" + port + "</span>";
            }
            // dup check, O(n**2)
            List<TunnelController> controllers = _group.getControllers();
            String ifc = tun.getListenOnInterface();
            for (int i = 0; i < controllers.size(); i++) {
                if (i == tunnel) {continue;}
                TunnelController tc = controllers.get(i);
                if (port.equals(tc.getListenPort())) {
                    String ifc2 = tc.getListenOnInterface();
                    if (DataHelper.eq(ifc, ifc2) ||
                        "0.0.0.0".equals(ifc) ||
                        "0.0.0.0".equals(ifc2) ||
                        "0:0:0:0:0:0:0:0".equals(ifc) ||
                        "0:0:0:0:0:0:0:0".equals(ifc2)) {
                        return "<span class=ink_warn>" + _t("Warning - duplicate port") + ": " + port + "</span>";
                    }
                }
            }
            return port;
        }
        return "<span class=ink_warn>" + _t("Port not set") + "</span>";
    }

    /**
     * <p>Get the tunnel type.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the type of the running tunnel, or the config value if not running
     */
    public String getTunnelType(int tunnel) {
        TunnelController tun = getController(tunnel);
        if (tun != null) {return getTypeName(tun.getType());}
        else {return "";}
    }

    /**
     * <p>Get the display name for an internal type.
     *
     * @param internalType the internal type
     * @return the display name
     */
    public String getTypeName(String internalType) {
        if (TunnelController.TYPE_STD_CLIENT.equals(internalType)) {return _t("Standard client").replace(" client", "");}
        else if (TunnelController.TYPE_HTTP_CLIENT.equals(internalType)) {return _t("HTTP/HTTPS client").replace(" client", "");}
        else if (TunnelController.TYPE_IRC_CLIENT.equals(internalType)) {return _t("IRC client").replace(" client", "");}
        else if (TunnelController.TYPE_STD_SERVER.equals(internalType)) {return _t("Standard server").replace(" server", "");}
        else if (TunnelController.TYPE_HTTP_SERVER.equals(internalType)) {return _t("HTTP server").replace(" server", "");}
        else if (TunnelController.TYPE_SOCKS.equals(internalType)) {return _t("SOCKS 4/4a/5 proxy").replace(" proxy", "");}
        else if (TunnelController.TYPE_SOCKS_IRC.equals(internalType)) {return _t("SOCKS IRC proxy").replace(" proxy", "");}
        else if (TunnelController.TYPE_CONNECT.equals(internalType)) {return _t("CONNECT/SSL/HTTPS proxy").replace(" proxy", "");}
        else if (TunnelController.TYPE_IRC_SERVER.equals(internalType)) {return _t("IRC server").replace(" server", "");}
        else if (TunnelController.TYPE_STREAMR_CLIENT.equals(internalType)) {return _t("Streamr client") .replace(" client", "");}
        else if (TunnelController.TYPE_STREAMR_SERVER.equals(internalType)) {return _t("Streamr server").replace(" server", "");}
        else if (TunnelController.TYPE_HTTP_BIDIR_SERVER.equals(internalType)) {return _t("HTTP bidir").replace("bidir", "bidirectional");}
        else {return internalType;}
    }

    /**
     * <p>The internal type string for the specified tunnel.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the internal type
     */
    public String getInternalType(int tunnel) {return _helper.getTunnelType(tunnel);}
    /**
     * <p>The interface the specified client tunnel is configured to listen on.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the client interface
     */
    public String getClientInterface(int tunnel) {return _helper.getClientInterface(tunnel);}
    /**
     * <p>The current status of the specified tunnel.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the tunnel status
     */
    public int getTunnelStatus(int tunnel) {return _helper.getTunnelStatus(tunnel);}
    /**
     * <p>The remaining startup delay for the specified tunnel.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the remaining startup delay
     */
    public int getRemainingStartupDelay(int tunnel) {return _helper.getRemainingStartupDelay(tunnel);}
    /**
     * <p>The description for the specified tunnel, HTML-escaped.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the tunnel description
     */
    public String getTunnelDescription(int tunnel) {return DataHelper.escapeHTML(_helper.getTunnelDescription(tunnel));}

    /**
     * <p>Get the shared client for a tunnel.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the shared client
     */
    public String getSharedClient(int tunnel) {
        TunnelController tun = getController(tunnel);
        if (tun != null) {return tun.getSharedClient();}
        else {return "";}
    }

    /**
     * <p>The destination Base64 for the specified client tunnel.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the client destination
     */
    public String getClientDestination(int tunnel) {return _helper.getClientDestination(tunnel);}

    /**
     * <p>Call this to see if it is ok to linkify {@link #getServerTarget}.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return true if the server target link is valid
     * @since 0.8.3
     */
    public boolean isServerTargetLinkValid(int tunnel) {
        TunnelController tun = getController(tunnel);
        return tun != null &&
               (TunnelController.TYPE_HTTP_SERVER.equals(tun.getType()) ||
                TunnelController.TYPE_IRC_SERVER.equals(tun.getType())) &&
               tun.getTargetHost() != null && tun.getTargetPort() != null;
    }

    /**
     * <p>Is this an IRC server? Call to establish if we should provide irc://
     * link on index page.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return true if it is a valid IRC server
     * @since 0.9.67+
     */
    public boolean isValidIRCServer(int tunnel) {
        TunnelController tun = getController(tunnel);
        return tun != null && tun.getTargetHost() != null && tun.getTargetPort() != null &&
                      TunnelController.TYPE_IRC_SERVER.equals(tun.getType());
    }

    /**
     * <p>Is this a server tunnel?
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return true if it is a server
     * @since 0.9.67+
     */
    public boolean isServer(int tunnel) {
        TunnelController tun = getController(tunnel);
        return tun != null &&
            (TunnelController.TYPE_HTTP_SERVER.equals(tun.getType()) ||
            TunnelController.TYPE_HTTP_BIDIR_SERVER.equals(tun.getType()) ||
            TunnelController.TYPE_IRC_SERVER.equals(tun.getType()) ||
            TunnelController.TYPE_STD_SERVER.equals(tun.getType()) ||
            TunnelController.TYPE_STREAMR_SERVER.equals(tun.getType()));
    }

    /**
     * <p>Get the server target.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return valid host:port only if {@link #isServerTargetLinkValid} is true
     */
    public String getServerTarget(int tunnel) {
        TunnelController tun = getController(tunnel);
        if (tun != null) {
            String host;
            if ("streamrserver".equals(tun.getType())) {host = tun.getListenOnInterface();}
            else {host = tun.getTargetHost();}
            String port = tun.getTargetPort();
            if (host == null || host.isEmpty()) {host = "<span class=ink_warn>" + _t("Host not set") + "</span>";}
            else if (Addresses.getIP(host) == null) {host = "<span class=ink_warn>" + _t("Invalid address") + ' ' + host + "</span>";}
            else if (host.indexOf(':') >= 0) {host = '[' + host + ']';}
            if (port == null || port.isEmpty()) {port = "<span class=ink_warn>" + _t("Port not set") + "</span>";}
            else if (Addresses.getPort(port) == 0) {port = "<span class=ink_warn>" + _t("Invalid port") + ' ' + port + "</span>";}
            return host + ':' + port;
        } else {return "";}
    }

    /**
     * <p>Works even if tunnel is not running.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return Destination or null
     * @since 0.9.17
     */
    protected Destination getDestination(int tunnel) {return _helper.getDestination(tunnel);}

    /**
     * <p>Works even if tunnel is not running.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return Base64 or ""
     */
    public String getDestinationBase64(int tunnel) {
        Destination d = getDestination(tunnel);
        if (d != null) {return d.toBase64();}
        return "";
    }

    /**
     * <p>Works even if tunnel is not running.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return "{52 chars}.b32.i2p" or ""
     */
    public String getDestHashBase32(int tunnel) {
        Destination d = getDestination(tunnel);
        if (d != null) {return d.toBase32();}
        return "";
    }

    /**
     * <p>Works even if tunnel is not running.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return "{56 chars}.b32.i2p" or "" if not blinded
     * @since 0.9.40
     */
    public String getEncryptedBase32(int tunnel) {
        Destination d = getDestination(tunnel);
        if (d != null) {
            int mode = _helper.getEncryptMode(tunnel);
            if (mode > 1 && mode < 10) {
                try {
                    String secret = _helper.getBlindedPassword(tunnel);
                    boolean requireSecret = secret != null && !secret.isEmpty() &&
                                            (mode == 3 || mode == 5 || mode == 7 || mode == 9);
                    boolean requireAuth = mode >= 4 && mode <= 9;
                    return Blinding.encode(d.getSigningPublicKey(), requireSecret, requireAuth);
                } catch (RuntimeException re) { /* ignored */ }
            }
        }
        return "";
    }

    /**
     * <p>Works even if tunnel is not running.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return Destination or null
     * @since 0.9.30
     */
    protected Destination getAltDestination(int tunnel) {return _helper.getAltDestination(tunnel);}

    /**
     * <p>Works even if tunnel is not running.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return Base64 or ""
     * @since 0.9.30
     */
    public String getAltDestinationBase64(int tunnel) {
        Destination d = getAltDestination(tunnel);
        if (d != null) {return d.toBase64();}
        return "";
    }

    /**
     * <p>Works even if tunnel is not running.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return "{52 chars}.b32.i2p" or ""
     * @since 0.9.30
     */
    public String getAltDestHashBase32(int tunnel) {
        Destination d = getAltDestination(tunnel);
        if (d != null) {return d.toBase32();}
        return "";
    }

    /**
     * <p>Works even if tunnel is not running.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return true if offline keys
     * @since 0.9.40
     */
    public boolean getIsOfflineKeys(int tunnel) {return _helper.isOfflineKeys(tunnel);}

    /**
     * <p>For index.jsp.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return true if the plugin is enabled, installed, and running
     * @since 0.9.11
     */
    public boolean getIsUsingOutproxyPlugin(int tunnel) {
        TunnelController tun = getController(tunnel);
        if (tun != null && TunnelController.TYPE_HTTP_CLIENT.equals(tun.getType())) {
            Properties opts = tun.getClientOptionProps();
            if (Boolean.parseBoolean(opts.getProperty(I2PTunnelHTTPClientBase.PROP_USE_OUTPROXY_PLUGIN, "true"))) {
                ClientAppManager mgr = _context.clientAppManager();
                if (mgr != null) {return mgr.getRegisteredApp(Outproxy.NAME) != null;}
            }
        }
        return false;
    }

    /**
     * <p>Get the spoofed host for a tunnel.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return the spoofed host
     * @since 0.9.32 moved from {@link EditBean}
     */
    public String getSpoofedHost(int tunnel) {return DataHelper.escapeHTML(_helper.getSpoofedHost(tunnel));}


    /**
     * <p>What type of tunnel (httpclient, ircclient, client, or server).
     * This is required when adding a new tunnel.
     *
     * @param type the tunnel type
     */
    public void setType(String type) {_config.setType(type);}

    /**
     * <p>The tunnel type.
     *
     * @return the configured type, e.g. HTTP or IRC
     */
    String getType() { return _config.getType(); }

    /**
     * <p>Short name of the tunnel.
     * @param name the tunnel name
     */
    public void setNofilter_name(String name) {_config.setName(name);}

    /**
     * <p>One line host description.
     * @param description the tunnel description
     */
    public void setNofilter_description(String description) {_config.setDescription(description);}

    /**
     * <p>I2CP host the router is on, ignored when in router context.
     * @param host the client host
     */
    public void setClientHost(String host) {_config.setClientHost(host);}

    /**
     * <p>I2CP port the router is on, ignored when in router context.
     * @param port the client port
     */
    public void setClientport(String port) {_config.setClientPort(port);}

    /**
     * <p>How many hops to use for inbound tunnels
     * In or both in/out.
     *
     * @param tunnelDepth the tunnel depth
     */
    public void setTunnelDepth(String tunnelDepth) {
        if (tunnelDepth != null) {
            try {_config.setTunnelDepth(Integer.parseInt(tunnelDepth.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /**
     * <p>How many parallel inbound tunnels to use
     * In or both in/out.
     *
     * @param tunnelQuantity the tunnel quantity
     */
    public void setTunnelQuantity(String tunnelQuantity) {
        if (tunnelQuantity != null) {
            try {_config.setTunnelQuantity(Integer.parseInt(tunnelQuantity.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How much randomisation to apply to the depth of tunnels
     * In or both in/out.
     * @param tunnelVariance the tunnel variance
     */
    public void setTunnelVariance(String tunnelVariance) {
        if (tunnelVariance != null) {
            try {_config.setTunnelVariance(Integer.parseInt(tunnelVariance.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How many tunnels to hold in reserve to guard against failures
     * In or both in/out.
     * @param tunnelBackupQuantity the backup quantity
     */
    public void setTunnelBackupQuantity(String tunnelBackupQuantity) {
        if (tunnelBackupQuantity != null) {
            try {_config.setTunnelBackupQuantity(Integer.parseInt(tunnelBackupQuantity.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How many hops to use for outbound tunnels.
     * @param tunnelDepth the outbound tunnel depth
     * @since 0.9.33
     */
    public void setTunnelDepthOut(String tunnelDepth) {
        if (tunnelDepth != null) {
            try {_config.setTunnelDepthOut(Integer.parseInt(tunnelDepth.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How many parallel outbound tunnels to use.
     * @param tunnelQuantity the outbound tunnel quantity
     * @since 0.9.33
     */
    public void setTunnelQuantityOut(String tunnelQuantity) {
        if (tunnelQuantity != null) {
            try {_config.setTunnelQuantityOut(Integer.parseInt(tunnelQuantity.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How much randomisation to apply to the depth of outbound tunnels.
     * @param tunnelVariance the outbound tunnel variance
     * @since 0.9.33
     */
    public void setTunnelVarianceOut(String tunnelVariance) {
        if (tunnelVariance != null) {
            try {_config.setTunnelVarianceOut(Integer.parseInt(tunnelVariance.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How many outbound tunnels to hold in reserve to guard against failures.
     * @param tunnelBackupQuantity the outbound backup quantity
     * @since 0.9.33
     */
    public void setTunnelBackupQuantityOut(String tunnelBackupQuantity) {
        if (tunnelBackupQuantity != null) {
            try {_config.setTunnelBackupQuantityOut(Integer.parseInt(tunnelBackupQuantity.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /**
     * <p>What I2P session overrides should be used.
     * @param customOptions the custom options
     */
    public void setNofilter_customOptions(String customOptions) {
        _config.setCustomOptions(customOptions);
    }
    /**
     * <p>What HTTP outproxies should be used (httpclient specific).
     * @param proxyList the proxy list
     */
    public void setProxyList(String proxyList) {
        _config.setProxyList(proxyList);
    }
    /**
     * <p>What port should this client/httpclient/ircclient listen on.
     * @param port the port number
     */
    public void setPort(String port) {
        if (port != null) {
            try {_config.setPort(Integer.parseInt(port.trim()));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }
    /**
     * <p>What interface should this client/httpclient/ircclient listen on.
     *
     * @param reachableBy the reachable interface
     */
    public void setReachableBy(String reachableBy) {
        _config.setReachableBy(reachableBy);
    }
    /**
     * <p>What peer does this client tunnel point at.
     * @param dest the target destination
     */
    public void setTargetDestination(String dest) {
        _config.setTargetDestination(dest);
    }
    /**
     * <p>What host does this server tunnel point at.
     * @param host the target host
     */
    public void setTargetHost(String host) {
        _config.setTargetHost(host);
    }
    /**
     * <p>What port does this server tunnel point at.
     * @param port the target port
     */
    public void setTargetPort(String port) {
        if (port != null) {
            try {_config.setTargetPort(Integer.parseInt(port.trim()));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }
    /**
     * <p>What host does this http server tunnel spoof.
     * @param host the spoofed host
     */
    public void setSpoofedHost(String host) {
        _config.setSpoofedHost(host);
    }

    /** <p>What filename is this server tunnel's private keys stored in.
     * @param file relative filename for the destination keys, or null to clear
     */
    public void setPrivKeyFile(String file) {
        _config.setPrivKeyFile(file);
    }

    /**
     * <p>What filename is this server tunnel's alternate private keys stored in.
     * @param file key file path used only if the primary one is unusable
     * @since 0.9.30
     */
    public void setAltPrivKeyFile(String file) {
        _config.setAltPrivKeyFile(file);
    }

    /**
     * <p>If called with any value (and the form submitted with action=Remove),
     * we really do want to stop and remove the tunnel.
     *
     * @param val any value confirms removal
     */
    public void setRemoveConfirm(String val) {
        _removeConfirmed = true;
    }
    /**
     * <p>If called with any value, we want this tunnel to start whenever it is
     * loaded (aka right now and whenever the router is started up).
     * @param val any value triggers startup on load
     */
    public void setStartOnLoad(String val) {
        _config.setStartOnLoad(true);
    }

    /**
     * <p>Share the private key with other client tunnels.
     * @param val any value triggers shared private key mode
     */
    public void setShared(String val) {
        _config.setShared(true);
    }

    /**
     * <p>Share the private key with other client tunnels.
     * @param val true to share the private key with other client tunnels
     */
    public void setShared(boolean val) {
        _config.setShared(val);
    }

    /**
     * <p>The minimum startup delay in seconds for server tunnels.
     * @param val the minimum startup delay in seconds for server tunnels
     * @since 0.9.68+
     */
    public void setStartupDelayMin(String val) {
        if (val != null) {
            try {
                _config.setStartupDelayMin(Integer.parseInt(val.trim()));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /**
     * <p>The maximum startup delay in seconds for server tunnels.
     * @param val the maximum startup delay in seconds for server tunnels
     * @since 0.9.68+
     */
    public void setStartupDelayMax(String val) {
        if (val != null) {
            try {
                _config.setStartupDelayMax(Integer.parseInt(val.trim()));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /**
     * <p>The minimum shutdown delay in seconds for server tunnels.
     * @param val the minimum shutdown delay in seconds for server tunnels
     * @since 0.9.68+
     */
    public void setShutdownDelayMin(String val) {
        if (val != null) {
            try {
                _config.setShutdownDelayMin(Integer.parseInt(val.trim()));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /**
     * <p>The maximum shutdown delay in seconds for server tunnels.
     * @param val the maximum shutdown delay in seconds for server tunnels
     * @since 0.9.68+
     */
    public void setShutdownDelayMax(String val) {
        if (val != null) {
            try {
                _config.setShutdownDelayMax(Integer.parseInt(val.trim()));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Delay the connection to the target until the first client connects.
     * @param val any value enables connect delay
     */
    public void setConnectDelay(String val) {
        _config.setConnectDelay(true);
    }

    /** <p>Set the streaming profile.
     * @param profile profile name; only "interactive" changes behavior
     */
    public void setProfile(String profile) {
        _config.setProfile(profile);
    }

    /** <p>Reduce the number of connections when idle.
     * @param val any value enables reduce on idle
     */
    public void setReduce(String val) {
        _config.setReduce(true);
    }

    /** <p>Close connections when idle.
     * @param val any value enables close on idle
     */
    public void setClose(String val) {
        _config.setClose(true);
    }

    /** <p>Encrypt the lease set.
     * @param val any value enables lease set encryption
     */
    public void setEncrypt(String val) {
        _config.setEncrypt(true);
    }

    /**
     * <p>Set the LeaseSet encryption mode.
     *
     * @param val the encryption mode value
     * @since 0.9.40
     */
    public void setEncryptMode(String val) {
        if (val != null) {
            try {_config.setEncryptMode(Integer.parseInt(val.trim()));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /**
     * <p>Set the blinded password for hidden encrypted LeaseSets.
     *
     * @param s the blinded password
     * @since 0.9.40
     */
    public void setNofilter_blindedPassword(String s) {
        _config.setBlindedPassword(s);
    }

    /**
     * <p>Set client names for access control (multiple entries in form).
     *
     * @param s the client names
     * @since 0.9.41
     */
    public void setNofilter_clientName(String[] s) {
        if (s != null) {_config.addClientNames(s);}
    }

    /**
     * <p>Set client keys for access control (multiple entries in form).
     *
     * @param s the client keys
     * @since 0.9.41
     */
    public void setclientKey(String[] s) {
        if (s != null) {_config.addClientKeys(s);}
    }

    /**
     * <p>Revoke access for specified clients (multiple entries in form, values are integers).
     *
     * @param s the client indices to revoke
     * @since 0.9.41
     */
    public void setRevokeClient(String[] s) {
        if (s != null) {_config.revokeClients(s);}
    }

    /** <p>Add a client for per-client LeaseSet encryption.
     * @param s display name for the new client
     * @since 0.9.41
     */
    public void setNofilter_newClientName(String s) {
        if (s != null) {_config.newClientName(s.trim());}
    }

    /**
     * <p>Add a key for per-client LeaseSet encryption.
     * @param s Base64 key for the new client, blank to generate one
     * @since 0.9.41
     */
    public void setNewClientKey(String s) {
        if (s != null) {_config.newClientKey(s.trim());}
    }

    /**
     * <p>Generate an extra per-client key, as for encrypt modes 6-9.
     * @param val any value requests another client key
     * @since 0.9.41
     */
    public void setAddClient(String val) {
        _config.setAddClient(true);
    }

    /** <p>Allow DCC in IRC clients.
     * @param val any value enables DCC
     * @since 0.8.9
     */
    public void setDCC(String val) {
        _config.setDCC(true);
    }

    /** <p>Use SSL on the server port.
     * @param val any value enables SSL
     * @since 0.9.9
     */
    public void setUseSSL(String val) {
        _config.setUseSSL(true);
    }

    /**
     * <p>Is SSL enabled for the server tunnel?
     * @param tunnel index of the tunnel in the configured list
     * @return true if the server tunnel terminates TLS
     * @since 0.9.9
     */
    public boolean isSSLEnabled(int tunnel) {
        return _helper.isSSLEnabled(tunnel);
    }

    /** <p>Reject requests carrying inproxy forwarding headers.
     * @param val any value enables inproxy rejection
     * @since 0.9.12
     */
    public void setRejectInproxy(String val) {
        _config.setRejectInproxy(true);
    }

    /**
     * <p>Are requests carrying inproxy forwarding headers rejected?
     * @param tunnel index of the tunnel in the configured list
     * @return true if inproxy requests are refused
     * @since 0.9.12
     */
    public boolean isRejectInproxy(int tunnel) {
        return _helper.getRejectInproxy(tunnel);
    }

    /** <p>Reject requests carrying a Referer header.
     * @param val any value enables Referer rejection
     * @since 0.9.25
     */
    public void setRejectReferer(String val) {
        _config.setRejectReferer(true);
    }

    /**
     * <p>Are requests carrying a Referer header rejected?
     * @param tunnel index of the tunnel in the configured list
     * @return true if Referer requests are refused
     * @since 0.9.25
     */
    public boolean isRejectReferer(int tunnel) {
        return _helper.getRejectReferer(tunnel);
    }

    /** <p>Reject requests whose User-Agent matches the blocklist.
     * @param val any value enables User-Agent rejection
     * @since 0.9.25
     */
    public void setRejectUserAgents(String val) {
        _config.setRejectUserAgents(true);
    }

    /**
     * <p>Are blacklisted User-Agents rejected?
     * @param tunnel index of the tunnel in the configured list
     * @return true if User-Agent requests are refused
     * @since 0.9.25
     */
    public boolean isRejectUserAgents(int tunnel) {
        return _helper.getRejectUserAgents(tunnel);
    }

    /** <p>Set the User-Agent blocklist.
     * @param agents comma-separated substrings to refuse; "none" blocks a blank header
     * @since 0.9.25
     */
    public void setUserAgents(String agents) {
        _config.setUserAgents(agents);
    }

    /** <p>Assign unique local hostnames for destination lookup.
     * @param val any value enables unique local hostnames
     * @since 0.9.13
     */
    public void setUniqueLocal(String val) {_config.setUniqueLocal(true);}

    /** <p>Set the access mode, 0 for none, 1 for whitelist, 2 for blacklist.
     * @param val 0 for no access control, 1 for whitelist, 2 for blacklist
     */
    public void setAccessMode(String val) {
        if (val != null) {
            try {_config.setAccessMode(Integer.parseInt(val.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Set the filter definition.
     * @param val filter definition, servers only
     * @since 0.9.40
     */
    public void setFilterDefinition(String val) {
        if (val != null) {_config.setFilterDefinition(val);}
    }

    /** <p>Delay opening to the target until the first client connects.
     * @param val any value enables delay open
     */
    public void setDelayOpen(String val) {_config.setDelayOpen(true);}

    /** <p>Control how ephemeral the destination is.
     * @param val 0 for new dest on restart, 1 on idle resume, 2 to keep the key
     */
    public void setNewDest(String val) {
        if (val != null) {
            try {_config.setNewDest(Integer.parseInt(val.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Idle time in minutes before reducing connections.
     * @param val minutes of idleness before reducing
     */
    public void setReduceTime(String val) {
        if (val != null) {
            try {_config.setReduceTime(Integer.parseInt(val.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }
    /** <p>Number of connections to reduce to when idle.
     * @param val connections left open while idle
     */
    public void setReduceCount(String val) {
        if (val != null) {
            try {_config.setReduceCount(Integer.parseInt(val.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }
    /** <p>Key for encrypting the lease set.
     * @param val Base64 lease set encryption key
     */
    public void setEncryptKey(String val) {
        _config.setEncryptKey(val);
    }

    /** <p>Comma-separated list of destinations to whitelist or blacklist.
     * @param val destinations, read as allow or deny per the access mode
     */
    public void setAccessList(String val) {
        _config.setAccessList(val);
    }

    /** <p>Comma-separated list of HTTP outproxy jump servers.
     * @param val jump servers for multi-hop outproxying
     */
    public void setJumpList(String val) {
        _config.setJumpList(val);
    }

    /** <p>Idle time in minutes before closing connections.
     * @param val minutes of idleness before closing
     */
    public void setCloseTime(String val) {
        if (val != null) {
            try {_config.setCloseTime(Integer.parseInt(val.trim()));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Allow the User-Agent header to pass through the HTTP client.
     * @param val any value allows the User-Agent header
     * @since 0.9.14
     */
    public void setAllowUserAgent(String val) {
        _config.setAllowUserAgent(true);
    }

    /** <p>Allow the Referer header to pass through the HTTP client.
     * @param val any value allows the Referer header
     * @since 0.9.14
     */
    public void setAllowReferer(String val) {
        _config.setAllowReferer(true);
    }

    /** <p>Allow the Accept header to pass through the HTTP client.
     * @param val any value allows the Accept header
     * @since 0.9.14
     */
    public void setAllowAccept(String val) {
        _config.setAllowAccept(true);
    }

    /**
     * <p>Turn the cross-network sub-resource block on for this tunnel. The block
     * defaults to on, so a form that does not send the field turns it off.
     *
     * @param val any value enables the block
     * @since 0.9.72+
     */
    public void setBlockCrossNetwork(String val) {
        _config.setBlockCrossNetwork(true);
    }

    /** <p>Allow SSL connections through the HTTP client.
     * @param val any value allows internal SSL connections
     * @since 0.9.14
     */
    public void setAllowInternalSSL(String val) {
        _config.setAllowInternalSSL(true);
    }

    /** <p>Bundle reply info for multihoming.
     * @param val any value bundles reply info
     * @since 0.9.18
     */
    public void setMultihome(String val) {
        _config.setMultihome(true);
    }

    /** <p>Set the proxy authentication type.
     * @param s any value enables proxy authentication
     * @since 0.8.2
     */
    public void setProxyAuth(String s) {
        String type = getType();
        boolean isSOCKS = TunnelController.TYPE_SOCKS.equals(type) ||
                          TunnelController.TYPE_SOCKS_IRC.equals(type);
        _config.setProxyAuth(isSOCKS ? "true" : I2PTunnelHTTPClientBase.DIGEST_AUTH);
    }

    /** <p>Username for client proxy authentication.
     * @param s username offered to the outproxy
     */
    public void setProxyUsername(String s) {
        _config.setProxyUsername(s);
    }

    /** <p>Password for client proxy authentication.
     * @param s password offered to the outproxy
     */
    public void setNofilter_proxyPassword(String s) {
        _config.setProxyPassword(s);
    }

    /** <p>Require authentication for the outproxies.
     * @param s any value requires outproxy authentication
     */
    public void setOutproxyAuth(String s) {
        _config.setOutproxyAuth(true);
    }

    /** <p>Username for outproxy authentication.
     * @param s username presented to each outproxy
     */
    public void setOutproxyUsername(String s) {
        _config.setOutproxyUsername(s);
    }

    /** <p>Password for outproxy authentication.
     * @param s password presented to each outproxy
     */
    public void setNofilter_outproxyPassword(String s) {
        _config.setOutproxyPassword(s);
    }

    /** <p>Comma-separated list of SSL-capable outproxies.
     * @param s outproxies reachable over SSL, for 3-hop tunnels
     * @since 0.9.11
     */
    public void setSslProxies(String s) {
        _config.setSslProxies(s);
    }

    /**
     * <p>Use the outproxy plugin for HTTP requests.
     * @param val any value enables the plugin instead of the proxy list
     * @since 0.9.11
     */
    public void setUseOutproxyPlugin(String val) {
        _config.setUseOutproxyPlugin(true);
    }

    /**
     * <p>Set the type of the outproxy.
     * @param s "connect" or "socks"
     * @since 0.9.57
     */
    public void setOutproxyType(String s) {
        _config.setOutproxyType(s);
    }

    /** <p>Maximum total number of connections per minute.
     * @param s connections allowed per minute, 0 for unlimited
     */
    public void setLimitMinute(String s) {
        if (s != null) {
            try {_config.setLimitMinute(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Maximum total number of connections per hour.
     * @param s connections allowed per hour, 0 for unlimited
     */
    public void setLimitHour(String s) {
        if (s != null) {
            try {_config.setLimitHour(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Maximum total number of connections per day.
     * @param s connections allowed per day, 0 for unlimited
     */
    public void setLimitDay(String s) {
        if (s != null) {
            try {_config.setLimitDay(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Maximum total number of connections per minute, enforced by the total limit.
     * @param s connections allowed for all peers per minute, 0 for unlimited
     */
    public void setTotalMinute(String s) {
        if (s != null) {
            try {_config.setTotalMinute(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Maximum total number of connections per hour, enforced by the total limit.
     * @param s connections allowed for all peers per hour, 0 for unlimited
     */
    public void setTotalHour(String s) {
        if (s != null) {
            try {_config.setTotalHour(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Maximum total number of connections per day, enforced by the total limit.
     * @param s connections allowed for all peers per day, 0 for unlimited
     */
    public void setTotalDay(String s) {
        if (s != null) {
            try {_config.setTotalDay(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Maximum number of concurrent streams.
     * @param s streams allowed concurrently, 0 for unlimited
     */
    public void setMaxStreams(String s) {
        if (s != null) {
            try {_config.setMaxStreams(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Maximum number of POST or PUT requests per check window, per peer.
     * @param s requests allowed per peer, 0 for unlimited
     * @since 0.9.9
     */
    public void setPostMax(String s) {
        if (s != null) {
            try {_config.setPostMax(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Maximum total number of POST or PUT requests in the check interval.
     * @param s requests allowed for all peers, 0 for unlimited
     */
    public void setPostTotalMax(String s) {
        if (s != null) {
            try {_config.setPostTotalMax(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How often the total POST limit is checked, in minutes.
     * @param s check window in minutes
     */
    public void setPostCheckTime(String s) {
        if (s != null) {
            try {_config.setPostCheckTime(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How long to ban a client that exceeds the POST limits, in minutes.
     * @param s ban duration in minutes for a per-peer overrun
     */
    public void setPostBanTime(String s) {
        if (s != null) {
            try {_config.setPostBanTime(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>How long to ban a client that exceeds the total POST limit, in minutes.
     * @param s ban duration in minutes for a window overrun
     */
    public void setPostTotalBanTime(String s) {
        if (s != null) {
            try {_config.setPostTotalBanTime(Integer.parseInt(s.trim()));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Set the certificate type, from the form selection.
     * @param val Certificate.CERTIFICATE_TYPE_* value
     */
    public void setCert(String val) {
        if (val != null) {
            try {_certType = Integer.parseInt(val.trim());}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /** <p>Set the certificate signer.
     * @param val name or spoofed host of the tunnel whose destination signs
     */
    public void setSigner(String val) {_certSigner = val;}

    /**
     * <p>Set the destination signature type, and rewrite the certificate to match.
     * @param val SigType code; also selects a hidden or signed certificate
     * @since 0.9.12
     */
    public void setSigType(String val) {
        if (val != null) {
            _config.setSigType(val);
            if (val.equals("0")) {_certType = 0;}
            else {_certType = 5;}
            // Defer the destination rewrite to getMessages(), after the whole
            // form is bound — running it here rewrote and saved against a
            // config where the later setters had not run yet.
            TunnelController tun = getController(_tunnel);
            if (tun != null && !tun.getIsRunning() && !tun.getIsStarting()) {
                _sigTypeChanged = true;
            }
        }
    }

    /** <p>Set by setSigType when the destination must be rewritten after binding. */
    private boolean _sigTypeChanged;

    /**
     * <p>Adds to existing, comma separated.
     * @param s encryption type to append to the lease set encryption list
     * @since 0.9.44
     */
    public void setEncType(String s) {_config.setEncType(s);}

    /**
     * <p>Random keys, hidden in forms.
     * @param s encrypted inbound random key
     * @since 0.9.18
     */
    public void setKey1(String s) {
        s = decrypt("inbound.randomKey", s);
        _config.setInboundRandomKey(s);
    }

    /** <p>Random outbound key, hidden in forms.
     * @param s encrypted outbound random key
     * @since 0.9.18
     */
    public void setKey2(String s) {
        s = decrypt("outbound.randomKey", s);
        _config.setOutboundRandomKey(s);
    }

    /** <p>Lease set signing private key, hidden in forms.
     * @param s encrypted lease set signing private key
     * @since 0.9.18
     */
    public void setKey3(String s) {
        s = decrypt("i2cp.leaseSetSigningPrivateKey", s);
        _config.setLeaseSetSigningPrivateKey(s);
    }

    /** <p>Lease set private key, hidden in forms.
     * @param s encrypted lease set private key
     * @since 0.9.18
     */
    public void setKey4(String s) {
        s = decrypt("i2cp.leaseSetPrivateKey", s);
        _config.setLeaseSetPrivateKey(s);
    }

    /** <p>The per-request form key token, set by the form on POST or generated on GET. */
    private String _formKeyToken;

    /**
     * <p>Decrypt a property using an in-memory key, for
     * interaction with the UI only, using {@link ChaCha20}.
     * The IV is random and prepended to the ciphertext (12 bytes).
     * <p>
     * These are transient keys by design, but are persisted
     * to hide restarts. They are hidden inputs in the edit form.
     * Storage in config files is not encrypted.
     *
     * @param k property name, unused since the IV moved into the ciphertext
     * @param v Base64, or empty, or null
     * @return the decrypted value as UTF-8, v unchanged if empty, null on any error
     * @since 0.9.46
     */
    private String decrypt(String k, String v) {
        if (v == null || v.length() <= 0) {return v;}
        byte[] enc = Base64.decode(v);
        if (enc == null) {return null;}
        if (enc.length < 12) {return null;}
        String token = _formKeyToken;
        if (token == null) {return null;}
        SessionKey key;
        synchronized(_formKeys) {key = _formKeys.get(token);}
        if (key == null) {return null;}
        byte[] plain = new byte[enc.length - 12];
        ChaCha20.decrypt(key.getData(), enc, 0, enc, 12, plain, 0, plain.length);
        return DataHelper.getUTF8(plain);
    }

    /**
     * <p>The random token identifying this form's encryption key. Generated when
     * the form is rendered and echoed back as a hidden input; the POST binds
     * it (before the key1-4 setters run) so the keys decrypt with the same
     * key they were encrypted with, even if other tunnels were added or
     * deleted in between. Keying by list index instead shifted the key on
     * every concurrent delete, and ChaCha20 is unauthenticated, so the
     * garbage plaintext was saved silently.
     *
     * @param tunnel index of the tunnel in the configured list, or -1 for a new tunnel
     * @return 32 hex chars, registering a fresh form key for the form
     * @since 0.9.72+
     */
    public String getFormKeyToken(int tunnel) {
        if (_formKeyToken == null) {
            byte[] tb = new byte[16];
            _context.random().nextBytes(tb);
            _formKeyToken = DataHelper.toHexString(tb);
        }
        synchronized (_formKeys) {
            if (!_formKeys.containsKey(_formKeyToken)) {
                if (_formKeys.size() >= MAX_FORM_KEYS) {
                    // LinkedHashMap iteration is insertion order: drop the oldest half.
                    int toRemove = _formKeys.size() / 2;
                    Iterator<String> it = _formKeys.keySet().iterator();
                    for (int i = 0; i < toRemove && it.hasNext(); i++) {
                        it.next();
                        it.remove();
                    }
                }
                byte[] keyb = new byte[32];
                _context.random().nextBytes(keyb);
                _formKeys.put(_formKeyToken, new SessionKey(keyb));
            }
        }
        return _formKeyToken;
    }

    /**
     * <p>Binds the form key token echoed by the edit form's hidden input. Bound
     * by the generic request binding before the key1-4 setters decrypt.
     *
     * @param token the token from the form, ignored if not 32 hex chars
     * @since 0.9.72+
     */
    public void setFormKeyToken(String token) {
        if (token != null && token.length() == 32 && token.matches("[0-9a-f]{32}")) {
            _formKeyToken = token;
        }
    }

    /**
     * <p>Encrypt a property using an in-memory key, for interaction with the UI only,
     * using ChaCha20. The IV is random and prepended to the ciphertext (12 bytes);
     * the previous IV = SHA256(k) reused the keystream for the same property name
     * under the same cached form key.
     * <p>
     * These are transient keys by design, but are persisted to hide restarts.
     * They are hidden inputs in the edit form. Storage in config files is not encrypted.
     *
     * @param token the per-form token identifying the in-memory form key
     * @param k non-null
     * @param v may be empty or null
     * @return Base64, or empty, or null
     * @since 0.9.46
     */
    protected String encrypt(String token, String k, String v) {
        if (v == null || v.length() <= 0) {return v;}
        byte[] dec = DataHelper.getUTF8(v);
        SessionKey key;
        synchronized(_formKeys) {
            // Clean up old form keys if we're approaching the limit
            if (_formKeys.size() >= MAX_FORM_KEYS) {
                // Remove half of the entries. LinkedHashMap iterates in
                // insertion order, so this really is the oldest half.
                Iterator<String> it = _formKeys.keySet().iterator();
                int toRemove = _formKeys.size() / 2;
                for (int i = 0; i < toRemove && it.hasNext(); i++) {
                    it.next();
                    it.remove();
                }
            }
            key = _formKeys.get(token);
            if (key == null) {
                byte[] keyb = new byte[32];
                _context.random().nextBytes(keyb);
                key = new SessionKey(keyb);
                _formKeys.put(token, key);
            }
        }
        byte[] iv = new byte[12];
        _context.random().nextBytes(iv);
        byte[] enc = new byte[dec.length];
        ChaCha20.encrypt(key.getData(), iv, dec, 0, enc, 0, dec.length);
        byte[] both = new byte[iv.length + enc.length];
        System.arraycopy(iv, 0, both, 0, iv.length);
        System.arraycopy(enc, 0, both, iv.length, enc.length);
        return Base64.encode(both);
    }

    /**
     * <p>Modify or create a destination.
     *
     * @return a message to display, with the new destination on success
     */
    private String modifyDestination() {
        String privKeyFile = _config.getPrivKeyFile();
        if (privKeyFile == null) {return "Private Key File not specified";}

        TunnelController tun = getController(_tunnel);
        Properties config = getConfig();
        if (tun == null) {
            tun = new TunnelController(config, "", true); // creating new
            _group.addController(tun);
            saveChanges();
        } else if (tun.getIsRunning() || tun.getIsStarting()) {
            return "Tunnel must be stopped before modifying destination";
        }

        File keyFile = _context.keyFile(privKeyFile);
        PrivateKeyFile pkf = new PrivateKeyFile(keyFile);
        try {pkf.createIfAbsent();}
        catch (I2PException e) {return "Create private key file failed: " + e;}
        catch (IOException e) {return "Create private key file failed: " + e;}
        switch (_certType) {
            case Certificate.CERTIFICATE_TYPE_NULL:
            case Certificate.CERTIFICATE_TYPE_HIDDEN:
                pkf.setCertType(_certType);
                break;

            case Certificate.CERTIFICATE_TYPE_SIGNED:
                if (_certSigner == null || _certSigner.trim().length() <= 0) {
                    return "No signing destination specified";
                }
                // Find the signer's key file...
                String signerPKF = null;
                for (int i = 0; i < getTunnelCount(); i++) {
                    TunnelController c = getController(i);
                    if (_certSigner.equals(c.getConfig("").getProperty(TunnelController.PROP_NAME)) ||
                        _certSigner.equals(c.getConfig("").getProperty(TunnelController.PROP_SPOOFED_HOST))) {
                        signerPKF = c.getConfig("").getProperty(TunnelController.PROP_FILE);
                        break;
                    }
                }
                if (signerPKF == null || signerPKF.length() <= 0) {
                    return "Signing destination " + _certSigner + " not found";
                }
                if (privKeyFile.equals(signerPKF)) {
                    return "Self-signed destinations not allowed";
                }
                Certificate c = pkf.setSignedCert(new PrivateKeyFile(_context.keyFile(signerPKF)));
                if (c == null) {
                    return "Signing failed - does signer destination exist?";
                }
                break;
            default:
                return "Unknown certificate type";
        }
        Destination newdest;
        try {
            pkf.write();
            newdest = pkf.getDestination();
        } catch (I2PException e) {return "Modification failed: " + e;}
        catch (IOException e) {return "Modification failed: " + e;}
        return "Destination modified - " +
               "New Base32 is " + newdest.toBase32() +
               "New Destination is " + newdest.toBase64();
     }

    /**
     * <p>Generate a new random LeaseSet encryption key and save it.
     *
     * @return a message with the new Base64 key, or an error if the tunnel is running
     */
    private String generateNewEncryptionKey() {
        TunnelController tun = getController(_tunnel);
        if (tun == null) { /* ignored */ } // creating new
        else if (tun.getIsRunning() || tun.getIsStarting()) {
            return "Tunnel must be stopped before modifying LeaseSet encryption key";
        }
        byte[] data = new byte[SessionKey.KEYSIZE_BYTES];
        _context.random().nextBytes(data);
        String b64 = Base64.encode(data);
        setEncryptKey(b64);
        setEncrypt("");
        saveChanges();
        return "New LeaseSet Encryption Key: " + b64;
     }

    /**
     * <p>Based on all provided data, create a set of configuration parameters
     * suitable for use in a TunnelController.  This will replace (not add to)
     * any existing parameters, so this should return a comprehensive mapping.
     *
     * @return the full property set to hand a TunnelController, with the
     *         destination already resolved from the tunnel
     */
    private Properties getConfig() {
        // This is easier than requiring TunnelConfig to talk to
        // TunnelControllerGroup and TunnelController
        _config.setDestination(getDestination(_tunnel));
        return _config.getConfig();
    }

    /**
     * <p>The controller for the given tunnel index.
     * @param tunnel index of the tunnel in the configured list
     * @return the controller, or null if there is none
     */
    protected TunnelController getController(int tunnel) {
        return _helper.getController(tunnel);
    }

    /**
     * <p>Collects the messages to show on the page.
     *
     * @param msgs the list to fill
     */
    private static void getMessages(List<String> msgs) {
        if (msgs == null) return;
        for (int i = 0; i < msgs.size(); i++) {
            String msg = msgs.get(i);
            _timestampedMessages.add(new TimestampedMessage(msg));
        }
    }

    /**
     * <p>Translate a string.
     * @param key the string to translate
     * @return the translated string
     */
    protected String _t(String key) {
        return Messages._t(key, _context);
    }

    /** <p>translate (ngettext).
     * @param s the message in its singular form, used when n is 1
     * @param p the message in its plural form, used when n is anything else
     * @param n the count deciding the form
     * @return s if n is 1, else p
     * @since 0.9.7
     */
    protected String ngettext(String s, String p, int n) {
        return Messages.ngettext(s, p, n, _context);
    }

}
