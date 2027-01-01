package net.i2p.router.client;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.Date;
import java.util.Properties;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.I2CPMessageException;
import net.i2p.data.i2cp.RequestLeaseSetMessage;
import net.i2p.data.i2cp.RequestVariableLeaseSetMessage;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.data.i2cp.SessionId;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Async job to walk the client through generating a lease set.
 * Sends the request to the client and queues a CheckLeaseRequestStatus job
 * for timeout cleanup. On failure, calls failLeaseRequest() to clean up
 * the pending LeaseRequestState so new requests can proceed.
 */
class RequestLeaseSetJob extends JobImpl {
    /** <p>The log for the lease request. */
    private final Log _log;
    /** <p>The runner that asked for the lease set. */
    private final ClientConnectionRunner _runner;
    /** <p>The state of the lease request. */
    private final LeaseRequestState _requestState;
    /**
     * <p>Send attempts made for this request so far. A refused send requeues this
     * same job, so the count is what bounds the retries a request can get.
     */
    private int _attempts;

    /** <p>Default maximum clock fudge. */
    private static final long DEFAULT_MAX_FUDGE = 5L*1000;
    /** <p>Config key of the maximum clock fudge. */
    private static final String PROP_MAX_FUDGE = "router.requestLeaseSetMaxFudge";
    /**
     * <p>Property overriding {@link #DEFAULT_SEND_WAIT}: ms to wait for the client to make
     * room in its I2CP queue for one attempt at the LeaseSet request.
     *
     * @since 0.9.71+
     */
    static final String PROP_SEND_WAIT = "router.requestLeaseSetSendWait";
    /** <p>Ten minutes, in milliseconds. */
    private static final long TEN_MINUTES_MS = 10L * 60 * 1000;
    /**
     * <p>Most a lease may be in the future, the ten minute lease ceiling
     * plus a small clock fudge, so requested leases never extend past
     * the eleven minute tunnel lifetime. Must stay inside the fifteen
     * minute network database lease cap.
     */
    private static final long MAX_LEASE_FUTURE = 10L * 60 * 1000;
    /** <p>Clock fudge allowed for lease times. */
    private static final long CLOCK_FUDGE_FACTOR = 30L * 1000;
    /** <p>Jitter added to timeout to spread thundering-herd retries. */
    private static final long TIMEOUT_JITTER_MS = 2000;
    /**
     * <p>Default wait for the client to make room in its I2CP queue before giving up.
     * <p>Deliberately far shorter than the request timeout this failure would otherwise
     * cost: a client that is draining at all has usually freed a slot within a few
     * dispatcher passes, and a client that is wedged should be failed quickly so the
     * caller can rebuild rather than left holding a request that cannot succeed.
     *
     * @since 0.9.71+
     */
    static final long DEFAULT_SEND_WAIT = 1000;

    /**
     * <p>Property overriding {@link #DEFAULT_SEND_ATTEMPTS}: how many times to try
     * the send before the request is declared failed.
     */
    static final String PROP_SEND_ATTEMPTS = "router.requestLeaseSetSendAttempts";

    /**
     * <p>Attempts before giving up on a backed-up client. The waits between them come
     * from {@link #retryDelay(long, int)}, so with the default one-second wait the
     * four gaps span 20 seconds against a request timeout of around a minute. The
     * client has to read one message in that time, and anything that cannot is not
     * going to recover inside the request timeout either.
     */
    static final int DEFAULT_SEND_ATTEMPTS = 5;
    /**
     * <p>Create the job.
     *
     * @param ctx the router context
     * @param runner the client connection to answer
     * @param state the leases the client asked for
     */
    public RequestLeaseSetJob(RouterContext ctx, ClientConnectionRunner runner, LeaseRequestState state) {
        super(ctx);
        _log = ctx.logManager().getLog(RequestLeaseSetJob.class);
        _runner = runner;
        _requestState = state;
        // all createRateStat in ClientManager
    }
    @Override
    public String getName() {return "Request LeaseSet from Client";}

    @Override
    public void runJob() {
        if (_runner.isDead()) {
            if (_log.shouldWarn())
                _log.warn("Runner is dead -> Cannot request the LeaseSet");
            return;
        }

        boolean isLS2 = false;
        SessionConfig cfg = _runner.getPrimaryConfig();
        if (cfg != null) {
            Properties props = cfg.getOptions();
            if (props != null) {
                String lsType = props.getProperty("i2cp.leaseSetType");
                if (lsType != null && !lsType.equals(Integer.toString(DatabaseEntry.KEY_TYPE_LEASESET))) {isLS2 = true;}
            }
        }

        LeaseSet requested = _requestState.getRequested();
        if (requested == null) {
            if (_log.shouldWarn()) {
                _log.warn("Requested LeaseSet is null -> Cannot send the request to the client");
            }
            failEarlyRequest("Requested LeaseSet is null");
            return;
        }
        long endTime = requested.getEarliestLeaseDate();
        long maxFudge = getContext().getProperty(PROP_MAX_FUDGE, DEFAULT_MAX_FUDGE);
        /**
         * <p>
         * Add a small number of ms (0 to MAX_FUDGE) that increases as we approach the expire time.
         * Since the earliest date functions as a version number,
         * this will force the floodfill to flood each new version;
         * otherwise it won't if the earliest time hasn't changed.
         */
        if (isLS2) {
            /**
             * <p>Fix for 0.9.38 floodfills, adding some ms doesn't work since
             * the dates are truncated, and 0.9.38 did not use {@link net.i2p.data.LeaseSet2#getPublished}.
             */
            long earliest = maxFudge + _requestState.getCurrentEarliestLeaseDate();
            if (endTime < earliest) {endTime = earliest;}
        } else {
            long diff = endTime - getContext().clock().now();
            long fudge = maxFudge - (diff / (TEN_MINUTES_MS / Math.max(1, maxFudge)));
            endTime += fudge;
        }

        // Ensure lease expiration is never in the past — expired LS from
        // RepublishLeaseSetJob would otherwise cause the client's signLeaseSet()
        // to throw DataFormatException("LeaseSet expired X seconds ago").
        long now = getContext().clock().now();
        long minAllowed = now + 60*1000;
        if (endTime < minAllowed) {endTime = minAllowed;}

        // Ensure lease expiration doesn't exceed maximum future time
        long maxAllowedTime = now + MAX_LEASE_FUTURE + CLOCK_FUDGE_FACTOR;
        if (endTime > maxAllowedTime) {
            if (_log.shouldInfo()) {
                _log.info("LeaseSet expiration would exceed the limit -> Capped to about 10 minutes");
            }
            endTime = maxAllowedTime;
        }

        Destination dest = requested.getDestination();
        if (dest == null) {
            if (_log.shouldWarn()) {
                _log.warn("Requested LeaseSet has a null destination -> Failing the request");
            }
            failEarlyRequest("Requested LeaseSet has null destination");
            return;
        }
        // A delayed or retry run must not act on a request that has already
        // been resolved (cleared from the session slot by a timeout check,
        // an earlier early-failure, or a successful LeaseSet).
        if (_runner.getLeaseRequest(dest.calculateHash()) != _requestState) {
            if (_log.shouldDebug())
                _log.debug("LeaseSet request already resolved, not sending: " + _requestState);
            return;
        }
        // An empty request produces an RVLS with zero endpoints; the client
        // then builds a LeaseSet2 with _expires still 0 and signLeaseSet()
        // fails with "LeaseSet expired ...", after which we wait out the full
        // timeout. Fail immediately so the caller can rebuild.
        if (requested.getLeaseCount() <= 0) {
            if (_log.shouldError()) {
                _log.error("Requested LeaseSet has no leases for [" +
                           dest.calculateHash().toShortBase32() +
                           "] -> Failing the request without contacting the client");
            }
            failEarlyRequest("Requested LeaseSet has no leases");
            return;
        }
        SessionId id = _runner.getSessionId(dest.calculateHash());
        if (id == null) {
            if (_log.shouldWarn())
                _log.warn("No SessionId for destination [" +
                          dest.calculateHash().toShortBase32() +
                          "] in RequestLeaseSetJob");
            failEarlyRequest("No SessionId for destination");
            return;
        }
        I2CPMessage msg;
        if (_runner instanceof QueuedClientConnectionRunner ||
             RequestVariableLeaseSetMessage.isSupported(_runner.getClientVersion())) {
            // new style - leases will have individual expirations
            RequestVariableLeaseSetMessage rmsg = new RequestVariableLeaseSetMessage();
            rmsg.setSessionId(id);
            if (_log.shouldInfo()) {
                StringBuilder sb = new StringBuilder("RVLS outbound with ");
                sb.append(requested.getLeaseCount()).append(" leases");
                sb.append(" -> End time in ").append(DataHelper.formatDuration(endTime - now));
                sb.append("\n*");
                for (int i = 0; i < requested.getLeaseCount(); i++) {
                    Lease lease = requested.getLease(i);
                    long rawEnd = lease.getEndTime();
                    if (i > 0) {sb.append(" *");}
                    if (rawEnd < endTime) {
                        sb.append(" Lease ").append(i).append(" extended from ")
                          .append(DataHelper.formatDuration(rawEnd - now))
                          .append(" to ").append(DataHelper.formatDuration(endTime - now));
                    } else {
                        sb.append(" Lease ").append(i).append(" ends in ")
                          .append(DataHelper.formatDuration(rawEnd - now));
                    }
                }
                _log.info(sb.toString());
            }
            for (int i = 0; i < requested.getLeaseCount(); i++) {
                Lease lease = requested.getLease(i);
                if (lease.getEndTime() < endTime) {
                    // don't modify old object, we don't know where it came from
                    Lease modifiedLease = new Lease();
                    modifiedLease.setGateway(lease.getGateway());
                    modifiedLease.setTunnelId(lease.getTunnelId());
                    modifiedLease.setEndDate(endTime);
                    lease = modifiedLease;
                }
                rmsg.addEndpoint(lease);
            }
            msg = rmsg;
        } else {
            // old style - all leases will have same expiration
            RequestLeaseSetMessage rmsg = new RequestLeaseSetMessage();
            Date end = new Date(endTime);
            rmsg.setEndDate(end);
            rmsg.setSessionId(id);
            for (int i = 0; i < requested.getLeaseCount(); i++) {
                Lease lease = requested.getLease(i);
                rmsg.addEndpoint(lease.getGateway(), lease.getTunnelId());
            }
            msg = rmsg;
        }

        // A client whose I2CP queue is full is not necessarily a dead client — it is one
        // that has not drained fast enough yet. Declaring the request failed on the first
        // refusal costs the whole request timeout plus another LeaseSet lookup through the
        // netdb, so retry with a growing wait before giving up. Each attempt only asks the
        // client to read one more message, so the router side stays cheap.
        //
        // Only one attempt runs per job run. This job runs on a JobQueue runner, a thread
        // every subsystem of the router shares, so the wait between attempts is a requeue
        // and not a sleep: a client that never reads its queue then costs a runner one
        // short offer per attempt, instead of the whole retry sequence in one go.
        int attempts = Math.max(1, getContext().getProperty(PROP_SEND_ATTEMPTS, DEFAULT_SEND_ATTEMPTS));
        long waitMs = getContext().getProperty(PROP_SEND_WAIT, DEFAULT_SEND_WAIT);
        I2CPMessageException lastFailure = null;
        try {
            _runner.doSendWait(msg, waitMs);
            if (_log.shouldInfo())
                _log.info("LeaseSet request sent to the client -> Scheduling the timeout check" +
                              " * Session: " + id.getSessionId());
            getContext().jobQueue().addJob(new CheckLeaseRequestStatus());
            return;
        } catch (I2CPMessageException ime) {
            lastFailure = ime;
            _attempts++;
            long nextWait = retryDelay(waitMs, _attempts);
            // Read the clock again: the attempt above may have waited for the queue.
            long when = getContext().clock().now();
            // Retry while attempts remain and the request still has a future to be sent
            // into - a retry that lands after the request expires is only a delay.
            if (retryWorthwhile(_attempts, attempts, nextWait, when, _requestState.getExpiration())) {
                if (_log.shouldInfo())
                    _log.info("I2CP queue full sending the LeaseSet request -> Retrying"
                              + "\n* Session: " + id.getSessionId()
                              + " * Attempt: " + _attempts + " of " + attempts
                              + " * Wait: " + DataHelper.formatDuration(nextWait)
                              + " * Error: " + DataHelper.messageOf(ime));
                getTiming().setStartAfter(when + nextWait);
                getContext().jobQueue().addJob(this);
                return;
            }
        }
        getContext().statManager().addRateData("client.requestLeaseSetDropped", 1);
        if (_log.shouldWarn())
            _log.warn("Giving up on the LeaseSet request -> The client is not draining its queue"
                      + "\n* Session: " + id.getSessionId()
                      + " * Attempts: " + _attempts + " of " + attempts
                      + (lastFailure != null ? " * Error: " + DataHelper.messageOf(lastFailure) : ""));
        failEarlyRequest("Error sending I2CP message");
    }

    /**
     * <p>How long to wait before the next attempt to hand the request to the client.
     * The client's queue has a fixed capacity, so waiting longer is the only lever
     * this side has; the wait grows with the attempt number so a slow client gets a
     * fair chance to drain rather than a fixed interval repeatedly failing.
     *
     * @param waitMs the base wait, from {@link #PROP_SEND_WAIT}
     * @param attempt how many attempts have already been made, 1 for the first retry
     * @return ms to wait before the next attempt
     * @since 0.9.72+
     */
    static long retryDelay(long waitMs, int attempt) {
        return waitMs * Math.max(1, attempt) * 2;
    }

    /**
     * <p>Should this job be requeued for another send attempt? The attempt count is
     * capped by configuration; the deadline is what stops a retry scheduled after
     * the request has already expired from buying anything, however large the
     * configured waits are.
     *
     * @param attempts how many attempts have been made
     * @param maxAttempts the configured limit
     * @param nextWait the wait before the next attempt
     * @param now the current time
     * @param expiration when the request itself expires
     * @return true if the job should be requeued for another attempt
     * @since 0.9.72+
     */
    static boolean retryWorthwhile(int attempts, int maxAttempts, long nextWait, long now, long expiration) {
        return attempts < maxAttempts && now + nextWait < expiration;
    }

    /**
     * <p>Resolve a request that cannot be sent to the client. The claim makes
     * onFailed fire at most once even when several paths (early validation,
     * send failure, a timeout check) detect the same dead request, and the
     * slot is always cleared through failLeaseRequest() so a later request
     * can proceed.
     *
     * @param reason short description of the early failure, for the debug log
     */
    private void failEarlyRequest(String reason) {
        if (_requestState.claimCheckResolution()) {
            _requestState.setIsSuccessful(false);
            if (_requestState.getOnFailed() != null) {
                getContext().jobQueue().addJob(_requestState.getOnFailed());
            }
            if (_log.shouldDebug()) {
                _log.debug("Failing LeaseSet request early: " + reason);
            }
        }
        _runner.failLeaseRequest(_requestState);
    }

    /**
     * <p>Timeout check for the LeaseSet request. Scheduled for the request's
     * expiration plus a small random jitter so simultaneous requests from
     * many clients do not all timeout and retry at the same instant.
     */
    private class CheckLeaseRequestStatus extends JobImpl {
        /** <p>When the check began. */
        private final long _start;
        /** <p>Starts checking the lease request. */
        public CheckLeaseRequestStatus() {
            super(RequestLeaseSetJob.this.getContext());
            _start = RequestLeaseSetJob.this.getContext().clock().now();
            long jitter = getContext().random().nextInt((int) TIMEOUT_JITTER_MS + 1);
            getTiming().setStartAfter(_requestState.getExpiration() + jitter);
        }

        @Override
        public void runJob() {
            if (_runner.isDead()) {
                if (_log.shouldDebug())
                    _log.debug("Client is already dead -> Skipping LeaseSet lookup expiry");
                return;
            }
            if (!_requestState.claimCheckResolution()) {
                // An earlier check, a retry's early failure, or a previous
                // resolution of this request already accounted for it.
                if (_log.shouldDebug())
                    _log.debug("LeaseSet request already resolved: " + _requestState);
                return;
            }
            if (_requestState.getIsSuccessful()) {
                RequestLeaseSetJob.this.getContext().statManager().addRateData("client.requestLeaseSetSuccess", 1);
            } else {
                RequestLeaseSetJob.this.getContext().statManager().addRateData("client.requestLeaseSetTimeout", 1);
                if (_log.shouldError()) {
                    long waited = RequestLeaseSetJob.this.getContext().clock().now() - _start;
                    _log.error("No LeaseSet received within the allotted time -> Failing the request" +
                               "\n* Waited: " + DataHelper.formatDuration(waited));
                }
                if (_requestState.getOnFailed() != null)
                    RequestLeaseSetJob.this.getContext().jobQueue().addJob(_requestState.getOnFailed());
                _runner.failLeaseRequest(_requestState);
            }
        }

        @Override
        public String getName() { return "Check LeaseRequest Status"; }
    }
}
