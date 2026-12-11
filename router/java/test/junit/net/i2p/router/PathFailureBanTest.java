package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>A peer that answers our SSU2 path challenge with data that is not the
 * challenge we sent is charged against its router hash and banned for a day.
 * The reply arrives on a session already decrypted with that peer's keys, so
 * the peer is known and the count belongs to it, not to the address the packet
 * came from: an address-keyed strike would put a stranger's host on the
 * no-expiry blocklist while the broken router kept its session. The failure
 * also re-arms itself against every packet the peer sends from the pending
 * address, so one peer ran it at 1,960 a second for 12 minutes with nothing
 * charged to it.
 *
 * <p>The strike is not gated on the port-hopping switch, unlike the two
 * address-keyed strikes beside it, and these cases pin both halves of that:
 * the switch off charges the port-hop counter nobody, and still bans the peer
 * that cannot answer a path challenge.
 *
 * @since 0.9.72+
 */
public class PathFailureBanTest {

    /** <p>The context every case runs on. */
    private static RouterContext _context;
    /** <p>The banlist under test, rebuilt per case so no counter is shared. */
    private Banlist _banlist;
    /** <p>The address blocklist a path failure must leave alone. */
    private static Blocklist _blocklist;
    /** <p>Counts up so each case uses its own peer and address. */
    private static int _case;
    /** <p>The switch the port-hop strike is gated on, and what it was before. */
    private static final String PROP_PORT_HOP_BAN = "router.banlist.enablePortHoppingBan";
    /** <p>What that switch was set to before this class ran, null where unset. */
    private static String _saved;

    /**
     * <p>Leaves the port-hop ban on, as a default install has it, and builds the
     * shared context, skipping the class when no context can be created.
     */
    @BeforeClass
    public static void setUpClass() {
        _saved = System.getProperty(PROP_PORT_HOP_BAN);
        System.setProperty(PROP_PORT_HOP_BAN, "true");
        _context = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _context != null);
        _blocklist = _context.blocklist();
    }

    /** <p>Puts the port-hop ban back as the rest of the suite left it. */
    @AfterClass
    public static void tearDownClass() {
        if (_saved != null) {System.setProperty(PROP_PORT_HOP_BAN, _saved);}
        else {System.clearProperty(PROP_PORT_HOP_BAN);}
    }

    /** <p>A banlist with empty counters, so one case cannot tip another over. */
    @Before
    public void setUp() {
        Assume.assumeTrue("No RouterContext available", _context != null);
        _banlist = new Banlist(_context);
    }

    /** <p>Holds no state of its own beyond the banlist rebuilt for each case. */
    public PathFailureBanTest() {}

    /**
     * <p>A fresh peer hash for the case being built, never the all-zeros or FAKE
     * hash every banlist holds banned forever from construction.
     *
     * @return a hash no other case uses
     */
    private static Hash peerHash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) (0x40 + _case++);
        return new Hash(data);
    }

    /**
     * <p>The address the failing path responses arrive on, unique per case.
     *
     * @return a TEST-NET-2 address
     */
    private static String observedIP() {
        return "198.51.100." + (100 + _case);
    }

    /**
     * <p>One failure short of the threshold bans nobody, so it is the count and
     * not the arrival of a single bad reply that decides the ban.
     */
    @Test
    public void failuresBelowTheThresholdBanNobody() {
        Hash peer = peerHash();
        String ip = observedIP();
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT - 1; i++) {
            assertFalse("failure " + i + " of " + Banlist.MAX_OFFENSES_DEFAULT +
                        " should not ban", _banlist.pathFailure(peer, ip));
        }
        assertFalse("peer should stay clear below the threshold", _banlist.isBanlisted(peer));
    }

    /**
     * <p>The failure that reaches the threshold bans the peer, names the cause,
     * and lasts a day - long enough to outlast a restart, short enough that a
     * router fixed upstream comes back without an operator lifting anything.
     */
    @Test
    public void failureAtTheThresholdBansThePeerForADay() {
        Hash peer = peerHash();
        String ip = observedIP();
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT - 1; i++) {
            _banlist.pathFailure(peer, ip);
        }
        assertTrue("the failure reaching the threshold should report the ban",
                   _banlist.pathFailure(peer, ip));
        assertTrue("peer should be banlisted after " + Banlist.MAX_OFFENSES_DEFAULT +
                   " path failures", _banlist.isBanlisted(peer));
        assertEquals("SSU2 path failure", _banlist.getBanCause(peer));
        assertTrue("ban should outlast an hour", _banlist.isBanlistedHostile(peer));
        assertFalse("ban should not be permanent", _banlist.isBanlistedForever(peer));
    }

    /**
     * <p>The ban is the peer's, not the address's: the observed address stays off
     * the blocklist, where a bad-packet or port-hop strike from the same peer
     * would have put it, with no expiry.
     */
    @Test
    public void pathFailureLeavesTheObservedAddressOffTheBlocklist() {
        Hash peer = peerHash();
        String ip = observedIP();
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT; i++) {
            _banlist.pathFailure(peer, ip);
        }
        assertTrue("peer should be banlisted", _banlist.isBanlisted(peer));
        assertFalse("address " + ip + " should not be blocklisted by a path failure",
                    _blocklist.isBlocklisted(ip));
    }

    /**
     * <p>Banning clears the count, so a peer that keeps failing after its ban is
     * charged a fresh window rather than banned again on the next reply.
     */
    @Test
    public void banClearsTheCounter() {
        Hash peer = peerHash();
        String ip = observedIP();
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT; i++) {
            _banlist.pathFailure(peer, ip);
        }
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT - 1; i++) {
            assertFalse("failures after the ban should start from an empty count",
                        _banlist.pathFailure(peer, ip));
        }
    }

    /**
     * <p>A count older than the offense window is dropped by the sweep, so the
     * failures after it start over instead of tipping the peer over the
     * threshold - a peer that fails once an hour is not the peer that fails
     * 1,960 times a second.
     */
    @Test
    public void staleFailuresArePruned() {
        Hash peer = peerHash();
        String ip = observedIP();
        _banlist.pathFailure(peer, ip);
        _banlist.pruneOffenses(_context.clock().now() + Banlist.OFFENSE_WINDOW_DEFAULT + 1);
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT - 1; i++) {
            _banlist.pathFailure(peer, ip);
        }
        assertFalse("peer should stay clear once its stale count is pruned",
                    _banlist.isBanlisted(peer));
    }

    /**
     * <p>A failure with no peer hash, or no observed address, charges nobody: the
     * reply is only worth counting when the session it arrived on is known.
     */
    @Test
    public void failureWithoutAPeerOrAddressChargesNobody() {
        Hash peer = peerHash();
        Hash other = peerHash();
        String ip = observedIP();
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT; i++) {
            assertFalse("no hash to charge", _banlist.pathFailure(null, ip));
            assertFalse("no address observed", _banlist.pathFailure(other, null));
        }
        assertFalse("peer with only null-address failures should stay clear",
                    _banlist.isBanlisted(other));
        // The same peer, charged properly, still reaches the threshold, so the
        // null calls above were dropped rather than counted.
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT - 1; i++) {
            assertFalse(_banlist.pathFailure(peer, ip));
        }
        assertTrue("peer should still be bannable after the dropped calls",
                   _banlist.pathFailure(peer, ip));
    }

    /**
     * <p>The path-failure strike is charged whether the port-hop ban is on or off,
     * while the port-hop strike beside it charges nobody with its switch off -
     * which is the state a default install ships in, and why a peer could flood
     * this failure at any rate without being charged by either counter.
     */
    @Test
    public void pathFailureIsNotGatedByThePortHopBan() {
        System.setProperty(PROP_PORT_HOP_BAN, "false");
        try {
            // A Banlist reads its switches in its constructor, so the counters
            // are rebuilt with the port-hop ban off.
            Banlist bl = new Banlist(_context);
            Hash banned = peerHash();
            Hash clear = peerHash();
            String pathIP = observedIP();
            String hopIP = observedIP();
            for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT; i++) {
                bl.pathFailure(banned, pathIP);
                bl.portHopping(clear, hopIP);
            }
            assertTrue("peer should be banlisted by " + Banlist.MAX_OFFENSES_DEFAULT +
                       " path failures with the port-hop ban off", bl.isBanlisted(banned));
            assertFalse("peer should stay clear of " + Banlist.MAX_OFFENSES_DEFAULT +
                        " port hops with the port-hop ban off", bl.isBanlisted(clear));
        } finally {
            System.setProperty(PROP_PORT_HOP_BAN, "true");
        }
    }

    /**
     * <p>Two peers failing the same way are counted apart, so a peer cannot be
     * tipped over the threshold by another peer's replies.
     */
    @Test
    public void peersAreCountedSeparately() {
        Hash first = peerHash();
        Hash second = peerHash();
        String firstIP = observedIP();
        String secondIP = observedIP();
        for (int i = 0; i < Banlist.MAX_OFFENSES_DEFAULT - 1; i++) {
            _banlist.pathFailure(first, firstIP);
            _banlist.pathFailure(second, secondIP);
        }
        assertFalse("first peer should be one failure short", _banlist.isBanlisted(first));
        assertFalse("second peer should be one failure short", _banlist.isBanlisted(second));
        assertTrue("the first peer's own failure should tip it over",
                   _banlist.pathFailure(first, firstIP));
        assertFalse("the second peer should not be banned by the first peer's ban",
                    _banlist.isBanlisted(second));
    }
}
