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

import org.minidns.idna.MiniDnsIdna;

import java.util.Locale;

/**
 * <p>A label that begins with "xn--" and follows the LDH rule.
 */
public abstract class XnLabel extends ReservedLdhLabel {

    /**
     * <p>Stores the label in its ACE punycode form as a reserved LDH label.
     *
     * @param label the reserved LDH label, already in its internal ACE (punycode) form
     */
    protected XnLabel(String label) {
        super(label);
    }

    /**
     * <p>Create an LdhLabel from an internal (ACE) representation.
     *
     * @param label the ACE label
     * @return an {@link ALabel}, or a {@link FakeALabel} if the label decodes to itself
     */
    protected static LdhLabel fromInternal(String label) {
        assert isIdnAcePrefixed(label);

        String uLabel = MiniDnsIdna.toUnicode(label);
        if (label.equals(uLabel)) {
            // No Punycode conversation to Unicode was performed, this is a fake A-label!
            return new FakeALabel(label);
        } else {
            return new ALabel(label);
        }
    }

    /**
     * <p>Check if a label is an XN label.
     * @param label the label to check
     * @return true if the label is an XN label
     */
    public static boolean isXnLabel(String label) {
        if (!isReservedLdhLabel(label)) {
            return false;
        }
        return isXnLabelInternal(label);
    }

    /**
     * <p>Check if a label is an XN label internally.
     * @param label the label to check
     * @return true if the label is an XN label
     */
    static boolean isXnLabelInternal(String label) {
        // Note that we already ensure the minimum label length here, since reserved LDH
        // labels must start with "xn--".
        return label.substring(0, 2).toLowerCase(Locale.US).equals("xn");
    }
}
