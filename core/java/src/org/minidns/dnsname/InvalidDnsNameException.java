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
package org.minidns.dnsname;

import org.minidns.dnslabel.DnsLabel;

/**
 * <p>Exception for invalid DNS names.
 */
public abstract class InvalidDnsNameException extends IllegalStateException {

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 1L;

    /** <p>the ACE-encoded domain name */
    protected final String ace;

    /**
     * <p>Remember the offending name so the message can quote it.
     *
     * @param ace the ASCII-encoded domain name
     */
    protected InvalidDnsNameException(String ace) {
        this.ace = ace;
    }

    /**
     * <p>Exception thrown when a DNS label exceeds the maximum allowed length.<br>
     * DNS labels are limited to 63 characters according to DNS specifications.
     */
    public static class LabelTooLongException extends InvalidDnsNameException {
        /** <p>Pinned for serialized-form compatibility. */
        private static final long serialVersionUID = 1L;

        /** <p>The specific label that exceeds the maximum length */
        private final String label;

        /**
         * <p>Creates a new LabelTooLongException.
         *
         * @param ace the ASCII-encoded domain name
         * @param label the specific label that is too long
         */
        public LabelTooLongException(String ace, String label) {
            super(ace);
            this.label = label;
        }

        /**
         * <p>The specific label that was too long, with the ACE-encoded name and
         * the maximum length in octets.
         */
        @Override
        public String getMessage() {
            return "The DNS name '" + ace + "' contains the label '" + label + "' which exceeds the maximum label length of " + DnsLabel.MAX_LABEL_LENGTH_IN_OCTETS + " octets by " + (label.length() - DnsLabel.MAX_LABEL_LENGTH_IN_OCTETS) + " octets.";
        }
    }

    /**
     * <p>Exception thrown when a DNS name exceeds the maximum allowed length.<br>
     * DNS names are limited to 255 octets according to DNS specifications.
     */
    public static class DNSNameTooLongException extends InvalidDnsNameException {
        /** <p>Serial version UID for serialization */
        private static final long serialVersionUID = 1L;

        /** <p>The byte representation of the DNS name that exceeds the maximum length */
        private final byte[] bytes;

        /**
         * <p>Creates a new DNSNameTooLongException.
         *
         * @param ace the ASCII-encoded domain name
         * @param bytes the byte representation of the DNS name
         */
        public DNSNameTooLongException(String ace, byte[] bytes) {
            super(ace);
            this.bytes = bytes;
        }

        /**
         * <p>The ACE-encoded name and its octet length against the maximum name
         * length.
         */
        @Override
        public String getMessage() {
            return "The DNS name '" + ace + "' exceeds the maximum name length of " + DnsName.MAX_DNSNAME_LENGTH_IN_OCTETS + " octets by " + (bytes.length - DnsName.MAX_DNSNAME_LENGTH_IN_OCTETS) + " octets.";
        }
    }
}
