package net.i2p.router.peermanager;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.Hash;
import net.i2p.router.ProfileManager;
import net.i2p.router.RouterContext;

/**
 * <p>Methods to update profiles.
 * Unless otherwise noted, methods are blocking on the reorganize lock.
 */
public class ProfileManagerImpl implements ProfileManager {
    /** <p>The router context the profiles belong to. */
    private final RouterContext _context;

    /**
     * <p>Creates the manager from the given context.
     *
     * @param context the router context whose profiles are managed
     */
    public ProfileManagerImpl(RouterContext context) {
        _context = context;
    }

    /**
     * <p>
     * Note that it took msToSend to send a message of size bytesSent to the peer over the transport.
     * This should only be called if the transport considered the send successful.
     * Non-blocking. Will not update the profile if we can't get the lock.
     * <p>This runs per message, so the cost is one
     * {@code getOrCreateProfileNonblocking} — a {@code tryReadLock()} plus a map
     * probe — and, on the rare miss, one {@code tryWriteLock()} to insert the
     * newly created profile. Both are non-blocking, so neither can stall the
     * transport thread behind reorganize; see {@link #peerLossEvent} for why the
     * write-lock attempt is not a contention hazard. Left unchanged deliberately:
     * the profile must exist for {@code setLastSendSuccessful} to be recorded at
     * all, so a non-creating variant would silently drop first-contact
     * send-success timestamps.
     */
    @Override
    public void messageSent(Hash peer, String transport, long msToSend, long bytesSent) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastSendSuccessful(_context.clock().now());
        // The size has been in the signature since it was written and thrown away
        // until now: nothing in the tree could say how many bytes a peer had
        // carried. One LongAdder add on a path that already holds the profile.
        data.addBytesSent(bytesSent);
    }

    /**
     * <p>Record the packet-loss (retransmit) ratio measured by the transport for a peer.
     * Non-blocking. Will not update the profile if we can't get the lock.
     * <p>Note on the write lock below: {@link ProfileOrganizer#demoteIfLossy} does
     * attempt the reorganize write lock, but it uses {@code tryWriteLock()}, which
     * returns immediately rather than waiting, and the caller is already committed
     * to the non-blocking contract of this method — so the message path cannot be
     * stalled by reorganize. Frequency is also bounded well below message rate:
     * {@code PeerState.reportLossRatio} only calls this when the retransmit ratio
     * crosses a 5% bucket <em>after</em> at least
     * {@link ProfileOrganizer#PROP_LOSSY_MIN_PACKETS} packets, so the write-lock
     * attempt happens at most once per bucket per connection, not per packet.
     * The check is left in place deliberately: dropping it would leave a lossy
     * peer in the fast/high-cap tiers until the next reorganize judged it.
     *
     * @param peer hash of the peer the loss was measured on
     * @param ratio retransmitted / transmitted packets, 0.0 = healthy
     * @since 0.9.71+
     */
    public void peerLossEvent(Hash peer, float ratio) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLossRatio(ratio, _context.clock().now());
        _context.profileOrganizer().demoteIfLossy(peer);
    }

    /**
     * <p>Note that the router failed to send a message to the peer over the transport specified.
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void messageFailed(Hash peer, String transport) {
        // do not create profile if it didn't exist
        PeerProfile data = _context.profileOrganizer().getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastSendFailed(_context.clock().now());
    }

    /**
     * <p>Note that the router failed to send a message to the peer over any transport.
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void messageFailed(Hash peer) {
        // do not create profile if it didn't exist
        PeerProfile data = _context.profileOrganizer().getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastSendFailed(_context.clock().now());
    }

    /**
     * <p>Note that the router agreed to participate in a tunnel.
     */
    @Override
    public void tunnelJoined(Hash peer, long responseTimeMs) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        // Record the acceptance first so the profile expands (the expansion
        // gate requires at least one accept or reject).
        data.getTunnelHistory().incrementAgreedTo();
        data.getTunnelCreateResponseTime().addData(responseTimeMs, responseTimeMs);
        data.setLastHeardFrom(_context.clock().now());
    }

    /**
     * <p>Note that a router explicitly rejected joining a tunnel.
     *
     * @param responseTimeMs response time in ms
     * @param severity how much the peer doesnt want to participate in the
     *                 tunnel (large == more severe)
     */
    @Override
    public void tunnelRejected(Hash peer, long responseTimeMs, int severity) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        data.setLastHeardFrom(_context.clock().now());
        data.getTunnelHistory().incrementRejected(severity);
        // Immediately evict from fast/high-cap tiers on bandwidth-limit or
        // critical rejection — these peers will waste tunnel build slots.
        // They'll be re-promoted on the next reorganize() cycle if their
        // profile recovers.
        if (severity >= TunnelHistory.TUNNEL_REJECT_BANDWIDTH) {
            _context.profileOrganizer().demoteIfCongested(peer);
        }
    }

    /**
     * <p>Note that a router did not respond to a tunnel join.
     * <p>
     * Since TunnelHistory doesn't have a timeout stat, pretend we were
     * rejected for bandwidth reasons.
     */
    @Override
    public void tunnelTimedOut(Hash peer) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        // Timeouts are tracked separately from rejections — a peer that
        // is slow to respond is not the same as one that actively refuses.
        data.getTunnelHistory().incrementTimedOut();
    }

    /**
     * <p>Note that a build we sent included this peer and expired unanswered.
     * <p>Records that we asked, not that the peer failed: no rate stat, no
     * demotion, no cooldown. It exists because {@link #tunnelTimedOut(Hash)}
     * deliberately indicts only the hop we contacted, which left the other hops
     * of an expired build with no record at all - so exploratory selection read
     * them as never-asked peers and bet on the same silent ones every pass.
     */
    @Override
    public void tunnelAsked(Hash peer) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        data.getTunnelHistory().incrementAsked();
    }

    /**
     * <p>Note that a tunnel that the router is participating in
     * was successfully tested with the given round trip latency
     * <p>
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void tunnelTestSucceeded(Hash peer, long responseTimeMs) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.updateTunnelTestTimeAverage(responseTimeMs);
        data.getTunnelHistory().incrementTestSucceeded();
        // Immediately demote from fast/high-cap tiers if RTT exceeds threshold
        _context.profileOrganizer().demoteIfHighRTT(peer, responseTimeMs);
    }

    /**
     * <p>Note that a tunnel test through this peer failed.
     * <p>
     * Non-blocking. Will not update the profile if we can't get the lock.
     * Records the failure only: no demotion, no penalty, because the hop we
     * sent the round through is not necessarily the hop that dropped it.
     */
    @Override
    public void tunnelTestFailed(Hash peer) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.getTunnelHistory().incrementTestFailed();
    }

    /**
     * <p>Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void tunnelDataPushed(Hash peer, long rtt, long size) {
        if (_context.routerHash().equals(peer))
            return;
        PeerProfile data = getProfileNonblocking(peer);
        if (data != null)
            data.dataPushed(size); // ignore rtt, as we are averaging over a minute
    }

    /**
     * <p>Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void tunnelDataPushed1m(Hash peer, long size) {
        if (_context.routerHash().equals(peer))
            return;
        PeerProfile data = getProfileNonblocking(peer);
        if (data != null)
            data.dataPushed1m(size);
    }

    /**
     * <p>Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void tunnelLifetimePushed(Hash peer, long lifetime, long size) {
        if (_context.routerHash().equals(peer))
            return;
        PeerProfile data = getProfileNonblocking(peer);
        if (data != null)
            data.tunnelDataTransferred(size);
    }

    /**
     * <p>Note that the peer participated in a tunnel that failed.  Its failure may not have
     * been the peer's fault however.
     * Blame the peer with a probability of pct/100.
     */
    @Override
    public void tunnelFailed(Hash peer, int pct) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        data.getTunnelHistory().incrementFailed(pct);
    }

    /**
     * <p>Note that the peer was able to return the valid data for a db lookup
     * <p>
     * This will force creation of DB stats
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void dbLookupSuccessful(Hash peer, long responseTimeMs) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastHeardFrom(_context.clock().now());
        if (!data.getIsExpandedDB())
            data.expandDBProfile();
        data.getDbResponseTime().addData(responseTimeMs, responseTimeMs);
        DBHistory hist = data.getDBHistory();
        hist.lookupSuccessful();
        updateFloodfillReliability(data);
    }

    /**
     * <p>Note that the peer was unable to reply to a db lookup - either with data or with
     * a lookupReply redirecting the user elsewhere
     * <p>
     * This will force creation of DB stats
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void dbLookupFailed(Hash peer) {
        // do not create profile if it didn't exist
        PeerProfile data = _context.profileOrganizer().getProfileNonblocking(peer);
        if (data == null) return;
        if (!data.getIsExpandedDB())
            data.expandDBProfile();
        DBHistory hist = data.getDBHistory();
        hist.lookupFailed();
        updateFloodfillReliability(data);
    }

    /**
     * <p>The peer replied to a db lookup with a redirect to other routers.
     * The redirect list included newPeers routers we did not previously know
     * about, oldPeers routers we already had profiles for, the given invalid
     * routers that were unusable, and a count of duplicates we had explicitly
     * asked them not to send but they did anyway
     * <p>
     * This will force creation of DB stats - a peer that only ever answers a
     * lookup this way, the usual case for a floodfill that does not hold the
     * key, still has to end up with a response time and a failure rate.
     * <p>
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void dbLookupReply(Hash peer, int newPeers, int oldPeers, int invalid, int duplicate, long responseTimeMs) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastHeardFrom(_context.clock().now());
        if (!data.getIsExpandedDB())
            data.expandDBProfile();
        data.getDbResponseTime().addData(responseTimeMs, responseTimeMs);
        data.getDbIntroduction().addData(newPeers, responseTimeMs);
        DBHistory hist = data.getDBHistory();
        hist.lookupReply(newPeers, oldPeers, invalid, duplicate);
        // a redirect is a request answered, so it counts toward the failure
        // rate even though it did not carry the value we asked for
        hist.lookupAnswered();
        updateFloodfillReliability(data);
    }

    /**
     * <p>Note that the local router received a db lookup from the given peer
     * <p>
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void dbLookupReceived(Hash peer) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastHeardFrom(_context.clock().now());
    }

    /**
     * <p>Note that the local router received an unprompted db store from the given peer
     * <p>
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    @Override
    public void dbStoreReceived(Hash peer, boolean wasNewKey) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastHeardFrom(_context.clock().now());
        if (!data.getIsExpandedDB())
            return;
        DBHistory hist = data.getDBHistory();
        hist.unpromptedStoreReceived(wasNewKey);
    }

    /**
     * <p>Note that we've confirmed a successful send of db data to the peer (though we haven't
     * necessarily requested it again from them, so they /might/ be lying)
     * <p>
     * As of 0.9.53 we update the DbResponseTime.
     * <p>
     * This will force creation of DB stats.
     *
     * @param responseTimeMs the measured send duration in milliseconds, used
     * as both the value and the event time
     */
    @Override
    public void dbStoreSent(Hash peer, long responseTimeMs) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        long now = _context.clock().now();
        data.setLastHeardFrom(now);
        data.setLastSendSuccessful(now);
        if (!data.getIsExpandedDB())
            data.expandDBProfile();
        data.getDbResponseTime().addData(responseTimeMs, responseTimeMs);
    }

    /**
     * <p>Note that we've verified a successful send of db data to the floodfill peer
     * by querying another floodfill.
     * <p>
     * This will force creation of DB stats.
     */
    @Override
    public void dbStoreSuccessful(Hash peer) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        long now = _context.clock().now();
        data.setLastHeardFrom(now);
        data.setLastSendSuccessful(now);
        if (!data.getIsExpandedDB())
            data.expandDBProfile();
        DBHistory hist = data.getDBHistory();
        hist.storeSuccessful();
        updateFloodfillReliability(data);
    }

    /**
     * <p>Compute floodfill reliability from {@link DBHistory}.
     * Updates the peer's reliability classification based on
     * successful/failed lookup and store counts.
     * <p>
     * Thresholds:
     * - UNKNOWN: 0 successful lookups (probing target)
     * - OK: 1-4 successful lookups with &gt;=50% success rate
     * - GOOD: &gt;=5 successful lookups with &gt;=80% success rate
     * - BAD: &gt;=5 total lookups with &lt;50% success rate.
     *
     * @param data the peer profile, must have expanded DB profile
     * @since 0.9.71+
     */
    void updateFloodfillReliability(PeerProfile data) {
        if (!data.getIsExpandedDB()) return;
        DBHistory hist = data.getDBHistory();
        long success = hist.getSuccessfulLookups();
        long failed = hist.getFailedLookups();
        long total = success + failed;
        if (total == 0) {
            data.setFloodfillReliability(FloodfillReliability.UNKNOWN);
            return;
        }
        double ratio = (double) success / total;
        if (total < 5) {
            data.setFloodfillReliability(ratio >= 0.5 ? FloodfillReliability.OK : FloodfillReliability.BAD);
        } else if (ratio >= 0.8 && success >= 5) {
            data.setFloodfillReliability(FloodfillReliability.GOOD);
        } else if (ratio < 0.5) {
            data.setFloodfillReliability(FloodfillReliability.BAD);
        } else {
            data.setFloodfillReliability(FloodfillReliability.OK);
        }
    }

    /**
     * <p>Note that we were unable to confirm a successful send of db data to
     * the peer, at least not within our timeout period
     * <p>
     * This will force creation of DB stats.
     */
    @Override
    public void dbStoreFailed(Hash peer) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        if (!data.getIsExpandedDB())
            data.expandDBProfile();
        DBHistory hist = data.getDBHistory();
        hist.storeFailed();
        updateFloodfillReliability(data);
    }

    /**
     * <p>Note that the peer handed us NetDb data that failed validation.
     * <p>Counted like a bad lookup reply, so a peer that keeps serving us
     * LeaseSets that do not belong under their key crosses the bad-reply
     * threshold and stops being used for db queries. Expands the profile the way
     * {@link #dbStoreFailed(Hash)} does, because the offender is usually a peer
     * we have never done db work with before.
     *
     * @param peer hash of the peer that served the unusable data
     * @since 0.9.72+
     */
    @Override
    public void dbStoreInvalid(Hash peer) {
        PeerProfile data = getProfile(peer);
        if (data == null) return;
        if (!data.getIsExpandedDB())
            data.expandDBProfile();
        DBHistory hist = data.getDBHistory();
        hist.invalidReply();
        updateFloodfillReliability(data);
    }

    /**
     * <p>Note that the local router received a reference to the given peer, either
     * through an explicit dbStore or in a dbLookupReply
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    public void heardAbout(Hash peer) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastHeardAbout(_context.clock().now());
    }

    /**
     * <p>Note that the local router received a reference to the given peer
     * at a certain time. Only update the time if newer.
     * Non-blocking. Will not update the profile if we can't get the lock.
     */
    public void heardAbout(Hash peer, long when) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastHeardAbout(when);
    }

    /**
     * <p>Note that the router received a message from the given peer on the specified
     * transport.  Messages received without any "from" information aren't recorded
     * through this metric.  If msToReceive is negative, there was no timing information
     * available.
     * Non-blocking. Will not update the profile if we can't get the lock.
     * <p>Same per-message cost profile as {@link #messageSent}, and the same
     * decision to leave it alone: one {@code tryReadLock()} plus a map probe on
     * the hot path, with no lock escalation that could block the caller.
     */
    public void messageReceived(Hash peer, String style, long msToReceive, int bytesRead) {
        PeerProfile data = getProfileNonblocking(peer);
        if (data == null) return;
        data.setLastHeardFrom(_context.clock().now());
        data.addBytesReceived(bytesRead);
    }

    /**
     * <p>Blocking.
     * Creates a new profile if it didn't exist.
     *
     * @param peer the router hash whose profile is wanted
     * @return non-null
     */
    private PeerProfile getProfile(Hash peer) {
        PeerProfile prof = _context.profileOrganizer().getProfile(peer);
        if (prof == null) {
            prof = new PeerProfile(_context, peer);
            prof.setLastHeardAbout(prof.getFirstHeardAbout());
            _context.profileOrganizer().addProfile(prof);
        }
        return prof;
    }

    /**
     * <p>Non-blocking.
     * Creates a new profile if it didn't exist.
     *
     * @param peer the router hash whose profile is wanted
     * @return null if the fetch or create would have blocked
     * @since 0.8.12
     */
    private PeerProfile getProfileNonblocking(Hash peer) {
        return _context.profileOrganizer().getOrCreateProfileNonblocking(peer);
    }
}
