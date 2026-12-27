/*
 * ====================================================================
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 * ====================================================================
 *
 * This software consists of voluntary contributions made by many
 * individuals on behalf of the Apache Software Foundation.  For more
 * information on the Apache Software Foundation, please see
 * <http://www.apache.org/>.
 *
 */

package net.i2p.apache.http.conn.ssl;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.cert.Certificate;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import javax.naming.InvalidNameException;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.security.auth.x500.X500Principal;
import net.i2p.I2PAppContext;
import net.i2p.apache.http.conn.util.InetAddressUtils;
import net.i2p.apache.http.conn.util.PublicSuffixMatcher;
import net.i2p.util.Log;

/**
 * <p>Default {@link javax.net.ssl.HostnameVerifier} implementation.
 *
 * @since 4.4
 */
public final class DefaultHostnameVerifier implements HostnameVerifier {

    /** <p>DNS name type constant. */
    final static int DNS_NAME_TYPE        = 2;
    /** <p>IP address type constant. */
    final static int IP_ADDRESS_TYPE      = 7;

    /** <p>Logger instance. */
    private final Log log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());

    /** <p>Public suffix matcher. */
    private final PublicSuffixMatcher publicSuffixMatcher;

    /**
     * <p>Create hostname verifier with public suffix matcher.
     *
     * @param publicSuffixMatcher public suffix matcher
     */
    public DefaultHostnameVerifier(final PublicSuffixMatcher publicSuffixMatcher) {
        this.publicSuffixMatcher = publicSuffixMatcher;
    }

    /**
     * <p>Create hostname verifier with default settings.
     */
    public DefaultHostnameVerifier() {
        this(null);
    }

    @Override
    public final boolean verify(final String host, final SSLSession session) {
        try {
            final Certificate[] certs = session.getPeerCertificates();
            final X509Certificate x509 = (X509Certificate) certs[0];
            verify(host, x509);
            return true;
        } catch (final SSLException ex) {
            if (log.shouldWarn()) {
                // The exception's own words are the reason a hostname check failed, so
                // they go in the row; the frames under it are JSSE's, not ours.
                log.warn("Checking the certificate for a host failed -> Rejecting the connection" +
                         Log.errorWords(ex));
            }
            return false;
        }
    }

    /**
     * <p>Verify the hostname against the certificate.
     *
     * @param host the DNS name or IP literal to match against the certificate
     * @param cert the server certificate that must be valid for host
     * @throws SSLException if verification fails
     */
    public final void verify(
            final String host, final X509Certificate cert) throws SSLException {
        final boolean ipv4 = InetAddressUtils.isIPv4Address(host);
        final boolean ipv6 = InetAddressUtils.isIPv6Address(host);
        final int subjectType = ipv4 || ipv6 ? IP_ADDRESS_TYPE : DNS_NAME_TYPE;
        final List<String> subjectAlts = extractSubjectAlts(cert, subjectType);
        if (subjectAlts != null && !subjectAlts.isEmpty()) {
            if (ipv4) {
                matchIPAddress(host, subjectAlts);
            } else if (ipv6) {
                matchIPv6Address(host, subjectAlts);
            } else {
                matchDNSName(host, subjectAlts, this.publicSuffixMatcher);
            }
        } else {
            // CN matching has been deprecated by rfc2818 and can be used
            // as fallback only when no subjectAlts are available
            final X500Principal subjectPrincipal = cert.getSubjectX500Principal();
            final String cn = extractCN(subjectPrincipal.getName(X500Principal.RFC2253));
            if (cn == null) {
                throw new SSLException("Certificate subject for <" + host + "> doesn't contain " +
                        "a common name and does not have alternative names");
            }
            matchCN(host, cn, this.publicSuffixMatcher);
        }
    }

    /**
     * <p>Match the IP address against subject alternative names.
     *
     * @param host the IP address to look for
     * @param subjectAlts the certificate's subject alternative names, each a bare IP string
     * @throws SSLException if no alternative name equals host
     */
    static void matchIPAddress(final String host, final List<String> subjectAlts) throws SSLException {
        for (int i = 0; i < subjectAlts.size(); i++) {
            final String subjectAlt = subjectAlts.get(i);
            if (host.equals(subjectAlt)) {
                return;
            }
        }
        throw new SSLException("Certificate for <" + host + "> doesn't match any " +
                "of the subject alternative names: " + subjectAlts);
    }

    /**
     * <p>Match the IPv6 address against subject alternative names.
     *
     * @param host the IPv6 address to look for
     * @param subjectAlts the certificate's subject alternative names, in any IPv6 form
     * @throws SSLException if no alternative name normalises to host
     */
    static void matchIPv6Address(final String host, final List<String> subjectAlts) throws SSLException {
        final String normalisedHost = normaliseAddress(host);
        for (int i = 0; i < subjectAlts.size(); i++) {
            final String subjectAlt = subjectAlts.get(i);
            final String normalizedSubjectAlt = normaliseAddress(subjectAlt);
            if (normalisedHost.equals(normalizedSubjectAlt)) {
                return;
            }
        }
        throw new SSLException("Certificate for <" + host + "> doesn't match any " +
                "of the subject alternative names: " + subjectAlts);
    }

    /**
     * <p>Match the DNS name against subject alternative names.
     *
     * @param host the DNS name to look for, compared case-insensitively
     * @param subjectAlts the certificate's subject alternative names
     * @param publicSuffixMatcher rejects names in a public suffix, null to skip that check
     * @throws SSLException if no alternative name matches host
     */
    static void matchDNSName(final String host, final List<String> subjectAlts,
                             final PublicSuffixMatcher publicSuffixMatcher) throws SSLException {
        final String normalizedHost = host.toLowerCase(Locale.ROOT);
        for (int i = 0; i < subjectAlts.size(); i++) {
            final String subjectAlt = subjectAlts.get(i);
            final String normalizedSubjectAlt = subjectAlt.toLowerCase(Locale.ROOT);
            if (matchIdentityStrict(normalizedHost, normalizedSubjectAlt, publicSuffixMatcher)) {
                return;
            }
        }
        throw new SSLException("Certificate for <" + host + "> doesn't match any " +
                "of the subject alternative names: " + subjectAlts);
    }

    /**
     * <p>Match the common name against the hostname.
     *
     * @param host the DNS name the certificate was presented for
     * @param cn the common name taken from the certificate subject
     * @param publicSuffixMatcher rejects names in a public suffix, null to skip that check
     * @throws SSLException if cn does not match host
     */
    static void matchCN(final String host, final String cn,
                 final PublicSuffixMatcher publicSuffixMatcher) throws SSLException {
        if (!matchIdentityStrict(host, cn, publicSuffixMatcher)) {
            throw new SSLException("Certificate for <" + host + "> doesn't match " +
                    "common name of the certificate subject: " + cn);
        }
    }

    /**
     * <p>Match the host against a domain root.
     *
     * @param host the name being tested
     * @param domainRoot the suffix to require, or null, which never matches
     * @return true if host equals domainRoot or ends with it at a label boundary
     */
    static boolean matchDomainRoot(final String host, final String domainRoot) {
        if (domainRoot == null) {
            return false;
        }
        return host.endsWith(domainRoot) && (host.length() == domainRoot.length()
                || host.charAt(host.length() - domainRoot.length() - 1) == '.');
    }

    /**
     * <p>True when the certificate identity may be used for the host.
     *
     * @param host the host name being connected to
     * @param identity the name from the certificate
     * @param publicSuffixMatcher the public suffix matcher, or null
     * @param strict whether a wildcard must match a single label
     * @return true if the identity matches the host
     */
    private static boolean matchIdentity(final String host, final String identity,
                                         final PublicSuffixMatcher publicSuffixMatcher,
                                         final boolean strict) {
        if (publicSuffixMatcher != null && host.contains(".")) {
            if (!matchDomainRoot(host, publicSuffixMatcher.getDomainRoot(identity))) {
                return false;
            }
        }

        // RFC 2818, 3.1. Server Identity
        // "...Names may contain the wildcard
        // character * which is considered to match any single domain name
        // component or component fragment..."
        // Based on this statement presuming only singular wildcard is legal
        final int asteriskIdx = identity.indexOf('*');
        if (asteriskIdx != -1) {
            final String prefix = identity.substring(0, asteriskIdx);
            final String suffix = identity.substring(asteriskIdx + 1);
            if (!prefix.isEmpty() && !host.startsWith(prefix)) {
                return false;
            }
            if (!suffix.isEmpty() && !host.endsWith(suffix)) {
                return false;
            }
            // Additional sanity checks on content selected by wildcard can be done here
            if (strict) {
                final String remainder = host.substring(
                        prefix.length(), host.length() - suffix.length());
                if (remainder.contains(".")) {
                    return false;
                }
            }
            return true;
        }
        return host.equalsIgnoreCase(identity);
    }

    /**
     * <p>Match the host against the identity with public suffix matching.
     *
     * @param host the name being tested
     * @param identity the certificate identity, which may hold one wildcard per label
     * @param publicSuffixMatcher rejects identities in a public suffix, null to skip it
     * @return true if host matches identity under RFC 2818 rules
     */
    static boolean matchIdentity(final String host, final String identity,
                                 final PublicSuffixMatcher publicSuffixMatcher) {
        return matchIdentity(host, identity, publicSuffixMatcher, false);
    }

    /**
     * <p>Match the host against the identity.
     *
     * @param host the name being tested
     * @param identity the certificate identity, compared case-insensitively
     * @return true if host equals identity
     */
    static boolean matchIdentity(final String host, final String identity) {
        return matchIdentity(host, identity, null, false);
    }

    /**
     * <p>Strictly match the host against the identity with public suffix matching.
     *
     * @param host the name being tested
     * @param identity the certificate identity, which may hold one wildcard per label
     * @param publicSuffixMatcher rejects identities in a public suffix, null to skip it
     * @return true if host matches identity and any wildcard spans exactly one label
     */
    static boolean matchIdentityStrict(final String host, final String identity,
                                       final PublicSuffixMatcher publicSuffixMatcher) {
        return matchIdentity(host, identity, publicSuffixMatcher, true);
    }

    /**
     * <p>Strictly match the host against the identity.
     *
     * @param host the name being tested
     * @param identity the certificate identity, compared case-insensitively
     * @return true if host equals identity
     */
    static boolean matchIdentityStrict(final String host, final String identity) {
        return matchIdentity(host, identity, null, true);
    }

    /**
     * <p>Extract the Common Name from the subject principal.
     *
     * @param subjectPrincipal the X500 principal name
     * @return the CN, or null if not found
     * @throws SSLException if the name is invalid
     */
    static String extractCN(final String subjectPrincipal) throws SSLException {
        if (subjectPrincipal == null) {
            return null;
        }
        try {
            final LdapName subjectDN = new LdapName(subjectPrincipal);
            final List<Rdn> rdns = subjectDN.getRdns();
            for (int i = rdns.size() - 1; i >= 0; i--) {
                final Rdn rds = rdns.get(i);
                final Attributes attributes = rds.toAttributes();
                final Attribute cn = attributes.get("cn");
                if (cn != null) {
                    try {
                        final Object value = cn.get();
                        if (value != null) {
                            return value.toString();
                        }
                    } catch (NoSuchElementException ignore) {
                        // CN not present in the RDN
                    } catch (NamingException ignore) {
                        // naming exception getting CN
                    }
                }
            }
            return null;
        } catch (InvalidNameException e) {
            throw new SSLException(subjectPrincipal + " is not a valid X500 distinguished name");
        }
    }

    /**
     * <p>Extract subject alternative names from the certificate.
     *
     * @param cert the certificate to read the subject alternative names from
     * @param subjectType the subject type (DNS or IP)
     * @return the list of subject alternative names, or null
     */
    static List<String> extractSubjectAlts(final X509Certificate cert, final int subjectType) {
        Collection<List<?>> c = null;
        try {
            c = cert.getSubjectAlternativeNames();
        } catch (final CertificateParsingException ignore) {
            // no subject alternative names
        }
        List<String> subjectAltList = null;
        if (c != null) {
            for (final List<?> aC : c) {
                final List<?> list = aC;
                final int type = ((Integer) list.get(0)).intValue();
                if (type == subjectType) {
                    final String s = (String) list.get(1);
                    if (subjectAltList == null) {
                        subjectAltList = new ArrayList<>();
                    }
                    subjectAltList.add(s);
                }
            }
        }
        return subjectAltList;
    }

    /*
     * Normalize IPv6 or DNS name.
     */
    /**
     * <p>Normalize an IPv6 or DNS name.
     *
     * @param hostname the hostname to normalize
     * @return the normalized address
     */
    static String normaliseAddress(final String hostname) {
        if (hostname == null) {
            return hostname;
        }
        try {
            final InetAddress inetAddress = InetAddress.getByName(hostname);
            return inetAddress.getHostAddress();
        } catch (final UnknownHostException unexpected) { // Should not happen, because we check for IPv6 address above
            return hostname;
        }
    }
}
