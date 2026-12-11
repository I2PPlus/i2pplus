package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.AfterClass;
import org.junit.Test;

/**
 * <p>The bad-packet and port-hop offense trackers count offenses against a bare
 * source address, hold a bounded number of sources, and drop counts that can no
 * longer reach the threshold. A UDP source address proves nothing and a socket
 * address carries a port, so a tracker keyed on "ip:port" costs one entry per
 * port, never matches the blocklist it feeds, and grows without limit under a
 * spoofed-source flood.
 *
 * <p>The protocol-fault strike joins the same tracker and is also tested here,
 * because the difference between the two is the point: a bad packet is optional,
 * a block that is wrong on its face is not.
 *
 * @since 0.9.72+
 */
public class OffenseTrackerTest {

    /** <p>The context every case runs on. */
    private static RouterContext _context;
    /** <p>The blocklist a ban writes to. */
    private static Blocklist _blocklist;
    /** <p>The trackers, rebuilt per case so the ceiling case cannot poison the others. */
    private Banlist _banlist;
    /** <p>The switches the trackers are gated on, and what they were set to before. */
    private static final String[] PROPS = {"router.banlist.enableBadPacketBan", "router.banlist.enablePortHoppingBan"};
    /** <p>What those switches were set to before this class ran, null where unset. */
    private static String[] _saved;

    /**
     * <p>Turns both offense bans on and builds the shared context, skipping the
     * class when no context can be created.
     */
    @BeforeClass
    public static void setUpClass() {
        _saved = new String[PROPS.length];
        for (int i = 0; i < PROPS.length; i++) {
            _saved[i] = System.getProperty(PROPS[i]);
            System.setProperty(PROPS[i], "true");
        }
        _context = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _context != null);
        _blocklist = _context.blocklist();
    }

    /** <p>Puts the two offense bans back as the rest of the suite left them. */
    @AfterClass
    public static void tearDownClass() {
        for (int i = 0; i < PROPS.length; i++) {
            if (_saved[i] != null) {System.setProperty(PROPS[i], _saved[i]);}
            else {System.clearProperty(PROPS[i]);}
        }
    }

    /** <p>A tracker with empty counters, so the ceiling case is not shared. */
    @Before
    public void setUp() {
        Assume.assumeTrue("No RouterContext available", _context != null);
        _banlist = new Banlist(_context);
    }

    /** <p>Holds no state of its own beyond the tracker rebuilt for each case. */
    public OffenseTrackerTest() {}

    /**
     * <p>A source address is tracked as the bare address, whatever port it arrived
     * on, and an address that does not parse is not tracked at all.
     */
    @Test
    public void offensesAreKeyedOnTheBareAddress() {
        assertEquals("203.0.113.7", Banlist.offenseIP("203.0.113.7:12345"));
        assertEquals("203.0.113.7", Banlist.offenseIP("203.0.113.7"));
        assertEquals("not an address", Banlist.offenseIP("not an address"));
    }

    /**
     * <p>Three bad packets from three ports of one address reach the threshold
     * together and blocklist the address, which a per-port key never did.
     */
    @Test
    public void distinctPortsOfOneAddressReachTheBanTogether() {
        String base = "198.51.100.31";
        for (int port = 40000; port < 40000 + Banlist.MAX_OFFENSES_DEFAULT; port++) {
            _banlist.badPacket(base + ":" + port, null);
        }
        assertTrue("address " + base + " should be blocklisted after strikes from " +
                   Banlist.MAX_OFFENSES_DEFAULT + " ports", _blocklist.isBlocklisted(base));
    }

    /**
     * <p>A count older than the offense window is dropped by the sweep, so the
     * strikes after it start over instead of tipping the source over the
     * threshold.
     */
    @Test
    public void staleOffensesArePruned() {
        String ip = "198.51.100.44";
        _banlist.badPacket(ip, null);
        _banlist.pruneOffenses(_context.clock().now() + Banlist.OFFENSE_WINDOW_DEFAULT + 1);
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT - 1; i++) {
            _banlist.badPacket(ip, null);
        }
        assertFalse("address " + ip + " should stay clear once its stale count is pruned",
                    _blocklist.isBlocklisted(ip));
    }

    /**
     * <p>Past the ceiling the tracker stops taking on new sources, and a source it
     * is already counting still gets banned - the ceiling drops the flood, it
     * does not evict what is already being counted.
     */
    @Test
    public void trackerStopsTrackingNewSourcesPastTheCeiling() {
        String first = null;
        for (int i = 0; i < Banlist.MAX_OFFENSE_TRACKING; i++) {
            String ip = "10." + (i >>> 16) + "." + ((i >>> 8) & 0xff) + "." + (i & 0xff);
            _banlist.badPacket(ip, null);
            if (first == null) {first = ip;}
        }
        String newcomer = "198.51.100.200";
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT; i++) {
            _banlist.badPacket(newcomer, null);
        }
        assertFalse("address " + newcomer + " should not be tracked past the ceiling",
                    _blocklist.isBlocklisted(newcomer));
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT - 1; i++) {
            _banlist.badPacket(first, null);
        }
        assertTrue("address " + first + " was already being tracked and should still be banned",
                   _blocklist.isBlocklisted(first));
    }

    /**
     * <p>Three port hops from three ports of one address reach the threshold
     * together, and the ban names the bare address the blocklist accepts.
     */
    @Test
    public void portHopsOfOneAddressReachTheBanTogether() {
        String base = "198.51.100.55";
        for (int port = 41000; port < 41000 + Banlist.MAX_OFFENSES_DEFAULT; port++) {
            _banlist.portHopping(base + ":" + port);
        }
        assertTrue("address " + base + " should be blocklisted after " + Banlist.MAX_OFFENSES_DEFAULT +
                   " port hops", _blocklist.isBlocklisted(base));
    }

    /**
     * <p>A protocol fault is charged whether the optional bad-packet ban is on or
     * off. A bad packet is ambiguous - a version mismatch or a middlebox artifact
     * looks the same - which is why that strike sits behind a switch that is off by
     * default. A payload block whose address is all zeros, or whose options are
     * shorter than the twelve bytes the block is defined to carry, arrived in a
     * message already decrypted with that peer's session keys, and no peer has a
     * reason to write it, so it is charged unconditionally.
     */
    @Test
    public void protocolFaultsAreNotGatedByTheOptionalBan() {
        System.setProperty("router.banlist.enableBadPacketBan", "false");
        try {
            // A Banlist reads its switches in its constructor, so the tracker is
            // rebuilt with the optional ban off.
            Banlist bl = new Banlist(_context);
            Hash peer = peerHash("protocol fault peer");
            String faultIP = "198.51.100.61";
            String badIP = "198.51.100.62";
            for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT; i++) {
                bl.protocolFault(peer, null, faultIP);
            }
            assertTrue("address " + faultIP + " should be blocklisted by " +
                       Banlist.MAX_OFFENSES_DEFAULT + " protocol faults with the optional ban off",
                       _blocklist.isBlocklisted(faultIP));
            // The same count of the ambiguous strike, from an authenticated peer,
            // charges nobody while the switch is off.
            for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT; i++) {
                bl.badPacket(peer, null, badIP);
            }
            assertFalse("address " + badIP + " should stay clear while the bad-packet ban is off",
                        _blocklist.isBlocklisted(badIP));
        } finally {
            System.setProperty("router.banlist.enableBadPacketBan", "true");
        }
    }

    /**
     * <p>A fault with no peer hash, or no observed address, charges nobody: the
     * address the packet arrived on is what the count is kept against.
     */
    @Test
    public void faultWithoutAnAddressChargesNobody() {
        String ip = "198.51.100.63";
        Hash peer = peerHash("protocol fault peer 2");
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT; i++) {
            _banlist.protocolFault(null, null, ip);
            _banlist.protocolFault(peer, null, null);
        }
        assertFalse("address " + ip + " has no hash to charge it to", _blocklist.isBlocklisted(ip));
    }

    /**
     * <p>A router hash the netdb does not hold, so the strike is charged on the
     * observed address alone.
     *
     * @param tag distinct bytes per caller, padded to the hash length
     * @return a hash with that tag in it
     */
    private static Hash peerHash(String tag) {
        byte[] d = new byte[Hash.HASH_LENGTH];
        byte[] t = tag.getBytes();
        System.arraycopy(t, 0, d, 0, Math.min(t.length, d.length));
        Hash h = new Hash();
        h.setData(d);
        return h;
    }
}
