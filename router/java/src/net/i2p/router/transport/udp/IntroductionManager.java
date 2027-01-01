package net.i2p.router.transport.udp;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.TransportUtil;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.VersionComparator;
import java.io.Serializable;

/**
 * <p>Keep track of inbound and outbound introductions.
 * See http://i2p-projekt.i2p/spec/ssu2 for documentation.
 */
class IntroductionManager {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the SSU introductions. */
    private final Log _log;
    /** <p>The SSU transport we serve. */
    private final UDPTransport _transport;
    /** <p>Builder for the SSU2 packets. */
    private final PacketBuilder2 _builder2;
    /** <p>Map of relay tag to Charlie PeerState that should receive the introduction (we are Bob). */
    private final Map<Long, PeerState> _outbound;
    /** <p>Map of relay tag to Bob PeerState who have given us introduction tags (we are Charlie). */
    private final Map<Long, PeerState> _inbound;
    /** <p>Map of relay nonce to the request Alice sent, so her reply finds her. */
    private final ConcurrentHashMap<Long, RelayTag> _nonceToAlice;
    /** <p>Hole punch nonces recently sent. */
    private final Set<Long> _recentHolePunches;
    /** <p>When the hole punch set was last cleaned. */
    private long _lastHolePunchClean;
    /**
     * <p>Relay nonces recently handled, for dropping a retransmitted relay request
     * or response. Lock-free, so an introduction does not serialise behind every
     * other one on a shared map monitor.
     */
    private final RecentRelays _recentRelaysAsBob;

    /**
     * <p>Limit since we ping to keep the conn open.
     * @since 0.8.11
     */
    private static final int MAX_INBOUND = 100;

    /**
     * <p>This is enforced in {@link EstablishmentManager}.
     * @since 0.8.11
     */
    public static final int MAX_OUTBOUND = 200;

    /** <p>Time an introducer stays valid. */
    private static final long INTRODUCER_EXPIRATION = 80*60*1000L;
    /** <p>First version supporting IPv6 introducers. */
    private static final String MIN_IPV6_INTRODUCER_VERSION = "0.9.50";
    /** <p>Maximum clock skew accepted in an introduction. */
    private static final long MAX_SKEW = 2*60*1000L;
    /** <p>Interval between hole punch cleanups. */
    private static final long PUNCH_CLEAN_TIME = 5*1000L;
    /** <p>Hole punches remembered at once. */
    private static final int MAX_PUNCHES = 20;

    /**
     * <p>Relay requests accepted and still waiting for the reply from Charlie.
     * The nonce is Alice's to choose, so one live peer asking repeatedly is
     * bounded by this rather than by how many peers we have; a relay that works
     * is answered in a fraction of a second and the entry goes then.
     *
     * @since 0.9.72+
     */
    private static final int MAX_RELAY_TAGS = 200;

    /**
     * <p>How long an accepted relay request is kept for a reply that never came.
     * A peer staying connected says nothing about the relay it asked for, so the
     * age, not the peer, is what bounds the entry.
     *
     * @since 0.9.72+
     */
    private static final long RELAY_TAG_EXPIRATION = 60*1000L;

    /**
     * <p>Creates the introduction manager.
     *
     * @param ctx the router context
     * @param transport the UDP transport it serves
     */
    public IntroductionManager(RouterContext ctx, UDPTransport transport) {
        _context = ctx;
        _log = ctx.logManager().getLog(IntroductionManager.class);
        _transport = transport;
        _builder2 = transport.getBuilder2();
        _outbound = new ConcurrentHashMap<>(MAX_OUTBOUND);
        _inbound = new ConcurrentHashMap<>(MAX_INBOUND);
        _recentHolePunches = new HashSet<>(16);
        _nonceToAlice = new ConcurrentHashMap<>(MAX_INBOUND);
        _recentRelaysAsBob = new RecentRelays();
        ctx.statManager().createRateStat("udp.relayBadIP", "Received IP or port was bad", "Transport [UDP]", UDPTransport.RATES);
    }

    /**
     * <p>Clear all introduction mappings.
     */
    public void reset() {
        _inbound.clear();
        _outbound.clear();
    }

    /**
     * <p>Register the peer's relay tags.
     *
     * @param peer the peer whose tags are being registered
     */
    public void add(PeerState peer) {
        if (peer == null) return;
        // let's not use an introducer on a privileged port, sounds like trouble
        if (!TransportUtil.isValidPort(peer.getRemotePort()))
            return;
        long id = peer.getWeRelayToThemAs();
        // MAX_OUTBOUND is only a yes/no volunteering gate elsewhere, so this is
        // the only place the map of tags we relay out is bounded at all
        if (id > 0 && _outbound.size() < MAX_OUTBOUND)
            _outbound.put(Long.valueOf(id), peer);
        long id2 = peer.getTheyRelayToUsAs();
        if (id2 > 0 && _inbound.size() < MAX_INBOUND) {
            _inbound.put(Long.valueOf(id2), peer);
        }
    }

    /**
     * <p>Unregister the peer's relay tags.
     *
     * @param peer the peer whose tags are being dropped
     */
    public void remove(PeerState peer) {
        if (peer == null) return;
        long id = peer.getWeRelayToThemAs();
        if (id > 0)
            _outbound.remove(Long.valueOf(id));
        long id2 = peer.getTheyRelayToUsAs();
        if (id2 > 0) {
            _inbound.remove(Long.valueOf(id2));
        }
    }

    /**
     * <p>Is this inbound tag currently valid,
     * i.e. is the peer still connected?
     *
     * @param tag the relay tag to look up
     * @return whether inbound tag valid
     * @since 0.9.50
     */
    public boolean isInboundTagValid(long tag) {
        return _inbound.containsKey(Long.valueOf(tag));
    }

    /**
     * <p>Grab a bunch of peers who are willing to be introducers for us that
     * are locally known (duh) and have published their own SSU address (duh^2).
     * The picked peers have their info tacked on to the ssuOptions parameter for
     * use in the SSU RouterAddress.
     * <p>
     * Try to use "good" peers (i.e. reachable, active)
     * <p>
     * Also, ping all idle peers that were introducers in the last 2 hours,
     * to keep the connection up, since the netDb can have quite stale information,
     * and we want to keep our introducers valid.
     *
     * @param current current router address, may be null
     * @param ipv6 what type is the current address we need introducers for?
     * @param ssuOptions out parameter, options are added
     * @param howMany the most introducers to return
     * @return number of introducers added
     */
    public int pickInbound(RouterAddress current, boolean ipv6, Properties ssuOptions, int howMany) {
        if (_log.shouldDebug())
            _log.debug("Picking inbound out of " + _inbound.size());
        if (_inbound.isEmpty()) return 0;
        List<PeerState> peers = new ArrayList<>(_inbound.values());
        int sz = peers.size();
        Collections.sort(peers, new PeerStateComparator());
        int found = 0;
        long now = _context.clock().now();
        long inactivityCutoff = now - (UDPTransport.EXPIRE_TIMEOUT / 2);    // 15 min
        // if not too many to choose from, be less picky
        if (sz <= howMany + 2)
            inactivityCutoff -= UDPTransport.EXPIRE_TIMEOUT / 4;
        List<Introducer> introducers = new ArrayList<>(howMany);
        String exp = Long.toString((now + INTRODUCER_EXPIRATION) / 1000);

        // reuse old ones if ok
        if (current != null) {
            UDPAddress ua = new UDPAddress(current);
            for (int i = 0; i < ua.getIntroducerCount() && found < howMany; i++) {
                long lexp = ua.getIntroducerExpiration(i);
                if (lexp > 0 && lexp < now + UDPTransport.INTRODUCER_EXPIRATION_MARGIN)
                    continue;
                long tag = ua.getIntroducerTag(i);
                // The tag alone is not enough - the peer behind it must still be
                // connected, of the family being published, and really be the
                // introducer the tag was issued to.
                PeerState peer = _inbound.get(Long.valueOf(tag));
                if (peer == null || peer.isIPv6() != ipv6 ||
                    !peer.getRemotePeer().equals(ua.getIntroducerHash(i)))
                    continue;
                // Reusing a published introducer renews its keepalive window, so the
                // peer is not expired out from under the introduction we publish.
                peer.setIntroducerTime();
                String sexp = Long.toString(ua.getIntroducerExpiration(i) / 1000);
                Introducer intro = new Introducer(ua.getIntroducerHash(i), tag, sexp);
                if (_log.shouldInfo())
                    _log.info("Reusing introducer: " + ua.getIntroducerHash(i));
                introducers.add(intro);
                found++;
            }
        }

        outerloop:
        for (int i = 0; i < sz && found < howMany; i++) {
            PeerState cur = peers.get(i);
            if (cur.isIPv6() != ipv6)
                continue;
            Hash hash = cur.getRemotePeer();
            // dup check of reused SSU2 introducers
            String b64 = hash.toBase64();
            for (Introducer intro : introducers) {
                if (b64.equals(intro.shash))
                    continue outerloop;
            }
            RouterInfo ri = _context.netDb().lookupRouterInfoLocally(hash);
            if (ri == null) {
                if (_log.shouldInfo())
                    _log.info("No local RouterInfo for selected peer -> Requesting it" +
                        " * Router: [" + hash.toShortBase64() + ']');
                // ask him for it so we have it for next time
                DatabaseLookupMessage dlm = new DatabaseLookupMessage(_context);
                dlm.setSearchKey(hash);
                dlm.setSearchType(DatabaseLookupMessage.Type.RI);
                dlm.setMessageExpiration(now + 10*1000L);
                dlm.setFrom(_context.routerHash());
                _transport.send(dlm, cur);
                cur.setLastSendTime(now);
                continue;
            }
            // FIXME we can include all his addresses including IPv6 even if we don't support IPv6 (isValid() is false)
            // but requires RelayRequest support, see below
            List<RouterAddress> ras = _transport.getTargetAddresses(ri);
            if (ras.isEmpty()) {
                if (_log.shouldInfo())
                    _log.info("Selected peer has no SSU address [" + ri.getHash().toShortBase64() + ']');
                continue;
            }
            if ( /* _context.profileOrganizer().isFailing(cur.getRemotePeer()) || */
                _context.banlist().isBanlisted(hash) ||
                _transport.wasUnreachable(hash)) {
                if (_log.shouldInfo())
                    _log.info("Router is failing, blocklisted or was unreachable: " + cur);
                continue;
            }
            // Try to pick active peers,
            // but give it min of 20 minutes
            if (cur.getLastReceiveTime() < inactivityCutoff &&
                cur.getLastSendTime() < inactivityCutoff &&
                cur.getIntroducerTime() + (INTRODUCER_EXPIRATION / 4) < now) {
                if (_log.shouldLog(Log.INFO))
                    _log.info("Router has been idle too long: " + cur);
                continue;
            }
            int oldFound = found;
            for (RouterAddress ra : ras) {
                byte[] ip = ra.getIP();
                if (ip == null)
                    continue;
                // we must canonicalize IPv6 addresses
                String host = ip.length == 4 ? ra.getHost() : Addresses.toString(ip);
                if (host == null)
                    continue;
                int port = ra.getPort();
                if (!isValid(ip, port, true))
                    continue;
                // IPv6/IPv4 and vice versa allowed as of 0.9.50
                if (((!ipv6 && ip.length == 16) || (ipv6 && ip.length == 4)) &&
                    VersionComparator.comp(ri.getVersion(), MIN_IPV6_INTRODUCER_VERSION) < 0) {
                    if (_log.shouldInfo())
                        _log.info("Skipping a cross-family introducer -> The peer does not support it"
                                  + "\n* Peer: " + cur);
                    continue;
                }
                cur.setIntroducerTime();
                Introducer intro = new Introducer(hash, cur.getTheyRelayToUsAs(), exp);
                introducers.add(intro);
                found++;
                break;
            }
            if (oldFound != found && _log.shouldInfo())
                _log.info("Selecting introducer: " + cur);
        }

        // we sort them so a change in order only won't happen, and won't cause a republish
        Collections.sort(introducers);
        for (int i = 0; i < found; i++) {
            Introducer in = introducers.get(i);
            ssuOptions.setProperty(UDPAddress.PROP_INTRO_HASH_PREFIX + i, in.shash);
            ssuOptions.setProperty(UDPAddress.PROP_INTRO_TAG_PREFIX + i, in.stag);
            String sexp = in.sexp;
            // look for existing expiration in current published
            // and reuse if still recent enough, so deepEquals() won't fail in UDPT.rEA
            if (current != null) {
                for (int j = 0; j < UDPTransport.PUBLIC_RELAY_COUNT; j++) {
                    if (in.shash.equals(current.getOption(UDPAddress.PROP_INTRO_HASH_PREFIX + j)) &&
                        in.stag.equals(current.getOption(UDPAddress.PROP_INTRO_TAG_PREFIX + j))) {
                        // found old one
                        String oexp = current.getOption(UDPAddress.PROP_INTRO_EXP_PREFIX + j);
                        if (oexp != null) {
                            try {
                                long oex = Long.parseLong(oexp) * 1000;
                                if (oex > now + UDPTransport.INTRODUCER_EXPIRATION_MARGIN) {
                                    // still good, use old expiration time
                                    sexp = oexp;
                                }
                            } catch (NumberFormatException nfe) { /* ignored */ }
                        }
                        break;
                    }
                }
            }
            ssuOptions.setProperty(UDPAddress.PROP_INTRO_EXP_PREFIX + i, sexp);
        }

        // FIXME failsafe if found == 0, relax inactivityCutoff and try again?

        pingIntroducers();
        return found;
    }

    /**
     * <p>For picking introducers.
     * Lowest uptime first, to reduce idle timeout and disconnect,
     * and ensure variety.
     *
     * @since 0.9.55
     */
    private static class PeerStateComparator implements Comparator<PeerState>, Serializable {

        /** <p>Orders peers by how recently they were introduced. */
        private PeerStateComparator() {}
        public int compare(PeerState l, PeerState r) {
            long d = r.getKeyEstablishedTime() - l.getKeyEstablishedTime();
            if (d < 0)
                return -1;
            if (d > 0)
                return 1;
            return 0;
        }
    }

    /**
     * <p>So we can sort them.
     * @since 0.9.18
     */
    private static class Introducer implements Comparable<Introducer> {
        /** <p>Session tag of the introduction. */
        public final String stag;
        /** <p>Session key of the introduction. */
        public final String sexp;
        /** <p>Session hash of the introduction. */
        public final String shash;

        /**
         * <p>SSU 2.
         *
         * @param h the hash of the introducer router
         * @param tag the inbound introduction tag
         * @param exp the introduction expiration time in seconds since the epoch, as a string
         * @since 0.9.55
         */
        public Introducer(Hash h, long tag, String exp) {
            stag = String.valueOf(tag);
            sexp = exp;
            shash = h.toBase64();
        }

        @Override
        public int compareTo(Introducer i) {
            return stag.compareTo(i.stag);
        }

        @Override
        public boolean equals(Object o) {
            if (o == null) {
                return false;
            }
            if (!(o instanceof Introducer)) {
                return false;
            }

            Introducer i = (Introducer) o;
            return this.compareTo(i) == 0;
        }

        @Override
        public int hashCode() {
            return stag.hashCode();
        }
    }

    /**
     * <p>Was part of {@link #pickInbound}, moved out so we can call it more often.
     * @since 0.8.11
     */
    public void pingIntroducers() {
        // Try to keep the connection up for two hours after we made anybody an introducer
        long now = _context.clock().now();
        long pingCutoff = now - (105 * 60 * 1000L);
        long inactivityCutoff = now - (UDPTransport.MIN_EXPIRE_TIMEOUT / 2);
        for (Iterator<PeerState> iter = _inbound.values().iterator(); iter.hasNext(); ) {
            PeerState cur = iter.next();
            if (cur.getIntroducerTime() > pingCutoff &&
                cur.getLastSendOrPingTime() < inactivityCutoff) {
                if (_log.shouldDebug())
                    _log.debug("Pinging introducer: " + cur);
                cur.setLastPingTime(now);
                UDPPacket ping;
                try {
                    ping = _builder2.buildPing((PeerState2) cur);
                    _transport.send(ping);
                } catch (IOException ioe) {
                    iter.remove();
                }
            }
        }
    }

    /**
     * <p>Not as elaborate as pickInbound() above.
     * Just a quick check to see how many volunteers we know,
     * which the Transport uses to see if we need more.
     *
     * @param ipv6 what type of address are they introducing us for
     * @return number of peers that have volunteered to introduce us
     */
    int introducerCount(boolean ipv6) {
        int rv = 0;
        for (PeerState ps : _inbound.values()) {
            if (ps.isIPv6() == ipv6)
                rv++;
        }
        return rv;
    }

    /**
     * <p>Combined IPv4 and IPv6.
     *
     * @return number of peers we have volunteered to introduce
     * @since 0.9.3
     */
    int introducedCount() {
            return _outbound.size();
    }

    /**
     * <p>We are Bob and we got this from Alice.
     * Send Alice's RI and a RelayIntro to Charlie, or reject with a RelayResponse to Alice.
     * We should already have a session with Charlie and definitely with Alice.
     * <p>
     * SSU 2 only.
     *
     * @param alice the peer that asked us to relay
     * @param data the encrypted request, with the timestamp in the first 4 bytes
     * @since 0.9.55
     *
     */
    void receiveRelayRequest(PeerState2 alice, byte[] data) {
        long time = DataHelper.fromLong(data, 8, 4) * 1000;
        long now = _context.clock().now();
        alice.setLastReceiveTime(now);
        long skew = time - now;
        if (skew > MAX_SKEW || skew < 0 - MAX_SKEW) {
            if (_log.shouldInfo())
                _log.info("Relay request rejected -> Clock skew too large * Alice: [" + alice._shortHash +
                          "] * Skew: " + DataHelper.formatDuration(Math.abs(skew)));
            return;
        }
        int ver = data[12] & 0xff;
        if (ver != 2) {
            if (_log.shouldInfo())
                _log.info("Relay request rejected -> Unsupported relay version * Alice: [" + alice._shortHash +
                          "] * Version: " + ver);
            return;
        }
        long nonce = DataHelper.fromLong(data, 0, 4);
        long tag = DataHelper.fromLong(data, 4, 4);
        PeerState charlie = _outbound.get(Long.valueOf(tag));
        RouterInfo aliceRI = null;
        int rcode;
        if (charlie == null) {
            if (_log.shouldDebug())
                _log.debug("Relay request rejected -> Tag not found * Alice: [" + alice._shortHash + "] * Tag: " + tag);
            rcode = SSU2Util.RELAY_REJECT_BOB_NO_TAG;
        } else {
            if (_recentRelaysAsBob.testAndSet(nonce)) {
                // fairly common from i2pd
                if (_log.shouldInfo())
                    _log.info("Duplicate relay request -> Dropping it * Alice: [" + alice._shortHash +
                              "] * Nonce: " + nonce);
                return;
            }
            aliceRI = _context.netDb().lookupRouterInfoLocally(alice.getRemotePeer());
            if (aliceRI != null) {
                // validate signed data
                SigningPublicKey spk = aliceRI.getIdentity().getSigningPublicKey();
                if (SSU2Util.validateSig(_context, SSU2Util.RELAY_REQUEST_PROLOGUE,
                                         _context.routerHash(), charlie.getRemotePeer(), data, spk)) {
                    // save tag-to-alice mapping so we can forward the reply from charlie
                    Long lnonce = Long.valueOf(nonce);
                    if (tooManyRelayTags(_nonceToAlice.size())) {
                        if (_log.shouldInfo())
                            _log.info("Relay request rejected -> Too many relays in flight" +
                                      " * Alice: [" + alice._shortHash + "] * Tags: " + _nonceToAlice.size());
                        rcode = SSU2Util.RELAY_REJECT_BOB_LIMIT;
                    } else {
                        RelayTag old = _nonceToAlice.putIfAbsent(lnonce, new RelayTag(alice, now));
                        if (old != null && !old.isAlice(alice)) {
                            // dup tag
                            rcode = SSU2Util.RELAY_REJECT_BOB_UNSPEC;
                        } else {
                            rcode = SSU2Util.RELAY_ACCEPT;
                        }
                    }
                    // a tag whose reply never comes is dropped by cleanup()
                } else {
                    if (_log.shouldWarn())
                        _log.warn("Signature validation failed for relay request from Alice [" +
                                  aliceRI.getHash().toShortBase64() + ']');
                    rcode = SSU2Util.RELAY_REJECT_BOB_SIGFAIL;
                }
            } else {
                // we do not set a timer to wait for Alice's RI to come in.
                // we should have already had it.
                // Java I2P does not send her RI before the relay request.
                if (_log.shouldInfo())
                    _log.info("Alice's RouterInfo [" + alice._shortHash + "] not found for relay request");
                rcode = SSU2Util.RELAY_REJECT_BOB_UNKNOWN_ALICE;
            }
        }
        if (rcode == SSU2Util.RELAY_ACCEPT) {
            // RELAY_ACCEPT above is set only with a Charlie and Alice's RI in hand.
            // Send Alice RI and forward data in a Relay Intro to Charlie
            if (_log.shouldDebug())
                _log.debug("Relay request accepted -> Relaying with Charlie"
                      + "\n* Alice: [" + alice._shortHash + "] * Charlie: [" + charlie._shortHash + ']'
                      + " * Tag: " + tag + " * Nonce: " + nonce);

            // put alice hash in intro data
            byte[] idata = new byte[1 + Hash.HASH_LENGTH + data.length];
            System.arraycopy(alice.getRemotePeer().getData(), 0, idata, 1, Hash.HASH_LENGTH);
            System.arraycopy(data, 0, idata, 1 + Hash.HASH_LENGTH, data.length);

            // See if our RI will compress enough to fit in the relay intro packet,
            // as this makes everything go smoother and faster.
            // Overhead total is 185 IPv4, 217 IPv6
            int avail = charlie.getMTU() -
                        ((charlie.isIPv6() ? PacketBuilder2.MIN_IPV6_DATA_PACKET_OVERHEAD : PacketBuilder2.MIN_DATA_PACKET_OVERHEAD) +
                         SSU2Payload.BLOCK_HEADER_SIZE +     // relay intro block header
                         idata.length +                      // relay intro block payload
                         SSU2Payload.BLOCK_HEADER_SIZE +     // RI block header
                         2                                   // RI block flag/frag bytes
                        );
            byte[] info = aliceRI.toByteArray();
            byte[] gzipped = DataHelper.compress(info, 0, info.length, DataHelper.MAX_COMPRESSION);
            if (_log.shouldDebug()) {
                _log.debug("Alice RouterInfo: " + info.length + " bytes uncompressed, " + gzipped.length +
                           " compressed, charlie MTU " + charlie.getMTU() + ", available " + avail);
            }
            boolean gzip = gzipped.length < info.length;
            if (gzip) {info = gzipped;}

            try {
                if (info.length <= avail) {
                    SSU2Payload.RIBlock riblock = new SSU2Payload.RIBlock(info,  0, info.length, false, gzip, 0, 1);
                    UDPPacket packet = _builder2.buildRelayIntro(idata, riblock, (PeerState2) charlie);
                    _transport.send(packet);
                } else {
                    DatabaseStoreMessage dbsm = new DatabaseStoreMessage(_context);
                    dbsm.setEntry(aliceRI);
                    dbsm.setMessageExpiration(now + 10*1000L);
                    _transport.send(dbsm, charlie);
                    UDPPacket packet = _builder2.buildRelayIntro(idata, null, (PeerState2) charlie);
                    // delay because dbsm is queued, we want it to get there first
                    new DelaySend(packet, 40);
                }
                charlie.setLastSendTime(now);
                return;
            } catch (IOException ioe) {rcode = SSU2Util.RELAY_REJECT_BOB_UNSPEC;} // fall thru to send reject
        }

        try {
            // send rejection to Alice
            SigningPrivateKey spk = _context.keyManager().getSigningPrivateKey();
            data = SSU2Util.createRelayResponseData(_context, _context.routerHash(), rcode,
                                                    nonce, null, 0, spk, 0);
            if (data == null) {
                if (_log.shouldWarn()) {_log.warn("Signature failure");}
                return;
            }
            if (_log.shouldInfo()) {
                _log.info("Relay response sent as Bob -> " + SSU2Util.relayCodeLabel(rcode) +
                          " * Alice: [" + alice._shortHash + ']');
            }
            UDPPacket packet = _builder2.buildRelayResponse(data, alice);
            alice.setLastSendTime(now);
            _transport.send(packet);
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Processes a relay introduction message received from another peer.
     * <p>
     * This method is responsible for initiating a HolePunch to the specified
     * destination peer ('Alice') and preparing a RelayResponse to be sent back
     * to the originating peer ('Bob'). It is designed for use with the SSU 2 protocol.
     *
     * @param bob the PeerState2 instance representing the peer that sent the relay introduction message
     * @param alice the Hash object identifying the destination peer ('Alice') to which a HolePunch will be initiated
     * @param data the byte array containing the data payload of the relay introduction message
     * @since 0.9.55 Method introduced for handling relay introduction messages in SSU 2
     */
    void receiveRelayIntro(PeerState2 bob, Hash alice, byte[] data) {
        long key;
        int iplen = data[13] & 0xff;
        if (iplen == 6)
            key = DataHelper.fromLong(data, 16, 4);
        else if (iplen == 18)
            key = DataHelper.fromLong8(data, 16);
        else
            return;
        boolean tooMany = false;
        boolean already = false;
        long now = _context.clock().now();
        synchronized (_recentHolePunches) {
            if (now > _lastHolePunchClean + PUNCH_CLEAN_TIME) {
                _recentHolePunches.clear();
                _lastHolePunchClean = now;
            }
            // A fresh window is not a free pass - the repeat check and the cap
            // apply to it as well, or the first introduction after each clean
            // tick was added without either being evaluated
            tooMany = _recentHolePunches.size() >= MAX_PUNCHES;
            if (!tooMany)
                already = !_recentHolePunches.add(Long.valueOf(key));
        }
        if (tooMany) {
            if (_log.shouldLog(Log.WARN))
                _log.warn("Relay introduction rejected -> Too many hole punches"
                          + " * Bob: [" + bob._shortHash + "] * Alice: [" + alice.toShortBase64() + ']');
            sendRelayRejectLimit(bob, data);
            return;
        }
        if (already) {
            if (_log.shouldLog(Log.INFO))
                _log.info("Duplicate relay introduction -> Dropping it * Bob: [" + bob._shortHash +
                          "] * Alice: [" + alice.toShortBase64() + ']');
            sendRelayRejectLimit(bob, data);
            return;
        }
        if (!_transport.haveCapacity(95)) {
            if (_log.shouldLog(Log.INFO))
                _log.info("Relay introduction rejected -> Near connection limits"
                          + " * Bob: [" + bob._shortHash + "] * Alice: [" + alice.toShortBase64() + ']');
            sendRelayRejectLimit(bob, data);
            return;
        }
        receiveRelayIntro(bob, alice, data, 0);
    }

    /**
     * <p>Sends a relay reject when Bob is over the limit.
     *
     * @param bob Bob's peer state
     * @param data the relay request data
     */
    private void sendRelayRejectLimit(PeerState2 bob, byte[] data) {
        long nonce = DataHelper.fromLong(data, 0, 4);
        int rcode = SSU2Util.RELAY_REJECT_CHARLIE_LIMIT;
        SigningPrivateKey spk = _context.keyManager().getSigningPrivateKey();
        byte[] rdata = SSU2Util.createRelayResponseData(_context, bob.getRemotePeer(), rcode,
                                                        nonce, null, 0, spk, 0);
        if (rdata == null)
            return;
        try {
            UDPPacket packet = _builder2.buildRelayResponse(rdata, bob);
            if (_log.shouldInfo())
                _log.info("Sent relay limit response as Charlie -> " + SSU2Util.relayCodeLabel(rcode) +
                          " * Bob: [" + bob._shortHash + "] * Nonce: " + nonce);
            _transport.send(packet);
            bob.setLastSendTime(_context.clock().now());
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>We are Charlie and we got this from Bob.
     * Bob should have sent us the RI, but maybe it's in the block
     * after this, or maybe it's in a different packet.
     * Check for RI, if not found, return true to retry, unless retryCount is at the limit.
     * Creates the timer if retryCount == 0.
     * <p>
     * SSU 2 only.
     *
     * @param bob the peer that relayed the introduction to us
     * @param alice the hash of the peer being introduced
     * @param data the relay intro payload to forward once Alice's RI is known
     * @param retryCount the number of retries so far, 0 on first receipt, retried up to 5 times
     * @return false if Alice's RouterInfo is not yet available and the intro should be retried,
     *         true if the intro was processed
     * @since 0.9.55
     */
    private boolean receiveRelayIntro(PeerState2 bob, Hash alice, byte[] data, int retryCount) {
        RouterInfo aliceRI = null;
        if (retryCount >= 5) {aliceRI = _context.netDb().lookupRouterInfoLocally(alice);} // last chance
        else if (!_context.banlist().isBanlisted(alice)) {
            aliceRI = _context.netDb().lookupRouterInfoLocally(alice);
            if (aliceRI == null) {
                if (_log.shouldInfo()) {
                    _log.info("Delaying a relay introduction -> No RouterInfo for Alice [" +
                              alice.toShortBase64() + "] * Retries: " + retryCount);
                }
                if (retryCount == 0) {new DelayIntro(bob, alice, data);}
                return false;
            }
        }
        receiveRelayIntro(bob, alice, data, aliceRI);
        return true;
    }

    /**
     * <p>Wait for a relay request, then relay the RouterInfo.
     *
     * @since 0.9.55
     */
    private class DelayIntro extends SimpleTimer2.TimedEvent {
        /** <p>Bob's peer state being relayed through. */
        private final PeerState2 bob;
        /** <p>Alice's router hash. */
        private final Hash alice;
        /** <p>The relay request data. */
        private final byte[] data;
        /**
         * <p>Relays sent for this request so far.
         * <p>One writer: only {@code timeReached()} reads or writes it, and the
         * event reschedules itself from inside that run, so two runs of one
         * instance never overlap and the increment cannot race itself. The
         * {@code volatile} is for the timer pool, whose successive runs of one
         * event may be handed to different threads.
         */
        private volatile int count;
        /** <p>Delay between relay retries, in ms. */
        private static final long DELAY = 50;

        /**
         * <p>Schedules a delayed introduction relay.
         *
         * @param b Bob's peer state
         * @param a Alice's router hash
         * @param d the relay request data
         */
        public DelayIntro(PeerState2 b, Hash a, byte[] d) {
            super(_context.simpleTimer2());
            bob = b;
            alice = a;
            data = d;
            schedule(DELAY);
        }

        public void timeReached() {
            boolean ok = receiveRelayIntro(bob, alice, data, ++count);
            if (!ok)
                reschedule(DELAY << count);
        }
    }

    /**
     * <p>Simple fix for RI DSM getting there before RelayIntro.
     * Most times not needed as the compressed RI will fit in the packet with the RelayIntro.
     * SSU2 only.
     * @since 0.9.57
     */
    private class DelaySend extends SimpleTimer2.TimedEvent {
        /** <p>The packet to send late. */
        private final UDPPacket pkt;

        /**
         * <p>Schedules a delayed packet send.
         *
         * @param packet the packet to send
         * @param delay how long to wait
         */
        public DelaySend(UDPPacket packet, long delay) {
            super(_context.simpleTimer2());
            pkt = packet;
            schedule(delay);
        }

        public void timeReached() {
           _transport.send(pkt);
        }
    }

    /**
     * <p>We are Charlie and we got this from Bob.
     * Send a HolePunch to Alice, who will soon be sending us a SessionRequest.
     * And send a RelayResponse to bob.
     * <p>
     * SSU 2 only.
     *
     * @param bob the peer that relayed the introduction to us
     * @param alice the hash of the peer being introduced
     * @param data the signed relay intro payload to validate
     * @param aliceRI Alice's router info, or null if Bob did not deliver it
     * @return true if a RelayResponse was sent to Bob, false if the intro was
     *         invalid or the reply could not be built
     * @since 0.9.55
     */
    private boolean receiveRelayIntro(PeerState2 bob, Hash alice, byte[] data, RouterInfo aliceRI) {
        long nonce = DataHelper.fromLong(data, 0, 4);
        long time = DataHelper.fromLong(data, 8, 4) * 1000;
        long now = _context.clock().now();
        long skew = time - now;
        if (skew > MAX_SKEW || skew < 0 - MAX_SKEW) {
            if (_log.shouldWarn())
                _log.warn(SSU2Util.skewRow("Relay introduction", "Discarding the introduction",
                                          skew, bob.toShortString()));
            return false;
        }
        int ver = data[12] & 0xff;
        if (ver != 2) {
            if (_log.shouldWarn()) {_log.warn("Bad relay intro version " + ver + " from " + bob);}
            return false;
        }
        int iplen = data[13] & 0xff;
        if (iplen != 6 && iplen != 18) {
            if (_log.shouldWarn()) {_log.warn("Bad IP length " + iplen + " from " + bob);}
            return false;
        }
        boolean isIPv6 = iplen == 18;
        int testPort = (int) DataHelper.fromLong(data, 14, 2);
        byte[] testIP = new byte[iplen - 2];
        System.arraycopy(data, 16, testIP, 0, iplen - 2);
        InetAddress aliceIP;
        try {aliceIP = InetAddress.getByAddress(testIP);}
        catch (UnknownHostException uhe) {return false;}

        SessionKey aliceIntroKey = null;
        int rcode;
        PeerState aps = _transport.getPeerState(alice);
        // Symmetric NAT is an IPv4 phenomenon - an IPv6 introduction is not
        // rejected just because our IPv4 mapping is per destination.
        if (!isIPv6 && _transport.isSymNatted()) {rcode = SSU2Util.RELAY_REJECT_CHARLIE_ADDRESS;}
        else if (aps != null && aps.isIPv6() == isIPv6) {rcode = SSU2Util.RELAY_REJECT_CHARLIE_CONNECTED;}
        else if (_context.banlist().isBanlisted(alice) ||_context.blocklist().isBlocklisted(testIP)) {
            rcode = SSU2Util.RELAY_REJECT_CHARLIE_BANNED;
        } else if (!TransportUtil.isValidPort(testPort) || !_transport.isValid(testIP) || _transport.isTooClose(testIP)) {
            rcode = SSU2Util.RELAY_REJECT_CHARLIE_ADDRESS;
        } else {
            // bob should have sent it to us. Don't bother to lookup remotely if he didn't, or it was lost.
            if (aliceRI != null) {
                // validate signed data
                SigningPublicKey spk = aliceRI.getIdentity().getSigningPublicKey();
                if (SSU2Util.validateSig(_context, SSU2Util.RELAY_REQUEST_PROLOGUE,
                                         bob.getRemotePeer(), _context.routerHash(), data, spk)) {
                    aliceIntroKey = PeerTestManager.getIntroKey(getAddress(aliceRI, isIPv6));
                    if (aliceIntroKey != null) {rcode = SSU2Util.RELAY_ACCEPT;}
                    else {rcode = SSU2Util.RELAY_REJECT_CHARLIE_ADDRESS;}
                } else {
                    if (_log.shouldWarn()) {
                        _log.warn("Signature validation failed for relay introduction from Alice [" +
                                  aliceRI.getHash().toShortBase64() + ']');
                    }
                    rcode = SSU2Util.RELAY_REJECT_CHARLIE_SIGFAIL;
                }
            } else {
                if (_log.shouldInfo()) {
                    _log.info("Alice's RouterInfo [" + alice.toShortBase64() +
                              "] not found for relay intro from Bob [" + bob._shortHash + ']');
                }
                rcode = SSU2Util.RELAY_REJECT_CHARLIE_UNKNOWN_ALICE;
            }
        }
        byte[] ourIP = null;
        RouterAddress ourra = _transport.getCurrentExternalAddress(isIPv6);
        if (ourra != null) {
            ourIP = ourra.getIP();
            if (ourIP == null) {
                if (_log.shouldWarn()) {_log.warn("No IP address to send in the Relay Response -> Rejecting the introduction");}
                rcode = SSU2Util.RELAY_REJECT_CHARLIE_ADDRESS;
            }
        } else {
            if (_log.shouldWarn()) {_log.warn("No external address to send in the Relay Response -> Rejecting the introduction");}
            rcode = SSU2Util.RELAY_REJECT_CHARLIE_ADDRESS;
        }
        // Charlie has to reach us on the port we are seen from, not the local
        // socket port, and it can differ per family - see advertisedPort().
        int ourPort = _transport.advertisedPort(ourra, isIPv6);

        // generate our signed data
        // we sign it even if rejecting, not required though
        long token;
        if (rcode == SSU2Util.RELAY_ACCEPT) {
            RemoteHostId aliceID = new RemoteHostId(testIP, testPort);
            EstablishmentManager.Token tok = _transport.getEstablisher().getInboundToken(aliceID, 60*1000L);
            token = tok.getToken();
        } else {token = 0;}
        SigningPrivateKey spk = _context.keyManager().getSigningPrivateKey();
        data = SSU2Util.createRelayResponseData(_context, bob.getRemotePeer(), rcode,
                                                nonce, ourIP, ourPort, spk, token);
        if (data == null) {
            if (_log.shouldWarn()) {_log.warn("Signature failure (no data)");}
            return false;
        }
        try {
            UDPPacket packet = _builder2.buildRelayResponse(data, bob);
            if (_log.shouldInfo()) {
                _log.info("Relay response sent as Charlie -> " + SSU2Util.relayCodeLabel(rcode) +
                          " * Bob: [" + bob._shortHash + "] * Nonce: " + nonce + " * Token: " + token +
                          "\n* Alice: [" + alice.toShortBase64() + "] * Address: " +
                          Addresses.toString(testIP, testPort));
            }
            _transport.send(packet);
            bob.setLastSendTime(now);
        } catch (IOException ioe) {return false;}
        if (rcode == SSU2Util.RELAY_ACCEPT) {
            // send hole punch with the same data we sent to Bob
            if (_log.shouldDebug()) {
                _log.debug("[SSU] Sending hole punch to " + Addresses.toString(testIP, testPort));
            }
            long sendId = (nonce << 32) | nonce;
            long rcvId = ~sendId;
            UDPPacket packet = _builder2.buildHolePunch(aliceIP, testPort, aliceIntroKey, sendId, rcvId, data);
            _transport.send(packet);
        }
        return true;
    }

    /**
     * <p>We are Bob and we got this from Charlie, OR
     * we are Alice and we got this from Bob.
     * <p>
     * If we are Bob, send to Alice.
     * If we are Alice, send a SessionRequest to Charlie.
     * We should already have a session with Charlie, but not necessarily with Alice.
     * <p>
     * SSU 2 only.
     *
     * @param peer the peer that answered our relay request
     * @param status the status code the peer replied with
     * @param data the encrypted response, with the nonce and timestamp first
     * @since 0.9.55
     *
         */
    @SuppressWarnings("UnconditionalIfStatement")
    void receiveRelayResponse(PeerState2 peer, int status, byte[] data) {
        long nonce = DataHelper.fromLong(data, 0, 4);
        long time = DataHelper.fromLong(data, 4, 4) * 1000;
        long now = _context.clock().now();
        peer.setLastReceiveTime(now);
        long skew = time - now;
        if (skew > MAX_SKEW || skew < 0 - MAX_SKEW) {
            if (_log.shouldWarn())
                _log.warn(SSU2Util.skewRow("Relay response", "Discarding the response",
                                          skew, peer.toShortString()));
            return;
        }
        int ver = data[8] & 0xff;
        if (ver != 2) {
            if (_log.shouldWarn()) {_log.warn("Bad relay intro version " + ver + " from " + peer.toShortString());}
            return;
        }
        // Look up nonce to determine if we are Alice or Bob
        Long lnonce = Long.valueOf(nonce);
        RelayTag tag = _nonceToAlice.remove(lnonce);
        PeerState2 alice = tag != null ? tag._alice : null;
        if (alice != null) {
            // We are Bob, send to Alice
            RouterInfo charlie = _context.netDb().lookupRouterInfoLocally(peer.getRemotePeer());
            if (charlie != null) {
                byte[] signedData;
                if (status == 0)
                    signedData = Arrays.copyOfRange(data, 0, data.length - 8);
                else
                    signedData = data;
                SigningPublicKey spk = charlie.getIdentity().getSigningPublicKey();
                // Advisory only: Alice validates the same signature herself, and a
                // mismatch here is as likely to be Charlie's RouterInfo going stale
                // as a forgery, so the response is forwarded either way
                if (!SSU2Util.validateSig(_context, SSU2Util.RELAY_RESPONSE_PROLOGUE,
                                          _context.routerHash(), null, signedData, spk) &&
                    _log.shouldWarn()) {
                    _log.warn("RelayResponse signature does not verify -> Forwarding it anyway" +
                              " * Charlie: [" + charlie.getHash().toShortBase64() + ']');
                }
            } else {
                if (_log.shouldWarn())
                    _log.warn("Signer's RouterInfo not found " + peer.toShortString());
            }
            byte[] idata = new byte[2 + data.length];
            idata[1] = (byte) status;
            System.arraycopy(data, 0, idata, 2, data.length);
            try {
                UDPPacket packet = _builder2.buildRelayResponse(idata, alice);
                if (_log.shouldDebug())
                    _log.debug("Received Relay Response " + SSU2Util.relayCodeLabel(status) +
                               " as Bob, forwarding nonce " + nonce + " to Alice " + alice);
                _transport.send(packet);
                alice.setLastSendTime(now);
            } catch (IOException ioe) { /* ignored */ }
        } else {
            if (_recentRelaysAsBob.contains(nonce)) {
                // very rare
                if (_log.shouldInfo())
                    _log.info("Dropping a duplicate relay response as Bob -> The introduction was already handled"
                          + "\n* Charlie: " + peer.toShortString() + " * Nonce: " + nonce);
                return;
            }
            // We are Alice, give to EstablishmentManager to check sig and process
            if (_log.shouldDebug())
                _log.debug("Received Relay Response " + SSU2Util.relayCodeLabel(status) +
                           " as Alice, nonce " + nonce + " from " + peer);
            _transport.getEstablisher().receiveRelayResponse(peer, nonce, status, data);
        }
    }

    /**
     * <p>Address out of a RouterInfo. SSU2 only.
     *
     * @param ri the router info to take the address from
     * @param isIPv6 true to select an IPv6 address, false for IPv4
     * @return address or null
     * @since 0.9.55
     */
    private RouterAddress getAddress(RouterInfo ri, boolean isIPv6) {
        List<RouterAddress> addrs = _transport.getTargetAddresses(ri);
        return PeerTestManager.getAddress(addrs, isIPv6);
    }



    /**
     * <p>Are IP and port valid?
     *
     * @param ip the address bytes to check
     * @param port the port to check
     * @param allowIPv6 whether a 16-byte IPv6 address is acceptable
     * @return true if the address and port form an acceptable introduction target
     * @since 0.9.50
     */
    private boolean isValid(byte[] ip, int port, boolean allowIPv6) {
        return TransportUtil.isValidPort(port) &&
               ip != null &&
               (ip.length == 4 || (allowIPv6 && ip.length == 16)) &&
               _transport.isValid(ip) &&
               (!_transport.isTooClose(ip)) &&
               (!_context.blocklist().isBlocklisted(ip));
    }

    /**
     * <p>Drop the relay requests that will not be answered: the Alice that asked
     * has gone, or the reply from Charlie never came and the request has outlived
     * {@link #RELAY_TAG_EXPIRATION}. The peer test alone is not enough - a peer
     * can stay connected for hours while the relay it asked for is long dead, and
     * the nonce is the peer's to choose, so the entries only age out on their own
     * age.
     * <p>Called from {@link EstablishmentManager} on its failsafe interval, so no
     * cleaner timer of our own is needed; a tag is kept for at most that interval
     * past its expiry.
     *
     * @since 0.9.57
     */
    public void cleanup() {
        if (_nonceToAlice == null || _nonceToAlice.isEmpty())
            return;
        long now = _context.clock().now();
        int dropped = 0;
        for (Iterator<RelayTag> iter = _nonceToAlice.values().iterator(); iter.hasNext(); ) {
            RelayTag tag = iter.next();
            if (tag._alice.isDead() || tag.isExpired(now)) {
                iter.remove();
                dropped++;
            }
        }
        if (dropped > 0 && _log.shouldDebug())
            _log.debug("Relay requests dropped -> Their replies will not come" +
                       "\n* Dropped: " + dropped + " * Left: " + _nonceToAlice.size());
    }

    /**
     * <p>Whether the relay requests waiting for a reply have reached the ceiling,
     * so the next one is refused instead of adding another entry nobody will
     * remove. The size read here is a moment's estimate - the map is concurrent -
     * so the ceiling is a bound, not an exact count.
     *
     * @param current number of requests now waiting
     * @return true if the ceiling is reached and the request should be refused
     * @since 0.9.72+
     */
    static boolean tooManyRelayTags(int current) {
        return current >= MAX_RELAY_TAGS;
    }

    /**
     * <p>An accepted relay request: the Alice that asked for the nonce, and when
     * we accepted it. The time is kept because the entry has to age out on its
     * own - see {@link #cleanup()}.
     *
     * @since 0.9.72+
     */
    static class RelayTag {

        /** <p>The peer to send the relay response back to. */
        final PeerState2 _alice;

        /** <p>When the request was accepted, in ms since the epoch. */
        final long _addedOn;

        /**
         * <p>An accepted request from one peer.
         *
         * @param alice the peer that asked us to relay
         * @param addedOn when the request was accepted, in ms since the epoch
         */
        RelayTag(PeerState2 alice, long addedOn) {
            _alice = alice;
            _addedOn = addedOn;
        }

        /**
         * <p>Whether this request came from the given peer, as opposed to another
         * peer that chose the same nonce.
         *
         * @param peer the peer to compare with
         * @return true if this entry was accepted for that peer
         */
        boolean isAlice(PeerState2 peer) { return _alice.equals(peer); }

        /**
         * <p>Whether the request has waited longer than {@link
         * #RELAY_TAG_EXPIRATION} for a reply from Charlie.
         *
         * @param now the current time in ms since the epoch
         * @return true if the entry should be dropped
         */
        boolean isExpired(long now) { return now - _addedOn > RELAY_TAG_EXPIRATION; }
    }

    /**
     * <p>The relay nonces handled recently, for dropping a retransmitted relay
     * request or response. This is anti-replay bookkeeping - the only questions
     * asked of it are "have we introduced this nonce already" and "remember
     * it" - not a cache whose values anyone reads back.
     * <p>
     * A fixed ring of the last {@value #CAPACITY} nonces, written by an
     * exclusive index and read by a scan, so deciding whether a request is a
     * duplicate allocates nothing and takes no lock. That is the whole reason
     * for the class: an introducer does that test on every relay request it
     * handles, and the {@code LHMCache} it replaces cost a monitor plus a boxed
     * {@code Long} each time, serialising all introductions behind one lock on
     * top of the signature verification the same request needs.
     * <p>
     * {@link #testAndSet(long)} is not atomic as a pair, so two threads that
     * test the same unseen nonce at the same instant can both be told it is new,
     * and the worst case is one request forwarded twice - what a duplicate does
     * today once it has aged out of the window. It never claims a nonce it has
     * not recorded, so a fresh request is never rejected because of this
     * structure. The window is a count, not a time, as the LRU's was; an old
     * replay is caught by the clock-skew test on the request itself.
     *
     * @since 0.9.72+
     */
    static final class RecentRelays {
        /** <p>Slots in the ring, a power of two so the write index is masked, not divided. */
        static final int CAPACITY = 64;
        /** <p>Mask for the write index, one less than {@link #CAPACITY}. */
        private static final int MASK = CAPACITY - 1;
        /**
         * <p>Contents of a slot no nonce has ever occupied. A relay nonce is read
         * out of a 4 byte unsigned field, so it is never negative and this can
         * not collide with one.
         */
        private static final long EMPTY = -1L;
        /** <p>The nonces, in the order they were recorded, oldest slot overwritten next. */
        private final AtomicLongArray _slots;
        /** <p>How many nonces have been recorded, masked by {@link #MASK} to index {@link #_slots}. */
        private final AtomicInteger _next;

        /**
         * <p>Create the ring with every slot empty.
         */
        RecentRelays() {
            _slots = new AtomicLongArray(CAPACITY);
            _next = new AtomicInteger();
            for (int i = 0; i < CAPACITY; i++) {
                _slots.set(i, EMPTY);
            }
        }

        /**
         * <p>Has this nonce been recorded already? A read only, so asking does not
         * extend how long the nonce is remembered and a duplicate test is not
         * influenced by an earlier question about the same nonce.
         *
         * @param nonce the relay nonce to look for, a non-negative value as read
         *              from a 4 byte field
         * @return true if it is still inside the window of recent nonces
         * @since 0.9.72+
         */
        boolean contains(long nonce) {
            for (int i = 0; i < CAPACITY; i++) {
                if (_slots.get(i) == nonce) {
                    return true;
                }
            }
            return false;
        }

        /**
         * <p>Report whether this nonce was a repeat, and remember it when it was
         * not, overwriting the oldest nonce recorded. Two callers that ask about
         * the same unseen nonce at the same instant may both be told it is new;
         * see the class documentation for why that is the safe way to race.
         *
         * @param nonce the relay nonce to test and record, a non-negative value
         *              as read from a 4 byte field
         * @return true if the nonce was already recorded, so the caller drops the
         *         message as a duplicate
         * @since 0.9.72+
         */
        boolean testAndSet(long nonce) {
            if (contains(nonce)) {
                return true;
            }
            // every writer gets its own slot index, so no compare-and-set needed
            int slot = _next.getAndIncrement() & MASK;
            _slots.set(slot, nonce);
            return false;
        }
    }
}
