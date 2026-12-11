package net.i2p.router.client;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyGenerator;
import net.i2p.data.Certificate;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.Lease2;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.TunnelId;
import net.i2p.data.i2cp.CreateLeaseSet2Message;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.MessageId;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.data.i2cp.RequestVariableLeaseSetMessage;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.data.i2cp.SessionId;
import net.i2p.data.i2cp.SessionStatusMessage;
import net.i2p.internal.I2CPMessageQueue;
import net.i2p.router.ClientManagerFacade;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.JobQueue;
import net.i2p.router.KeyManager;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.stat.StatManager;
import net.i2p.util.Clock;
import net.i2p.util.LogManager;
import net.i2p.util.RandomSource;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Lease request failure and retry behavior: every early-failure path must
 * deliver onFailed exactly once and clear the session slot, a stale job run
 * must not account for an already-resolved request, the expired-published
 * rerequest path must re-queue the same state a bounded number of times
 * instead of waiting out the full timeout check, and a client that is not
 * reading its queue must be retried by re-queueing the job rather than by
 * blocking the job queue runner that runs it.
 */
public class LeaseRequestFailureTest {
    /** <p>The fixed time the mocked clock reports, so lease times are predictable. */
    private static final long NOW = 1_000_000_000L;
    /** <p>How long a request this test creates waits for the client. */
    private static final long EXPIRATION_MS = 60_000L;

    /** <p>Mocked context the runner and the jobs are built on. */
    private RouterContext _ctx;
    /** <p>Mocked client manager the runner reports destination state through. */
    private ClientManager _cm;
    /** <p>Mocked job queue, the record of what the code under test re-queued. */
    private JobQueue _jobQueue;
    /** <p>The runner under test, with no client attached. */
    private ClientConnectionRunner _runner;
    /** <p>Scratch directory for the config and log files this fixture needs. */
    private File _tmpDir;

    /**
     * <p>Runs the lease request failure and retry cases; the fixture is per test.
     */
    public LeaseRequestFailureTest() {}

    /**
     * <p>Builds the mocked context, its job queue and a bare runner, with the log
     * and config files in this test's own scratch directory.
     */
    @Before
    public void setUp() {
        _tmpDir = new File(System.getProperty("java.io.tmpdir"), "i2p-leasesetreq-" + System.nanoTime());
        assertTrue(_tmpDir.mkdirs());

        _ctx = mock(RouterContext.class);
        when(_ctx.getConfigDir()).thenReturn(_tmpDir);
        when(_ctx.getProperty(anyString(), anyString()))
                .thenReturn(new File(_tmpDir, "logger.config").getAbsolutePath());
        // Some of these tests log at ERROR, and LogManager's default log file name is
        // relative to the working directory, which leaves a logs/ directory behind in the
        // source tree. Send it to this test's own directory instead, before the manager
        // parses its (absent) config file.
        when(_ctx.getProperty(LogManager.FILENAME_OVERRIDE_PROP))
                .thenReturn(new File(_tmpDir, "log-@.txt").getAbsolutePath());
        LogManager lm = new LogManager(_ctx);
        when(_ctx.logManager()).thenReturn(lm);

        Router router = mock(Router.class);
        when(router.getNetworkID()).thenReturn(1);
        when(router.getUptime()).thenReturn(60_000L);
        when(router.getRouterHash()).thenReturn(new Hash(new byte[Hash.HASH_LENGTH]));
        when(router.getSharePercentage()).thenReturn(0.5d);
        when(router.gracefulShutdownInProgress()).thenReturn(false);
        when(_ctx.router()).thenReturn(router);

        Clock clock = mock(Clock.class);
        when(clock.now()).thenReturn(NOW);
        when(_ctx.clock()).thenReturn(clock);

        when(_ctx.statManager()).thenReturn(mock(StatManager.class));

        _jobQueue = mock(JobQueue.class);
        when(_ctx.jobQueue()).thenReturn(_jobQueue);

        when(_ctx.netDb()).thenReturn(mock(FloodfillNetworkDatabaseFacade.class));

        when(_ctx.getRouterDir()).thenReturn(_tmpDir);
        when(_ctx.getProperty(anyString(), anyInt())).thenReturn(0);
        when(_ctx.getProperty(anyString(), anyLong())).thenReturn(0L);
        when(_ctx.getProperty(anyString(), anyString())).thenReturn(null);
        // The generic long stub above returns 0, which would mean "do not wait at all" and
        // defeat the point of these two tests. Give the queue wait its real default.
        when(_ctx.getProperty(eq(RequestLeaseSetJob.PROP_SEND_WAIT), anyLong()))
                .thenReturn(RequestLeaseSetJob.DEFAULT_SEND_WAIT);
        // Real pool: TimedEvent.schedule() reaches SimpleTimer2's private
        // schedule() through a synthetic accessor, which a mock cannot
        // intercept. Scheduled events are far-future or tied to jobs that
        // never run here, so nothing fires mid-test. Built before the stub
        // because the constructor calls back into the mock.
        SimpleTimer2 timer = new SimpleTimer2(_ctx, "test");
        when(_ctx.simpleTimer2()).thenReturn(timer);

        CommSystemFacade commSystem = mock(CommSystemFacade.class);
        when(commSystem.isDummy()).thenReturn(true);
        when(_ctx.commSystem()).thenReturn(commSystem);

        when(_ctx.clientManager()).thenReturn(mock(ClientManagerFacade.class));

        TunnelManagerFacade tunnelManager = mock(TunnelManagerFacade.class);
        when(tunnelManager.getOutboundClientTunnelCount(any(Hash.class))).thenReturn(1);
        when(_ctx.tunnelManager()).thenReturn(tunnelManager);

        when(_ctx.keyManager()).thenReturn(mock(KeyManager.class));

        RandomSource rnd = mock(RandomSource.class);
        when(rnd.nextInt()).thenReturn(7);
        when(_ctx.random()).thenReturn(rnd);

        _cm = mock(ClientManager.class);
        when(_cm.destinationEstablished(any(ClientConnectionRunner.class), any(Destination.class)))
                .thenReturn(SessionStatusMessage.STATUS_CREATED);
        _runner = new ClientConnectionRunner(_ctx, _cm, null);
    }

    /**
     * <p>Removes the scratch directory, whatever a test left in it.
     */
    @After
    public void tearDown() {
        deleteRecursively(_tmpDir);
    }

    /**
     * <p>The requested LeaseSet is null: the job fails early, delivers onFailed
     * once, and clears the slot. A second run (a retry re-run) must not fire
     * a second callback.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void earlyFailureDeliversOnFailedExactlyOnce() throws Exception {
        Destination dest = createDestination();
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                _runner.sessionEstablished(new SessionConfig(dest)));
        Job onGranted = namedJob("onGranted");
        Job onFailed = namedJob("onFailed");
        _runner.requestLeaseSet(dest.calculateHash(), createLeaseSet(dest), EXPIRATION_MS,
                onGranted, onFailed);
        RequestLeaseSetJob job = lastRequestJob();
        job.runJob();
        job.runJob();
        assertEquals(1, countOf(onFailed));
        assertEquals(0, countOf(onGranted));
        assertNull(_runner.getLeaseRequest(dest.calculateHash()));
        assertFalse(_runner.getIsDead());
    }

    /**
     * <p>SessionId exists but there is no output stream: doSend() throws
     * I2CPMessageException and the catch must resolve exactly once.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void sendFailureDeliversOnFailedExactlyOnce() throws Exception {
        Destination dest = createDestination();
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                _runner.sessionEstablished(new SessionConfig(dest)));
        _runner.setSessionId(dest.calculateHash(), new SessionId(9));
        Job onFailed = namedJob("onFailed");
        _runner.requestLeaseSet(dest.calculateHash(), createLeaseSet(dest), EXPIRATION_MS,
                null, onFailed);
        RequestLeaseSetJob job = lastRequestJob();
        job.runJob();
        job.runJob();
        assertEquals(1, countOf(onFailed));
        assertNull(_runner.getLeaseRequest(dest.calculateHash()));
        assertFalse(_runner.getIsDead());
    }

    /**
     * <p>A client whose I2CP queue is momentarily full must still get the request.
     *
     * <p>The production symptom was the opposite: the queue was full, the router refused
     * the LeaseSet request outright, and the request was then written off as a 61s
     * timeout followed by a tunnel rebuild. The queue is drained every few milliseconds,
     * so waiting briefly keeps the request and costs a fraction of the drop.
     *
     * @throws Exception on crypto setup failure, or if the drain thread is interrupted
     */
    @Test
    public void fullClientQueueDoesNotLoseTheRequest() throws Exception {
        Destination dest = createDestination();
        StubI2CPMessageQueue queue = new StubI2CPMessageQueue(2);
        QueuedClientConnectionRunner queued =
                new QueuedClientConnectionRunner(_ctx, _cm, queue);
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                queued.sessionEstablished(new SessionConfig(dest)));
        queued.setSessionId(dest.calculateHash(), new SessionId(9));
        // fill the client's queue to its limit
        queue.blockingOffer();
        queue.blockingOffer();

        Job onFailed = namedJob("onFailed");
        queued.requestLeaseSet(dest.calculateHash(), createLeaseSet(dest), EXPIRATION_MS,
                null, onFailed);
        RequestLeaseSetJob job = lastRequestJob();
        // the client drains while the job is waiting to hand the message over
        Thread drain = new Thread(queue::drainOne);
        drain.setDaemon(true);
        drain.start();
        job.runJob();
        drain.join(10_000L);

        assertEquals("LeaseSet request was dropped instead of waiting for queue space",
                     1, queue.leaseSetRequests());
        assertEquals(0, countOf(onFailed));
        assertNotNull(queued.getLeaseRequest(dest.calculateHash()));
    }

    /**
     * <p>A lease set request built from an LS2 goes out in the classic lease
     * encoding, not the LS2 one.
     * <p>
     * An RVLSM body declares 44 bytes per lease, and the job only rebuilt a
     * lease whose expiry it was extending - so an LS2 destination whose leases
     * were already far enough out went out with 40 bytes per lease, and the
     * client read the next lease's gateway as this one's end time. The frame
     * itself was well-formed, so nothing between here and the client complained.
     *
     * @throws Exception on crypto setup failure or message serialization failure
     */
    @Test
    public void ls2LeaseIsRequestedInTheClassicEncoding() throws Exception {
        Destination dest = createDestination();
        StubI2CPMessageQueue queue = new StubI2CPMessageQueue(2);
        QueuedClientConnectionRunner queued =
                new QueuedClientConnectionRunner(_ctx, _cm, queue);
        SessionConfig config = new SessionConfig(dest);
        config.setOptions(new java.util.Properties());
        config.getOptions().setProperty("i2cp.leaseSetType",
                Integer.toString(DatabaseEntry.KEY_TYPE_LS2));
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                queued.sessionEstablished(config));
        queued.setSessionId(dest.calculateHash(), new SessionId(9));

        queued.requestLeaseSet(dest.calculateHash(), createLeaseSet2(dest), EXPIRATION_MS,
                null, null);
        RequestLeaseSetJob job = lastRequestJob();
        job.runJob();

        RequestVariableLeaseSetMessage request = queue.lastLeaseSetRequest();
        assertNotNull(request);
        assertEquals(1, request.getEndpoints());
        assertEquals(Lease.class, request.getEndpoint(0).getClass());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        request.writeMessage(out);
        // I2CP frame: four-byte length + one-byte type + 47-byte RVLSM body.
        assertEquals(52, out.size());
        byte[] wire = out.toByteArray();
        assertEquals(47,
                ((wire[0] & 0xff) << 24) |
                ((wire[1] & 0xff) << 16) |
                ((wire[2] & 0xff) << 8) |
                (wire[3] & 0xff));
    }

    /**
     * <p>A client that never drains must still be failed promptly rather than hanging the
     * job queue thread for the whole request timeout.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void wedgedClientFailsWithoutLosingTheRequestSlot() throws Exception {
        Destination dest = createDestination();
        StubI2CPMessageQueue queue = new StubI2CPMessageQueue(1);
        QueuedClientConnectionRunner queued =
                new QueuedClientConnectionRunner(_ctx, _cm, queue);
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                queued.sessionEstablished(new SessionConfig(dest)));
        queued.setSessionId(dest.calculateHash(), new SessionId(9));
        queue.blockingOffer();

        Job onFailed = namedJob("onFailed");
        queued.requestLeaseSet(dest.calculateHash(), createLeaseSet(dest), EXPIRATION_MS,
                null, onFailed);
        RequestLeaseSetJob job = lastRequestJob();

        long start = System.currentTimeMillis();
        job.runJob();
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(1, countOf(onFailed));
        assertNull(queued.getLeaseRequest(dest.calculateHash()));
        assertTrue("blocking on a wedged client must stay far below the request timeout, took "
                   + elapsed + "ms", elapsed < RequestLeaseSetJob.DEFAULT_SEND_WAIT * 10);
    }

    /**
     * <p>A client that is not reading its queue must not hold a job queue runner while the
     * router waits between attempts: the waits are requeues of the same job, so one run
     * costs one refused send. The attempt count and the request's own deadline still
     * bound the sequence, and the slot stays held until the last attempt fails.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void wedgedClientIsRetriedByRequeueNotBySleeping() throws Exception {
        Destination dest = createDestination();
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                _runner.sessionEstablished(new SessionConfig(dest)));
        _runner.setSessionId(dest.calculateHash(), new SessionId(9));
        when(_ctx.getProperty(eq(RequestLeaseSetJob.PROP_SEND_ATTEMPTS), anyInt()))
                .thenReturn(RequestLeaseSetJob.DEFAULT_SEND_ATTEMPTS);

        Job onFailed = namedJob("onFailed");
        _runner.requestLeaseSet(dest.calculateHash(), createLeaseSet(dest), EXPIRATION_MS,
                null, onFailed);
        RequestLeaseSetJob job = lastRequestJob();

        long start = System.currentTimeMillis();
        job.runJob();
        long elapsed = System.currentTimeMillis() - start;

        assertTrue("a refused send held the job runner for " + elapsed + "ms instead of requeueing",
                   elapsed < RequestLeaseSetJob.DEFAULT_SEND_WAIT);
        assertEquals("the first refusal failed the request instead of retrying",
                     0, countOf(onFailed));
        assertNotNull("the retry lost the session's request slot",
                      _runner.getLeaseRequest(dest.calculateHash()));
        assertEquals("the job was not requeued for another attempt", 2, countOf(job));
        assertEquals("the requeue did not wait for the client to drain",
                     NOW + RequestLeaseSetJob.retryDelay(RequestLeaseSetJob.DEFAULT_SEND_WAIT, 1),
                     job.getTiming().getStartAfter());

        // Each remaining attempt arrives on its own run; the last one fails the request.
        for (int attempt = 2; attempt < RequestLeaseSetJob.DEFAULT_SEND_ATTEMPTS; attempt++) {
            job.runJob();
            assertEquals("attempt " + attempt + " ended the request early", 0, countOf(onFailed));
        }
        job.runJob();
        assertEquals(1, countOf(onFailed));
        assertNull(_runner.getLeaseRequest(dest.calculateHash()));
        assertEquals("the retries ran past the attempt limit",
                     RequestLeaseSetJob.DEFAULT_SEND_ATTEMPTS, countOf(job));
    }

    /**
     * <p>A full client queue must delay the delivery status update, not lose it.
     *
     * <p>The job has a bounded requeue ladder for the case where the client has not been told
     * the message id yet, but the queue-full path fell straight out of the catch at the end of
     * runJob() - so the update was dropped on the first failed attempt, and the ladder's delay
     * was never applied. A client's queue clears in milliseconds, and the client is the only
     * party that can do anything with the outcome of its own message.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void fullClientQueueRequeuesTheDeliveryStatusUpdate() throws Exception {
        Destination dest = createDestination();
        StubI2CPMessageQueue queue = new StubI2CPMessageQueue(1);
        QueuedClientConnectionRunner queued =
                new QueuedClientConnectionRunner(_ctx, _cm, queue);
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                queued.sessionEstablished(new SessionConfig(dest)));
        queued.setSessionId(dest.calculateHash(), new SessionId(9));
        // the client is not reading, so the update cannot be handed over
        queue.blockingOffer();

        queued.updateMessageDeliveryStatus(dest, acceptedMessageId(queued, 4242L), 77L,
                                           MessageStatusMessage.STATUS_SEND_BEST_EFFORT_SUCCESS);
        Job update = lastStatusUpdateJob();
        assertEquals("the update was not queued once to begin with", 1, countOf(update));

        long startAfter = update.getTiming().getStartAfter();
        update.runJob();

        assertEquals("a delivery status update lost to a full client queue was not requeued",
                     2, countOf(update));
        assertTrue("the requeue did not delay the update for another attempt",
                   update.getTiming().getStartAfter() > startAfter);
    }

    /**
     * <p>The requeue ladder must stop, so a message whose status can never be delivered does not
     * spin the job queue forever.
     *
     * <p>One initial queueing plus {@code MAX_REQUEUE} retries, counted from what the job queue
     * was handed. The limit is private to the runner, so the expected total is spelled out here
     * and a change to it shows up as a failure rather than as more churn in the log.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void deliveryStatusUpdateStopsRequeueingAtTheAttemptLimit() throws Exception {
        Destination dest = createDestination();
        StubI2CPMessageQueue queue = new StubI2CPMessageQueue(1);
        QueuedClientConnectionRunner queued =
                new QueuedClientConnectionRunner(_ctx, _cm, queue);
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                queued.sessionEstablished(new SessionConfig(dest)));
        queued.setSessionId(dest.calculateHash(), new SessionId(9));
        queue.blockingOffer();

        queued.updateMessageDeliveryStatus(dest, acceptedMessageId(queued, 4243L), 77L,
                                           MessageStatusMessage.STATUS_SEND_BEST_EFFORT_SUCCESS);
        Job update = lastStatusUpdateJob();
        for (int attempt = 0; attempt < 200; attempt++) {
            update.runJob();
        }
        assertEquals("the update outlived its attempt limit", 1 + MAX_UPDATE_ATTEMPTS, countOf(update));
    }

    /** <p>Retries a delivery status update is allowed before it is abandoned. */
    private static final int MAX_UPDATE_ATTEMPTS = 60;

    /**
     * <p>A message id the runner has recorded as accepted, which is the state a real update
     * runs against: the router records it in {@code distributeMessage()} before it sends the
     * message, and until the client has been told the id the update is refused for a
     * different reason and never reaches the send at all.
     *
     * @param runner the runner whose accepted-id set is being seeded
     * @param idValue id to record
     * @return the id, for the caller to address the update to
     * @throws Exception if the runner's accepted-id set is not where this test expects it
     */
    private static MessageId acceptedMessageId(ClientConnectionRunner runner, long idValue)
            throws Exception {
        MessageId id = new MessageId();
        id.setMessageId(idValue);
        Field pending = ClientConnectionRunner.class.getDeclaredField("_acceptedPending");
        pending.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<MessageId> accepted = (Set<MessageId>) pending.get(runner);
        accepted.add(id);
        return id;
    }

    /**
     * <p>The delivery status update job the runner queued, by its job name.
     * Fails the test if the runner queued none.
     *
     * @return the last job named "Update Message Delivery Status" that the runner added
     */
    private Job lastStatusUpdateJob() {
        Job found = null;
        for (Job job : addedJobs()) {
            if ("Update Message Delivery Status".equals(job.getName())) {
                found = job;
            }
        }
        assertNotNull("expected a queued delivery status update", found);
        return found;
    }

    /**
     * <p>Once the request has been resolved elsewhere (slot cleared), a delayed
     * job run must bail out without delivering a second resolution.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void resolvedRequestIsNotAccountedAgain() throws Exception {
        Destination dest = createDestination();
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                _runner.sessionEstablished(new SessionConfig(dest)));
        Job onFailed = namedJob("onFailed");
        _runner.requestLeaseSet(dest.calculateHash(), createLeaseSet(dest), EXPIRATION_MS,
                null, onFailed);
        RequestLeaseSetJob job = lastRequestJob();
        LeaseRequestState state = _runner.getLeaseRequest(dest.calculateHash());
        assertNotNull(state);
        _runner.failLeaseRequest(state);
        job.runJob();
        assertEquals(0, countOf(onFailed));
        assertNull(_runner.getLeaseRequest(dest.calculateHash()));
    }

    /**
     * <p>The rerequest path re-runs the same state so the slot, callbacks, and
     * deadline survive, and stops after the bound.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void rerequestRequeuesSameStateWithinBound() throws Exception {
        Destination dest = createDestination();
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                _runner.sessionEstablished(new SessionConfig(dest)));
        _runner.requestLeaseSet(dest.calculateHash(), createLeaseSet(dest), EXPIRATION_MS,
                null, null);
        LeaseRequestState state = _runner.getLeaseRequest(dest.calculateHash());
        assertNotNull(state);
        assertTrue(_runner.rerequestAfterTransientPublishFailure(dest));
        assertSame(state, _runner.getLeaseRequest(dest.calculateHash()));
        assertTrue(_runner.rerequestAfterTransientPublishFailure(dest));
        assertTrue(_runner.rerequestAfterTransientPublishFailure(dest));
        assertFalse(_runner.rerequestAfterTransientPublishFailure(dest));
        assertFalse(_runner.rerequestAfterTransientPublishFailure(dest));
        // seed + 3 bounded retries
        assertEquals(4, countRequestJobs());
    }

    /**
     * <p>No pending lease request, no session, or null dest: no requeue.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void rerequestRequiresPendingRequest() throws Exception {
        Destination dest = createDestination();
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                _runner.sessionEstablished(new SessionConfig(dest)));
        assertFalse(_runner.rerequestAfterTransientPublishFailure(dest));
        assertFalse(_runner.rerequestAfterTransientPublishFailure(null));
        assertFalse(_runner.rerequestAfterTransientPublishFailure(createDestination()));
    }

    /**
     * <p>Netdb publish() rejects the client's LeaseSet as expired: the pending
     * request is promptly re-queued (seed + one retry per call) until the
     * bound, without disconnecting the client or failing the request.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void expiredLeaseSetRequeuesPendingRequest() throws Exception {
        Destination dest = createDestination();
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                _runner.sessionEstablished(new SessionConfig(dest)));
        SessionId id = new SessionId(3);
        _runner.setSessionId(dest.calculateHash(), id);
        Job onFailed = namedJob("onFailed");
        _runner.requestLeaseSet(dest.calculateHash(), createLeaseSet(dest), EXPIRATION_MS,
                null, onFailed);
        ClientMessageEventListener listener = new ClientMessageEventListener(_ctx, _runner, true);
        CreateLeaseSet2Message msg = expiredLeaseSetMessage(dest, id);

        listener.handleCreateLeaseSet(msg);
        assertEquals(2, countRequestJobs());
        assertNotNull(_runner.getLeaseRequest(dest.calculateHash()));

        // claims 2 and 3, then the bound stops requeueing
        listener.handleCreateLeaseSet(msg);
        listener.handleCreateLeaseSet(msg);
        assertEquals(4, countRequestJobs());
        listener.handleCreateLeaseSet(msg);
        listener.handleCreateLeaseSet(msg);
        assertEquals(4, countRequestJobs());

        assertEquals(0, countOf(onFailed));
        assertFalse(_runner.getIsDead());
    }

    /**
     * <p>Expiry rejection with no pending request must not queue or disconnect.
     *
     * @throws Exception on crypto setup failure generating the test destination's keys
     */
    @Test
    public void expiredLeaseSetWithoutPendingRequestDoesNothing() throws Exception {
        Destination dest = createDestination();
        assertEquals(SessionStatusMessage.STATUS_CREATED,
                _runner.sessionEstablished(new SessionConfig(dest)));
        _runner.setSessionId(dest.calculateHash(), new SessionId(4));
        ClientMessageEventListener listener = new ClientMessageEventListener(_ctx, _runner, true);
        int before = addedJobs().size();
        listener.handleCreateLeaseSet(expiredLeaseSetMessage(dest, new SessionId(4)));
        assertEquals(before, addedJobs().size());
        assertFalse(_runner.getIsDead());
    }

    private static Destination createDestination() throws Exception {
        Object[] pub = KeyGenerator.getInstance().generatePKIKeypair();
        Object[] sig = KeyGenerator.getInstance().generateSigningKeypair();
        Destination dest = new Destination();
        dest.setPublicKey((PublicKey) pub[0]);
        dest.setSigningPublicKey((SigningPublicKey) sig[0]);
        dest.setCertificate(new Certificate());
        return dest;
    }

    private static LeaseSet createLeaseSet(Destination dest) {
        LeaseSet set = new LeaseSet();
        set.setDestination(dest);
        Lease lease = new Lease();
        lease.setGateway(new Hash(new byte[Hash.HASH_LENGTH]));
        lease.setTunnelId(new TunnelId(5));
        lease.setEndDate(NOW + 2L * 60 * 1000);
        set.addLease(lease);
        return set;
    }

    /**
     * <p>An LS2 with one lease, ending an hour out.
     * <p>Far enough past the job's own expiry cap that the lease is not
     * extended - and a lease the job does not extend is the one it used to hand
     * to the message in the LS2 encoding, unchanged.
     *
     * @param dest the client's {@link Destination}, set as the lease set's owner
     * @return a {@link LeaseSet2} holding one {@link Lease2}
     */
    private static LeaseSet2 createLeaseSet2(Destination dest) {
        LeaseSet2 set = new LeaseSet2();
        set.setDestination(dest);
        Lease2 lease = new Lease2();
        lease.setGateway(new Hash(new byte[Hash.HASH_LENGTH]));
        lease.setTunnelId(new TunnelId(6));
        lease.setEndDate(System.currentTimeMillis() + 60L * 60 * 1000);
        set.addLease(lease);
        return set;
    }

    /**
     * <p>An LS2 with no leases is "in the past" by definition (earliest is -1),
     * so publish() throws before storing anything.
     *
     * @param dest the client's {@link Destination}, set as the lease set's owner
     * @param id   the session the message arrives on, echoed back in any reply
     * @return a {@link CreateLeaseSet2Message} carrying an empty lease set, which the
     *         netdb rejects as expired
     */
    private static CreateLeaseSet2Message expiredLeaseSetMessage(Destination dest, SessionId id) {
        LeaseSet2 ls = new LeaseSet2();
        ls.setDestination(dest);
        CreateLeaseSet2Message msg = new CreateLeaseSet2Message();
        msg.setSessionId(id);
        msg.setLeaseSet(ls);
        // required by the non-encrypted type check; publish() rejects first
        msg.setPrivateKey(new PrivateKey(EncType.ECIES_X25519, new byte[32]));
        return msg;
    }

    private Job namedJob(final String name) {
        return new JobImpl(_ctx) {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public void runJob() {
            }
        };
    }

    private List<Job> addedJobs() {
        ArgumentCaptor<Job> captor = ArgumentCaptor.forClass(Job.class);
        verify(_jobQueue, atLeastOnce()).addJob(captor.capture());
        return captor.getAllValues();
    }

    private RequestLeaseSetJob lastRequestJob() {
        RequestLeaseSetJob found = null;
        for (Job job : addedJobs()) {
            if (job instanceof RequestLeaseSetJob) {
                found = (RequestLeaseSetJob) job;
            }
        }
        assertNotNull("expected a queued RequestLeaseSetJob", found);
        return found;
    }

    private int countRequestJobs() {
        int n = 0;
        for (Job job : addedJobs()) {
            if (job instanceof RequestLeaseSetJob) {
                n++;
            }
        }
        return n;
    }

    private int countOf(Job target) {
        int n = 0;
        for (Job job : addedJobs()) {
            if (job == target) {
                n++;
            }
        }
        return n;
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    /**
     * <p>A bounded router-to-client queue whose client drains on demand.
     *
     * <p>Stands in for the in-JVM side of a client that has stopped reading: the queue is
     * full, so {@code offer} fails, and the request has to survive a brief wait rather than
     * be discarded.
     */
    private static class StubI2CPMessageQueue extends I2CPMessageQueue {
        private final LinkedBlockingQueue<I2CPMessage> _out;
        private final AtomicInteger _leaseSetRequests = new AtomicInteger();
        /** <p>The last lease set request handed over, for inspecting its encoding. */
        private volatile RequestVariableLeaseSetMessage _lastLeaseSetRequest;

        StubI2CPMessageQueue(int capacity) {
            _out = new LinkedBlockingQueue<>(capacity);
        }

        /** <p>Occupy one slot. */
        void blockingOffer() {
            _out.offer(new SessionStatusMessage());
        }

        /** <p>The client reads one message, freeing a slot for the router. */
        void drainOne() {
            _out.poll();
        }

        /**
         * <p>Count of lease set requests made.
         *
         * @return how many LeaseSet requests the router managed to hand over
         */
        int leaseSetRequests() {return _leaseSetRequests.get();}

        /**
         * <p>The lease set request the router last handed over.
         *
         * @return the request, null until one is offered
         */
        RequestVariableLeaseSetMessage lastLeaseSetRequest() {
            return _lastLeaseSetRequest;
        }

        @Override
        public boolean offer(I2CPMessage msg) {return record(msg, _out.offer(msg));}

        @Override
        public boolean offer(I2CPMessage msg, long timeout) throws InterruptedException {
            return record(msg, _out.offer(msg, timeout, TimeUnit.MILLISECONDS));
        }

        private boolean record(I2CPMessage msg, boolean accepted) {
            if (accepted && msg instanceof RequestVariableLeaseSetMessage) {
                _lastLeaseSetRequest = (RequestVariableLeaseSetMessage) msg;
                _leaseSetRequests.incrementAndGet();
            }
            return accepted;
        }

        @Override
        public I2CPMessage poll() {return _out.poll();}

        @Override
        public int pending() {return _out.size();}

        @Override
        public int writeBacklog() {return _out.size();}

        @Override
        public int remainingCapacity() {return _out.remainingCapacity();}

        @Override
        public void put(I2CPMessage msg) throws InterruptedException {_out.put(msg);}

        @Override
        public I2CPMessage take() throws InterruptedException {return _out.take();}
    }
}
