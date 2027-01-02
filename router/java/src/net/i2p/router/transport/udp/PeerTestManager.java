package net.i2p.router.transport.udp;

import static net.i2p.router.transport.udp.PeerTestState.Role.*;
import static net.i2p.router.transport.udp.SSU2Util.*;

import com.southernstorm.noise.protocol.ChaChaPolyCipherState;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.transport.TransportUtil;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Entry points are {@link #runTest} to start a new test as Alice,
 * and {@link #receiveTest} for all received test packets.
 * <p>
 * IPv6 info: All Alice-Bob and Alice-Charlie communication is via IPv4.
 * The Bob-Charlie communication may be via IPv6, however Charlie must
 * be IPv4-capable.
 * The IP address (of Alice) in the message must be IPv4 if present,
 * as we only support testing of IPv4.
 * Testing of IPv6 could be added in the future.
 * <p>
 * From {@code udp.html} on the website, with the sequence redrawn in our own
 * notation.

<p>The automation of collaborative reachability testing for peers is
enabled by a sequence of PeerTest messages.  With its proper
execution, a peer will be able to determine their own reachability
and may update its behavior accordingly.  The testing process is
quite simple:</p>

<figure class="diagram">
<svg class="dgm" viewBox="0 0 940 425" role="img" aria-labelledby="peertest-seq-title peertest-seq-desc" xmlns="http://www.w3.org/2000/svg" style="min-width:940px">
<title id="peertest-seq-title">The PeerTest message sequence</title>
<desc id="peertest-seq-desc">Alice sends a PeerTest to Bob, Bob relays it to Charlie, Charlie returns it to Bob, Bob returns it to Alice, Charlie sends its own first PeerTest to Alice, Alice sends a PeerTest directly to Charlie, and Charlie returns a second PeerTest to Alice. Time runs downward; the dashed vertical lines are the three peers.</desc>
<defs>
<marker id="peertest-seq-head" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path class="dgm-head" d="M 0 0 L 10 5 L 0 10 z"/></marker>
</defs>
<text class="dgm-heading" x="470" y="26" text-anchor="middle">THE PEER TEST SEQUENCE, US AS ALICE</text>
<g class="dgm-arrow dgm-optional">
<line x1="110" y1="96" x2="110" y2="413"/>
<line x1="470" y1="96" x2="470" y2="413"/>
<line x1="830" y1="96" x2="830" y2="413"/>
</g>
<g class="dgm-arrow">
<line x1="110" y1="130" x2="470" y2="130" marker-end="url(#peertest-seq-head)"/>
<line x1="470" y1="175" x2="830" y2="175" marker-end="url(#peertest-seq-head)"/>
<line x1="830" y1="220" x2="470" y2="220" marker-end="url(#peertest-seq-head)"/>
<line x1="470" y1="265" x2="110" y2="265" marker-end="url(#peertest-seq-head)"/>
<line x1="830" y1="310" x2="110" y2="310" marker-end="url(#peertest-seq-head)"/>
<line x1="110" y1="355" x2="830" y2="355" marker-end="url(#peertest-seq-head)"/>
<line x1="830" y1="400" x2="110" y2="400" marker-end="url(#peertest-seq-head)"/>
</g>
<text class="dgm-label" x="290" y="134" text-anchor="middle">PEERTEST TO BOB</text>
<text class="dgm-label" x="650" y="179" text-anchor="middle">PEERTEST RELAYED</text>
<text class="dgm-label" x="650" y="224" text-anchor="middle">PEERTEST BACK</text>
<text class="dgm-label" x="290" y="269" text-anchor="middle">BOB'S REPLY</text>
<text class="dgm-label" x="470" y="314" text-anchor="middle">CHARLIE'S FIRST</text>
<text class="dgm-label" x="470" y="359" text-anchor="middle">PEERTEST DIRECT</text>
<text class="dgm-label" x="470" y="404" text-anchor="middle">CHARLIE'S SECOND</text>
<rect class="dgm-focal" x="65" y="40" width="90" height="56" rx="6"/>
<text class="dgm-name" x="110" y="62" text-anchor="middle">Alice</text>
<text class="dgm-sub" x="110" y="80" text-anchor="middle">runTest()</text>
<rect class="dgm-node" x="425" y="40" width="90" height="56" rx="6"/>
<text class="dgm-name" x="470" y="62" text-anchor="middle">Bob</text>
<text class="dgm-sub" x="470" y="80" text-anchor="middle">first relay</text>
<rect class="dgm-node" x="785" y="40" width="90" height="56" rx="6"/>
<text class="dgm-name" x="830" y="62" text-anchor="middle">Charlie</text>
<text class="dgm-sub" x="830" y="80" text-anchor="middle">second relay</text>
</svg>
</figure>

<p>Each of the PeerTest messages carry a nonce identifying the
test series itself, as initialized by Alice.  If Alice doesn't
get a particular message that she expects, she will retransmit
accordingly, and based upon the data received or the messages
missing, she will know her reachability.  The various end states
that may be reached are as follows:</p>

<ul>
<li>If she doesn't receive a response from Bob, she will retransmit
up to a certain number of times, but if no response ever arrives,
she will know that her firewall or NAT is somehow misconfigured,
rejecting all inbound UDP packets even in direct response to an
outbound packet.  Alternately, Bob may be down or unable to get
Charlie to reply.</li>

<li>If Alice doesn't receive a PeerTest message with the
expected nonce from a third party (Charlie), she will retransmit
her initial request to Bob up to a certain number of times, even
if she has received Bob's reply already.  If Charlie's first message
still doesn't get through but Bob's does, she knows that she is
behind a NAT or firewall that is rejecting unsolicited connection
attempts and that port forwarding is not operating properly (the
IP and port that Bob offered up should be forwarded).</li>

<li>If Alice receives Bob's PeerTest message and both of Charlie's
PeerTest messages but the enclosed IP and port numbers in Bob's
and Charlie's second messages don't match, she knows that she is
behind a symmetric NAT, rewriting all of her outbound packets with
different 'from' ports for each peer contacted.  She will need to
explicitly forward a port and always have that port exposed for
remote connectivity, ignoring further port discovery.</li>

<li>If Alice receives Charlie's first message but not his second,
she will retransmit her PeerTest message to Charlie up to a
certain number of times, but if no response is received she knows
that Charlie is either confused or no longer online.</li>
</ul>

<p>Alice should choose Bob arbitrarily from known peers who seem
to be capable of participating in peer tests.  Bob in turn should
choose Charlie arbitrarily from peers that he knows who seem to be
capable of participating in peer tests and who are on a different
IP from both Bob and Alice.  If the first error condition occurs
(Alice doesn't get PeerTest messages from Bob), Alice may decide
to designate a new peer as Bob and try again with a different nonce.</p>

<p>Alice's introduction key is included in all of the PeerTest
messages so that she doesn't need to already have an established
session with Bob and so that Charlie can contact her without knowing
any additional information.  Alice may go on to establish a session
with either Bob or Charlie, but it is not required.</p>

 */
class PeerTestManager {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for SSU peer tests. */
    private final Log _log;
    /** <p>The SSU transport we test through. */
    private final UDPTransport _transport;
    /** <p>Builder for SSU2 peer test packets. */
    private final PacketBuilder2 _packetBuilder2;
    /** <p>Map of Long(nonce) to PeerTestState for tests currently in progress (as Bob/Charlie). */
    private final Map<Long, PeerTestState> _activeTests;
    /**
     * <p>Current test we are running (as Alice), or null.  Volatile: cleared by
     * {@link #testComplete()} on the UDP handle threads as well as set under the instance
     * lock by runTest(), and ContinueTimer reads it after dropping the lock.
     *
     * @since 0.9.71+
     */
    private volatile PeerTestState _currentTest;
    /** <p>True when the current test round is done. */
    private volatile boolean _currentTestComplete;
    /** <p>Throttles the rate of peer tests. */
    private final IPThrottler _throttle;
    /** <p>When the published-address mismatch row was last written. */
    private long _lastMismatchReportMs;
    /** <p>The two addresses the last mismatch row described, null before the first row. */
    private String _lastMismatch;
    /** <p>Mismatches swallowed since the mismatch row was last written. */
    private final AtomicLong _mismatchSuppressed = new AtomicLong();

    /** <p>Relays allowed per test for Alice. */
    private static final int MAX_RELAYED_PER_TEST_ALICE = 9;

    /**
     * <p>Relays allowed per test for Charlie: message #5 and its retransmits, plus
     * one message #7 for each message #6 we accept.
     */
    private static final int MAX_RELAYED_PER_TEST_CHARLIE = 9;

    /** <p>Longest we will keep track of a Charlie nonce for. */
    private static final int MAX_CHARLIE_LIFETIME = 15*1000;
    /** <p>Longest we will keep track of the test as Bob to forward the response from Charlie. */
    private static final int MAX_BOB_LIFETIME = 10*1000;

    /** <p>Tests running as Bob/Charlie. */
    private static final int MAX_ACTIVE_TESTS = 20;

    /** <p>For the throttler. */
    private static final int MAX_PER_IP = 12;
    /** <p>Interval between throttle cleanups. */
    private static final long THROTTLE_CLEAN_TIME = 10*60*1000L;

    /** <p>Initial timeout; ContinueTimer adds backoff. */
    private static final int RESEND_TIMEOUT = 4*1000;
    /** <p>Longest a single peer test may take. */
    private static final int MAX_TEST_TIME = 20*1000;
    /** <p>Maximum clock skew accepted in a test. */
    private static final long MAX_SKEW = 2*60*1000L;
    /** <p>Largest possible peer test nonce. */
    private static final long MAX_NONCE = (1L << 32) - 1L;

    /** <p>Marker IP for pending SSU2 introducers. */
    private static final InetAddress PENDING_IP;
    static {
        InetAddress p = null;
        try { p = InetAddress.getByName("0.0.0.1"); } catch (UnknownHostException uhe) { /* ignored */ }
        PENDING_IP = p;
    }
    /** <p>Marker port for pending SSU2 introducers. */
    private static final int PENDING_PORT = 99999;

    /** <p>Whether the SSU2 symmetric NAT test runs. */
    private static final boolean ENABLE_SSU2_SYMNAT_TEST = true;

    /**
     * <p>Per-thread ChaChaPoly scratch for decrypting out-of-session Peer Test
     * packets.  Every such packet uses the same static intro key and sets the
     * nonce from the packet number, so one instance per thread is safe.
     *
     * @since 0.9.71+
     */
    private static final ThreadLocal<ChaChaPolyCipherState> _testCipher = new ThreadLocal<ChaChaPolyCipherState>() {
        @Override
        protected ChaChaPolyCipherState initialValue() {return new ChaChaPolyCipherState();}
    };

    /** <p>Used to wipe the reused per-thread cipher's key schedule after use. @since 0.9.71+ */
    private static final byte[] ZERO_INTRO_KEY = new byte[32];

    /** <p>How long a "no RouterInfo for this Peer Test" answer is reused. @since 0.9.71+. */
    private static final long TEST_RI_MISS_TTL = 250;

    /**
     * <p>Bytes a peer test message carries ahead of the address it declares: the
     * version byte, the 4-byte nonce, the 4-byte time, and the address length.
     * Every read in {@link #receiveTest} before the address stays inside this.
     *
     * @since 0.9.72+
     */
    static final int PEERTEST_HEADER_LENGTH = 10;

    /**
     * <p>The fewest bytes a peer test message must carry so that reading it cannot
     * run off the end, given the address length the message itself declares.
     * An out-of-session peer test is attacker-controlled, so the declared length
     * is a claim to check, not a fact to trust.
     *
     * @param iplen the address length read from the message, 0 for no address
     * @return the minimum total message length, at least
     *         {@link #PEERTEST_HEADER_LENGTH}
     * @since 0.9.72+
     */
    static int peerTestMinLength(int iplen) {
        return iplen == 0 ? PEERTEST_HEADER_LENGTH : PEERTEST_HEADER_LENGTH + iplen;
    }

    /**
     * <p>The key the collapsed rows for one Alice address claim are tracked under.
     * <p>One key per claimed address: the same Alice telling us the same wrong thing
     * twice is one finding, while two different claims are two. Nothing that varies
     * per test or per packet is in the key, or every repeat would arrive under its own
     * name and nothing would be collapsed.
     *
     * @param claimedIP the address Alice says we have, 4 or 16 bytes, not null
     * @param claimedPort the port Alice says we use
     * @return the suppression key, stable for one claim
     * @since 0.9.72+
     */
    static String aliceAddressKey(byte[] claimedIP, int claimedPort) {
        return "peer-test-alice-address-" + Addresses.toString(claimedIP, claimedPort);
    }

    /**
     * <p>A peer-test row that fails the test and names Charlie's RouterInfo.
     * <p>Hand-joined, this row ran 133 columns on a live router: the test's own three
     * segments are 50 characters, so a 55-character finding pushed Charlie's hash off the
     * end of the page - the one value that says which peer test failed. The packer breaks
     * between segments and never inside a value.
     *
     * @param finding what failed and what the router did about it, up to its first segment
     * @param test the test being failed, not null
     * @param charlie the RouterInfo hash of the Charlie the test was built on, not null
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String failedTestRow(String finding, PeerTestState test, Hash charlie) {
        return Log.packRow(finding, test.toShortString(),
                           "Charlie: [" + charlie.toShortBase64() + ']');
    }

    /**
     * <p>A peer-test row that names the Charlie address the test tripped on.
     * <p>Hand-joined, the three sites of this shape ran 126 to 137 columns: the
     * finding is up to 69 characters and the test's own three segments are 50 more,
     * so the address - the value that says which Charlie Bob picked - sat past the
     * page. The packer breaks between segments and never inside a value.
     *
     * @param finding what failed and what the router did about it, up to its first segment
     * @param test the test being failed, not null
     * @param ra the Charlie address in question, not null
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String charlieAddressRow(String finding, PeerTestState test, RouterAddress ra) {
        return Log.packRow(finding, test.toShortString(), "Address: " + ra);
    }

    /**
     * <p>The row for an Alice that reports our address as something other than what we
     * advertise.
     * <p>The old row ended with "on " plus the whole test state, and that state is a
     * multi-line dump of every participant's address and port, the test's wall-clock
     * start time and the entire Bob peer state - 120 characters of continuation for a
     * one-line finding, with the address we actually advertise nowhere in it. The claim
     * and the advertised address are the two values the reader compares, so both are
     * named, and the test is named by its nonce, family and role alone.
     *
     * @param claimed the address Alice says we have, in host:port form
     * @param advertised the external address we currently advertise, in host:port form
     * @param state the peer test the claim arrived on, not null
     * @return the row, its segments broken between lines to fit the page
     * @since 0.9.72+
     */
    static String aliceAddressRow(String claimed, String advertised, PeerTestState state) {
        return Log.packRow("Alice reported our address differently -> Not the address we advertise",
                           "Alice claims: " + claimed,
                           "We advertise: " + advertised,
                           state.toShortString());
    }

    /**
     * <p>The row for an Alice that reports an address which cannot be an external
     * address at all - a loopback, local or otherwise unusable form, or a port outside
     * the valid range.
     *
     * @param claimed the address Alice says we have, in host:port form
     * @param state the peer test the claim arrived on, not null
     * @return the row, its segments broken between lines to fit the page
     * @since 0.9.72+
     */
    static String invalidAliceAddressRow(String claimed, PeerTestState state) {
        return Log.packRow("Alice reported our address differently -> Not a usable address",
                           "Alice claims: " + claimed,
                           state.toShortString());
    }

    /**
     * <p>The row for starting a peer test on an address other than the one this connection
     * to Bob uses.
     * <p>The old row said "IP mismatch" whichever half differed. On a live router on
     * 2026-12-30, all five rows in eleven minutes carried one IP and two ports -
     * "Published: 198.51.100.7:17616 * With Bob: 198.51.100.7:54453" - so the word naming
     * the finding was wrong on every occurrence, and a reader looking for an address change
     * was sent looking for the wrong one. Which half differs is also what separates the two
     * causes: a host difference is a changed or transient external address, a port
     * difference is the transport running on a port other than the one we publish.
     *
     * @param published the address the transport will test, in host:port form
     * @param withBob the address this connection to Bob actually uses, in host:port form
     * @param hostDiffers whether the two differ in host
     * @param portDiffers whether the two differ in port
     * @param state the peer test being started, not null
     * @return the row, its segments broken between lines to fit the page
     * @since 0.9.72+
     */
    static String testAddressMismatchRow(String published, String withBob, boolean hostDiffers,
                                         boolean portDiffers, PeerTestState state) {
        // Both halves wrong is an address difference, not an IP difference plus a port
        // difference - one finding, one word for it.
        String what = hostDiffers && portDiffers ? "address" : hostDiffers ? "IP" : "port";
        return Log.packRow("Peer test " + what + " mismatch -> Using the address we publish",
                           "Published: " + published,
                           "With Bob: " + withBob,
                           state.toShortString());
    }

    /**
     * <p>Whether the published-address mismatch row is due.
     * <p>A peer test starts every few minutes and the gap between the address we publish
     * and the port this connection to Bob uses does not close by itself: a live router
     * wrote 103 rows about the same two addresses in two hours, one per test, every one of
     * them the same fact and the same decision. One row per interval says the fact is still
     * true; a mismatch that moves is a different finding and is told at once.
     *
     * @param now the current time
     * @param lastReport when the row was last written, 0 before the first row
     * @param key the two addresses this test compares, joined
     * @param last the two addresses the last row described, null before the first row
     * @param intervalMs shortest gap between rows about the same pair of addresses
     * @return true to write the row, false to count this mismatch as suppressed
     * @since 0.9.72+
     */
    static boolean mismatchReportDue(long now, long lastReport, String key, String last,
                                     long intervalMs) {
        return !key.equals(last) || now - lastReport >= intervalMs;
    }

    /** <p>Shortest gap between rows about the same published-address mismatch. */
    private static final long MISMATCH_REPORT_INTERVAL_MS = 30L * 60 * 1000;

    /**
     * <p>Last hash whose RouterInfo lookup missed, with the time it was recorded.
     * Both in one immutable holder: read as two separate volatiles a writer
     * landing between the reads could pair a hash with a foreign timestamp and
     * stretch or collapse the TTL.
     *
     * @since 0.9.71+
     */
    private static final class RIMiss {
        /** <p>The router whose router info went missing. */
        private final Hash hash;
        /** <p>When the miss was recorded. */
        private final long when;
        /**
         * <p>Records a missing router info.
         *
         * @param hash the router hash
         * @param when the time of the miss
         */
        RIMiss(Hash hash, long when) {this.hash = hash; this.when = when;}
    }

    /** <p>Single-entry negative cache for "no RouterInfo for this Peer Test". */
    private volatile RIMiss _testRIMiss;

    /**
     * <p>Have seen peer tests (as Alice) get stuck (_currentTest != null)
     * so I've thrown some synchronizization on the methods;
     * don't know the root cause or whether this fixes it.
     *
     * @param context the router context
     * @param transport the UDP transport
     */
    public PeerTestManager(RouterContext context, UDPTransport transport) {
        _context = context;
        _transport = transport;
        _log = context.logManager().getLog(PeerTestManager.class);
        _activeTests = new ConcurrentHashMap<>();
        _packetBuilder2 = transport.getBuilder2();
        _throttle = new IPThrottler(MAX_PER_IP, THROTTLE_CLEAN_TIME);
        _context.statManager().createRateStat("udp.testBadIP", "Received IP or port was bad", "Transport [UDP]", UDPTransport.RATES);
    }

    /**
     * <p>Stop the per-IP throttle's decay timer when the transport shuts down.
     * The timer re-arms itself on every pass, so nothing else ends it.
     *
     * @since 0.9.72+
     */
    void shutdown() {
        _throttle.shutdown();
    }

    /**
     * <p>The next few methods are for when we are Alice.
     * <p>The test is installed under the manager monitor and message #1 is sent
     * outside it. The send builds a packet and can block on a full endpoint
     * queue, and the monitor is the one every receiveTest() path takes, so
     * holding it across the send stalls peer-test receive for the length of the
     * enqueue - the same reason ContinueTimer sends outside it.
     *
     * @param bob IPv4 only
     * @return true if we successfully started a test
     */
    public boolean runTest(PeerState bob) {
        PeerTestState test = startTest(bob);
        if (test == null)
            return false;
        sendTestToBob(test);
        return true;
    }

    /**
     * <p>Checks what must hold before a test can run, installs it as the current
     * test and arms its timer. The caller sends message #1 to Bob, outside the
     * monitor taken here.
     *
     * @param bob the peer whose path we are testing
     * @return the installed test, or null if no test could start
     */
    private synchronized PeerTestState startTest(PeerState bob) {
        if (_currentTest != null) {
            if (_log.shouldWarn())
                _log.warn("Already running a peer test -> Aborting the test with Bob" +
                      " * Bob: [" + bob.getRemotePeer().toShortBase64() + ']');
            return null;
        }
        InetAddress bobIP = bob.getRemoteIPAddress();
        // documented "may be null if IP is invalid" - there is no path to test
        if (bobIP == null) {
            if (_log.shouldWarn())
                _log.warn("Not running test with Bob -> No address for the peer * Bob: [" +
                          bob.getRemotePeer().toShortBase64() + ']');
            return null;
        }
        if (_transport.isTooClose(bobIP.getAddress())) {
            if (_log.shouldWarn())
                _log.warn("Not running test with Bob -> Too close to us * Address: " + bobIP);
            return null;
        }
        // Checked before anything is spent on the test - the state below consumes
        // a nonce and stamps the start time, and this path returns without them
        if (!(bob instanceof PeerState2)) {
            if (_log.shouldWarn())
                _log.warn("Bob is not an instance of PeerState2 -> Cannot run the test");
            return null;
        }
        PeerState2 b2 = (PeerState2) bob;
        PeerTestState test = new PeerTestState(ALICE, bob, bobIP instanceof Inet6Address,
                                               _context.random().nextLong(MAX_NONCE),
                                               _context.clock().now());

        // We test our current address, NOT the IP we have with Bob, which may have changed since,
        // especially with IPv6 transient addresses,
        // but there also could be a connection migration in progress.
        boolean ipv6 = b2.isIPv6();
        byte[] ourIP = b2.getOurIP();
        int ourPort = b2.getOurPort();
        RouterAddress ra = _transport.getCurrentExternalAddress(ipv6);
        if (ra != null) {
            byte[] testIP = ra.getIP();
            if (testIP != null) {
                // do a comparison just for logging, and then switch
                int testPort = ra.getPort();
                boolean hostDiffers = !DataHelper.eq(ourIP, testIP);
                boolean portDiffers = ourPort != testPort;
                if (hostDiffers || portDiffers) {
                    String published = Addresses.toString(testIP, testPort);
                    String withBob = Addresses.toString(ourIP, ourPort);
                    long now = _context.clock().now();
                    // The two addresses are the whole finding, so they are also the key:
                    // the same pair is the same fact, told once per interval, and a new
                    // pair - a transient IPv6 address, a port that moved - is a new finding
                    // and is told at once.
                    String key = published + ' ' + withBob;
                    if (mismatchReportDue(now, _lastMismatchReportMs, key, _lastMismatch,
                                          MISMATCH_REPORT_INTERVAL_MS)) {
                        _lastMismatchReportMs = now;
                        _lastMismatch = key;
                        if (_log.shouldWarn()) {
                            _log.warn(Log.placeTally(testAddressMismatchRow(published, withBob,
                                                              hostDiffers, portDiffers, test),
                                                      Log.suppressedTally(
                                                          _mismatchSuppressed.getAndSet(0))));
                        }
                    } else {
                        _mismatchSuppressed.incrementAndGet();
                    }
                    ourIP = testIP;
                    ourPort = testPort;
                    // this should still work
                }
            }
        }

        try {
            InetAddress addr = InetAddress.getByAddress(ourIP);
            test.setAlice(addr, ourPort, _context.routerHash());
        } catch (UnknownHostException uhe) {
            if (_log.shouldWarn())
                _log.warn("Building address from our own IP failed -> Running no peer test" +
                          Log.errorWords(uhe));
            return null;
        }

        _currentTest = test;
        _currentTestComplete = false;

        if (_log.shouldDebug())
            _log.debug("Start new test: " + test);

        // Arm the timer before the test is handed back to its caller. The timer is
        // the only thing that ever releases _currentTest for a test that gets no
        // reply, and startTest() refuses to start while it is set, so installing
        // the test and then failing between here and the timer - the send builds a
        // packet and can throw - would leave the slot held with nothing to time it
        // out, and peer testing would stay disabled for the life of the transport.
        // Armed first, a failed send is simply a send the timer makes again.
        new ContinueTimer(test.getNonce());
        test.incrementPacketsRelayed();
        return test;
    }

    /**
     * <p>Resumes the peer test after a pause, while we are Alice.
     */
    private class ContinueTimer extends SimpleTimer2.TimedEvent {
        /** <p>The nonce of the current test. */
        private final long _nonce;

        /**
         * <p>Schedules itself.
         *
         * @param nonce the peer test to continue when the timer fires
         */
        public ContinueTimer(long nonce) {
            super(_context.simpleTimer2());
            _nonce = nonce;
            schedule(RESEND_TIMEOUT);
        }

        /**
         * <p>Decide what to do under the instance lock, then send outside it.
         * <p>
         * The decision reads and clears _currentTest, so it needs the lock. The
         * send builds a packet and can block, and holding the lock across that
         * would stall runTest() and every receiveTest() path.  The state
         * captured under the lock is passed to the send explicitly.
         */
        public void timeReached() {
            PeerTestState state;
            int action;
            boolean complete = false;
            long reschedAfter = 0;
            synchronized (PeerTestManager.this) {
                state = _currentTest;
                if (state == null || state.getNonce() != _nonce) {
                    // already completed, possibly on to the next test
                    return;
                } else if (expired(state)) {
                    complete = !_currentTestComplete;
                    action = ACTION_NONE;
                } else {
                    long now = _context.clock().now();
                    long timeSinceSend = now - state.getLastSendTime();
                    if (timeSinceSend < RESEND_TIMEOUT) {
                        action = ACTION_NONE;
                        reschedAfter = RESEND_TIMEOUT - timeSinceSend;
                    } else {
                        int sent = state.incrementPacketsRelayed();
                        if (sent > MAX_RELAYED_PER_TEST_ALICE) {
                            if (_log.shouldWarn())
                                _log.warn(Log.packRow("Peer test sent too many packets -> Abandoning the test",
                                                      state.toShortString()));
                            complete = !_currentTestComplete;
                            action = ACTION_NONE;
                        } else {
                            long bobTime = state.getReceiveBobTime();
                            long charlieTime = state.getReceiveCharlieTime();
                            action = decideRetransmit(bobTime, charlieTime, state.getCharliePort(),
                                                     state.getCharlieIntroKey() != null, now);
                            if (action == ACTION_SEND_CHARLIE) {
                                if (_log.shouldWarn())
                                    _log.warn(Log.packRow("Continuing the peer test without " +
                                                          "message 5 -> Retransmitting",
                                                          state.toShortString()));
                            }
                            if (bobTime > 0 && charlieTime <= 0 &&
                                state.getBeginTime() + MAX_CHARLIE_LIFETIME < now) {
                                complete = !_currentTestComplete;
                                action = ACTION_NONE;
                            } else if (bobTime > 0 && charlieTime <= 0) {
                                // earlier because charlie will go away at 15 sec
                                // retx at 4, 6, 9, 13 elapsed time
                                reschedAfter = sent*1000L;
                            } else {
                                // retx at 4, 10, 17, 25 elapsed time
                                reschedAfter = RESEND_TIMEOUT + (sent*1000L);
                            }
                        }
                    }
                }
            }
            // Outside the lock, but re-check under it: the receiveTest paths also
            // complete the test, and completing twice would publish a second
            // reachability status. Complete the test decided on above rather than
            // re-reading _currentTest: runTest() may have installed a new one while
            // the lock was dropped.
            if (complete) {
                synchronized (PeerTestManager.this) {
                    if (!_currentTestComplete) {testComplete(state);}
                }
                return;
            }
            if (action == ACTION_SEND_BOB) {
                sendTestToBob(state);
            } else if (action == ACTION_SEND_CHARLIE) {
                sendTestToCharlie(state);
            }
            if (reschedAfter > 0) {reschedule(reschedAfter);}
        }
    }

    /** <p>No retransmit needed. @since 0.9.71+. */
    static final int ACTION_NONE = 0;
    /** <p>Retransmit msg 1 to Bob. @since 0.9.71+. */
    static final int ACTION_SEND_BOB = 1;
    /** <p>Send msg 6 to Charlie. @since 0.9.71+. */
    static final int ACTION_SEND_CHARLIE = 2;

    /** <p>How long after msg 4 we may send msg 6 without having seen msg 5. @since 0.9.71+. */
    private static final long SYMNAT_GRACE = 5000;

    /**
     * <p>Which retransmit (if any) the ContinueTimer should make.  Pure decision
     * logic, with the test state passed in as scalars so it is testable without
     * a running test.
     *
     * @param bobTime when msg 4 was received, or 0
     * @param charlieTime when msg 5 was received, or 0
     * @param charliePort Charlie's reported port, or {@link #PENDING_PORT} if firewalled
     * @param haveCharlieIntroKey whether msg 4 supplied Charlie's intro key
     * @param now the current time, in milliseconds
     * @return {@link #ACTION_NONE}, {@link #ACTION_SEND_BOB} or {@link #ACTION_SEND_CHARLIE}
     * @since 0.9.71+
     */
    static int decideRetransmit(long bobTime, long charlieTime, int charliePort,
                                boolean haveCharlieIntroKey, long now) {
        if (bobTime <= 0 && charlieTime <= 0) {
            // no message from Bob or Charlie yet, send it again
            return ACTION_SEND_BOB;
        } else if (charlieTime <= 0) {
            // received from Bob, but no reply from Charlie.  send it to
            // Bob again so he pokes Charlie
            // We don't resend to Bob for SSU2; Charlie will retransmit.
            if (ENABLE_SSU2_SYMNAT_TEST) {
                // if it's been long enough, and Charlie isn't firewalled, send msg 6 anyway
                // This allows us to detect Symmetric NAT.
                // We don't have his IP/port if he's firewalled, and we wouldn't trust his answer
                // anyway as he could be symmetric natted.
                // After this, we will ignore any msg 5 received
                if (now - bobTime > SYMNAT_GRACE && charliePort != PENDING_PORT && haveCharlieIntroKey) {
                    return ACTION_SEND_CHARLIE;
                }
            }
            return ACTION_NONE;
        } else if (bobTime <= 0) {
            // received from Charlie, but no reply from Bob.  Send it to
            // Bob again so he retransmits his reply.
            // Bob handles dups / retx as of 0.9.57
            return ACTION_SEND_BOB;
            // Tracked limitation: for version 2 we cannot send
            // msg 6 without knowing Charlie's intro key, so a
            // version 2 test that only hears from Charlie is
            // abandoned when MAX_BOB_LIFETIME expires. For version
            // 1 the intro key is not needed, so a msg 6 could be
            // sent from the retransmit timer; that path is not
            // implemented and the test expires instead.
        }
        // received from both Bob and Charlie, but we haven't received a
        // second message from Charlie yet
        if (charliePort != PENDING_PORT && haveCharlieIntroKey) {
            return ACTION_SEND_CHARLIE;
        }
        // else msg 5 wasn't from a valid ip/port ???
        return ACTION_NONE;
    }

    /**
     * <p>Has the given test (which may be null) run past its time budget?
     *
     * @param state the test being tracked, or null when no test is running
     * @return true if the test is null or expired
     * @since 0.9.71+
     */
    private boolean expired(PeerTestState state) {
        if (state != null)
            return state.getBeginTime() + MAX_TEST_TIME < _context.clock().now();
        else
            return true;
    }

    /**
     * <p>SSU 2. We are Alice.  Builds and enqueues msg 1.
     * Packet construction can block, so this runs without the instance lock
     * (from ContinueTimer) and takes the state as a parameter.
     *
     * @param test the current test state, non-null
     */
    private void sendTestToBob(PeerTestState test) {
        if (!expired(test)) {
            if (_log.shouldDebug())
                _log.debug("Sending test to Bob: " + test);
            UDPPacket packet;
            PeerState bob = test.getBob();
            PeerState2 bob2 = (PeerState2) bob;
            // only create this once
            byte[] data = test.getTestData();
            if (data == null) {
                SigningPrivateKey spk = _context.keyManager().getSigningPrivateKey();
                data = SSU2Util.createPeerTestData(_context, bob2.getRemotePeer(), null,
                                                   ALICE, test.getNonce(),
                                                   test.getAliceIP().getAddress(), test.getAlicePort(), spk);
                if (data == null) {
                    if (_log.shouldWarn())
                        _log.warn("Peer test signature failure");
                     testComplete(test);
                     return;
                }
                test.setTestData(data);
            }
            try {
                packet = _packetBuilder2.buildPeerTestFromAlice(data, bob2);
            } catch (IOException ioe) {
                fail();
                return;
            }

            _transport.send(packet);
            long now = _context.clock().now();
            test.setLastSendTime(now);
            bob.setLastSendTime(now);
        } else {
            synchronized (PeerTestManager.this) {
                if (_currentTest == test) {_currentTest = null;}
            }
        }
    }

    /**
     * <p>Message 6. SSU 2. We are Alice.
     * Packet construction can block, so this runs without the instance lock
     * (from ContinueTimer) and takes the state as a parameter.
     *
     * @param test the current test state; test.getCharlieIntroKey() must be non-null
     */
    private void sendTestToCharlie(PeerTestState test) {
        if (test == null)
            return;
        if (!expired(test)) {
            if (_log.shouldDebug())
                _log.debug("Sending message #6 to Charlie: " + test);
            long now = _context.clock().now();
            test.setLastSendTime(now);
            test.setSendCharlieTime(now);
            long nonce = test.getNonce();
            long rcvId = (nonce << 32) | nonce;
            long sendId = ~rcvId;
            InetAddress addr = test.getAliceIP();
            int alicePort = test.getAlicePort();
            byte[] aliceIP = addr.getAddress();
            int iplen = aliceIP.length;
            byte[] data = new byte[12 + iplen];
            data[0] = 2;  // version
            DataHelper.toLong(data, 1, 4, nonce);
            DataHelper.toLong(data, 5, 4, _context.clock().now() / 1000);
            data[9] = (byte) (iplen + 2);
            DataHelper.toLong(data, 10, 2, alicePort);
            System.arraycopy(aliceIP, 0, data, 12, iplen);
            UDPPacket packet = _packetBuilder2.buildPeerTestFromAlice(test.getCharlieIP(), test.getCharliePort(),
                                                            test.getCharlieIntroKey(),
                                                            sendId, rcvId, data);

            _transport.send(packet);
        } else {
            synchronized (PeerTestManager.this) {
                if (_currentTest == test) {_currentTest = null;}
            }
        }
    }


    /**
     * <p>Reset all state and call testComplete(). We are Alice.
     * <p>
     * call from a synchronized method.
     *
     * @since 0.9.57
     */
    private void fail() {
        // so testComplete() will return UNKNOWN
        PeerTestState test = _currentTest;
        if (test == null)
            return;
        test.setAlicePortFromCharlie(0);
        test.setReceiveCharlieTime(0);
        test.setReceiveBobTime(0);
        testComplete(test);
    }

    /**
     * <p>Evaluate the info we have and act accordingly, since the test has either timed out or
     * we have successfully received the second PeerTest from a Charlie.
     * <p>
     * call from a synchronized method
     * <p>
     * Test result state machine:
     *<pre>
     * If Alice does not get msg 5:
     * .. If Alice does not get msg 4:  UNKNOWN
     * .. If Alice does not get msg 7:  UNKNOWN
     * .. If Alice gets msgs 4/7 and IP/port match:  FIREWALLED
     * .. If Alice gets msgs 4/7 and IP matches, port does not match:  SYMNAT, but needs confirmation with 2nd test
     * .. If Alice gets msgs 4/7 and IP does not match, port matches:  FIREWALLED, address change?
     * .. If Alice gets msgs 4/7 and both IP and port do not match:  SYMNAT, address change?
     *
     * If Alice gets msg 5:
     * .. If Alice does not get msg 4:  OK unless currently SYMNAT, else UNKNOWN
     * (in SSU2 have to stop here anyway)
     * .. If Alice does not get msg 7:  OK unless currently SYMNAT, else UNKNOWN
     * .. If Alice gets msgs 4/5/7 and IP/port match:  OK
     * .. If Alice gets msgs 4/5/7 and IP matches, port does not match:  OK, charlie is probably sym. natted
     * .. If Alice gets msgs 4/5/7 and IP does not match, port matches:  OK, address change?
     * .. If Alice gets msgs 4/5/7 and both IP and port do not match:  OK, address change?
     *</pre>
     * <p>
     * Simplified version:
     *<pre>
     * 4 5 7  Result             Notes
     * -----  ------             -----
     * n n n  UNKNOWN
     * y n n  FIREWALLED           (unless currently SYMNAT)
     * n y n  OK                   (unless currently SYMNAT, which is unlikely)
     * y y n  OK                   (unless currently SYMNAT, which is unlikely)
     * n n y  n/a                  (can't send msg 6)
     * y n y  FIREWALLED or SYMNAT (requires sending msg 6 w/o rcv msg 5)
     * n y y  n/a                  (can't send msg 6)
     * y y y  OK
     *</pre>
     *
     */
    private void testComplete() {testComplete(_currentTest);}

    /**
     * <p>Complete the given test.
     * <p>The test is passed in rather than re-read from {@link #_currentTest},
     * so a caller that decided to complete a specific test cannot end up
     * completing its successor: {@link ContinueTimer#timeReached} releases the
     * instance lock to send, and {@link #runTest} can install a new test in
     * that window. Re-reading here would publish a reachability status against
     * the wrong test.
     * <p>The test also releases {@link #_currentTest}, and only when it is the
     * test still held there, so a late completion cannot drop its successor and
     * nothing can leave the slot set.
     *
     * @param test the test being completed, or null to do nothing
     */
    private void testComplete(PeerTestState test) {
        if (test == null) return;
        // Marked complete only when this is the test we are running. A late
        // completion of an older one must not mark its successor complete: the
        // successor's ContinueTimer completes it only while the flag is clear,
        // so the successor would end with no result published at all.
        boolean current = _currentTest == test;
        if (current)
            _currentTestComplete = true;

        // Don't do this or we won't call honorStatus()
        // to set the status to UNKNOWN or REJECT_UNSOLICITED
        //     _currentTest = null;
        //    return;

        boolean isIPv6 = test.isIPv6();
        Status status;
        int apfc = test.getAlicePortFromCharlie();
        if (apfc > 0) {
            // we received a second message (7) from charlie
            // With ENABLE_SSU2_SYMNAT_TEST, we may not have gotten the first message (5)
            InetAddress aIP = test.getAliceIP();
            InetAddress aIPfc = test.getAliceIPFromCharlie();
            if (test.getAlicePort() == apfc &&
                aIP != null &&
                aIP.equals(aIPfc)) {
                // everything matches
                if (test.getReceiveCharlieTime() <= 0) {
                    // SSU2 ENABLE_SSU2_SYMNAT_TEST only, msg 5 not received, msg 7 received
                    status = isIPv6 ? Status.IPV4_UNKNOWN_IPV6_FIREWALLED : Status.IPV4_FIREWALLED_IPV6_UNKNOWN;
                    if (_log.shouldWarn())
                        _log.warn(Log.packRow("Peer test complete without message 5 -> Status: " + status,
                                              test.toShortString()));
                } else {
                    // Got msgs 5 and 7, everything good
                status = isIPv6 ? Status.IPV4_UNKNOWN_IPV6_OK : Status.IPV4_OK_IPV6_UNKNOWN;
                }
            } else {
                // IP/port mismatch
                if (test.getAlicePort() == apfc) {
                    // Port matched, only IP was different
                    // Dot it go
                    if (_transport.isSymNatted()) {
                        status = Status.UNKNOWN;
                    } else if (test.getReceiveCharlieTime() <= 0) {
                        // SSU2 ENABLE_SSU2_SYMNAT_TEST only, msg 5 not received, msg 7 received
                        status = isIPv6 ? Status.IPV4_UNKNOWN_IPV6_FIREWALLED : Status.IPV4_FIREWALLED_IPV6_UNKNOWN;
                    } else {
                        status = isIPv6 ? Status.IPV4_UNKNOWN_IPV6_OK : Status.IPV4_OK_IPV6_UNKNOWN;
                    }
                } else {
                    // SYMMETRIC NAT!
                    // SSU2 ENABLE_SSU2_SYMNAT_TEST only, msg 5 may or may not have been received
                    // With SNAT_TEST disabled it's very difficult to get here,
                    // as we don't send msg 6 w/o receiving msg 5, and if we're symmetric natted, we
                    // won't get msg 5 unless the port happened to be open with Charlie due to
                    // previous activity.
                    // We don't have a SNAT state for IPv6, so set FIREWALLED.
                    status = isIPv6 ? Status.IPV4_UNKNOWN_IPV6_FIREWALLED : Status.IPV4_SNAT_IPV6_UNKNOWN;
                    if (_log.shouldWarn())
                        _log.warn("Peer test complete -> Symmetric NAT * Status: " + status);
                }
            }
        } else if (test.getReceiveCharlieTime() > 0) {
            // we received only one message (5) from charlie
            // change in 0.9.57; previously returned UNKNOWN always
            if (_transport.isSymNatted()) {
                status = Status.UNKNOWN;
            } else {
                // assume good
                status = isIPv6 ? Status.IPV4_UNKNOWN_IPV6_OK : Status.IPV4_OK_IPV6_UNKNOWN;
            }
        } else if (test.getReceiveBobTime() > 0) {
            // We received a message from bob (4) but no messages from charlie
            // i2pd bobs pick firewalled charlies, if we don't hear from them we call it unknown,
            // otherwise we get a lot of false positives, almost always on IPv6.
            // This appears to be a i2pd bug on the charlie side?
            if (isIPv6 && PENDING_IP.equals(test.getCharlieIP())) {
                if (_log.shouldWarn())
                    _log.warn("Test complete, no response from firewalled Charlie, will retest");
                status = Status.UNKNOWN;
            } else {
                status = isIPv6 ? Status.IPV4_UNKNOWN_IPV6_FIREWALLED : Status.IPV4_FIREWALLED_IPV6_UNKNOWN;
            }
        } else {
            // we never received anything from bob or charlie,
            // ignoring us, or unable to get a Charlie to respond
            status = Status.UNKNOWN;
            // Tracked limitation: an unanswered test is scored UNKNOWN and Bob
            // is not disconnected. A silent Bob is indistinguishable from a
            // Charlie we could not reach, so disconnecting here would punish
            // Bob for a Charlie-side problem. The IP/port Bob reported still
            // counts as reachable in the profile.
        }

        if (_log.shouldInfo())
            _log.info(Log.packRow("Peer test complete -> Status: " + status, test.toShortString()));

        try {
            honorStatus(status, isIPv6);
        } finally {
            // Release only the slot this test holds, and release it even if
            // honorStatus() threw. runTest() refuses to start a test while
            // _currentTest is set and nothing else clears it, so a leftover
            // disables peer testing for the life of the transport; and clearing
            // it unconditionally dropped the test started while this, older,
            // completion arrived late, losing that test's result.
            if (current) {
                _currentTest = null;
                _currentTestComplete = false;
            }
        }
    }

    /**
     * <p>Depending upon the status, fire off different events
     * (using received port/ip/etc as necessary).
     *
     * @param status the test outcome to report to the transport
     * @param isIPv6 Is the change an IPv6 change?
     */
    private void honorStatus(Status status, boolean isIPv6) {
        if (_log.shouldInfo())
            _log.info("Test results IPv" + (isIPv6 ? '6' : '4') + " status " + status);
        _transport.setReachabilityStatus(status, isIPv6);
    }

    /**
     * <p>Entry point for all out-of-session packets, messages 5-7 only.
     * <p>
     * SSU 2 only.
     * <p>
     * Receive a test message of some sort from the given peer, queueing up any packet
     * that should be sent in response, or if its a reply to our own current testing,
     * adjusting our test state.
     * <p>
     * We could be Alice or Charlie.
     *
     * @param from non-null
     * @param packet header already decrypted
     * @since 0.9.54
     */
    public void receiveTest(RemoteHostId from, UDPPacket packet) {
        DatagramPacket pkt = packet.getPacket();
        int off = pkt.getOffset();
        int len = pkt.getLength();
        byte[] data = pkt.getData();
        int type = data[off + TYPE_OFFSET] & 0xff;
        if (type != PEER_TEST_FLAG_BYTE)
            return;
        byte[] introKey = _transport.getSSU2StaticIntroKey();
        // Thread-scoped scratch: unauthenticated and rate-limited only by the
        // IPThrottler, so a per-packet cipher is worth avoiding. initializeKey()
        // fully resets the state; destroy() would wipe the shared scratch.
        ChaChaPolyCipherState chacha = _testCipher.get();
        chacha.initializeKey(introKey, 0);
        long n = DataHelper.fromLong(data, off + PKT_NUM_OFFSET, 4);
        chacha.setNonce(n);
        try {
            // decrypt in-place
            chacha.decryptWithAd(data, off, LONG_HEADER_SIZE,
                                 data, off + LONG_HEADER_SIZE, data, off + LONG_HEADER_SIZE, len - LONG_HEADER_SIZE);
            int payloadLen = len - (LONG_HEADER_SIZE + MAC_LEN);
            SSU2Payload.PayloadCallback cb = new PTCallback(from);
            SSU2Payload.processPayload(_context, cb, data, off + LONG_HEADER_SIZE, payloadLen, false, null);
        } catch (Exception e) {
            if (_log.shouldWarn())
                _log.warn("Bad PeerTest packet -> Dropping it * Size: " + len + " bytes" +
                          Log.errorWords(e));
        } finally {
            // Wipe the intro-key schedule out of the reused per-thread cipher
            // when done; the next use re-initializes it anyway.
            chacha.initializeKey(ZERO_INTRO_KEY, 0);
        }
    }

    /**
     * <p>Entry point for all in-session incoming packets.
     * <p>
     * SSU 2 only.
     * <p>
     * Receive a test message of some sort from the given peer, queueing up any packet
     * that should be sent in response, or if its a reply to our own current testing,
     * adjusting our test state.
     * <p>
     * We could be Alice, Bob, or Charlie.
     *
     * @param from non-null
     * @param fromPeer non-null if an associated session was found, otherwise null
     * @param msg 1-7
     * @param status 0 = accept, 1-255 = reject
     * @param h Alice or Charlie hash for msg 2 and 4, null for msg 1, 3, 5-7
     * @param data excludes flag, includes signature
     * @since 0.9.54
     */
    public void receiveTest(RemoteHostId from, PeerState2 fromPeer, int msg, int status, Hash h, byte[] data) {
        if (status == 0 && (msg == 2 || msg == 4) && !_context.banlist().isBanlisted(h))
            receiveTest(from, fromPeer, msg, h, data, 0);
        else
            receiveTest(from, fromPeer, msg, status, h, data, null, 0);
    }

    /**
     * <p>Status 0 only, Msg 2 and 4 only, SSU 2 only.
     * Bob should have sent us the RI, but maybe it's in the block
     * after this, or maybe it's in a different packet.
     * Check for RI, if not found, return true to retry, unless retryCount is at the limit.
     * Creates the timer if retryCount == 0.
     * <p>
     * We are Alice for msg 4, Charlie for msg 2.
     *
     * @param from remote host id of the sender
     * @param fromPeer peer state of the sender
     * @param msg message number, 2 or 4
     * @param h hash of the RouterInfo the test refers to
     * @param data signed peer test data, kept for the retry
     * @param retryCount retries so far, 0 on first receipt; capped at 5
     * @return true if RI found, false to delay and retry.
     * @since 0.9.55
     */
    private boolean receiveTest(RemoteHostId from, PeerState2 fromPeer, int msg, Hash h, byte[] data, int retryCount) {
        if (retryCount < 5 && lookupRIForTest(h) == null) {
            if (_log.shouldInfo()) {
                _log.info("Delay after receiving message " + msg + " and " + retryCount +
                          " retries, no RouterInfo for [" + h.toShortBase64() + "]");
            }
            if (retryCount == 0)
                new DelayTest(from, fromPeer, msg, h, data);
            return false;
        }
        receiveTest(from, fromPeer, msg, 0, h, data, null, 0);
        return true;
    }

    /**
     * <p>Look up the RouterInfo a Peer Test message refers to, with a short
     * negative cache.
     * <p>
     * DelayTest retries on a 50ms doubling backoff, so a miss would otherwise be
     * re-probed on every retry.  The cache is single-entry: it only collapses the
     * closely spaced retries of one hash, and concurrent tests for different
     * hashes do not share it.  Only misses are cached, so a hit is never stale.
     *
     * @param h the hash to look up, non-null
     * @return the RouterInfo, or null if not found (or looked up too recently)
     * @since 0.9.71+
     */
    private RouterInfo lookupRIForTest(Hash h) {
        RouterInfo ri = _context.netDb().lookupRouterInfoLocally(h);
        if (ri != null) {return ri;}
        long now = _context.clock().now();
        RIMiss cached = _testRIMiss;
        if (cached != null && cached.hash.equals(h) && now - cached.when < TEST_RI_MISS_TTL) {return null;}
        _testRIMiss = new RIMiss(h, now);
        return null;
    }

    /**
     * <p>Wait for RI.
     * @since 0.9.55
     */
    private class DelayTest extends SimpleTimer2.TimedEvent {
        /** <p>The host the relay request came from. */
        private final RemoteHostId from;
        /** <p>The peer state of the requester. */
        private final PeerState2 fromPeer;
        /** <p>The message type being relayed. */
        private final int msg;
        /** <p>The target peer's hash. */
        private final Hash hash;
        /** <p>The relayed payload. */
        private final byte[] data;
        /**
         * <p>Relays already sent for this request.
         * <p>One writer: only {@code timeReached()} reads or writes it, and the
         * event reschedules itself from inside that run, so two runs of one
         * instance never overlap and the increment cannot race itself. The
         * {@code volatile} is for the timer pool, whose successive runs of one
         * event may be handed to different threads.
         */
        private volatile int count;
        /** <p>Delay between relay retries. */
        private static final long DELAY = 50;

        /**
         * <p>Schedules itself.
         *
         * @param f remote host id of the sender
         * @param fp peer state of the sender
         * @param m message number, 2 or 4
         * @param h hash of the RouterInfo awaited
         * @param d signed peer test data to retry with
         */
        public DelayTest(RemoteHostId f, PeerState2 fp, int m, Hash h, byte[] d) {
            super(_context.simpleTimer2());
            from = f;
            fromPeer = fp;
            msg = m;
            hash = h;
            data = d;
            schedule(DELAY);
        }

        public void timeReached() {
            boolean ok = receiveTest(from, fromPeer, msg, hash, data, ++count);
            if (!ok)
                reschedule(DELAY << count);
        }
    }

    /**
     * <p>Not a protocol code: what this router records when a PeerTest message
     * carries no status at all, so that a missing status is not reported as an
     * accepted test.
     */
    static final int STATUS_NONE = 999;

    /**
     * <p>A PeerTest status in words for the log, keeping the raw byte beside them
     * for grepping.
     *
     * @param status the status from the message, or {@link #STATUS_NONE} when the
     *               message carried none
     * @return the words and the number, never null
     * @since 0.9.72+
     */
    static String statusCode(int status) {
        if (status == STATUS_NONE)
            return "No status in the message (999)";
        return SSU2Util.testCodeLabel(status);
    }

    /**
     * <p>The row for Charlie answering a peer test from a different address than the
     * one his first message arrived on.
     * <p>The old form was one comma-separated sentence - {@code Charlie port mismatch,
     * msg 4: 1.2.3.4:5, msg 5: 1.2.3.4:6 on <dump>} - that named no outcome. The same
     * words covered the case where this router takes the new address and keeps testing
     * and the case where it keeps the old one and ends the test, which are different
     * findings, and it hung the test's own multi-line dump off the word "on", leaving
     * that word to end the rendered line.
     * <p>The outcome is built here rather than written at each call site, so the four
     * branches cannot drift into four dialects of the same sentence.
     *
     * @param what which half of the address differs - "IP" or "port"
     * @param keptMsg which message carried the address this router uses - 4 or 5
     * @param keepsTesting true to take that address and continue the test, false to
     *                     complete the test on it without further messages
     * @param fromMsg4 Charlie's address as his message 4 arrived on
     * @param fromMsg5 Charlie's address as his message 5 arrived on
     * @param test the peer test this happened on, whose own dump opens with its
     *             {@code \n* } continuation line
     * @return the row - the finding and the outcome, then the two addresses, then the
     *         test's dump - never null
     * @since 0.9.72+
     */
    static String charlieMismatchRow(String what, int keptMsg, boolean keepsTesting,
                                     String fromMsg4, String fromMsg5, PeerTestState test) {
        String outcome = keepsTesting
                         ? "Taking the " + what + " from msg " + keptMsg
                         : "Ending the test on the address from msg " + keptMsg;
        return "Charlie " + what + " mismatch -> " + outcome +
               "\n* Msg 4: " + fromMsg4 + " * Msg 5: " + fromMsg5 + test;
    }

    /**
     * <p>
     * Called from above for in-session 1-4 or the PTCallback via processPayload() for out-of-session 5-7
     * <p>
     * SSU 2 only.
     * <p>
     * Receive a test message of some sort from the given peer, queueing up any packet
     * that should be sent in response, or if its a reply to our own current testing,
     * adjusting our test state.
     * <p>
     * We could be Alice, Bob, or Charlie.
     *
     * @param from non-null
     * @param fromPeer non-null if an associated session was found, otherwise null
     * @param msg 1-7
     * @param status 0 = accept, 1-255 = reject
     * @param h Alice or Charlie hash for msg 2 and 4, null for msg 1, 3, 5-7
     * @param data excludes flag, includes signature
     * @param addrBlockIP only used for msgs 5-7, otherwise null
     * @param addrBlockPort only used for msgs 5-7, otherwise 0
     * @since 0.9.55
     */
    @SuppressWarnings("UnconditionalIfStatement")
    private void receiveTest(RemoteHostId from, PeerState2 fromPeer, int msg, int status, Hash h, byte[] data,
                             byte[] addrBlockIP, int addrBlockPort) {
        // The fixed part is PEERTEST_HEADER_LENGTH bytes: version, nonce, time,
        // and the address length. An out-of-session peer test is attacker-
        // controlled, so check the length before reading, then check the address
        // against the length it declares.
        if (data.length < PEERTEST_HEADER_LENGTH) {
            _log.warnThrottled("ssu2-peertest-too-short",
                               "Peer test message too short -> Dropping it * Size: " + data.length +
                               " bytes * From: " + from);
            return;
        }
        if (data[0] != 2) {
            // Throttled: an out-of-session peer test packet is attacker-controllable.
            _log.warnThrottled("ssu2-peertest-bad-version",
                               "Peer test message with a bad version " + (data[0] & 0xff) + " -> Dropping it" +
                               " * From: " + from);
            return;
        }
        long nonce = DataHelper.fromLong(data, 1, 4);
        long time = DataHelper.fromLong(data, 5, 4) * 1000;
        int iplen = data[9] & 0xff;
        if (iplen != 0 && iplen != 6 && iplen != 18) {
            _log.warnThrottled("ssu2-peertest-bad-iplen",
                               "Peer test message with a bad IP address length " + iplen + " -> Dropping it" +
                               " * From: " + from);
            return;
        }
        // The address is iplen bytes ending at peerTestMinLength(iplen), so a
        // message that declares an IPv6 address but carries less has to be
        // dropped before the copy below runs off the end.
        if (iplen != 0 && data.length < peerTestMinLength(iplen)) {
            _log.warnThrottled("ssu2-peertest-short-address",
                               "Peer test address truncated -> Dropping it" +
                               "\n* Size: " + data.length +
                               " bytes * Declared: " + iplen + " bytes * From: " + from);
            return;
        }
        boolean isIPv6 = iplen == 18;
        int testPort;
        byte[] testIP;
        if (iplen != 0) {
            testPort = (int) DataHelper.fromLong(data, 10, 2);
            testIP = new byte[iplen - 2];
            System.arraycopy(data, 12, testIP, 0, iplen - 2);
        } else {
            testPort = 0;
            testIP = null;
            if (status == SSU2Util.TEST_ACCEPT)
                status = STATUS_NONE;
        }
        Long lNonce = Long.valueOf(nonce);
        PeerTestState state;
        if (msg == 4 || msg == 5 || msg == 7)
            state = _currentTest;
        else
            state = _activeTests.get(lNonce);

        if (_log.shouldDebug())
            _log.debug("Received PeerTest message from " + fromPeer + " -> " +
                       "Time: " + DataHelper.formatTime(time) +
                       " * Message: " + msg +
                       " * Status: " + statusCode(status) +
                       "\n* Hash: " + (h != null ? "[" + h.toShortBase64() + "]" : "None") +
                       " * Nonce: " + nonce +
                       " * IP/Port: " + Addresses.toString(testIP, testPort) +
                       " * State: " + state);

        byte[] fromIP = from.getIP();
        int fromPort = from.getPort();
        // no need to do these checks if we received it in-session
        if (fromPeer == null && (!TransportUtil.isValidPort(fromPort) ||
            (!_transport.isValid(fromIP)) ||
            _transport.isTooClose(fromIP) ||
            _context.blocklist().isBlocklisted(fromIP))) {
                // spoof check, and don't respond to privileged ports
                if (_log.shouldWarn())
                    _log.warn("Invalid PeerTest address: " + Addresses.toString(fromIP, fromPort));
                _context.statManager().addRateData("udp.testBadIP", 1);
                return;
        }

        // common checks

        long now = _context.clock().now();
        if (msg >= 1 && msg <= 4) {
            if (fromPeer == null) {
                // Throttled: an out-of-session peer test packet is attacker-controllable.
                _log.warnThrottled("ssu2-peertest-out-of-session",
                                   "Peer test message " + msg + " out of session -> Dropping it" +
                                   " * From: " + from);
                return;
            }
            fromPeer.setLastReceiveTime(now);
        } else {
            if (fromPeer != null) {
                _log.warnThrottled("ssu2-peertest-in-session",
                                   "Peer test message " + msg + " in session -> Dropping it * " + fromPeer.toShortString());
                return;
            }
        }
        if (msg < 3) {
            if (state != null) {
                byte[] retx = state.getTestData();
                if (retx != null) {
                    if (msg == 1 && state.getSendAliceTime() > 0) {
                        if (_log.shouldDebug())
                            _log.debug("Resending message 4 to Alice on " + state);
                        // we already sent to alice, send it again
                        PeerState2 alice = state.getAlice();
                        try {
                            UDPPacket packet = _packetBuilder2.buildPeerTestToAlice(state.getStatus(), state.getCharlieHash(), data, alice);
                            _transport.send(packet);
                            alice.setLastSendTime(now);
                            state.setSendAliceTime(now);
                            state.setReceiveAliceTime(now);
                        } catch (IOException ioe) {
                            _activeTests.remove(lNonce);
                        }
                        return;
                    } else if (msg == 2) {
                        if (_log.shouldDebug())
                            _log.debug("Retx msg 3 to bob on " + state);
                        PeerState2 bob = (PeerState2) state.getBob();
                        try {
                            UDPPacket packet = _packetBuilder2.buildPeerTestToBob(state.getStatus(), data, bob);
                            _transport.send(packet);
                            bob.setLastSendTime(now);
                            state.setReceiveBobTime(now);
                            // msg 5 is not retransmitted here. Charlie's
                            // response is driven by the CharlieTimer, which
                            // resends msg 5 to the same Charlie; a duplicate
                            // msg 1 from Alice only needs Bob's side refreshed.
                        } catch (IOException ioe) {
                            _activeTests.remove(lNonce);
                        }
                        return;
                    } else {
                        // msg 1 but haven't heard from a good charlie yet.
                        // Tracked limitation: the message is not forwarded and
                        // no new Charlie is picked. The active test is
                        // abandoned when MAX_BOB_LIFETIME expires, so a
                        // Charlie that never answers costs one test slot, not
                        // an unbounded retry.
                    }
                }
                if (_log.shouldDebug())
                    _log.debug("Duplicate message " + msg + fromPeer + " on " + state);
                if (msg == 1)
                    state.setReceiveAliceTime(now);
                else
                    state.setReceiveBobTime(now);
                return;
            }
            if (_activeTests.size() >= MAX_ACTIVE_TESTS) {
                if (_log.shouldWarn())
                    _log.warn("Too many active tests, droppping from " + Addresses.toString(fromIP, fromPort));
                UDPPacket packet;
                try {
                    if (msg == 1)
                        packet = _packetBuilder2.buildPeerTestToAlice(SSU2Util.TEST_REJECT_BOB_LIMIT,
                                                                      Hash.FAKE_HASH, data, fromPeer);
                    else
                        packet = _packetBuilder2.buildPeerTestToBob(SSU2Util.TEST_REJECT_CHARLIE_LIMIT,
                                                                    data, fromPeer);
                    _transport.send(packet);
                } catch (IOException ioe) { /* ignored */ }
                return;
            }
        } else {
            if (state == null) {
                _log.warnThrottled("ssu2-peertest-no-state",
                                   "No peer test state for message " + msg + " -> Dropping it" +
                                   " * From: " + from);
                return;
            }
        }
        long skew = time - now;
        if (skew > MAX_SKEW || skew < 0 - MAX_SKEW) {
            _log.warnThrottled("ssu2-peertest-skew",
                               "Peer test message " + msg + " is too skewed -> Dropping it" +
                               " * From: " + from + " * Skew: " + skew + "ms");
            return;
        }

        switch (msg) {
            // alice to bob, in-session
            // If we immediately reject with a TEST_REJECT_BOB code, we do not
            // save the test state; so if Alice retransmits, we'll do it all again.
            case 1: {
                if (status != 0) {
                    if (_log.shouldWarn())
                        _log.warn("Message #1 status " + status);
                    return;
                }
                // IP/port checks
                if (testIP == null ||
                    fromPeer == null ||
                    isIPv6 != fromPeer.isIPv6() ||
                    !TransportUtil.isValidPort(testPort) ||
                    !_transport.isValid(testIP) ||
                    _transport.isTooClose(testIP) ||
                    // exact match for IPv4, /64 for IPv6
                    !DataHelper.eq(fromPeer.getRemoteIP(), 0, testIP, 0, isIPv6 ? 8 : 4)) {
                    if (_log.shouldWarn())
                        _log.warn("Invalid PeerTest address: " + Addresses.toString(testIP, testPort));
                    sendRejectToAlice(SSU2Util.TEST_REJECT_BOB_ADDRESS, data, fromPeer);
                    fromPeer.setLastSendTime(now);
                    return;
                }
                if (_throttle.shouldThrottle(fromIP)) {
                    _log.warnThrottled("ssu2-peertest-throttle",
                                       "Peer test throttled -> Dropping it * From: " +
                                       Addresses.toString(fromIP, fromPort));
                    sendRejectToAlice(SSU2Util.TEST_REJECT_BOB_LIMIT, data, fromPeer);
                    fromPeer.setLastSendTime(now);
                    return;
                }
                Hash alice = fromPeer.getRemotePeer();
                RouterInfo aliceRI = _context.netDb().lookupRouterInfoLocally(alice);
                if (aliceRI == null) {
                    // Debug: the RouterInfo may not be in our NetDb yet, and the
                    // reject below is the normal answer.
                    if (_log.shouldDebug())
                        _log.debug("No RouterInfo for Alice [" + alice.toShortBase64() + "] -> Rejecting the test");
                    // send reject
                    sendRejectToAlice(SSU2Util.TEST_REJECT_BOB_UNSPEC, data, fromPeer);
                    fromPeer.setLastSendTime(now);
                    return;
                }
                // validate signed data
                // not strictly necessary but needed for debugging
                SigningPublicKey spk = aliceRI.getIdentity().getSigningPublicKey();
                if (!SSU2Util.validateSig(_context, SSU2Util.PEER_TEST_PROLOGUE,
                                          _context.routerHash(), null, data, spk)) {
                    if (_log.shouldWarn())
                        _log.warn("Signature failed in peer test message #1 -> Dropping it * Alice: [" +
                                  aliceRI.getHash().toShortBase64() + ']');
                    // send reject
                    sendRejectToAlice(SSU2Util.TEST_REJECT_BOB_SIGFAIL, data, fromPeer);
                    fromPeer.setLastSendTime(now);
                    return;
                }
                PeerState charlie = _transport.pickTestPeer(CHARLIE, 2, isIPv6, from);
                if (charlie == null) {
                    if (_log.shouldWarn())
                        _log.warn("Selecting the Charlie for a peer test failed -> No peer available" +
                                  " * IPv6: " + (isIPv6 ? "Yes" : "No"));
                    // send reject
                    sendRejectToAlice(SSU2Util.TEST_REJECT_BOB_NO_CHARLIE, data, fromPeer);
                    fromPeer.setLastSendTime(now);
                    return;
                }
                InetAddress aliceIP = fromPeer.getRemoteIPAddress();
                int alicePort = fromPeer.getRemotePort();
                state = new PeerTestState(BOB, null, isIPv6, nonce, now);
                state.setAlice(fromPeer);
                // This is the IP/port we're connected to alice on.
                // not necessarily matching the test IP/port, but it's just for logging.
                // If we need the test ip/port for anything or want to log it, we could change it.
                state.setAlice(aliceIP, alicePort, alice);
                state.setCharlie(charlie.getRemoteIPAddress(), charlie.getRemotePort(), charlie.getRemotePeer());
                state.setReceiveAliceTime(now);
                state.setLastSendTime(now);
                // save alice-signed test data in case we need to send to another charlie
                state.setTestData(data);
                _activeTests.put(lNonce, state);
                // Tracked limitation: there is no retransmit or
                // pick-a-new-Charlie timer. The test is abandoned when
                // MAX_BOB_LIFETIME expires; the Alice-signed test data is
                // kept on the state so a future retry could reuse it.
                new RemoveTest(lNonce, MAX_BOB_LIFETIME);
                // send alice RI to charlie
                if (_log.shouldDebug())
                    _log.debug("Sending Alice's RouterInfo and message #2 to Charlie on " + state);
                // forward to charlie, don't bother to validate signed data
                try {
                    sendRIandPT(aliceRI, -1, alice, data, (PeerState2) charlie, now);
                } catch (IOException ioe) {
                    sendRejectToAlice(SSU2Util.TEST_REJECT_BOB_UNSPEC, data, fromPeer);
                    _activeTests.remove(lNonce);
                }
                break;
            }

            // bob to charlie, in-session
            // If we immediately reject with a TEST_REJECT_CHARLIE code, we do not
            // save the test state; so if Alice or Bob retransmits, we'll do it all again.
            case 2: {
                if (status != 0) {
                    if (_log.shouldWarn())
                        _log.warn("Message #2 status " + status);
                    return;
                }
                // A message #2 carrying no address block leaves testIP null, and
                // getByAddress() throws NPE for null, not the UnknownHostException
                // the block below handles, and every check further down reads it
                if (testIP == null) {
                    _log.warnThrottled("peertest-no-address",
                                       "Peer test message #2 has no address -> Dropping it * From: " +
                                       Addresses.toString(fromIP, fromPort));
                    return;
                }
                InetAddress aliceIP;
                try {
                    aliceIP = InetAddress.getByAddress(testIP);
                } catch (UnknownHostException uhe) {
                    return;
                }
                RouterInfo aliceRI = null;
                SessionKey aliceIntroKey = null;
                int rcode;
                PeerState aps = _transport.getPeerState(h);
                if (!_transport.canTestAsCharlie(isIPv6)) {
                    rcode = SSU2Util.TEST_REJECT_CHARLIE_ADDRESS;
                } else if (aps != null && aps.isIPv6() == isIPv6) {
                    rcode = SSU2Util.TEST_REJECT_CHARLIE_CONNECTED;
                } else if (_transport.getEstablisher().getInboundState(from) != null ||
                           _transport.getEstablisher().getOutboundState(from) != null) {
                    rcode = SSU2Util.TEST_REJECT_CHARLIE_CONNECTED;
                } else if (_context.banlist().isBanlisted(h) ||
                           _context.blocklist().isBlocklisted(testIP)) {
                    rcode = SSU2Util.TEST_REJECT_CHARLIE_BANNED;
                } else if (!TransportUtil.isValidPort(testPort) ||
                          !_transport.isValid(testIP) ||
                         _transport.isTooClose(testIP)) {
                    rcode = SSU2Util.TEST_REJECT_CHARLIE_ADDRESS;
                } else if (_throttle.shouldThrottle(fromIP)) {
                    // Counted on Bob's real address, never on testIP: testIP comes
                    // out of the payload Bob signed, so it is his to choose, and
                    // counting it let one peer spend the allowance another router
                    // needs for its own tests as Alice. Bob's own allowance bounds
                    // how many relays he can drive either way
                    rcode = SSU2Util.TEST_REJECT_CHARLIE_LIMIT;
                } else {
                    // bob should have sent it to us. Don't bother to lookup
                    // remotely if he didn't, or it was out-of-order or lost.
                    aliceRI = _context.netDb().lookupRouterInfoLocally(h);
                    if (aliceRI != null) {
                        // validate signed data
                        SigningPublicKey spk = aliceRI.getIdentity().getSigningPublicKey();
                        if (fromPeer != null && SSU2Util.validateSig(_context, SSU2Util.PEER_TEST_PROLOGUE,
                                                 fromPeer.getRemotePeer(), null, data, spk)) {
                            aliceIntroKey = getIntroKey(getAddress(aliceRI, isIPv6));
                            if (aliceIntroKey != null)
                                rcode = SSU2Util.TEST_ACCEPT;
                            else
                                rcode = SSU2Util.TEST_REJECT_CHARLIE_ADDRESS;
                        } else {
                            if (_log.shouldWarn())
                                _log.warn("Signature failed on peer test message #2 -> Rejecting it * Alice: [" +
                                          aliceRI.getHash().toShortBase64() + ']');
                            rcode = SSU2Util.TEST_REJECT_CHARLIE_SIGFAIL;
                        }
                    } else {
                        // fromPeer.toString() is a multi-line peer-state dump, which
                        // made this a 6-line entry; name the two identities instead.
                        // Reachable from any peer's test message #2, so throttle it.
                        if (_log.shouldWarn())
                            _log.warnThrottled("peertest-no-alice-ri",
                                               "Alice's RouterInfo [" + (h != null ? h.toShortBase64() : "null") +
                                               "] not found for peer test -> Rejecting it"
                                               + "\n* Charlie: [" +
                                               (fromPeer != null ? fromPeer.getRemotePeer().toShortBase64() : "null") +
                                               "] * From: " + from);
                        rcode = SSU2Util.TEST_REJECT_CHARLIE_UNKNOWN_ALICE;
                    }
                }
                if (rcode == SSU2Util.TEST_ACCEPT) {
                    state = new PeerTestState(CHARLIE, fromPeer, isIPv6, nonce, now);
                    state.setAlice(aliceIP, testPort, h);
                    state.setAliceIntroKey(aliceIntroKey);
                    state.setReceiveBobTime(now);
                    state.setLastSendTime(now);
                    _activeTests.put(lNonce, state);
                    new CharlieTimer(lNonce);
                }
                // generate our signed data
                // we sign it even if rejecting, not required though
                SigningPrivateKey spk = _context.keyManager().getSigningPrivateKey();
                if (fromPeer == null) return;
                data = SSU2Util.createPeerTestData(_context, fromPeer.getRemotePeer(), h,
                                                   CHARLIE, nonce, testIP, testPort, spk);
                if (data == null) {
                    if (_log.shouldWarn())
                        _log.warn("Signature failure");
                     if (rcode == SSU2Util.TEST_ACCEPT)
                         _activeTests.remove(lNonce);
                     return;
                }
                try {
                    UDPPacket packet = _packetBuilder2.buildPeerTestToBob(rcode, data, fromPeer);
                    if (_log.shouldDebug())
                        _log.debug("Sending message #3 response " + SSU2Util.testCodeLabel(rcode) +
                                   " nonce " + lNonce + " to " + fromPeer);
                    _transport.send(packet);
                    fromPeer.setLastSendTime(now);
                } catch (IOException ioe) {
                    if (rcode == SSU2Util.TEST_ACCEPT)
                        _activeTests.remove(lNonce);
                    return;
                }
                if (rcode == SSU2Util.TEST_ACCEPT) {
                    // send msg 5
                    if (_log.shouldDebug())
                        _log.debug("Sending message #5 to " + Addresses.toString(testIP, testPort) + " on " + state);
                    long sendId = (nonce << 32) | nonce;
                    long rcvId = ~sendId;
                    // send the same data we sent to Bob
                    UDPPacket packet = _packetBuilder2.buildPeerTestToAlice(aliceIP, testPort,
                                                                  aliceIntroKey, true,
                                                                  sendId, rcvId, data);
                    _transport.send(packet);
                    state.incrementPacketsRelayed();
                    // save charlie-signed test data in case we need to retransmit to alice or bob
                    state.setStatus(rcode);
                    state.setTestData(data);
                }
                break;
            }

            // charlie to bob, in-session
            case 3: {
                if (state == null) return;
                // Message 3 belongs to the Bob role. A state we hold as Charlie
                // sits in the same map, keyed by a nonce the sender chose, and
                // has no Alice peer state at all - it was built from the address
                // and hash inside the message - so the two uses below would
                // dereference null.
                PeerState2 alice = state.getAlice();
                if (alice == null) {
                    if (_log.shouldWarn())
                        _log.warn("Peer test message #3 for a test we are not Bob on -> Dropping it" +
                                  " * Nonce: " + lNonce);
                    return;
                }
                state.setReceiveCharlieTime(now);
                if (status != SSU2Util.TEST_ACCEPT &&
                    now - state.getBeginTime() < MAX_BOB_LIFETIME /  2) {
                    List<Hash> prev = state.getPreviousCharlies();
                    if (prev.size() < 7) {
                        PeerState charlie = _transport.pickTestPeer(CHARLIE, 2, isIPv6, from);
                        if (charlie != null && charlie != fromPeer && !prev.contains(charlie.getRemotePeer())) {
                            Hash aliceHash = alice.getRemotePeer();
                            RouterInfo aliceRI = _context.netDb().lookupRouterInfoLocally(aliceHash);
                            if (aliceRI != null) {
                               try {
                                    state.setCharlie(charlie.getRemoteIPAddress(), charlie.getRemotePort(), charlie.getRemotePeer());
                                    state.setLastSendTime(now);
                                    sendRIandPT(aliceRI, -1, aliceHash, state.getTestData(), (PeerState2) charlie, now);
                                    if (_log.shouldInfo())
                                        _log.info(Log.packRow("Charlie response " + SSU2Util.testCodeLabel(status) +
                                                              " -> Picked a new Charlie",
                                                              charlie.toShortString(),
                                                              state.toShortString()));
                                    break;
                                } catch (IOException ioe) {
                                    // give up
                                }
                            }
                        }
                    }
                }
                if (status != SSU2Util.TEST_ACCEPT && _log.shouldWarn())
                    _log.warn(Log.packRow("Charlie response " + SSU2Util.testCodeLabel(status) +
                                          " -> No more Charlie to choose from",
                                          state.toShortString()));
                state.setLastSendTime(now);
                if (fromPeer == null) return;
                Hash charlie = fromPeer.getRemotePeer();
                RouterInfo charlieRI = (status == SSU2Util.TEST_ACCEPT) ? _context.netDb().lookupRouterInfoLocally(charlie) : null;
                if (charlieRI != null) {
                    if (_log.shouldDebug())
                        _log.debug("Sending Charlie's RouterInfo to Alice on " + state);
                    SigningPublicKey spk = charlieRI.getIdentity().getSigningPublicKey();
                    if (!SSU2Util.validateSig(_context, SSU2Util.PEER_TEST_PROLOGUE,
                                              _context.routerHash(), alice.getRemotePeer(), data, spk) &&
                        _log.shouldWarn())
                        _log.warn("Signature failed on peer test message #3 -> Rejecting it, Charlie [" +
                                  charlieRI.getHash().toShortBase64() + ']');
                } else  {
                    // oh well, maybe alice has it
                    if (status == SSU2Util.TEST_ACCEPT && _log.shouldDebug())
                        _log.debug("No RouterInfo for Charlie [" + charlie.toShortBase64() + "] -> Alice may have it");
                }
                // forward to alice, don't bother to validate signed data.
                // Tracked limitation: the RouterInfo is bundled in the same
                // packet as the test message, so the status can reach Alice
                // before the RI does when the two are routed differently.
                if (_log.shouldDebug())
                    _log.debug("Sending message #4 status " + SSU2Util.testCodeLabel(status) + " to Alice on " + state);
                try {
                    sendRIandPT(charlieRI, status, charlie, data, alice, now);
                    // overwrite alice-signed test data with charlie-signed data in case we need to retransmit
                    state.setStatus(status);
                    state.setSendAliceTime(now);
                    state.setTestData(data);
                    // we should be done, but stick around for possible retx to alice
                } catch (IOException ioe) {
                    _activeTests.remove(lNonce);
                }
                break;
            }

            // bob to alice, in-session
            case 4: {
                PeerTestState test = _currentTest;
                if (test == null || test.getNonce() != nonce) {
                    if (_log.shouldWarn())
                        _log.warn("Peer test message #4 rejected -> Nonce does not match the current test" +
                                  " * Nonce: " + nonce);
                    return;
                }
                test.setReceiveBobTime(now);
                test.setLastSendTime(now);
                RouterInfo charlieRI = null;
                SessionKey charlieIntroKey = null;
                InetAddress charlieIP = null;
                int charliePort = 0;
                PeerState cps = _transport.getPeerState(h);
                if (status != 0) {
                    if (_log.shouldInfo())
                        _log.info("Message #4 status " + SSU2Util.testCodeLabel(status) + ' ' + test);
                    // Tracked limitation: the signature on Charlie's
                    // rejection is not validated, so a spoofed message 4 could
                    // make us record Charlie as unreachable. Status 69 (banned)
                    // is not mapped to a reachability change, and a rejection
                    // is scored without contacting Charlie.
                } else if (cps != null && cps.isIPv6() == isIPv6) {
                    if (_log.shouldInfo())
                        _log.info("Charlie is connected " + test);
                } else if (_transport.getEstablisher().getInboundState(from) != null ||
                           _transport.getEstablisher().getOutboundState(from) != null) {
                    if (_log.shouldInfo())
                        _log.info("Charlie is connecting " + test);
                } else if (_context.banlist().isBanlisted(h)) {
                    if (_log.shouldInfo())
                        _log.info("Test fail ban -> Router: [" + h.toShortBase64() + "]");
                } else {
                    // bob should have sent it to us. Don't bother to lookup
                    // remotely if he didn't, or it was out-of-order or lost.
                    charlieRI = _context.netDb().lookupRouterInfoLocally(h);
                    if (charlieRI != null) {
                        // validate signed data
                        SigningPublicKey spk = charlieRI.getIdentity().getSigningPublicKey();
                        if (SSU2Util.validateSig(_context, SSU2Util.PEER_TEST_PROLOGUE,
                                                 fromPeer != null ? fromPeer.getRemotePeer() : null, _context.routerHash(), data, spk)) {
                            RouterAddress ra = getAddress(charlieRI, isIPv6);
                            if (ra != null) {
                                charlieIntroKey = getIntroKey(ra);
                                if (charlieIntroKey == null && _log.shouldWarn())
                                    _log.warn(failedTestRow("Charlie's IntroKey not found -> Failing the test",
                                                            test, charlieRI.getHash()));
                                byte[] ip = ra.getIP();
                                if (ip != null) {
                                    if (!_transport.isValid(ip) ||
                                        _transport.isTooClose(ip) ||
                                        _context.blocklist().isBlocklisted(ip)) {
                                        if (_log.shouldInfo())
                                            _log.info("Test fail ban/ip " + Addresses.toString(ip));
                                    } else {
                                        try {
                                           charlieIP = InetAddress.getByAddress(ip);
                                            charliePort = ra.getPort();
                                            if (!TransportUtil.isValidPort(charliePort)) {
                                                if (_log.shouldWarn())
                                                    _log.warn(Log.packRow("Charlie's port " + charliePort +
                                                                          " is not valid -> Ignoring the port",
                                                                          test.toShortString(),
                                                                          "Address: " + ra));
                                                charliePort = 0;
                                            }
                                        } catch (UnknownHostException uhe) {
                                           if (_log.shouldWarn())
                                                _log.warn(Log.packRow("Charlie's IP address not found -> " +
                                                                      "Failing the test",
                                                                      test.toShortString(),
                                                                      "Address: " + ra,
                                                                      Log.errorSegment(uhe)));
                                        }
                                    }
                                } else {
                                    // i2pd Bob picks firewalled Charlie, allow it
                                    // but only if B cap is published. i2pd through 0.9.61 would pick address without B cap
                                    // and i2pd charlie would agree without B cap
                                    String caps = ra.getOption(UDPAddress.PROP_CAPACITY);
                                    if (caps != null && caps.indexOf(UDPAddress.CAPACITY_TESTING) >= 0) {
                                    if (_log.shouldWarn())
                                        _log.warn(charlieAddressRow("Charlie's IP address not found -> " +
                                                                    "Allowing it as a firewalled Charlie",
                                                                    test, ra));
                                    charlieIP = PENDING_IP;
                                    charliePort = PENDING_PORT;
                                    } else {
                                        // fail
                                        if (_log.shouldWarn())
                                            _log.warn(charlieAddressRow("Bob picked a Charlie without the B " +
                                                                        "capacity -> Failing the test",
                                                                        test, ra));
                                    }
                                }
                            } else {
                                if (_log.shouldWarn())
                                    _log.warn(failedTestRow("Charlie's address not found -> Failing the test",
                                                            test, charlieRI.getHash()));
                            }
                        } else {
                            if (_log.shouldWarn())
                                _log.warn(failedTestRow("Signature failed on peer test message #4 -> Failing the test",
                                                        test, charlieRI.getHash()));
                        }
                    } else {
                        // Without the RI we can't send msg 6, so we have to stop the test,
                        // but if we did get msg 5 while waiting for the RI,
                        // we can declare success.
                        if (test.getCharlieIP() != null) {
                            if (_log.shouldWarn())
                                _log.warn("Charlie's RouterInfo not found but got msg 5 -> Declaring success " +
                                         test + " * Router: [" + h.toShortBase64() + "]");
                            testComplete();
                            return;
                        }
                        if (_log.shouldWarn())
                            _log.warn("Charlie's RouterInfo not found -> " + test +
                                         " * Router: [" + h.toShortBase64() + "]");
                    }
                }
                if (charlieIntroKey == null || charlieIP == null || charliePort <= 0) {
                    fail();
                    return;
                }
                InetAddress oldIP = test.getCharlieIP();
                if (oldIP == null) {
                    // msg 4 before msg 5
                test.setCharlie(charlieIP, charliePort, h);
                } else if (charlieIP == PENDING_IP) {
                    // dup msg 4 ??
                } else {
                    // msg 4 after msg 5, charlie is not firewalled
                    int oldPort = test.getCharliePort();
                    if (!charlieIP.equals(oldIP)) {
                        if (_log.shouldWarn())
                            _log.warn(charlieMismatchRow("IP", 5, false,
                                                         Addresses.toString(charlieIP.getAddress(),
                                                                            charliePort),
                                                         Addresses.toString(oldIP.getAddress(),
                                                                            oldPort),
                                                         test));
                        // stop here, assume good unless snatted
                        if (!_transport.isSymNatted()) {
                            test.setAliceIPFromCharlie(test.getAliceIP());
                            test.setAlicePortFromCharlie(test.getAlicePort());
                        }
                        testComplete();
                        return;
                    } else if (charliePort != oldPort) {
                        boolean usable = TransportUtil.isValidPort(charliePort);
                        if (_log.shouldWarn())
                            _log.warn(charlieMismatchRow("port", usable ? 4 : 5, usable,
                                                         Addresses.toString(charlieIP.getAddress(),
                                                                            charliePort),
                                                         Addresses.toString(oldIP.getAddress(),
                                                                            oldPort),
                                                         test));
                        if (usable) {
                            // Charlie is symmetric natted or confused about his port, update port and keep going
                            test.setCharlie(charlieIP, charliePort, h);
                        } else {
                            // Don't like charlie's port, stop here, assume good unless symmetric natted
                            if (!_transport.isSymNatted()) {
                                test.setAliceIPFromCharlie(test.getAliceIP());
                                test.setAlicePortFromCharlie(test.getAlicePort());
                            }
                            testComplete();
                            return;
                        }
                    }
                }
                test.setCharlieIntroKey(charlieIntroKey);
                if (test.getReceiveCharlieTime() > 0) {
                    // send msg 6
                    // logged in sendTestToCharlie(); no lock, packet construction
                    // can block and this is a UDP handle thread
                    sendTestToCharlie(test);
                } else {
                    // delay, await msg 5
                    if (_log.shouldDebug())
                        _log.debug("Received message #4 before message #5 on " + test);
                }
                break;
            }

            // charlie to alice, out-of-session
            case 5: {
                PeerTestState test = _currentTest;
                if (test == null || test.getNonce() != nonce) {
                    if (_log.shouldWarn())
                        _log.warn("Peer test message #5 rejected -> Nonce does not match the current test" +
                                  " * Nonce: " + nonce);
                    return;
                }
                if (test.getSendCharlieTime() > 0) {
                    // After sending msg 6, we will ignore any msg 5 received
                    // we ignore completely, including any ip/port mismatch
                    // Do not call setCharlieReceiveTime()
                    if (_log.shouldDebug())
                        _log.debug("Ignoring message #5 after sending message #6, from Charlie " + from + " on " + test);
                    return;
                }
                long prev = test.getReceiveCharlieTime();
                test.setReceiveCharlieTime(now);
                if (prev > 0) {
                    // we ignore completely, including any ip/port mismatch
                    if (_log.shouldDebug())
                        _log.debug("Dup msg 5 from Charlie " + from + " on " + test);
                    return;
                }
                InetAddress charlieIP = test.getCharlieIP();
                if (charlieIP == null) {
                    // msg 5 before msg 4
                    try {
                        test.setCharlie(InetAddress.getByAddress(fromIP), fromPort, null);
                    } catch (UnknownHostException uhe) { /* ignored */ }
                } else if (charlieIP == PENDING_IP) {
                    // msg 5 after msg 4, charlie is firewalled
                    // set charlie's real IP/port
                    try {
                        test.setCharlie(InetAddress.getByAddress(fromIP), fromPort, test.getCharlieHash());
                    } catch (UnknownHostException uhe) { /* ignored */ }
                    // Tracked limitation: if Charlie is symmetric NATed we
                    // will not know it when handling msg 7, so Alice's view of
                    // Charlie's address may be wrong. The IP/port learned here
                    // is the one Bob relayed us and is used as-is.
                } else {
                    // msg 5 after msg 4, charlie is not firewalled
                    byte[] oldIP = charlieIP.getAddress();
                    int oldPort = test.getCharliePort();
                    if (!DataHelper.eq(fromIP, oldIP)) {
                        if (_log.shouldWarn())
                            _log.warn(charlieMismatchRow("IP", 4, false,
                                                         Addresses.toString(oldIP, oldPort),
                                                         Addresses.toString(fromIP, fromPort),
                                                         test));
                        // stop here, assume good unless symmetric natted,
                        // and note that charlie is probably not reachable
                        if (!_transport.isSymNatted()) {
                            test.setAliceIPFromCharlie(test.getAliceIP());
                            test.setAlicePortFromCharlie(test.getAlicePort());
                            _transport.markUnreachable(test.getCharlieHash());
                        }
                        testComplete();
                        return;
                    } else if (fromPort != oldPort) {
                        if (_log.shouldWarn())
                            _log.warn(charlieMismatchRow("port", 5, true,
                                                         Addresses.toString(oldIP, oldPort),
                                                         Addresses.toString(fromIP, fromPort),
                                                         test));
                        // Charlie is snymmetric natted or confused about his port, update port and keep going
                        // TransportUtil.isValidPort(fromPort) already checked at the top
                            test.setCharlie(charlieIP, fromPort, h);
                    }
                }
                // Do NOT set this here, only for msg 7, this is how testComplete() knows we got msg 7
                //test.setAlicePortFromCharlie(testPort);
                try {
                    InetAddress addr = InetAddress.getByAddress(testIP);
                    test.setAliceIPFromCharlie(addr);
                } catch (UnknownHostException uhe) {
                    if (_log.shouldWarn())
                        _log.warn("Charlie reported invalid address for us -> Ignoring it" +
                                  " * From: " + from + Log.errorWords(uhe));
                    _context.statManager().addRateData("udp.testBadIP", 1);
                }
                if (test.getCharlieIntroKey() != null) {
                    // send msg 6
                    // logged in sendTestToCharlie(); no lock, packet construction
                    // can block and this is a UDP handle thread
                    sendTestToCharlie(test);
                } else {
                    // we haven't gotten message 4 yet
                    // We don't know Charlie's hash or intro key, we can't send msg 6 until we do
                    if (_log.shouldDebug())
                        _log.debug("Received message #5 before message #4 on " + test);
                }
                break;
            }

            // alice to charlie, out-of-session
            case 6: {
                if (state == null) return;
                state.setReceiveAliceTime(now);
                state.setLastSendTime(now);
                // Message 6 arrives on the introduction key and its long header
                // carries no MAC, so a source that knows the nonce can replay it
                // and we answer every replay with a message #7. Bounded per test,
                // as the Alice role bounds its own retransmits.
                int relayed = state.incrementPacketsRelayed();
                if (relayed > MAX_RELAYED_PER_TEST_CHARLIE) {
                    _log.warnThrottled("peertest-relay-limit",
                                       "Peer test message #6 exceeds the relay budget -> Dropping it"
                                       + "\n* " + state.toShortString()
                                       + " * Packets relayed: " + relayed);
                    return;
                }
                // send msg 7
                long sendId = (nonce << 32) | nonce;
                long rcvId = ~sendId;
                InetAddress addr = state.getAliceIP();
                int alicePort = state.getAlicePort();
                byte[] aliceIP = addr.getAddress();
                iplen = aliceIP.length;
                data = new byte[12 + iplen];
                data[0] = 2;  // version
                DataHelper.toLong(data, 1, 4, nonce);
                DataHelper.toLong(data, 5, 4, now / 1000);
                data[9] = (byte) (iplen + 2);
                DataHelper.toLong(data, 10, 2, alicePort);
                System.arraycopy(aliceIP, 0, data, 12, iplen);
                // We send this to the source of msg 6, which may be different than aliceIP/alicePort
                if (!DataHelper.eq(aliceIP, fromIP)) {
                    try {
                        addr = InetAddress.getByAddress(fromIP);
                    } catch (UnknownHostException uhe) {
                        return;
                    }
                }
                if (_log.shouldDebug())
                    _log.debug("Sending messsage #7 to Alice at " + Addresses.toString(fromIP, fromPort) + " on " + state);
                UDPPacket packet = _packetBuilder2.buildPeerTestToAlice(addr, fromPort,
                                                                        state.getAliceIntroKey(), false,
                                                                        sendId, rcvId, data);
                _transport.send(packet);
                // we should be done, but stick around in case we get a retransmitted msg 6
                //_activeTests.remove(lNonce);
                if (addrBlockIP != null) {
                    if (_transport.isValid(addrBlockIP) &&
                        TransportUtil.isValidPort(addrBlockPort)) {
                        RouterAddress ra = _transport.getCurrentExternalAddress(isIPv6);
                        if (ra != null && (addrBlockPort != ra.getPort() || !DataHelper.eq(addrBlockIP, ra.getIP()))) {
                            // Collapsed per claimed address, and the test named by its
                            // nonce, role and family rather than by its whole state: the row
                            // used to append toString() behind a one-line finding, and that
                            // dump is the participants' addresses, wall-clock start times and
                            // the entire Bob peer state.
                            _log.warnThrottled(aliceAddressKey(addrBlockIP, addrBlockPort),
                                               aliceAddressRow(Addresses.toString(addrBlockIP, addrBlockPort),
                                                               Addresses.toString(ra.getIP(), ra.getPort()),
                                                               state));
                        }
                        // We already call externalAddressReceived() for every outbound connection from EstablishmentManager
                        // and we don't do SNAT detection there
                        // _transport.externalAddressReceived(state.getAliceHash(), addrBlockIP, addrBlockPort)
                    } else {
                        _log.warnThrottled(aliceAddressKey(addrBlockIP, addrBlockPort),
                                           invalidAliceAddressRow(Addresses.toString(addrBlockIP, addrBlockPort),
                                                                  state));
                        // Tracked limitation: Alice is not banned or recorded.
                        // The claim arrives unauthenticated, so banning on it
                        // would let any peer ban any other. The warning and the
                        // existing SNAT-detection counters are the only
                        // consequences.
                    }
                }
                break;
            }

            // charlie to alice, out-of-session
            case 7: {
                PeerTestState test = _currentTest;
                if (test == null || test.getNonce() != nonce) {
                    if (_log.shouldWarn())
                        _log.warn("Peer test message #7 rejected -> Nonce does not match the current test" +
                                  " * Nonce: " + nonce);
                    return;
                }
                if (test.getReceiveBobTime() <= 0) {
                    // can't happen, we can't send msg 6 w/o msg 4
                    if (_log.shouldWarn())
                        _log.warn("Peer test message #7 arrived with no message #4 -> Completing the test" +
                                  test);
                    testComplete();
                    return;
                }
                if (test.getReceiveCharlieTime() <= 0) {
                    // ENABLE_SSU2_SYMNAT_TEST only, msg 5 not received
                    if (_log.shouldWarn())
                        _log.warn("Got msg 7 w/o msg 5 from Charlie " + from + " on " + test);
                    // Do additional mismatch checks here, since we don't have msg 5.
                    InetAddress charlieIP = test.getCharlieIP();
                    // should always be non-null
                    if (charlieIP != null) {
                        // compare msg 4 IP/port to msg 7 IP/port
                        byte[] oldIP = charlieIP.getAddress();
                        int oldPort = test.getCharliePort();
                        if (fromPort != oldPort || !DataHelper.eq(fromIP, oldIP)) {
                            // If Charlie is confused or symmetric natted, we don't want to become symmetric natted ourselves.
                            if (_log.shouldWarn())
                                _log.warn("Charlie IP/port mismatch, msg 4: " + Addresses.toString(oldIP, oldPort) +
                                          ", msg 7: " + Addresses.toString(fromIP, fromPort) + " on " + test);
                            fail();
                            return;
                        }
                    }
                    // OK, here we go with the snat test
                }
                // this is our second charlie, yay!
                // Do NOT set this here, this is only for msg 5
                //test.setReceiveCharlieTime(now);
                // i2pd did not send address block in msg 7 until 0.9.57
                // Do basic validation of address block IP/port.
                boolean bad = false;
                if (addrBlockIP != null) {
                    if (_transport.isValid(addrBlockIP)) {
                        try {
                            InetAddress addr = InetAddress.getByAddress(addrBlockIP);
                            test.setAliceIPFromCharlie(addr);
                        } catch (UnknownHostException uhe) { /* ignored */ }
                    } else {
                        bad = true;
                    }
                } else {
                    // assume good
                    test.setAliceIPFromCharlie(test.getAliceIP());
                }
                if (!bad && addrBlockPort != 0) {
                    if (addrBlockPort >= 1024) {
                        // use the IP/port from the address block
                        test.setAlicePortFromCharlie(addrBlockPort);
                    } else {
                        bad = true;
                    }
                } else if (!_transport.isSymNatted()) {
                    // assume good if we aren't symmetric natted
                    test.setAlicePortFromCharlie(test.getAlicePort());
                }
                if (bad) {
                    if (_log.shouldWarn())
                        _log.warn("Charlie said we had an invalid IP/port: " +
                                  Addresses.toString(addrBlockIP, addrBlockPort) + " on " + test);
                    _context.statManager().addRateData("udp.testBadIP", 1);
                    // Tracked limitation: Charlie is not banned or recorded.
                    // The claim arrives unauthenticated, so banning on it would
                    // let any peer ban any other; only the counter is fed.
                    // complete test without setting AliceIPFromCharlie or AlicePortFromCHarlie,
                    // the result will be OK
                } else if (addrBlockIP == null) {
                    // Charlie sent no Address block at all - i2pd did not send one
                    // until 0.9.57 - so the values above are our own, filled in as
                    // "assume good". There is nothing here to compare them against,
                    // and comparing the absent block against the test read as both
                    // IP and port having changed: it marked Charlie unreachable for
                    // omitting a block that was never required.
                } else {
                    // More sanity checks here.
                    // we compare to the test address,
                    // however our address may have changed during the test
                    Hash charlieHash = test.getCharlieHash();
                    boolean portok = addrBlockPort == test.getAlicePort();
                    boolean IPok = DataHelper.eq(addrBlockIP, test.getAliceIP().getAddress());
                    if (!portok || !IPok) {
                            if (_log.shouldWarn())
                                _log.warn("Charlie said we had a different IP/port: " +
                                          Addresses.toString(addrBlockIP, addrBlockPort) + " on " + test);
                        if (test.getReceiveCharlieTime() > 0) {
                            // if we did get msg 5, it's almost impossible for us to be symmetric natted.
                            // It's much more likely that Charlie is symmetric natted.
                            // However, our temporary IPv6 IP could have changed.
                            // testComplete() will deal with it
                            if (IPok) {
                                // Port different. Charlie probably symmetric natted.
                                // The result will be OK
                                // Note that charlie is probably not reachable
                                if (charlieHash != null)
                                    _transport.markUnreachable(charlieHash);
                                // Reset port so testComplete() will return success.
                                test.setAlicePortFromCharlie(test.getAlicePort());
                                // set bad so we don't call externalAddressReceived()
                                bad = true;
                            } else if (portok) {
                                // Our IP changed?
                                // The result will be SNAT
                                // we will call externalAddressReceived()
                            } else {
                                // Both IP and port changed, don't trust it
                                // The result will be OK
                                // Note that charlie is probably not reachable
                                if (charlieHash != null)
                                    _transport.markUnreachable(charlieHash);
                                // Reset IP and port so testComplete() will return success.
                                test.setAliceIPFromCharlie(test.getAliceIP());
                                test.setAlicePortFromCharlie(test.getAlicePort());
                                // set bad so we don't call externalAddressReceived()
                                bad = true;
                            }
                        } else {
                            // ENABLE_SSU2_SYMNAT_TEST only, msg 5 not received
                            // If we did not get msg 5, hard to say which of us is to blame.
                            // the result will be SNAT
                            // we will call externalAddressReceived()
                            // Let UDPTransport figure it out.
                        }
                    }
                    // We already call externalAddressReceived() for every outbound connection from EstablishmentManager
                    // but we can use this also to update our address faster.
                    // A message with no address block told us nothing about it.
                    if (!bad && addrBlockIP != null && charlieHash != null)
                        _transport.externalAddressReceived(charlieHash, fromIP, addrBlockIP, addrBlockPort);
                }
                testComplete();
                break;
            }

            default:
                return;
        }
    }

    /**
     * <p>Send reject to Alice. We are Bob. SSU2 only.
     *
     * @param reason reject reason code to send
     * @param data received peer test data echoed in the reject
     * @param alice peer state to send the reject to
     * @since 0.9.57
     */
    private void sendRejectToAlice(int reason, byte[] data, PeerState2 alice) {
        try {
            UDPPacket packet = _packetBuilder2.buildPeerTestToAlice(reason, Hash.FAKE_HASH, data, alice);
            _transport.send(packet);
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Get an address out of a RI. SSU2 only.
     *
     * @param ri the router info to pick an address from
     * @param isIPv6 true to look for IPv6 addresses, false for IPv4
     * @return address or null
     * @since 0.9.54
     */
    private RouterAddress getAddress(RouterInfo ri, boolean isIPv6) {
        List<RouterAddress> addrs = _transport.getTargetAddresses(ri);
        return getAddress(addrs, isIPv6);
    }

    /**
     * <p>Get an address out of a list of addresses. SSU2 only.
     *
     * @param addrs the list of addresses
     * @param isIPv6 whether to look for IPv6 addresses
     * @return address or null
     * @since 0.9.55
     */
    static RouterAddress getAddress(List<RouterAddress> addrs, boolean isIPv6) {
        RouterAddress ra = null;
        for (RouterAddress addr : addrs) {
            // an SSU address with no "s" option is not reachable as SSU2
            if (addrs.size() > 1 && addr.getTransportStyle().equals("SSU") && addr.getOption("s") == null)
                continue;
            String host = addr.getHost();
            if (host == null)
                host = "";
            String caps = addr.getOption(UDPAddress.PROP_CAPACITY);
            if (caps == null)
                caps = "";
            if (isIPv6) {
                if (!host.contains(":") && !caps.contains(TransportImpl.CAP_IPV6))
                    continue;
            } else {
                if (!host.contains(".") && !caps.contains(TransportImpl.CAP_IPV4))
                    continue;
            }
            // skip bogus addresses
            byte[] ip = addr.getIP();
            if (ip != null && !TransportUtil.isPubliclyRoutable(ip, true))
                continue;
            ra = addr;
            break;
        }
        return ra;
    }

    /**
     * <p>Get an intro key out of an address. SSU2 only.
     *
     * @param ra the router address
     * @return the intro key or null
     * @since 0.9.54, pkg private since 0.9.55 for IntroManager
     */
    static SessionKey getIntroKey(RouterAddress ra) {
        if (ra == null)
            return null;
        String siv = ra.getOption("i");
        if (siv == null)
            return null;
        byte[] ik = Base64.decode(siv);
        if (ik == null)
            return null;
        // The option comes out of a remote RouterInfo, and SessionKey rejects any
        // other size, so a short key from a hostile or buggy peer would throw.
        if (ik.length != SessionKey.KEYSIZE_BYTES)
            return null;
        return new SessionKey(ik);
    }

    /**
     * <p>When we are Bob or Charlie: forget Charlie's nonce after a short while.
     */
    private class RemoveTest extends SimpleTimer2.TimedEvent {
        /** <p>The nonce the reply must carry. */
        private final Long _nonce;

        /**
         * <p>Schedules itself.
         *
         * @param nonce the test whose nonce should be forgotten
         * @param delay ms to wait before expiring the test
         */
        public RemoveTest(Long nonce, long delay) {
            super(_context.simpleTimer2());
            _nonce = nonce;
            schedule(delay);
        }

        /**
         * <p>Expire the test. A code is not sent to Alice when Charlie never
         * answered: the test is simply dropped, and Alice's own test timeout
         * decides the outcome.
         */
        public void timeReached() {
            _activeTests.remove(_nonce);
        }
    }

    /**
     * <p>SSU 2 Charlie only.
     * Retransmit msg 5 if necessary, and then
     * forget about charlie's nonce after a short while.
     *
     * @since 0.9.57
     */
    private class CharlieTimer extends SimpleTimer2.TimedEvent {
        /** <p>The nonce the failure reply must carry. */
        private final Long _nonce;

        /**
         * <p>Schedules itself.
         *
         * @param nonce the peer test to retransmit for when the timer fires
         */
        public CharlieTimer(Long nonce) {
            super(_context.simpleTimer2());
            _nonce = nonce;
            schedule(RESEND_TIMEOUT);
        }

        public void timeReached() {
            PeerTestState state = _activeTests.get(_nonce);
            if (state == null)
                return;
            long now = _context.clock().now();
            long remaining = state.getBeginTime() + MAX_CHARLIE_LIFETIME - now;
            if (remaining <= 0) {
                if (_log.shouldDebug())
                    _log.debug("Expired as Charlie on " + state);
                _activeTests.remove(_nonce);
                return;
            }
            if (state.getReceiveAliceTime() > 0) {
                // got msg 6, no more need to retx msg 5
                reschedule(remaining);
                return;
            }

            // Every path re-arms, including a pass that throws. Nothing else
            // expires a Charlie entry - RemoveTest is armed for Bob only - so a
            // timer that stops here would strand the test, the peer states it
            // holds and its signed data until shutdown
            byte[] testData = state.getTestData();
            if (testData == null) {
                // Message 3 has not been handled far enough to have anything to
                // relay, and a block built around a null payload throws
                reschedule(Math.min(RESEND_TIMEOUT, remaining));
                return;
            }
            try {
                // retransmit at 4/8/12 sec, no backoff
                if (_log.shouldDebug())
                    _log.debug("Resending message #5 to Alice on " + state);
                long nonce = _nonce.longValue();
                long sendId = (nonce << 32) | nonce;
                long rcvId = ~sendId;
                // send the same data we sent to Bob
                UDPPacket packet = _packetBuilder2.buildPeerTestToAlice(state.getAliceIP(), state.getAlicePort(),
                                                                        state.getAliceIntroKey(), true,
                                                                        sendId, rcvId, testData);
                _transport.send(packet);
                state.incrementPacketsRelayed();
                state.setLastSendTime(now);
            } catch (RuntimeException re) {
                if (_log.shouldWarn())
                    _log.warn("Retransmitting the peer test as Charlie failed -> Trying again later"
                              + "\n* Error: " + DataHelper.messageOf(re));
            }
            reschedule(Math.min(RESEND_TIMEOUT, remaining));
        }
    }

    /**
     * <p>Send RI and Peer Test. SSU2 only. We are Bob.
     * <p>
     * Msg 2 Bob to Charlie with Alice's RI
     * Msg 4 Bob to Alice with Charlie's RI.
     *
     * @param ri may be null, but hopefully not
     * @param status -1 for msg 2, nonnegative for msg 4
     * @param hash alice for msg 2, charlie for msg 4
     * @param data signed peer test data
     * @param to charlie for msg 2, alice for msg 4
     * @param now the current time in ms for packet expiration
     * @throws IOException if to peer is dead
     * @since 0.9.57
     */
    private void sendRIandPT(RouterInfo ri, int status, Hash hash, byte[] data, PeerState2 to, long now) throws IOException {
        boolean delay = false;
        SSU2Payload.RIBlock riblock = null;
        if (ri != null) {
            // See if the RI will compress enough to fit in the peer test packet,
            // as this makes everything go smoother and faster.
            // Overhead total is 183 via IPv4, 203 via IPv6 (w/ IPv4 addr in data)
            // Overhead total is 195 via IPv4, 215 via IPv6 (w/ IPv6 addr in data)
            int avail = to.getMTU() -
                        ((to.isIPv6() ? PacketBuilder2.MIN_IPV6_DATA_PACKET_OVERHEAD : PacketBuilder2.MIN_DATA_PACKET_OVERHEAD) +
                         SSU2Payload.BLOCK_HEADER_SIZE +     // peer test block header
                         3 +                                 // peer test block msgnum/code/flag
                         Hash.HASH_LENGTH +                  // peer test block hash
                         data.length +                       // peer test block signed data
                         SSU2Payload.BLOCK_HEADER_SIZE +     // RI block header
                         2                                   // RI block flag/frag bytes
                        );
            byte[] info = ri.toByteArray();
            byte[] gzipped = DataHelper.compress(info, 0, info.length, DataHelper.MAX_COMPRESSION);
            if (_log.shouldDebug())
                _log.debug("RouterInfo: " + info.length + " bytes uncompressed, " + gzipped.length +
                           " compressed, MTU " + to.getMTU() + ", available " + avail);
            boolean gzip = gzipped.length < info.length;
            if (gzip)
                info = gzipped;
            if (info.length <= avail) {
                riblock = new SSU2Payload.RIBlock(info,  0, info.length, false, gzip, 0, 1);
            } else {
                DatabaseStoreMessage dbsm = new DatabaseStoreMessage(_context);
                dbsm.setEntry(ri);
                dbsm.setMessageExpiration(now + 10*1000);
                _transport.send(dbsm, to);
                delay = true;
            }
        }
        UDPPacket packet;
        if (status < 0)
            packet = _packetBuilder2.buildPeerTestToCharlie(hash, data, riblock, to);
        else
            packet = _packetBuilder2.buildPeerTestToAlice(status, hash, data, riblock, to);
        // delay because dbsm is queued, we want it to get there first
        if (delay)
            new DelaySend(packet, 100);
        else
           _transport.send(packet);
        to.setLastSendTime(now);
    }

    /**
     * <p>Simple fix for RI getting there before PeerTest.
     * SSU2 only. We are Bob, for delaying msg sent after RI to Alice or Charlie.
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
     * <p>The bare cause from a netdb store rejection, stripped of the
     * "Invalid NetDbStore attempt" wrapper, capability flags and router ID.
     *
     * @param iae the rejection from the netdb
     * @return the cause, for log output
     * @since 0.9.71+
     */
    private static String storeFailCause(IllegalArgumentException iae) {
        String reason = iae.getMessage();
        if (reason == null)
            return "Unknown";
        String prefix = "Invalid NetDbStore attempt - ";
        if (reason.startsWith(prefix))
            reason = reason.substring(prefix.length());
        int arrow = reason.indexOf(" -> ");
        if (arrow > 0)
            reason = reason.substring(arrow + 4);
        return reason;
    }

    /** <p>Collects the payloads of one peer test reply. */
    private class PTCallback implements SSU2Payload.PayloadCallback {
        /** <p>The host the reply came from. */
        private final RemoteHostId _from;
        /** <p>When the reply arrived. */
        public long _timeReceived;
        /** <p>Alice's IP as seen by the peer. */
        public byte[] _aliceIP;
        /** <p>Alice's port as seen by the peer. */
        public int _alicePort;

        /**
         * <p>Prepares to collect one peer test reply.
         *
         * @param from the host the reply comes from
         */
        public PTCallback(RemoteHostId from) {
            _from = from;
        }

        public void gotDateTime(long time) {
            _timeReceived = time;
        }

        public void gotOptions(byte[] options, boolean isHandshake) {
            // No-op - intentionally empty
        }

        public void gotRI(RouterInfo ri, boolean isHandshake, boolean flood) {
            if (ri.getPublished() < 0) {
                if (_log.shouldWarn()) {
                    _log.warn("Invalid publication date in RouterInfo [" +
                              ri.getIdentity().calculateHash().toShortBase64() + "] -> Banning");
                }
                return;
            }
            try {
                Hash h = ri.getHash();
                if (h.equals(_context.routerHash()))
                    return;
                _context.netDb().store(h, ri);
                // ignore flood request
            } catch (IllegalArgumentException iae) {
                if (_log.shouldInfo())
                    _log.info("RouterInfo store fail -> " + storeFailCause(iae));
            }
        }

        public void gotRIFragment(byte[] data, boolean isHandshake, boolean flood, boolean isGzipped, int frag, int totalFrags) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotAddress(byte[] ip, int port) {
            _aliceIP = ip;
            _alicePort = port;
        }

        public void gotRelayTagRequest() {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotRelayTag(long tag) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotRelayRequest(byte[] data) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotRelayResponse(int status, byte[] data) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotRelayIntro(Hash aliceHash, byte[] data) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotPeerTest(int msg, int status, Hash h, byte[] data) {
            receiveTest(_from, null, msg, status, h, data, _aliceIP, _alicePort);
        }

        public void gotToken(long token, long expires) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotI2NP(I2NPMessage msg) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotFragment(byte[] data, int off, int len, long messageId,int frag, boolean isLast) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotACK(long ackThru, int acks, byte[] ranges) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotTermination(int reason, long count) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotPathChallenge(RemoteHostId from, byte[] data) {
            throw new IllegalStateException("Bad block in PT");
        }

        public void gotPathResponse(RemoteHostId from, byte[] data) {
            throw new IllegalStateException("Bad block in PT");
        }
    }
}
