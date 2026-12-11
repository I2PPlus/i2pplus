package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

import java.io.File;
import java.io.Flushable;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.text.DateFormat;
import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <p>Manages the logging system, loading (and reloading) the configuration file,
 * coordinating the log limits, and storing the set of log records pending.
 * This also fires off a LogWriter thread that pulls pending records off and
 * writes them where appropriate.
 * <p>
 * As of 0.9.41, this class may be overridden via {@link net.i2p.I2PAppContext#setLogManager}.
 */
public class LogManager implements Flushable {
    /**
     * <p>Property name for the logger config file location.
     */
    public static final String CONFIG_LOCATION_PROP = "loggerConfigLocation";
    /**
     * <p>Property name to override the log filename.
     */
    public static final String FILENAME_OVERRIDE_PROP = "loggerFilenameOverride";
    /**
     * <p>Default logger config file name.
     */
    public static final String CONFIG_LOCATION_DEFAULT = "logger.config";

    /**
     * <p>These define the characters in the format line of the config file.
     */
    public static final char DATE = 'd';
    /**
     * <p>Format placeholder that expands to the logging class name.
     */
    public static final char CLASS = 'c';
    /**
     * <p>Format placeholder that expands to the logging thread name.
     */
    public static final char THREAD = 't';
    /**
     * <p>Format placeholder that expands to the log record's priority.
     */
    public static final char PRIORITY = 'p';
    /**
     * <p>Format placeholder that expands to the log record's message.
     */
    public static final char MESSAGE = 'm';

    /**
     * <p>Property name for the log record format string.
     */
    public static final String PROP_FORMAT = "logger.format";
    /**
     * <p>Property name for the date format pattern.
     */
    public static final String PROP_DATEFORMAT = "logger.dateFormat";
    /**
     * <p>Property name for the log file name pattern.
     */
    public static final String PROP_FILENAME = "logger.logFileName";
    /**
     * <p>Property name for the log file size limit.
     */
    public static final String PROP_FILESIZE = "logger.logFileSize";
    /**
     * <p>Property name for the log rotation limit.
     */
    public static final String PROP_ROTATIONLIMIT = "logger.logRotationLimit";
    /**
     * <p>Property name to enable or disable on-screen display.
     */
    public static final String PROP_DISPLAYONSCREEN = "logger.displayOnScreen";
    /**
     * <p>Property name for the console buffer size.
     */
    public static final String PROP_CONSOLEBUFFERSIZE = "logger.consoleBufferSize";
    /**
     * <p>Property name for the minimum log level displayed on screen.
     */
    public static final String PROP_DISPLAYONSCREENLEVEL = "logger.minimumOnScreenLevel";
    /**
     * <p>Property name for the default log level.
     */
    public static final String PROP_DEFAULTLEVEL = "logger.defaultLevel";

    /**
     * <p>Property name for group-readable (660) log files. When enabled, the
     * current log and rotated .gz files are readable/writable by the group
     * the router runs under, so sysadmins who are members of that group can
     * inspect the logs. The files are never world-readable.
     *
     * @since 0.9.70+
     */
    public static final String PROP_GROUP_READABLE = "logger.groupReadable";

    /**
     * <p>Config key for the log buffer size.
     *
     * @since 0.9.2
     */
    private static final String PROP_LOG_BUFFER_SIZE = "logger.logBufferSize";

    /**
     * <p>Config key to drop messages on buffer overflow.
     *
     * @since 0.9.2
     */
    private static final String PROP_DROP = "logger.dropOnOverflow";

    /**
     * <p>Config key for dropping duplicate messages.
     *
     * @since 0.9.3
     */
    private static final String PROP_DUP = "logger.dropDuplicates";

    /**
     * <p>Config key for the log flush interval.
     *
     * @since 0.9.18
     */
    private static final String PROP_FLUSH = "logger.flushInterval";

    /**
     * <p>Config key for log gzipping.
     *
     * @since 0.9.56
     */
    private static final String PROP_GZIP = "logger.gzip";

    /**
     * <p>Config key for the minimum log size to gzip.
     *
     * @since 0.9.56
     */
    private static final String PROP_MIN_GZIP_SIZE = "logger.minGzipSize";

    /**
     * <p>Prefix for per-logger level override properties.
     */
    public static final String PROP_RECORD_PREFIX = "logger.record.";

    /**
     * <p>Default log record format string.
     */
    public static final String DEFAULT_FORMAT = DATE + " " + PRIORITY + "[" + THREAD + "] " + CLASS + ": " + MESSAGE;

    /**
     * <p>Date pattern used when none is configured - date and time to millisecond
     * precision, in the JVM's default zone.
     */
    public static final String DEFAULT_DATEFORMAT = "yyyy/MM/dd HH:mm:ss.SSS";

    /**
     * <p>Default log file name pattern - a name in the log dir, with no directory
     * part. The log dir is the directory of logs; the pattern names the file.
     */
    public static final String DEFAULT_FILENAME = "log-@.txt";
    /**
     * <p>Default log file size limit as a string.
     */
    public static final String DEFAULT_FILESIZE = "5m";
    /**
     * <p>Default setting for on-screen log display.
     */
    public static final boolean DEFAULT_DISPLAYONSCREEN = true;
    /**
     * <p>Default number of entries in the console buffer.
     */
    public static final int DEFAULT_CONSOLEBUFFERSIZE = 25;
    /**
     * <p>Default log rotation limit.
     */
    public static final String DEFAULT_ROTATIONLIMIT = "3";
    /**
     * <p>Default log level string.
     */
    public static final String DEFAULT_DEFAULTLEVEL = Log.STR_ERROR;
    /**
     * <p>Default on-screen log level string.
     */
    public static final String DEFAULT_ONSCREENLEVEL = Log.STR_ERROR;
    /** <p>Smallest log file size allowed. */
    private static final int MIN_FILESIZE_LIMIT = 16 * 1024;
    /** <p>Default for compressing the rotated logs. */
    private static final boolean DEFAULT_GZIP = false;
    /** <p>Default smallest log size to compress. */
    private static final int DEFAULT_MIN_GZIP_SIZE = 64 * 1024;

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the log manager itself. */
    private final Log _log;

    /** <p>When was the config file last read (or -1 if never). */
    private long _configLastRead;

    /** <p>The config file. */
    private File _locationFile;

    /** <p>Max LogRecords to buffer in memory before we start blocking. */
    private static final int MAX_BUFFER = 1024;

    /** <p>Ordered list of LogRecord elements that have not been written out yet. */
    private final LinkedBlockingQueue<LogRecord> _records;

    /** <p>List of explicit overrides of log levels (LogLimit objects). */
    private final Set<LogLimit> _limits;

    /** <p>String (scope) or Log.LogScope to Log object. */
    private final ConcurrentHashMap<Object, Log> _logs;

    /**
     * <p>Who clears and writes our records. Volatile so the writer started here
     * is safely published to the callers that read the field without holding
     * this object's monitor.
     */
    private volatile LogWriter _writer;

    /** <p>True once the manager has shut down. */
    private volatile boolean _shutdown;

    /**
     * <p>Default log level for logs that aren't explicitly controlled
     * through a LogLimit in _limits.
     */
    private volatile int _defaultLimit;

    /** <p>Log record format string. */
    private volatile char[] _format;

    /** <p>Date format instance. */
    private SimpleDateFormat _dateFormat;

    /** <p>Date format string (for the SimpleDateFormat instance). */
    private String _dateFormatPattern;

    /** <p>Log filename pattern. */
    private String _baseLogfilename;

    /** <p>Max bytes in the logfile before rotation. */
    private volatile int _fileSize;

    /** <p>Max rotated logs. */
    private int _rotationLimit;

    /** <p>Minimum log level to be displayed on stdout. */
    private volatile int _onScreenLimit;

    /** <p>Whether or not we even want to display anything on stdout. */
    private volatile boolean _displayOnScreen;

    /** <p>How many records we want to buffer in the "recent logs" list. */
    private int _consoleBufferSize = DEFAULT_CONSOLEBUFFERSIZE;

    /** <p>The actual "recent logs" list. */
    private final LogConsoleBuffer _consoleBuffer;

    /** <p>Size of the in memory log buffer. */
    private int _logBufferSize = MAX_BUFFER;
    /**
     * <p>True to drop records when the buffer is full. Default true, so a caller
     * thread never stalls behind the writer's file or console I/O once the
     * buffer is full; set logger.dropOnOverflow=false to block the caller and
     * never lose a message.
     */
    private volatile boolean _dropOnOverflow = true;
    /** <p>True to drop repeated records. */
    private boolean _dropDuplicates;
    /** <p>Records dropped since startup. */
    private final AtomicLong _droppedRecords = new AtomicLong();
    /** <p>Flush interval of the writers, in seconds. */
    private int _flushInterval = (int) (LogWriter.FLUSH_INTERVAL / 1000);
    /** <p>True to compress the rotated logs. */
    private volatile boolean _gzip;
    /** <p>Smallest rotated log that gets compressed. */
    private long _minGzipSize;

    /** <p>True once the missing config file was logged. */
    private boolean _alreadyNoticedMissingConfig;

    /**
     * <p>Create the log manager for the given context.
     *
     * @param context the I2P app context
     */
    public LogManager(I2PAppContext context) {
        _displayOnScreen = true;
        _alreadyNoticedMissingConfig = false;
        _limits = new ConcurrentHashSet<>();
        _logs = new ConcurrentHashMap<>(128);
        _defaultLimit = Log.ERROR;
        _context = context;
        _log = getLog(LogManager.class);
        String location = context.getProperty(CONFIG_LOCATION_PROP, CONFIG_LOCATION_DEFAULT);
        setConfig(location);
        _records = new LinkedBlockingQueue<>(_logBufferSize);
        _consoleBuffer = new LogConsoleBuffer(_consoleBufferSize);
        // If we aren't in the router context, delay creating the LogWriter until required,
        // so it doesn't create a log directory and log files unless there is output.
        // In the router context, we have to rotate to a new log file at startup or the logs.jsp
        // page will display the old log.
        if (context.isRouterContext()) {
            startLogWriter();
        } // FIXME don't start thread in constructor
        else {
            // Only in App Context.
            // In Router Context, the router has its own shutdown hook,
            // and will call our shutdown() from Router.finalShutdown()
            try {
                Runtime.getRuntime().addShutdownHook(new ShutdownHook());
            } catch (IllegalStateException ise) {
                // shutdown in progress, ignore
            }
        }
    }

    /**
     * <p>Start the log writer thread, if it isn't running already.
     * Synchronized so only one writer is started; the field itself is volatile
     * because the threads that use the writer do not hold this monitor.
     *
     * @since 0.8.2
     */
    private synchronized void startLogWriter() {
        if (_writer != null) {
            return;
        }
        if (SystemVersion.isAndroid()) {
            try {
                Class<? extends LogWriter> clazz = Class.forName("net.i2p.util.AndroidLogWriter").asSubclass(LogWriter.class);
                Constructor<? extends LogWriter> ctor = clazz.getDeclaredConstructor(LogManager.class);
                _writer = ctor.newInstance(this);
            } catch (ClassNotFoundException e) {
                // AndroidLogWriter not available
            } catch (InstantiationException e) {
                // AndroidLogWriter instantiation failed
            } catch (IllegalAccessException e) {
                // AndroidLogWriter access denied
            } catch (InvocationTargetException e) {
                // AndroidLogWriter constructor threw exception
            } catch (NoSuchMethodException e) {
                // AndroidLogWriter constructor not found
            }
        }
        // Default writer
        if (_writer == null) {
            _writer = new FileLogWriter(this);
        }
        _writer.setFlushInterval(_flushInterval * 1000L);
        // if you enable logging in I2PThread again, you MUST change this back to Thread
        Thread t = new I2PThread(_writer, "LogWriter");
        t.setDaemon(true);
        t.start();
    }

    /**
     * <p>Log for the given class.
     *
     * @param cls the class to get the log for
     * @return the shared Log instance scoped to that class
     */
    public final Log getLog(Class<?> cls) {
        return getLog(cls, null);
    }

    /**
     * <p>Log with the given name.
     *
     * @param name the scope suffix distinguishing this log from other logs in the same manager
     * @return the shared Log instance scoped to that name
     */
    public final Log getLog(String name) {
        return getLog(null, name);
    }

    /**
     * <p>Log for the given class and name, creating it if necessary.
     *
     * @param cls the class (may be null)
     * @param name the scope suffix, or null to scope the log by class name alone
     * @return the shared Log instance for that class and scope, created if it does not exist yet
     */
    public final Log getLog(Class<?> cls, String name) {
        String scope = Log.getScope(name, cls);
        boolean isNew = false;
        Log rv = _logs.get(scope);
        if (rv == null) {
            rv = new Log(this, cls, name);
            Log old = _logs.putIfAbsent(scope, rv);
            isNew = old == null;
            if (!isNew) {
                rv = old;
            }
        }
        if (isNew) {
            updateLimit(rv);
        }
        return rv;
    }

    /**
     * <p>Return all currently cached Log instances.
     * Now used by ConfigLogingHelper.
     *
     * @return list of all Log objects tracked by this manager
     */
    public List<Log> getLogs() {
        return new ArrayList<>(_logs.values());
    }

    /**
     * <p>If the log already exists, its priority is set here but cannot
     * be changed later, as it becomes an "orphan" not tracked by the manager.
     *
     * @param log the Log to add and track
     */
    void addLog(Log log) {
        Log old = _logs.putIfAbsent(log.getScope(), log);
        updateLimit(log);
        if (old != null) {
            if (_log.shouldDebug()) {
                _log.debug("Duplicate log for " + log.getName());
            }
        }
    }

    /**
     * <p>Return the circular buffer holding recent log records for console display.
     *
     * @return the console buffer
     */
    public LogConsoleBuffer getBuffer() {
        return _consoleBuffer;
    }

    /**
     * <p>Whether log messages should be printed to stdout.
     *
     * @return whether to display log on screen
     */
    public boolean displayOnScreen() {
        return _displayOnScreen;
    }

    /**
     * <p>Minimum log level for messages printed to stdout.
     *
     * @return the minimum level for on-screen display
     */
    public int getDisplayOnScreenLevel() {
        return _onScreenLimit;
    }

    /**
     * <p>Maximum number of entries held in the console buffer.
     *
     * @return the console buffer size
     */
    public int getConsoleBufferSize() {
        return _consoleBufferSize;
    }

    /**
     * <p>Configure the logger from the given config file, reloading the configuration.
     *
     * @param filename the config file path
     */
    public final void setConfig(String filename) {
        _locationFile = new File(filename);
        if (!_locationFile.isAbsolute()) _locationFile = new File(_context.getConfigDir(), filename);
        loadConfig();
    }

    /**
     * <p>File may not exist or have old logs in it if not opened yet.
     *
     * @return non-null
     */
    public synchronized String currentFile() {
        if (_writer == null) return ("No log file created yet");
        return _writer.currentFile();
    }

    /**
     * <p>Used by Log to add records to the queue.
     * This is generally nonblocking and unsyncrhonized but may block when under
     * massive logging load as a way of throttling logging threads.
     *
     * @param record the log record to enqueue
     */
    void addRecord(LogRecord record) {
        if (_shutdown && !SystemVersion.isAndroid()) {
            // Log to wrapper log, for those very-hard-to-debug problems
            // that happen after LogManager shutdown
            if (_context.isRouterContext() || (_displayOnScreen && _onScreenLimit <= record.getPriority())) {
                // wrapper logs already do time stamps
                boolean showDate = !SystemVersion.hasWrapper();
                System.out.print("(shutdown) " + LogRecordFormatter.formatRecord(this, record, showDate));
            }
            return;
        }

        if ((!_context.isRouterContext()) && _writer == null) startLogWriter();

        boolean success = _records.offer(record);
        if (!success) {
            if (_dropOnOverflow) {
                // TODO use the counter in a periodic drop msg
                _droppedRecords.incrementAndGet();
                return;
            }
            // the writer waits 10 seconds *or* until we tell them to wake up
            // before rereading the config and writing out any log messages
            if (_writer != null) {
                synchronized (_writer) {
                    _writer.notifyAll();
                }
            }
            // block as a way of slowing down out-of-control loggers (a little)
            try {
                _records.put(record);
            } catch (InterruptedException ie) {
                // interrupted while waiting to add log record, drop it
            }
        } else if (_flushInterval <= 0) {
            if (_writer != null) {
                synchronized (_writer) {
                    _writer.notifyAll();
                }
            }
        }
    }

    /**
     * <p>Called periodically by the LogWriter thread to reload the config file.
     * Do not log here, deadlock of LogWriter.
     */
    void rereadConfig() {
        loadConfig();
    }

    /**
     * <p>Whether duplicate log records should be dropped.
     *
     * @return true if duplicate records are dropped
     * @since 0.9.3
     */
    boolean shouldDropDuplicates() {
        return _dropDuplicates;
    }

    /**
     * <p>Load and parse the logger configuration file if it has changed.
     * Do not log here, deadlock of LogWriter via rereadConfig().
     */
    private synchronized void loadConfig() {
        File cfgFile = _locationFile;
        if (!cfgFile.exists()) {
            if (!_alreadyNoticedMissingConfig) {
                _alreadyNoticedMissingConfig = true;
            }
            parseConfig(new Properties());
            updateLimits();
            return;
        }
        _alreadyNoticedMissingConfig = false;

        if ((_configLastRead > 0) && (_configLastRead >= cfgFile.lastModified())) {
            return;
        }

        Properties p = new Properties();
        try {
            DataHelper.loadProps(p, cfgFile);
            _configLastRead = _context.clock().now();
        } catch (IOException ioe) {
            System.err.println("Error loading logger config from " + cfgFile.getAbsolutePath());
        }
        parseConfig(p);
        updateLimits();
    }

    /**
     * <p>Parse all configuration properties and set internal state accordingly.
     * Do not log here, deadlock of LogWriter via rereadConfig().
     *
     * @param config the configuration properties to parse
     */
    private void parseConfig(Properties config) {
        String fmt = config.getProperty(PROP_FORMAT, DEFAULT_FORMAT);
        _format = fmt.toCharArray();

        String df = config.getProperty(PROP_DATEFORMAT, DEFAULT_DATEFORMAT);
        setDateFormat(df);

        String disp = config.getProperty(PROP_DISPLAYONSCREEN);
        if (disp == null) _displayOnScreen = DEFAULT_DISPLAYONSCREEN;
        else {
            if ("TRUE".equals(disp.toUpperCase(Locale.US).trim())) _displayOnScreen = true;
            else if ("YES".equals(disp.toUpperCase(Locale.US).trim())) _displayOnScreen = true;
            else _displayOnScreen = false;
        }

        // prior to 0.9.5, override prop trumped config file
        // as of 0.9.5, override prop trumps config file only if config file is set to default,
        // so it may be set in the UI.
        // "set to default" is about the name, not the path: an install configured
        // before the log dir was a directory of its own has the old
        // "logs/log-@.txt" spelling stored in logger.config, and that is the default.
        String filename = config.getProperty(PROP_FILENAME, DEFAULT_FILENAME);
        String filenameOverride = _context.getProperty(FILENAME_OVERRIDE_PROP);
        if (filenameOverride != null && logFileName(filename).equals(logFileName(DEFAULT_FILENAME)))
            setBaseLogfilename(filenameOverride);
        else setBaseLogfilename(filename);

        _fileSize = Math.max(MIN_FILESIZE_LIMIT, getFileSize(config.getProperty(PROP_FILESIZE, DEFAULT_FILESIZE)));

        _rotationLimit = -1;
        try {
            _rotationLimit = Integer.parseInt(config.getProperty(PROP_ROTATIONLIMIT, DEFAULT_ROTATIONLIMIT));
        } catch (NumberFormatException nfe) {
            System.err.println("Invalid rotation limit");
            nfe.printStackTrace();
        }

        _defaultLimit = Log.getLevel(config.getProperty(PROP_DEFAULTLEVEL, DEFAULT_DEFAULTLEVEL));

        _onScreenLimit = Log.getLevel(config.getProperty(PROP_DISPLAYONSCREENLEVEL, DEFAULT_ONSCREENLEVEL));

        try {
            String str = config.getProperty(PROP_CONSOLEBUFFERSIZE);
            if (str != null) _consoleBufferSize = Integer.parseInt(str);
        } catch (NumberFormatException nfe) {
            // invalid console buffer size, use default
        }

        try {
            String str = config.getProperty(PROP_LOG_BUFFER_SIZE);
            if (str != null) _logBufferSize = Integer.parseInt(str);
        } catch (NumberFormatException nfe) {
            // invalid console buffer size, use default
        }

        try {
            String str = config.getProperty(PROP_FLUSH);
            if (str != null) {
                _flushInterval = Integer.parseInt(str);
                synchronized (this) {
                    if (_writer != null) _writer.setFlushInterval(_flushInterval * 1000L);
                }
            }
        } catch (NumberFormatException nfe) {
            // invalid console buffer size, use default
        }

        String str = config.getProperty(PROP_DROP);
        // Only override the field default when the key is present, so an
        // absent key cannot turn the non-blocking default back into a blocking one.
        if (str != null) _dropOnOverflow = Boolean.parseBoolean(str);
        str = config.getProperty(PROP_DUP);
        _dropDuplicates = str == null || Boolean.parseBoolean(str);

        str = config.getProperty(PROP_GZIP);
        _gzip = str != null ? Boolean.parseBoolean(str) : DEFAULT_GZIP;
        if (_gzip) {
            _minGzipSize = DEFAULT_MIN_GZIP_SIZE;
            try {
                str = config.getProperty(PROP_MIN_GZIP_SIZE);
                if (str != null) _minGzipSize = Long.parseLong(str);
            } catch (NumberFormatException nfe) {
                // invalid console buffer size, use default
            }
        }
        parseLimits(config);
    }

    /**
     * <p>Do not log here, deadlock of LogWriter via rereadConfig().
     *
     * @param config the properties to read the log limits from, may be null
     */
    private void parseLimits(Properties config) {
        parseLimits(config, PROP_RECORD_PREFIX);
    }

    /**
     * <p>Do not log here, deadlock of LogWriter via rereadConfig().
     *
     * @param config the properties to read the log limits from, may be null
     * @param recordPrefix required key prefix, stripped before matching; null for any key
     */
    private void parseLimits(Properties config, String recordPrefix) {
        _limits.clear();
        if (config != null) {
            for (Map.Entry<Object, Object> e : config.entrySet()) {
                String key = (String) e.getKey();

                // if we're filtering the records (e.g. logger.record.*) then
                // filter accordingly (stripping off that prefix for matches)
                if (recordPrefix != null) {
                    if (key.startsWith(recordPrefix)) {
                        key = key.substring(recordPrefix.length());
                    } else {
                        continue;
                    }
                }

                String val = (String) e.getValue();
                LogLimit lim = new LogLimit(key, Log.getLevel(val));
                if (!_limits.contains(lim)) {
                    _limits.add(lim);
                }
            }
        }
        updateLimits();
    }

    /**
     * <p>Update the existing limit overrides.
     *
     * @param limits mapping of prefix to log level string (not the log #)
     */
    public void setLimits(Properties limits) {
        parseLimits(limits, null);
    }

    /**
     * <p>Update the date format
     * Do not log here, deadlock of LogWriter via rereadConfig().
     *
     * @param format null or empty string means use default format for the locale
     *               (with a SHORT date and a MEDIUM time - see {@link DateFormat})
     *
     * @return true if the format was updated, false if it was invalid
     */
    public boolean setDateFormat(String format) {
        if (format == null) format = "";
        if (format.equals(_dateFormatPattern) && _dateFormat != null) return true;

        try {
            SimpleDateFormat fmt = (SimpleDateFormat) DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM);
            if (!format.isEmpty()) {
                fmt.applyPattern(format);
            }
            // the router sets the JVM time zone to UTC but saves the original here so we can get it
            fmt.setTimeZone(SystemVersion.getSystemTimeZone(_context));
            _dateFormatPattern = format;
            _dateFormat = fmt;
            return true;
        } catch (IllegalArgumentException iae) {
            return false;
        }
    }

    /**
     * <p>Update the log file size limit.
     * @param numBytes the requested limit in bytes, raised to the 16 KiB minimum; zero or negative is ignored
     */
    public void setFileSize(int numBytes) {
        if (numBytes > 0) {
            _fileSize = Math.max(MIN_FILESIZE_LIMIT, numBytes);
        }
    }

    /**
     * <p>Default limit for logs without explicit overrides, as a text string.
     *
     * @return the default log limit as a string
     */
    public String getDefaultLimit() {
        return Log.toLevelString(_defaultLimit);
    }

    /**
     * <p>Configure the default log limit from a text string.
     *
     * @param lim the default log limit string
     */
    public void setDefaultLimit(String lim) {
        _defaultLimit = Log.getLevel(lim);
        updateLimits();
    }

    /**
     * <p>Return a mapping of the explicit overrides - path prefix to (text
     * formatted) limit.
     *
     * @return the explicit overrides, keyed by path prefix, with text-formatted limits
     */
    public Properties getLimits() {
        Properties rv = new Properties();
        for (LogLimit lim : _limits) {
            rv.setProperty(lim.getRootName(), Log.toLevelString(lim.getLimit()));
        }
        return rv;
    }

    /**
     * <p>Determine how many bytes are in the given formatted string (5m, 60g, 100k, etc)
     * Size may be k, m, or g. A trailing b is ignored. Upper-case is allowed.
     * Spaces between the number and letter is are allowed.
     * The number may be in floating point.
     * 16K min, 2 GB max (returns int).
     * @param size the formatted size to parse, such as "5m", "60g" or "100k"
     * @return the file size
     */
    public static int getFileSize(String size) {
        try {
            String v = size.trim().toUpperCase(Locale.US);
            if (v.length() < 2) return -1;
            if (v.endsWith("IB")) v = v.substring(0, v.length() - 2);
            else if (v.endsWith("B")) v = v.substring(0, v.length() - 1);
            char mod = v.charAt(v.length() - 1);
            if (!Character.isDigit(mod)) v = v.substring(0, v.length() - 1);
            // output to form was in current locale, so have to parse it back that way
            double val = (new DecimalFormat()).parse(v.trim()).doubleValue();
            switch (mod) {
                case 'K': val *= 1024;
                    break;
                case 'M': val *= 1024 * 1024;
                    break;
                case 'G': val *= 1024 * 1024 * 1024;
                    break;
                default:
                    // blah, noop
                    break;
            }
            if (val < MIN_FILESIZE_LIMIT || val > Integer.MAX_VALUE) return -1;
            return (int) val;
        } catch (Throwable t) {
            System.err.println("Error parsing config for filesize: [" + size + "]");
            return -1;
        }
    }

    /**
     * <p>Do not log here, deadlock of LogWriter via rereadConfig().
     */
    private void updateLimits() {
        for (Log log : _logs.values()) {
            updateLimit(log);
        }
    }

    /**
     * <p>Do not log here, deadlock of LogWriter via rereadConfig().
     *
     * @param log the log to apply the longest matching limit to
     */
    private void updateLimit(Log log) {
        List<LogLimit> limits = getLimits(log);
        LogLimit max = null;
        if (limits != null) {
            for (LogLimit cur : limits) {
                if (max == null) max = cur;
                else {
                    if (cur.getRootName().length() > max.getRootName().length()) {
                        max = cur;
                    }
                }
            }
        }
        if (max != null) {
            log.setMinimumPriority(max.getLimit());
        } else {
            log.setMinimumPriority(_defaultLimit);
        }
    }

    /**
     * <p>Do not log here, deadlock of LogWriter via rereadConfig().
     *
     * @param log the log to match the configured limits against
     * @return null if no matches
     */
    private List<LogLimit> getLimits(Log log) {
        ArrayList<LogLimit> limits = null; // new ArrayList(4);
        for (LogLimit limit : _limits) {
            if (limit.matches(log)) {
                if (limits == null) limits = new ArrayList<>(4);
                limits.add(limit);
            }
        }
        return limits;
    }

    /**
     * <p>Base log filename pattern.
     *
     * @return the pattern with the substitutions unexpanded
     */
    public String getBaseLogfilename() {
        return _baseLogfilename;
    }

    /**
     * <p>Configure the base log filename pattern.
     *
     * @param filenamePattern the base log filename pattern, a name in the log dir
     *                        or an absolute path
     */
    public void setBaseLogfilename(String filenamePattern) {
        // '#' is a comment character in loadProps/storeProps
        _baseLogfilename = logFileName(filenamePattern.replace('#', '@'));
    }

    /**
     * <p>The file a configured log filename pattern names. A relative pattern carries
     * no directory of its own - the log dir supplies it - so any directory in the
     * value is dropped. That matters because the shipped default and the shipped
     * override both used to spell the path out as <code>logs/log-router-@.txt</code>
     * from the time before the log dir was a directory of its own, and honouring
     * that segment would bury the logs in <code>&lt;logdir&gt;/logs/</code>.
     * An absolute pattern does name a directory, and is returned unchanged.
     *
     * @param pattern the configured pattern
     * @return the pattern with a relative directory part removed
     * @since 0.9.72+
     */
    static String logFileName(String pattern) {
        File f = new File(pattern);
        return f.isAbsolute() ? pattern : f.getName();
    }

    /**
     * <p>Maximum log file size in bytes before rotation.
     *
     * @return the maximum log file size in bytes
     */
    public int getFileSize() {
        return _fileSize;
    }

    /**
     * <p>Number of rotated log files to keep.
     *
     * @return the rotation limit (number of log files to keep)
     */
    public int getRotationLimit() {
        return _rotationLimit;
    }

    /**
     * <p>Check if gzip compression should be used for rotated log files.
     *
     * @return true if rotated log files should be gzip compressed
     * @since 0.9.56, public since 0.9.57, was pkg private
     */
    public boolean shouldGzip() {
        return _gzip;
    }

    /**
     * <p>Enable or disable gzip compression for rotated log files.
     *
     * @param yes true to enable gzip compression
     * @since 0.9.57
     */
    public void setGzip(boolean yes) {
        _gzip = yes;
    }

    /**
     * <p>Minimum size for gzip compression.
     *
     * @return the minimum size in bytes, or Long.MAX_VALUE if gzip is disabled
     * @since 0.9.56
     */
    long getMinGzipSize() {
        return _gzip ? _minGzipSize : Long.MAX_VALUE;
    }

    /**
     * <p>Save the current logging configuration to disk.
     *
     * @return true if the configuration was saved successfully
     */
    public synchronized boolean saveConfig() {
        Properties props = createConfig();
        try {
            DataHelper.storeProps(props, _locationFile);
            _configLastRead = 0;
            if (_writer != null) {
                _writer.wakeup();
            }
            return true;
        } catch (IOException ioe) {
            getLog(LogManager.class).error("Error saving the config", ioe);
            return false;
        }
    }

    /**
     * <p>Writes the default logging configuration.
     *
     * @return the properties written
     */
    private Properties createConfig() {
        Properties rv = new OrderedProperties();
        rv.setProperty(PROP_FORMAT, new String(_format));
        rv.setProperty(PROP_DATEFORMAT, _dateFormatPattern);
        rv.setProperty(PROP_DISPLAYONSCREEN, Boolean.toString(_displayOnScreen));
        rv.setProperty(PROP_DROP, Boolean.toString(_dropOnOverflow));
        rv.setProperty(PROP_DUP, Boolean.toString(_dropDuplicates));
        rv.setProperty(PROP_LOG_BUFFER_SIZE, Integer.toString(_logBufferSize));

        // prior to 0.9.5, override prop trumped config file
        // as of 0.9.5, override prop trumps config file only if config file is set to default,
        // so it may be set in the UI.
        rv.setProperty(PROP_FILENAME, _baseLogfilename);

        if (_fileSize >= 1024 * 1024) rv.setProperty(PROP_FILESIZE, (_fileSize / (1024 * 1024)) + "m");
        else if (_fileSize >= 1024) rv.setProperty(PROP_FILESIZE, (_fileSize / (1024)) + "k");
        else if (_fileSize > 0) rv.setProperty(PROP_FILESIZE, Integer.toString(_fileSize));
        // if <= 0, don't specify

        rv.setProperty(PROP_ROTATIONLIMIT, Integer.toString(_rotationLimit));
        rv.setProperty(PROP_DEFAULTLEVEL, Log.toLevelString(_defaultLimit));
        rv.setProperty(PROP_DISPLAYONSCREENLEVEL, Log.toLevelString(_onScreenLimit));
        rv.setProperty(PROP_CONSOLEBUFFERSIZE, Integer.toString(_consoleBufferSize));
        rv.setProperty(PROP_FLUSH, Integer.toString(_flushInterval));
        rv.setProperty(PROP_GZIP, Boolean.toString(_gzip));
        rv.setProperty(PROP_MIN_GZIP_SIZE, Long.toString(_minGzipSize));

        for (LogLimit lim : _limits) {
            rv.setProperty(PROP_RECORD_PREFIX + lim.getRootName(), Log.toLevelString(lim.getLimit()));
        }

        return rv;
    }

    /**
     * <p>Zero-copy.
     * For the LogWriter.
     *
     * @return the live bounded record queue the LogWriter drains, handed over without copying
     * @since 0.8.2
     */
    Queue<LogRecord> getQueue() {
        return _records;
    }

    /**
     * <p>Log format characters.
     *
     * @return the format, as a character array
     */
    public char[] getFormat() {
        return _format;
    }

    /**
     * <p>Configure the log format characters.
     *
     * @param fmt the log format characters
     */
    public void setFormat(char[] fmt) {
        _format = fmt;
    }

    /**
     * <p>Any usage of returned formatter must be synchronized!
     * @return the date format
     */
    public SimpleDateFormat getDateFormat() {
        return _dateFormat;
    }

    /**
     * <p>Date format pattern string.
     *
     * @return the pattern used for the log dates
     */
    public String getDateFormatPattern() {
        return _dateFormatPattern;
    }

    /**
     * <p>Flush any pending records to disk.
     * Blocking up to 250 ms.
     *
     * @since 0.9.3
     */
    @Override
    public void flush() {
        if (_writer != null) {
            int i = 50;
            while ((!_records.isEmpty()) && i-- > 0) {
                synchronized (_writer) {
                    _writer.notifyAll();
                }
                try {
                    Thread.sleep(5);
                } catch (InterruptedException ie) {
                    // interrupted during flush sleep, continue
                }
            }
        }
    }

    /**
     * <p>Shut down the log manager, flushing and stopping the writer.
     */
    public synchronized void shutdown() {
        _shutdown = true;
        if (_writer != null) {
            flush(); // try to prevent out-of-order logging at shutdown
            // this could generate out-of-order messages
            // Gitlab #363 Mac hangs in DTG displaying the popup
            // after right-clicking the dock icon and selecting Quit
            if (!SystemVersion.isMac()) {
                _writer.flushRecords(false);
            }
            _writer.stopWriting();
            synchronized (_writer) {
                _writer.notifyAll();
            }
        }
        _records.clear();
        _limits.clear();
        _logs.clear();
        _consoleBuffer.clear();
    }

    /** <p>Thread flushing the logs at shutdown. */
    private class ShutdownHook extends I2PAppThread {
        /** <p>Flushes the logs when the JVM exits. */
        private ShutdownHook() {}

        /**
         * <p>Shut down the log manager.
         */
        @Override
        public void run() {
            setName("LogShutdown");
            shutdown();
        }
    }

    /**
     * <p>Convenience method for LogRecordFormatter.
     *
     * @return the router context this LogManager was created in
     * @since 0.7.14
     */
    I2PAppContext getContext() {
        return _context;
    }
}
