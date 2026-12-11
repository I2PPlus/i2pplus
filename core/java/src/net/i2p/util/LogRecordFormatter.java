package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * <p>Render a log record according to the log manager's settings.
 */
class LogRecordFormatter {

    /**
     * <p>Constructor. Every method here is static and reads only its arguments,
     * so an instance carries no state of its own.
     */
    LogRecordFormatter() {}

    /** <p>Line separator. */
    static final String NL = System.getProperty("line.separator");
    /** <p>Max length for the source class name column. */
    private static final int MAX_WHERE_LENGTH = 16;
    /** <p>Max length for the thread name column — 12 fits SAM-PoolWkr.9 with 1-digit suffix. */
    private static final int MAX_THREAD_LENGTH = 12;
    /** <p>Max length for the priority label column. */
    private static final int MAX_PRIORITY_LENGTH = 5;
    /** <p>Joins the fields of a log line. */
    private static final String SEPARATOR = "| ";
    /**
     * <p>Marks text shortened to fit the column. Kept to plain ASCII on purpose: this
     * marker is part of the fixed-width framing of every log line, so a viewer
     * that decodes the file as something other than UTF-8 - a terminal with
     * LANG=C or POSIX, or an editor defaulting to CP1252 - renders it as three
     * cells and pushes the rest of the line right by two. The column alignment
     * then looks broken even though the file is correct UTF-8. A non-ASCII marker
     * also cannot be fixed with a byte-order mark, which a non-UTF-8 terminal
     * renders as three more stray cells.
     * <p>
     * Two characters, both monospace, and {@link #padOrTruncate} subtracts the
     * marker's own length, so the output width is unchanged.
     */
    private static final String ELLIPSIS = "..";
    /** <p>Anchor open tag stripped from messages in the LogManager.MESSAGE format. */
    private static final Pattern LINK_OPEN = Pattern.compile("<a[^>]*>");
    /** <p>Anchor close tag stripped from messages in the LogManager.MESSAGE format. */
    private static final Pattern LINK_CLOSE = Pattern.compile("</a>");

    /**
     * <p>The padded priority labels, by language, so a log line does not do a
     * bundle lookup per record. Published as one immutable map, so a reader
     * never sees a half-filled set, and two contexts that disagree on the
     * language cannot make each other rebuild it on every record.
     */
    private static volatile Map<String, Priorities> _priorities = Collections.emptyMap();

    /**
     * <p>Format a log record per manager settings.
     *
     * @param manager the log manager with format configuration
     * @param rec the log record to format
     * @return the formatted log line
     */
    public static String formatRecord(LogManager manager, LogRecord rec) {
        return formatRecord(manager, rec, true);
    }

    /**
     * <p>Render one log record, optionally omitting the date.
     *
     * @param manager the log manager whose format configuration drives the layout
     * @param rec the log record to render, whose throwable is appended as a stack trace
     * @param showDate if false, skip any date in the format (use when writing to wrapper log)
     * @return the formatted log line, ending in a newline
     * @since 0.8.2
     */
    static String formatRecord(LogManager manager, LogRecord rec, boolean showDate) {
        int size = 128 + rec.getMessage().length();
        if (rec.getThrowable() != null) size += 512;
        StringBuilder buf = new StringBuilder(size);
        char[] format = manager.getFormat();
        for (int i = 0; i < format.length; ++i) {
            switch (format[i]) {
                case LogManager.DATE: if (showDate) buf.append(getWhen(manager, rec));
                    else if (i + 1 < format.length && format[i + 1] == ' ') i++; // skip following space
                    break;
                case LogManager.CLASS: buf.append(getWhere(rec));
                    break;
                case LogManager.THREAD: buf.append(getThread(rec));
                    break;
                case LogManager.PRIORITY: buf.append(SEPARATOR).append(getPriority(rec, manager.getContext()));
                    break;
                case LogManager.MESSAGE: String msg = rec.getMessage();
                    if (msg != null) {
                        // Strip <a>...</a> to just inner text for both raw and console
                        // logs. Both tags need a '<', so the guard skips the two
                        // Matcher passes for the overwhelming majority of records.
                        if (msg.indexOf('<') >= 0) {
                            msg = LINK_OPEN.matcher(msg).replaceAll("");
                            msg = LINK_CLOSE.matcher(msg).replaceAll("");
                        }
                        buf.append(msg);
                    }
                    break;
                default: buf.append(format[i]);
                    break;
            }
        }
        buf.append(NL);
        if (rec.getThrowable() != null) {
            StringWriter sw = new StringWriter(512);
            PrintWriter pw = new PrintWriter(sw);
            rec.getThrowable().printStackTrace(pw);
            pw.flush();
            buf.append(sw.toString());
        }
        return buf.toString();
    }

    /**
     * <p>Format thread name to exactly MAX_THREAD_LENGTH chars, padded or truncated.
     *
     * @param logRecord the record whose thread name is rendered
     * @return the thread name, padded with spaces or truncated to fit the column
     */
    private static String getThread(LogRecord logRecord) {
        return padOrTruncate(logRecord.getThreadName(), MAX_THREAD_LENGTH);
    }

    /**
     * <p>Format the record timestamp.
     *
     * @param manager the log manager supplying the date format, shared and
     *                therefore not thread-safe
     * @param logRecord the record whose date field is rendered
     * @return the formatted timestamp string
     */
    public static String getWhen(LogManager manager, LogRecord logRecord) {
        SimpleDateFormat fmt = manager.getDateFormat();
        Date d = new Date(logRecord.getDate());
        synchronized (fmt) {
            return fmt.format(d);
        }
    }

    /**
     * <p>Name of the bundle for the level names, deliberately not translated
     * outside that bundle.
     */
    private static final String BUNDLE_NAME = "net.i2p.util.messages";

    static {
        // just for tagging
        _x("CRIT"); _x("ERROR"); _x("WARN"); _x("INFO"); _x("DEBUG");
    }

    /**
     * <p>Return the localized priority label.
     *
     * @param rec the record whose priority level is labeled
     * @param ctx the context used to select the translation language
     * @return the localized level name, padded or truncated to the column width
     * @since 0.7.14
     */
    private static String getPriority(LogRecord rec, I2PAppContext ctx) {
        String lang = Translate.getLanguage(ctx);
        Priorities p = _priorities.get(lang);
        if (p == null)
            p = resolvePriorities(lang, ctx);
        return p._labels[labelIndex(rec.getPriority())];
    }

    /**
     * <p>Resolve the five priority labels for one language, once per language.
     * Only the language can change, and only on a config change, so the bundle
     * lookups and the padding are done there rather than on every record.
     * Package-visible for the test of the cache against the direct lookup.
     *
     * @param lang the two-letter language from {@link Translate#getLanguage}
     * @param ctx the context to resolve the bundle in
     * @return the padded labels for that language
     * @since 0.9.72+
     */
    static Priorities resolvePriorities(String lang, I2PAppContext ctx) {
        int len = "de".equals(lang) ? 8 : MAX_PRIORITY_LENGTH; // KRITISCH
        String[] labels = new String[5];
        for (int i = 0; i < labels.length; i++)
            labels[i] = padOrTruncate(Translate.getString(Log.toLevelString(Log.DEBUG + i * 10),
                                                          ctx, BUNDLE_NAME), len);
        Priorities rv = new Priorities(labels);
        // publish a whole new map, so a reader never sees a partial one
        Map<String, Priorities> next = new HashMap<>(_priorities);
        next.put(lang, rv);
        _priorities = Collections.unmodifiableMap(next);
        return rv;
    }

    /**
     * <p>Index of the label for a log level in the five-entry array, mapped the
     * same way as {@link Log#toLevelString}, including how that method treats a
     * level between the defined ones: it is not rounded, it is the low end.
     *
     * @param level the log level, {@link Log#DEBUG} through {@link Log#CRIT}
     * @return 0 for debug through 4 for critical
     * @since 0.9.72+
     */
    static int labelIndex(int level) {
        switch (level) {
            case Log.DEBUG: return 0;
            case Log.INFO: return 1;
            case Log.WARN: return 2;
            case Log.ERROR: return 3;
            case Log.CRIT: return 4;
        }
        return level > Log.CRIT ? 4 : 0;
    }

    /**
     * <p>The labels cached for one language, or null if none are cached for it.
     * Package-visible so a test can show that resolving a second language does
     * not evict the first, which is what keeps two contexts from rebuilding on
     * every record.
     *
     * @param lang the two-letter language
     * @return the cached labels, or null
     * @since 0.9.72+
     */
    static Priorities cachedPriorities(String lang) {
        return _priorities.get(lang);
    }

    /** <p>The padded priority labels of one language, immutable once published. */
    static class Priorities {
        /** <p>Padded labels, indexed by {@link LogRecordFormatter#labelIndex}. */
        final String[] _labels;

        /**
         * <p>Hold one language's labels.
         *
         * @param labels the padded labels, indexed by
         *               {@link LogRecordFormatter#labelIndex}
         */
        Priorities(String[] labels) {
            _labels = labels;
        }
    }

    /**
     * <p>Format the source class name, padded or truncated to MAX_WHERE_LENGTH.
     *
     * @param rec the record whose source class is rendered
     * @return the source class name, or "&lt;none&gt;" when the record has no source
     */
    private static String getWhere(LogRecord rec) {
        String src = (rec.getSource() != null ? rec.getSource().getName() : rec.getSourceName());
        if (src == null) src = "<none>";
        return padOrTruncate(src, MAX_WHERE_LENGTH);
    }

    /**
     * <p>Truncate or pad to exactly {@code size} chars; if truncated, keeps the
     * suffix and prefixes it with the {@link #ELLIPSIS} marker, whose own length
     * is subtracted from what is kept, so column width stays constant with no
     * padding compensation.
     * <p>
     * Used for the thread, source, and priority columns so every log line has
     * fixed-width output regardless of the underlying name length.
     *
     * @param str the raw name, or null (treated as empty)
     * @param size the exact output width, must be &gt; 0
     * @return a string of exactly {@code size} chars: right-padded with spaces
     *         when short, or the tail of {@code str} prefixed with
     *         {@link #ELLIPSIS} when longer than {@code size}. The tail is
     *         whatever fits after the marker, which may be nothing at all when
     *         the marker is as wide as the column.
     * @since 0.9.71+
     */
    static String padOrTruncate(String str, int size) {
        StringBuilder buf = new StringBuilder(size);
        if (str == null) str = "";
        if (str.length() > size) {
            // Derived from the marker's own length, and floored, so a column
            // narrower than the marker cannot run the index off the string.
            int keep = Math.max(0, size - ELLIPSIS.length());
            str = str.substring(str.length() - keep);
            buf.append(ELLIPSIS);
        }
        buf.append(str);
        while (buf.length() < size) buf.append(' ');
        return buf.toString();
    }

    /**
     * <p>Mark a string for extraction by xgettext and translation.
     * Use this only in static initializers.
     * It does not translate!
     *
     * @param s the string to mark for extraction
     * @return the string, unchanged and untranslated
     */
    private static String _x(String s) {
        return s;
    }
}
