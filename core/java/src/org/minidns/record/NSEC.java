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

import org.minidns.dnsname.DnsName;
import org.minidns.record.Record.TYPE;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.logging.Logger;

/**
 * <p>DNS NSEC (Next Secure) record payload for DNSSEC.<br>
 * Provides authenticated denial of existence for DNS records
 * and links to the next valid name in the zone.
 */
public class NSEC extends Data {

    /** <p>Logger for this class. */
    private static final Logger LOGGER = Logger.getLogger(NSEC.class.getName());

    /**
     * <p>The next owner name that contains a authoritative data or a delegation point.
     */
    public final DnsName next;

    /** <p>the type bitmap */
    private final byte[] typeBitmap;

    /**
     * <p>The RR types existing at the owner name.
     */
    public final List<TYPE> types;

    /**
     * <p>Reads a record from the wire, deriving the type bitmap length from the payload.
     *
     * @param dis the stream positioned at the start of the record payload
     * @param data the buffer backing the whole record, used to parse the next owner name
     * @param length the payload length in bytes
     * @return the parsed record
     * @throws IOException if length is shorter than the next owner name, or if the type bitmap is truncated
     */
    public static NSEC parse(DataInputStream dis, byte[] data, int length) throws IOException {
        DnsName next = DnsName.parse(dis, data);
        int bitmapLength = length - next.size();
        if (bitmapLength < 0) {
            throw new IOException("Invalid NSEC record: length mismatch");
        }
        byte[] typeBitmap = new byte[bitmapLength];
        if (dis.read(typeBitmap) != typeBitmap.length) throw new IOException();
        List<TYPE> types = readTypeBitMap(typeBitmap);
        return new NSEC(next, types);
    }

    /**
     * <p>Builds a record from a textual next owner name and its type list.
     *
     * @param next the next owner name, as a textual DNS name
     * @param types the RR types present at the owner name
     */
    public NSEC(String next, List<TYPE> types) {
        this(DnsName.from(next), types);
    }

    /**
     * <p>Builds a record from a textual next owner name and its types.
     *
     * @param next the next owner name, as a textual DNS name
     * @param types the RR types present at the owner name
     */
    public NSEC(String next, TYPE... types) {
        this(DnsName.from(next), Arrays.asList(types));
    }

    /**
     * <p>Builds a record from a next owner name and its type list.
     *
     * @param next the next owner name
     * @param types the RR types present at the owner name
     */
    public NSEC(DnsName next, List<TYPE> types) {
        this.next = next;
        this.types = Collections.unmodifiableList(types);
        this.typeBitmap = createTypeBitMap(types);
    }

    /**
     * <p>Reports the NSEC record type.
     */
    @Override
    public TYPE getType() {
        return TYPE.NSEC;
    }

    /**
     * <p>Writes the next owner name and type bitmap to the stream.
     */
    @Override
    public void serialize(DataOutputStream dos) throws IOException {
        next.writeToStream(dos);
        dos.write(typeBitmap);
    }

    /**
     * <p>Renders the next owner name followed by its type list.
     */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder().append(next).append('.');
        for (TYPE type : types) {
            sb.append(' ').append(type);
        }
        return sb.toString();
    }

    /**
     * <p>Create type bitmap
     *
     * @param types the RR types to encode, sorted into window blocks internally
     * @return the bitmap in RFC 4034 window block form
     */
    @SuppressWarnings("NarrowingCompoundAssignment")
    static byte[] createTypeBitMap(List<TYPE> types) {
        List<Integer> typeList = new ArrayList<>(types.size());
        for (TYPE type : types) {
            typeList.add(type.getValue());
        }
        Collections.sort(typeList);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);

        try {
            int windowBlock = -1;
            byte[] bitmap = null;
            for (Integer type : typeList) {
                if (windowBlock == -1 || (type >> 8) != windowBlock) {
                    if (windowBlock != -1) writeOutBlock(bitmap, dos);
                    windowBlock = type >> 8;
                    dos.writeByte(windowBlock);
                    bitmap = new byte[32];
                }
                int a = (type >> 3) % 32;
                int b = type % 8;
                bitmap[a] |= (byte) (128 >> b);
            }
            if (windowBlock != -1) writeOutBlock(bitmap, dos);
        } catch (IOException e) {
            // Should never happen.
            throw new RuntimeException(e);
        }

        return baos.toByteArray();
    }

    /**
     * <p>Writes the block, stopping after its last non-zero byte.
     *
     * @param values the block's bytes
     * @param dos where to write
     * @throws IOException if the write fails
     */
    private static void writeOutBlock(byte[] values, DataOutputStream dos) throws IOException {
        int n = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] != 0) n = i + 1;
        }
        dos.writeByte(n);
        for (int i = 0; i < n; i++) {
            dos.writeByte(values[i]);
        }
    }

    // TODO: This method should probably just return List<Integer> so that unknown types can be act on later.
    /**
     * <p>Read type bitmap
     *
     * @param typeBitmap the bitmap in RFC 4034 window block form
     * @return the RR types it sets, with unknown types logged and skipped
     * @throws IOException if the window blocks end before their declared bitmap bytes
     */
    static List<TYPE> readTypeBitMap(byte[] typeBitmap) throws IOException {
        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(typeBitmap));
        int read = 0;
        ArrayList<TYPE> typeList = new ArrayList<>();
        while (typeBitmap.length > read) {
            int windowBlock = dis.readUnsignedByte();
            int bitmapLength = dis.readUnsignedByte();
            for (int i = 0; i < bitmapLength; i++) {
                int b = dis.readUnsignedByte();
                for (int j = 0; j < 8; j++) {
                    if (((b >> j) & 0x1) > 0) {
                        int typeInt = (windowBlock << 8) + (i * 8) + (7 - j);
                        TYPE type = TYPE.getType(typeInt);
                        if (type == TYPE.UNKNOWN) {
                            LOGGER.warning("Skipping unknown type in type bitmap: " + typeInt);
                            continue;
                        }
                        typeList.add(type);
                    }
                }
            }
            read += bitmapLength + 2;
        }
        return typeList;
    }
}
