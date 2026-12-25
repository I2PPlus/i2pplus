package net.i2p.router.transport.udp;

import java.util.Arrays;

import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.router.RouterAddress;
import net.i2p.router.Router;
import net.i2p.router.transport.TransportImpl;
import net.i2p.util.OrderedProperties;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Unit tests for the pure, package-visible decision helpers extracted from
 * {@link InboundEstablishState2#gotRI}:
 * {@link InboundEstablishState2#selectSessionAddress}, {@link InboundEstablishState2#parseMTU}
 * and {@link InboundEstablishState2#storeFailureReason}. They are exercised without
 * any router context, mirroring the audit pattern used for the SSU2Payload helpers.
 */
public class GotRIDecisionTest {

    /**
     * <p>Test instance; each test builds one peer address or one published date and
     * reads back the decision the helper makes about it.
     */
    public GotRIDecisionTest() {
    }

    /**
     * <p>A peer's published address: the given transport style and host, port 12345,
     * and any extra options as name/value pairs.
     *
     * @param style the transport style, SSU2 or SSU
     * @param host the host string the peer published
     * @param kv extra options as alternating names and values
     * @return the address, with a five-minute expiry that no helper here reads
     */
    private static RouterAddress addr(String style, String host, String... kv) {
        OrderedProperties opts = new OrderedProperties();
        opts.setProperty(RouterAddress.PROP_HOST, host);
        opts.setProperty(RouterAddress.PROP_PORT, "12345");
        for (int i = 0; i < kv.length; i += 2) {
            opts.setProperty(kv[i], kv[i + 1]);
        }
        return new RouterAddress(style, opts, 5);
    }

    // ----- selectSessionAddress -----

    /**
     * <p>A single SSU2 address is used exactly as published, and a host name rather
     * than a literal IP is not by itself a reason to reject the peer.
     */
    @Test
    public void selectsSingleSsu2Address() {
        RouterAddress a = addr(UDPTransport.STYLE2, "example.com");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), false, ip4("9.9.9.9"));
        assertSame(a, sel.ra);
        assertNull(sel.mismatchMessage);
    }

    /**
     * <p>An SSU 1 address with no introducer key is still used when it is the only
     * one published - the skip below only applies to a peer that also offers
     * SSU2, and refusing the lone address would break the old peers outright.
     */
    @Test
    public void toleratesSingleSsu1Address() {
        RouterAddress a = addr(UDPTransport.STYLE, "5.6.7.8");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), false, ip4("9.9.9.9"));
        assertSame(a, sel.ra);
    }

    /**
     * <p>When a peer publishes both styles, the SSU 1 address without the "s"
     * introducer key is passed over in favour of the SSU2 one.
     */
    @Test
    public void skipsSsu1WithoutOptionWhenMultiple() {
        RouterAddress ssu1 = addr(UDPTransport.STYLE, "5.6.7.8");
        RouterAddress ssu2 = addr(UDPTransport.STYLE2, "5.6.7.9");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(ssu1, ssu2), false, ip4("9.9.9.9"));
        assertSame(ssu2, sel.ra);
    }

    /**
     * <p>An IPv6-only address cannot serve a session that arrived over IPv4, and
     * nothing qualifies rather than a wrong-family address being chosen.
     */
    @Test
    public void skipsWrongFamilyForIpv4() {
        RouterAddress ipv6only = addr(UDPTransport.STYLE2, "2001:db8:0:0:0:0:0:1");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(ipv6only), false, ip4("9.9.9.9"));
        assertNull(sel.ra);
    }

    /**
     * <p>The mirror case: an IPv4-only address cannot serve an IPv6 session.
     */
    @Test
    public void skipsWrongFamilyForIpv6() {
        RouterAddress ipv4only = addr(UDPTransport.STYLE2, "1.2.3.4");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(ipv4only), true, ip6("2001:db8:0:0:0:0:0:1"));
        assertNull(sel.ra);
    }

    /**
     * <p>The "caps" option is the peer's own claim about which families it serves and
     * outranks the shape of the host string, so an IPv4-looking host with the IPv6
     * capability is usable for an IPv6 session.
     */
    @Test
    public void capacityOptionOverridesFamilyCheck() {
        RouterAddress a = addr(UDPTransport.STYLE2, "1.2.3.4", UDPAddress.PROP_CAPACITY, TransportImpl.CAP_IPV6);
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), true, ip6("2001:db8:0:0:0:0:0:1"));
        assertSame(a, sel.ra);
    }

    /**
     * <p>An IPv6 session is served by an IPv6 host literal. The family test is a
     * choice between two branches, not a chain: an address that has already passed
     * the IPv6 test must not then be asked to look like an IPv4 host, or every
     * IPv6-only peer is refused with "no SSU2 address for the IPv6 family".
     * @since 0.9.72+
     */
    @Test
    public void selectsIpv6HostForIpv6Session() {
        RouterAddress a = addr(UDPTransport.STYLE2, "2001:db8:1:1:0:0:0:1");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), true, ip6("2001:db8:0:0:0:0:0:1"));
        assertSame(a, sel.ra);
    }

    /**
     * <p>The same with the peer's own caps option naming both families - the address
     * is chosen on the IPv6 test alone, and the IPv4 shape test never runs against
     * it.
     * @since 0.9.72+
     */
    @Test
    public void selectsIpv6HostWhenCapsCoverBothFamilies() {
        RouterAddress a = addr(UDPTransport.STYLE2, "2001:db8:1:1:0:0:0:1",
                               UDPAddress.PROP_CAPACITY, TransportImpl.CAP_IPV4_IPV6);
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), true, ip6("2001:db8:0:0:0:0:0:1"));
        assertSame(a, sel.ra);
    }

    /**
     * <p>An IPv6 host with no IPv6 capability and an IPv4-only session is still
     * refused - the fix above must not let the IPv6 branch accept the wrong family.
     * @since 0.9.72+
     */
    @Test
    public void stillRefusesIpv6HostForIpv4Session() {
        RouterAddress a = addr(UDPTransport.STYLE2, "2001:db8:1:1:0:0:0:1",
                               UDPAddress.PROP_CAPACITY, TransportImpl.CAP_IPV6);
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), false, ip4("9.9.9.9"));
        assertNull(sel.ra);
    }

    /**
     * <p>The address equal to the source the packet arrived on is the peer's own
     * local address, so it is skipped without a complaint, and the next one is
     * chosen and marked as a mismatch.
     */
    @Test
    public void skipsSelfIpv4() {
        RouterAddress self = addr(UDPTransport.STYLE2, "1.2.3.4");
        RouterAddress other = addr(UDPTransport.STYLE2, "5.6.7.8");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(self, other), false, ip4("1.2.3.4"));
        assertSame(other, sel.ra);
        assertNotNull(sel.mismatchMessage);
    }

    /**
     * <p>An address whose IP differs from the source the packet arrived on is
     * selected anyway - the caller bans and rejects - and the message names both
     * endpoints so the reader can see which side the peer published.
     */
    @Test
    public void flagsIpv4Mismatch() {
        RouterAddress a = addr(UDPTransport.STYLE2, "5.6.7.8");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), false, ip4("1.2.3.4"));
        assertSame(a, sel.ra);
        assertNotNull(sel.mismatchMessage);
        // both endpoints are named, so the message stands on its own - the
        // RouterInfo used to be appended after it, a dump of every address,
        // transport and option the peer published, on a path a peer chooses to
        // take us down
        assertTrue(sel.mismatchMessage, sel.mismatchMessage.contains("advertises 5.6.7.8:"));
        assertTrue(sel.mismatchMessage, sel.mismatchMessage.contains("arrived from 1.2.3.4"));
        assertFalse(sel.mismatchMessage, sel.mismatchMessage.endsWith(": "));
    }

    /**
     * <p>A Yggdrasil address (0200::/7) is not reachable through the public internet
     * the way SSU addresses are, so it is passed over even when it is published
     * with both capabilities.
     */
    @Test
    public void skipsYggdrasilAddress() {
        RouterAddress ygg = addr(UDPTransport.STYLE2, "0200:0:0:0:0:0:0:1", UDPAddress.PROP_CAPACITY, bothCaps());
        RouterAddress other = addr(UDPTransport.STYLE2, "2001:db8:0:1:0:0:0:9", UDPAddress.PROP_CAPACITY, bothCaps());
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(ygg, other), true, ip6("2001:db8:0:0:0:0:0:9"));
        assertSame(other, sel.ra);
    }

    /**
     * <p>An IPv6 address sharing the source's /64 is on the peer's own network and
     * not a reachable endpoint, so it is skipped without a mismatch.
     */
    @Test
    public void skipsIpv6SelfPrefix() {
        RouterAddress self = addr(UDPTransport.STYLE2, "2001:db8:0:0:0:0:0:1", UDPAddress.PROP_CAPACITY, bothCaps());
        RouterAddress other = addr(UDPTransport.STYLE2, "2001:db8:0:1:0:0:0:2", UDPAddress.PROP_CAPACITY, bothCaps());
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(self, other), true, ip6("2001:db8:0:0:0:0:0:1"));
        assertSame(other, sel.ra);
    }

    /**
     * <p>The IPv6 mismatch is decided the same way as the IPv4 one: the address is
     * kept and the caller bans, because a peer publishing an address it did not
     * connect from is spoofing its own RouterInfo.
     */
    @Test
    public void flagsIpv6Mismatch() {
        RouterAddress a = addr(UDPTransport.STYLE2, "2001:db8:0:1:0:0:0:9", UDPAddress.PROP_CAPACITY, bothCaps());
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), true, ip6("2001:db8:0:0:0:0:0:5"));
        assertSame(a, sel.ra);
        assertNotNull(sel.mismatchMessage);
    }

    /**
     * <p>A host that is neither a literal nor carries a family capability matches
     * neither family, so no address qualifies and the handshake is refused with no
     * mismatch to report.
     */
    @Test
    public void noAddressQualifies() {
        RouterAddress a = addr(UDPTransport.STYLE2, "hostname");
        InboundEstablishState2.AddressSelection sel =
            InboundEstablishState2.selectSessionAddress(Arrays.asList(a), true, ip6("2001:db8:0:0:0:0:0:1"));
        assertNull(sel.ra);
        assertNull(sel.mismatchMessage);
    }

    // ----- parseMTU -----

    /**
     * <p>An SSU2 address with no "mtu" option gets the SSU2 default rather than a
     * rejection.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuDefaultsSsu2() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4");
        assertEquals(PeerState2.DEFAULT_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>An SSU 1 IPv6 address with no "mtu" option gets the SSU2 default. The
     * style of the address does not change the session: the handshake, the packets
     * and therefore the range are SSU2 either way.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuDefaultsSsu1Ipv6() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE, "2001:db8:0:0:0:0:0:1");
        assertEquals(PeerState2.DEFAULT_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>The same default for an SSU 1 IPv4 address - the range is not per family
     * either.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuDefaultsSsu1Ipv4() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE, "1.2.3.4");
        assertEquals(PeerState2.DEFAULT_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>An "mtu" option that is not a number is ignored rather than rejected - a
     * peer's malformed option is not a reason to drop an otherwise good session.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuUnparsableFallsBackToDefault() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", UDPAddress.PROP_MTU, "xyz");
        assertEquals(PeerState2.DEFAULT_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>A negative "mtu" is the "unspecified" marker, not a claim that the peer's
     * frames are smaller than our floor, so it takes the default rather than being
     * rejected. The rejection ran before the RouterInfo was stored, so every peer
     * publishing mtu=-1 was refused a session and never learned about at all - 34
     * distinct ones in one afternoon's live logs.
     *
     * @throws Exception on an MTU the helper should have accepted
     * @since 0.9.72+
     */
    @Test
    public void mtuNegativeFallsBackToDefaultSsu2() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", UDPAddress.PROP_MTU, "-1");
        assertEquals(PeerState2.DEFAULT_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>The same reading for an SSU 1 address on an IPv6 session - the style does
     * not change what a negative "mtu" means, and both styles now take the same
     * default.
     *
     * @throws Exception on an MTU the helper should have accepted
     * @since 0.9.72+
     */
    @Test
    public void mtuNegativeFallsBackToDefaultSsu1Ipv6() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE, "2001:db8:0:0:0:0:0:1", UDPAddress.PROP_MTU, "-1");
        assertEquals(PeerState2.DEFAULT_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>A large negative is unspecified too, not "far below the floor": the sign is
     * what makes it a marker, not the magnitude. A small positive value stays a
     * rejection, pinned by {@link #mtuValueRejectedBelowMin}.
     *
     * @throws Exception on an MTU the helper should have accepted
     * @since 0.9.72+
     */
    @Test
    public void mtuLargeNegativeFallsBackToDefault() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", UDPAddress.PROP_MTU, "-100000");
        assertEquals(PeerState2.DEFAULT_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>I2P 1.9.0 published 1276 for SSU 1, below our floor, and those peers are
     * still reachable, so the value is mapped to MIN_MTU instead of rejecting
     * them.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuWorkaround1890Ssu1() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE, "1.2.3.4", UDPAddress.PROP_MTU, "1276");
        assertEquals(PeerState2.MIN_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>The 1276 workaround is scoped to SSU 1 - an SSU2 address declaring it is
     * too small for SSU2 and is rejected.
     */
    @Test
    public void mtuWorkaroundNotAppliedToSsu2() {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", UDPAddress.PROP_MTU, "1276");
        assertDataFormatException("MTU too small", ra);
    }

    /**
     * <p>An SSU2 "mtu" above the maximum is clamped to it rather than rejected, so a
     * peer that overstates its MTU still gets a session at ours.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuValueClampsAtMaxSsu2() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", UDPAddress.PROP_MTU, "2000");
        assertEquals(PeerState2.MAX_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>An SSU2 "mtu" inside the range is used exactly as declared.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuValueKeptSsu2() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", UDPAddress.PROP_MTU, "1400");
        assertEquals(1400, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>An SSU2 "mtu" below the floor is the one case that is rejected rather than
     * clamped, with the options reason, because the session could not carry the
     * peer's own frames.
     */
    @Test
    public void mtuValueRejectedBelowMin() {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", UDPAddress.PROP_MTU, "1000");
        assertRIException(SSU2Util.REASON_OPTIONS, "MTU too small", ra);
    }

    /**
     * <p>An SSU 1 IPv4 address keeps a declared MTU that SSU v1 would have raised.
     * 1,290 is above the SSU2 floor, and the session runs SSU2 whatever the address
     * style, so the v1 floor of 1,292 no longer applies to it.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuValueKeptAboveSsu2FloorForSsu1Ipv4() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE, "1.2.3.4", UDPAddress.PROP_MTU, "1290");
        assertEquals(1290, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>An SSU 1 IPv4 address is capped at the SSU2 ceiling, not the v1 one.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuValueClampsAtMaxSsu1Ipv4() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE, "1.2.3.4", UDPAddress.PROP_MTU, "3000");
        assertEquals(PeerState2.MAX_MTU, InboundEstablishState2.parseMTU(ra));
    }

    /**
     * <p>An SSU 1 IPv6 address is bounded by the SSU2 range at both ends, and a
     * value inside it is kept as declared - the same bounds an SSU2 address of the
     * same family gets.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuValueBoundsSsu1Ipv6() throws Exception {
        RouterAddress a = addr(UDPTransport.STYLE, "2001:db8:0:0:0:0:0:1", UDPAddress.PROP_MTU, "1500");
        assertEquals(PeerState2.MAX_MTU, InboundEstablishState2.parseMTU(a));
        RouterAddress b = addr(UDPTransport.STYLE, "2001:db8:0:0:0:0:0:1", UDPAddress.PROP_MTU, "1280");
        assertEquals(PeerState2.MIN_MTU, InboundEstablishState2.parseMTU(b));
        RouterAddress c = addr(UDPTransport.STYLE, "2001:db8:0:0:0:0:0:1", UDPAddress.PROP_MTU, "1380");
        assertEquals(1380, InboundEstablishState2.parseMTU(c));
    }

    /**
     * <p>An SSU 1 IPv4 address is bounded by the same range as an SSU 1 IPv6 one,
     * and as an SSU2 address of either family.
     *
     * @throws Exception on an MTU the helper should have accepted
     */
    @Test
    public void mtuValueBoundsSsu1Ipv4() throws Exception {
        RouterAddress a = addr(UDPTransport.STYLE, "1.2.3.4", UDPAddress.PROP_MTU, "1280");
        assertEquals(PeerState2.MIN_MTU, InboundEstablishState2.parseMTU(a));
        RouterAddress b = addr(UDPTransport.STYLE, "1.2.3.4", UDPAddress.PROP_MTU, "1500");
        assertEquals(PeerState2.MAX_MTU, InboundEstablishState2.parseMTU(b));
    }

    /**
     * <p>An SSU 1 address declaring a frame size below the SSU2 floor is refused
     * like an SSU2 address is - the session it is offering could not run at that
     * size either way.
     */
    @Test
    public void mtuValueRejectedBelowMinForSsu1() {
        RouterAddress ra = addr(UDPTransport.STYLE, "1.2.3.4", UDPAddress.PROP_MTU, "1000");
        assertRIException(SSU2Util.REASON_OPTIONS, "MTU too small", ra);
    }

    // ----- storeFailureReason -----

    /**
     * <p>A RouterInfo published further ahead of our clock than the future window is
     * a clock problem, and the peer is answered with the skew reason.
     */
    @Test
    public void skewForFutureDatedRi() {
        long now = 1_000_000_000_000L;
        assertEquals(SSU2Util.REASON_SKEW, InboundEstablishState2.storeFailureReason(now, now + 2*60*1000L + 1L));
    }

    /**
     * <p>Exactly at the future window edge is still inside the window - the
     * comparison is strict, so an edge case is not charged to the peer's clock.
     */
    @Test
    public void skewAtFutureWindowEdgeIsNotSkew() {
        long now = 1_000_000_000_000L;
        assertEquals(SSU2Util.REASON_MSG3, InboundEstablishState2.storeFailureReason(now, now + 2*60*1000L));
    }

    /**
     * <p>A RouterInfo older than the past window is expired, and that is reported as
     * skew too: either our clock or theirs is wrong, and either way the record is
     * not usable.
     */
    @Test
    public void skewForExpiredRi() {
        long now = 1_000_000_000_000L;
        assertEquals(SSU2Util.REASON_SKEW, InboundEstablishState2.storeFailureReason(now, now - 60*60*1000L - 1L));
    }

    /**
     * <p>Exactly at the past window edge is still inside it, by the same strict
     * comparison.
     */
    @Test
    public void skewAtPastWindowEdgeIsNotSkew() {
        long now = 1_000_000_000_000L;
        assertEquals(SSU2Util.REASON_MSG3, InboundEstablishState2.storeFailureReason(now, now - 60*60*1000L));
    }

    /**
     * <p>A RouterInfo inside both windows failed to store for some other reason, so
     * the generic message reason is returned rather than blaming a clock.
     */
    @Test
    public void msg3ForRecentRi() {
        long now = 1_000_000_000_000L;
        assertEquals(SSU2Util.REASON_MSG3, InboundEstablishState2.storeFailureReason(now, now));
        assertEquals(SSU2Util.REASON_MSG3, InboundEstablishState2.storeFailureReason(now, now - 30*60*1000L));
    }

    // ----- parseSessionKeys -----

    /**
     * <p>An "i" key that decodes to the right length and an "s" equal to the key we
     * sent in the retry are accepted, and the peer's introducer key is returned
     * for the handshake.
     *
     * @throws Exception on a key pair the helper should have accepted
     */
    @Test
    public void parsesMatchingSessionKeys() throws Exception {
        byte[] pub = new byte[SSU2Util.KEY_LEN];
        byte[] ik = new byte[SSU2Util.KEY_LEN];
        Arrays.fill(pub, (byte) 0x5a);
        Arrays.fill(ik, (byte) 0x3c);
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", "i", Base64.encode(ik), "s", Base64.encode(pub));
        assertArrayEquals(ik, InboundEstablishState2.parseSessionKeys(ra, pub));
    }

    /**
     * <p>A missing "i" is refused by name, so the reader learns which half of the
     * pair the peer left out.
     *
     * @throws Exception on a key pair the helper should have refused
     */
    @Test
    public void sessionKeysMissingIKey() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", "s", Base64.encode(new byte[SSU2Util.KEY_LEN]));
        assertDataFormatMessage("No SSU2 IKey", ra, null);
    }

    /**
     * <p>An "i" that is not Base64 at all is refused.
     *
     * @throws Exception on a key pair the helper should have refused
     */
    @Test
    public void sessionKeysBadIKey() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", "i", "%%%", "s", Base64.encode(new byte[SSU2Util.KEY_LEN]));
        assertDataFormatMessage("BAD SSU2 IKey", ra, null);
    }

    /**
     * <p>An "i" that decodes to the wrong number of bytes is refused - the key length
     * is fixed by the suite, not negotiated.
     *
     * @throws Exception on a key pair the helper should have refused
     */
    @Test
    public void sessionKeysWrongIKeyLength() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", "i", Base64.encode(new byte[16]), "s", Base64.encode(new byte[SSU2Util.KEY_LEN]));
        assertDataFormatMessage("BAD SSU2 IKey length", ra, null);
    }

    /**
     * <p>A missing "s" is refused by name.
     *
     * @throws Exception on a key pair the helper should have refused
     */
    @Test
    public void sessionKeysMissingS() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", "i", Base64.encode(new byte[SSU2Util.KEY_LEN]));
        assertDataFormatMessage("No SSU2 S", ra, null);
    }

    /**
     * <p>An "s" that is not Base64 at all is refused.
     *
     * @throws Exception on a key pair the helper should have refused
     */
    @Test
    public void sessionKeysBadS() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", "i", Base64.encode(new byte[SSU2Util.KEY_LEN]), "s", "%%%");
        assertDataFormatMessage("BAD SSU2 S", ra, null);
    }

    /**
     * <p>An "s" that decodes to the wrong number of bytes is refused.
     *
     * @throws Exception on a key pair the helper should have refused
     */
    @Test
    public void sessionKeysWrongSLength() throws Exception {
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", "i", Base64.encode(new byte[SSU2Util.KEY_LEN]), "s", Base64.encode(new byte[16]));
        assertDataFormatMessage("BAD SSU2 S length", ra, null);
    }

    /**
     * <p>An "s" that is not the key we sent in the retry belongs to a different
     * session, so the RouterInfo is refused even though it is well formed.
     *
     * @throws Exception on a key pair the helper should have refused
     */
    @Test
    public void sessionKeysMismatchSRejected() throws Exception {
        byte[] pub = new byte[SSU2Util.KEY_LEN];
        byte[] wrong = new byte[SSU2Util.KEY_LEN];
        Arrays.fill(pub, (byte) 0x5a);
        Arrays.fill(wrong, (byte) 0x5b);
        RouterAddress ra = addr(UDPTransport.STYLE2, "1.2.3.4", "i", Base64.encode(new byte[SSU2Util.KEY_LEN]), "s", Base64.encode(wrong));
        assertDataFormatMessage("S mismatch in RouterInfo", ra, pub);
    }

    // ----- decideIntroduction -----

    /**
     * <p>While our own sent port is a temporary one we cannot be introduced to, so
     * the deferred relay request is dropped.
     */
    @Test
    public void introBlockedOnTemporarySentPort() {
        assertEquals(InboundEstablishState2.INTRO_BLOCKED,
                     InboundEstablishState2.decideIntroduction("0.9.71", null, false, true, false));
    }

    /**
     * <p>A transport that cannot introduce on the peer's address family drops the
     * request whatever else is true.
     */
    @Test
    public void introBlockedWhenCannotIntroduce() {
        assertEquals(InboundEstablishState2.INTRO_BLOCKED,
                     InboundEstablishState2.decideIntroduction("0.9.71", null, true, false, false));
    }

    /**
     * <p>A peer older than the first version that fixed relaying is not relayed to,
     * and the version reason says why.
     */
    @Test
    public void introBlockedOnOldPeerVersion() {
        assertEquals(InboundEstablishState2.INTRO_VERSION,
                     InboundEstablishState2.decideIntroduction("0.9.56", null, true, true, false));
    }

    /**
     * <p>The boundary version itself is relayed to - the cut is below it, not at it.
     */
    @Test
    public void introKeptAtVersionBoundary() {
        assertEquals(InboundEstablishState2.INTRO_KEEP,
                     InboundEstablishState2.decideIntroduction("0.9.57", null, true, true, false));
    }

    /**
     * <p>A peer that already advertises itself reachable does not need us as its
     * introducer, so it is relayed to only on the pre-rolled one-in-four draw, and
     * a losing draw drops the request.
     */
    @Test
    public void introOpportunisticWhenReachableAndNotRandomlyKept() {
        assertEquals(InboundEstablishState2.INTRO_OPPORTUNISTIC,
                     InboundEstablishState2.decideIntroduction("0.9.71", String.valueOf(Router.CAPABILITY_REACHABLE), true, true, false));
    }

    /**
     * <p>The winning draw keeps the request for a reachable peer, so a quarter of
     * them are introduced anyway and a peer that is only momentarily unaware of
     * its reachability still gets help.
     */
    @Test
    public void introKeptWhenReachableAndRandomlyKept() {
        assertEquals(InboundEstablishState2.INTRO_KEEP,
                     InboundEstablishState2.decideIntroduction("0.9.71", String.valueOf(Router.CAPABILITY_REACHABLE), true, true, true));
    }

    /**
     * <p>A peer that does not claim reachability is introduced unconditionally - it
     * needs the introducer.
     */
    @Test
    public void introKeptWhenCapsUnreachable() {
        assertEquals(InboundEstablishState2.INTRO_KEEP,
                     InboundEstablishState2.decideIntroduction("0.9.71", "", true, true, false));
    }

    /**
     * <p>No capabilities at all are read as not reachable, so the request is kept
     * rather than dropped on an assumption.
     */
    @Test
    public void introKeptWhenCapsNull() {
        assertEquals(InboundEstablishState2.INTRO_KEEP,
                     InboundEstablishState2.decideIntroduction("0.9.71", null, true, true, false));
    }

    // ----- helpers -----

    /** <p>The capabilities option claiming both address families at once. */
    private static String bothCaps() {
        return TransportImpl.CAP_IPV4 + "," + TransportImpl.CAP_IPV6;
    }

    /**
     * <p>The four bytes of an IPv4 literal, for the source address a session is
     * said to have arrived from.
     *
     * @param host the dotted-quad literal
     * @return the four address bytes
     */
    private static byte[] ip4(String host) {
        return parse(host);
    }

    /**
     * <p>The sixteen bytes of an IPv6 literal.
     *
     * @param host the colon-hex literal
     * @return the sixteen address bytes
     */
    private static byte[] ip6(String host) {
        return parse(host);
    }

    /**
     * <p>Parses a test address literal, failing with the literal's text if it is
     * malformed - a typo in a fixture would otherwise read as a decision the
     * helper got wrong.
     *
     * @param host the address literal
     * @return the address bytes, never null
     */
    private static byte[] parse(String host) {
        byte[] rv = net.i2p.util.Addresses.getIPOnly(host);
        assertNotNull("unparseable test IP " + host, rv);
        return rv;
    }

    /**
     * <p>Resolves the MTU of an address expected to be rejected outright, checking
     * both the SessionCreated reason code and the words the peer is told.
     *
     * @param reason the reason code the rejection must carry
     * @param msgPart a fragment the rejection message must contain
     * @param ra the address to resolve
     */
    private static void assertRIException(int reason, String msgPart, RouterAddress ra) {
        try {
            InboundEstablishState2.parseMTU(ra);
            fail("expected RIException, got none");
        } catch (InboundEstablishState2.RIException e) {
            assertEquals(reason, e.getReason());
            assertTrue(e.getMessage().contains(msgPart));
        } catch (DataFormatException e) {
            fail("expected RIException but got " + e);
        }
    }

    /**
     * <p>Resolves the MTU of an address expected to fail with a message rather than
     * a rejection the peer is answered for.
     *
     * @param msgPart a fragment the message must contain
     * @param ra the address to resolve
     */
    private static void assertDataFormatException(String msgPart, RouterAddress ra) {
        try {
            InboundEstablishState2.parseMTU(ra);
            fail("expected DataFormatException, got none");
        } catch (DataFormatException e) {
            assertTrue(e.getMessage().contains(msgPart));
        }
    }

    /**
     * <p>Parses the session keys of an address expected to fail, with the message
     * fragment that names which half of the pair was wrong.
     *
     * @param msgPart a fragment the message must contain
     * @param ra the address holding the "i" and "s" options
     * @param publicKey the key we sent in the retry, or null
     * @throws Exception on a key the fixture itself cannot build
     */
    private static void assertDataFormatMessage(String msgPart, RouterAddress ra, byte[] publicKey) throws Exception {
        try {
            InboundEstablishState2.parseSessionKeys(ra, publicKey);
            fail("expected DataFormatException, got none");
        } catch (DataFormatException e) {
            assertTrue(e.getMessage().contains(msgPart));
        }
    }
}
