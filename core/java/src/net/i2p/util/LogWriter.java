package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.app.ClientAppManager;
import net.i2p.app.NotificationService;

import java.util.Queue;

/**
 * <p>Log writer thread that pulls log records from the LogManager and writes them to
 * the log.  This also periodically instructs the LogManager to reread its config
 * file.
 *
 * @since 0.9.19 pulled from {@link FileLogWriter} so Android may extend; renamed from LogWriterBase in 0.9.26
 */
abstract class LogWriter implements Runnable {
    /** <p>Every 10 seconds? Why? Just have the gui force a reread after a change?? */
    private static final long CONFIG_READ_INTERVAL = (long) 50 * 1000;

    /** <p>Ajax refresh interval. */
    static final long FLUSH_INTERVAL = (long) 15 * 1000;
    /** <p>Shortest interval between the flushes. */
    private static final long MIN_FLUSH_INTERVAL = (long) 2 * 1000;
    /** <p>Longest interval between the flushes. */
    private static final long MAX_FLUSH_INTERVAL = 5 * (long) 60 * 1000;
    /** <p>Whether the displayed buffer shows newest first, false for oldest first. */
    private static final boolean BUFFER_DISPLAYED_REVERSE = true;
    /** <p>Timestamp of last config reread. */
    private volatile long _lastReadConfig;
    /**
     * <p>The log manager owning this writer and its context.
     */
    protected final LogManager _manager;

    /** <p>Whether the writer should continue writing. */
    protected volatile boolean _write;
    /** <p>The last record displayed. */
    private LogRecord _last;
    /** <p>Timestamp of the first record displayed. */
    private long _firstTimestamp;
    /** <p>The current interval between the flushes, in milliseconds. */
    private volatile long _flushInterval = FLUSH_INTERVAL;

    /**
     * <p>Creates a new LogWriter.
     *
     * @param manager the log manager
     */
    public LogWriter(LogManager manager) {
        _manager = manager;
        _lastReadConfig = Clock.getInstance().now();
    }

    /**
     * <p>File may not exist or have old logs in it if not opened yet.
     *
     * @return non-null
     */
    public abstract String currentFile();

    /**
     * <p>Write the provided LogRecord to the writer.
     *
     * @param rec the LogRecord to write.
     * @param formatted a String pre-formatted from rec, may be ignored.
     */
    protected abstract void writeRecord(LogRecord rec, String formatted);

    /**
     * <p>Write a single String verbatim to the writer.
     *
     * @param priority the level to log the line at.
     * @param line the String to write.
     */
    protected abstract void writeRecord(int priority, String line);

    /** <p>Flush the writer output. */
    protected abstract void flushWriter();

    /** <p>Close the writer. */
    protected abstract void closeWriter();

    /** <p>Stop the log writer thread. */
    public void stopWriting() {
        _write = false;
    }

    /**
     * <p>Flush interval for the log writer, clamped to the supported range.
     *
     * @param interval the interval in milliseconds
     * @since 0.9.18
     */
    public void setFlushInterval(long interval) {
        _flushInterval = Math.min(MAX_FLUSH_INTERVAL, Math.max(MIN_FLUSH_INTERVAL, interval));
    }

    /**
     * <p>Wake up the writer to immediately re-read config and flush pending records.
     *
     * @since 0.9.70+
     */
    public void wakeup() {
        _lastReadConfig = 0;
        synchronized (this) {
            this.notifyAll();
        }
    }

    /**
     * <p>Write loop, flushing records and rereading config until stopped.
     */
    @Override
    public void run() {
        _write = true;
        // don't bother on Android
        final boolean shouldReadConfig = !SystemVersion.isAndroid();
        try {
            while (_write) {
                flushRecords();
                if (_write && shouldReadConfig) rereadConfig();
            }
        } catch (RuntimeException e) {
            System.err.println("Error writing the log: " + e);
            e.printStackTrace();
        }
        closeWriter();
    }

    /**
     * <p>Flush pending log records.
     */
    public void flushRecords() {
        flushRecords(true);
    }

    /**
     * <p>Flush pending log records, optionally waiting for new ones.
     *
     * @param shouldWait whether to wait for new records
     */
    public void flushRecords(boolean shouldWait) {
        try {
            // zero copy, drain the manager queue directly
            Queue<LogRecord> records = _manager.getQueue();
            if (records == null) return;
            if (!records.isEmpty()) {
                if (_last != null && _firstTimestamp < _manager.getContext().clock().now() - 30 * 60 * 1000) _last = null;
                LogRecord rec;
                int dupCount = 0;
                while ((rec = records.poll()) != null) {
                    if (_manager.shouldDropDuplicates() && rec.equals(_last)) {
                        dupCount++;
                    } else {
                        if (dupCount > 0) {
                            writeDupMessage(dupCount, _last);
                            dupCount = 0;
                        }
                        writeRecord(rec);
                        _firstTimestamp = rec.getDate();
                    }
                    _last = rec;
                }
                if (dupCount > 0) {
                    writeDupMessage(dupCount, _last);
                }
                flushWriter();
            }
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            if (shouldWait) {
                try {
                    synchronized (this) {
                        this.wait(_flushInterval);
                    }
                } catch (InterruptedException ie) { // nop
                }
            }
        }
    }

    /**
     * <p>Write a msg with the date stamp of the last duplicate.
     *
     * @param dupCount how many identical messages were omitted
     * @param lastRecord the last of the omitted duplicates, supplying priority and date
     * @since 0.9.21
     */
    private void writeDupMessage(int dupCount, LogRecord lastRecord) {
        String dmsg = dupMessage(dupCount, lastRecord, false, false);
        writeRecord(lastRecord.getPriority(), dmsg);
        if (_manager.getDisplayOnScreenLevel() <= lastRecord.getPriority() && _manager.displayOnScreen()) System.out.print(dmsg);
        dmsg = dupMessage(dupCount, lastRecord, BUFFER_DISPLAYED_REVERSE, true);
        _manager.getBuffer().add(dmsg);
        if (lastRecord.getPriority() >= Log.ERROR) _manager.getBuffer().addCritical(dmsg);
    }

    /**
     * <p>Return a msg with the date stamp of the last duplicate.
     *
     * @param dupCount how many identical messages were omitted
     * @param lastRecord the last of the omitted duplicates, supplying the date stamp
     * @param reverse true for the down arrows used in the reverse-display buffer, false for up
     * @param html true to use HTML arrow entities, ignored on Android
     * @return the formatted omission message, terminated with the log newline marker
     * @since 0.9.3
     */
    private String dupMessage(int dupCount, LogRecord lastRecord, boolean reverse, boolean html) {
        boolean nohtml = !html || SystemVersion.isAndroid();
        String arrows = reverse ? (nohtml ? "vvv" : "&darr; &darr; &darr; ") : (nohtml ? "^^^" : "&uarr; &uarr; &uarr; ");
        return LogRecordFormatter.getWhen(_manager, lastRecord) + " | " + arrows + ' ' + ngettext("{0} similar message omitted", "{0} similar messages omitted", dupCount) + LogRecordFormatter.NL;
    }

    /** <p>Bundle of the common translated strings. */
    private static final String BUNDLE_NAME = "net.i2p.util.messages";
    /** <p>Bundle of the router translated strings. */
    private static final String ROUTER_BUNDLE_NAME = "net.i2p.router.web.messages";

    /**
     * <p>Choose the singular or plural form for a translated count.
     *
     * @param b the singular form
     * @param c the plural form
     * @param a the count selecting which form applies
     * @return the translated form for that count
     * @since 0.9.3
     */
    private String ngettext(String b, String c, int a) {
        return Translate.getString(a, b, c, _manager.getContext(), BUNDLE_NAME);
    }

    /** <p>Re-reads the display settings from the config. */
    private void rereadConfig() {
        long now = Clock.getInstance().now();
        if (now - _lastReadConfig > CONFIG_READ_INTERVAL) {
            _manager.rereadConfig();
            _lastReadConfig = now;
        }
    }

    /**
     * <p>Writes one record to the log file.
     *
     * @param rec the record to write
     */
    private void writeRecord(LogRecord rec) {
        String val = LogRecordFormatter.formatRecord(_manager, rec, true);
        writeRecord(rec, val);

        // we always add to the console buffer, but only sometimes write to stdout
        _manager.getBuffer().add(val);
        int priority = rec.getPriority();
        if (priority >= Log.ERROR) _manager.getBuffer().addCritical(val);
        // Default is CRIT
        if (_manager.getDisplayOnScreenLevel() <= priority) {
            if (_manager.displayOnScreen()) {
                // wrapper and android logs already do time stamps, so reformat without the date
                if (_manager.getContext().hasWrapper() || SystemVersion.isAndroid()) System.out.print(LogRecordFormatter.formatRecord(_manager, rec, false));
                else System.out.print(val);

                //
                //  Display a popup on DTG
                //  Experimental, may disable or add a separate config after testing
                //  These also aren't translated.
                //  May be appropriate for advanced users only.
                //
                String msg = rec.getMessage();
                if (priority >= Log.ERROR && msg != null && !SystemVersion.isAndroid()) {
                    ClientAppManager cmgr = _manager.getContext().clientAppManager();
                    if (cmgr != null) {
                        NotificationService ns = (NotificationService) cmgr.getRegisteredApp("desktopgui");
                        if (ns != null) {
                            String name;
                            Class cls = rec.getSource();
                            if (cls != null) {
                                name = cls.getSimpleName();
                            } else {
                                name = rec.getSourceName();
                                if (name == null) name = "I2P";
                            }
                            // the class name usually won't be translated,
                            // but it will be for "Router"
                            String tname = Translate.getString(name, _manager.getContext(), ROUTER_BUNDLE_NAME);
                            ns.notify(name, null, priority, tname, msg, null);
                        }
                    }
                }
            }
        }
    }
}
