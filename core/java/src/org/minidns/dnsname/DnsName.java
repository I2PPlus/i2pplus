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

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import org.minidns.dnslabel.DnsLabel;
import org.minidns.idna.MiniDnsIdna;
import org.minidns.util.SafeCharSequence;

/**
 * <p>
 * A DNS name, also called "domain name". A DNS name consists of multiple 'labels' (see {@link DnsLabel}) and is subject to certain restrictions (see
 * for example <a href="https://tools.ietf.org/html/rfc3696#section-2">RFC 3696 § 2.</a>).
 * <p>
 * Instances of this class can be created by using {@link #from(String)}.
 * </p>
 * <p>
 * This class holds three representations of a DNS name: ACE, raw ACE and IDN. ACE (ASCII Compatible Encoding), which
 * can be accessed via {@link #ace}, represents mostly the data that got send over the wire. But since DNS names are
 * case insensitive, the ACE value is normalized to lower case. You can use {@link #getRawAce} to get the raw ACE data
 * that was received, which possibly includes upper case characters. The IDN (Internationalized Domain Name), that is
 * the DNS name as it should be shown to the user, can be retrieved using {@link #asIdn}.
 * </p>
 * More information about Internationalized Domain Names can be found at:
 * <ul>
 * <li><a href="https://unicode.org/reports/tr46/">UTS #46 - Unicode IDNA Compatibility Processing</a>
 * <li><a href="https://tools.ietf.org/html/rfc8753">RFC 8753 - Internationalized Domain Names for Applications (IDNA) Review for New Unicode Versions</a>
 * </ul>
 *
 * @see <a href="https://tools.ietf.org/html/rfc3696">RFC 3696</a>
 * @see DnsLabel
 *
 */
public final class DnsName extends SafeCharSequence implements Serializable, Comparable<DnsName> {

    /** <p>Serial version of the serialized form. */
    private static final long serialVersionUID = 1L;

    /**
     * <p>Regex matching label separator dots.
     *
     * @see <a href="https://www.ietf.org/rfc/rfc3490.txt">RFC 3490 § 3.1 1.</a>
     */
    private static final String LABEL_SEP_REGEX = "[.\u3002\uFF0E\uFF61]";

    /**
     * <p>See <a href="https://tools.ietf.org/html/rfc1035">RFC 1035 § 2.3.4.</a>
     */
    static final int MAX_DNSNAME_LENGTH_IN_OCTETS = 255;

    /**
     * <p>Largest number of labels a DNS name may carry.
     */
    public static final int MAX_LABELS = 128;

    /**
     * <p>The root name, written as a lone dot.
     */
    public static final DnsName ROOT = new DnsName(".");

    /**
     * <p>The reverse lookup zone for IPv4 addresses.
     */
    public static final DnsName IN_ADDR_ARPA = new DnsName("in-addr.arpa");

    /**
     * <p>IP6_ARPA.
     */
    public static final DnsName IP6_ARPA = new DnsName("ip6.arpa");

    /**
     * <p>Whether or not the DNS name is validated on construction.
     */
    public static boolean VALIDATE = true;

    /**
     * <p>The DNS name in ASCII Compatible Encoding (ACE).
     */
    public final String ace;

    /**
     * <p>
     * The DNS name in raw format, i.e. as it was received from the remote server. This means that compared to
     * {@link #ace}, this String may not be lower-cased.
     */
    private final String rawAce;

    /** <p>Cached wire format of the name. */
    private transient byte[] bytes;

    /** <p>Cached wire format including the root label. */
    private transient byte[] rawBytes;

    /** <p>Cached internationalized form of the name. */
    private transient String idn;

    /** <p>Cached domain part of the name. */
    private transient String domainpart;

    /** <p>Cached host part of the name. */
    private transient String hostpart;

    /**
     * <p>The labels in <b>reverse</b> order.
     */
    private transient DnsLabel[] labels;

    /** <p>Cached labels of the name. */
    private transient DnsLabel[] rawLabels;

    /** <p>Cached hash code, 0 until computed. */
    private transient int hashCode;

    /** <p>Size */
    private int size = -1;

    /**
     * <p>Builds a name from a unicode string.
     *
     * @param name the name to parse
     */
    private DnsName(String name) {
        this(name, true);
    }

    /**
     * <p>Builds a name from a string in either form.
     *
     * @param name the name to parse
     * @param inAce true if the name is already ACE encoded
     */
    private DnsName(String name, boolean inAce) {
        if (name.isEmpty()) {
            rawAce = ROOT.rawAce;
        } else {
            final int nameLength = name.length();
            final int nameLastPos = nameLength - 1;

            // Strip potential trailing dot. N.B. that we require nameLength > 2, because we don't want to strip the one
            // character string containing only a single dot to the empty string.
            if (nameLength >= 2 && name.charAt(nameLastPos) == '.') {
                name = name.subSequence(0, nameLastPos).toString();
            }

            if (inAce) {
                // Name is already in ACE format.
                rawAce = name;
            } else {
                rawAce = MiniDnsIdna.toASCII(name);
            }
        }

        ace = rawAce.toLowerCase(Locale.US);

        if (!VALIDATE) {
            return;
        }

        // Validate the DNS name.
        validateMaxDnsnameLengthInOctets();
    }

    /**
     * <p>Builds a name from its labels.
     *
     * @param rawLabels the labels of the name
     * @param validateMaxDnsnameLength true to check the total length
     */
    private DnsName(DnsLabel[] rawLabels, boolean validateMaxDnsnameLength) {
        this.rawLabels = rawLabels;
        this.labels = new DnsLabel[rawLabels.length];

        int size = 0;
        for (int i = 0; i < rawLabels.length; i++) {
            size += rawLabels[i].length() + 1;
            labels[i] = rawLabels[i].asLowercaseVariant();
        }

        rawAce = labelsToString(rawLabels, size);
        ace = labelsToString(labels, size);

        // The following condition is deliberately designed that VALIDATE=false causes the validation to be skipped even
        // if validateMaxDnsnameLength is set to true. There is no need to validate even if this constructor is called
        // with validateMaxDnsnameLength set to true if VALIDATE is globally set to false.
        if (!validateMaxDnsnameLength || !VALIDATE) {
            return;
        }

        validateMaxDnsnameLengthInOctets();
    }

    /**
     * <p>Joins the labels into one name.
     *
     * @param labels the labels to join
     * @param stringLength the expected length of the result
     * @return the name as a string
     */
    private static String labelsToString(DnsLabel[] labels, int stringLength) {
        StringBuilder sb = new StringBuilder(stringLength);
        for (int i = labels.length - 1; i >= 0; i--) {
            sb.append(labels[i]).append('.');
        }
        sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    /**
     * <p>Checks the name against the DNS length limit.
     *
     * @throws IllegalArgumentException if the name is too long
     */
    private void validateMaxDnsnameLengthInOctets() {
        setBytesIfRequired();
        if (bytes.length > MAX_DNSNAME_LENGTH_IN_OCTETS) {
            throw new InvalidDnsNameException.DNSNameTooLongException(ace, bytes);
        }
    }

    /**
     * <p>Write the binary domain name to the stream, length-prefixing each label and
     * terminating with the root byte.
     *
     * @param os the stream to write the binary domain name to
     * @throws IOException if the stream rejects or fails the write
     */
    public void writeToStream(OutputStream os) throws IOException {
        setBytesIfRequired();
        os.write(bytes);
    }

    /**
     * <p>Serialize a domain name under IDN rules.
     *
     * @return The binary domain name representation.
     */
    public byte[] getBytes() {
        setBytesIfRequired();
        return bytes.clone();
    }

    /**
     * <p>Binary form built from the raw labels rather than the IDN-normalised ones, so
     * uppercase letters received over the wire are preserved.
     *
     * @return a copy of the binary domain name built from the raw labels
     */
    public byte[] getRawBytes() {
        if (rawBytes == null) {
            setLabelsIfRequired();
            rawBytes = toBytes(rawLabels);
        }

        return rawBytes.clone();
    }

    /** <p>Computes the cached wire form of the name. */
    private void setBytesIfRequired() {
        if (bytes != null) return;

        setLabelsIfRequired();
        bytes = toBytes(labels);
    }

    /**
     * <p>Encodes the labels in the wire format.
     *
     * @param labels the labels to encode
     * @return the encoded name
     */
    private static byte[] toBytes(DnsLabel[] labels) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        for (int i = labels.length - 1; i >= 0; i--) {
            labels[i].writeToBoas(baos);
        }

        baos.write(0);

        assert baos.size() <= MAX_DNSNAME_LENGTH_IN_OCTETS;

        return baos.toByteArray();
    }

    /** <p>Computes the cached labels of the name. */
    private void setLabelsIfRequired() {
        if (labels != null && rawLabels != null) return;

        if (isRootLabel()) {
            rawLabels = labels = new DnsLabel[0];
            return;
        }

        labels = getLabels(ace);
        rawLabels = getLabels(rawAce);
    }

    /**
     * <p>Splits an ACE name into its labels.
     *
     * @param ace the name in ACE form
     * @return the labels found
     */
    private static DnsLabel[] getLabels(String ace) {
        String[] labels = ace.split(LABEL_SEP_REGEX, MAX_LABELS);

        // Reverse the labels, so that 'foo, example, org' becomes 'org, example, foo'.
        for (int i = 0; i < labels.length / 2; i++) {
            String t = labels[i];
            int j = labels.length - i - 1;
            labels[i] = labels[j];
            labels[j] = t;
        }

        try {
            return DnsLabel.from(labels);
        } catch (DnsLabel.LabelToLongException e) {
            throw new InvalidDnsNameException.LabelTooLongException(ace, e.label);
        }
    }

    /**
     * <p>Return the ACE (ASCII Compatible Encoding) version of this DNS name. Note
     * that this method may return a String containing null bytes. Those Strings are
     * notoriously difficult to handle from a security perspective. Therefore it is
     * recommended to use {@link #toString} instead, which will return a sanitized
     * String.
     *
     * @return the ACE version of this DNS name.
     * @since 1.1.0
     */
    public String getAce() {
        return ace;
    }

    /**
     * <p>Returns the raw ACE version of this DNS name. That is, the version as it was
     * received over the wire. Most notably, this version may include uppercase
     * letters.
     *
     * <b>Please refer to {@link #getAce} for a discussion of the security
     * implications when working with the ACE representation of a DNS name.</b>
     *
     * @return the raw ACE version of this DNS name.
     * @see #getAce()
     */
    public String getRawAce() {
        return rawAce;
    }

    /**
     * <p>Decodes the ACE form into Unicode, caching the result.
     *
     * @return the Unicode form of this name, decoded from its ACE representation
     */
    public String asIdn() {
        if (idn != null) return idn;

        idn = MiniDnsIdna.toUnicode(ace);
        return idn;
    }

    /**
     * <p>The domain part of the name, in ACE form.
     *
     * @return the domain part, ACE encoded
     */
    public String getDomainpart() {
        setHostnameAndDomainpartIfRequired();
        return domainpart;
    }

    /**
     * <p>The host part of the name, in ACE form.
     *
     * @return the host part, ACE encoded
     */
    public String getHostpart() {
        setHostnameAndDomainpartIfRequired();
        return hostpart;
    }

    /**
     * <p>Fetches the label at the far left of this name.
     *
     * @return the leftmost label of this name, which is its host part
     */
    public DnsLabel getHostpartLabel() {
        setLabelsIfRequired();
        return labels[labels.length - 1];
    }

    /** <p>Computes the cached host and domain parts. */
    private void setHostnameAndDomainpartIfRequired() {
        if (hostpart != null) return;

        String[] parts = ace.split(LABEL_SEP_REGEX, 2);
        hostpart = parts[0];
        if (parts.length > 1) {
            domainpart = parts[1];
        } else {
            domainpart = "";
        }
    }

    /**
     * <p>Computes the encoded length of this name, caching the result.
     *
     * @return the length in octets this name occupies in wire format, counting each label's length
     *         prefix and the terminating root byte
     */
    public int size() {
        if (size < 0) {
            if (isRootLabel()) {
                size = 1;
            } else {
                size = ace.length() + 2;
            }
        }
        return size;
    }

    /** <p>Cached printable form of the name. */
    private transient String safeToStringRepresentation;

    /**
     * <p>Renders this name in dotted presentation format.
     */
    @Override
    public String toString() {
        if (safeToStringRepresentation == null) {
            setLabelsIfRequired();
            if (labels.length == 0) {
                return ".";
            }

            StringBuilder sb = new StringBuilder();
            for (int i = labels.length - 1; i >= 0; i--) {
                // Note that it is important that we append the result of DnsLabel.toString() to
                // the StringBuilder. As only the result of toString() is the safe label
                // representation.
                String safeLabelRepresentation = labels[i].toString();
                sb.append(safeLabelRepresentation);
                if (i != 0) {
                    sb.append('.');
                }
            }
            safeToStringRepresentation = sb.toString();
        }

        return safeToStringRepresentation;
    }

    /**
     * <p>Wraps a name given in presentation format.
     *
     * @param name the domain name in presentation format, which is converted to ACE
     * @return the DNS name wrapping that presentation form
     */
    public static DnsName from(CharSequence name) {
        return from(name.toString());
    }

    /**
     * <p>Wraps a name given in presentation format.
     *
     * @param name the domain name in presentation format, which is converted to ACE
     * @return the DNS name wrapping that presentation form
     */
    public static DnsName from(String name) {
        return new DnsName(name, false);
    }

    /**
     * <p>
     * Create a DNS name by "concatenating" the child under the parent name. The child can also be seen as the "left"
     * part of the resulting DNS name and the parent is the "right" part.
     * <p>
     * For example using "i.am.the.child" as child and "of.this.parent.example" as parent, will result in a DNS name:
     * "i.am.the.child.of.this.parent.example".
     * </p>
     *
     * @param child the child DNS name.
     * @param parent the parent DNS name.
     * @return the resulting of DNS name.
     */
    public static DnsName from(DnsName child, DnsName parent) {
        child.setLabelsIfRequired();
        parent.setLabelsIfRequired();

        DnsLabel[] rawLabels = new DnsLabel[child.rawLabels.length + parent.rawLabels.length];
        System.arraycopy(parent.rawLabels, 0, rawLabels, 0, parent.rawLabels.length);
        System.arraycopy(child.rawLabels, 0, rawLabels, parent.rawLabels.length, child.rawLabels.length);
        return new DnsName(rawLabels, true);
    }

    /**
     * <p>Places one text label directly under the given parent name.
     *
     * @param child the text of the single label to place directly under parent
     * @param parent the DNS name supplying the labels to the right of the child
     * @return the DNS name formed by placing child under parent
     */
    public static DnsName from(CharSequence child, DnsName parent) {
        DnsLabel childLabel = DnsLabel.from(child.toString());
        return DnsName.from(childLabel, parent);
    }

    /**
     * <p>Places one label directly under the given parent name.
     *
     * @param child the label to place directly under parent
     * @param parent the DNS name supplying the labels to the right of the child
     * @return the DNS name formed by placing child under parent
     */
    public static DnsName from(DnsLabel child, DnsName parent) {
        parent.setLabelsIfRequired();

        DnsLabel[] rawLabels = new DnsLabel[parent.rawLabels.length + 1];
        System.arraycopy(parent.rawLabels, 0, rawLabels, 0, parent.rawLabels.length);
        rawLabels[parent.rawLabels.length] = child;
        return new DnsName(rawLabels, true);
    }

    /**
     * <p>Places a two-label run under the given parent name.
     *
     * @param grandchild the label to place directly under child
     * @param child the label to place between grandchild and parent
     * @param parent the DNS name supplying the labels to the right of the child
     * @return the DNS name formed by placing grandchild under child under parent
     */
    public static DnsName from(DnsLabel grandchild, DnsLabel child, DnsName parent) {
        parent.setBytesIfRequired();

        DnsLabel[] rawLabels = new DnsLabel[parent.rawLabels.length + 2];
        System.arraycopy(parent.rawLabels, 0, rawLabels, 0, parent.rawLabels.length);
        rawLabels[parent.rawLabels.length] = child;
        rawLabels[parent.rawLabels.length + 1] = grandchild;
        return new DnsName(rawLabels, true);
    }

    /**
     * <p>Joins any number of names into a single one with a dot between them.
     *
     * @param nameComponents the DNS names to concatenate, ordered leftmost (child) to rightmost (parent)
     * @return the single DNS name formed by joining the components with a dot
     */
    public static DnsName from(DnsName... nameComponents) {
        int labelCount = 0;
        for (DnsName component : nameComponents) {
            component.setLabelsIfRequired();
            labelCount += component.rawLabels.length;
        }

        DnsLabel[] rawLabels = new DnsLabel[labelCount];
        int destLabelPos = 0;
        for (int i = nameComponents.length - 1; i >= 0; i--) {
            DnsName component = nameComponents[i];
            System.arraycopy(component.rawLabels, 0, rawLabels, destLabelPos, component.rawLabels.length);
            destLabelPos += component.rawLabels.length;
        }

        return new DnsName(rawLabels, true);
    }

    /**
     * <p>Builds a name from labels supplied top-level first.
     *
     * @param parts the labels in reverse order, so parts[0] is the top-level domain label
     * @return the DNS name made of those labels, caching a lowercase variant of each
     */
    public static DnsName from(String[] parts) {
        DnsLabel[] rawLabels = DnsLabel.from(parts);

        return new DnsName(rawLabels, true);
    }

    /**
     * <p>Parse a domain name starting at the current offset and moving the input
     * stream pointer past this domain name (even if cross references occur).
     *
     * @param dis  The input stream.
     * @param data The raw data (for cross references).
     * @return The domain name string.
     * @throws IOException Should never happen.
     */
    public static DnsName parse(DataInputStream dis, byte[] data) throws IOException {
        int c = dis.readUnsignedByte();
        if ((c & 0xc0) == 0xc0) {
            c = ((c & 0x3f) << 8) + dis.readUnsignedByte();
            HashSet<Integer> jumps = new HashSet<>();
            jumps.add(c);
            return parse(data, c, jumps);
        }
        if (c == 0) {
            return DnsName.ROOT;
        }
        byte[] b = new byte[c];
        dis.readFully(b);

        String childLabelString = new String(b, StandardCharsets.US_ASCII);
        DnsName child = new DnsName(childLabelString);

        DnsName parent = parse(dis, data);
        return DnsName.from(child, parent);
    }

    /**
     * <p>Parse a domain name starting at the given offset.
     *
     * @param data   The raw data.
     * @param offset the index into data at which this domain name starts
     * @param jumps  The list of jumps (by now).
     * @return The parsed domain name.
     * @throws IllegalStateException if the compression pointers form a cycle.
     */
    @SuppressWarnings("NonApiType")
    private static DnsName parse(byte[] data, int offset, HashSet<Integer> jumps) throws IllegalStateException {
        int c = data[offset] & 0xff;
        if ((c & 0xc0) == 0xc0) {
            c = ((c & 0x3f) << 8) + (data[offset + 1] & 0xff);
            if (jumps.contains(c)) {
                throw new IllegalStateException("Cyclic offsets detected.");
            }
            jumps.add(c);
            return parse(data, c, jumps);
        }
        if (c == 0) {
            return DnsName.ROOT;
        }

        String childLabelString = new String(data, offset + 1, c, StandardCharsets.US_ASCII);
        DnsName child = new DnsName(childLabelString);

        DnsName parent = parse(data, offset + 1 + c, jumps);
        return DnsName.from(child, parent);
    }

    /**
     * <p>Orders names by their ACE form.
     */
    @Override
    public int compareTo(DnsName other) {
        return ace.compareTo(other.ace);
    }

    /**
     * <p>Compares two names by their encoded bytes.
     */
    @Override
    public boolean equals(Object other) {
        if (other == null) return false;

        if (other instanceof DnsName) {
            DnsName otherDnsName = (DnsName) other;
            setBytesIfRequired();
            otherDnsName.setBytesIfRequired();
            return Arrays.equals(bytes, otherDnsName.bytes);
        }

        return false;
    }

    /**
     * <p>Hashes the encoded bytes, caching the result.
     */
    @Override
    public int hashCode() {
        if (hashCode == 0 && !isRootLabel()) {
            setBytesIfRequired();
            hashCode = Arrays.hashCode(bytes);
        }
        return hashCode;
    }

    /**
     * <p>Tests whether exactly one label of this name sits above the given parent.
     *
     * @param parent the candidate ancestor name to compare this name against
     * @return true if this name carries exactly one label more than parent and shares its remaining labels
     */
    public boolean isDirectChildOf(DnsName parent) {
        setLabelsIfRequired();
        parent.setLabelsIfRequired();
        int parentLabelsCount = parent.labels.length;

        if (labels.length - 1 != parentLabelsCount) return false;

        for (int i = 0; i < parent.labels.length; i++) {
            if (!labels[i].equals(parent.labels[i])) return false;
        }

        return true;
    }

    /**
     * <p>Tests whether this name sits below the given parent at any depth.
     *
     * @param parent the candidate ancestor name to test this name against
     * @return true if this name ends with parent's labels at any depth, so it may be a grandchild or further down
     */
    public boolean isChildOf(DnsName parent) {
        setLabelsIfRequired();
        parent.setLabelsIfRequired();

        if (labels.length < parent.labels.length) return false;

        for (int i = 0; i < parent.labels.length; i++) {
            if (!labels[i].equals(parent.labels[i])) return false;
        }

        return true;
    }

    /**
     * <p>Counts the labels of this name, forcing them to be parsed first.
     *
     * @return the number of labels in this name, where the root label on its own counts as zero
     */
    public int getLabelCount() {
        setLabelsIfRequired();
        return labels.length;
    }

    /**
     * <p>
     * Get a copy of the labels of this DNS name. The resulting array will contain the labels in reverse order, that is,
     * the top-level domain will be at res[0].
     *
     * @return an array of the labels in reverse order.
     */
    public DnsLabel[] getLabels() {
        setLabelsIfRequired();
        return labels.clone();
    }

    /**
     * <p>Fetches one label by its index in the reversed array.
     *
     * @param labelNum the index into the reversed label array, so 0 is the top-level domain label
     * @return the label at that index of the reversed array
     */
    public DnsLabel getLabel(int labelNum) {
        setLabelsIfRequired();
        return labels[labelNum];
    }

    /**
     * <p>
     * Get a copy of the raw labels of this DNS name. The resulting array will contain the labels in reverse order, that is,
     * the top-level domain will be at res[0].
     *
     * @return an array of the raw labels in reverse order.
     */
    public DnsLabel[] getRawLabels() {
        setLabelsIfRequired();
        return rawLabels.clone();
    }

    /**
     * <p>Discards labels to the left, keeping only the rightmost few.
     *
     * @param labelCount how many of the rightmost labels to keep, from 0 for the root up to {@link #getLabelCount}
     * @return a name built from that many labels, this name itself when it is already that short, and the root at 0
     * @throws IllegalArgumentException if labelCount exceeds this name's label count
     */
    public DnsName stripToLabels(int labelCount) {
        setLabelsIfRequired();

        if (labelCount > labels.length) {
            throw new IllegalArgumentException();
        }

        if (labelCount == labels.length) {
            return this;
        }

        if (labelCount == 0) {
            return ROOT;
        }

        DnsLabel[] stripedLabels = Arrays.copyOfRange(rawLabels, 0, labelCount);

        return new DnsName(stripedLabels, false);
    }

    /**
     * <p>
     * Return the parent of this DNS label. Will return the root label if this label itself is the root label (because there is no parent of root).
     * <p>
     * For example:
     * </p>
     * <ul>
     *  <li><code>"foo.bar.org".getParent() == "bar.org"</code></li>
     *  <li><code> ".".getParent() == "."</code></li>
     * </ul>
     * @return the parent of this DNS label.
     */
    public DnsName getParent() {
        if (isRootLabel()) return ROOT;
        return stripToLabels(getLabelCount() - 1);
    }

    /**
     * <p>Tests whether this name is the root, empty or a lone dot.
     *
     * @return true if this name is the root, written either as an empty string or as a lone dot
     */
    public boolean isRootLabel() {
        return ace.isEmpty() || ace.equals(".");
    }
}
