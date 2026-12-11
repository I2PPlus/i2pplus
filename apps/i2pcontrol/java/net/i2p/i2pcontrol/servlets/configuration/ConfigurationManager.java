package net.i2p.i2pcontrol.servlets.configuration;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;

/**
 * <p>Manage the configuration of I2PControl.
 */
public class ConfigurationManager {
    /** <p>Name of the config file. */
    private final String CONFIG_FILE = "I2PControl.conf";
    /** <p>Name of the webapp default config file. */
    private final String WEBAPP_CONFIG_FILE = "i2pcontrol.config";
    /** <p>Where the config file is read and written. */
    private final File configLocation;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>True since settings changed without a save. */
    private boolean _changed;

    /** <p>Settings whose value is a string. */
    private final Map<String, String> stringConfigurations = new HashMap<>();
    /** <p>Settings whose value is a boolean. */
    private final Map<String, Boolean> booleanConfigurations = new HashMap<>();
    /** <p>Settings whose value is an integer. */
    private final Map<String, Integer> integerConfigurations = new HashMap<>();


    /**
     * <p>Chooses the config filename for the plugin or webapp case, then reads it.
     *
     * @param ctx the application context supplying the log manager
     * @param dir the directory the configuration file is read from
     * @param isPlugin true to read I2PControl.conf, false to read i2pcontrol.config
     */
    public ConfigurationManager(I2PAppContext ctx, File dir, boolean isPlugin) {
        _log = ctx.logManager().getLog(ConfigurationManager.class);
        if (isPlugin) {
            configLocation = new File(dir, CONFIG_FILE);
        } else {
            configLocation = new File(dir, WEBAPP_CONFIG_FILE);
        }
        readConfFile();
    }

    /**
     * <p>Report the file this manager reads its key=value settings from and
     * writes them back to.
     *
     * @return the conf file
     * @since 0.12
     */
    public File getConfFile() {
        return configLocation;
    }

    /**
     * <p>Reads configuration from file, every line is parsed as key=value.
     */
    public synchronized void readConfFile() {
        try {
            Properties input = new Properties();
            // true: map to lower case
            DataHelper.loadProps(input, configLocation, true);
            parseConfigStr(input);
            _changed = false;
        } catch (FileNotFoundException e) {
            if (_log.shouldInfo())
                _log.info("Unable to find config file, " + configLocation);
        } catch (IOException e) {
            _log.error("Unable to read from config file, " + configLocation, e);
        }
    }

    /**
     * <p>Write configuration into default config file.
     * As of 0.12, doesn't actually write unless something changed.
     */
    public synchronized void writeConfFile() {
        if (!_changed)
            return;
        Properties tree = new OrderedProperties();
        tree.putAll(stringConfigurations);
        for (Entry<String, Integer> e : integerConfigurations.entrySet()) {
            tree.put(e.getKey(), e.getValue().toString());
        }
        for (Entry<String, Boolean> e : booleanConfigurations.entrySet()) {
            tree.put(e.getKey(), e.getValue().toString());
        }
        try {
            DataHelper.storeProps(tree, configLocation);
            _changed = false;
        } catch (IOException e1) {
            _log.error("Couldn't open file, " + configLocation + " for writing config.");
        }
    }

    /**
     * <p>Try to parse the input as 'key=value',
     * where value will (in order) be parsed as integer/boolean/string.
     * @param input the properties to parse, each value tried as an integer, then a
     *              boolean, then a string
     */
    private void parseConfigStr(Properties input) {
        for (Entry<Object, Object> entry : input.entrySet()) {
            String key = (String) entry.getKey();
            String value = (String) entry.getValue();
            //Try parse as integer.
            try {
                int i = Integer.parseInt(value);
                integerConfigurations.put(key, i);
                continue;
            } catch (NumberFormatException e) { /* ignored */ }
            //Check if value is a bool
            if ("true".equalsIgnoreCase(value)) {
                booleanConfigurations.put(key, Boolean.TRUE);
                continue;
            } else if ("false".equalsIgnoreCase(value)) {
                booleanConfigurations.put(key, Boolean.FALSE);
                continue;
            }
            stringConfigurations.put(key, value);
        }
    }


    /**
     * <p>Check if a specific boolean configuration exists.
     * @param settingName The key for the configuration.
     * @param defaultValue If the configuration is not found, we use a default value.
     * @return The value of a configuration: true if found, defaultValue if not found.
     */
    public synchronized boolean getConf(String settingName, boolean defaultValue) {
        Boolean value = booleanConfigurations.get(settingName);
        if (value != null) {
            return value;
        } else {
            booleanConfigurations.put(settingName, defaultValue);
            _changed = true;
            return defaultValue;
        }
    }


    /**
     * <p>Check if a specific boolean configuration exists.
     * @param settingName The key for the configuration.
     * @param defaultValue If the configuration is not found, we use a default value.
     * @return The value of a configuration: true if found, defaultValue if not found.
     */
    public synchronized int getConf(String settingName, int defaultValue) {
        Integer value = integerConfigurations.get(settingName);
        if (value != null) {
            return value;
        } else {
            integerConfigurations.put(settingName, defaultValue);
            _changed = true;
            return defaultValue;
        }
    }

    /**
     * <p>Get a specific String configuration.
     * @param settingName The key for the configuration.
     * @param defaultValue If the configuration is not found, we use a default value.
     * @return The value of the configuration, or the defaultValue.
     */
    public synchronized String getConf(String settingName, String defaultValue) {
        String value = stringConfigurations.get(settingName);
        if (value != null) {
            return value;
        } else {
            stringConfigurations.put(settingName, defaultValue);
            _changed = true;
            return defaultValue;
        }
    }

    /**
     * <p>Set a specific int setting
     * @param settingName the setting name
     * @param nbr the integer value to store for the setting
     */
    public synchronized void setConf(String settingName, int nbr) {
        integerConfigurations.put(settingName, nbr);
        _changed = true;
    }

    /**
     * <p>Set a specific string setting
     * @param settingName the setting name
     * @param str the string value to store for the setting
     */
    public synchronized void setConf(String settingName, String str) {
        stringConfigurations.put(settingName, str);
        _changed = true;
    }

    /**
     * <p>Set a specific boolean setting
     * @param settingName the setting name
     * @param bool the boolean value to store for the setting
     */
    public synchronized void setConf(String settingName, boolean bool) {
        booleanConfigurations.put(settingName, bool);
        _changed = true;
    }
}
