package org.json.simple;

/**
 * <p>Reports why a JSON document failed to parse: where parsing stopped, which
 * class of failure it was, and the token or exception that triggered it, so a
 * caller can say what to fix rather than only that the text was invalid.
 *
 * @since 2.0.0
 */
public class DeserializationException extends Exception {
    /**
     * <p>How a document can fail to parse. The value selects the recovery
     * advice {@link DeserializationException#getMessage()} gives.
     */
    public enum Problems {
        /** <p>A token the parser was configured to reject appeared in the text. */
        DISALLOWED_TOKEN,
        /**
         * <p>The source could not be read. The IOException is the cause.
         *
         * @since 2.3.0 to consolidate exceptions that occur during deserialization.
         */
        IOEXCEPTION,
        /** <p>A character that cannot appear at that point in the text. */
        UNEXPECTED_CHARACTER,
        /**
         * <p>A failure inside the parser itself. The exception is the cause.
         *
         * @since 2.3.0 to consolidate exceptions that occur during deserialization.
         */
        UNEXPECTED_EXCEPTION,
        /** <p>A well-formed token where the grammar allows none. */
        UNEXPECTED_TOKEN;
    }

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 1L;
    /** <p>Character index in the source where parsing stopped. */
    private final int position;
    /** <p>Class of failure, selecting the recovery advice in the message. */
    private final Problems problemType;
    /** <p>The offending token, or the exception being wrapped. */
    private final Object unexpectedObject;

    /**
     * <p>Records one parse failure. When the problem type names an exception,
     * an unexpected object that is a Throwable becomes this exception's cause.
     *
     * @param position character index in the source where parsing stopped
     * @param problemType how the document failed to parse
     * @param unexpectedObject the offending token, or the exception being wrapped
     */
    public DeserializationException(final int position, final Problems problemType, final Object unexpectedObject) {
        this.position = position;
        this.problemType = problemType;
        this.unexpectedObject = unexpectedObject;
        if (Problems.IOEXCEPTION.equals(problemType) || Problems.UNEXPECTED_EXCEPTION.equals(problemType)) {
            if (unexpectedObject instanceof Throwable) {
                this.initCause((Throwable) unexpectedObject);
            }
        }
    }

    /**
     * <p>Advice for fixing the document, worded for the problem type and
     * naming the position it was found at.
     *
     * @return the message to show, never null
     */
    @Override
    public String getMessage() {
        final StringBuilder sb = new StringBuilder();
        switch (this.problemType) {
            case DISALLOWED_TOKEN: sb.append("The disallowed token (").append(this.unexpectedObject).append(") was found at position ").append(this.position).append(". If this is in error, try again with a parse that allows the token instead. Otherwise, fix the parsable string and try again.");
                break;
            case IOEXCEPTION: sb.append("An IOException was encountered, ensure the reader is properly instantiated, isn't closed, or that it is ready before trying again.\n").append(this.unexpectedObject);
                break;
            case UNEXPECTED_CHARACTER: sb.append("The unexpected character (").append(this.unexpectedObject).append(") was found at position ").append(this.position).append(". Fix the parsable string and try again.");
                break;
            case UNEXPECTED_TOKEN: sb.append("The unexpected token ").append(this.unexpectedObject).append(" was found at position ").append(this.position).append(". Fix the parsable string and try again.");
                break;
            case UNEXPECTED_EXCEPTION: sb.append("Please report this to the library's maintainer. The unexpected exception that should be addressed before trying again occurred at position ").append(this.position).append(":\n").append(this.unexpectedObject);
                break;
            default: sb.append("Please report this to the library's maintainer. An error at position ").append(this.position).append(" occurred. There are no recovery recommendations available.");
                break;
        }
        return sb.toString();
    }

    /**
     * <p>Where in the source the parser gave up.
     *
     * @return the zero-based character index of the failure
     */
    public int getPosition() {
        return this.position;
    }

    /**
     * <p>Which class of failure this is, for a caller that branches on it
     * instead of reading the message.
     *
     * @return the problem type given to the constructor
     */
    public Problems getProblemType() {
        return this.problemType;
    }

    /**
     * <p>The thing the parser choked on.
     *
     * @return the offending token, or the exception being wrapped, or null when
     *         the failure carries no object
     */
    public Object getUnexpectedObject() {
        return this.unexpectedObject;
    }
}
