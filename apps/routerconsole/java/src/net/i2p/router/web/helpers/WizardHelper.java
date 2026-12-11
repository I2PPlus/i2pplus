package net.i2p.router.web.helpers;

import com.vuze.plugins.mlab.MLabRunner;
import java.util.HashMap;
import java.util.Map;
import net.i2p.data.DataHelper;
import net.i2p.router.web.HelperBase;

/**
 * <p>The new user wizard.
 * <p>
 * This bean has SESSION scope so the results may be retrieved.
 * All necessary methods are synchronized.
 *
 * @since 0.9.38
 */
public class WizardHelper extends HelperBase {

    /**
     * <p>A session-scoped bean with no test run yet: the listener, the runner and the cached
     * status are all filled in as the bandwidth test runs.
     */
    public WizardHelper() {}

    /**
     * <p>Session property recording that the welcome wizard already ran.
     */
    public static final String PROP_COMPLETE = "routerconsole.welcomeWizardComplete";
    /**
     * <p>Fraction of the measured bandwidth applied to the limiter settings.
     */
    public static final float BW_SCALE = 0.75f; // scale bw test results by this for limiter settings
    /** <p>Smallest download bandwidth the wizard accepts, in KBps. */
    private static final float MIN_DOWN_BW = 32.0f; // KBps
    /** <p>Smallest upload bandwidth the wizard accepts, in KBps. */
    private static final float MIN_UP_BW = 12.0f;
    /** <p>The bandwidth test runner, a singleton under the hood. */
    private MLabRunner _mlab; // session scope, but it's an underlying singleton

    /** <p>Listener recording the test results, session scope. */
    private TestListener _listener;
    /** <p>The test running now, null if none. */
    private MLabRunner.ToolRun _runner;
    /** <p>Status text of the last test. */
    private String _lastTestStatus;
    /** <p>Number of tests run so far. */
    private int _lastTestCount;

    /**
     * <p>Overriden to only do this once.
     */
    @Override
    public void setContextId(String contextId) {
        if (_context == null) {
            super.setContextId(contextId);
            _mlab = MLabRunner.getInstance(_context);
        }
    }

    /**
     * <p>Record that the setup wizard has been finished, so it is not shown again.
     */
    public void complete() {_context.router().saveConfig(PROP_COMPLETE, "true");}
    /**
     * <p>Whether the NDT bandwidth test listener reports the test as finished.
     *
     * @return whether n d t complete
     */
    public synchronized boolean isNDTComplete() {return _listener != null && _listener.isComplete();}
    /**
     * <p>Whether the NDT bandwidth test is in progress.
     *
     * @return whether n d t running
     */
    public synchronized boolean isNDTRunning() {return _listener != null && !_listener.isComplete();}
    /**
     * <p>Whether the NDT bandwidth test completed and moved any bandwidth in both directions.
     *
     * @return whether n d t successful
     */
    public synchronized boolean isNDTSuccessful() {return isNDTComplete() && getUpBandwidth() > 0 && getDownBandwidth() > 0;}

    /**
     * <p>Return the current NDT bandwidth test status.
     *
     * @return HTML-escaped status string or ""
     */
    public synchronized String getTestStatus() {
        String rv = "";
        if (_runner != null) {
            /*
             * NDT-translated string
             * NDT has 200+ translated strings but only has 7 translations and we haven't put them up on Transifex.
             * There's only a few commonly seen strings via showStatus(), so if they come through untranslated,
             * try to translate those here in our bundle
             */
            String s = _runner.getStatus();
            if (s != null) {
                if (s.equals("ready")) {s = _t("ready");}
                else if (s.equals("inbound test...")) {s = _t("inbound test") + "...";}
                else if (s.equals("outbound test...")) {s = _t("outbound test") + "...";}
                else if (s.equals("done")) {s = _t("done");}
                rv = DataHelper.escapeHTML(s);
                if (rv.equals(_lastTestStatus)) {
                    _lastTestCount++;
                    int mod = _lastTestCount & 0x03;
                    if (mod == 1) {rv += ".";}
                      else if (mod == 2) {rv += "..";}
                      else if (mod == 3) {rv += "...";}
                } else {
                    _lastTestCount = 0;
                    _lastTestStatus = rv;
                }
            }
        }
        return rv;
    }

    /**
     * <p>Return the NDT test completion status.
     *
     * @return HTML-escaped status string or ""
     */
    public synchronized String getCompletionStatus() {
        String rv = "";
        if (_listener != null) {
            String s = _listener.getSummary();
            if (s != null) {rv = DataHelper.escapeHTML(s);}
        }
        return rv;
    }

    /**
     * <p>Return detailed NDT test status information.
     *
     * @return HTML-escaped status string or ""
     */
    public synchronized String getDetailStatus() {
        String rv = "";
        if (_listener != null) {
            String s = _listener.getDetail();
            if (s != null) {rv = DataHelper.escapeHTML(s);}
        }
        return rv;
    }

    /**
     * <p>Return the measured upload bandwidth.
     *
     * @return bytes per second or 0
     */
    public long getUpBandwidth() {return getLongResult("up");}

    /**
     * <p>Return the measured download bandwidth.
     *
     * @return bytes per second or 0
     */
    public long getDownBandwidth() {return getLongResult("down");}

    /**
     * <p>Return the NDT test server location.
     *
     * @return HTML-escaped location or ""
     */
    public String getServerLocation() {
        StringBuilder buf = new StringBuilder(64);
        String s = getStringResult("server_city");
        if (s != null) {buf.append(s).append(' ');}
        s = getStringResult("server_country");
        if (s != null) {buf.append(s).append(' ');}
        s = getStringResult("server_host");
        if (s != null) {buf.append(s);}
        return DataHelper.escapeHTML(buf.toString());
    }

    /**
     * <p>Reads a numeric result of the last test.
     *
     * @param key the result name
     * @return the value, zero if absent
     */
    private synchronized long getLongResult(String key) {
        if (_listener != null) {
            Map<String, Object> results = _listener.getResults();
            if (results != null) {
                Long v = (Long) results.get(key);
                if (v != null) {return v.longValue();}
            }
        }
        return 0;
    }

    /**
     * <p>Reads a text result of the last test.
     *
     * @param key the result name
     * @return the value, null if absent
     */
    private synchronized String getStringResult(String key) {
        if (_listener != null) {
            Map<String, Object> results = _listener.getResults();
            if (results != null) {return (String) results.get(key);}
        }
        return null;
    }

    /**
     * <p>To populate form with.
     * Uses the test result if available, else the current setting
     * Adapted from {@link ConfigNetHelper}.
     * @return the inbound bandwidth limit in decimal KB/sec, rounded to an integer
     */
    public String getInboundBurstRate() {
        float bw;
        long result = getDownBandwidth();
        if (result > 0) {bw = Math.max(MIN_DOWN_BW, BW_SCALE * result / 1000f);}
        else {bw = _context.bandwidthLimiter().getInboundBurstKBytesPerSecond() * 1.024f;}
        return Integer.toString(Math.round(bw));
    }

    /**
     * <p>To populate form with.
     * Uses the test result if available, else the current setting
     * Adapted from ConfigNetHelper.
     * @return the outbound bandwidth limit in decimal KB/sec, rounded to an integer
     */
    public String getOutboundBurstRate() {
        float bw;
        long result = getUpBandwidth();
        if (result > 0) {bw = Math.max(MIN_UP_BW, BW_SCALE * result / 1000f);}
        else {bw = _context.bandwidthLimiter().getOutboundBurstKBytesPerSecond() * 1.024f;}
        return Integer.toString(Math.round(bw));
    }

    /**
     * <p>Copied from ConfigNetHelper.
     * @return the inbound burst rate in bits per second and the per-month maximum
     */
    public String getInboundBurstRateBits() {
        return kbytesToBits(_context.bandwidthLimiter().getInboundBurstKBytesPerSecond());
    }

    /**
     * <p>Copied from ConfigNetHelper.
     * @return the outbound burst rate in bits per second and the per-month maximum
     */
    public String getOutboundBurstRateBits() {
        return kbytesToBits(_context.bandwidthLimiter().getOutboundBurstKBytesPerSecond());
    }

    /**
     * <p>Copied from ConfigNetHelper.
     * @return the shared bandwidth in bits per second and the per-month maximum
     */
    public String getShareRateBits() {return kbytesToBits(getShareBandwidth());}

    /**
     * <p>Copied from ConfigNetHelper.
     * @param kbytes the bandwidth in KB/sec, where 1 KB is 1024 bytes
     * @return the rate in bits per second, plus the per-month byte maximum
     */
    private String kbytesToBits(float kbytes) {
        return DataHelper.formatSize2Decimal((long) (kbytes * (8 * 1024))) + _t("bits per second") +
               "; " +
               _t("{0}Bytes per month maximum", DataHelper.formatSize2Decimal((long) (kbytes * (1024L * 60 * 60 * 24 * 31))));
    }

    /**
     * <p>Adapted from ConfigNetHelper.
     * @return in binary KBytes per second
     */
    public int getShareBandwidth() {
        float irateKBps;
        float orateKBps;
        long result = getDownBandwidth();
        if (result > 0) {irateKBps = Math.max(MIN_DOWN_BW, BW_SCALE * result / 1024f);}
        else {irateKBps = _context.bandwidthLimiter().getInboundKBytesPerSecond();}
        result = getUpBandwidth();
        if (result > 0) {orateKBps = Math.max(MIN_UP_BW, BW_SCALE * result / 1024f);}
        else {orateKBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond();}
        if (irateKBps < 0 || orateKBps < 0) {return ConfigNetHelper.DEFAULT_SHARE_KBPS;}
        double pct = _context.router().getSharePercentage();
        return (int) (pct * Math.min(irateKBps, orateKBps));
    }

    /**
     * <p>Start the test. Called from the Handler.
     * @return whether the test was started; false if one is already running
     */
    synchronized boolean startNDT() {
        if (_mlab.isRunning() || _listener != null && !_listener.isComplete()) {
            return false;
        }
        TestListener lsnr = new TestListener();
        _runner = _mlab.runNDT(lsnr);
        boolean rv = _runner != null;
        if (!rv) {
            Map<String, Object> map = new HashMap<>(2);
            lsnr.complete(map);
        }
        _listener = lsnr; // replace the old listener
        return rv;
    }

    /**
     * <p>Cancel the test. Called from the Handler.
     * @return whether a running test was cancelled
     */
    synchronized boolean cancelNDT() {
        if (!_mlab.isRunning()) {return false;}
        boolean rv = _runner != null;
        if (rv) {
            _runner.cancel();
            _runner = null;
        }
        return rv;
    }

    /** <p>Test results. */
    private static class TestListener implements MLabRunner.ToolListener {
        /** <p>Receives the setup wizard's speed test results. */
        private TestListener() {}
        /** <p>Summary line of the finished test. */
        private String _summary;
        /** <p>Detail text of the finished test. */
        private String _detail;
        /** <p>The raw results of the finished test, by name. */
        private Map<String, Object> _results;
        /**
         * <p>Store the progress line the speed test reports.
         */
        public synchronized void reportSummary(String str) {_summary = str;}
        /**
         * <p>Store the detail text the speed test reports.
         */
        public synchronized void reportDetail(String str) {_detail = str;}
        /**
         * <p>Store the final results, marking the run finished.
         */
        public synchronized void complete(Map<String, Object> results) {_results = results;}
        /**
         * <p>Whether the wizard finished.
         *
         * @return whether the run has finished and stored its results
         */
        public synchronized boolean isComplete() {return _results != null;}
        /**
         * <p>One-line wizard result.
         *
         * @return the progress line reported by the test, or null before it starts
         */
        public synchronized String getSummary() {return _summary;}
        /**
         * <p>Detailed wizard result.
         *
         * @return the detail text reported by the test, or null before it starts
         */
        public synchronized String getDetail() {return _detail;}
        /**
         * <p>Wizard results as a map.
         *
         * @return the result map, or null until the run completes
         */
        public synchronized Map<String, Object> getResults() {return _results;}
    }

}
