/*
 * This file is part of SusDNS project for I2P
 * License: GPL2 or later
 */

package i2p.susi.dns;

import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;

/**
 * <p>Holds methods common to several Beans.
 * @since 0.9.1
 */
public class BaseBean {
    /** <p>The I2P application context. */
    protected final I2PAppContext _context;
    /** <p>The configuration properties. */
    protected final Properties properties;
    /** <p>The current action. */
    protected String action;
    /** <p>The last serial number for CSRF. */
    protected String lastSerial;
    /** <p>The serial number. */
    protected String serial;
    /** <p>The HTTP method. */
    protected String method;
    /** <p>When the config file was last loaded. */
    private long configLastLoaded;
    /** <p>Config key of the private address book. */
    private static final String PRIVATE_BOOK = "private_addressbook";
    /** <p>Default name of the private address book, in the addressbook directory. */
    private static final String DEFAULT_PRIVATE_BOOK = "privatehosts.txt";
    /** <p>Router console key of the theme name. */
    private static final String RC_PROP_THEME_NAME = "routerconsole.theme";
    /** <p>Addressbook key of the theme name. */
    private static final String PROP_THEME_NAME = "theme";
    /** <p>The theme used by default. */
    private static final String DEFAULT_THEME = "dark";
    /** <p>Base path of the theme files. */
    private static final String BASE_THEME_PATH = "/themes/susidns/";
    /** <p>Property for password enable. */
    public static final String PROP_PW_ENABLE = "routerconsole.auth.enable";
    /** <p>Config key enabling the Sora font. */
    private static final String RC_PROP_ENABLE_SORA_FONT = "routerconsole.displayFontSora";
    /** <p>Name of the addressbook config file. */
    private static final String CONFIG_FILE = "config.txt";

    /**
     * <p>Default constructor. Initializes the I2P context and properties.
     */
    public BaseBean() {
        _context = I2PAppContext.getGlobalContext();
        properties = new OrderedProperties();
    }

    /**
     * <p>Returns the addressbook directory.
     * @return the addressbook directory
     * @since 0.9.13 moved from <code>ConfigBean</code>.addressbookPrefix
     */
    protected File addressbookDir() {return _context.getAddressbookDir();}

    /**
     * <p>The addressbook configuration file.
     * @return the file, which may not exist
     * @since 0.9.13 moved from ConfigBean.configFileName
     */
    protected File configFile() {return new File(addressbookDir(), CONFIG_FILE);}

    /**
     * <p>Loads the configuration if needed.
     */
    protected void loadConfig() {
        synchronized (BaseBean.class) {
            long currentTime = System.currentTimeMillis();
            if (!properties.isEmpty() &&  currentTime - configLastLoaded < 10000 ) {return;}
            reload();
        }
    }

    /**
     * <p>Reloads the configuration from file.
     * @since 0.9.13 moved from ConfigBean
     */
    protected void reload() {
        try {
            synchronized (BaseBean.class) {
                properties.clear();
                DataHelper.loadProps(properties, configFile()); // use loadProps to trim
                if (properties.getProperty(PRIVATE_BOOK) == null) { // added in 0.5, for compatibility with 0.4 config.txt
                    properties.setProperty(PRIVATE_BOOK, DEFAULT_PRIVATE_BOOK);
                }
                // migrate from I2P
                String master = properties.getProperty("master_addressbook");
                if (master != null) {
                    properties.setProperty("master_addressbook", master);
                    properties.remove("local_addressbook");
                }
                configLastLoaded = System.currentTimeMillis();
            }
        }
        catch (IOException e) {warn(e);}
    }

    /**
     * <p>Returns the theme path.
     * @return the theme path
     * @since 0.9.1
     */
    public String getTheme() {
        loadConfig();
        String url = BASE_THEME_PATH;
        // Fetch routerconsole theme (or use our default if it doesn't exist)
        String theme = _context.getProperty(RC_PROP_THEME_NAME, DEFAULT_THEME);
        // Apply any override
        theme = properties.getProperty(PROP_THEME_NAME, theme);
        // Ensure that theme exists
        String[] themes = getThemes();
        boolean themeExists = false;
        for (int i = 0; i < themes.length; i++) {
            if (themes[i].equals(theme)) {
                themeExists = true;
                break;
            }
        }
        if (!themeExists) {theme = DEFAULT_THEME;}
        url += theme + "/";
        return url;
    }

    /**
     * <p>The configured console theme name.
     * @return the theme name, never null, falling back to the default theme
     * @since 0.9.64+
     */
    public String getThemeName() {
        loadConfig();
        String theme = _context.getProperty(RC_PROP_THEME_NAME, DEFAULT_THEME);
        theme = properties.getProperty(PROP_THEME_NAME, theme);
        String[] themes = getThemes();
        boolean themeExists = false;
        for (int i = 0; i < themes.length; i++) {
            if (themes[i].equals(theme)) {themeExists = true; break;}
        }
        if (!themeExists) {theme = DEFAULT_THEME;}
        return theme;
    }

    /**
     * <p>Get all themes.
     * @return String[] -- Array of all the themes found.
     * @since 0.9.2
     */
    public String[] getThemes() {
            String[] themes;
            File dir = new File(_context.getBaseDir(), "docs/themes/susidns");
            FileFilter fileFilter = new FileFilter() { public boolean accept(File file) { return file.isDirectory(); } };
            File[] dirnames = dir.listFiles(fileFilter);
            if (dirnames != null) {
                List<String> th = new ArrayList<>(dirnames.length);
                for (int i = 0; i < dirnames.length; i++) {
                    String name = dirnames[i].getName();
                    th.add(name);
                }
                themes = th.toArray(new String[th.size()]);
            } else {themes = new String[0];}
            return themes;
    }

    /**
     * <p>Checks if Sora font should be used.
     * @return true if Sora font is enabled
     * @since 0.9.59+
     */
    public boolean useSoraFont() {return _context.getBooleanProperty(RC_PROP_ENABLE_SORA_FONT);}

    /**
     * <p>Determine if a user-provided override.css file is active.
     * @return true if override.css is active
     * @since 0.9.65+
     */
    public boolean isOverrideCssActive() {
        String slash = String.valueOf(java.io.File.separatorChar);
        String themeBase = _context.getBaseDir().getAbsolutePath() + slash + "docs" + slash + "themes" +
                           slash + "susidns" + slash + getThemeName() + slash;
        File overrideCss = new File(themeBase + "override.css");
        return overrideCss.exists();
    }

    /**
     * <p>Get the action.
     * @return the action requested by the current request
     * @since 0.9.13 moved from subclasses
     */
    public String getAction() {return action;}

    /**
     * <p>Sets the action. HTML is stripped from the value.
     * @param action the action string
     * @since 0.9.13 moved from subclasses
     */
    public void setAction(String action) {this.action = DataHelper.stripHTML(action);}

    /**
     * <p>Generate a new random serial for CSRF protection and clear the pending action.
     * @return a new serial number
     * @since 0.9.13 moved from subclasses
     */
    public String getSerial() {
        lastSerial = Long.toString(_context.random().nextLong());
        action = null;
        return lastSerial;
    }

    /**
     * <p>Sets the serial. HTML is stripped from the value.
     * @param serial the serial number
     * @since 0.9.13 moved from subclasses
     */
    public void setSerial(String serial) {this.serial = DataHelper.stripHTML(serial);}

    /**
     * <p>The serial number the forms of the page that was just rendered carry, or
     * null if this session has not rendered a page yet. {@link #getSerial()}
     * replaces it with a fresh one for the next page, so a page that dispatches
     * an action of its own, outside {@code getMessages()}, has to read this
     * value before calling {@code getSerial()}.
     *
     * @return the nonce the previous page's forms were given, null if none yet
     * @since 0.9.72+
     */
    public String getLastSerial() {return lastSerial;}

    /**
     * <p>Whether a request may run an action at all: it has to have arrived by POST
     * and to carry the nonce the page holding its form was given. A session that
     * has not rendered a page has no nonce to match, so the request that creates
     * a session can never run an action - which is what stops a form posted by
     * another site, arriving with no session and no nonce, from writing into the
     * address book.
     *
     * @param serial the nonce the request carries, null if it carries none
     * @param lastSerial the nonce issued for the previous page, from
     *                   {@link #getLastSerial()}, null if none
     * @param method the HTTP method the request arrived by
     * @return true if the action may run
     * @since 0.9.72+
     */
    public static boolean isAuthorizedAction(String serial, String lastSerial, String method) {
        return "POST".equals(method) && lastSerial != null && lastSerial.equals(serial);
    }

    /**
     * <p>Store the HTTP method.
     * @param method the HTTP method
     * @since 0.9.65
     */
    public void storeMethod(String method) {this.method = method;}

    /**
     * <p>Translate a string.
     * @param s the string to translate
     * @return the translated string
     * @since 0.9.13 moved from subclasses
     */
    protected static String _t(String s) {return Messages.getString(s);}

    /**
     * <p>Translate a string with one parameter.
     * @param s the string to translate
     * @param o the value substituted for the placeholder in s
     * @return the translated string
     * @since 0.9.13 moved from subclasses
     */
    protected static String _t(String s, Object o) {return Messages.getString(s, o);}

    /**
     * <p>Translate a string with two parameters.
     * @param s the string to translate
     * @param o the first parameter
     * @param o2 the second parameter
     * @return the translated string
     * @since 0.9.13 moved from subclasses
     */
    protected static String _t(String s, Object o, Object o2) {return Messages.getString(s, o, o2);}

    /**
     * <p>Translate a string with plural form (ngettext).
     * @param s the singular form
     * @param p the plural form
     * @param n the number of items, which selects the singular or plural form
     * @return the translated string
     * @since 0.9.13 moved from subclasses
     */
    protected static String ngettext(String s, String p, int n) {return Messages.getString(n, s, p);}

    /**
     * <p>Log a debug message.
     * @param msg the message to log
     * @since 0.9.13 moved from Debug
     */
    protected void debug(String msg) {
        Log log = _context.logManager().getLog(getClass());
        if (log.shouldDebug()) {log.debug(msg);}
    }

    /**
     * <p>Log a warning message.
     * @param t the throwable to log
     * @since 0.9.13 moved from Debug
     */
    protected void warn(Throwable t) {
        Log log = _context.logManager().getLog(getClass());
        if (log.shouldWarn()) {log.warn("SusiDNS", t);}
    }

}
