package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.router.transport.udp.PeerState;

import org.junit.Test;

/**
 * <p>Tests the two pure transport-window predicates {@link Tuner#transportCongested}
 * and {@link Tuner#peerWindowCollapsed}, each of which replaced a presence test that
 * was true on any router whose transport was doing anything at all.
 *
 * <p>{@code PeerState.messageRetransmitted()} records {@code udp.congestionOccurred}
 * as {@code _sendWindowBytes.get()} - the peer's congestion window in bytes at the
 * moment of the event - so its average is a size and can never be zero while
 * any event fires. The old test was therefore a presence test: true on any
 * router that retransmits at all. Live here, 141 events/min at an average
 * window of 11,574 bytes, while the average window across all peers was a
 * healthy 39,534 bytes - and the always-true flag held
 * {@code tunnel.build.maxConcurrent} on its hard-decrease branch every pass.
 *
 * <p>{@code peerWindowCollapsed} replaces the sibling literal on
 * {@code udp.avgSendWindow}, the mean window across the peer set - see
 * {@link #aRouterCarryingTrafficHasNotCollapsedItsWindows()}.
 *
 * @since 0.9.72+
 */
public class TunerTransportCongestionTest {

    /**
     * <p>The congestion-threshold cases. Every case calls the static predicate, so
     * the instance holds no state and needs no transport or peer state.
     */
    public TunerTransportCongestionTest() {
    }

    /**
     * <p>The threshold is the RFC 5681 initial window {@code PeerState} gives a
     * fresh peer - three MTUs - pinned to its source so it cannot drift into a
     * bare magic number.
     */
    @Test
    public void thresholdIsTheInitialCongestionWindow() {
        assertEquals(3 * PeerState.DEFAULT_MTU, Tuner.CONGESTED_CWIN_BYTES);
    }

    /**
     * <p>The defect. A router retransmitting at a healthy window is not congested.
     * The live figures here - an average window of 11,574 bytes at congestion
     * against a 39,534 byte average window across peers - read as congested
     * under the old "greater than zero" test and do not now.
     */
    @Test
    public void retransmittingAtAHealthyWindowIsNotCongestion() {
        assertFalse("live average window at congestion",
                    Tuner.transportCongested(11574));
        assertFalse("live average window across peers",
                    Tuner.transportCongested(39534));
        assertFalse("peak average window",
                    Tuner.transportCongested(94702));
    }

    /**
     * <p>A congestion event that arrives with the window shut down to its initial
     * size is the transport actually collapsing, which is what the flag is for.
     */
    @Test
    public void collapsedWindowIsCongestion() {
        assertTrue(Tuner.transportCongested(Tuner.CONGESTED_CWIN_BYTES));
        assertTrue(Tuner.transportCongested(3 * 1280));
        assertTrue(Tuner.transportCongested(1484));
        assertTrue(Tuner.transportCongested(1));
    }

    /**
     * <p>The boundary sits on the threshold, derived from the Tuner's own constant
     * so the case cannot drift from it.
     */
    @Test
    public void boundaryIsTheThresholdItself() {
        assertTrue(Tuner.transportCongested(Tuner.CONGESTED_CWIN_BYTES));
        assertFalse(Tuner.transportCongested(Tuner.CONGESTED_CWIN_BYTES + 1));
    }

    /**
     * <p>No event has fired, or the stat has no window recorded: neither calls the
     * transport congested, so a router with no UDP traffic is not pushed onto
     * the congestion branches.
     */
    @Test
    public void unmeasuredIsNotCongestion() {
        assertFalse(Tuner.transportCongested(Double.NaN));
        assertFalse(Tuner.transportCongested(0));
        assertFalse(Tuner.transportCongested(-1));
    }

    /**
     * <p>The peer-set collapse test, and the defect it replaces. Five Tuner branches
     * read {@code udp.avgSendWindow < 20000}, a bare literal written out five times.
     * That stat is the mean of every live peer's current window, and a peer starts at
     * three MTUs and is returned there by every congestion event, so the mean sits in
     * the single-digit kilobytes on a router whose peers are not each pushing bulk.
     * Measured over 10 min here: 8,007 to 13,612 bytes, with 44 builds in flight at 70%
     * build success - under the old literal that was "collapsed" on every pass, and it
     * held {@code tunnel.build.maxConcurrent} at its 64 floor with 16 to 46 builds in
     * flight against that cap.
     */
    @Test
    public void aRouterCarryingTrafficHasNotCollapsedItsWindows() {
        assertFalse("live low", Tuner.peerWindowCollapsed(8007));
        assertFalse("live high", Tuner.peerWindowCollapsed(13612));
        assertTrue("the old literal called both of these collapsed",
                   8007 < 20000 && 13612 < 20000);
    }

    /**
     * <p>A peer set with no window at all: the mean sits at the window a peer is left
     * with after a congestion event, which is the same anchor {@link
     * Tuner#transportCongested} reads for one peer at the moment of an event.
     */
    @Test
    public void aPeerSetWithNoWindowIsCollapsed() {
        assertTrue(Tuner.peerWindowCollapsed(Tuner.CONGESTED_CWIN_BYTES));
        assertTrue(Tuner.peerWindowCollapsed(3 * 1280));
        assertTrue(Tuner.peerWindowCollapsed(1484));
        assertFalse(Tuner.peerWindowCollapsed(Tuner.CONGESTED_CWIN_BYTES + 1));
    }

    /** <p>No measurement is not a collapse - the stat is absent, not small.</p> */
    @Test
    public void unmeasuredIsNotACollapse() {
        assertFalse(Tuner.peerWindowCollapsed(Double.NaN));
    }

    /**
     * <p>{@code udp.retransmitEvents} is recorded as one event per retransmit with no
     * value, so its 60-second average is always exactly 1.0: one retransmit and nine
     * hundred report the same number. The count is the measurement, and the flag reads
     * the count.
     */
    @Test
    public void retransmitPressureIsACountNotAnAverage() {
        assertFalse(Tuner.hasRetransmits(Double.NaN));
        assertFalse(Tuner.hasRetransmits(0));
        assertTrue(Tuner.hasRetransmits(1));
        assertTrue(Tuner.hasRetransmits(740));
    }
}
