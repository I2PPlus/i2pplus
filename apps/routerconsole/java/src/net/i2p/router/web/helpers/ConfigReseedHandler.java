package net.i2p.router.web.helpers;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.i2p.router.networkdb.reseed.ReseedChecker;
import net.i2p.router.networkdb.reseed.Reseeder;
import net.i2p.router.web.FormHandler;
import net.i2p.router.web.Messages;

/**
 * <p>Handler for reseed configuration form processing.
 * @since 0.8.3
 */
public class ConfigReseedHandler extends FormHandler {
    /**
     * <p>Construct a new ConfigReseedHandler.
     */
    public ConfigReseedHandler() {}
    /** <p>Reseed URLs the form set, by name. */
    private final Map<String, String> changes = new HashMap<>();
    /** <p>Reseed URL names the form cleared. */
    private final List<String> removes = new ArrayList<>();

    @Override
    protected void processForm() {

        ReseedChecker checker = _context.netDb().reseedChecker();
        if (_action.equals(_t("Reseed now"))) {
            //saveChanges();
            if (!checker.requestReseed()) {
                addFormError(_t("Reseeding is already in progress") + "!", true);
                addCheckerStatus(checker);
            } else {
                // skip the nonce checking in ReseedHandler
                addFormNotice(_t("Starting reseed process") + ", " + _t("check sidebar for status."), true);
            }
        } else if (_action.equals(_t("Reseed from URL"))) {
            // threaded
            String val = getJettyString("url");
            if (val != null)
                val = val.trim();
            if (val == null || val.isEmpty()) {
                addFormError(_t("No URL specified. Please supply a valid reseed URL."), true);
                return;
            }
            URI url;
            try {
                url = new URI(val);
            } catch (URISyntaxException mue) {
                addFormError(_t("Bad URL {0}", val), true);
                return;
            }
            try {
                if (!checker.requestReseed(url)) {
                    addFormError(_t("Reseeding is already in progress") + "!", true);
                    addCheckerStatus(checker);
                } else {
                    // wait a while for completion but not forever
                    for (int i = 0; i < 40; i++) {
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        if (!checker.inProgress())
                            break;
                    }
                    if (!addCheckerStatus(checker)) {
                        if (checker.inProgress()) {
                            addFormNotice(_t("Reseed in progress, check summary bar for status").replace("summary bar", "sidebar") + ".", true);
                        } else {
                            addFormNotice(_t("Reseed complete, check summary bar for status").replace("summary bar", "sidebar") + ".", true);
                        }
                    }
                }
            } catch (IllegalArgumentException iae) {
                addFormError(_t("Bad URL {0}", val) + " - " + iae.getLocalizedMessage());
            }
        } else if (_action.equals(_t("Reseed from file"))) {
            // inline
            InputStream in = _requestWrapper.getInputStream("file");
            try {
                // non-null but zero bytes if no file entered, don't know why
                if (in == null || in.available() <= 0) {
                    addFormError(_t("No file specified. Please select a valid .zip or .su3 file to reseed from."), true);
                    return;
                }
                int count = checker.requestReseed(in);
                if (count <= 0) {
                    addFormError(_t("Reseed from file failed"), true);
                    addCheckerStatus(checker);
                } else {
                    addFormNotice(ngettext("Reseed successful, loaded {0} router info from file" + ".",
                                           "Reseed successful, loaded {0} router infos from file" + ".",
                                           count), true);
                }
            } catch (IOException ioe) {
                addFormError(_t("Reseed from file failed") + " - " + ioe.getMessage(), true);
                addCheckerStatus(checker);
            } finally {
                // it's really a ByteArrayInputStream but we'll play along...
                if (in != null)
                    try { in.close(); } catch (IOException ioe) { /* ignored */ }
            }
        } else if (_action.equals(_t("Save changes"))) {
            saveChanges();
        } else if (_action.equals(_t("Reset URL list"))) {
            resetUrlList();
        }
    }

    /**
     * <p>Add checker error or status messages to the form.
     *
     * @param checker the reseed checker whose error or status text is displayed
     * @return true if anything was output
     * @since 0.9.33
     */
    private boolean addCheckerStatus(ReseedChecker checker) {
        String error = checker.getError();
        if (!error.isEmpty()) {
            addFormErrorNoEscape(error);
            return true;
        }
        String status = checker.getStatus();
        if (!status.isEmpty()) {
            addFormNoticeNoEscape(status);
            return true;
        }
        return false;
    }

    /** <p>Replaces the form's URLs with the ones in the config. */
    private void resetUrlList() {
        if (_context.router().saveConfig(Reseeder.PROP_RESEED_URL, null))
            addFormNotice(_t("URL list reset successfully"), true);
        else
            addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"), true);
    }

    /**
     * <p>Save a string reseed setting.
     *
     * @param config the reseed configuration property to change
     * @param param the form field name to read the value from, empty means remove
     * @since 0.8.9
     */
    private void saveString(String config, String param) {
        String val = getJettyString(param);
        if (val != null && !val.isEmpty())
            changes.put(config, val);
        else
            removes.add(config);
    }

    /**
     * <p>Save a boolean reseed setting.
     *
     * @param config the reseed configuration property to change
     * @param param the form field name, true if the field is present in the request
     * @since 0.8.9
     */
    private void saveBoolean(String config, String param) {
        boolean val = getJettyString(param) != null;
        changes.put(config, Boolean.toString(val));
    }

    /** <p>Writes the submitted URLs into the config. */
    private void saveChanges() {
        saveString(Reseeder.PROP_PROXY_PORT, "port");
        saveString(Reseeder.PROP_PROXY_HOST, "host");
        saveString(Reseeder.PROP_PROXY_USERNAME, "username");
        saveString(Reseeder.PROP_PROXY_PASSWORD, "password");
        saveBoolean(Reseeder.PROP_PROXY_AUTH_ENABLE, "auth");
        saveString(Reseeder.PROP_SPROXY_PORT, "sport");
        saveString(Reseeder.PROP_SPROXY_HOST, "shost");
        saveString(Reseeder.PROP_SPROXY_USERNAME, "susername");
        saveString(Reseeder.PROP_SPROXY_PASSWORD, "spassword");
        saveBoolean(Reseeder.PROP_SPROXY_AUTH_ENABLE, "sauth");
        String url = getJettyString("reseedURL");
        if (url != null) {
            url = url.trim().replace("\r\n", ",").replace("\n", ",");
            if (url.length() <= 0) {
                addFormNotice("Restoring default URLs");
                removes.add(Reseeder.PROP_RESEED_URL);
            } else {
                changes.put(Reseeder.PROP_RESEED_URL, url);
            }
        }
        String mode = getJettyString("mode");
        boolean req = "1".equals(mode);
        boolean disabled = "2".equals(mode);
        changes.put(Reseeder.PROP_SSL_REQUIRED,
                                           Boolean.toString(req));
        changes.put(Reseeder.PROP_SSL_DISABLE,
                                           Boolean.toString(disabled));
        saveBoolean(Reseeder.PROP_PROXY_ENABLE, "enable");
        String pmode = getJettyString("pmode");
        boolean senable = pmode != null && !pmode.isEmpty();
        changes.put(Reseeder.PROP_SPROXY_ENABLE, Boolean.toString(senable));
        saveString(Reseeder.PROP_SPROXY_TYPE, "pmode");
        // SOCKS 4 has no credential exchange, and SSLEepGet refuses to connect
        // through a SOCKS 4 proxy when credentials are set, so this combination
        // stops reseeding entirely - say so here, not an hour later in the logs.
        if (Reseeder.proxyAuthUnsupported(pmode, getJettyString("sauth") != null)) {
            changes.put(Reseeder.PROP_SPROXY_AUTH_ENABLE, "false");
            addFormError(_t("Proxy authentication requires SOCKS 5 - SOCKS 4 has no password field, so authentication is not enabled"), true);
        }
        if (_context.router().saveConfig(changes, removes))
            addFormNotice(_t("Configuration saved successfully."));
        else
            addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"), true);
    }

    /**
     * <p>Translate a message with plural forms.
     *
     * @param s the singular form
     * @param p the plural form
     * @param n the count for plural selection
     * @return the translated string
     * @since 0.9.19
     */
    public String ngettext(String s, String p, int n) {
        return Messages.getString(n, s, p, _context);
    }
}
