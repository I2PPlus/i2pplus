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
 * <p>A DNS label which contains more than just letters, digits and a hyphen.
 *
 */
public abstract class NonLdhLabel extends DnsLabel {

    /**
     * <p>Creates a label of this flavour, validating the text against the IDN rules.
     *
     * @param label the label text this instance represents, checked against the IDN rules
     */
    protected NonLdhLabel(String label) {
        super(label);
    }

    /**
     * <p>Chooses the concrete label class matching a non-LDH label's flavour.
     *
     * @param label the internal label form to classify
     * @return the UnderscoreLabel, LeadingOrTrailingHyphenLabel or OtherNonLdhLabel for that text
     */
    protected static DnsLabel fromInternal(String label) {
        if (UnderscoreLabel.isUnderscoreLabelInternal(label)) {
            return new UnderscoreLabel(label);
        }

        if (LeadingOrTrailingHyphenLabel.isLeadingOrTrailingHypenLabelInternal(label)) {
            return new LeadingOrTrailingHyphenLabel(label);
        }

        return new OtherNonLdhLabel(label);
    }
}
