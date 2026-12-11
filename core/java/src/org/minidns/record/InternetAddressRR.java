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

import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * <p>Abstract base class for DNS resource records representing internet addresses.<br>
 * Extended by A and AAAA records to provide common functionality
 * for IP address storage and retrieval.
 *
 * @param <IA> type of InetAddress stored in this record
 */
public abstract class InternetAddressRR<IA extends InetAddress> extends Data {

    /**
     * <p>Target IP.
     */
    protected final byte[] ip;

    /**
     * <p>Cache for the {@link InetAddress} this record presents.
     */
    private transient IA inetAddress;

    /**
     * <p>Holds the raw address bytes of an address record.
     *
     * @param ip raw address bytes, in the record's A/AAAA family order
     */
    protected InternetAddressRR(byte[] ip) {
        this.ip = ip;
    }

    /**
     * <p>Holds the raw address bytes and caches the resolved form.
     *
     * @param inetAddress resolved address whose cached form this record returns
     */
    protected InternetAddressRR(IA inetAddress) {
        this(inetAddress.getAddress());
        this.inetAddress = inetAddress;
    }

    /**
     * <p>Writes the raw address bytes to the stream.
     */
    @Override
    public final void serialize(DataOutputStream dos) throws IOException {
        dos.write(ip);
    }

    /**
     * <p>
     * Allocates a new byte buffer and fills the buffer with the bytes representing the IP address of this resource record.
     *
     * @return a new byte buffer containing the bytes of the IP.
     */
    public final byte[] getIp() {
        return ip.clone();
    }

    /**
     * <p>Get the InetAddress for this record.
     *
     * @return the InetAddress, computed lazily and cached
     */
    @SuppressWarnings("unchecked")
    public final IA getInetAddress() {
        if (inetAddress == null) {
            try {
                inetAddress = (IA) InetAddress.getByAddress(ip);
            } catch (UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        }
        return inetAddress;
    }

    /**
     * <p>Create an InternetAddressRR from an InetAddress.
     *
     * @param inetAddress the InetAddress to convert
     * @return an A or AAAA record as appropriate
     */
    public static InternetAddressRR<? extends InetAddress> from(InetAddress inetAddress) {
        if (inetAddress instanceof Inet4Address) {
            return new A((Inet4Address) inetAddress);
        }

        return new AAAA((Inet6Address) inetAddress);
    }
}
