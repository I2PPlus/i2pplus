package net.i2p.router.web.helpers;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Properties;
import net.i2p.data.DataHelper;
import net.i2p.router.web.FormHandler;
import net.i2p.util.LogManager;

/**
 * <p>Handler to deal with form submissions from the logging config form and act
 * upon the values.
 */
public class ConfigLoggingHandler extends FormHandler {
    /** <p>Handler for logging configuration form submissions. */
    public ConfigLoggingHandler() {}
    /** <p>True if the form is to be saved. */
    private boolean _shouldSave;
    /** <p>The log levels from the form. */
    private String _levels;
    /** <p>The default log level from the form. */
    private String _defaultLevel;
    /** <p>The record format from the form. */
    private String _recordFormat;
    /** <p>The date format from the form. */
    private String _dateFormat;
    /** <p>The log file size from the form. */
    private String _fileSize;
    /** <p>The class of a new log. */
    private String _newLogClass;
    /** <p>The level of a new log. */
    private String _newLogLevel = "WARN";
    /** <p>True to compress the log files. */
    private boolean _logCompress;

    @Override
    protected void processForm() {
        if (_shouldSave) {
            saveChanges();
        } else {
            // noop
        }
    }

    /**
     * <p>Whether to save the configuration.
     *
     * @param moo submitted form value; only its presence matters, the text is ignored
     */
    public void setShouldsave(String moo) { _shouldSave = true; }

    /**
     * <p>The log levels configuration string.
     *
     * @param levels submitted level string, trimmed, null if the field was empty
     */
    public void setLevels(String levels) {
        _levels = (levels != null ? levels.trim() : null);
    }
    /**
     * <p>The default log level.
     *
     * @param level submitted default level, trimmed, null if the field was empty
     */
    public void setDefaultloglevel(String level) {
        _defaultLevel = (level != null ? level.trim() : null);
    }
    /**
     * <p>The log record format.
     *
     * @param format submitted record format pattern, trimmed, null if the field was empty
     */
    public void setLogformat(String format) {
        _recordFormat = (format != null ? format.trim() : null);
    }
    /**
     * <p>The log date format pattern.
     *
     * @param format submitted date format pattern, trimmed, null if the field was empty
     */
    public void setLogdateformat(String format) {
        _dateFormat = (format != null ? format.trim() : null);
    }
    /**
     * <p>The log file size limit.
     *
     * @param size submitted file size limit, trimmed, null if the field was empty
     */
    public void setLogfilesize(String size) {
        _fileSize = (size != null ? size.trim() : null);
    }

    /**
     * <p>Set whether to compress log files.
     * @param foo the submitted value, ignored; compression is always enabled
     * @since 0.9.57
     */
    public void setLogcompress(String foo) {
        _logCompress = true;
    }

    /**
     * <p>Set a new class name for log level override.
     * @param s the class name
     * @since 0.8.1
     */
    public void setNewlogclass(String s) {
        if (s != null && !s.isEmpty())
            _newLogClass = s;
    }

    /**
     * <p>Set the log level for a new class override.
     * @param s the log level
     * @since 0.8.1
     */
    public void setNewloglevel(String s) {
        if (s != null)
            _newLogLevel = s;
    }

    /**
     * <p>The user made changes to the config and wants to save them, so
     * lets go ahead and do so.
     */
    private void saveChanges() {
        boolean shouldSave = false;
        LogManager mgr = _context.logManager();

        if ((_levels != null && !_levels.isEmpty()) || _newLogClass != null) {
            try {
                Properties props = new Properties();
                if (_levels != null)
                    props.load(new ByteArrayInputStream(DataHelper.getUTF8(_levels)));
                if (_newLogClass != null)
                    props.setProperty(_newLogClass, _newLogLevel);
                if (!props.equals(mgr.getLimits())) {
                    shouldSave = true;
                    mgr.setLimits(props);
                    addFormNotice(_t("Log overrides updated"), true);
                }
            } catch (IOException ioe) {
                // shouldn't ever happen (BAIS shouldnt cause an IOE)
                mgr.getLog(ConfigLoggingHandler.class).error("Error reading from the props?", ioe);
                addFormError(_t("Error updating the log limits - levels not valid"), true);
            }
        } else if (!mgr.getLimits().isEmpty()) {
            mgr.setLimits(null);
            shouldSave = true;
            addFormNotice(_t("Log limits cleared"), true);
        }

        if (_defaultLevel != null) {
            String oldDefault = mgr.getDefaultLimit();
            if (_defaultLevel.equals(oldDefault)) {
                // noop
            } else {
                shouldSave = true;
                mgr.setDefaultLimit(_defaultLevel);
                addFormNotice(_t("Default log level updated from {0} to {1}", oldDefault, _defaultLevel), true);
            }
        }

        if (_dateFormat != null && !_dateFormat.equals(mgr.getDateFormatPattern())) {
            boolean valid = mgr.setDateFormat(_dateFormat);
            if (valid) {
                shouldSave = true;
                addFormNotice(_t("Date format updated"), true);
            } else {
                addFormError(_t("Specified date format is not valid ({0}) - not updated", _dateFormat), true);
            }
        }

        if (_fileSize != null) {
            int newBytes = LogManager.getFileSize(_fileSize);
            int oldBytes = mgr.getFileSize();
            if (newBytes > 0) {
                if (oldBytes != newBytes) {
                    mgr.setFileSize(newBytes);
                    shouldSave = true;
                    addFormNotice(_t("File size updated"), true);
                }
            } else {addFormError(_t("Specified file size limit is not valid ({0}) - not updated", _fileSize), true);}
        }

        if (_logCompress != mgr.shouldGzip()) {
            mgr.setGzip(_logCompress);
            addFormNotice(_t("Compression setting updated"), true);
            shouldSave = true;
        }

        if ((_recordFormat != null) && (!_recordFormat.trim().isEmpty())) {
            _recordFormat = _recordFormat.trim();
            String old = new String(mgr.getFormat());
            if (_recordFormat.equalsIgnoreCase(old)) {
                // noop - no change
            } else {
                char[] fmt = new char[_recordFormat.length()];
                for (int i = 0; i < fmt.length; i++) {fmt[i] = _recordFormat.charAt(i);}
                mgr.setFormat(fmt);
                shouldSave = true;
                addFormNotice(_t("Log record format updated"), true);
            }
        }

        if (shouldSave) {
            boolean saved = mgr.saveConfig();

            if (saved) {addFormNotice(_t("Log configuration saved"), true);}
            else {addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"), true);}
        }
    }
}
