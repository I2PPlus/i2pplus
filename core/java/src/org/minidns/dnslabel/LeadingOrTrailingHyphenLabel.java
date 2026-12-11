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
package org.minidns.dnslabel;

/**
 * <p>A DNS label with a leading or trailing hyphen ('-').
 */
public final class LeadingOrTrailingHyphenLabel extends NonLdhLabel {

    /**
     * <p>Create label
     * @param label the full label text, which is expected to have a leading or trailing hyphen
     */
    LeadingOrTrailingHyphenLabel(String label) {
        super(label);
    }

    /**
     * <p>Test whether a label begins or ends with a hyphen.
     *
     * @param label the label text to inspect; an empty label is not a hyphen label
     * @return true if label starts or ends with hyphen
     */
    static boolean isLeadingOrTrailingHypenLabelInternal(String label) {
        if (label.isEmpty()) {
            return false;
        }

        if (label.charAt(0) == '-') {
            return true;
        }

        if (label.charAt(label.length() - 1) == '-') {
            return true;
        }

        return false;
    }
}
