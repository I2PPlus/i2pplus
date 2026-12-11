/*
 * Released into the public domain with no warranty of any kind, either expressed or implied.
 */
package org.klomp.snark.comments;

import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

/**
 * <p>Store a single comment and/or rating. Unmodifiable except for marking as hidden. Stores a
 * one-second timestamp but designed so identical comments within a certain time frame (bucket) are
 * equal. Don't store in a plain set - see {@link #equals}.
 *
 * @since 0.9.31
 */
public class Comment implements Comparable<Comment> {

    /** <p>The comment text. */
    private final String text;
    /** <p>The name of the commenter. */
    private final String name;
    /** <p>When the comment was written, seconds since 1/1/2005. */
    private final int time;
    /** <p>The rating the commenter gave. */
    private final byte rating;
    /** <p>True if we wrote the comment. */
    private final boolean byMe;
    /** <p>True to keep the comment out of the display. */
    private boolean hidden;
    /** <p>Sequence number of the created comments. */
    private static final AtomicInteger _id = new AtomicInteger();
    /** <p>This comment's position in that sequence. */
    private final int id = _id.incrementAndGet();

    /** <p>Maximum length of a commenter name. */
    public static final int MAX_NAME_LEN = 32;
    /** <p>Longest comment text accepted, the IRC limit more or less. */
    private static final int MAX_TEXT_LEN = 512;
    /** <p>Width of the comment time buckets. */
    private static final int BUCKET_SIZE = 4 * 60 * 60 * 1000;
    /** <p>Factor shrinking the bucket times. */
    private static final long TIME_SHRINK = 1000L;
    /** <p>Largest clock skew accepted in a comment. */
    private static final int MAX_SKEW = (int) (BUCKET_SIZE / TIME_SHRINK);
    /** <p>Epoch of the comment times, 1/1/2005. */
    private static final long TIME_OFFSET = 1104537600000L;

    /**
     * <p>My comment, now.
     *
     * @param text may be null, will be truncated to max length, newlines replaced with spaces
     * @param name may be null, will be truncated to max length, newlines and commas removed
     * @param rating 0-5
     */
    public Comment(String text, String name, int rating) {
        this(text, name, rating, I2PAppContext.getGlobalContext().clock().now(), true);
    }

    /**
     * <p>Create a comment with the specified text, name, rating, time, and ownership.
     *
     * @param text may be null, will be truncated to max length, newlines replaced with spaces
     * @param name may be null, will be truncated to max length, newlines and commas removed
     * @param rating 0-5
     * @param time java time (ms)
     * @param isMine whether this comment is from the local user
     */
    public Comment(String text, String name, int rating, long time, boolean isMine) {
        if (text != null) {
            text = text.trim();
            text = text.replaceAll("[\r\n]", " ");
            if (text.isEmpty()) text = null;
            else if (text.length() > MAX_TEXT_LEN) text = text.substring(0, MAX_TEXT_LEN);
        }
        this.text = text;
        if (name != null) {
            name = name.trim();
            // comma because it's not last in the persistent string
            name = name.replaceAll("[,\r\n]", "");
            if (name.isEmpty()) name = null;
            else if (name.length() > MAX_NAME_LEN) name = name.substring(0, MAX_NAME_LEN);
        }
        this.name = name;
        if (rating < 0) rating = 0;
        else if (rating > 5) rating = 5;
        this.rating = (byte) rating;
        if (time < TIME_OFFSET) {
            time = TIME_OFFSET;
        } else {
            long now = I2PAppContext.getGlobalContext().clock().now();
            if (time > now) time = now;
        }
        this.time = (int) ((time - TIME_OFFSET) / TIME_SHRINK);
        this.byMe = isMine;
    }

    /**
     * <p>Returns the comment text.
     *
     * @return the text, or null if no text
     */
    public String getText() {
        return text;
    }

    /**
     * <p>Returns the commenter's name.
     *
     * @return the name, or null if anonymous
     */
    public String getName() {
        return name;
    }

    /**
     * <p>Returns the rating (0-5).
     *
     * @return the rating value
     */
    public int getRating() {
        return rating;
    }

    /**
     * <p>Returns the comment timestamp in java time (milliseconds since epoch).
     *
     * @return the scaled offset timestamp, or 0 if the stored value is below
     *         the base offset
     */
    public long getTime() {
        return (time * TIME_SHRINK) + TIME_OFFSET;
    }

    /**
     * <p>Returns whether this comment was posted by the local user.
     *
     * @return true if the comment is from the local user
     */
    public boolean isMine() {
        return byMe;
    }

    /**
     * <p>Returns whether this comment is hidden (deleted by the user).
     *
     * @return true if hidden
     */
    public boolean isHidden() {
        return hidden;
    }

    /** <p>Mark this comment as hidden. */
    void setHidden() {
        hidden = true;
    }

    /**
     * <p>
     * Returns a unique ID for this comment, usable with {@link org.klomp.snark.comments.CommentSet#remove}int).
     * Not persisted across restarts.
     *
     * @return the unique ID
     */
    public int getID() {
        return id;
    }

    /**
     * <p>Compares comments in reverse chronological order (newest first).
     * Falls back to rating, then name, then text for ties.
     *
     * @param c the other Comment to compare to
     * @return negative if this comment is newer
     */
    public int compareTo(Comment c) {
        if (time > c.time) return -1;
        if (time < c.time) return 1;
        // arbitrary sort below here
        if (rating != c.rating) return c.rating - rating;
        if (name != null || c.name != null) {
            if (name == null) return 1;
            if (c.name == null) return -1;
            int rv = name.compareTo(c.name);
            if (rv != 0) return rv;
        }
        if (text != null || c.text != null) {
            if (text == null) return 1;
            if (c.text == null) return -1;
            int rv = text.compareTo(c.text);
            if (rv != 0) return rv;
        }
        return 0;
    }

    /**
     * <p>Converts this comment to a persistent string representation.
     *
     * @return comma-separated string of time,rating,mine,hidden,name,text
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public String toPersistentString() {
        StringBuilder buf = new StringBuilder();
        buf.append(getTime());
        buf.append(',');
        buf.append(Byte.toString(rating));
        buf.append(',');
        buf.append(byMe ? "1" : "0");
        buf.append(',');
        buf.append(hidden ? "1" : "0");
        buf.append(',');
        if (name != null) buf.append(name);
        buf.append(',');
        if (text != null) buf.append(text);
        return buf.toString();
    }

    /**
     * <p>Parses a comment from its persistent string representation.
     *
     * @param s the persistent string
     * @return the parsed Comment, or null if parsing fails
     */
    public static Comment fromPersistentString(String s) {
        String[] ss = DataHelper.split(s, ",", 6);
        if (ss.length != 6) return null;
        try {
            long t = Long.parseLong(ss[0]);
            int r = Integer.parseInt(ss[1]);
            boolean m = !ss[2].equals("0");
            boolean h = !ss[3].equals("0");
            Comment rv = new Comment(ss[5], ss[4], r, t, m);
            if (h) rv.setHidden();
            return rv;
        } catch (NumberFormatException nfe) {
            return null;
        }
    }

    /**
     * <p>Returns the bucket number for hash-based grouping.
     *
     * @return the bucket number
     */
    @Override
    public int hashCode() {
        return time / MAX_SKEW;
    }

    /**
     * <p>Comments within 10 minutes (not necessarily in same bucket) and otherwise equal are
     * considered equal. Violates contract, as equal objects may have different hashcodes and be in
     * adjacent buckets.
     */
    @Override
    public boolean equals(Object o) {
        if (o == null) return false;
        if (!(o instanceof Comment)) return false;
        Comment c = (Comment) o;
        int tdiff = time - c.time;
        if (tdiff > MAX_SKEW || tdiff < 0 - MAX_SKEW) return false;
        return equalsIgnoreTimestamp(c);
    }

    /**
     * <p>Checks equality ignoring the timestamp, comparing only rating, text, and name.
     *
     * @param c the other Comment to compare to
     * @return true if rating, text, and name match
     */
    public boolean equalsIgnoreTimestamp(Comment c) {
        return rating == c.rating && eq(text, c.text) && eq(name, c.name);
    }

    /**
     * <p>Compares two possibly null strings for equality.
     *
     * @param lhs the first string, null allowed
     * @param rhs the second string, null allowed
     * @return true if both are null or equal
     */
    private static boolean eq(String lhs, String rhs) {
        return (lhs == null && rhs == null) || (lhs != null && lhs.equals(rhs));
    }
}
