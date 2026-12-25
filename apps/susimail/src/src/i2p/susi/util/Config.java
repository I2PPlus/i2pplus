// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;

/**
 * <p>Static configuration manager.
 * Warning: Not suitable for multiple applications or prefixes.
 */
public class Config {
    /** <p>Creates an empty config. */
    public Config() {}

    /** <p>Defaults shipped with the webmail. */
    private static Properties properties;
    /** <p>Values the user has set. */
    private static Properties config;
    /** <p>Prefix naming this component's properties. */
    private static String configPrefix;

    /**
     * <p>Get a property by name, checking system properties first,
     * then the config file, then the default properties.
     *
     * @param name the property name (prefix will be added if set)
     * @return the property value, or null if not found
     */
    public synchronized static String getProperty( String name ) {
        if( configPrefix != null )
            name = configPrefix + name;

        String result = null;

        if( properties == null ) {
            reloadConfiguration();
        }

        result = System.getProperty( name );

        if( result != null )
            return result;

        if( config != null ) {
            result = config.getProperty( name );
            if( result != null )
                return result;
        }

        result = properties.getProperty( name );

        return result;
    }

    /**
     * <p>Don't bother showing a reload config button if this returns false.
     *
     * @return true if the config file exists
     * @since 0.9.13
     */
    public synchronized static boolean hasConfigFile() {
        File cfg = new File(I2PAppContext.getGlobalContext().getConfigDir(), "susimail.config");
        return cfg.exists();
    }

    /**
     * <p>Reload the configuration from the properties resource and the
     * susimail.config file in the config directory.
     */
    public synchronized static void reloadConfiguration() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        Log log = ctx.logManager().getLog(Config.class);
        Properties props = loadDefaults("/susimail.properties");
        if (props != null) {
            properties = props;
        } else {
            if (properties == null)
                properties = new Properties();
            log.error("Loading the shipped webmail defaults failed -> Resource not found" +
                      "\n* Resource: WEB-INF/classes/susimail.properties");
        }
        try {
            File cfg = new File(I2PAppContext.getGlobalContext().getConfigDir(), "susimail.config");
            if (cfg.exists()) {
                config = new OrderedProperties();
                DataHelper.loadProps(config, cfg);
            }
        } catch (IOException e) {
            log.error("Reading susimail.config failed -> Keeping the shipped defaults", e);
        }
    }

    /**
     * <p>Stand in for the properties resource, for tests only. The resource is
     * found through the class loader, so a test cannot point it at a fixture
     * without one; this sets the same field the resource feeds.
     *
     * @param defaults the defaults to put in force, null to clear them
     * @since 0.9.72+
     */
    public synchronized static void setShippedDefaultsForTest(Properties defaults) {
        properties = defaults;
    }

    /**
     * <p>Loads a properties resource from the classpath.
     *
     * <p>{@code getResourceAsStream()} returns null for a missing resource, and
     * {@code Properties.load()} takes that null and throws a
     * {@code NullPointerException} the {@code IOException} handler above never sees,
     * so a webapp packaged without its properties file failed every webmail page
     * with a 500 instead of running on its shipped defaults. Package-visible for
     * tests.
     *
     * @param resource absolute classpath resource name, starting with a slash
     * @return the properties read, or null when the resource is not there or could
     *         not be read
     * @since 0.9.72+
     */
    static Properties loadDefaults(String resource) {
        Properties props = new Properties();
        InputStream in = null;
        try {
            in = Config.class.getResourceAsStream(resource);
            if (in == null)
                return null;
            props.load(in);
            return props;
        } catch (IOException e) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Returns the properties, sorted, WITHOUT the prefix.
     *
     * @return the sorted properties, with the config prefix stripped
     * @since 0.9.13
     */
    public synchronized static Properties getProperties() {
        Properties rv = new OrderedProperties();
        if (properties != null) {
            if (configPrefix == null) {
                rv.putAll(properties);
            } else {
                for (Map.Entry<Object, Object> e : properties.entrySet()) {
                    String k = (String) e.getKey();
                    if (k.startsWith(configPrefix))
                        rv.put(k.substring(configPrefix.length()), e.getValue());
                }
            }
        }
        if (config != null) {
            if (configPrefix == null) {
                rv.putAll(config);
            } else {
                for (Map.Entry<Object, Object> e : config.entrySet()) {
                    String k = (String) e.getKey();
                    if (k.startsWith(configPrefix))
                        rv.put(k.substring(configPrefix.length()), e.getValue());
                }
            }
        }
        return rv;
    }

    /**
     * <p>Saves the properties. A property not in newProps will be removed but
     * will not override the default in the resource.
     *
     * @param newProps non-null WITHOUT the prefix
     * @throws IOException if the save fails
     * @since 0.9.13
     */
    public synchronized static void saveConfiguration(Properties newProps) throws IOException {
        Properties toSave = new OrderedProperties();
        for (Map.Entry<Object, Object> e : newProps.entrySet()) {
            Object k = e.getKey();
            if (configPrefix != null)
                k = configPrefix + k;
            toSave.put(k, e.getValue());
        }
        config = toSave;
        File cfg = new File(I2PAppContext.getGlobalContext().getConfigDir(), "susimail.config");
        DataHelper.storeProps(toSave, cfg);
    }

    /**
     * <p>Get a property by name with a default value.
     *
     * @param name the property name
     * @param defaultValue the value to return if the property is not found
     * @return the property value, or defaultValue if not found
     */
    public synchronized static String getProperty( String name, String defaultValue ) {
        String result = getProperty( name );
        return result != null ? result : defaultValue;
    }

    /**
     * <p>Get a property as an integer with a default value.
     *
     * @param name the property name
     * @param defaultValue the value to return if the property is not found or not a valid integer
     * @return the property value as an integer, or defaultValue
     */
    public synchronized static int getProperty( String name, int defaultValue ) {
        int result = defaultValue;

        String str = getProperty( name );

        if( str != null ) {
            try {
                result = Integer.parseInt( str );
            }
            catch( NumberFormatException nfe ) {
                result = defaultValue;
            }
        }
        return result;
    }

    /**
     * <p>Set the configuration key prefix. All property lookups will be
     * prefixed with this string followed by a dot (if not already present).
     * Static! Not for use by multiple applications!
     *
     * @param prefix the prefix to prepend to property names
     */
    public synchronized static void setPrefix( String prefix ) {
        configPrefix = prefix.endsWith( "." ) ? prefix : prefix + ".";
    }
}
