/*
 * Created on Jan 29, 2010
 * Created by Paul Gardner
 *
 * Copyright 2010 Vuze, Inc.  All rights reserved.
 *
 * Licensed under the GPLv2 or later.
 */
package com.vuze.plugins.mlab;

import edu.internet2.ndt.Tcpbw100;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Addresses;
import net.i2p.util.EepGet;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.SSLEepGet;
import org.json.simple.JsonObject;
import org.json.simple.Jsoner;

/**
 * <p>As modified from BiglyBT MLabPlugin
 *
 * @since 0.9.38
 */
public class MLabRunner {
    /** <p>Name server URL for the bandwidth test, over https only. */
    private static final String NS_URL_SSL = "https://mlab-ns.appspot.com/ndt?format=json";
    /** <p>Name server URL for the ndt_ssl test, used when SSL is selected. */
    private static final String NS_URL_SSL_SSL = "https://mlab-ns.appspot.com/ndt_ssl?format=json";
    /** <p>Config key for using SSL in the bandwidth test. */
    private static final String PROP_SSL = "routerconsole.bwtest.useSSL";
    /** <p>Whether SSL is the default, SSL hangs far too often for it. */
    private static final boolean DEFAULT_USE_SSL = false;
    /** <p>Time allowed for the name server lookup. */
    private static final long NS_TIMEOUT = 20*1000;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the bandwidth test runner. */
    private final Log _log;
    /** <p>True while a test is running. */
    private final AtomicBoolean _running = new AtomicBoolean();
    /** <p>The test running now, null if none. */
    private static MLabRunner _instance;

    /**
     * <p>Gets the runner instance, creating it if none exists.
     *
     * @param ctx the application context
     * @return the runner for this context
     */
    public static MLabRunner getInstance(I2PAppContext ctx) {
        synchronized(MLabRunner.class) {
            if (_instance == null)
                _instance = new MLabRunner(ctx);
            return _instance;
        }
    }

    /**
     * <p>Creates a new MLabRunner instance.
     *
     * @param ctx the application context
     */
    private MLabRunner(I2PAppContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(MLabRunner.class);
    }

    /**
     * <p>Check if a test is currently running.
     *
     * @return true if a test is in progress
     */
    public boolean isRunning() {
       return _running.get();
    }

    /**
     * <p>Non-blocking, spawns a thread and returns immediately.
     *
     * @param listener use to detect completion and get results
     * @return a ToolRun object which may be used to cancel the test,
     *         or null if there was already a test in progress.
     */
    public ToolRun runNDT(final ToolListener listener) {
        boolean useSSL = _context.getProperty(PROP_SSL, DEFAULT_USE_SSL);
        return runNDT(listener, useSSL, null);
    }

    /**
     * <p>Non-blocking, spawns a thread and returns immediately.
     *
     * @param listener use to detect completion and get results
     * @param use_SSL whether to use SSL to talk to the servers
     * @param serverHost if non-null, bypass the name server and run test with this host
     * @return a ToolRun object which may be used to cancel the test,
     *         or null if there was already a test in progress.
     * @since 0.9.39
     */
    public ToolRun runNDT(final ToolListener listener, final boolean use_SSL, final String serverHost) {
        if (!_running.compareAndSet(false, true)) {
            listener.reportSummary("Test already running");
            listener.reportDetail("Test already running");
            if (_log.shouldWarn())
                _log.warn("Bandwidth test requested while another test runs -> Declined");
            return null;
        }
        final ToolRun run = new ToolRunImpl();

        runTool(
            new Runnable()
            {
                public void run() {
                    boolean completed = false;
                    try{
                        if (_log.shouldWarn())
                            _log.warn("Bandwidth test requested -> Starting the test");

                        // String host = "ndt.iupui.donar.measurement-lab.org";
                        // String host = "jlab4.jlab.org";

                        // on 2014/01/14 (or maybe before) things stopped working with the above. Found server below
                        // still running 3.6.4. Unfortunately when I tested the latest client code against servers
                        // allegedly running compatible server code it didn't work... ;(

                        // reply on mailing list to above issue:

                        // The first is to switch to our new name server, ns.measurementlab.net. For example: http://ns.measurementlab.net/ndt will return a JSON string with the closest NDT server. Example integration can be found on www.measurementlab.net/p/ndt.html
                        // The other option, discouraged, is to continue using donar which should still be resolving. It just uses ns.measurementlab.net on the backend now. However, this is currently down according to my tests, so we'll work on getting this back as soon as possible.

                        String server_host = serverHost;
                        String server_city = null;
                        String server_country = null;
                        boolean useSSL = use_SSL;

                        if (server_host == null) {
                            try {
                                ByteArrayOutputStream baos = new ByteArrayOutputStream(1024);
                                // http to name server
                                String nsURL = useSSL ? NS_URL_SSL_SSL : NS_URL_SSL;
                                EepGet eepget = new SSLEepGet(_context, baos, nsURL);
                                boolean ok = eepget.fetch(NS_TIMEOUT, NS_TIMEOUT, NS_TIMEOUT);
                                if (!ok)
                                    throw new IOException("ns fetch failed");
                                int code = eepget.getStatusCode();
                                if (code != 200)
                                    throw new IOException("ns fetch failed: " + code);
                                byte[] b = baos.toByteArray();
                                String s = new String(b, "ISO-8859-1");
                                JsonObject map = (JsonObject) Jsoner.deserialize(s);
                                if (map == null) {
                                    throw new IOException("no map");
                                }
                                if (_log.shouldWarn())
                                    _log.warn("Got response: " + DataHelper.getUTF8(b));
                                // TODO use IP instead to avoid another lookup? - no, won't work with ssl
                                // use "fqdn" in response instead of "url" since ndt_ssl does not have url
                                server_host = (String)map.get("fqdn");
                                if (server_host == null) {
                                    throw new IOException("no fqdn");
                                }
                                server_city = (String) map.get("city");
                                server_country = (String) map.get("country");
                                // ignore the returned port in the URL (7123) which is the applet, not the control port
                                if (_log.shouldWarn()) {_log.warn("Selected server: " + server_host);}

                                /*
                                 * use provided IP instead to avoid another lookup,
                                 * and also, mlab sometimes hands out hostnames that do not resolve with DNS
                                 * but IPs won't work with ssl
                                 */
                                if (!useSSL) {
                                    List<?> ips = (List<?>) map.get("ip");
                                    if (ips != null) {
                                        boolean ipv6 = !Addresses.isConnected() && Addresses.isConnectedIPv6();
                                        for (Object o : ips) {
                                            String ip = (String) o;
                                            // an IPv6 test takes an address with a colon, an IPv4 test one with a dot
                                            boolean usable = ipv6 ? ip.indexOf(':') >= 0 : ip.indexOf('.') >= 0;
                                            if (!usable) {
                                                continue;
                                            }
                                            server_host = ip;
                                            if (_log.shouldWarn())
                                                _log.warn(Log.packRow("Name server listed its servers -> Using one",
                                                                      "Address: " + server_host,
                                                                      "Family: " + (ipv6 ? "IPv6" : "IPv4")));
                                            break;
                                        }
                                    }
                                }
                            } catch (Exception e) {
                                if (_log.shouldWarn())
                                    _log.warn(Log.packRow("Name server reply could not be read -> Falling back",
                                                          "Error: " + DataHelper.messageOf(e)));
                            }
                        }

                        if (server_host == null) {
                            // fallback to old, discouraged approach
                            server_host = "ndt.iupui.donar.measurement-lab.org";
                            useSSL = false;
                            if (_log.shouldWarn()) {
                                _log.warn(Log.packRow("Name server gave no address -> Using the built-in server",
                                                      "Server: " + server_host));
                            }
                        }

                        String[] args = useSSL ? new String[] { "-s", server_host } : new String[] { server_host };
                        long start = System.currentTimeMillis();
                        final Tcpbw100 test;
                        try {
                            test = Tcpbw100.mainSupport(args);
                        } catch (IllegalArgumentException iae) {
                            String err = "Failed to connect to bandwidth test server " + server_host;
                            _log.error(err, iae);
                            if (listener != null) {
                                listener.reportSummary(err);
                                listener.reportDetail(err);
                            }
                            return;
                        }
                        final AtomicBoolean cancelled = new AtomicBoolean();

                        run.addListener(
                            new ToolRunListener()
                            {
                                public void cancelled() {
                                    cancelled.set(true);
                                    if (_log.shouldWarn())
                                        _log.warn("Bandwidth test cancelled -> Stopping the test");
                                    test.killIt();
                                }

                                public String getStatus() {
                                    return test.getStatus();
                                }
                            });

                        test.runIt();

                        try { Thread.sleep(2000); } catch (InterruptedException ie) { return; }
                        for (int i = 0; i < 180; i++) {
                            if (cancelled.get() || !test.isTestInProgress())
                                break;
                            try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
                        }

                        // in integer bytes per second
                        long up_bps = 0;
                        try {
                            up_bps = (long)(Double.parseDouble(test.get_c2sspd())*1000000)/8;
                        } catch(Throwable e) { /* ignored */ }

                        // in integer bytes per second
                        long down_bps = 0;
                        try {
                            down_bps = (long)(Double.parseDouble(test.get_s2cspd())*1000000)/8;
                        } catch(Throwable e) { /* ignored */ }

                        String result_str;
                        if (cancelled.get()) {
                            result_str = "Test cancelled";
                        } else if (up_bps == 0 || down_bps == 0) {
                            result_str = "No results were received. Either the test server is unavailable or network problems are preventing the test from running correctly. Please try again.";
                        } else {
                            result_str =
                                "Completed: up=" + DataHelper.formatSize2Decimal(up_bps, false) +
                                "Bps, down=" + DataHelper.formatSize2Decimal(down_bps, false) + "Bps";
                        }

                        if (_log.shouldWarn())
                            _log.warn(result_str);
                        completed = true;
                        if (listener != null){
                            listener.reportSummary(result_str);
                            listener.reportDetail(result_str);
                            Map<String,Object> results = new HashMap<>();
                            results.put("up", up_bps);
                            results.put("down", down_bps);
                            results.put("server_host", server_host);
                            if (server_city != null)
                                results.put("server_city", server_city.replace("_", ", "));
                            if (server_country != null)
                                results.put("server_country", server_country);
                            listener.complete(results);
                        }
                        if (_log.shouldWarn()) {
                            long end = System.currentTimeMillis();
                            _log.warn("Test complete in " + DataHelper.formatDuration(end - start));
                        }
                    } finally {
                        if (!completed && listener != null) {
                            listener.complete( new HashMap<>());
                        }
                        _running.set(false);
                    }
                }
            });

        return run;
    }

    /**
     * <p>Non-blocking, spawns a thread and returns immediately.
     *
     * @param target the task to run on the spawned thread
     */
    private void runTool(final Runnable target) {
        new I2PAppThread("MLabRunner")
        {
            @Override
            public void run() {
                try{
                    target.run();
                }finally{ /* ignored */ }
            }
        }.start();
    }

    /**
     * <p>Returned from runNDT
     */
    public interface ToolRun {
        /** <p>Cancel the test */
        public void cancel();
        /**
         * <p>Add a listener for test events
         *
         * @param l listener to notify when the test is cancelled
         */
        public void addListener(ToolRunListener l);
        /**
         * <p>The current status
         *
         * @return the test status, empty when no test has been started
         */
        public String getStatus();
    }

    /**
     * <p>Returned from runNDT
     */
    private class ToolRunImpl implements ToolRun {
        /** <p>Runs one measurement tool. */
        private ToolRunImpl() {}
        /** <p>Listeners of the test's progress. */
        private List<ToolRunListener> listeners = new ArrayList<>();
        /** <p>True once the test was cancelled. */
        private boolean cancelled;

        public void cancel() {
            List<ToolRunListener> copy;
            synchronized( this ){
                cancelled = true;
                copy = new ArrayList<>(listeners);
            }
            for ( ToolRunListener l: copy ){
                try{
                    l.cancelled();
                }catch( Throwable e ){
                    if (_log.shouldWarn())
                        _log.warnThrottled("mlab-listener-cancel",
                                          Log.packRow("Bandwidth test cancel reported to a listener "
                                                      + "-> The listener failed",
                                                      "Listener: " + l.getClass().getName(),
                                                      "Error: " + DataHelper.messageOf(e)));
                }
            }
        }

        public void addListener(ToolRunListener l) {
            boolean inform = false;
            synchronized(this){
                inform = cancelled;
                listeners.add(l);
            }
            if (inform) {
                try{
                    l.cancelled();
                }catch( Throwable e ){
                    if (_log.shouldWarn())
                        _log.warn(Log.packRow("Listener added after the bandwidth test stopped "
                                              + "-> Its notification failed",
                                              "Listener: " + l.getClass().getName(),
                                              "Error: " + DataHelper.messageOf(e)));
                }
            }
        }

        public String getStatus() {
            synchronized(this) {
                return listeners.isEmpty() ? "" : listeners.get(0).getStatus();
            }
        }
    }

    /** <p>The listener for ToolRun */
    public interface ToolRunListener {
        /** <p>Called when the test is cancelled */
        public void cancelled();
        /**
         * <p>The current status
         *
         * @return status text for the test this listener is watching
         */
        public String getStatus();
    }

    /** <p>The parameter for {@link #runNDT} */
    public interface ToolListener {
        /**
         * <p>Report a summary message
         *
         * @param str summary line to show the user
         */
        public void reportSummary(String str);
        /**
         * <p>Report a detail message
         *
         * @param str detail line to show the user
         */
        public void reportDetail(String str);
        /**
         * <p>Called when the test completes
         *
         * @param results test results keyed by result name, e.g. download speed
         */
        public void complete(Map<String,Object> results);
    }

    /** <p>Standalone test */
    private static class TestListener implements ToolListener {
        /** <p>Receives the speed test's progress. */
        private TestListener() {}
        /** <p>True once the test has finished. */
        private final AtomicBoolean _complete = new AtomicBoolean();

        public void reportSummary(String str) {
            System.out.println(str);
        }

        public void reportDetail(String str) {
            System.out.println(str);
        }

        public void complete(Map<String, Object> results) {
            System.out.println("**************** Results: " + DataHelper.toString(results) + "***********************");
            _complete.set(true);
        }

        /**
         * <p>Whether the test has finished.
         *
         * @return true if the test is done
         */
        public boolean isComplete() {
            return _complete.get();
        }
    }

    /**
     * <p>Standalone test
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        boolean useSSL = args.length > 0 && args[0].equals("-s");
        String host;
        if (useSSL && args.length > 1)
            host = args[1];
        else if (!useSSL && args.length > 0)
            host = args[0];
        else
            host = null;
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        MLabRunner mlab = MLabRunner.getInstance(ctx);
        TestListener lsnr = new TestListener();
        mlab.runNDT(lsnr, useSSL, host);
        try { Thread.sleep(2000); } catch (InterruptedException ie) { return; }
        for (int i = 0; i < 180; i++) {
            if (lsnr.isComplete())
                break;
            try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
        }
    }
}
