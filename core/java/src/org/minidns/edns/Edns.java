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
package org.minidns.edns;

import org.minidns.dnsname.DnsName;
import org.minidns.record.Data;
import org.minidns.record.OPT;
import org.minidns.record.Record;
import org.minidns.record.Record.TYPE;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * <p>EDNS - Extension Mechanism for DNS.
 *
 * @see <a href="https://tools.ietf.org/html/rfc6891">RFC 6891 - Extension Mechanisms for DNS (EDNS(0))</a>
 *
 */
public class Edns {

    /**
     * <p>Inform the dns server that the client supports DNSSEC.
     */
    public static final int FLAG_DNSSEC_OK = 0x8000;

    /**
     * <p>The EDNS option code.
     *
     * @see <a href="https://www.iana.org/assignments/dns-parameters/dns-parameters.xhtml#dns-parameters-11">IANA - DNS EDNS0 Option Codes (OPT)</a>
     */
    public enum OptionCode {
        /** <p>Unknown option code */
        UNKNOWN(-1, UnknownEdnsOption.class),
        /** <p>NSID option */
        NSID(3, Nsid.class),
       ;

        /** <p>The option codes, by number. */
        private static Map<Integer, OptionCode> INVERSE_LUT = new HashMap<>(OptionCode.values().length);

        static {
            for (OptionCode optionCode : OptionCode.values()) {
                INVERSE_LUT.put(optionCode.asInt, optionCode);
            }
        }

        /**
         * <p>Numeric EDNS option code carried on the wire.
         */
        public final int asInt;
        /**
         * <p>Option class registered for that code, or null for an unknown one.
         */
        public final Class<? extends EdnsOption> clazz;

        /**
         * <p>Names one option type.
         *
         * @param optionCode the number of the option
         * @param clazz the class of the option
         */
        OptionCode(int optionCode, Class<? extends EdnsOption> clazz) {
            this.asInt = optionCode;
            this.clazz = clazz;
        }

        /**
         * <p>Looks up the registered option for a numeric EDNS option code.
         *
         * @param optionCode the numeric EDNS option code to look up
         * @return the matching OptionCode, or UNKNOWN if no option is registered
         *         for that code
         */
        public static OptionCode from(int optionCode) {
            OptionCode res = INVERSE_LUT.get(optionCode);
            if (res == null) res = OptionCode.UNKNOWN;
            return res;
        }
    }

    /**
     * <p>The UDP payload size.
     */
    public final int udpPayloadSize;

    /**
     * <p>8-bit extended return code.
     *
     * RFC 6891 § 6.1.3 EXTENDED-RCODE
     */
    public final int extendedRcode;

    /**
     * <p>8-bit version field.
     *
     * RFC 6891 § 6.1.3 VERSION
     */
    public final int version;

    /**
     * <p>16-bit flags.
     *
     * RFC 6891 § 6.1.4
     */
    public final int flags;

    /**
     * <p>The list of EDNS options.
     */
    public final List<EdnsOption> variablePart;

    /**
     * <p>Whether DNSSEC OK flag is set.
     */
    public final boolean dnssecOk;

    /** <p>The OPT record carrying the version. */
    private Record<OPT> optRecord;

    /**
     * <p>Creates an EDNS instance from an OPT record.
     *
     * @param optRecord the OPT record
     */
    public Edns(Record<OPT> optRecord) {
        assert optRecord.type == TYPE.OPT;
        udpPayloadSize = optRecord.clazzValue;
        extendedRcode = (int) ((optRecord.ttl >> 8) & 0xff);
        version = (int) ((optRecord.ttl >> 16) & 0xff);
        flags = (int) optRecord.ttl & 0xffff;

        dnssecOk = (optRecord.ttl & FLAG_DNSSEC_OK) > 0;

        OPT opt = optRecord.payloadData;
        variablePart = opt.variablePart;
        this.optRecord = optRecord;
    }

    /**
     * <p>Creates an EDNS instance from a builder.
     *
     * @param builder the builder containing EDNS configuration
     */
    public Edns(Builder builder) {
        udpPayloadSize = builder.udpPayloadSize;
        extendedRcode = builder.extendedRcode;
        version = builder.version;
        int flags = 0;
        if (builder.dnssecOk) {
            flags |= FLAG_DNSSEC_OK;
        }
        dnssecOk = builder.dnssecOk;
        this.flags = flags;
        if (builder.variablePart != null) {
            variablePart = builder.variablePart;
        } else {
            variablePart = Collections.emptyList();
        }
    }

    /**
     * <p>Finds an EDNS option by code in the variable part.
     *
     * @param <O> the option type the caller expects, so the unchecked cast to it
     *            is checked at the call site
     * @param optionCode the code of the option to look for in the variable part
     * @return the matching option, or null if the variable part carries no such code
     */
    @SuppressWarnings({"unchecked", "TypeParameterUnusedInFormals"})
    public <O extends EdnsOption> O getEdnsOption(OptionCode optionCode) {
        for (EdnsOption o : variablePart) {
            if (o.getOptionCode().equals(optionCode)) {
                return (O) o;
            }
        }
        return null;
    }

    /**
     * <p>Converts this EDNS instance to an OPT record.
     *
     * @return the OPT record
     */
    public Record<OPT> asRecord() {
        if (optRecord == null) {
            long optFlags = flags;
            optFlags |= extendedRcode << 8;
            optFlags |= version << 16;
            optRecord = new Record<>(DnsName.ROOT, Record.TYPE.OPT, udpPayloadSize, optFlags, new OPT(variablePart));
        }
        return optRecord;
    }

    /** <p>The cached rendered output. */
    private String terminalOutputCache;

    /**
     * <p>Returns the terminal output representation of this EDNS instance.
     *
     * @return the terminal output representation
     */
    public String asTerminalOutput() {
        if (terminalOutputCache == null) {
            StringBuilder sb = new StringBuilder();
            sb.append("EDNS: version: ").append(version).append(", flags:");
            if (dnssecOk) sb.append(" do");
            sb.append("; udp: ").append(udpPayloadSize);
            if (!variablePart.isEmpty()) {
                sb.append('\n');
                Iterator<EdnsOption> it = variablePart.iterator();
                while (it.hasNext()) {
                    EdnsOption edns = it.next();
                    sb.append(edns.getOptionCode()).append(": ");
                    sb.append(edns.asTerminalOutput());
                    if (it.hasNext()) {
                        sb.append('\n');
                    }
                }
            }
            terminalOutputCache = sb.toString();
        }
        return terminalOutputCache;
    }

    /**
     * <p>Renders the request as EDNS with its options on one line.
     */
    @Override
    public String toString() {
        return asTerminalOutput();
    }

    /**
     * <p>Creates an EDNS instance from a record if it's an OPT record.
     *
     * @param record the record to convert
     * @return the EDNS instance if the record is an OPT record, null otherwise
     */
    public static Edns fromRecord(Record<? extends Data> record) {
        if (record.type != TYPE.OPT) return null;

        @SuppressWarnings("unchecked")
        Record<OPT> optRecord = (Record<OPT>) record;
        return new Edns(optRecord);
    }

    /**
     * <p>Creates a new builder for constructing EDNS instances.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * <p>Builder for creating EDNS instances.
     */
    public static final class Builder {
        /** <p>The UDP payload size to advertise. */
        private int udpPayloadSize;
        /** <p>The extended response code. */
        private int extendedRcode;
        /** <p>The EDNS version. */
        private int version;
        /** <p>True when DNSSEC is acceptable. */
        private boolean dnssecOk;
        /** <p>The EDNS options to carry. */
        private List<EdnsOption> variablePart;

        /** <p>Builds a builder with default values. */
        private Builder() {}

        /**
         * <p>Sets the UDP payload size.
         *
         * @param udpPayloadSize the UDP payload size
         * @return this builder, so that calls can be chained
         * @throws IllegalArgumentException if the payload size is greater than 65536
         */
        public Builder setUdpPayloadSize(int udpPayloadSize) {
            if (udpPayloadSize > 0xffff) {
                throw new IllegalArgumentException("UDP payload size must not be greater than 65536, was " + udpPayloadSize);
            }
            this.udpPayloadSize = udpPayloadSize;
            return this;
        }

        /**
         * <p>Sets the DNSSEC OK flag.
         *
         * @param dnssecOk whether DNSSEC OK flag should be set
         * @return this builder, so that calls can be chained
         */
        public Builder setDnssecOk(boolean dnssecOk) {
            this.dnssecOk = dnssecOk;
            return this;
        }

        /**
         * <p>Sets the DNSSEC OK flag to true.
         *
         * @return this builder, so that calls can be chained
         */
        public Builder setDnssecOk() {
            dnssecOk = true;
            return this;
        }

        /**
         * <p>Adds an EDNS option.
         *
         * @param ednsOption the EDNS option to add
         * @return this builder, so that calls can be chained
         */
        public Builder addEdnsOption(EdnsOption ednsOption) {
            if (variablePart == null) {
                variablePart = new ArrayList<>(4);
            }
            variablePart.add(ednsOption);
            return this;
        }

        /**
         * <p>Builds the EDNS instance.
         *
         * @return the constructed EDNS instance
         */
        public Edns build() {
            return new Edns(this);
        }
    }
}
