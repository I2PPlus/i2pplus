package net.i2p.router.web.helpers;

import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.i2p.data.DataHelper;
import net.i2p.router.web.CSSHelper;
import net.i2p.router.web.ConsolePasswordManager;
import net.i2p.router.web.FormHandler;
import net.i2p.router.web.RouterConsoleRunner;

/**
 * <p>Handles router console UI configuration and theme management.
 * Processes theme selection, mobile console settings, user management,
 * language settings, password configuration, and display preferences
 * for the router console interface.
 */
public class ConfigUIHandler extends FormHandler {
    /** <p>ConfigUIHandler default constructor. */
    public ConfigUIHandler() {
        super();
    }

    /** <p>Pattern of characters allowed in config keys. */
    private static final Pattern CONFIG_PATTERN = Pattern.compile("[a-zA-Z0-9_-]");
    /** <p>True if the form is to be saved. */
    private boolean _shouldSave;
    /** <p>True to allow theming of all pages. */
    private boolean _universalTheming;
    /** <p>True to force the mobile console. */
    private boolean _forceMobileConsole;
    /** <p>True to embed the apps in the console. */
    private boolean _embedApps;
    /** <p>True to display the Sora font. */
    private boolean _useSoraFont;
    /** <p>The name of the config being edited. */
    private String _config;

    @Override
    protected void processForm() {
        String action = resolveEffectiveAction(_action, _settings);
        if (_shouldSave) {saveChanges();}
        else if ("delusers".equals(action)) {delUser();}
        else if ("adduser".equals(action)) {addUser();}
    }

    /**
     * <p>Sets the save flag for configuration changes.
     *
     * @param moo the JSP form value; any string, including null, enables the
     *            save
     */
    public void setShouldsave(String moo) {_shouldSave = true;}
    /**
     * <p>Enables universal theming support.
     *
     * @param baa the JSP form value; any string, including null, enables
     *            universal theming
     */
    public void setUniversalTheming(String baa) {_universalTheming = true;}
    /**
     * <p>Forces the mobile console interface.
     *
     * @param baa the JSP form value; any string, including null, forces the
     *            mobile console
     */
    public void setForceMobileConsole(String baa) {_forceMobileConsole = true;}
    /**
     * <p>Enables embedded application display.
     *
     * @param baa the JSP form value; any string, including null, enables
     *            embedded application display
     */
    public void setEmbedApps(String baa) {_embedApps = true;}
    /**
     * <p>Enables Sora font usage.
     *
     * @param baa the JSP form value; any string, including null, enables the
     *            Sora font
     */
    public void setUseSoraFont(String baa) {_useSoraFont = true;}
    /**
     * <p>Sets the theme name for configuration.
     *
     * @param val the theme name
     */
    public void setTheme(String val) {_config = val;}

    /** <p>Note - lang change is handled in {@link CSSHelper} but we still need to save it here. */
    private void saveChanges() {
        if (_config == null || _config.length() <= 0) {return;}
        if (!CONFIG_PATTERN.matcher(_config).replaceAll("").isEmpty()) {
            addFormError(_t("Cannot save theme choice, theme name has illegal characters"), true);
            return;
        }
        Map<String, String> changes = new HashMap<>();
        List<String> removes = new ArrayList<>();
        String oldTheme = _context.getProperty(CSSHelper.PROP_THEME_NAME, CSSHelper.DEFAULT_THEME);
        boolean oldForceMobileConsole = _context.getBooleanProperty(CSSHelper.PROP_FORCE_MOBILE_CONSOLE);

        if (_config.equals("default")) {removes.add(CSSHelper.PROP_THEME_NAME);} // obsolete
        else {changes.put(CSSHelper.PROP_THEME_NAME, _config);}

        if (_universalTheming) {changes.put(CSSHelper.PROP_UNIVERSAL_THEMING, "true");}
        else {removes.add(CSSHelper.PROP_UNIVERSAL_THEMING);}

        if (_forceMobileConsole) {changes.put(CSSHelper.PROP_FORCE_MOBILE_CONSOLE, "true");}
        else {removes.add(CSSHelper.PROP_FORCE_MOBILE_CONSOLE);}

        if (_embedApps) {changes.put(CSSHelper.PROP_EMBED_APPS, "true");}
        else {removes.add(CSSHelper.PROP_EMBED_APPS);}

        if (_useSoraFont) {changes.put(CSSHelper.PROP_ENABLE_SORA_FONT, "true");}
        else {removes.add(CSSHelper.PROP_ENABLE_SORA_FONT);}

        boolean ok = _context.router().saveConfig(changes, removes);
        if (ok) {
            if (!oldTheme.equals(_config)) {
                addFormNoticeNoEscape(_t("Theme change saved."), true);
                updateLoginTheme(_config);
            }
            if (oldForceMobileConsole != _forceMobileConsole) {addFormNoticeNoEscape(_t("Mobile console option saved."), true);}
        } else {
            addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs."), true);
        }
    }

    /** <p>Adds a console user from the form. */
    private void addUser() {
        String name = getJettyString("name");
        if (name == null || name.length() <= 0) {
            addFormError(_t("No user name entered"), true);
            return;
        }
        // XSS filters # and ; but not =
        // We store the username as the part of an option key, so we can't handle '='
        if (name.contains("=")) {
            addFormError(_t("User name may not contain '='"), true);
            return;
        }
        byte[] b1 = DataHelper.getUTF8(name);
        byte[] b2 = DataHelper.getASCII(name);
        if (!DataHelper.eq(b1, b2)) {
            addFormError(_t("Warning: User names outside the ISO-8859-1 character set are not recommended. Support is not standardized and varies by browser."), true);
        }
        String pw = getJettyString("nofilter_pw");
        if (pw == null || pw.length() <= 0) {
            addFormError(_t("No password entered"), true);
            return;
        }
        if (pw.length() < 8) {
            addFormError(_t("Password must be at least 8 characters"), true);
            return;
        }
        ConsolePasswordManager mgr = new ConsolePasswordManager(_context);
        // rfc 2617
        if (mgr.saveMD5(RouterConsoleRunner.PROP_CONSOLE_PW, RouterConsoleRunner.JETTY_REALM, name, pw)) {
            if (!_context.getBooleanProperty(RouterConsoleRunner.PROP_PW_ENABLE))
                _context.router().saveConfig(RouterConsoleRunner.PROP_PW_ENABLE, "true");
            addFormNotice(_t("Added user {0}", name), true);
            addFormNotice(_t("To recover from a forgotten or non-working password, stop I2P, edit the file {0}, delete the line {1}, and restart I2P.",
                             _context.router().getConfigFilename(), RouterConsoleRunner.PROP_PW_ENABLE + "=true"), true);
            addFormError(_t("Restart required to take effect"), true);
        } else {
            addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs."), true);
        }
    }

    /** <p>Deletes a console user from the form. */
    private void delUser() {
        ConsolePasswordManager mgr = new ConsolePasswordManager(_context);
        boolean success = false;
        for (Object o : _settings.keySet()) {
            if (!(o instanceof String)) {continue;}
            String k = (String) o;
            if (!k.startsWith("delete_")) {continue;}
            k = k.substring(7);
            if (mgr.remove(RouterConsoleRunner.PROP_CONSOLE_PW, k)) {
                addFormNotice(_t("Removed user {0}", k), true);
                success = true;
            } else {
                addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs."), true);
            }
        }
        if (success) {addFormError(_t("Restart required to take effect"), true);}
    }

    /**
     * <p>Updates the theme of the login page.
     *
     * @param theme the new theme name
     */
    private void updateLoginTheme(String theme) {
        File themeFile = new File(_context.getBaseDir(), "docs/themes/login/theme.txt");
        try {
            themeFile.getParentFile().mkdirs();
            try (BufferedWriter fw = new BufferedWriter(new OutputStreamWriter(new BufferedOutputStream(new FileOutputStream(themeFile)), StandardCharsets.UTF_8))) {
                fw.write(theme);
            }
        } catch (IOException e) {
            _log.error("Failed to update login theme file", e);
        }
    }

}
