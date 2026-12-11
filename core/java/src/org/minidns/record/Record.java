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
package org.minidns.record;

import org.minidns.dnsmessage.DnsMessage;
import org.minidns.dnsmessage.Question;
import org.minidns.dnsname.DnsName;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>A generic DNS record.
 *
 * @param <D> type of data stored in this record
 */
public final class Record<D extends Data> {

    /**
     * <p>The resource record type.
     *
     * @see <a href=
     *      "https://www.iana.org/assignments/dns-parameters/dns-parameters.xhtml#dns-parameters-4">
     *      IANA DNS Parameters - Resource Record (RR) TYPEs</a>
     */
    public enum TYPE {
        /** <p>Unknown type. */
        UNKNOWN(-1),
        /** <p>A (1) - IPv4 address record. */
        A(1, A.class),
        /** <p>NS (2) - Nameserver record. */
        NS(2, NS.class),
        /** <p>MD (3) - Mail destination. */
        MD(3),
        /** <p>MF (4) - Mail forwarder. */
        MF(4),
        /** <p>CNAME (5) - Canonical name record. */
        CNAME(5, CNAME.class),
        /** <p>SOA (6) - Start of authority record. */
        SOA(6, SOA.class),
        /** <p>MB (7) - Mailbox record. */
        MB(7),
        /** <p>MG (8) - Mail group member record. */
        MG(8),
        /** <p>MR (9) - Mail rename record. */
        MR(9),
        /** <p>NULL (10) - Null record. */
        NULL(10),
        /** <p>WKS (11) - Well-known service record. */
        WKS(11),
        /** <p>PTR (12) - Pointer record. */
        PTR(12, PTR.class),
        /** <p>HINFO (13) - Host information record. */
        HINFO(13),
        /** <p>MINFO (14) - Mail information record. */
        MINFO(14),
        /** <p>MX (15) - Mail exchange record. */
        MX(15, MX.class),
        /** <p>TXT (16) - Text record. */
        TXT(16, TXT.class),
        /** <p>RP (17) - Responsible person record. */
        RP(17),
        /** <p>AFSDB (18) - AFS database record. */
        AFSDB(18),
        /** <p>X25 (19) - X.25 address record. */
        X25(19),
        /** <p>ISDN (20) - ISDN address record. */
        ISDN(20),
        /** <p>RT (21) - Route through record. */
        RT(21),
        /** <p>NSAP (22) - NSAP address record. */
        NSAP(22),
        /** <p>NSAP_PTR (23) - NSAP pointer record. */
        NSAP_PTR(23),
        /** <p>SIG (24) - Security signature record. */
        SIG(24),
        /** <p>KEY (25) - Security key record. */
        KEY(25),
        /** <p>PX (26) - X.400 pointer record. */
        PX(26),
        /** <p>GPOS (27) - Geographic position record. */
        GPOS(27),
        /** <p>AAAA (28) - IPv6 address record. */
        AAAA(28, AAAA.class),
        /** <p>LOC (29) - Location record. */
        LOC(29),
        /** <p>NXT (30) - Next record. */
        NXT(30),
        /** <p>EID (31) - Endpoint identifier record. */
        EID(31),
        /** <p>NIMLOC (32) - Nimrod locator record. */
        NIMLOC(32),
        /** <p>SRV (33) - Service locator record. */
        SRV(33, SRV.class),
        /** <p>ATMA (34) - ATM address record. */
        ATMA(34),
        /** <p>NAPTR (35) - Naming authority pointer record. */
        NAPTR(35),
        /** <p>KX (36) - Key exchange record. */
        KX(36),
        /** <p>CERT (37) - Certificate record. */
        CERT(37),
        /** <p>A6 (38) - A6 address record. */
        A6(38),
        /** <p>DNAME (39) - Delegation name record. */
        DNAME(39, DNAME.class),
        /** <p>SINK (40) - Sink record. */
        SINK(40),
        /** <p>OPT (41) - Options record (EDNS). */
        OPT(41, OPT.class),
        /** <p>APL (42) - Address prefix list record. */
        APL(42),
        /** <p>DS (43) - Delegation signer record. */
        DS(43, DS.class),
        /** <p>SSHFP (44) - SSH key fingerprint record. */
        SSHFP(44),
        /** <p>IPSECKEY (45) - IPsec key record. */
        IPSECKEY(45),
        /** <p>RRSIG (46) - Resource record signature. */
        RRSIG(46, RRSIG.class),
        /** <p>NSEC (47) - Next secure record. */
        NSEC(47, NSEC.class),
        /** <p>DNSKEY (48) - DNS key record. */
        DNSKEY(48, DNSKEY.class),
        /** <p>DHCID (49) - DHCP identifier record. */
        DHCID(49),
        /** <p>NSEC3 (50) - NSEC3 record. */
        NSEC3(50, NSEC3.class),
        /** <p>NSEC3PARAM (51) - NSEC3 parameters record. */
        NSEC3PARAM(51, NSEC3PARAM.class),
        /** <p>TLSA (52) - TLS certificate association record. */
        TLSA(52, TLSA.class),
        /** <p>HIP (55) - Host identity protocol record. */
        HIP(55),
        /** <p>NINFO (56) - NINFO record. */
        NINFO(56),
        /** <p>RKEY (57) - RKEY record. */
        RKEY(57),
        /** <p>TALINK (58) - Trust anchor link record. */
        TALINK(58),
        /** <p>CDS (59) - Child DS record. */
        CDS(59),
        /** <p>CDNSKEY (60) - Child DNSKEY record. */
        CDNSKEY(60),
        /** <p>OPENPGPKEY (61) - OpenPGP key record. */
        OPENPGPKEY(61, OPENPGPKEY.class),
        /** <p>CSYNC (62) - Child-to-parent sync record. */
        CSYNC(62),
        /** <p>SPF (99) - Sender policy framework record. */
        SPF(99),
        /** <p>UINFO (100) - User information record. */
        UINFO(100),
        /** <p>UID (101) - User identifier record. */
        UID(101),
        /** <p>GID (102) - Group identifier record. */
        GID(102),
        /** <p>UNSPEC (103) - Unspecified record. */
        UNSPEC(103),
        /** <p>NID (104) - Node identifier record. */
        NID(104),
        /** <p>L32 (105) - 32-bit locator record. */
        L32(105),
        /** <p>L64 (106) - 64-bit locator record. */
        L64(106),
        /** <p>LP (107) - Locator pointer record. */
        LP(107),
        /** <p>EUI48 (108) - EUI-48 address record. */
        EUI48(108),
        /** <p>EUI64 (109) - EUI-64 address record. */
        EUI64(109),
        /** <p>TKEY (249) - Transaction key record. */
        TKEY(249),
        /** <p>TSIG (250) - Transaction signature record. */
        TSIG(250),
        /** <p>IXFR (251) - Incremental zone transfer record. */
        IXFR(251),
        /** <p>AXFR (252) - Full zone transfer record. */
        AXFR(252),
        /** <p>MAILB (253) - Mailbox related record. */
        MAILB(253),
        /** <p>MAILA (254) - Mail agent related record. */
        MAILA(254),
        /** <p>ANY (255) - Any type (wildcard). */
        ANY(255),
        /** <p>URI (256) - URI record. */
        URI(256),
        /** <p>CAA (257) - Certification authority authorization record. */
        CAA(257),
        /** <p>TA (32768) - Trust authority record. */
        TA(32768),
        /** <p>DLV (32769) - DNSSEC lookaside validation record. */
        DLV(32769, DLV.class),
       ;

        /**
         * <p>The value of this DNS record type.
         */
        private final int value;

        /** <p>The Data subclass associated with this type, or null. */
        private final Class<?> dataClass;

        /**
         * <p>Internal lookup table to map values to types.
         */
        private static final Map<Integer, TYPE> INVERSE_LUT = new HashMap<>();

        /** <p>Record data class to the type it belongs to. */
        private static final Map<Class<?>, TYPE> DATA_LUT = new HashMap<>();

        static {
            // Initialize the reverse lookup table.
            for (TYPE t : TYPE.values()) {
                INVERSE_LUT.put(t.getValue(), t);
                if (t.dataClass != null) {
                    DATA_LUT.put(t.dataClass, t);
                }
            }
        }

        /**
         * <p>Create a new record type.
         *
         * @param value The binary value of this type.
         */
        TYPE(int value) {
            this(value, null);
        }

        /**
         * <p>Create a new record type.
         *
         * @param <D> The class for this type.
         * @param value The binary value of this type.
         * @param dataClass The class for this type.
         */
        <D extends Data> TYPE(int value, Class<D> dataClass) {
            this.value = value;
            this.dataClass = dataClass;
        }

        /**
         * <p>Retrieve the binary value of this type.
         * @return The binary value.
         */
        public int getValue() {
            return value;
        }

        /**
         * <p>Get the {@link Data} class for this type.
         *
         * @param <D> The class for this type.
         * @return the {@link Data} class for this type.
         */
        @SuppressWarnings("unchecked")
        public <D extends Data> Class<D> getDataClass() {
            return (Class<D>) dataClass;
        }

        /**
         * <p>Retrieve the symbolic type of the binary value.
         * @param value The binary type value.
         * @return The symbolic tpye.
         */
        public static TYPE getType(int value) {
            TYPE type = INVERSE_LUT.get(value);
            if (type == null) return UNKNOWN;
            return type;
        }

        /**
         * <p>Retrieve the type for a given {@link Data} class.
         *
         * @param <D> The class for this type.
         * @param dataClass the class to lookup the type for.
         * @return the type for the given data class.
         */
        public static <D extends Data> TYPE getType(Class<D> dataClass) {
            return DATA_LUT.get(dataClass);
        }
    }

    /**
     * <p>The symbolic class of a DNS record (usually {@link CLASS#IN} for Internet).
     *
     * @see <a href="https://www.iana.org/assignments/dns-parameters/dns-parameters.xhtml#dns-parameters-2">IANA Domain Name System (DNS) Parameters - DNS CLASSes</a>
     */
    public enum CLASS {

        /**
         * <p>The Internet class. This is the most common class used by today's DNS systems.
         */
        IN(1),

        /**
         * <p>The Chaos class.
         */
        CH(3),

        /**
         * <p>The Hesiod class.
         */
        HS(4),
        /** <p>None class. */
        NONE(254),
        /** <p>Any class (wildcard). */
        ANY(255);

        /**
         * <p>Internal reverse lookup table to map binary class values to symbolic
         * names.
         */
        private static final HashMap<Integer, CLASS> INVERSE_LUT = new HashMap<>();

        static {
            // Initialize the interal reverse lookup table.
            for (CLASS c : CLASS.values()) {
                INVERSE_LUT.put(c.getValue(), c);
            }
        }

        /**
         * <p>The binary value of this dns class.
         */
        private final int value;

        /**
         * <p>Create a new DNS class based on a binary value.
         * @param value The binary value of this DNS class.
         */
        CLASS(int value) {
            this.value = value;
        }

        /**
         * <p>Retrieve the binary value of this DNS class.
         * @return The binary value of this DNS class.
         */
        public int getValue() {
            return value;
        }

        /**
         * <p>Retrieve the symbolic DNS class for a binary class value.
         * @param value The binary DNS class value.
         * @return The symbolic class instance.
         */
        public static CLASS getClass(int value) {
            return INVERSE_LUT.get(value);
        }
    }

    /**
     * <p>The generic name of this record.
     */
    public final DnsName name;

    /**
     * <p>The type (and payload type) of this record.
     */
    public final TYPE type;

    /**
     * <p>The record class (usually CLASS.IN).
     */
    public final CLASS clazz;

    /**
     * <p>The value of the class field of a RR.
     *
     * According to RFC 2671 (OPT RR) this is not necessarily representable
     * using clazz field and unicastQuery bit
     */
    public final int clazzValue;

    /**
     * <p>The ttl of this record.
     */
    public final long ttl;

    /**
     * <p>The payload object of this record.
     */
    public final D payloadData;

    /**
     * <p>MDNS defines the highest bit of the class as the unicast query bit.
     */
    public final boolean unicastQuery;

    /**
     * <p>Parse a given record based on the full message data and the current
     * stream position.
     *
     * @param dis The DataInputStream positioned at the first record byte.
     * @param data The full message data.
     * @return the record which was parsed.
     * @throws IOException In case of malformed replies.
     */
    public static Record<Data> parse(DataInputStream dis, byte[] data) throws IOException {
        DnsName name = DnsName.parse(dis, data);
        int typeValue = dis.readUnsignedShort();
        TYPE type = TYPE.getType(typeValue);
        int clazzValue = dis.readUnsignedShort();
        CLASS clazz = CLASS.getClass(clazzValue & 0x7fff);
        boolean unicastQuery = (clazzValue & 0x8000) > 0;
        long ttl = (((long) dis.readUnsignedShort()) << 16) + dis.readUnsignedShort();
        int payloadLength = dis.readUnsignedShort();
        // Limit payload size to prevent memory exhaustion DoS
        if (payloadLength < 0 || payloadLength > 65535) {
            throw new IOException("Invalid payload length: " + payloadLength);
        }
        Data payloadData;
        switch (type) {
            case SOA: payloadData = SOA.parse(dis, data);
                break;
            case SRV: payloadData = SRV.parse(dis, data);
                break;
            case MX: payloadData = MX.parse(dis, data);
                break;
            case AAAA: payloadData = AAAA.parse(dis);
                break;
            case A: payloadData = A.parse(dis);
                break;
            case NS: payloadData = NS.parse(dis, data);
                break;
            case CNAME: payloadData = CNAME.parse(dis, data);
                break;
            case DNAME: payloadData = DNAME.parse(dis, data);
                break;
            case PTR: payloadData = PTR.parse(dis, data);
                break;
            case TXT: payloadData = TXT.parse(dis, payloadLength);
                break;
            case OPT: payloadData = OPT.parse(dis, payloadLength);
                break;
            case DNSKEY: payloadData = DNSKEY.parse(dis, payloadLength);
                break;
            case RRSIG: payloadData = RRSIG.parse(dis, data, payloadLength);
                break;
            case DS: payloadData = DS.parse(dis, payloadLength);
                break;
            case NSEC: payloadData = NSEC.parse(dis, data, payloadLength);
                break;
            case NSEC3: payloadData = NSEC3.parse(dis, payloadLength);
                break;
            case NSEC3PARAM: payloadData = NSEC3PARAM.parse(dis);
                break;
            case TLSA: payloadData = TLSA.parse(dis, payloadLength);
                break;
            case OPENPGPKEY: payloadData = OPENPGPKEY.parse(dis, payloadLength);
                break;
            case DLV: payloadData = DLV.parse(dis, payloadLength);
                break;
            case UNKNOWN:
            default: payloadData = UNKNOWN.parse(dis, payloadLength, type);
                break;
        }
        return new Record<>(name, type, clazz, clazzValue, ttl, payloadData, unicastQuery);
    }

    /**
     * <p>Create a new record.
     *
     * @param name the record name
     * @param type the record type
     * @param clazz the record class
     * @param ttl the time to live
     * @param payloadData the record payload data
     * @param unicastQuery whether the unicast query bit is set
     */
    public Record(DnsName name, TYPE type, CLASS clazz, long ttl, D payloadData, boolean unicastQuery) {
        this(name, type, clazz, clazz.getValue() + (unicastQuery ? 0x8000 : 0), ttl, payloadData, unicastQuery);
    }

    /**
     * <p>Create a new record.
     *
     * @param name the record name
     * @param type the record type
     * @param clazz the record class
     * @param ttl the time to live
     * @param payloadData the record payload data
     * @param unicastQuery whether the unicast query bit is set
     */
    public Record(String name, TYPE type, CLASS clazz, long ttl, D payloadData, boolean unicastQuery) {
        this(DnsName.from(name), type, clazz, ttl, payloadData, unicastQuery);
    }

    /**
     * <p>Create a new record with a raw class value.
     *
     * @param name the record name
     * @param type the record type
     * @param clazzValue the raw class value
     * @param ttl the time to live
     * @param payloadData the record payload data
     */
    public Record(String name, TYPE type, int clazzValue, long ttl, D payloadData) {
        this(DnsName.from(name), type, CLASS.NONE, clazzValue, ttl, payloadData, false);
    }

    /**
     * <p>Create a new record with a raw class value.
     *
     * @param name the record name
     * @param type the record type
     * @param clazzValue the raw class value
     * @param ttl the time to live
     * @param payloadData the record payload data
     */
    public Record(DnsName name, TYPE type, int clazzValue, long ttl, D payloadData) {
        this(name, type, CLASS.NONE, clazzValue, ttl, payloadData, false);
    }

    /**
     * <p>Builds a record from its fields.
     *
     * @param name the record name
     * @param type the record type
     * @param clazz the record class
     * @param clazzValue the class number from the wire
     * @param ttl the time to live in seconds
     * @param payloadData the record's data
     * @param unicastQuery true when this is a unicast query
     */
    private Record(DnsName name, TYPE type, CLASS clazz, int clazzValue, long ttl, D payloadData, boolean unicastQuery) {
        this.name = name;
        this.type = type;
        this.clazz = clazz;
        this.clazzValue = clazzValue;
        this.ttl = ttl;
        this.payloadData = payloadData;
        this.unicastQuery = unicastQuery;
    }

    /**
     * <p>Write this record to the given output stream.
     *
     * @param outputStream the output stream to write to
     * @throws IOException if an I/O error occurs
     */
    public void toOutputStream(OutputStream outputStream) throws IOException {
        if (payloadData == null) {
            throw new IllegalStateException("Empty Record has no byte representation");
        }

        DataOutputStream dos = new DataOutputStream(outputStream);

        name.writeToStream(dos);
        dos.writeShort(type.getValue());
        dos.writeShort(clazzValue);
        dos.writeInt((int) ttl);

        dos.writeShort(payloadData.length());
        payloadData.toOutputStream(dos);
    }

    /** <p>Cached serialized bytes. */
    private transient byte[] bytes;

    /**
     * <p>Serialize this record to a byte array.
     *
     * @return the serialized record bytes
     */
    public byte[] toByteArray() {
        if (bytes == null) {
            int totalSize = name.size() + 10 // 2 byte short type + 2 byte short classValue + 4 byte int ttl + 2 byte short payload length.
                            + payloadData.length();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(totalSize);
            DataOutputStream dos = new DataOutputStream(baos);
            try {
                toOutputStream(dos);
            } catch (IOException e) {
                // Should never happen.
                throw new AssertionError(e);
            }
            bytes = baos.toByteArray();
        }
        return bytes.clone();
    }

    /**
     * <p>Retrieve a textual representation of this resource record.
     * @return String
     */
    @Override
    public String toString() {
        return name.getRawAce() + ".\t" + ttl + '\t' + clazz + '\t' + type + '\t' + payloadData;
    }

    /**
     * <p>Check if this record answers a given query.
     * @param q The query; its type and class match when equal to that value
     *          or to ANY
     * @return True if this record is a valid answer.
     */
    public boolean isAnswer(Question q) {
        return (q.type == type || q.type == TYPE.ANY) &&
               (q.clazz == clazz || q.clazz == CLASS.ANY) &&
               q.name.equals(name);
    }

    /**
     * <p>See if this query/response was a unicast query (highest class bit set).
     * @return True if it is a unicast query/response record.
     */
    public boolean isUnicastQuery() {
        return unicastQuery;
    }

    /**
     * <p>The payload data, usually a subclass of data (A, AAAA, CNAME, ...).
     * @return The payload data.
     */
    public D getPayload() {
        return payloadData;
    }

    /**
     * <p>Retrieve the record ttl.
     * @return The record ttl.
     */
    public long getTtl() {
        return ttl;
    }

    /**
     * <p>
     * Get the question asking for this resource record. This will return <code>null</code> if the record is not retrievable, i.e.
     * {@link TYPE#OPT}.
     *
     * @return the question for this resource record or <code>null</code>.
     */
    public Question getQuestion() {
        switch (type) {
            case OPT:
                // OPT records are not retrievable.
                return null;
            case RRSIG: RRSIG rrsig = (RRSIG) payloadData;
                return new Question(name, rrsig.typeCovered, clazz);
            default: return new Question(name, type, clazz);
        }
    }

    /**
     * <p>Get a message builder for the question that this record answers.
     *
     * @return the message builder, or null if the record type is not retrievable
     */
    public DnsMessage.Builder getQuestionMessage() {
        Question question = getQuestion();
        if (question == null) {
            return null;
        }
        return question.asMessageBuilder();
    }

    /** <p>Cached hash code. */
    private transient Integer hashCodeCache;

    @Override
    public int hashCode() {
        if (hashCodeCache == null) {
            int hashCode = 1;
            hashCode = 37 * hashCode + name.hashCode();
            hashCode = 37 * hashCode + type.hashCode();
            hashCode = 37 * hashCode + clazz.hashCode();
            hashCode = 37 * hashCode + payloadData.hashCode();
            hashCodeCache = hashCode;
        }
        return hashCodeCache;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof Record)) {
            return false;
        }
        if (other == this) {
            return true;
        }
        Record<?> otherRecord = (Record<?>) other;
        if (!name.equals(otherRecord.name)) return false;
        if (type != otherRecord.type) return false;
        if (clazz != otherRecord.clazz) return false;
        // Note that we do not compare the TTL here, since we consider two Records with everything but the TTL equal to
        // be equal too.
        if (!payloadData.equals(otherRecord.payloadData)) return false;

        return true;
    }

    /**
     * <p>
     * Return the record if possible as record with the given {@link Data} class. If the record does not hold payload of
     * the given data class type, then {@code null} will be returned.
     *
     * @param dataClass a class of the {@link Data} type.
     * @param <E> a subtype of {@link Data}.
     * @return the record with a specialized payload type or {@code null}.
     * @see #as(Class)
     */
    @SuppressWarnings("unchecked")
    public <E extends Data> Record<E> ifPossibleAs(Class<E> dataClass) {
        if (type.dataClass == dataClass) {
            return (Record<E>) this;
        }
        return null;
    }

    /**
     * <p>
     * Return the record as record with the given {@link Data} class. If the record does not hold payload of
     * the given data class type, then a {@link IllegalArgumentException} will be thrown.
     *
     * @param dataClass a class of the {@link Data} type.
     * @param <E> a subtype of {@link Data}.
     * @return the record with a specialized payload type.
     * @see #ifPossibleAs(Class)
     */
    public <E extends Data> Record<E> as(Class<E> dataClass) {
        Record<E> eRecord = ifPossibleAs(dataClass);
        if (eRecord == null) {
            throw new IllegalArgumentException("The instance " + this + " can not be cast to a Record with" + dataClass);
        }
        return eRecord;
    }

    /**
     * <p>Filter a collection of records by data class, adding matching records to the result.
     *
     * @param <E> the target data type
     * @param result the collection to add filtered records to
     * @param dataClass the class to filter by
     * @param input the input collection of records
     */
    public static <E extends Data> void filter(Collection<Record<E>> result, Class<E> dataClass, Collection<Record<? extends Data>> input) {
        for (Record<? extends Data> record : input) {
            Record<E> filteredRecord = record.ifPossibleAs(dataClass);
            if (filteredRecord == null) continue;

            result.add(filteredRecord);
        }
    }

    /**
     * <p>Filter a collection of records by data class, returning a new list.
     *
     * @param <E> the target data type
     * @param dataClass the class to filter by
     * @param input the input collection of records
     * @return a list of records matching the data class
     */
    public static <E extends Data> List<Record<E>> filter(Class<E> dataClass, Collection<Record<? extends Data>> input) {
        List<Record<E>> result = new ArrayList<>(input.size());
        filter(result, dataClass, input);
        return result;
    }
}
