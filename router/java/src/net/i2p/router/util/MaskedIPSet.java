package net.i2p.router.util;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;

/**
 * <p>IP address masking utility for router family and network detection.
 * <p>
 * Provides IP address masking functionality to detect routers
 * with matching IP addresses or belonging to the same network family.
 * Used for network topology analysis and peer relationship
 * identification in distributed hash table operations.
 * <p>
 * Supports configurable masking levels (1-4 bytes) and includes
 * both communication system records and network database addresses
 * for comprehensive matching. Optimized for efficiency with
 * local lookup operations to avoid deadlocks.
 * <p>
 * As of 0.9.24, returned set includes netdb family
 * as well as IP-based matches for broader detection capabilities.
 *
 * @since 0.9.28
 */
public class MaskedIPSet extends HashSet<String> {

    /**
     * <p>Create an empty set.
     */
    public MaskedIPSet() {
        super();
    }

    /**
     * <p>Masked IP set with a given initial capacity.
     *
     * @param initialCapacity the initial capacity
     */
    public MaskedIPSet(int initialCapacity) {
        super(initialCapacity);
    }

    /**
     * <p>The Set of IPs for this peer, with a given mask.
     * Includes the comm system's record of the IP, and all netDb addresses.
     * <p>
     * As of 0.9.24, returned set will include netdb family as well.
     * <p>
     * This gets the peer from the netdb without validation,
     * for efficiency and to avoid deadlocks.
     * Peers are presumed to be validated elsewhere.
     *
     * @param ctx router context used to look up the peer in the netdb and comm system
     * @param peer non-null
     * @param mask is 1-4 (number of bytes to match)
     */
    public MaskedIPSet(RouterContext ctx, Hash peer, int mask) {
        this(ctx, peer, lookupRILocally(ctx, peer), mask);
    }

    /**
     * <p>This gets the peer from the netdb without validation,
     * for efficiency and to avoid deadlocks.
     *
     * @param ctx the context holding the NetDb to search
     * @param peer the peer hash to look up
     * @return the peer's RouterInfo, or null if the NetDb holds no RouterInfo for it
     * @since 0.9.38
     */
    private static RouterInfo lookupRILocally(RouterContext ctx, Hash peer) {
        DatabaseEntry ds = ctx.netDb().lookupLocallyWithoutValidation(peer);
        if (ds != null && ds.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO)
            return (RouterInfo) ds;
        return null;
    }

    /**
     * <p>The Set of IPs for this peer, with a given mask.
     * Includes the comm system's record of the IP, and all netDb addresses.
     * <p>
     * As of 0.9.24, returned set will include netdb family as well.
     *
     * @param ctx router context used to look up the peer in the netdb and comm system
     * @param pinfo may be null
     * @param mask is 1-4 (number of bytes to match)
     */
    public MaskedIPSet(RouterContext ctx, RouterInfo pinfo, int mask) {
        this(ctx, pinfo != null ? pinfo.getHash() : null, pinfo, mask);
    }

    /**
     * <p>The Set of IPs for this peer, with a given mask.
     * Includes the comm system's record of the IP, and all netDb addresses.
     * <p>
     * As of 0.9.24, returned set will include netdb family as well.
     *
     * @param ctx router context supplying the peer's recorded comm system IP
     * @param peer the peer's router hash, used for the comm system lookup
     * @param pinfo may be null
     * @param mask is 1-4 (number of bytes to match)
     */
    public MaskedIPSet(RouterContext ctx, Hash peer, RouterInfo pinfo, int mask) {
        super(4);
        if (pinfo == null)
            return;
        byte[] commIP = ctx.commSystem().getIP(peer);
        if (commIP != null)
            add(maskedIPKey(commIP, mask));
        Collection<RouterAddress> paddr = pinfo.getAddresses();
        for (RouterAddress pa : paddr) {
            byte[] pib = pa.getIP();
            if (pib == null) continue;
            add(maskedIPKey(pib, mask));
            // Routers with a common port may be run
            // by a single entity with a common configuration
            int port = pa.getPort();
            if (port > 0)
                add("p" + port);
        }
        String family = pinfo.getOption("family");
        if (family != null) {
            // TODO should KNDF put a family-verified indicator in the RI,
            // after checking the sig, or does it matter?
            // What's the threat here of not avoiding a router
            // falsely claiming to be in the family?
            // Prefix with something so an IP can't be spoofed
            add('x' + family);
        }
    }

    /**
     * <p>Generate an arbitrary unique value for this ip/mask (mask = 1-4).
     * If IPv6, double the mask value.
     * <p>Format: a family-delimiting leading char, '.' for IPv4 or ':' for IPv6,
     * and the IPv6 form also doubles the matched byte count; then two
     * '0'-offset hex nibbles per matched byte — the fake hex range
     * <code>0123456789:;&lt;=&gt;?</code>. Equal keys mean "same masked subnet".
     * <p>Public as of 0.9.71+ so callers that build keys without building a set
     * share this format. A peer's fingerprints are compared against keys claimed
     * by other peers, so two different formats silently never match and the
     * diversity gate stops rejecting anything.
     *
     * @param ip an IPv4 (4-byte) or IPv6 (16-byte) address
     * @param mask 1-4, the number of leading bytes to match
     * @return the fingerprint key
     * @since 0.9.71+ public
     */
    public static String maskedIPKey(byte[] ip, int mask) {
        final char delim;
        if (ip.length == 16) {
            mask *= 2;
            delim = ':';
        } else {
            delim = '.';
        }
        final StringBuilder buf = new StringBuilder(1 + (mask*2));
        buf.append(delim);
        for (int i = 0; i < mask; i++) {
            // fake hex "0123456789:;<=>?"
            byte b = ip[i];
            buf.append((char) ('0' + ((b >> 4) & 0x0f)));
            buf.append((char) ('0' + (b & 0x0f)));
        }
        return buf.toString();
    }

    /**
     * <p>Does this contain any of the elements in b?
     *
     * @param b the set of elements to check
     * @return true if any element is contained
     */
    public boolean containsAny(Set<String> b) {
        if (isEmpty() || b.isEmpty())
            return false;
        for (String s : b) {
            if (contains(s))
                return true;
        }
        return false;
    }
}
