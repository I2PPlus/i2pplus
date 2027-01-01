package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;

import java.util.List;
import java.util.Locale;

/**
 * <p>Wrapper class for whatever logging system I2P uses.  This class should be
 * instantiated and kept as a variable for each class it is used by, e.g.
 * <code>private final Log _log = context.logManager().getLog(MyClassName.class);</code>
 * <p>
 * If there is anything in here that doesn't make sense, turn off your computer and go fly a kite.
 *
 */
public class Log {
    /** <p>The class logging through this. */
    private final Class<?> _class;
    /** <p>Name of that class, for the records. */
    private final String _className;
    /** <p>Logger name, usually the class name. */
    private final String _name;
    /** <p>Priority below which messages are dropped. */
    private int _minPriority;
    /** <p>The scope whose settings apply. */
    private final LogScope _scope;
    /** <p>The manager holding this logger. */
    private final LogManager _manager;

    /**
     * <p>Priority of a diagnostic message, for debugging only.
     * Higher values are more severe; a message is recorded when its priority
     * is at least the logger's configured minimum.
     */
    public static final int DEBUG = 10;
    /**
     * <p>Priority of an informational message about normal operation.
     * Higher values are more severe; a message is recorded when its priority
     * is at least the logger's configured minimum.
     */
    public static final int INFO = 20;
    /**
     * <p>Priority of a message about a condition that may need attention.
     * Higher values are more severe; a message is recorded when its priority
     * is at least the logger's configured minimum.
     */
    public static final int WARN = 30;
    /**
     * <p>Priority of a message about a failure the router recovered from.
     * Higher values are more severe; a message is recorded when its priority
     * is at least the logger's configured minimum.
     */
    public static final int ERROR = 40;
    /**
     * <p>Priority of a message about a failure the router could not recover from.
     * Higher values are more severe; a message is recorded when its priority
     * is at least the logger's configured minimum.
     */
    public static final int CRIT = 50;

    /**
     * <p>Property value selecting DEBUG messages in the config file.
     */
    public static final String STR_DEBUG = "DEBUG";
    /**
     * <p>Property value selecting INFO messages in the config file.
     */
    public static final String STR_INFO = "INFO";
    /**
     * <p>Property value selecting WARN messages in the config file.
     */
    public static final String STR_WARN = "WARN";
    /**
     * <p>Property value selecting ERROR messages in the config file.
     */
    public static final String STR_ERROR = "ERROR";
    /**
     * <p>Property value selecting CRIT messages in the config file.
     */
    public static final String STR_CRIT = "CRIT";

    /**
     * <p>Integer log level for a string level name.
     *
     * @param level the level name to convert, matched case-insensitively
     * @return the integer level
     */
    public static int getLevel(String level) {
        if (level == null) return ERROR;
        level = level.toUpperCase(Locale.US);
        if (STR_DEBUG.startsWith(level)) return DEBUG;
        if (STR_INFO.startsWith(level)) return INFO;
        if (STR_WARN.startsWith(level)) return WARN;
        if (STR_ERROR.startsWith(level)) return ERROR;
        if (STR_CRIT.startsWith(level)) return CRIT;
        return ERROR;
    }

    /**
     * <p>Convert a log level integer to its string representation.
     *
     * @param level the integer level
     * @return the level string
     */
    public static String toLevelString(int level) {
        switch (level) {
            case DEBUG: return STR_DEBUG;
            case INFO: return STR_INFO;
            case WARN: return STR_WARN;
            case ERROR: return STR_ERROR;
            case CRIT: return STR_CRIT;
        }
        return (level > CRIT ? STR_CRIT : STR_DEBUG);
    }

    /**
     * <p>Warning - not recommended.
     * Use {@link net.i2p.I2PAppContext#getGlobalContext}{@code logManager().getLog(}cls).
     *
     * @param cls the class whose name prefixes each line logged through this log
     */
    public Log(Class<?> cls) {
        this(I2PAppContext.getGlobalContext().logManager(), cls, null);
        _manager.addLog(this);
    }

    /**
     * <p>Warning - not recommended.
     * Use {@link net.i2p.I2PAppContext#getGlobalContext}{@code logManager().getLog(}name).
     *
     * @param name the log's name, used in place of a class name to prefix each line
     */
    public Log(String name) {
        this(I2PAppContext.getGlobalContext().logManager(), null, name);
        _manager.addLog(this);
    }

    /**
     * <p>Create a log bound to a class.
     *
     * @param manager the manager this log reports to
     * @param cls the class whose name scopes the log
     */
    Log(LogManager manager, Class<?> cls) {
        this(manager, cls, null);
    }

    /**
     * <p>Create a log bound to a name.
     *
     * @param manager the manager this log reports to
     * @param name the name that scopes the log
     */
    Log(LogManager manager, String name) {
        this(manager, null, name);
    }

    /**
     * <p>Create a log bound to either a class or a name.
     *
     * @param manager the manager this log reports to
     * @param cls the class whose name scopes the log, or null when scoping by name
     * @param name the name that scopes the log, or null when scoping by class
     */
    Log(LogManager manager, Class<?> cls, String name) {
        _manager = manager;
        _class = cls;
        _className = cls != null ? cls.getName() : null;
        _name = name;
        _minPriority = DEBUG;
        _scope = new LogScope(name, cls);
    }

    /**
     * <p>Log a message at the given priority.
     *
     * @param priority one of DEBUG, INFO, WARN, ERROR or CRIT
     * @param msg the message text to record
     */
    public void log(int priority, String msg) {
        if (priority >= _minPriority) {
            _manager.addRecord(new LogRecord(_class, _name, Thread.currentThread().getName(), priority, msg, null));
        }
    }

    /**
     * <p>Log a message with a throwable at the given priority.
     *
     * @param priority one of DEBUG, INFO, WARN, ERROR or CRIT
     * @param msg the message text to record
     * @param t the throwable whose stack trace is logged alongside the message
     */
    public void log(int priority, String msg, Throwable t) {
        if (priority >= _minPriority) {
            _manager.addRecord(new LogRecord(_class, _name, Thread.currentThread().getName(), priority, msg, t));
        }
    }

    /**
     * <p>Always log this message with the given priority, ignoring current minimum priority level.
     * This allows an INFO message about changing port numbers, for example, to always be logged.
     *
     * @param priority the level to record the message at (DEBUG, INFO, WARN, ERROR
     * @param msg the message text, passed to the log manager's record formatter
     * @since 0.8.2
     *        or CRIT), used regardless of this log's configured minimum level
     */
    public void logAlways(int priority, String msg) {
        _manager.addRecord(new LogRecord(_class, _name, Thread.currentThread().getName(), priority, msg, null));
    }

    /**
     * <p>The repeat suppressor backing the {@code *Throttled} methods.
     * <p>Lazily created: most logging classes never throttle anything, and this class is
     * instantiated for every class that logs.
     */
    private volatile LogSuppressor _suppressor;

    /**
     * <p>Log a message at the given priority, collapsing repeats of the same condition.
     * <p>The first occurrence of {@code key} is always written. After that, an
     * occurrence is written once {@link LogSuppressor#DEFAULT_BURST} repeats have
     * accumulated or {@link LogSuppressor#DEFAULT_WINDOW_MS} have passed, and the line
     * then states how many were collapsed. Use this instead of a plain call when the
     * same condition can repeat thousands of times a minute: the volume hides other
     * messages and drives log rotation for no diagnostic gain. Where that shape does not
     * fit how often the condition fires, pass a suppressor of your own to
     * {@link #throttled(int, LogSuppressor, String, String)}.
     *
     * @param priority the priority level
     * @param key stable identifier for the condition; must not vary per occurrence
     * @param msg the message text to record on the first occurrence and then per burst
     * @return true if the message was written, false if it was suppressed
     * @since 0.9.71+
     */
    public boolean throttled(int priority, String key, String msg) {
        if (priority < _minPriority) {
            return false;
        }
        return throttled(priority, getSuppressor(), key, msg);
    }

    /**
     * <p>Log a message at the given priority, collapsing repeats with a suppressor the
     * caller chose. See {@link #throttled(int, String, String)} for what collapsing means.
     * <p>The shared suppressor's shape - {@value LogSuppressor#DEFAULT_BURST} repeats, then
     * quiet for {@value LogSuppressor#DEFAULT_WINDOW_MS} ms - is right for a condition that
     * fires thousands of times a minute and wrong for one that fires once a minute: a
     * repeat that arrives after the window has expired is due on time, so the call
     * collapses nothing while reading as though it did. Measured on a live router on
     * 2026-12-30: 663 abandoned connects in 240 minutes, 188 of them to one destination at
     * one every 77 seconds, and not one row carried a tally.
     *
     * @param priority the priority level
     * @param sup the suppressor for this condition, from {@link LogSuppressor}, never null
     * @param key stable identifier for the condition; must not vary per occurrence
     * @param msg the message text to record on the first occurrence and then per burst
     * @return true if the message was written, false if it was suppressed
     * @since 0.9.72+
     */
    public boolean throttled(int priority, LogSuppressor sup, String key, String msg) {
        if (priority < _minPriority) {
            return false;
        }
        LogSuppressor.Decision d = sup.record(key);
        if (!d.log) {
            return false;
        }
        log(priority, suppressedClause(msg, d.suppressed));
        return true;
    }

    /**
     * <p>The repeat suppressor for this log, created on first use.
     *
     * @return the shared suppressor for the {@code *Throttled} methods, never null
     * @since 0.9.72+
     */
    private LogSuppressor getSuppressor() {
        LogSuppressor sup = _suppressor;
        if (sup == null) {
            sup = new LogSuppressor();
            _suppressor = sup;
        }
        return sup;
    }

    /**
     * <p>Add the count of collapsed repeats to the entry being written.
     * <p>The count rides on the entry's last line in shorthand: as
     * {@code Suppressed: N} it did not fit on a 90-character row and was pushed
     * onto a continuation line of its own, where it spent a whole row of the log
     * on two words and read as a separate finding rather than a tally of the row
     * above it. Measured over one ring's worth of logs, 947 tallies spent a row of
     * their own this way. A row that is already near the house maximum is re-wrapped
     * at its last segment boundary instead of being pushed over it - see
     * {@link #placeTally}.
     * <p>{@code (1/7 shown)} says what happened in the fewest characters: this row
     * is one of seven occurrences of the condition. The total is the useful half,
     * so it is the number printed; a reader who wants the count of hidden repeats
     * subtracts one.
     *
     * @param msg the entry as the caller wrote it, possibly with continuation lines
     * @param suppressed how many repeats this entry stands in for, 0 for the first
     * @return the entry with the tally appended to its last line, unchanged when
     *         nothing was collapsed
     * @since 0.9.72+
     */
    static String suppressedClause(String msg, long suppressed) {
        return placeTally(msg, suppressedTally(suppressed));
    }

    /** <p>House maximum for one emitted log line. A row may go a little over when a
     *  single indivisible value cannot be split, never further by choice. */
    static final int LINE_LIMIT = 100;

    /** <p>The separator between the segments of one row. */
    private static final String SEGMENT = " * ";

    /** <p>What starts a continuation line of an entry that had to be re-wrapped. */
    private static final String CONTINUATION = "* ";

    /** <p>Marks a value cut short by {@link #bounded}, counted inside the budget. */
    private static final String TRUNCATION = "...";

    /**
     * <p>Attach the tally to the entry's last line, re-wrapping that line only when
     * the tally would push it past {@link #LINE_LIMIT}.
     * <p>The tally rides the line it counts whenever it fits there, and never sits
     * alone on a row of its own: a tally on a row by itself reads as a separate
     * finding, and 947 of them spent a whole row of one ring's log on two words.
     * But a row already near the limit plus a 14-character tally is over it, and
     * measured over the ring that is how 8,018 rows across 1,022 shapes got there -
     * more than half of every over-long row the router writes. So the row is
     * re-wrapped at its last segment boundary, which is how a row with more
     * segments than one line holds is written everywhere else: the tally stays with
     * a segment, the event stays one event, and both lines come back inside the
     * limit. A row with no boundary to break at - one long indivisible value -
     * keeps the tally inline and goes over by the clause's length.
     *
     * @param msg the entry as the caller wrote it, possibly with continuation lines
     * @param tally the tally to attach, from {@link #suppressedTally}, empty for none
     * @return the entry with the tally attached, one line where it fits, otherwise
     *         the last line re-wrapped around it
     * @since 0.9.72+
     */
    public static String placeTally(String msg, String tally) {
        if (tally.isEmpty()) {
            return msg;
        }
        int nl = msg.lastIndexOf('\n');
        String head = nl < 0 ? "" : msg.substring(0, nl + 1);
        String last = nl < 0 ? msg : msg.substring(nl + 1);
        if (last.length() + tally.length() <= LINE_LIMIT) {
            return msg + tally;
        }
        for (int cut = last.lastIndexOf(SEGMENT); cut > 0; cut = last.lastIndexOf(SEGMENT, cut - 1)) {
            String keep = last.substring(0, cut);
            String move = last.substring(cut + SEGMENT.length());
            String moved = CONTINUATION + move + tally;
            if (keep.length() <= LINE_LIMIT && moved.length() <= LINE_LIMIT) {
                return head + keep + '\n' + moved;
            }
        }
        return msg + tally;
    }

    /**
     * <p>The collapsed-repeats tally in shorthand, for a caller that rate-limits on
     * its own instead of going through {@link #throttled}.
     * <p>One form everywhere: the same tally written {@code * Suppressed: N} at
     * one site and {@code (1/N shown)} at another reads as two different facts,
     * and the long form is the one that got pushed onto a row of its own.
     *
     * @param suppressed how many repeats the row stands in for, 0 for none
     * @return {@code " (1/N shown)"} where N is the repeats plus the row being
     *         written, empty when nothing was collapsed
     * @since 0.9.72+
     */
    public static String suppressedTally(long suppressed) {
        return suppressed > 0 ? " (1/" + (suppressed + 1) + " shown)" : "";
    }

    /**
     * <p>A clause raised to start a segment.
     * <p>The first word of every {@code * key: value} segment is capitalized, so a
     * row reads as a list of statements rather than a run of prose. Several helpers
     * return a clause that is also used mid-sentence - an establish state's words
     * appear after "Rejected while" as well as after "State: " - and those keep the
     * lower case; the call site that puts the clause in a segment raises it here.
     * <p>Only the first letter changes: an identifier, a protocol name or a hash
     * inside the clause keeps its own case.
     *
     * @param clause the text to start a segment, may be null or empty
     * @return the same text with its first letter upper case, {@code clause}
     *         unchanged when it is null or empty
     * @since 0.9.72+
     */
    public static String capitalized(String clause) {
        if (clause == null || clause.isEmpty()) {return clause;}
        char first = clause.charAt(0);
        if (Character.isUpperCase(first)) {return clause;}
        return Character.toUpperCase(first) + clause.substring(1);
    }

    /**
     * <p>The same row for a caller holding its segments in a list rather than writing them
     * out at the call site: see {@link #packRow(String, String...)}.
     *
     * @param head the row up to its first segment, never null
     * @param segments each a {@code key: value} pair; null or empty entries are skipped
     * @return the row, on one line when the segments fit the column, never null
     * @since 0.9.72+
     */
    public static String packRow(String head, List<String> segments) {
        return packRow(head, segments.toArray(new String[0]));
    }

    /**
     * <p>A log row: its head, then its segments, packed onto as few lines as the column
     * allows.
     * <p>A row that breaks after its head whatever the segments hold spends a whole line
     * on a short breakdown - one ban cause under a 25-character head, one expiry duration
     * under a 45-character one, one host under a 62-character one - and the reader pays a
     * line for it. Segments go on the head's line while they fit inside
     * {@value #LINE_LIMIT} columns, and only the overflow starts a continuation, breaking
     * between segments and never inside a value.
     *
     * @param head the row up to its first segment, never null
     * @param segments each a {@code key: value} pair; null or empty entries are skipped
     * @return the row, on one line when the segments fit the column, never null
     * @since 0.9.72+
     */
    public static String packRow(String head, String... segments) {
        StringBuilder rv = new StringBuilder(head.length() + 64);
        rv.append(head);
        int line = head.length();
        for (String seg : segments) {
            if (seg == null || seg.isEmpty()) {continue;}
            if (line + seg.length() + SEGMENT.length() > LINE_LIMIT) {
                rv.append('\n').append(CONTINUATION).append(seg);
                line = CONTINUATION.length() + seg.length();
            } else {
                rv.append(SEGMENT).append(seg);
                line += SEGMENT.length() + seg.length();
            }
        }
        return rv.toString();
    }

    /**
     * <p>Lays a list of entries out over continuation lines of its own, packed to the
     * column and never split inside an entry.
     * <p>A category tally worth naming is worth more names than one line holds. The
     * pinned-parameter row names the parameters behind each of its four actionable
     * categories, and the lists were joined by hand into one line each: the widest ran
     * 454 columns, four times the page, because a parameter name plus its shipped value
     * and band is 50-70 characters and the cap allows eight of them. The packer starts a
     * fresh continuation line when the next entry will not fit and moves the whole entry
     * there, so the list keeps its shape at any name length.
     *
     * @param entries the entries in {@code name detail} form, in the order they should
     *                render; null or empty entries are skipped and a null list renders as
     *                nothing
     * @return {@code "\n* "} continuation lines holding the entries, joined by the house
     *         separator, or an empty string when there is nothing to name
     * @since 0.9.72+
     */
    public static String packList(List<String> entries) {
        if (entries == null || entries.isEmpty()) {return "";}
        StringBuilder rv = new StringBuilder(entries.size() * 48);
        int line = 0;
        for (String entry : entries) {
            if (entry == null || entry.isEmpty()) {continue;}
            if (line == 0) {
                rv.append('\n').append(CONTINUATION);
                line = CONTINUATION.length();
            } else if (line + SEGMENT.length() + entry.length() > LINE_LIMIT) {
                rv.append('\n').append(CONTINUATION);
                line = CONTINUATION.length();
            } else {
                rv.append(SEGMENT);
                line += SEGMENT.length();
            }
            rv.append(entry);
            line += entry.length();
        }
        return rv.toString();
    }

    /**
     * <p>How much room the value of a segment has and still fits a line of its own.
     * <p>A caller that builds a long value before handing it to {@link #packRow} - a URL
     * label, a hop list, a list of parameter names - has to size it first, and the column
     * is not the budget. When a segment does not fit the head's line the packer starts a
     * continuation, and that line carries a {@code * } prefix of its own which the caller
     * never sees. Budgeting the bare column less the label is how a "fitting" 95-character
     * URL label rendered at 102 columns - 16 of the 33 over-long lines in one 78-minute
     * window were that row, every one of them a tracker announce whose query filled the
     * budget exactly.
     *
     * @param label the segment's own label including its spacing, e.g. {@code "URL: "},
     *              not null
     * @return how many characters the text after the label may hold
     * @since 0.9.72+
     */
    public static int segmentBudget(String label) {
        return LINE_LIMIT - CONTINUATION.length() - label.length();
    }

    /**
     * <p>Cuts a value to a budget and marks the cut, for a value this router does
     * not size - what a peer put in a datagram, what a client wrote to a socket.
     * Such a value is bounded only by what the remote chose to send, so an
     * unbounded rendering spends the log page repeating a finding the first line
     * already made.
     * <p>
     * The marker is counted inside the budget, so the result is never longer than
     * {@code budget} even when the value was cut. Size the budget with
     * {@link #segmentBudget} from the label the value follows, not from the bare
     * column - a value that fits the column still overflows once the row puts a
     * {@code * } prefix on its line.
     *
     * @param value the text to bound, not null
     * @param budget how many characters the result may hold, at least four
     * @return the value unchanged when it fits, otherwise its prefix followed by
     *         {@code ...}
     * @since 0.9.72+
     */
    public static String bounded(String value, int budget) {
        if (value.length() <= budget) {
            return value;
        }
        return value.substring(0, budget - TRUNCATION.length()) + TRUNCATION;
    }

    /**
     * <p>Why an operation failed, for a row that does not pass the throwable to the
     * logger. A stack trace exists to locate a bug, and at WARN the frames under a
     * routine failure - a closed socket, a refused connection, a short read - are the
     * router's own call chain, identical every time, naming nothing the row did not
     * already say. The exception's own words go on the row instead.
     * <p>An exception with no message is itself the diagnosis, so its class name is
     * used rather than the word {@code null}.
     *
     * @param t what went wrong, null means the failure was never reported
     * @return the {@code " * Error: x"} segment, never empty
     * @since 0.9.72+
     */
    public static String errorWords(Throwable t) {
        return SEGMENT + errorSegment(t);
    }

    /**
     * <p>The same failure as one bare segment, for a caller that lays its row out with
     * {@link #packRow} - the packer adds the separator itself, and a segment that arrives
     * carrying one is written twice.
     *
     * @param t the failure, null when none was recorded
     * @return {@code Error: } and the exception's message, or its class name when it has
     *         no message, never null and never empty
     * @since 0.9.72+
     */
    public static String errorSegment(Throwable t) {
        if (t == null) {
            return "Error: Not reported";
        }
        String msg = t.getMessage();
        if (msg == null || msg.isEmpty()) {
            return "Error: " + t.getClass().getName();
        }
        return "Error: " + msg;
    }

    /**
     * <p>Collapse repeats of a warning. See {@link #throttled}.
     *
     * @param key stable identifier for the condition
     * @param msg the message text to record on the first occurrence and then per burst
     * @return true if the message was written
     * @since 0.9.71+
     */
    public boolean warnThrottled(String key, String msg) {
        return throttled(WARN, key, msg);
    }

    /**
     * <p>Collapse repeats of a warning with a suppressor the caller chose. See
     * {@link #throttled(int, LogSuppressor, String, String)} for when the shape of the
     * default one does not fit.
     *
     * @param sup the suppressor for this condition, never null
     * @param key stable identifier for the condition
     * @param msg the message text to record on the first occurrence and then per burst
     * @return true if the message was written
     * @since 0.9.72+
     */
    public boolean warnThrottled(LogSuppressor sup, String key, String msg) {
        return throttled(WARN, sup, key, msg);
    }

    /**
     * <p>Collapse repeats of an error. See {@link #throttled}.
     *
     * @param key stable identifier for the condition
     * @param msg the message text to record on the first occurrence and then per burst
     * @return true if the message was written
     * @since 0.9.71+
     */
    public boolean errorThrottled(String key, String msg) {
        return throttled(ERROR, key, msg);
    }

    /**
     * <p>Collapse repeats of an info message. See {@link #throttled}.
     *
     * @param key stable identifier for the condition
     * @param msg the message text to record on the first occurrence and then per burst
     * @return true if the message was written
     * @since 0.9.71+
     */
    public boolean infoThrottled(String key, String msg) {
        return throttled(INFO, key, msg);
    }

    /**
     * <p>Collapse repeats of a debug message. See {@link #throttled}.
     *
     * @param key stable identifier for the condition
     * @param msg the message text to record on the first occurrence and then per burst
     * @return true if the message was written
     * @since 0.9.71+
     */
    public boolean debugThrottled(String key, String msg) {
        return throttled(DEBUG, key, msg);
    }

    /**
     * <p>Log a debug message.
     *
     * @param msg the message text to record
     */
    public void debug(String msg) {
        log(DEBUG, msg);
    }

    /**
     * <p>Log a debug message with a throwable.
     *
     * @param msg the message text to record
     * @param t the throwable whose stack trace is logged alongside the message
     */
    public void debug(String msg, Throwable t) {
        log(DEBUG, msg, t);
    }

    /**
     * <p>Log an info message.
     *
     * @param msg the message text to record
     */
    public void info(String msg) {
        log(INFO, msg);
    }

    /**
     * <p>Log an info message with a throwable.
     *
     * @param msg the message text to record
     * @param t the throwable whose stack trace is logged alongside the message
     */
    public void info(String msg, Throwable t) {
        log(INFO, msg, t);
    }

    /**
     * <p>Log a warning message.
     *
     * @param msg the message text to record
     */
    public void warn(String msg) {
        log(WARN, msg);
    }

    /**
     * <p>Log a warning message with a throwable.
     *
     * @param msg the message text to record
     * @param t the throwable whose stack trace is logged alongside the message
     */
    public void warn(String msg, Throwable t) {
        log(WARN, msg, t);
    }

    /**
     * <p>Log an error message.
     *
     * @param msg the message text to record
     */
    public void error(String msg) {
        log(ERROR, msg);
    }

    /**
     * <p>Log an error message with a throwable.
     *
     * @param msg the message text to record
     * @param t the throwable whose stack trace is logged alongside the message
     */
    public void error(String msg, Throwable t) {
        log(ERROR, msg, t);
    }

    /**
     * <p>Minimum priority for logging.
     *
     * @return the minimum priority
     */
    public int getMinimumPriority() {
        return _minPriority;
    }

    /**
     * <p>Configure the minimum priority for logging.
     *
     * @param priority the minimum priority
     */
    public void setMinimumPriority(int priority) {
        _minPriority = priority;
    }

    /**
     * <p>Check if messages at the given priority should be logged.
     *
     * @param priority the priority level
     * @return true if messages at this priority will be logged
     */
    public boolean shouldLog(int priority) {
        return priority >= _minPriority;
    }

    /**
     * <p>Check if DEBUG level logging is enabled.
     *
     * @return true if DEBUG messages are recorded, false if the minimum priority excludes them
     * @since 0.9.20
     */
    public boolean shouldDebug() {
        return DEBUG >= _minPriority;
    }

    /**
     * <p>Check if INFO level logging is enabled.
     *
     * @return true if INFO messages are recorded, false if the minimum priority excludes them
     * @since 0.9.20
     */
    public boolean shouldInfo() {
        return INFO >= _minPriority;
    }

    /**
     * <p>Check if WARN level logging is enabled.
     *
     * @return true if WARN messages are recorded, false if the minimum priority excludes them
     * @since 0.9.20
     */
    public boolean shouldWarn() {
        return WARN >= _minPriority;
    }

    /**
     * <p>Check if ERROR level logging is enabled.
     *
     * @return true if ERROR messages are recorded, false if the minimum priority excludes them
     * @since 0.9.20
     */
    public boolean shouldError() {
        return ERROR >= _minPriority;
    }

    /**
     * <p>Logs a loop when closing a resource with level DEBUG.
     * This method is for debugging purposes only and
     * is subject to change or removal w/o notice.
     * NOT a supported API.
     *
     * @param desc the objects naming the resource whose close() is being called
     * @since 0.9.8
     */
    public void logCloseLoop(Object... desc) {
        logCloseLoop(Log.DEBUG, desc);
    }

    /**
     * <p>Logs a close loop when closing a resource
     * This method is for debugging purposes only and
     * is subject to change or removal w/o notice.
     * NOT a supported API.
     *
     * @param level level at which to log
     * @param desc the objects naming the resource whose close() is being called
     * @since 0.9.8
     */
    public void logCloseLoop(int level, Object... desc) {
        if (!shouldLog(level)) {
            return;
        }
        // catenate all toString()s
        StringBuilder builder = new StringBuilder();
        builder.append("close() loop in");
        for (Object o : desc) {
            builder.append(" ");
            builder.append(String.valueOf(o));
        }
        Exception e = new Exception("check stack trace") {
            /**
             * <p>Skip stack trace filling for performance.
             */
            @Override
            public Throwable fillInStackTrace() {
                return this;
            }
        };
        log(level, builder.toString(), e);
    }

    /**
     * <p>Return the name this logger records against.
     *
     * @return the logger class name when one was supplied, otherwise the explicit name
     */
    public String getName() {
        if (_className != null) {
            return _className;
        }
        return _name;
    }

    /**
     * <p>The logging scope object for this log.
     *
     * @return the scope object, whose {@link #equals} compares scope strings
     */
    public Object getScope() {
        return _scope;
    }

    /**
     * <p>Scope string for a name and class.
     *
     * @param name the logger name, or null if the class alone identifies it
     * @param cls the class the logger was created for, or null
     * @return the scope string identifying this logger
     */
    static String getScope(String name, Class<?> cls) {
        if ((name == null) && (cls == null)) {
            return "f00";
        }
        if (cls == null) {
            return name;
        }
        if (name == null) {
            return cls.getName();
        }
        return name + "" + cls.getName();
    }

    /** <p>One named logging scope and its settings. */
    private static final class LogScope {
        /** <p>The scope name this cache was built for. */
        private final String _scopeCache;

        /**
         * <p>Create the scope, caching the computed string.
         *
         * @param name the logger name, or null if the class alone identifies it
         * @param cls the class the logger was created for, or null
         */
        public LogScope(String name, Class<?> cls) {
            _scopeCache = getScope(name, cls);
        }

        /**
         * <p>Based on the scope cache string.
         * @return the hash code of the cached scope string
         */
        @Override
        public int hashCode() {
            return _scopeCache.hashCode();
        }

        /**
         * <p>Compare scope cache strings.
         */
        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj == null || getClass() != obj.getClass()) {
                return false;
            }
            LogScope other = (LogScope) obj;
            return _scopeCache.equals(other._scopeCache);
        }
    }
}
