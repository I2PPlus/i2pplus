package net.i2p.router.web.helpers;

import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import net.i2p.data.DataHelper;
import net.i2p.router.web.HelperBase;
import net.i2p.util.Log;
import net.i2p.util.LogManager;
import net.i2p.util.Translate;

/**
 * <p>Helper for logging configuration page rendering and form processing.
 * @since 0.9.33
 */
public class ConfigLoggingHelper extends HelperBase {
    /** <p>The router's log manager. */
    private LogManager _mgr;

    /**
     * <p>Create a new helper for logging configuration.
     */
    public ConfigLoggingHelper() {}

    /**
     * <p>Re-fetch the log manager for the new context.
     *
     * @since 0.9.57
     */
    @Override
    public void setContextId(String contextId) {
        super.setContextId(contextId);
        _mgr = _context.logManager();
    }

    /**
     * <p>Retrieve the current log file pattern.
     *
     * @return the base log filename pattern
     */
    public String getLogFilePattern() {
        return _mgr.getBaseLogfilename();
    }

    /**
     * <p>Retrieve the current log record format pattern.
     *
     * @return the format pattern string
     */
    public String getRecordPattern() {
        return new String(_mgr.getFormat());
    }

    /**
     * <p>Retrieve the current log date format pattern.
     *
     * @return the date format pattern
     */
    public String getDatePattern() {
        return _mgr.getDateFormatPattern();
    }

    /**
     * <p>Retrieve the maximum log file size.
     *
     * @return the max file size as a formatted string (e.g. "1.00 MiB")
     */
    public String getMaxFileSize() {
        int bytes = _mgr.getFileSize();
        if (bytes <= 0) return "1.00 MiB";
        return DataHelper.formatSize2(bytes, false) + 'B';
    }

    /**
     * <p>Whether log compression is enabled.
     *
     * @return the CHECKED constant if compression is enabled, empty string otherwise
     * @since 0.9.57
     */
    public String getLogCompress() {
        return _mgr.shouldGzip() ? CHECKED : "";
    }

    /**
     * <p>Generate the HTML table for configuring log levels by class/package.
     *
     * @return the HTML string for the log level table
     */
    public String getLogLevelTable() {
        StringBuilder buf = new StringBuilder(32*1024);
        Properties limits = _mgr.getLimits();
        TreeSet<String> sortedLogs = new TreeSet<>();
        for (String prefix : limits.stringPropertyNames()) {
            sortedLogs.add(prefix);
        }

        buf.append("<textarea name=\"levels\" rows=\"4\" cols=\"60\" wrap=\"off\" spellcheck=false>");
        for (String prefix : sortedLogs) {
            String level = limits.getProperty(prefix);
            buf.append(prefix).append('=').append(level).append('\n');
        }
        buf.append("</textarea><br>\n<p>");
        buf.append(_t("Add additional logging statements above (e.g. {0}).", "<b>net.i2p.router.tunnel=WARN</b>"))
           .append("<br>")
           .append(_t("Valid log levels are {0}.", "<b>DEBUG, INFO, WARN, ERROR, CRIT</b>"))
           .append("</p>\n");

        // A per-prefix table of drop-downs was tried here and was too big and
        // ugly, so the levels are edited in the textarea above instead.
        return buf.toString();
    }

    /** <p>These are translated in the core bundle. */
    private static final String[] levels = { "CRIT", "ERROR", "WARN", "INFO", "DEBUG" };

    /**
     * <p>Generate the HTML select box for the default log level.
     *
     * @return the HTML string for the select box
     */
    public String getDefaultLogLevelBox() {
        StringBuilder buf = new StringBuilder(128);
        String cur = _mgr.getDefaultLimit();
        getLogLevelBox(buf, "defaultloglevel", cur, false);
        return buf.toString();
    }

    /**
     * <p>Appends the select box choosing a logger's level.
     *
     * @param buf where the control is appended
     * @param name the control's name
     * @param cur the level now in use
     * @param showRemove whether to offer removing the entry
     */
    private void getLogLevelBox(StringBuilder buf, String name, String cur, boolean showRemove) {
        buf.append("<select name=\"").append(name).append("\">\n");

        for (int i = 0; i < levels.length; i++) {
            String l = levels[i];
            buf.append("<option value=\"").append(l).append('\"');
            if (l.equals(cur))
                buf.append(SELECTED);
            buf.append('>').append(_c(l)).append("</option>\n");
        }

        //    buf.append("<option value=\"remove\">").append(_t("Remove")).append("</option>");
        buf.append("</select>\n");
    }

    /**
     * <p>All the classes the log manager knows about, except ones that
     * already have overrides.
     *
     * @return the HTML string for the new class selection box
     * @since 0.8.1
     */
    public String getNewClassBox() {
        List<Log> logs = _mgr.getLogs();
        Set<String> limits = _mgr.getLimits().stringPropertyNames();
        TreeSet<String> sortedLogs = new TreeSet<>();

        for (Log log : logs) {
            String name = log.getName();
            // skip inner classes, the $ gets caught by the XSS filter
            if (name.contains("$"))
                continue;
            if (!limits.contains(name))
                sortedLogs.add(name);

            // add higher classes of length 3 or more
            int dots = 0;
            int lastdot = -1;
            int nextdot = 0;
            while ((nextdot = name.indexOf('.', lastdot + 1)) > 0) {
                if (++dots >= 3) {
                    String subst = name.substring(0, nextdot);
                    // add a package marker, see below
                    sortedLogs.add(subst + '.');
                }
                lastdot = nextdot;
            }
        }

        StringBuilder buf = new StringBuilder(65536);
        buf.append("<select name=\"newlogclass\">\n" +
                   "<option value=\"\" selected>")
           .append(_t("Select a class to add"))
           .append("</option>\n");

        int groups = 0;
        for (String l : sortedLogs) {
            String d;
            // replace package marker
            if (l.endsWith(".")) {
                if (groups++ > 0)
                    buf.append("</optgroup>\n");
                l = l.substring(0, l.length() - 1);
                buf.append("<optgroup label=\"").append(l).append("\">\n");
                d = _t("All classes in {0}", l);
            } else {
                int last = l.lastIndexOf(".");
                if (last > 0)
                    d = l.substring(last + 1);
                else
                    d = l;
            }
            buf.append("<option value=\"").append(l).append("\">")
               .append(d).append("</option>\n");
        }
        if (groups > 0)
            buf.append("</optgroup>\n");

        buf.append("</select>\n");
        getLogLevelBox(buf, "newloglevel", "WARN", false);
        return buf.toString();
    }

    /** <p>Bundle with the core's translated strings. */
    private static final String CORE_BUNDLE_NAME = "net.i2p.util.messages";

    /**
     * <p>Translate a string from the core bundle.
     *
     * @param s the translation key
     * @return the translated string
     * @since 0.9.45
     */
    private String _c(String s) {
        return Translate.getString(s, _context, CORE_BUNDLE_NAME);
    }
}
