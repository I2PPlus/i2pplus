/*
 * Copyright 2015-2024 the original author or authors
 *
 * This software is licensed under the Apache License, Version 2.0,
 * the GNU Lesser General Public License version 2 or later ("LGPL")
 * and the WTFPL.
 * You may choose either license to govern your use of this software only
 * upon the condition that you accept all of the terms of either
 * the Apache License 2.0, the LGPL 2.1+ or the WTFPL.
 */
package org.minidns.util;

/**
 * <p>Exposes a CharSequence whose string form is safe to hand out.
 */
/**
 * <p>A CharSequence whose toString() output is guaranteed safe to expose.
 * Subclasses may override {@link #toSafeString()} if toString() is not safe.
 */
public class SafeCharSequence implements CharSequence {

    /**
     * <p>A sequence with no fields of its own: subclasses supply the text through
     * toSafeString(), so construction needs no arguments.
     */
    public SafeCharSequence() {}

    /**
     * <p>Counts the characters of the safe string form.
     */
    @Override
    public final int length() {
        return toSafeString().length();
    }

    /**
     * <p>Returns one character of the safe string form.
     */
    @Override
    public final char charAt(int index) {
        return toSafeString().charAt(index);
    }

    /**
     * <p>Returns a safe substring of the safe string form.
     *
     * @param start the first character of the slice, inclusive
     * @param end the character just past the last one, exclusive
     * @return the characters of the safe string form from start up to end
     */
    @Override
    public final CharSequence subSequence(int start, int end) {
        return toSafeString().subSequence(start, end);
    }

    /**
     * <p>Return a safe string representation.
     * The default implementation assumes that toString() returns a safe
     * representation. Subclasses may override toSafeString() if this assumption is
     * not correct.
     *
     * @return safe string representation
     */
    public String toSafeString() {
        return toString();
    }
}
