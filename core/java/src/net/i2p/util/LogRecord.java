package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

/**
 * <p>Keep track of a log entry, unformatted.
 */
class LogRecord {
    /** <p>When the message was logged. */
    private final long _date;
    /** <p>The class that logged the message. */
    private final Class<?> _source;
    /** <p>The logger's name. */
    private final String _name;
    /** <p>The thread that logged the message. */
    private final String _threadName;
    /** <p>The message's priority. */
    private final int _priority;
    /** <p>The message text. */
    private final String _message;
    /** <p>The exception logged with the message, if any. */
    private final Throwable _throwable;

    /**
     * <p>Captures one log entry, stamping it with the current time.
     *
     * @param src the class the entry was logged from
     * @param name the display name of the logger that wrote the entry
     * @param threadName the name of the thread that logged it
     * @param priority the message priority, one of the Log.WARN-style constants
     * @param msg the unformatted message text
     * @param t the associated exception, or null if the entry carries none
     */
    public LogRecord(Class<?> src, String name, String threadName, int priority, String msg, Throwable t) {
        _date = Clock.getInstance().now();
        _source = src;
        _name = name;
        _threadName = threadName;
        _priority = priority;
        _message = msg;
        _throwable = t;
    }

    /**
     * <p>Time the record was created.
     *
     * @return the creation time in ms on the router clock
     */
    public long getDate() {
        return _date;
    }

    /**
     * <p>Class the record is from.
     *
     * @return the Class&lt;?&gt; the entry was logged from
     */
    public Class<?> getSource() {
        return _source;
    }

    /**
     * <p>Name the record is from.
     *
     * @return the source name
     */
    public String getSourceName() {
        return _name;
    }

    /**
     * <p>Thread the record was created on.
     *
     * @return the thread name
     */
    public String getThreadName() {
        return _threadName;
    }

    /**
     * <p>Log priority of the record.
     *
     * @return one of the Log.WARN-style priority constants
     */
    public int getPriority() {
        return _priority;
    }

    /**
     * <p>Message text.
     *
     * @return the unformatted message text
     */
    public String getMessage() {
        return _message;
    }

    /**
     * <p>Throwable attached to the record, if any.
     *
     * @return the associated exception, or null when the entry carries none
     */
    public Throwable getThrowable() {
        return _throwable;
    }

    /** <p>Message prefix length used to match repeats. */
    private static final int MATCH_LEN = 40;

    /**
     * <p>Matches source class, first part of message string, and throwable class only.
     * Used only by {@link LogWriter} to eliminate dups.
     *
     * @since 0.9.3
     */
    @Override
    public boolean equals(Object o) {
        if (!(o instanceof LogRecord)) return false;
        LogRecord r = (LogRecord) o;
        return _source == r._source && ((_message == null && r._message == null) || (_message != null && r._message != null && ((_message.length() <= MATCH_LEN) ? _message.equals(r._message) : _message.regionMatches(0, r._message, 0, MATCH_LEN)))) && ((_throwable == null && r._throwable == null) || (_throwable != null && r._throwable != null && _throwable.getClass() == r._throwable.getClass()));
    }

    /**
     * <p>Hash code derived from the message.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return _message != null ? _message.hashCode() : 0;
    }
}
