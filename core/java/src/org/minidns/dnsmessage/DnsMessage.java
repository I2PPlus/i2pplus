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
package org.minidns.dnsmessage;

import org.minidns.edns.Edns;
import org.minidns.record.Data;
import org.minidns.record.OPT;
import org.minidns.record.Record;
import org.minidns.record.Record.TYPE;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * <p>A DNS message as defined by RFC 1035. The message consists of a header and
 * 4 sections: question, answer, nameserver and addition resource record
 * section.
 * A message can either be parsed ({@link #DnsMessage(byte[])}) or serialized
 * ({@link DnsMessage#toArray}).
 *
 * @see <a href="https://www.ietf.org/rfc/rfc1035.txt">RFC 1035</a>
 */
public class DnsMessage {

    /** <p>Logger for the DNS message code. */
    private static final Logger LOGGER = Logger.getLogger(DnsMessage.class.getName());

    /**
     * <p>Possible DNS response codes.
     *
     * @see <a href=
     *      "https://www.iana.org/assignments/dns-parameters/dns-parameters.xhtml#dns-parameters-6">
     *      IANA Domain Name System (DNS) Parameters - DNS RCODEs</a>
     * @see <a href="https://www.rfc-editor.org/rfc/rfc6895#section-2.3">RFC 6895 § 2.3</a>
     */
    public enum RESPONSE_CODE {
        /** <p>No error */
        NO_ERROR(0),
        /** <p>Format error */
        FORMAT_ERR(1),
        /** <p>Server failure */
        SERVER_FAIL(2),
        /** <p>Non-existent domain */
        NX_DOMAIN(3),
        /** <p>Not implemented */
        NO_IMP(4),
        /** <p>Query refused */
        REFUSED(5),
        /** <p>Name exists when it should not */
        YXDOMAIN(6),
        /** <p>RR set exists when it should not */
        YXRRSET(7),
        /** <p>RR set does not exist */
        NXRRSET(8),
        /** <p>Server not authoritative */
        NOT_AUTH(9),
        /** <p>Name not in zone */
        NOT_ZONE(10),
        /** <p>Bad version or bad signature */
        BADVERS_BADSIG(16),
        /** <p>Bad key */
        BADKEY(17),
        /** <p>Bad timestamp */
        BADTIME(18),
        /** <p>Bad mode */
        BADMODE(19),
        /** <p>Bad name */
        BADNAME(20),
        /** <p>Bad algorithm */
        BADALG(21),
        /** <p>Bad truncation */
        BADTRUNC(22),
        /** <p>Bad cookie */
        BADCOOKIE(23),
       ;

        /**
         * <p>Reverse lookup table for response codes.
         */
        private static final Map<Integer, RESPONSE_CODE> INVERSE_LUT = new HashMap<>(RESPONSE_CODE.values().length);

        static {
            for (RESPONSE_CODE responseCode : RESPONSE_CODE.values()) {
                INVERSE_LUT.put((int) responseCode.value, responseCode);
            }
        }

        /**
         * <p>The response code value.
         */
        private final byte value;

        /**
         * <p>Create a new response code.
         *
         * @param value The response code value.
         */
        RESPONSE_CODE(int value) {
            this.value = (byte) value;
        }

        /**
         * <p>Retrieve the byte value of the response code.
         *
         * @return the response code.
         */
        public byte getValue() {
            return value;
        }

        /**
         * <p>Retrieve the response code for a byte value.
         *
         * @param value The byte value.
         * @return The symbolic response code or null.
         * @throws IllegalArgumentException if the value is not in the range of 0..15.
         */
        public static RESPONSE_CODE getResponseCode(int value) throws IllegalArgumentException {
            if (value < 0 || value > 65535) {
                throw new IllegalArgumentException();
            }
            return INVERSE_LUT.get(value);
        }
    }

    /**
     * <p>Symbolic DNS Opcode values.
     *
     * @see <a href=
     *      "https://www.iana.org/assignments/dns-parameters/dns-parameters.xhtml#dns-parameters-5">
     *      IANA Domain Name System (DNS) Parameters - DNS OpCodes</a>
     */
    public enum OPCODE {
        /** <p>Standard query */
        QUERY,
        /** <p>Inverse query */
        INVERSE_QUERY,
        /** <p>Server status request */
        STATUS,
        /** <p>Unassigned opcode 3 */
        UNASSIGNED3,
        /** <p>Notify */
        NOTIFY,
        /** <p>Dynamic update */
        UPDATE,
       ;

        /**
         * <p>Lookup table for for opcode resolution.
         */
        private static final OPCODE[] INVERSE_LUT = new OPCODE[OPCODE.values().length];

        static {
            for (OPCODE opcode : OPCODE.values()) {
                if (INVERSE_LUT[opcode.getValue()] != null) {
                    throw new IllegalStateException();
                }
                INVERSE_LUT[opcode.getValue()] = opcode;
            }
        }

        /**
         * <p>The value of this opcode.
         */
        private final byte value;

        /**
         * <p>Create a new opcode for a given byte value.
         *
         */
        @SuppressWarnings("EnumOrdinal")
        OPCODE() {
            this.value = (byte) this.ordinal();
        }

        /**
         * <p>Retrieve the byte value of this opcode.
         *
         * @return The byte value of this opcode.
         */
        public byte getValue() {
            return value;
        }

        /**
         * <p>Retrieve the symbolic name of an opcode byte.
         *
         * @param value The byte value of the opcode.
         * @return The symbolic opcode or null.
         * @throws IllegalArgumentException If the byte value is not in the
         *                                  range 0..15.
         */
        public static OPCODE getOpcode(int value) throws IllegalArgumentException {
            if (value < 0 || value > 15) {
                throw new IllegalArgumentException();
            }
            if (value >= INVERSE_LUT.length) {
                return null;
            }
            return INVERSE_LUT[value];
        }
    }

    /**
     * <p>The DNS message id.
     */
    public final int id;

    /**
     * <p>The DNS message opcode.
     */
    public final OPCODE opcode;

    /**
     * <p>The response code of this dns message.
     */
    public final RESPONSE_CODE responseCode;

    /**
     * <p>
     * The QR flag of the DNS message header. Note that this will be <code>true</code> if the message is a
     * <b>response</b> and <code>false</code> if it is a <b>query</b>.
     *
     * @see <a href="https://www.ietf.org/rfc/rfc1035.txt">RFC 1035 § 4.1.1</a>
     */
    public final boolean qr;

    /**
     * <p>
     * True if this is a authorative response. If set, the responding nameserver is an authority for the domain name in
     * the question section. Note that the answer section may have multiple owner names because of aliases. This flag
     * corresponds to the name which matches the query name, or the first owner name in the query section.
     *
     * @see <a href="https://www.ietf.org/rfc/rfc1035.txt">RFC 1035 § 4.1.1. Header section format</a>
     */
    public final boolean authoritativeAnswer;

    /**
     * <p>True if message is truncated. Then TCP should be used.
     */
    public final boolean truncated;

    /**
     * <p>True if the server should recurse.
     */
    public final boolean recursionDesired;

    /**
     * <p>True if recursion is possible.
     */
    public final boolean recursionAvailable;

    /**
     * <p>True if the server regarded the response as authentic.
     */
    public final boolean authenticData;

    /**
     * <p>True if the server should not perform DNSSEC validation before returning the result.
     */
    public final boolean checkingDisabled;

    /**
     * <p>The question section content. Usually there will be only one question.
     * <p>
     * This list is unmodifiable.
     * </p>
     */
    public final List<Question> questions;

    /**
     * <p>
     * The answers section records. Note that it is not guaranteed that all records found in this section will be direct
     * answers to the question in the query. If DNSSEC is used, then this section also contains the RRSIG record.
     * <p>
     * This list is unmodifiable.
     * </p>
     */
    public final List<Record<? extends Data>> answerSection;

    /**
     * <p>
     * The Authority Section. Note that it is not guaranteed that this section only contains nameserver records. If DNSSEC is used, then this section could also contain a NSEC(3) record.
     * <p>
     * This list is unmodifiable.
     * </p>
     */
    public final List<Record<? extends Data>> authoritySection;

    /**
     * <p>The additional section. It eventually contains RRs which relate to the query.
     * <p>
     * This list is unmodifiable.
     * </p>
     */
    public final List<Record<? extends Data>> additionalSection;

    /**
     * <p>The position of the OPT pseudo-record in the additional section, or -1 if none.
     */
    public final int optRrPosition;

    /**
     * <p>The optional but very common EDNS information. Note that this field is lazily populated.
     *
     */
    private Edns edns;

    /**
     * <p>The receive timestamp. Set only if this message was created via parse.
     * This should be used to evaluate TTLs.
     */
    public final long receiveTimestamp;

    /**
     * <p>Construct a DNS message from the state of the given builder.
     *
     * @param builder the builder holding the header flags and the sections.
     */
    protected DnsMessage(Builder builder) {
        this.id = builder.id;
        this.opcode = builder.opcode;
        this.responseCode = builder.responseCode;
        this.receiveTimestamp = builder.receiveTimestamp;
        this.qr = builder.query;
        this.authoritativeAnswer = builder.authoritativeAnswer;
        this.truncated = builder.truncated;
        this.recursionDesired = builder.recursionDesired;
        this.recursionAvailable = builder.recursionAvailable;
        this.authenticData = builder.authenticData;
        this.checkingDisabled = builder.checkingDisabled;

        if (builder.questions == null) {
            this.questions = Collections.emptyList();
        } else {
            List<Question> q = new ArrayList<>(builder.questions.size());
            q.addAll(builder.questions);
            this.questions = Collections.unmodifiableList(q);
        }

        if (builder.answerSection == null) {
            this.answerSection = Collections.emptyList();
        } else {
            List<Record<? extends Data>> a = new ArrayList<>(builder.answerSection.size());
            a.addAll(builder.answerSection);
            this.answerSection = Collections.unmodifiableList(a);
        }

        if (builder.authoritySection == null) {
            this.authoritySection = Collections.emptyList();
        } else {
            List<Record<? extends Data>> n = new ArrayList<>(builder.authoritySection.size());
            n.addAll(builder.authoritySection);
            this.authoritySection = Collections.unmodifiableList(n);
        }

        if (builder.additionalSection == null && builder.ednsBuilder == null) {
            this.additionalSection = Collections.emptyList();
        } else {
            int size = 0;
            if (builder.additionalSection != null) {
                size += builder.additionalSection.size();
            }
            if (builder.ednsBuilder != null) {
                size++;
            }
            List<Record<? extends Data>> a = new ArrayList<>(size);
            if (builder.additionalSection != null) {
                a.addAll(builder.additionalSection);
            }
            if (builder.ednsBuilder != null) {
                Edns edns = builder.ednsBuilder.build();
                this.edns = edns;
                a.add(edns.asRecord());
            }
            this.additionalSection = Collections.unmodifiableList(a);
        }

        optRrPosition = getOptRrPosition(this.additionalSection);

        if (optRrPosition != -1) {
            // Verify that there are no further OPT records but the one we already found.
            for (int i = optRrPosition + 1; i < this.additionalSection.size(); i++) {
                if (this.additionalSection.get(i).type == TYPE.OPT) {
                    throw new IllegalArgumentException("There must be only one OPT pseudo RR in the additional section");
                }
            }
        }

    // TODO Add verification of dns message state here
    }

    /**
     * <p>Build a DNS Message based on a binary DNS message.
     *
     * @param data The DNS message data.
     * @throws IOException On read errors.
     */
    public DnsMessage(byte[] data) throws IOException {
        ByteArrayInputStream bis = new ByteArrayInputStream(data);
        DataInputStream dis = new DataInputStream(bis);
        id = dis.readUnsignedShort();
        int header = dis.readUnsignedShort();
        qr = ((header >> 15) & 1) == 1;
        opcode = OPCODE.getOpcode((header >> 11) & 0xf);
        authoritativeAnswer = ((header >> 10) & 1) == 1;
        truncated = ((header >> 9) & 1) == 1;
        recursionDesired = ((header >> 8) & 1) == 1;
        recursionAvailable = ((header >> 7) & 1) == 1;
        authenticData = ((header >> 5) & 1) == 1;
        checkingDisabled = ((header >> 4) & 1) == 1;
        responseCode = RESPONSE_CODE.getResponseCode(header & 0xf);
        receiveTimestamp = System.currentTimeMillis();
        int questionCount = dis.readUnsignedShort();
        int answerCount = dis.readUnsignedShort();
        int nameserverCount = dis.readUnsignedShort();
        int additionalResourceRecordCount = dis.readUnsignedShort();
        // Limit counts to prevent memory exhaustion from malicious packets
        int maxRecords = 1000;
        questions = new ArrayList<>(Math.min(questionCount, maxRecords));
        for (int i = 0; i < Math.min(questionCount, maxRecords); i++) {
            questions.add(new Question(dis, data));
        }
        answerSection = new ArrayList<>(Math.min(answerCount, maxRecords));
        for (int i = 0; i < Math.min(answerCount, maxRecords); i++) {
            answerSection.add(Record.parse(dis, data));
        }
        authoritySection = new ArrayList<>(Math.min(nameserverCount, maxRecords));
        for (int i = 0; i < Math.min(nameserverCount, maxRecords); i++) {
            authoritySection.add(Record.parse(dis, data));
        }
        additionalSection = new ArrayList<>(Math.min(additionalResourceRecordCount, maxRecords));
        for (int i = 0; i < Math.min(additionalResourceRecordCount, maxRecords); i++) {
            additionalSection.add(Record.parse(dis, data));
        }
        optRrPosition = getOptRrPosition(additionalSection);
    }

    /**
     * <p>Constructs an normalized version of the given DnsMessage by setting the id to '0'.
     *
     * @param message the message of which normalized version should be constructed.
     */
    private DnsMessage(DnsMessage message) {
        id = 0;
        qr = message.qr;
        opcode = message.opcode;
        authoritativeAnswer = message.authoritativeAnswer;
        truncated = message.truncated;
        recursionDesired = message.recursionDesired;
        recursionAvailable = message.recursionAvailable;
        authenticData = message.authenticData;
        checkingDisabled = message.checkingDisabled;
        responseCode = message.responseCode;
        receiveTimestamp = message.receiveTimestamp;
        questions = message.questions;
        answerSection = message.answerSection;
        authoritySection = message.authoritySection;
        additionalSection = message.additionalSection;
        optRrPosition = message.optRrPosition;
    }

    /**
     * <p>Position of the OPT record in the additional section.
     *
     * @param additionalSection the additional records
     * @return the position, negative if absent
     */
    private static int getOptRrPosition(List<Record<? extends Data>> additionalSection) {
        int optRrPosition = -1;
        for (int i = 0; i < additionalSection.size(); i++) {
            Record<? extends Data> record = additionalSection.get(i);
            if (record.type == Record.TYPE.OPT) {
                optRrPosition = i;
                break;
            }
        }
        return optRrPosition;
    }

    /**
     * <p>Generate a binary dns packet out of this message.
     *
     * @return byte[] the binary representation.
     */
    public byte[] toArray() {
        return serialize().clone();
    }

    /**
     * <p>Wrap the serialized message in a UDP datagram.
     *
     * @param address the address of the peer the message is addressed to.
     * @param port the UDP port of that peer, normally 53.
     * @return a datagram carrying the serialized message.
     */
    public DatagramPacket asDatagram(InetAddress address, int port) {
        byte[] bytes = serialize();
        return new DatagramPacket(bytes, bytes.length, address, port);
    }

    /**
     * <p>Write the serialized message to the given stream, prefixed with its length
     * as required by the DNS over TCP framing of RFC 1035 § 4.2.2.
     *
     * @param outputStream the stream to write to.
     * @throws IOException On write errors.
     */
    public void writeTo(OutputStream outputStream) throws IOException {
        writeTo(outputStream, true);
    }

    /**
     * <p>Write the serialized message to the given stream.
     *
     * @param outputStream the stream to write to.
     * @param writeLength true to prefix the message with its 16 bit length,
     *                    false to write the bare message.
     * @throws IOException On write errors.
     */
    public void writeTo(OutputStream outputStream, boolean writeLength) throws IOException {
        byte[] bytes = serialize();
        DataOutputStream dataOutputStream = new DataOutputStream(outputStream);
        if (writeLength) {
            dataOutputStream.writeShort(bytes.length);
        }
        dataOutputStream.write(bytes);
    }

    /**
     * <p>Wrap the serialized message in a byte buffer.
     *
     * @return a buffer over a private copy of the serialized message.
     */
    public ByteBuffer getInByteBuffer() {
        byte[] bytes = serialize().clone();
        return ByteBuffer.wrap(bytes);
    }

    /**
     * <p>Cached serialized byte array, used to avoid re-serializing on repeated calls.
     */
    private byte[] byteCache;

    /**
     * <p>Writes the message out as bytes.
     *
     * @return the message bytes
     */
    private byte[] serialize() {
        if (byteCache != null) {
            return byteCache;
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        DataOutputStream dos = new DataOutputStream(baos);
        int header = calculateHeaderBitmap();
        try {
            dos.writeShort((short) id);
            dos.writeShort((short) header);
            if (questions == null) {
                dos.writeShort(0);
            } else {
                dos.writeShort((short) questions.size());
            }
            if (answerSection == null) {
                dos.writeShort(0);
            } else {
                dos.writeShort((short) answerSection.size());
            }
            if (authoritySection == null) {
                dos.writeShort(0);
            } else {
                dos.writeShort((short) authoritySection.size());
            }
            if (additionalSection == null) {
                dos.writeShort(0);
            } else {
                dos.writeShort((short) additionalSection.size());
            }
            if (questions != null) {
                for (Question question : questions) {
                    dos.write(question.toByteArray());
                }
            }
            if (answerSection != null) {
                for (Record<? extends Data> answer : answerSection) {
                    dos.write(answer.toByteArray());
                }
            }
            if (authoritySection != null) {
                for (Record<? extends Data> nameserverRecord : authoritySection) {
                    dos.write(nameserverRecord.toByteArray());
                }
            }
            if (additionalSection != null) {
                for (Record<? extends Data> additionalResourceRecord : additionalSection) {
                    dos.write(additionalResourceRecord.toByteArray());
                }
            }
            dos.flush();
        } catch (IOException e) {
            // Should never happen.
            throw new AssertionError(e);
        }
        byteCache = baos.toByteArray();
        return byteCache;
    }

    /**
     * <p>Compute the DNS header bitmap
     *
     * @return the 16 bit header field with the QR, opcode, AA, TC, RD, RA, AD
     *         and CD bits and the response code packed into it.
     */
    int calculateHeaderBitmap() {
        int header = 0;
        if (qr) {
            header += 1 << 15;
        }
        if (opcode != null) {
            header += opcode.getValue() << 11;
        }
        if (authoritativeAnswer) {
            header += 1 << 10;
        }
        if (truncated) {
            header += 1 << 9;
        }
        if (recursionDesired) {
            header += 1 << 8;
        }
        if (recursionAvailable) {
            header += 1 << 7;
        }
        if (authenticData) {
            header += 1 << 5;
        }
        if (checkingDisabled) {
            header += 1 << 4;
        }
        if (responseCode != null) {
            header += responseCode.getValue();
        }
        return header;
    }

    /**
     * <p>Retrieve the first question of the question section.
     *
     * @return the first question.
     */
    public Question getQuestion() {
        return questions.get(0);
    }

    /**
     * <p>Copy the questions found in the question section.
     *
     * @return a copy of the question section questions.
     * @see #questions
     */
    public List<Question> copyQuestions() {
        List<Question> copy = new ArrayList<>(questions.size());
        copy.addAll(questions);
        return copy;
    }

    /**
     * <p>Copy the records found in the answer section into a new list.
     *
     * @return a copy of the answer section records.
     * @see #answerSection
     */
    public List<Record<? extends Data>> copyAnswers() {
        List<Record<? extends Data>> res = new ArrayList<>(answerSection.size());
        res.addAll(answerSection);
        return res;
    }

    /**
     * <p>Copy the records found in the authority section into a new list.
     *
     * @return a copy of the authority section records.
     * @see #authoritySection
     */
    public List<Record<? extends Data>> copyAuthority() {
        List<Record<? extends Data>> res = new ArrayList<>(authoritySection.size());
        res.addAll(authoritySection);
        return res;
    }

    /**
     * <p>Retrieve the EDNS information of this message.
     *
     * @return the EDNS information built from the OPT pseudo record, or null if
     *         this message has none.
     */
    public Edns getEdns() {
        if (edns != null) return edns;

        Record<OPT> optRecord = getOptPseudoRecord();
        if (optRecord == null) return null;
        edns = new Edns(optRecord);
        return edns;
    }

    /**
     * <p>Retrieve the OPT pseudo record of this message.
     *
     * @return the OPT record of the additional section, or null if this message
     *         has none.
     */
    @SuppressWarnings("unchecked")
    public Record<OPT> getOptPseudoRecord() {
        if (optRrPosition == -1) return null;
        return (Record<OPT>) additionalSection.get(optRrPosition);
    }

    /**
     * <p>Check if the EDNS DO (DNSSEC OK) flag is set.
     *
     * @return true if the DO flag is set.
     */
    public boolean isDnssecOk() {
        Edns edns = getEdns();
        if (edns == null) return false;

        return edns.dnssecOk;
    }

    /**
     * <p>Cached string representation of this message, built on first call to {@link #toString}.
     */
    private String toStringCache;

    /**
     * <p>Renders the whole message, caching the result for later calls.
     */
    @Override
    public String toString() {
        if (toStringCache != null) return toStringCache;

        StringBuilder sb = new StringBuilder("DnsMessage");
        asBuilder().writeToStringBuilder(sb);

        toStringCache = sb.toString();
        return toStringCache;
    }

    /**
     * <p>Cached terminal-formatted output string, built on first call to {@link #asTerminalOutput}.
     */
    private String terminalOutputCache;

    /**
     * <p>Format the DnsMessage object in a way suitable for terminal output.
     * The format is loosely based on the output provided by {@code dig}.
     *
     * @return This message as a String suitable for terminal output.
     */
     @SuppressWarnings("JavaUtilDate")
     public String asTerminalOutput() {
        if (terminalOutputCache != null) return terminalOutputCache;

        StringBuilder sb = new StringBuilder("; ->>HEADER<<-").append(" opcode: ").append(opcode).append(", status: ").append(responseCode).append(", id: ").append(id).append("\n").append("; flags:");
        if (!qr) sb.append(" qr");
        if (authoritativeAnswer) sb.append(" aa");
        if (truncated) sb.append(" tr");
        if (recursionDesired) sb.append(" rd");
        if (recursionAvailable) sb.append(" ra");
        if (authenticData) sb.append(" ad");
        if (checkingDisabled) sb.append(" cd");
        sb.append("; QUERY: ").append(questions.size()).append(", ANSWER: ").append(answerSection.size()).append(", AUTHORITY: ").append(authoritySection.size()).append(", ADDITIONAL: ").append(additionalSection.size()).append("\n\n");
        for (Record<? extends Data> record : additionalSection) {
            Edns edns = Edns.fromRecord(record);
            if (edns != null) {
                sb.append("; OPT PSEUDOSECTION:\n; ").append(edns.asTerminalOutput());
                break;
            }
        }
        if (questions.size() != 0) {
            sb.append("; QUESTION SECTION:\n");
            for (Question question : questions) {
                sb.append(';').append(question.toString()).append('\n');
            }
        }
        if (authoritySection.size() != 0) {
            sb.append("\n;; AUTHORITY SECTION:\n");
            for (Record<? extends Data> record : authoritySection) {
                sb.append(record.toString()).append('\n');
            }
        }
        if (answerSection.size() != 0) {
            sb.append("\n;; ANSWER SECTION:\n");
            for (Record<? extends Data> record : answerSection) {
                sb.append(record.toString()).append('\n');
            }
        }
        if (additionalSection.size() != 0) {
            boolean hasNonOptArr = false;
            for (Record<? extends Data> record : additionalSection) {
                if (record.type != Record.TYPE.OPT) {
                    if (!hasNonOptArr) {
                        hasNonOptArr = true;
                        sb.append("\n;; ADDITIONAL SECTION:\n");
                    }
                    sb.append(record.toString()).append('\n');
                }
            }
        }
        if (receiveTimestamp > 0) {
            sb.append("\n;; WHEN: ").append(new Date(receiveTimestamp).toString());
        }
        terminalOutputCache = sb.toString();
        return terminalOutputCache;
    }

    /**
     * <p>Collect the payloads of the answer records matching the given question.
     *
     * @param <D> the payload type the collected payloads are cast to.
     * @param q the question whose name, type and class the records must match.
     * @return the distinct payloads of the matching answer records, or null if
     *         this message has a response code other than NO_ERROR.
     */
    public <D extends Data> Set<D> getAnswersFor(Question q) {
        if (responseCode != RESPONSE_CODE.NO_ERROR) return null;

        // It would be great if we could verify that D matches q.type at this
        // point. But on the other hand, if it does not, then the cast to D
        // below will fail.
        Set<D> res = new HashSet<>(answerSection.size());
        for (Record<? extends Data> record : answerSection) {
            if (!record.isAnswer(q)) continue;

            Data data = record.getPayload();
            @SuppressWarnings("unchecked")
            D d = (D) data;
            boolean isNew = res.add(d);
            if (!isNew) {
                LOGGER.log(Level.WARNING, "DnsMessage contains duplicate answers. Record: " + record + "; DnsMessage: " + this);
            }
        }
        return res;
    }

    /**
     * <p>Cached minimum TTL value across all answer records, or -1 if not yet computed.
     */
    private long answersMinTtlCache = -1;

    /**
     * <p>Get the minimum TTL from all answers in seconds.
     *
     * @return the minimum TTL from all answers in seconds.
     */
    public long getAnswersMinTtl() {
        if (answersMinTtlCache >= 0) {
            return answersMinTtlCache;
        }

        answersMinTtlCache = Long.MAX_VALUE;
        for (Record<? extends Data> r : answerSection) {
            answersMinTtlCache = Math.min(answersMinTtlCache, r.ttl);
        }
        return answersMinTtlCache;
    }

    /**
     * <p>Create a builder holding a copy of the content of this message.
     *
     * @return a builder initialized from this message.
     */
    public Builder asBuilder() {
        return new Builder(this);
    }

    /**
     * <p>
     * Cached normalized version of this message (id set to 0), built on first call to {@link #asNormalizedVersion}.
     */
    private DnsMessage normalizedVersionCache;

    /**
     * <p>Retrieve the copy of this message with the message id set to 0.
     *
     * @return a message with the content of this one but with the id zeroed, so
     *         that messages differing only in the id compare as equal.
     */
    public DnsMessage asNormalizedVersion() {
        if (normalizedVersionCache == null) {
            normalizedVersionCache = new DnsMessage(this);
        }
        return normalizedVersionCache;
    }

    /**
     * <p>Create a builder for a response to this query.
     *
     * @param responseCode the status of the response to put into the header.
     * @return a builder with the QR flag set and with the id and the first
     *         question of this message; only usable while this message is a query.
     */
    public Builder getResponseBuilder(RESPONSE_CODE responseCode) {
        if (qr) {
            throw new IllegalStateException();
        }
        Builder responseBuilder = DnsMessage.builder().setQrFlag(true).setResponseCode(responseCode).setId(id).setQuestion(getQuestion());

        return responseBuilder;
    }

    /**
     * <p>
     * Cached hash code, computed from the serialized byte representation on first call to {@link #hashCode}.
     */
    private transient Integer hashCodeCache;

    /**
     * <p>Hashes the serialized byte representation, caching the computed value.
     */
    @Override
    public int hashCode() {
        if (hashCodeCache == null) {
            byte[] bytes = serialize();
            hashCodeCache = Arrays.hashCode(bytes);
        }
        return hashCodeCache;
    }

    /** <p>The names of the message sections. */
    private enum SectionName {
        /** <p>The answer section. */
        answer,
        /** <p>The authority section. */
        authority,
        /** <p>The additional section. */
        additional,
    }

    /**
     * <p>Filters a section's records by data type.
     *
     * @param <D> the data type of the records
     * @param stopOnFirst true to stop after the first match
     * @param sectionName the section to filter
     * @param type the data class to keep
     * @return the matching records
     */
    private <D extends Data> List<Record<D>> filterSectionByType(boolean stopOnFirst, SectionName sectionName, Class<D> type) {
        List<Record<?>> sectionToFilter;
        switch (sectionName) {
            case answer: sectionToFilter = answerSection;
                break;
            case authority: sectionToFilter = authoritySection;
                break;
            case additional: sectionToFilter = additionalSection;
                break;
            default: throw new AssertionError("Unknown section name " + sectionName);
        }

        List<Record<D>> res = new ArrayList<>(stopOnFirst ? 1 : sectionToFilter.size());

        for (Record<?> record : sectionToFilter) {
            Record<D> target = record.ifPossibleAs(type);
            if (target != null) {
                res.add(target);
                if (stopOnFirst) {
                    return res;
                }
            }
        }

        return res;
    }

    /**
     * <p>Filters a section's records by data type.
     *
     * @param <D> the data type of the records
     * @param sectionName the section to filter
     * @param type the data class to keep
     * @return the matching records
     */
    private <D extends Data> List<Record<D>> filterSectionByType(SectionName sectionName, Class<D> type) {
        return filterSectionByType(false, sectionName, type);
    }

    /**
     * <p>The first record of the given type.
     *
     * @param <D> the data type of the record
     * @param sectionName the section to search
     * @param type the data class
     * @return the record, null if absent
     */
    private <D extends Data> Record<D> getFirstOfType(SectionName sectionName, Class<D> type) {
        List<Record<D>> result = filterSectionByType(true, sectionName, type);
        if (result.isEmpty()) {
            return null;
        }

        return result.get(0);
    }

    /**
     * <p>Collect the answer records holding the given payload type.
     *
     * @param <D> the payload type the collected records are typed as.
     * @param type the payload type to match.
     * @return the matching records of the answer section, in message order.
     */
    public <D extends Data> List<Record<D>> filterAnswerSectionBy(Class<D> type) {
        return filterSectionByType(SectionName.answer, type);
    }

    /**
     * <p>Collect the authority section records holding the given payload type.
     *
     * @param <D> the payload type the collected records are typed as.
     * @param type the payload type to match.
     * @return the matching records of the authority section, in message order.
     */
    public <D extends Data> List<Record<D>> filterAuthoritySectionBy(Class<D> type) {
        return filterSectionByType(SectionName.authority, type);
    }

    /**
     * <p>Collect the additional section records holding the given payload type.
     *
     * @param <D> the payload type the collected records are typed as.
     * @param type the payload type to match.
     * @return the matching records of the additional section, in message order.
     */
    public <D extends Data> List<Record<D>> filterAdditionalSectionBy(Class<D> type) {
        return filterSectionByType(SectionName.additional, type);
    }

    /**
     * <p>Retrieve the first answer record holding the given payload type.
     *
     * @param <D> the payload type the returned record is typed as.
     * @param type the payload type to match.
     * @return the first matching record of the answer section, or null if there
     *         is none.
     */
    public <D extends Data> Record<D> getFirstOfTypeFromAnswerSection(Class<D> type) {
        return getFirstOfType(SectionName.answer, type);
    }

    /**
     * <p>Retrieve the first authority section record holding the given payload type.
     *
     * @param <D> the payload type the returned record is typed as.
     * @param type the payload type to match.
     * @return the first matching record of the authority section, or null if
     *         there is none.
     */
    public <D extends Data> Record<D> getFirstOfTypeFromAuthoritySection(Class<D> type) {
        return getFirstOfType(SectionName.authority, type);
    }

    /**
     * <p>Retrieve the first additional section record holding the given payload type.
     *
     * @param <D> the payload type the returned record is typed as.
     * @param type the payload type to match.
     * @return the first matching record of the additional section, or null if
     *         there is none.
     */
    public <D extends Data> Record<D> getFirstOfTypeFromAdditionalSection(Class<D> type) {
        return getFirstOfType(SectionName.additional, type);
    }

    /**
     * <p>Compares the serialized wire form against another message.
     */
    @Override
    public boolean equals(Object other) {
        if (!(other instanceof DnsMessage)) {
            return false;
        }
        if (other == this) {
            return true;
        }
        DnsMessage otherDnsMessage = (DnsMessage) other;
        byte[] otherBytes = otherDnsMessage.serialize();
        byte[] myBytes = serialize();
        return Arrays.equals(myBytes, otherBytes);
    }

    /**
     * <p>Create an empty builder for a new DNS message.
     *
     * @return a builder with the default header flags and empty sections.
     */
    public static Builder builder() {
        return new DnsMessage.Builder();
    }

    /**
     * <p>Builder class for constructing DNS messages.<br>
     * Provides a fluent API for building DNS messages with various
     * sections and flags configured step by step.
     *
     */
    public static final class Builder {

        /**
         * <p>Creates a new empty Builder.
         */
        private Builder() {}

        /**
         * <p>Creates a Builder initialized from an existing DNS message.
         *
         * @param message the DNS message to copy values from
         */
        private Builder(DnsMessage message) {
            id = message.id;
            opcode = message.opcode;
            responseCode = message.responseCode;
            query = message.qr;
            authoritativeAnswer = message.authoritativeAnswer;
            truncated = message.truncated;
            recursionDesired = message.recursionDesired;
            recursionAvailable = message.recursionAvailable;
            authenticData = message.authenticData;
            checkingDisabled = message.checkingDisabled;
            receiveTimestamp = message.receiveTimestamp;

            // Copy the unmodifiable lists over into this new builder.
            questions = new ArrayList<>(message.questions.size());
            questions.addAll(message.questions);
            answerSection = new ArrayList<>(message.answerSection.size());
            answerSection.addAll(message.answerSection);
            authoritySection = new ArrayList<>(message.authoritySection.size());
            authoritySection.addAll(message.authoritySection);
            additionalSection = new ArrayList<>(message.additionalSection.size());
            additionalSection.addAll(message.additionalSection);
        }

        /** <p>The DNS message ID. */
        private int id;
        /** <p>The DNS message opcode. */
        private OPCODE opcode = OPCODE.QUERY;
        /** <p>The DNS response code. */
        private RESPONSE_CODE responseCode = RESPONSE_CODE.NO_ERROR;
        /** <p>True if this is a response (QR flag), false if it is a query. */
        private boolean query;
        /** <p>True if the response is authoritative. */
        private boolean authoritativeAnswer;
        /** <p>True if the message was truncated. */
        private boolean truncated;
        /** <p>True if recursion was requested. */
        private boolean recursionDesired;
        /** <p>True if the server supports recursion. */
        private boolean recursionAvailable;
        /** <p>True if the server considers the data authentic (DNSSEC). */
        private boolean authenticData;
        /** <p>True if DNSSEC validation should be skipped. */
        private boolean checkingDisabled;

        /** <p>The timestamp when the message was received, or -1 if not set. */
        private long receiveTimestamp = -1;

        /** <p>The question section records. */
        private List<Question> questions;
        /** <p>The answer section records. */
        private List<Record<? extends Data>> answerSection;
        /** <p>The authority section records. */
        private List<Record<? extends Data>> authoritySection;
        /** <p>The additional section records. */
        private List<Record<? extends Data>> additionalSection;
        /** <p>Builder for the EDNS OPT pseudo-record, or null if not used. */
        private Edns.Builder ednsBuilder;

        /**
         * <p>Set the current DNS message id.
         *
         * @param id The new DNS message id.
         * @return a reference to this builder.
         */
        public Builder setId(int id) {
            this.id = id & 0xffff;
            return this;
        }

        /**
         * <p>Set the opcode of the DNS message header.
         *
         * @param opcode the operation this message requests.
         * @return a reference to this builder.
         */
        public Builder setOpcode(OPCODE opcode) {
            this.opcode = opcode;
            return this;
        }

        /**
         * <p>Set the response code of the DNS message header.
         *
         * @param responseCode the status of the DNS exchange to report.
         * @return a reference to this builder.
         */
        public Builder setResponseCode(RESPONSE_CODE responseCode) {
            this.responseCode = responseCode;
            return this;
        }

        /**
         * <p>Set the QR flag. Note that this will be <code>true</code> if the message is a
         * <b>response</b> and <code>false</code> if it is a <b>query</b>.
         *
         * @param query The new QR flag status.
         * @return a reference to this builder.
         */
        public Builder setQrFlag(boolean query) {
            this.query = query;
            return this;
        }

        /**
         * <p>Set the authoritative answer flag.
         *
         * @param authoritativeAnswer Tge new authoritative answer value.
         * @return a reference to this builder.
         */
        public Builder setAuthoritativeAnswer(boolean authoritativeAnswer) {
            this.authoritativeAnswer = authoritativeAnswer;
            return this;
        }

        /**
         * <p>Set the truncation bit on this DNS message.
         *
         * @param truncated The new truncated bit status.
         * @return a reference to this builder.
         */
        public Builder setTruncated(boolean truncated) {
            this.truncated = truncated;
            return this;
        }

        /**
         * <p>Set the recursion desired flag on this message.
         *
         * @param recursionDesired The new recursion setting.
         * @return a reference to this builder.
         */
        public Builder setRecursionDesired(boolean recursionDesired) {
            this.recursionDesired = recursionDesired;
            return this;
        }

        /**
         * <p>Set the recursion available flog from this DNS message.
         *
         * @param recursionAvailable The new recursion available status.
         * @return a reference to this builder.
         */
        public Builder setRecursionAvailable(boolean recursionAvailable) {
            this.recursionAvailable = recursionAvailable;
            return this;
        }

        /**
         * <p>Set the authentic data flag on this DNS message.
         *
         * @param authenticData The new authentic data flag value.
         * @return a reference to this builder.
         */
        public Builder setAuthenticData(boolean authenticData) {
            this.authenticData = authenticData;
            return this;
        }

        /**
        /**
         * Change the check status of this packet.
         *
         * @param checkingDisabled The new check disabled value.
         * @return a reference to this builder.
         */
        public Builder setCheckingDisabled(boolean checkingDisabled) {
            this.checkingDisabled = checkingDisabled;
            return this;
        }

        /**
         * <p>Copy the header flags of the given message.
         *
         * @param dnsMessage the message to copy the QR, TC, RD, RA, AD and CD
         *                   flags from; its AD bit also becomes the AA flag.
         */
        public void copyFlagsFrom(DnsMessage dnsMessage) {
            this.query = dnsMessage.qr;
            this.authoritativeAnswer = dnsMessage.authenticData;
            this.truncated = dnsMessage.truncated;
            this.recursionDesired = dnsMessage.recursionDesired;
            this.recursionAvailable = dnsMessage.recursionAvailable;
            this.authenticData = dnsMessage.authenticData;
            this.checkingDisabled = dnsMessage.checkingDisabled;
        }

        /**
         * <p>Set the time at which the message was received.
         *
         * @param receiveTimestamp the receive time in milliseconds since the
         *                         epoch, or -1 if the message was not received.
         * @return a reference to this builder.
         */
        public Builder setReceiveTimestamp(long receiveTimestamp) {
            this.receiveTimestamp = receiveTimestamp;
            return this;
        }

        /**
         * <p>Append a question to the question section.
         *
         * @param question the question to append.
         * @return a reference to this builder.
         */
        public Builder addQuestion(Question question) {
            if (questions == null) {
                questions = new ArrayList<>(1);
            }
            questions.add(question);
            return this;
        }

        /**
         * <p>Set the question part of this message.
         *
         * @param questions questions this message asks, replacing any already set
         * @return a reference to this builder.
         */
        public Builder setQuestions(List<Question> questions) {
            this.questions = questions;
            return this;
        }

        /**
         * <p>Set the question part of this message.
         *
         * @param question the single question this message asks
         * @return a reference to this builder.
         */
        public Builder setQuestion(Question question) {
            this.questions = new ArrayList<>(1);
            this.questions.add(question);
            return this;
        }

        /**
         * <p>Append a record to the answer section.
         *
         * @param answer the record to append to the answer section.
         * @return a reference to this builder.
         */
        public Builder addAnswer(Record<? extends Data> answer) {
            if (answerSection == null) {
                answerSection = new ArrayList<>(1);
            }
            answerSection.add(answer);
            return this;
        }

        /**
         * <p>Append records to the answer section.
         *
         * @param records the records to append to the answer section.
         * @return a reference to this builder.
         */
        public Builder addAnswers(Collection<Record<? extends Data>> records) {
            if (answerSection == null) {
                answerSection = new ArrayList<>(records.size());
            }
            answerSection.addAll(records);
            return this;
        }

        /**
         * <p>Replace the answer section by a copy of the given records.
         *
         * @param records the records the new answer section consists of.
         * @return a reference to this builder.
         */
        public Builder setAnswers(Collection<Record<? extends Data>> records) {
            answerSection = new ArrayList<>(records.size());
            answerSection.addAll(records);
            return this;
        }

        /**
         * <p>Retrieve the answer section records.
         *
         * @return the records of the answer section, or an empty list if none
         *         have been set.
         */
        public List<Record<? extends Data>> getAnswers() {
            if (answerSection == null) {
                return Collections.emptyList();
            }
            return answerSection;
        }

        /**
         * <p>Append a record to the authority section.
         *
         * @param record the record to append to the authority section.
         * @return a reference to this builder.
         */
        public Builder addNameserverRecords(Record<? extends Data> record) {
            if (authoritySection == null) {
                authoritySection = new ArrayList<>(8);
            }
            authoritySection.add(record);
            return this;
        }

        /**
         * <p>Replace the authority section by a copy of the given records.
         *
         * @param records the records the new authority section consists of.
         * @return a reference to this builder.
         */
        public Builder setNameserverRecords(Collection<Record<? extends Data>> records) {
            authoritySection = new ArrayList<>(records.size());
            authoritySection.addAll(records);
            return this;
        }

        /**
         * <p>Replace the additional section by a copy of the given records.
         *
         * @param records the records the new additional section consists of.
         * @return a reference to this builder.
         */
        public Builder setAdditionalResourceRecords(Collection<Record<? extends Data>> records) {
            additionalSection = new ArrayList<>(records.size());
            additionalSection.addAll(records);
            return this;
        }

        /**
         * <p>Append a record to the additional section.
         *
         * @param record the record to append to the additional section.
         * @return a reference to this builder.
         */
        public Builder addAdditionalResourceRecord(Record<? extends Data> record) {
            if (additionalSection == null) {
                additionalSection = new ArrayList<>();
            }
            additionalSection.add(record);
            return this;
        }

        /**
         * <p>Append records to the additional section.
         *
         * @param records the records to append to the additional section.
         * @return a reference to this builder.
         */
        public Builder addAdditionalResourceRecords(List<Record<? extends Data>> records) {
            if (additionalSection == null) {
                additionalSection = new ArrayList<>(records.size());
            }
            additionalSection.addAll(records);
            return this;
        }

        /**
         * <p>Retrieve the additional section records.
         *
         * @return the records of the additional section, or an empty list if
         *         none have been set.
         */
        public List<Record<? extends Data>> getAdditionalResourceRecords() {
            if (additionalSection == null) {
                return Collections.emptyList();
            }
            return additionalSection;
        }

        /**
         * <p>
         * Get the {@link Edns} builder. If no builder has been set so far, then a new one will be created.
         * <p>
         * The EDNS record can be used to announce the supported size of UDP payload as well as additional flags.
         * </p>
         * <p>
         * Note that some networks and firewalls are known to block big UDP payloads. 1280 should be a reasonable value,
         * everything below 512 is treated as 512 and should work on all networks.
         * </p>
         *
         * @return a EDNS builder.
         */
        public Edns.Builder getEdnsBuilder() {
            if (ednsBuilder == null) {
                ednsBuilder = Edns.builder();
            }
            return ednsBuilder;
        }

        /**
         * <p>Build the DNS message from the state of this builder.
         *
         * @return a message holding the header flags and the sections of this
         *         builder.
         */
        public DnsMessage build() {
            return new DnsMessage(this);
        }

        /**
         * <p>Appends this record to the string builder.
         *
         * @param sb the builder to append to
         */
        private void writeToStringBuilder(StringBuilder sb) {
            sb.append('(').append(id).append(' ').append(opcode).append(' ').append(responseCode).append(' ');
            if (query) {
                sb.append("resp[qr=1]");
            } else {
                sb.append("query[qr=0]");
            }
            if (authoritativeAnswer) sb.append(" aa");
            if (truncated) sb.append(" tr");
            if (recursionDesired) sb.append(" rd");
            if (recursionAvailable) sb.append(" ra");
            if (authenticData) sb.append(" ad");
            if (checkingDisabled) sb.append(" cd");
            sb.append(")\n");
            if (questions != null) {
                for (Question question : questions) {
                    sb.append("[Q: ").append(question).append("]\n");
                }
            }
            if (answerSection != null) {
                for (Record<? extends Data> record : answerSection) {
                    sb.append("[A: ").append(record).append("]\n");
                }
            }
            if (authoritySection != null) {
                for (Record<? extends Data> record : authoritySection) {
                    sb.append("[N: ").append(record).append("]\n");
                }
            }
            if (additionalSection != null) {
                for (Record<? extends Data> record : additionalSection) {
                    sb.append("[X: ");
                    Edns edns = Edns.fromRecord(record);
                    if (edns != null) {
                        sb.append(edns.toString());
                    } else {
                        sb.append(record);
                    }
                    sb.append("]\n");
                }
            }

            // Strip trailing newline.
            if (sb.charAt(sb.length() - 1) == '\n') {
                sb.setLength(sb.length() - 1);
            }
        }

        /**
         * <p>Renders the builder's accumulated state as a readable message summary.
         */
        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("Builder of DnsMessage");
            writeToStringBuilder(sb);
            return sb.toString();
        }
    }
}
