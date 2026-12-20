package net.i2p.router.web;

import static net.i2p.update.UpdateType.*;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import net.i2p.I2PAppContext;
import net.i2p.crypto.TrustedUpdate;
import net.i2p.data.DataHelper;
import net.i2p.router.update.ConsoleUpdateManager;
import net.i2p.util.FileUtil;
import net.i2p.util.PortMapper;

/**
 * <p>Handler for router update configuration.
 */
public class ConfigUpdateHandler extends FormHandler {
    /** <p>ConfigUpdateHandler default constructor. */
    public ConfigUpdateHandler() {
        super();
    }

    /** <p>The URL of the news feed. */
    private String _newsURL;
    /** <p>Interval between the update checks. */
    private long _refreshFrequency;
    /** <p>The URL of the update stream. */
    private String _updateURL;
    /** <p>The policy for applying the updates. */
    private String _updatePolicy;
    /** <p>The proxy host for the downloads. */
    private String _proxyHost;
    /** <p>The proxy port for the downloads. */
    private String _proxyPort;
    /** <p>True to download updates through the proxy. */
    private boolean _updateThroughProxy;
    /** <p>True to fetch the news through the proxy. */
    private boolean _newsThroughProxy;
    /** <p>The signing keys trusted for the updates. */
    private String _trustedKeys;
    /** <p>True to accept the unsigned updates. */
    private boolean _updateUnsigned;
    /** <p>The URL of the i2pzip update stream. */
    private String _zipURL;
    /** <p>True to follow the development stream. */
    private boolean _updateDevSU3;
    /** <p>The URL of the development stream. */
    private String _devSU3URL;

    /** <p>Property for news URL. */
    public static final String PROP_NEWS_URL = "router.newsURL";
    /**
     * <p>Current default, i2pnews.i2p, run by echelon
     * <p>
     * NOTE: If you change, also change in Android:
     * app/src/main/java/net/i2p/android/apps/NewsFetcher.java.
     */
    public static final String DEFAULT_NEWS_URL_SU3 = "http://tc73n4kivdroccekirco7rhgxdg5f3cjvbaapabupeyzrqwv5guq.b32.i2p/news.su3";
    /** <p>Property for news refresh frequency. */
    public static final String PROP_REFRESH_FREQUENCY = "router.newsRefreshFrequency";
    /** <p>Default refresh frequency (36 hours). */
    public static final long DEFAULT_REFRESH_FREQ = 36*60*60*1000L;
    /** <p>Default refresh frequency as String. */
    public static final String DEFAULT_REFRESH_FREQUENCY = Long.toString(DEFAULT_REFRESH_FREQ);
    /** <p>Property for update policy. */
    public static final String PROP_UPDATE_POLICY = "router.updatePolicy";
    /** <p>Default update policy. */
    public static final String DEFAULT_UPDATE_POLICY = "notify";
    /**
     * <p>Property allowing a package-managed install to fetch and install updates
     * from the console anyway. Off by default, so a router installed by a package
     * manager leaves updating to that package manager until the operator opts it
     * in. Ignored on any other install, where the console has always been in charge.
     *
     * @since 0.9.72+
     */
    public static final String PROP_UPDATE_FROM_CONSOLE = "router.updateFromConsole";
    /** <p>Property for update through proxy. */
    public static final String PROP_SHOULD_PROXY = "router.updateThroughProxy";
    /** <p>Default for update through proxy. */
    public static final boolean DEFAULT_SHOULD_PROXY = true;
    /**
     * <p>Property for fetching news through proxy.
     * @since 0.9.9
     */
    public static final String PROP_SHOULD_PROXY_NEWS = "router.fetchNewsThroughProxy";
    /**
     * <p>Default for fetching news through proxy.
     * @since 0.9.9
     */
    public static final boolean DEFAULT_SHOULD_PROXY_NEWS = true;
    /** <p>Property for update proxy host. */
    public static final String PROP_PROXY_HOST = "router.updateProxyHost";
    /** <p>Default proxy host. */
    public static final String DEFAULT_PROXY_HOST = "127.0.0.1";
    /** <p>Property for update proxy port. */
    public static final String PROP_PROXY_PORT = "router.updateProxyPort";
    /** <p>Default proxy port as int. */
    public static final int DEFAULT_PROXY_PORT_INT = 4444;
    /** <p>Default proxy port as String. */
    public static final String DEFAULT_PROXY_PORT = Integer.toString(DEFAULT_PROXY_PORT_INT);
    /** <p>Default false. */
    public static final boolean DEFAULT_UPDATE_UNSIGNED = true;
    /** <p>Property for unsigned update flag. */
    public static final String PROP_UPDATE_UNSIGNED = "router.updateUnsigned";
    /** <p>Default false - use for distros. */
    public static final String PROP_UPDATE_DISABLED = "router.updateDisabled";
    /** <p>No default. */
    public static final String PROP_ZIP_URL = "router.updateUnsignedURL";

    /** <p>Property for update URL. */
    public static final String PROP_UPDATE_URL = "router.updateURL";

    /**
     * <p>If true, offer development SU3 builds; default false.
     * @since 0.9.20
     */
    public static final String PROP_UPDATE_DEV_SU3 = "router.updateDevSU3";
    /**
     * <p>If true, the development SU3 URL; no default.
     * @since 0.9.20
     */
    public static final String PROP_DEV_SU3_URL = "router.updateDevSU3URL";

    /**
     * <p>These are only for .sud and .su2.
     * Do NOT use this for .su3.
     */
    public static final String DEFAULT_UPDATE_URL = "";

    /** <p>Directory holding the trusted SU3 signing certificates. */
    private static final String SU3_CERT_DIR = "certificates/router";

    /**
     * <p>Only enabled if we have trusted public key certificates installed.
     * @since 0.9.9
     */
    public static final boolean USE_SU3_UPDATE;
    static {
        String[] files = (new File(I2PAppContext.getGlobalContext().getBaseDir(), SU3_CERT_DIR)).list();
        USE_SU3_UPDATE = files != null && files.length > 0;
    }

    /** <p>Property for trusted update keys. */
    public static final String PROP_TRUSTED_KEYS = "router.trustedUpdateKeys";

    /**
     * <p>Convenience method for updaters.
     * @param ctx the context for retrieving configuration
     * @return the configured value, else the registered HTTP proxy, else the default
     * @since 0.8.13
     */
    public static int proxyPort(I2PAppContext ctx) {
        return ctx.getProperty(PROP_PROXY_PORT,
                               ctx.portMapper().getPort(PortMapper.SVC_HTTP_PROXY, DEFAULT_PROXY_PORT_INT));
    }

    @Override
    protected void processForm() {
        if (_action.equals(_t("Check for updates"))) {
            ConsoleUpdateManager mgr = UpdateHandler.updateManager(_context);
            if (mgr == null) {
                addFormError(_t("Update manager not registered, cannot check for updates") + "...");
                return;
            }
            if (mgr.isUpdateInProgress() || mgr.isCheckInProgress()) {
                addFormError(_t("Update or check already in progress") + "...");
                return;
            }

            boolean shouldProxy = _context.getProperty(PROP_SHOULD_PROXY_NEWS, DEFAULT_SHOULD_PROXY_NEWS);
            String proxyHost = _context.getProperty(PROP_PROXY_HOST, DEFAULT_PROXY_HOST);
            int proxyPort = proxyPort(_context);
            if (shouldProxy && proxyPort == ConfigUpdateHandler.DEFAULT_PROXY_PORT_INT &&
                proxyHost.equals(ConfigUpdateHandler.DEFAULT_PROXY_HOST) &&
                !_context.portMapper().isRegistered(PortMapper.SVC_HTTP_PROXY)) {
                addFormError(_t("HTTP client proxy tunnel must be running"));
                return;
            }

            boolean a1 = mgr.checkAvailable(NEWS, (long) 40*1000) != null;
            boolean a2 = false;
            boolean a3 = true;
            if ((!a1) && _updateDevSU3 && _devSU3URL != null && !_devSU3URL.isEmpty()) {
                a2 = mgr.checkAvailable(ROUTER_DEV_SU3, (long) 40*1000) != null;
            }
            if ((!a2) && _updateUnsigned && _zipURL != null && !_zipURL.isEmpty()) {
                a3 = mgr.checkAvailable(ROUTER_UNSIGNED, (long) 40*1000) != null;
            }
            if (a1 || a2 || a3) {
                if ((_updatePolicy == null) || (!_updatePolicy.equals("notify"))) {
                    addFormNotice(_t("Update available, attempting to download now") + "...");
                } else {addFormNotice(_t("Update available, click button on left to download"));}
            } else {addFormNotice(_t("No update available"));}
            return;
        }

        if (!_action.equals(_t("Save"))) {return;}

        Map<String, String> changes = new HashMap<>();

        if ((_newsURL != null) && (!_newsURL.isEmpty())) {
            if (_newsURL.startsWith("https"))
                _newsThroughProxy = false;
            String oldURL = ConfigUpdateHelper.getNewsURL(_context);
            if ((oldURL == null) || (!_newsURL.equals(oldURL))) {
                if (isAdvanced()) {
                    changes.put(PROP_NEWS_URL, _newsURL);
                    // this invalidates the news
                    changes.put(NewsHelper.PROP_LAST_CHECKED, "0");
                    addFormNotice(_t("Updating news URL to {0}", _newsURL));
                } else {addFormError("Changing news URL disabled");}
            }
        }

        if (_proxyHost != null && !_proxyHost.isEmpty() && !_proxyHost.equals(_t("internal"))) {
            String oldHost = _context.router().getConfigSetting(PROP_PROXY_HOST);
            if ((oldHost == null) || (!_proxyHost.equals(oldHost))) {
                changes.put(PROP_PROXY_HOST, _proxyHost);
                addFormNotice(_t("Updating proxy host to {0}", _proxyHost));
            }
        }

        if (_proxyPort != null && !_proxyPort.isEmpty() && !_proxyPort.equals(_t("internal"))) {
            String oldPort = _context.router().getConfigSetting(PROP_PROXY_PORT);
            if ((oldPort == null) || (!_proxyPort.equals(oldPort))) {
                changes.put(PROP_PROXY_PORT, _proxyPort);
                addFormNotice(_t("Updating proxy port to {0}", _proxyPort));
            }
        }

        if (!_context.getBooleanProperty(PROP_UPDATE_DISABLED)) {
            changes.put(PROP_UPDATE_UNSIGNED, Boolean.toString(_updateUnsigned));
            changes.put(PROP_UPDATE_DEV_SU3, Boolean.toString(_updateDevSU3));
        }

        if (isAdvanced()) {
            changes.put(PROP_SHOULD_PROXY_NEWS, Boolean.toString(_newsThroughProxy));
            if (!_context.getBooleanProperty(PROP_UPDATE_DISABLED)) {
                changes.put(PROP_SHOULD_PROXY, Boolean.toString(_updateThroughProxy));
            }
        }

        String oldFreqStr = _context.getProperty(PROP_REFRESH_FREQUENCY, DEFAULT_REFRESH_FREQUENCY);
        long oldFreq = DEFAULT_REFRESH_FREQ;
        try {oldFreq = Long.parseLong(oldFreqStr);} catch (NumberFormatException nfe) { /* ignored */ }
        if (_refreshFrequency != oldFreq) {
            changes.put(PROP_REFRESH_FREQUENCY, Long.toString(_refreshFrequency));
            addFormNoticeNoEscape(_t("Updating refresh frequency to {0}",
                            _refreshFrequency <= 0 ? _t("Never") : DataHelper.formatDuration2(_refreshFrequency)));
        }

        if ((_updatePolicy != null) && (!_updatePolicy.isEmpty())) {
            String oldPolicy = _context.router().getConfigSetting(PROP_UPDATE_POLICY);
            if ((oldPolicy == null) || (!_updatePolicy.equals(oldPolicy))) {
                changes.put(PROP_UPDATE_POLICY, _updatePolicy);
                addFormNotice(_t("Updating update policy to {0}", _updatePolicy));
            }
        }

        if ((_updateURL != null) && (!_updateURL.isEmpty())) {
            _updateURL = _updateURL.replace("\r\n", ",").replace("\n", ",");
            String oldURL = _context.router().getConfigSetting(PROP_UPDATE_URL);
            if ((oldURL == null) || (!_updateURL.equals(oldURL))) {
                changes.put(PROP_UPDATE_URL, _updateURL);
                addFormNotice(_t("Updating update URLs."));
            }
        }

        if ((_trustedKeys != null) && (!_trustedKeys.isEmpty())) {
            _trustedKeys = _trustedKeys.replace("\r\n", ",").replace("\n", ",");
            String oldKeys = new TrustedUpdate(_context).getTrustedKeysString();
            oldKeys = oldKeys.replace("\r\n", ",");
            if (!_trustedKeys.equals(oldKeys)) {
                // note that keys are not validated here and no console error message will be generated
                if (isAdvanced()) {
                    changes.put(PROP_TRUSTED_KEYS, _trustedKeys);
                    addFormNotice(_t("Updating trusted keys."));
                } else {addFormError("Changing trusted keys disabled");}
            }
        }

        if ((_zipURL != null) && (!_zipURL.isEmpty())) {
            String oldURL = _context.router().getConfigSetting(PROP_ZIP_URL);
            if ((oldURL == null) || (!_zipURL.equals(oldURL))) {
                changes.put(PROP_ZIP_URL, _zipURL);
                addFormNotice(_t("Updating unsigned update URL to {0}", _zipURL));
            }
        }

        if ((_devSU3URL != null) && (!_devSU3URL.isEmpty())) {
            String oldURL = _context.router().getConfigSetting(PROP_DEV_SU3_URL);
            if ((oldURL == null) || (!_devSU3URL.equals(oldURL))) {
                changes.put(PROP_DEV_SU3_URL, _devSU3URL);
                addFormNotice(_t("Updating signed development build URL to {0}", _devSU3URL));
            }
        }

        _context.router().saveConfig(changes, null);
    }

    /**
     * <p>Record the news URL to fetch.
     *
     * @param url the news URL
     */
    public void setNewsURL(String url) {_newsURL = url;}
    /**
     * <p>Record the interval between update checks.
     *
     * @param freq the interval in milliseconds; unparseable input is ignored
     */
    public void setRefreshFrequency(String freq) {
        try {_refreshFrequency = Long.parseLong(freq);}
        catch (NumberFormatException nfe) { /* ignored */ }
    }
    /**
     * <p>Record the update URL to fetch.
     *
     * @param url the update URL
     */
    public void setUpdateURL(String url) {_updateURL = url;}
    /**
     * <p>Record the policy to apply when an update is offered.
     *
     * @param policy the update policy
     */
    public void setUpdatePolicy(String policy) {_updatePolicy = policy;}
    /**
     * <p>Record the signing keys accepted for update verification.
     *
     * @param keys the trusted keys
     */
    public void setTrustedKeys(String keys) {_trustedKeys = keys;}
    /**
     * <p>Enable update proxying.
     *
     * @param foo ignored; this setter only ever turns the option on
     */
    public void setUpdateThroughProxy(String foo) {_updateThroughProxy = true;}
    /**
     * <p>Record the proxy host to fetch through.
     *
     * @param host the proxy host
     */
    public void setProxyHost(String host) {_proxyHost = host;}
    /**
     * <p>Record the proxy port to fetch through.
     *
     * @param port the proxy port
     */
    public void setProxyPort(String port) {_proxyPort = port;}
    /**
     * <p>Allow updates to be installed without a signature.
     *
     * @param foo ignored; this setter only ever turns the option on
     */
    public void setUpdateUnsigned(String foo) {_updateUnsigned = true;}
    /**
     * <p>Record the zip download URL used for unsigned updates.
     *
     * @param url the zip URL to download
     */
    public void setZipURL(String url) {_zipURL = url;}
    /**
     * <p>Set whether to fetch news through proxy.
     * @param foo ignored; the value only marks the setting as enabled
     * @since 0.9.9
     */
    public void setNewsThroughProxy(String foo) {_newsThroughProxy = true;}
    /**
     * <p>Set whether to update development SU3 builds.
     * @param foo ignored; the value only marks the setting as enabled
     * @since 0.9.20
     */
    public void setUpdateDevSU3(String foo) {_updateDevSU3  = true;}
    /**
     * <p>Set the development SU3 URL.
     * @param url the development SU3 zip URL to download
     * @since 0.9.20
     */
    public void setDevSU3URL(String url) {_devSU3URL = url;}

}
