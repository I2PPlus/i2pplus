package net.i2p.stat;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;

import java.time.Instant;
import java.util.Properties;

/**
 * <p>Output rate data.
 * This is used via ProfilePersistenceHelper and the output
 * must be compatible.
 */
class PersistenceHelper {
    /** <p>Line separator of the persisted file. */
    private static final String NL = System.getProperty("line.separator");

    /**
     * <p>The writers and readers below are static and the class holds only the line
     * separator, so an instance carries no state.
     */
    PersistenceHelper() {}

    /**
     * <p>Append a double value to the buffer.
     *
     * @param buf the buffer to append to
     * @param addComments if true, prepend a comment line instead of the value
     * @param prefix property key prefix
     * @param name property key suffix
     * @param description description of the value (used as comment when addComments is true)
     * @param value the double to append
     */
    public static final void add(StringBuilder buf, boolean addComments, String prefix, String name, String description, double value) {
        if (addComments) buf.append("# ").append(description).append(NL);
        else buf.append(prefix).append(name).append('=').append(value).append(NL);
    }

    /**
     * <p>Append a date value to the buffer.
     *
     * @param buf the buffer to append to
     * @param addComments if true, prepend a comment line instead of the value
     * @param prefix property key prefix
     * @param name property key suffix
     * @param description description of the value (used as comment when addComments is true)
     * @param value the epoch millisecond date value
     * @since 0.8.5
     */
    public static final void addDate(StringBuilder buf, boolean addComments, String prefix, String name, String description, long value) {
        if (addComments) {
            String when = value > 0 ? Instant.ofEpochMilli(value).toString() : "Never";
            add(buf, true, prefix, name, description + ' ' + when, value);
        } else {
            add(buf, false, prefix, name, description, value);
        }
    }

    /**
     * <p>Append a time duration to the buffer.
     *
     * @param buf the buffer to append to
     * @param addComments if true, prepend a comment line instead of the value
     * @param prefix property key prefix
     * @param name property key suffix
     * @param description description of the value (used as comment when addComments is true)
     * @param value the duration in milliseconds
     * @since 0.8.5
     */
    public static final void addTime(StringBuilder buf, boolean addComments, String prefix, String name, String description, long value) {
        if (addComments) {
            String when = DataHelper.formatDuration(value);
            add(buf, true, prefix, name, description + ' ' + when, value);
        } else {
            add(buf, false, prefix, name, description, value);
        }
    }

    /**
     * <p>Append a long value to the buffer.
     *
     * @param buf the buffer to append to
     * @param addComments if true, prepend a comment line instead of the value
     * @param prefix property key prefix
     * @param name property key suffix
     * @param description description of the value (used as comment when addComments is true)
     * @param value the long to append
     */
    public static final void add(StringBuilder buf, boolean addComments, String prefix, String name, String description, long value) {
        if (addComments) buf.append("# ").append(description).append(NL);
        else buf.append(prefix).append(name).append('=').append(value).append(NL);
    }

    /**
     * <p>Read a long value from properties.
     *
     * @param props properties to read from
     * @param prefix property key prefix
     * @param name property key suffix
     * @return non-negative, returns 0 on error
     */
    public static final long getLong(Properties props, String prefix, String name) {
        String val = props.getProperty(prefix + name);
        if (val != null) {
            try {
                long rv = Long.parseLong(val);
                return rv >= 0 ? rv : 0;
            } catch (NumberFormatException nfe) {
                Log log = I2PAppContext.getGlobalContext().logManager().getLog(PersistenceHelper.class);
                if (log.shouldWarn())
                    log.warn("Parsing persisted stat value failed -> Using zero" +
                             "\n* Statistic: " + prefix + name + " * Value: " + val +
                             Log.errorWords(nfe));
            }
        }
        return 0;
    }

    /**
     * <p>Read a double value from properties.
     *
     * @param props properties to read from
     * @param prefix property key prefix
     * @param name property key suffix
     * @return 0 on error
     */
    public static final double getDouble(Properties props, String prefix, String name) {
        String val = props.getProperty(prefix + name);
        if (val != null) {
            try {
                return Double.parseDouble(val);
            } catch (NumberFormatException nfe) {
                Log log = I2PAppContext.getGlobalContext().logManager().getLog(PersistenceHelper.class);
                if (log.shouldWarn())
                    log.warn("Parsing persisted stat value failed -> Using zero" +
                             "\n* Statistic: " + prefix + name + " * Value: " + val +
                             Log.errorWords(nfe));
            }
        }
        return 0;
    }

    /**
     * <p>Read an integer value from properties.
     *
     * @param props properties to read from
     * @param prefix property key prefix
     * @param name property key suffix
     * @return non-negative, returns 0 on error
     * @since 0.8.13
     */
    public static final int getInt(Properties props, String prefix, String name) {
        String val = props.getProperty(prefix + name);
        if (val != null) {
            try {
                int rv = Integer.parseInt(val);
                return rv >= 0 ? rv : 0;
            } catch (NumberFormatException nfe) {
                Log log = I2PAppContext.getGlobalContext().logManager().getLog(PersistenceHelper.class);
                if (log.shouldWarn())
                    log.warn("Parsing persisted stat value failed -> Using zero" +
                             "\n* Statistic: " + prefix + name + " * Value: " + val +
                             Log.errorWords(nfe));
            }
        }
        return 0;
    }
}
