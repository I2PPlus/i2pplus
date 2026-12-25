package net.i2p.router.transport.udp;

import static net.i2p.router.transport.TransportUtil.IPv6Config.*;
import static net.i2p.router.transport.udp.PeerTestState.Role.*;

import java.util.concurrent.atomic.AtomicLong;
import net.i2p.data.DataHelper;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

    /**
     * <p>Initiate a test (we are Alice).
     *
     * @since 0.9.30 moved out of UDPTransport
     */
    class PeerTestEvent extends SimpleTimer2.TimedEvent {
    /** <p>Router context. */
    private final RouterContext _context;
    /** <p>Class logger. */
    private final Log _log;
    /** <p>UDP transport. */
    private final UDPTransport _transport;
    /** <p>Peer test manager. */
    private final PeerTestManager _testManager;

    /** <p>Whether this event is active, guarded by {@link #_stateLock}. */
    private boolean _alive;
    /** <p>When we last tested our reachability. */
    private final AtomicLong _lastTested = new AtomicLong();
    /** <p>When we last tested our IPv6 reachability. */
    private final AtomicLong _lastTestedV6 = new AtomicLong();
    /** <p>No test is forced - the value of _forceRun when neither family is queued. */
    static final int NO_FORCE = 0;
    /** <p>Run an IPv4 reachability test as soon as the interval allows. */
    static final int FORCE_IPV4 = 1;
    /** <p>Run an IPv6 reachability test as soon as the interval allows. */
    static final int FORCE_IPV6 = 2;
    /** <p>Force run flags, a bitwise OR of the two FORCE_ values, guarded by {@link #_stateLock}. */
    private int _forceRun;
    /** <p>Whether the last test was IPv6, guarded by {@link #_stateLock}. */
    private boolean _lastTestIPv6 = true;
    /**
     * <p>Periodic test interval in ms - a family is re-tested no sooner than this.
     */
    static final int TEST_FREQUENCY = 5*60*1000;
    /**
     * <p>Minimum gap between two tests of one family in ms. Must be greater than
     * PeerTestManager.MAX_TEST_TIME, or a forced test of the same family could
     * start while the previous one is still running.
     */
    static final int MIN_TEST_FREQUENCY = 45*1000;
    /** <p>{@link #selectTest} runs no test - nothing is due and nothing is forced. */
    static final int TEST_NONE = -1;
    /** <p>{@link #selectTest} runs the IPv4 reachability test. */
    static final int TEST_V4 = 0;
    /** <p>{@link #selectTest} runs the IPv6 reachability test. */
    static final int TEST_V6 = 1;
    /**
     * <p>Lock for this event's own fields, deliberately not the object monitor.
     * <p>The manager reaches us (forceRunSoon) while holding the PeerTestManager
     * monitor, and we reach the manager (runTest) from this event's timer, so a
     * monitor shared with the timer machinery is an ABBA cycle: two SimpleTimer2
     * workers wedge with the test never cleared. Nothing taken under this lock
     * takes any other lock, and every schedule, reschedule or cancel of the
     * timer happens outside it.
     */
    private final Object _stateLock = new Object();

    /** <p>Property to disable peer test. */
    private static final String PROP_DISABLE_PEER_TEST = "i2np.udp.disablePeerTest";

    /**
     * <p>Peer test event.
     *
     * @param ctx the router context supplying the clock and the timer this
     *            event is scheduled on
     * @param udp the transport supplying Bob peer candidates and the
     *            configured firewalled state
     * @param ptmgr the manager that runs the reachability test against the
     *              chosen peer
     */
    PeerTestEvent(RouterContext ctx, UDPTransport udp, PeerTestManager ptmgr) {
        super(ctx.simpleTimer2());
        _context = ctx;
        _log = ctx.logManager().getLog(PeerTestEvent.class);
        _transport = udp;
        _testManager = ptmgr;
    }

    /** <p>Run a reachability test if due, then reschedule. */
    @Override
    public void timeReached() {
        // Read the transport's configuration before taking our lock, so the lock
        // stays a leaf, decide under the lock, then run the test outside it:
        // runTest() takes the PeerTestManager monitor, which is the other half of
        // the cycle described on _stateLock.
        boolean v4Firewalled = _transport.isIPv4Firewalled();
        boolean v6Firewalled = _transport.isIPv6Firewalled();
        boolean hasIPv6 = _transport.hasIPv6Address();
        boolean ipv6Only = _transport.getIPv6Config() == IPV6_ONLY;
        long now = _context.clock().now();
        int test;
        synchronized (_stateLock) {
            if (shouldTest(v4Firewalled, v6Firewalled)) {
                test = selectTest(_forceRun, now - _lastTested.get(), now - _lastTestedV6.get(),
                                  v4Firewalled, v6Firewalled, _lastTestIPv6, hasIPv6, ipv6Only);
                if (test != TEST_NONE) {
                    _lastTestIPv6 = test == TEST_V6;
                    // Cleared before running, so a test that finds no peers is not
                    // forced over and over
                    _forceRun &= ~(test == TEST_V6 ? FORCE_IPV6 : FORCE_IPV4);
                } else if (_log.shouldDebug()) {
                    _log.debug("Peer test timer fired -> No test run" +
                               "\n* Last IPv4 test: " + lastTestAge(_lastTested.get(), now) +
                               "\n* Last IPv6 test: " + lastTestAge(_lastTestedV6.get(), now));
                }
            } else {
                test = TEST_NONE;
            }
        }
        if (test != TEST_NONE)
            runTest(test == TEST_V6);
        long delay;
        boolean alive;
        synchronized (_stateLock) {
            alive = _alive;
            if (_forceRun != NO_FORCE) {
                // we still have the other v4/v6 to test, or the forced family is
                // not past the minimum interval yet - wake when it becomes
                // eligible rather than a whole interval later, or the delay the
                // caller asked for is not kept
                delay = forceDelay(_forceRun, now - _lastTested.get(), now - _lastTestedV6.get());
            } else {
                delay = (TEST_FREQUENCY * 3L / 4) + _context.random().nextInt(TEST_FREQUENCY / 4);
                // if we have 2 addresses, give IPv6 a chance also
                if (hasIPv6 && !ipv6Only)
                    delay /= 2;
            }
        }
        if (alive) {
            if (_log.shouldDebug())
                _log.debug("Rescheduling test to run in " + DataHelper.formatDuration(delay));
            schedule(delay);
        }
    }

    /**
     * <p>Which reachability test the timer should run, if any.
     * <p>A forced test for a family that is not configured firewalled and is past
     * the minimum interval comes first, then the periodic test for the family we
     * did not test last, then the other family, so one family never starves the
     * other. IPv6 is chosen only if we have an address for it, and IPv4 only if
     * IPv6 is not the only configured family.
     *
     * @param forceRun the force flags, a bitwise OR of FORCE_IPV4 and FORCE_IPV6
     * @param sinceV4 ms since the last IPv4 test
     * @param sinceV6 ms since the last IPv6 test
     * @param v4Firewalled true if IPv4 is configured firewalled
     * @param v6Firewalled true if IPv6 is configured firewalled
     * @param preferV4 true if the last test was IPv6, so IPv4 goes first
     * @param hasIPv6 true if we have a usable IPv6 address
     * @param ipv6Only true if IPv6 is the only usable family
     * @return TEST_V4, TEST_V6 or TEST_NONE
     * @since 0.9.72+
     */
    static int selectTest(int forceRun, long sinceV4, long sinceV6, boolean v4Firewalled,
                          boolean v6Firewalled, boolean preferV4, boolean hasIPv6, boolean ipv6Only) {
        if (!v4Firewalled && (forceRun & FORCE_IPV4) != 0 && sinceV4 >= MIN_TEST_FREQUENCY)
            return TEST_V4;
        if (!v6Firewalled && (forceRun & FORCE_IPV6) != 0 && hasIPv6 && sinceV6 >= MIN_TEST_FREQUENCY)
            return TEST_V6;
        if (preferV4 && !v4Firewalled && sinceV4 >= TEST_FREQUENCY && !ipv6Only)
            return TEST_V4;
        if (!v6Firewalled && hasIPv6 && sinceV6 >= TEST_FREQUENCY)
            return TEST_V6;
        if (!preferV4 && !v4Firewalled && sinceV4 >= TEST_FREQUENCY && !ipv6Only)
            return TEST_V4;
        return TEST_NONE;
    }

    /**
     * <p>How long to wait before the next pass while a forced test is still
     * pending. A family forced less than the minimum interval after its last test
     * is skipped by {@link #selectTest}, and waiting a whole interval from then on
     * would miss the deadline the caller asked for - so wake as soon as that
     * family is eligible, and never later than one interval.
     *
     * @param forceRun the force flags still pending
     * @param sinceV4 ms since the last IPv4 test
     * @param sinceV6 ms since the last IPv6 test
     * @return the delay in ms, above zero and no more than one minimum interval
     * @since 0.9.72+
     */
    static long forceDelay(int forceRun, long sinceV4, long sinceV6) {
        long delay = MIN_TEST_FREQUENCY;
        if ((forceRun & FORCE_IPV4) != 0 && sinceV4 < MIN_TEST_FREQUENCY)
            delay = Math.min(delay, MIN_TEST_FREQUENCY - sinceV4);
        if ((forceRun & FORCE_IPV6) != 0 && sinceV6 < MIN_TEST_FREQUENCY)
            delay = Math.min(delay, MIN_TEST_FREQUENCY - sinceV6);
        return delay;
    }

    /**
     * <p>How long ago a family was last tested, for a row a reader can scan
     * without arithmetic.
     * <p>An epoch timestamp renders as 1970 for a family that has never been
     * tested, which reads as long ago rather than never.
     *
     * @param lastTested the time of the last test of that family, 0 if never
     * @param now the current time
     * @return the age as a duration, or the word never
     * @since 0.9.72+
     */
    private static String lastTestAge(long lastTested, long now) {
        return lastTested <= 0 ? "never" : DataHelper.formatDuration(now - lastTested);
    }

    /**
     * <p>The forced families in words, for a row that would otherwise print a
     * pair of bit flags.
     *
     * @param forceRun the force flags, a bitwise OR of FORCE_IPV4 and FORCE_IPV6
     * @return prose naming what is queued, never null
     * @since 0.9.72+
     */
    private static String forceWords(int forceRun) {
        if (forceRun == NO_FORCE)
            return "neither";
        if ((forceRun & FORCE_IPV4) != 0 && (forceRun & FORCE_IPV6) != 0)
            return "IPv4 and IPv6";
        return (forceRun & FORCE_IPV4) != 0 ? "IPv4" : "IPv6";
    }

    /**
     * <p>Just to consolidate the logging.
     * @since 0.9.57
     */
    @Override
    public void reschedule(long delay) {
        if (_log.shouldDebug()) {
            int forced;
            synchronized (_stateLock) {
                forced = _forceRun;
            }
            _log.debug("Peer test rescheduled -> Forced: " + forceWords(forced) +
                       " * Delay: " + DataHelper.formatDuration(delay));
        }
        super.reschedule(delay);
    }

    /**
     * <p>Run a test with Bob. Takes no lock: the manager's monitor is taken by
     * its runTest(), and must not be nested inside ours.
     * <p>When there is no Bob to test with, that is usually just a shortage of
     * peers and nothing is reported. When the family is also silent inbound and
     * the router has been up a while, the test cannot fail for any other reason
     * and the family is reported firewalled - otherwise a broken IPv6 sits at
     * UNKNOWN forever, with no test ever able to say what is wrong with it.
     *
     * @param isIPv6 true for IPv6
     */
    private void runTest(boolean isIPv6) {
        PeerState bob = _transport.pickTestPeer(BOB, 0, isIPv6, null);
        if (bob != null) {
            if (_log.shouldInfo())
                _log.info("Running periodic test with Bob: " + bob);
            boolean started = _testManager.runTest(bob);
            if (started)
                setLastTested(isIPv6);
        } else if (_transport.noPeersMeansFirewalled(isIPv6)) {
            // Only the family under test is asserted; Status.merge() carries the
            // other half of the status over from the current one.
            Status status = isIPv6 ? Status.IPV4_UNKNOWN_IPV6_FIREWALLED
                                   : Status.IPV4_FIREWALLED_IPV6_UNKNOWN;
            if (_log.shouldWarn())
                _log.warn("Peer test found no peer to test with -> Reporting " +
                          (isIPv6 ? "IPv6" : "IPv4") + " as firewalled");
            _transport.setReachabilityStatus(status, isIPv6);
        } else if (_log.shouldWarn()) {
            _log.warn("Peer test skipped -> No peer available to act as Bob * IPv6: " + isIPv6);
        }
    }

    /**
     * <p>Run within the next 45 seconds at the latest.
     * @param isIPv6 true to test IPv6 reachability, false to test IPv4
     * @since 0.9.13
     */
    public void forceRunSoon(boolean isIPv6) {
        forceRunSoon(isIPv6, MIN_TEST_FREQUENCY);
    }

    /**
     * <p>Run within the specified time at the latest.
     * <p>The flag is set even once the event is dead, so a test forced during a
     * transport restart is still picked up; only the reschedule is skipped, since
     * rescheduling a cancelled event would start the timer again.
     *
     * @param isIPv6 true to test IPv6 reachability, false to test IPv4
     * @param delay milliseconds to wait before the test runs
     * @since 0.9.39
     */
    public void forceRunSoon(boolean isIPv6, long delay) {
        if (!isIPv6 && _transport.isIPv4Firewalled())
            return;
        if (isIPv6 && _transport.isIPv6Firewalled())
            return;
        boolean alive;
        synchronized (_stateLock) {
            _forceRun |= isIPv6 ? FORCE_IPV6 : FORCE_IPV4;
            alive = _alive;
        }
        // Outside the lock - reschedule() takes the timer's own monitor
        if (alive)
            reschedule(delay);
    }

    /**
     * <p>Run within the next 5 seconds at the latest.
     * @param isIPv6 true to test IPv6 reachability, false to test IPv4
     * @since 0.9.13
     */
    public void forceRunImmediately(boolean isIPv6) {
        forceRunSoon(isIPv6, 5*1000L);
    }

    /**
     * <p>Caller MUST also call schedule(), {@link #reschedule},
     * {@link #forceRunSoon}, or forceRunImmediately().
     * @param isAlive true keeps the event scheduled for later tests, false
     * cancels it
     */
    public void setIsAlive(boolean isAlive) {
        synchronized (_stateLock) {
            _alive = isAlive;
        }
        // Outside the lock - cancel() takes the timer's own monitor
        if (!isAlive)
            cancel();
    }

    /**
     * <p>Set the last-tested timer to now.
     * @param isIPv6 true stamps the IPv6 timer, false stamps the IPv4 timer
     * @since 0.9.13
     */
    public void setLastTested(boolean isIPv6) {
        // no lock - the fields are atomics, and this is called from the manager
        long now = _context.clock().now();
        if (isIPv6)
            _lastTestedV6.set(now);
        else
            _lastTested.set(now);
    }

    /**
     * <p>Whether we should run a test now.
     *
     * @param v4Firewalled true if IPv4 is configured firewalled
     * @param v6Firewalled true if IPv6 is configured firewalled
     * @return true if we should test
     */
    private boolean shouldTest(boolean v4Firewalled, boolean v6Firewalled) {
        String override = _context.getProperty(PROP_DISABLE_PEER_TEST);
        if ("true".equalsIgnoreCase(override))
            return false;
        return ! (_context.router().isHidden() ||
                  _context.router().gracefulShutdownInProgress() ||
                  (v4Firewalled && v6Firewalled));
    }
}
