package net.i2p.router;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import net.i2p.data.DataHelper;
import net.i2p.router.message.HandleGarlicMessageJob;
import net.i2p.router.networkdb.kademlia.ExploreJob;
import net.i2p.router.networkdb.kademlia.HandleFloodfillDatabaseLookupMessageJob;
import net.i2p.router.networkdb.kademlia.IterativeSearchJob;
import net.i2p.router.networkdb.kademlia.RepublishLeaseSetJob;
import net.i2p.router.peermanager.PeerTestJob;
import net.i2p.router.tunnel.pool.TestJob;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.Clock;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.ThreadNames;

/**
 * <p>Prioritizes and executes router jobs with preference for earlier scheduled tasks.
 * Manages job queues, timing, and thread pool execution for router-internal operations only.
 * <p>
 * For use by the router only. Not to be used by applications or plugins.
 */
public class JobQueue {
    /**
     * <p>A job and the instant its run began, as one immutable value, so that a
     * reader taking both cannot observe a torn pair. A runner publishes one of
     * these in a single volatile write when it takes a job, and null when the
     * job is done, so a reader never sees a job alongside the start time of an
     * earlier run, and an idle runner reports nothing in flight.
     *
     * @since 0.9.72+
     */
    public static final class InFlight {
        /** <p>The job being executed, non-null. */
        public final Job _job;
        /** <p>The adjusted millisecond timestamp the run began at, never 0. */
        public final long _beganOn;

        /**
         * <p>Record one runner's job and the instant its run began, as the two
         * values the runner publishes together.
         *
         * @param job the job being executed, non-null
         * @param beganOn the adjusted millisecond timestamp the run began at
         */
        InFlight(Job job, long beganOn) {
            _job = job;
            _beganOn = beganOn;
        }
    }

    /** <p>Logger for the job queue. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;

    /** <p>Integer (runnerId) to JobQueueRunner for created runners. */
    private final Map<Integer, JobQueueRunner> _queueRunners;
    /**
     * <p>Highest runner key the allocator probes for a free slot. Keys are reused
     * as runners retire and are replaced, so a dense run of occupied keys below
     * this ceiling means the pool is at its practical size, and probing far past
     * it would mint keys nothing else in the class expects to find. Package
     * visible so the allocator's tests can pin where its probe stops.
     */
    static final int MAX_RUNNER_KEY = 10000;
    /** <p>Counter to identify a job runner. */
    private static final AtomicInteger _runnerId = new AtomicInteger(0);
    /** <p>List of jobs that are ready to run ASAP. */
    private final BlockingQueue<Job> _readyJobs;
    /** <p>List of high priority jobs that should run before others. */
    private final BlockingQueue<Job> _highPriorityJobs;
    /**
     * <p>SortedSet of jobs that are scheduled for running in the future, earliest first.
     * Typed as the concrete skip list because the pumper reads {@code first()}
     * as the minimum start time rather than re-deriving one per pass.
     */
    private final ConcurrentSkipListSet<Job> _timedJobs;
    /** <p>Queue of timed jobs that are ready to run (moved from _timedJobs when ready). */
    private final BlockingQueue<Job> _timedJobsReady;
    /**
     * <p>Membership index over the three ready queues, so duplicate detection is O(1).
     * Maintained exclusively through {@link #offerReady}, {@link #removeReady},
     * {@link #takeReady}, {@link #addTimed} and {@link #removeTimed} so that no
     * queue mutation can leave it stale.
     * <p>Membership is released at <em>dispatch</em>, not at completion:
     * {@link JobImpl#requeue} is called from {@code runJob()} on the running job
     * itself, so holding the entry until completion would swallow every
     * self-requeueing job.
     */
    private final Set<Job> _readyIndex;
    /**
     * <p>TestJob instances sitting in one of the ready queues or in
     * {@code _timedJobs}, i.e. what {@link #getTestJobCount} reports.
     * Maintained by the same helpers, so the pumper can sample it at 100 Hz
     * without walking three collections under _jobLock.
     * <p>
     * A set of the instances, not a counter. The same job can be re-added
     * while a stale entry of its own survives in {@code _timedJobs}: that set
     * is ordered on {@code getStartAfter()}, which {@code setStartAfter()}
     * mutates in place, and the pumper's own comment records that this "can
     * transiently break the ordering" — a {@code remove()} that then misses
     * skips the decrement while the matching {@code add()} still lands.
     * Measured on a live router: 451-490 TestJobs counted against 203 jobs of
     * every class in the queue. Membership is idempotent per instance, so
     * neither a double add nor a double remove can move the count, and a
     * missed removal costs at most one entry for a job that is really queued
     * instead of one increment per pass.
     *
     * @since 0.9.72+
     */
    private final Set<Job> _queuedTestJobs;
    /** <p>Job name to JobStat for that job. */
    private final ConcurrentHashMap<String, JobStats> _jobStats;
    /** <p>Thread pumping the ready jobs to the runners. */
    private final QueuePumper _pumper;
    /** <p>Will we allow the # job runners to grow beyond 1? */
    private volatile boolean _allowParallelOperation;
    /** <p>Have we been killed or are we alive? */
    private volatile boolean _alive;
    /** <p>Lock for the job queues. */
    private final Object _jobLock;
    /** <p>When the pumper wakes next. */
    private volatile long _nextPumperRun;

    /** <p>How many when we go parallel. */
    static int runners;
    static {
        int cores = SystemVersion.getCores();
        int maxRunners = 32;
        runners = SystemVersion.isSlow() ? 8 : Math.max(cores * 2, 12);
        if (runners > maxRunners) {runners = maxRunners;}
    }

    /** <p>Router.config parameter to override the max runners. */
    static final String PROP_MAX_RUNNERS = "router.maxJobRunners";
    /** <p>If a job is this lagged, spit out a warning, but keep going. */
    private static final long DEFAULT_LAG_WARNING = 5*1000L;
    /** <p>Job delay that logs a warning. */
    private long _lagWarning = DEFAULT_LAG_WARNING;
    /** <p>If a job is this lagged, the router is hosed, so spit out a warning (don't shut it down). */
    private static final long DEFAULT_LAG_FATAL = 30*1000L;
    /** <p>Job delay that restarts the router. */
    private long _lagFatal = DEFAULT_LAG_FATAL;
    /** <p>If a job takes this long to run, spit out a warning, but keep going. */
    private static final long DEFAULT_RUN_WARNING = 5*1000L;
    /** <p>Job run time that logs a warning. */
    private long _runWarning = DEFAULT_RUN_WARNING;
    /** <p>If a job takes this long to run, the router is hosed, so spit out a warning (don't shut it down). */
    private static final long DEFAULT_RUN_FATAL = 30*1000L;
    /** <p>Job run time that logs an error. */
    private long _runFatal = DEFAULT_RUN_FATAL;
    /** <p>Don't enforce fatal limits until the router has been up for this long. */
    private static final long DEFAULT_WARMUP_TIME = 15*60*1000L;
    /** <p>Startup time the lag checks ignore. */
    private long _warmupTime = DEFAULT_WARMUP_TIME;
    /** <p>Max ready and waiting jobs before we start dropping 'em - scale with runner count. */
    private static final int DEFAULT_MAX_WAITING_JOBS = SystemVersion.isSlow() ? 24 : 48;
    /**
     * <p>Resolved once from {@link #PROP_MAX_WAITING_JOBS} at construction.
     * {@link #shouldDrop(Job, int)} read it per addJob() that could exceed the cap.  A
     * non-positive value disables dropping.
     */
    private final int _maxWaitingJobs;
    /**
     * <p>Minimum lag (ms) before the drop policy activates.
     * Must be high enough to avoid drops during normal processing jitter;
     * low enough to shed load before queue saturation causes cascading failure.
     * 500ms means the drop gate is meaningful: with 48+ queued jobs AND
     * a half-second of observed lag, the scaler has failed to keep up.
     */
    private static final long MIN_LAG_TO_DROP = 500;

    /**
     * <p>Config key limiting how many jobs may wait for a job thread.
     *
     * @since 0.9.52+
     */
    private static final String PROP_MAX_WAITING_JOBS = "router.maxWaitingJobs";

    /**
     * <p>Queue runners wait on this whenever they're not doing anything, and
     * this gets notified *once* whenever there are ready jobs.
     */
    private final Object _runnerLock = new Object();

    /** <p>Dynamic scaling controller for adjusting runner count based on load. */
    private final JobQueueScaler _scaler;

    /** <p>Rate stat periods for the job statistics. */
    private static final long[] RATES = RateConstants.SHORT_TERM_RATES;

    /**
     * <p>Handle for the {@code jobQueue.readyJobs} stat, resolved once from the stat
     * created in the constructor.
     * <p>{@link #addJob(Job)} runs on every job enqueue, and looking the stat up
     * by name there costs a string-keyed {@code ConcurrentHashMap} read per
     * sample - the same cost {@link JobQueueRunner} removed from the completion
     * path in its {@code resolveStats()}.
     */
    private final RateStat _readyJobsStat;
    /**
     * <p>Handle for the {@code jobQueue.queuedJobs} stat, resolved once from the
     * stat created in the constructor, for the same reason as
     * {@link #_readyJobsStat}.
     */
    private final RateStat _queuedJobsStat;

    /** <p>Track dropped jobs for UI display. */
    private final AtomicInteger _droppedJobsCount = new AtomicInteger();

    /**
     * <p>Job classes dropped since the last aggregated backlog row, so that row can
     * name what was thrown away instead of one job at a time. Bounded by the number of
     * job classes the router has.
     */
    private final Map<String, AtomicInteger> _dropTally = new ConcurrentHashMap<>();

    /** <p>When the aggregated backlog row last went out, for the interval gate. */
    private final AtomicLong _lastDropLogTime = new AtomicLong();

    /**
     * <p>Shortest gap between two aggregated backlog rows, in ms. A backlog that
     * starts dropping jobs drops them by the thousand: measured over one boot the
     * queue wrote one row per dropped job - 1,135 rows in the single minute its
     * backlog peaked, 2,574 over the boot - and the finding that mattered, which
     * classes went and how many of each, was spread across all of them.
     *
     * @since 0.9.72+
     */
    static final long DROP_LOG_INTERVAL_MS = 60 * 1000L;

    /**
     * <p>Job classes an aggregated row names, busiest first, before the rest are
     * folded into one segment.
     *
     * @since 0.9.72+
     */
    static final int DROP_LOG_CLASSES = 6;

    /**
     * <p>Widest emitted line of an aggregated row, in characters. Job class names are
     * long, so the breakdown is packed onto as many lines as it needs rather than run
     * out to one long row.
     *
     * @since 0.9.72+
     */
    static final int DROP_LOG_LINE_CHARS = 90;

    /** <p>Busiest job class first, then by name, so the row reads the same way twice. */
    private static final Comparator<Map.Entry<String, Integer>> BUSIEST_CLASS_FIRST = (a, b) -> {
        int byCount = Integer.compare(b.getValue(), a.getValue());
        return byCount != 0 ? byCount : a.getKey().compareTo(b.getKey());
    };

    /**
     * <p>Does not start the pumper. Caller MUST call startup.
     *
     * @param context the router context supplying properties, logs and stat manager
     */
    public JobQueue(RouterContext context) {
        _context = context;
        _log = context.logManager().getLog(JobQueue.class);
        _maxWaitingJobs = _context.getProperty(PROP_MAX_WAITING_JOBS, DEFAULT_MAX_WAITING_JOBS);

        _context.statManager().createRequiredRateStat("jobQueue.droppedJobs", "Scheduled jobs dropped due to insane overload", "JobQueue", RATES);
        _context.statManager().createRequiredRateStat("jobQueue.queuedJobs", "Scheduled jobs in queue", "JobQueue", RATES);
        _context.statManager().createRequiredRateStat("jobQueue.readyJobs", "Ready and waiting scheduled jobs", "JobQueue", RATES);
        _context.statManager().createRateStat("jobQueue.testJobCount", "Number of TestJob instances in queue", "JobQueue", RATES);
        // Every scale event used to create or destroy OS threads, and nothing counted
        // it: the add/remove lines are logged at INFO, which is off by default, so the
        // churn was invisible in a running router. This is the counter that makes the
        // scaler's thread traffic measurable. Read the add count, not the average.
        _context.statManager().createRateStat("jobQueue.runnerThreadCreations", "Job runner threads created", "JobQueue", RATES);
        // The registry's size says how many runners the queue believes it has; this
        // counts the threads actually inside a runner loop. They are recorded on the
        // same check so a reader can put the two side by side: live threads above the
        // registry count are runners that lost their slot, or never had one, and are
        // still pulling jobs off the queue.
        _context.statManager().createRateStat("jobQueue.runnerThreads", "Job runner threads actually running", "JobQueue", RATES);
        // Removed: jobQueue.testJobHardLimit (already documented in GraphGroups as removed from the console). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here was measured.
        // following are for JobQueueRunner
        _context.statManager().createRateStat("jobQueue.jobRun", "Duration of scheduled jobs", "JobQueue", RATES);
        _context.statManager().createRequiredRateStat("jobQueue.jobRunSlow", "Duration of jobs that take over a second (ms)", "JobQueue", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("jobQueue.jobWait", "Time a scheduled job stays queued before running (ms)", "JobQueue", RATES);
        _context.statManager().createRequiredRateStat("jobQueue.jobLag", "Delay before waiting jobs are run (ms)", "JobQueue", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });

        _readyJobs = new LinkedBlockingQueue<>();
        _highPriorityJobs = new LinkedBlockingQueue<>();
        _timedJobs = new ConcurrentSkipListSet<>(new JobComparator());
        _timedJobsReady = new LinkedBlockingQueue<>();
        _readyIndex = Collections.newSetFromMap(new ConcurrentHashMap<>(256));
        _queuedTestJobs = Collections.newSetFromMap(new ConcurrentHashMap<Job, Boolean>(64));
        _jobLock = new Object();
        _queueRunners = new ConcurrentHashMap<>(runners);
        _jobStats = new ConcurrentHashMap<>();
        _pumper = new QueuePumper();
        _scaler = new JobQueueScaler(context, this);
        // Both stats above are required stats, so they always exist here; the
        // null guards in addJob() are only for a stat removed later by
        // StatManager, which addRateData() also tolerates by doing nothing.
        _readyJobsStat = _context.statManager().getRate("jobQueue.readyJobs");
        _queuedJobsStat = _context.statManager().getRate("jobQueue.queuedJobs");
    }

    /**
     * <p>Claim the job in {@code _readyIndex} before {@code offer()} publishes it,
     * so a concurrent {@link #addJob(Job)} sees it as already queued in that window.
     *
     * @param job the job being published
     * @param queue the ready queue to publish it to
     */
    private void offerReady(Job job, BlockingQueue<Job> queue) {
        _readyIndex.add(job);
        if (job instanceof TestJob) {_queuedTestJobs.add(job);}
        queue.offer(job);
    }

    /**
     * <p>Remove from a ready queue, releasing the index and TestJob claims only if
     * the job was actually present.
     *
     * @param job the job to remove
     * @param queue the ready queue to remove it from
     * @return true if the job was in the queue and has been removed
     */
    private boolean removeReady(Job job, BlockingQueue<Job> queue) {
        if (!queue.remove(job)) return false;
        _readyIndex.remove(job);
        if (job instanceof TestJob) {_queuedTestJobs.remove(job);}
        return true;
    }

    /**
     * <p>Dispatch from a ready queue, releasing the index claim here rather than at
     * completion.
     *
     * @param queue the ready queue to dispatch from
     * @return the next job, or null if the queue was empty
     */
    private Job takeReady(BlockingQueue<Job> queue) {
        Job job = queue.poll();
        if (job == null) return null;
        _readyIndex.remove(job);
        if (job instanceof TestJob) {_queuedTestJobs.remove(job);}
        return job;
    }

    /**
     * <p>Add to the future-scheduled skip list, keeping {@link #_queuedTestJobs} in step.
     *
     * @param job the job scheduled for a future time
     */
    private void addTimed(Job job) {
        _timedJobs.add(job);
        if (job instanceof TestJob) {_queuedTestJobs.add(job);}
    }

    /**
     * <p>Remove from the future-scheduled skip list.
     *
     * @param job the job to unschedule
     * @return true if the job was scheduled and has been removed
     */
    private boolean removeTimed(Job job) {
        if (!_timedJobs.remove(job)) return false;
        if (job instanceof TestJob) {_queuedTestJobs.remove(job);}
        return true;
    }

    /**
     * <p>Enqueue the specified job for normal processing.
     *
     * @param job job to add to the queue
     */
    public void addJob(Job job) {
        if (job == null || !_alive) {
            if (_log.shouldWarn() && job != null) {
                _log.warn("Adding the job blocked -> " + job + " * Queue alive: " + _alive);
            }
            return;
        }

        int numReady;
        boolean alreadyExists;
        boolean dropped = false;
        boolean readyNow = false;
        long now = _context.clock().now();
        long start = job.getTiming().getStartAfter();
        if (start > now + 3*24*60*60*1000L && _log.shouldWarn()) {
            _log.warn("Scheduled a job far in the future -> " + job +
                      " * Starts: " + DataHelper.formatTime(start));
        }
        // O(1) index lookup; it covers _timedJobsReady too, whose jobs the pumper has
        // promoted and which are as ready as those in _readyJobs.
        alreadyExists = _readyIndex.contains(job);
        numReady = getReadyCount();

        if (!alreadyExists) {
            // _timedJobs is ConcurrentSkipListSet — safe to modify outside the lock.
            boolean removed = removeTimed(job);

            if (removed && _log.shouldWarn()) {_log.warn("Removed " + job + " from queue and"
                                                         + " rescheduled -> Duplicate instance");}

            if (removed) {
                // It was already scheduled, so re-arm it with the caller's start
                // time. Leaving it out of every queue here dropped the job outright,
                // and the warning above promises "rescheduled" - a periodic job that
                // never runs again is not something the router recovers from.
                if (start <= now) {
                    job.getTiming().setStartAfter(now);
                    if (job instanceof JobImpl) {((JobImpl) job).madeReady(now);}
                    offerReady(job, _readyJobs);
                    readyNow = true;
                } else {
                    addTimed(job);
                    if (start < _nextPumperRun) {
                        synchronized (_jobLock) {
                            _jobLock.notifyAll();
                        }
                    }
                }
            } else if (shouldDrop(job, numReady)) {
                job.dropped();
                dropped = true;
            } else {
                if (start <= now) {
                    job.getTiming().setStartAfter(now);
                    if (job instanceof JobImpl) {((JobImpl) job).madeReady(now);}
                    offerReady(job, _readyJobs);
                    readyNow = true;
                } else {
                    addTimed(job);
                    if (_log.shouldDebug()) {
                        long diff = _nextPumperRun - start;
                        _log.debug("Waking pumper: job " + job.getName() +
                                   " early by " + diff + "ms");
                    }
                    // Wake pumper if this job is due before its next scheduled run.
                    // Must be inside _jobLock to pair with the pumper's wait() call.
                    if (start < _nextPumperRun) {
                        synchronized (_jobLock) {
                            _jobLock.notifyAll();
                        }
                    }
                }
            }
        }

        // Wake runners waiting in getNext() — outside _jobLock to avoid
        // contention with runners checking the queues.
        if (readyNow) {
            synchronized (_runnerLock) {
                _runnerLock.notifyAll();
            }
        }

        RateStat readyStat = _readyJobsStat;
        if (readyStat != null) {readyStat.addData(numReady);}
        RateStat queuedStat = _queuedJobsStat;
        if (queuedStat != null) {queuedStat.addData(_timedJobs.size());}

        if (dropped) {
            _context.statManager().addRateData("jobQueue.droppedJobs", 1);
            _droppedJobsCount.incrementAndGet();
            if (_log.shouldDebug()) {
                _log.debug("Dropped " + job + " due to backlog -> Ready jobs: " + numReady);
            }
            String key = job.getName();
            JobStats stats = _jobStats.get(key);
            if (stats == null) {
                stats = new JobStats(key);
                JobStats old = _jobStats.putIfAbsent(key, stats);
                if (old != null) {stats = old;}
            }
            stats.jobDropped();
            recordDropForLog(key, numReady);
        }
    }

    /**
     * <p>Count a dropped job against its class and, at most once an interval, write one
     * row for everything dropped since the last one.
     * <p>The compare-and-set claims the window before the row is built, so a backlog
     * dropping jobs on twenty threads still produces one row per interval rather than
     * one row per job. A drop counted after the snapshot waits for the next row; the
     * per-job detail is still available at DEBUG.
     *
     * @param name the dropped job's class, as {@link Job#getName()} reports it
     * @param readyJobs how many jobs were ready when this one was dropped
     */
    private void recordDropForLog(String name, int readyJobs) {
        _dropTally.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
        long now = _context.clock().now();
        long last = _lastDropLogTime.get();
        if (!dropRowDue(now, last) || !_lastDropLogTime.compareAndSet(last, now)) {
            return;
        }
        if (!_log.shouldWarn()) {
            return;
        }
        // getAndSet, not remove: a drop landing on another thread while the row is
        // being built belongs to the next row, not to a lost count.
        Map<String, Integer> since = new HashMap<>(_dropTally.size() * 2);
        for (Map.Entry<String, AtomicInteger> entry : _dropTally.entrySet()) {
            int count = entry.getValue().getAndSet(0);
            if (count > 0) {
                since.put(entry.getKey(), count);
            }
        }
        if (since.isEmpty()) {
            return;
        }
        if (_log.shouldWarn())
            _log.warn(dropSummaryLine(since, readyJobs, getMaxLag(), DROP_LOG_CLASSES));
    }

    /**
     * <p>Pure decision: whether an aggregated backlog row may go out now.
     * <p>The first drop after a quiet queue logs at once - a router that starts
     * dropping jobs is worth a row immediately - and after that no more than one row
     * per {@link #DROP_LOG_INTERVAL_MS}.
     *
     * @param now the current time in ms
     * @param lastEmittedMs when the last row went out, 0 if none has
     * @return true to write a row now
     * @since 0.9.72+
     */
    static boolean dropRowDue(long now, long lastEmittedMs) {
        return lastEmittedMs <= 0 || now - lastEmittedMs >= DROP_LOG_INTERVAL_MS;
    }

    /**
     * <p>Build the aggregated backlog row: how many jobs went, which classes they were,
     * and the queue state that dropped them. Built apart from the queue so the wording
     * and the folding can be pinned without a running router.
     * <p>Each class is a {@code Class XyzJob: n} segment rather than a bare
     * {@code XyzJob: n}. A tally key is prose in this tree, and a camelCase class name in
     * the key position reads as a broken sentence - {@code * DropLookupFailedJob: 568 *
     * IterativeSearchJob: 567} named two classes and no relationship - while the name
     * itself stays whole in the value, where it is what the reader greps for.
     *
     * @param byClass how many of each class went since the last row, never empty
     * @param readyJobs how many jobs were ready when the last one was dropped
     * @param maxLagMs how far behind the earliest queued job is, ms
     * @param classesShown classes named before the rest are folded into one segment
     * @return the row, one arrow, the breakdown on continuation lines
     * @since 0.9.72+
     */
    static String dropSummaryLine(Map<String, Integer> byClass, int readyJobs, long maxLagMs,
                                  int classesShown) {
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(byClass.entrySet());
        entries.sort(BUSIEST_CLASS_FIRST);
        int total = 0;
        for (Map.Entry<String, Integer> entry : entries) {
            total += entry.getValue();
        }
        List<String> segments = new ArrayList<>(classesShown + 1);
        int folded = 0;
        for (Map.Entry<String, Integer> entry : entries) {
            if (segments.size() < classesShown) {
                segments.add("Class " + entry.getKey() + ": " + entry.getValue());
            } else {
                folded += entry.getValue();
            }
        }
        if (folded > 0) {
            segments.add("Other classes: " + folded);
        }
        StringBuilder sb = new StringBuilder(192);
        sb.append("Dropped jobs due to backlog -> ").append(total)
          .append(total == 1 ? " job" : " jobs");
        appendSegments(sb, segments, DROP_LOG_LINE_CHARS);
        List<String> state = new ArrayList<>(2);
        state.add("Ready jobs: " + readyJobs);
        state.add("Max lag: " + DataHelper.formatDuration(maxLagMs));
        appendSegments(sb, state, DROP_LOG_LINE_CHARS);
        return sb.toString();
    }

    /**
     * <p>Append the segments as continuation lines, packing as many as fit and starting
     * a new line when the next one would pass the width. A segment is never split - a
     * job class name or a duration broken across two lines is unreadable and ungreppable.
     *
     * @param sb the row being built
     * @param segments the {@code key: value} segments to place, in the order to show them
     * @param lineWidth widest emitted line, in characters
     */
    private static void appendSegments(StringBuilder sb, List<String> segments, int lineWidth) {
        int nl = sb.lastIndexOf("\n");
        int lineStart = nl < 0 ? 0 : nl + 1;
        for (String segment : segments) {
            if (sb.length() - lineStart + segment.length() + 3 > lineWidth) {
                sb.append("\n* ");
                // the line begins after the newline we just wrote
                lineStart = sb.length() - 2;
            } else {
                sb.append(" * ");
            }
            sb.append(segment);
        }
    }

    /**
     * <p>Enqueue the specified job at the top of the queue, ahead of all
     * normal-priority jobs.  The job is exempt from the drop policy and its
     * scheduled start time is overridden to run immediately.  Any existing
     * copy in the timed or ready queues is removed first, so promotion can
     * never cause the job to run twice.
     *
     * @param job the job to promote to the front of the queue
     */
    public void addJobToTop(Job job) {
        if (job == null || !_alive) {
            if (_log.shouldWarn() && job != null) {
                _log.warn("Adding the job to the top blocked -> " + job + " * Queue alive: " + _alive);
            }
            return;
        }

        synchronized (_jobLock) {
            // Promote any scheduled copy so the job runs once (now) instead of
            // twice (now, plus again when the timed copy matures).
            if (removeTimed(job) && _log.shouldWarn()) {
                _log.warn("Removed " + job + " from queue and promoted"
                          + " to top -> Duplicate instance");
            }
            // remove() is O(n) on a LinkedBlockingQueue but the queue is always small (< 100).
            // Calling it unconditionally on all three avoids a second linear
            // scan for contains().
            removeReady(job, _timedJobsReady);
            removeReady(job, _readyJobs);
            removeReady(job, _highPriorityJobs);
            if (job instanceof JobImpl) {((JobImpl) job).madeReady(_context.clock().now());}
            offerReady(job, _highPriorityJobs);
        }

        // Wake up runners in case they're waiting
        synchronized (_runnerLock) {
            _runnerLock.notifyAll();
        }
    }

    /**
     * <p>Remove a job from the job queue.
     *
     * @param job the job to remove from the queue
     */
    public void removeJob(Job job) {
        synchronized (_jobLock) {
            if (removeTimed(job)) return;
            if (removeReady(job, _timedJobsReady)) return;
            removeReady(job, _readyJobs);
            removeReady(job, _highPriorityJobs);
        }
    }

    /**
     * <p>Number of jobs ready to be executed.
     *
     * @return count of ready jobs in normal, high priority, and timed-ready queues
     */
    public int getReadyCount() {
        return _readyJobs.size() + _highPriorityJobs.size() + _timedJobsReady.size();
    }

    /**
     * <p>Dropped jobs count (resets on read).
     *
     * @return number of jobs dropped since last call
     */
    public int getAndResetDroppedCount() {
        return _droppedJobsCount.getAndSet(0);
    }

    /**
     * <p>Maximum lag time for jobs waiting in the queue.
     * This is the delay between when the earliest job was supposed to start
     * and the current time.  Uses peek() on each FIFO queue — the head
     * element is the oldest and therefore has the highest lag.
     *
     * @return maximum lag in milliseconds, or 0 if all queues are empty
     */
    public long getMaxLag() {
        long now = _context.clock().now();
        long maxLag = 0;

        Job j = _timedJobsReady.peek();
        if (j != null) {
            JobTiming jt = j.getTiming();
            if (jt != null) {
                long lag = now - jt.getStartAfter();
                if (lag > maxLag) maxLag = lag;
            }
        }

        j = _highPriorityJobs.peek();
        if (j != null) {
            JobTiming jt = j.getTiming();
            if (jt != null) {
                long lag = now - jt.getStartAfter();
                if (lag > maxLag) maxLag = lag;
            }
        }

        j = _readyJobs.peek();
        if (j != null) {
            JobTiming jt = j.getTiming();
            if (jt != null) {
                long lag = now - jt.getStartAfter();
                if (lag > maxLag) maxLag = lag;
            }
        }

        return maxLag;
    }

    /**
     * <p>Maximum duration of currently running jobs.
     * This measures how long active jobs have been executing,
     * which is important when all runners are busy but queue is empty.
     *
     * @return max duration in milliseconds of any currently running job, or 0 if no jobs running
     * @since 0.9.68+
     */
    public long getMaxActiveJobDuration() {
        long now = _context.clock().now();
        long maxDuration = 0;

        for (JobQueueRunner runner : _queueRunners.values()) {
            InFlight f = runner.getInFlight();
            if (f != null && f._beganOn > 0) {
                long duration = now - f._beganOn;
                if (duration > maxDuration) {
                    maxDuration = duration;
                }
            }
        }

        return maxDuration;
    }

    /**
     * <p>Average lag time for jobs waiting in the queue.
     * This is the average delay between when jobs were supposed to start
     * and the current time across all ready jobs.
     * <p>
     * Uses weakly-consistent iteration on each BlockingQueue — concurrent
     * additions/removals may be missed or double-counted, but the result
     * is a sufficient approximation for diagnostics and scoring.
     *
     * @return average lag in milliseconds, or 0 if queue is empty
     * @since 0.9.68+
     */
    public long getAvgLag() {
        long now = _context.clock().now();
        long totalLag = 0;
        int jobCount = 0;

        // Check timed jobs
        for (Job job : _timedJobsReady) {
            JobTiming jt = job.getTiming();
            if (jt != null) {
                long lag = now - jt.getStartAfter();
                if (lag > 0) {
                    totalLag += lag;
                    jobCount++;
                }
            }
        }

        // Check ready jobs
        for (Job job : _readyJobs) {
            JobTiming jt = job.getTiming();
            if (jt != null) {
                long lag = now - jt.getStartAfter();
                if (lag > 0) {
                    totalLag += lag;
                    jobCount++;
                }
            }
        }

        // Check high priority jobs
        for (Job job : _highPriorityJobs) {
            JobTiming jt = job.getTiming();
            if (jt != null) {
                long lag = now - jt.getStartAfter();
                if (lag > 0) {
                    totalLag += lag;
                    jobCount++;
                }
            }
        }

        return jobCount > 0 ? totalLag / jobCount : 0;
    }

    /**
     * <p>Checks whether a late job should be dropped.
     *
     * @param job the job being considered
     * @param numReady the jobs already waiting to run
     * @return true to drop the job instead of running it
     */
    private boolean shouldDrop(Job job, int numReady) {
        if (_maxWaitingJobs <= 0) return false;
        if (!_allowParallelOperation) return false;
        if (numReady > _maxWaitingJobs) {
            Class<? extends Job> cls = job.getClass();
            String jobName = cls.getName();
            if (getMaxLag() >= MIN_LAG_TO_DROP) {
                if (cls == RepublishLeaseSetJob.class) {return false;}
                // Never drop leaseset lifecycle jobs: renewal, refresh, and batch
                // minting must always proceed even when the queue is backlogged,
                // otherwise the renewal cycle dies and services become unreachable
                if (jobName.contains("ExpireLeasesJob") ||
                    jobName.contains("RefreshClientLeaseSetsJob") ||
                    jobName.contains("BatchRepublishJob") ||
                    jobName.contains("OnRepublishFailure") ||
                    jobName.contains("OnRepublishSuccess")) {
                    return false;
                }
                // Don't drop critical tunnel management jobs
                if (jobName.equals("net.i2p.router.tunnel.pool.TunnelPoolManager$RemoveSlowTunnelsJob")) {return false;}
                // Drop timeout-based jobs when lagging to reduce queue pressure
                if (jobName.contains("SendTimeoutJob") || jobName.contains("VerifyTimeout") || jobName.contains("FloodOnlyLookupTimeout")) {return true;}
                // Drop non-critical verification jobs when lagging
                if (jobName.contains("DropLookupFoundJob") || jobName.contains("DropLookupFailedJob") ||
                    jobName.contains("DirectLookupJob") || jobName.contains("DirectLookupMatch")) {return true;}
                if (cls == PeerTestJob.class) {
                    return true;
                }
                if (cls == ExploreJob.class ||
                    cls == HandleFloodfillDatabaseLookupMessageJob.class ||
                    cls == HandleGarlicMessageJob.class ||
                    cls == IterativeSearchJob.class) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * <p>Enable parallel job execution and start additional queue runner threads.
     * After calling this, multiple jobs may execute concurrently.
     */
    public void allowParallelOperation() {
        _allowParallelOperation = true;
        int requested = _context.getProperty(PROP_MAX_RUNNERS, runners);
        // Cap to 2× cores to prevent context-switching death spirals
        int capped = Math.min(requested, Math.max(SystemVersion.getCores() * 2, 16));
        if (requested > capped && _log.shouldWarn()) {
            _log.warn("Capping job runners from " + requested + " to " + capped +
                      " (2× cores) to prevent CPU thrashing");
        }
        runQueue(capped);
    }

    /**
     * <p>Initialize and start the job queue pumper thread.
     * Does not start the job runner threads.
     */
    public void startup() {
        _alive = true;
        I2PThread pumperThread = new I2PThread(_pumper, "JobQPumper", true);
        pumperThread.setPriority(Thread.MAX_PRIORITY);
        pumperThread.start();
        _scaler.startup();
    }

    /**
     * <p>Shutdown the job queue, stopping all runners and clearing all jobs.
     */
    void shutdown() {
        _alive = false;
        // The queues below are cleared without running dropped() or any
        // timeout callback, so tell the batch-test subsystem to reclaim its
        // slots, pending selectors, rounds, and buffer itself; anything left
        // behind here would hold a permit that nothing will ever return.
        TestJob.onJobQueueShutdown(_context);
        _scaler.shutdown();
        synchronized (_jobLock) {
            _timedJobs.clear();
            _timedJobsReady.clear();
            _readyJobs.clear();
            _highPriorityJobs.clear();
            // The queues are now empty, so the derived state must go too.
            _readyIndex.clear();
            _queuedTestJobs.clear();
            _jobLock.notifyAll();
        }
        Job poison = new PoisonJob();
        for (JobQueueRunner runner : _queueRunners.values()) {
            runner.stopRunning();
            _readyJobs.offer(poison);
        }
        _queueRunners.clear();
        _jobStats.clear();
        _runnerId.set(0);
    }

    /**
     * <p>Check if the job queue is currently alive and processing jobs.
     * Public so subsystems that queue long-lived work, notably
     * {@link TestJob}'s batch dispatch, can refuse to hand it new jobs once
     * the queue is gone — addJob() silently discards then, which would leave
     * their internal state waiting on a pump that never runs.
     *
     * @return true if the queue is alive and running
     */
    public boolean isAlive() {return _alive;}

    /**
     * <p>The in-flight job that has been running longest, with the instant its run
     * began, read as one consistent value.
     * <p>Each runner publishes its in-flight job and that job's start time in a
     * single write, and a runner that is idle contributes nothing, so an idle
     * queue reports null. Reading the two separately made it possible to pair a
     * job that had just begun with the timestamp left over from the runner's
     * previous run, and to report a job that had finished as one still running.
     *
     * @return the longest-running in-flight job, null when no job is in flight
     * @since 0.9.72+
     */
    public InFlight getLongestRunningJob() {
        InFlight longest = null;
        for (JobQueueRunner runner : _queueRunners.values()) {
            InFlight f = runner.getInFlight();
            // earliest start = longest run; a runner that has never run a job
            // reports 0 and is not in flight, so it is skipped
            if (f != null && f._beganOn > 0
                && (longest == null || f._beganOn < longest._beganOn)) {
                longest = f;
            }
        }
        return longest;
    }

    /**
     * <p>When the in-flight job that has been running longest began.
     *
     * @return timestamp in milliseconds, or -1 when no job is in flight
     */
    public long getLastJobBegin() {
        InFlight f = getLongestRunningJob();
        return f != null ? f._beganOn : -1;
    }

    /**
     * <p>Timestamp of when the last job finished execution.
     *
     * @return timestamp in milliseconds when the last job ended, or -1 if no jobs have run
     */
    public long getLastJobEnd() {
        long when = -1;
        for (JobQueueRunner runner : _queueRunners.values()) {
            long cur = runner.getLastEnd();
            if (cur > when) {when = cur;}
        }
        return when;
    }

    /**
     * <p>The in-flight job that has been running longest - the one worth naming
     * when the queue looks stuck.
     *
     * @return the job, null when no job is in flight
     */
    public Job getLastJob() {
        InFlight f = getLongestRunningJob();
        return f != null ? f._job : null;
    }

    /**
     * <p>Next job in queue.
     *
     * @return the next runnable job in priority order, or null once the queue
     *         has been shut down
     */
    Job getNext() {
        while (_alive) {
            try {
                // First check high-priority jobs
                Job j = takeReady(_highPriorityJobs);
                if (j != null) {
                    if (j.getJobId() == POISON_ID) break;
                    return j;
                }

                // Check timed jobs ready queue first (O(1) instead of iterating skip list)
                j = takeReady(_timedJobsReady);
                if (j != null) {
                    if (j.getJobId() == POISON_ID) break;
                    return j;
                }

                // Check normal priority jobs (non-blocking — we wait below)
                j = takeReady(_readyJobs);
                if (j != null) {
                    if (j.getJobId() == POISON_ID) break;
                    return j;
                }

                // All queues empty — wait for notification from addJob() or the pumper.
                // 50ms timeout serves as a safety net for shutdown/poison checks.
                synchronized (_runnerLock) {
                    _runnerLock.wait(50);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        if (_log.shouldWarn()) {_log.warn("Job no longer alive -> Returning null");}
        return null;
    }

    /**
     * <p>Start the job queue with the specified number of runner threads.
     * Does nothing if parallel operation is not enabled and runners already exist.
     *
     * @param numThreads the number of runner threads to start
     */
    public synchronized void runQueue(int numThreads) {
        if ((!_queueRunners.isEmpty()) && (!_allowParallelOperation)) return;

        if (_queueRunners.size() < numThreads) {
            int before = _queueRunners.size();
            // Lowest free keys, holes filled before the range is extended: a
            // scale-down leaves non-contiguous keys behind, and starting at
            // size() would put a new runner over a live one still in the map.
            int[] keys = freeRunnerKeys(_queueRunners.keySet(), numThreads - before);
            for (int key : keys) {
                JobQueueRunner runner = new JobQueueRunner(_context, key);
                _queueRunners.put(Integer.valueOf(key), runner);
                runner.setName("JobQueue" + ThreadNames.seq(_runnerId.incrementAndGet()));
                runner.setPriority(Thread.MAX_PRIORITY);
                runner.start();
                countRunnerCreated();
            }
            if (_log.shouldInfo()) {
                _log.info("Increasing queue runners from " + before +
                          " to " + _queueRunners.size());
            }
        } else if (_log.shouldWarn()) {
            if (_queueRunners.size() == numThreads) {_log.warn("Already have " + numThreads + " threads");}
            else {_log.warn("Already have " + _queueRunners.size() + " threads, not decreasing");}
        }
    }

    /**
     * <p>Removes an exiting runner from the registry, and only while it still
     * holds the slot its key names.
     *
     * A runner key names a reusable slot, not permanent ownership. Scale-down
     * unregisters an idle runner, a later scale-up hands that same key to a
     * replacement, and only after that does the retired thread reach here.
     * Removing by key alone would unregister the replacement instead: it keeps
     * taking jobs, so it never goes idle, and nothing can retire it again while
     * its thread outlives the registry's knowledge of it.
     * Package-private for use by {@link JobQueueRunner}.
     *
     * @param id the key the exiting runner was registered under
     * @param runner the runner that is exiting, dropped only while it is still
     *               the one registered under id
     * @since 0.9.72+
     */
    void removeRunner(int id, JobQueueRunner runner) {
        // The two-argument remove is atomic, and JobQueueRunner does not
        // override equals(), so the comparison is object identity.
        _queueRunners.remove(Integer.valueOf(id), runner);
    }

    /**
     * <p>The runner holding a registry slot, if any. Package-private so a test can
     * name the object that owns a key, which is what separates an owner's own
     * cleanup from a stale runner deleting its replacement.
     *
     * @param id the key to look up
     * @return the runner registered under it, or null when the slot is free
     * @since 0.9.72+
     */
    JobQueueRunner registeredRunner(int id) {return _queueRunners.get(Integer.valueOf(id));}

    /**
     * <p>Current number of active job runners.
     * Package-private for use by {@link JobQueueScaler}.
     *
     * @return the number of active runners
     * @since 0.9.68+
     */
    public int getActiveRunnerCount() {
        return _queueRunners.size();
    }

    /**
     * <p>How many runner threads are inside their loop right now, in every job
     * queue this JVM holds. Read beside {@link #getActiveRunnerCount()}: the
     * registry's size is what the queue believes it has and what the scaler
     * sizes from, this is what is really running. A count above the registry's
     * is a runner that lost its slot, or never had one, and is still pulling
     * jobs - outside every limit the scaler enforces.
     *
     * @return the number of live runner threads, at least 0
     * @since 0.9.72+
     */
    int getLiveRunnerThreadCount() {
        return JobQueueRunner.getLiveThreadCount();
    }

    /**
     * <p>Current maximum number of job runners allowed.
     * Returns the RAM-adjusted limit if scaler is active and RAM is constrained,
     * otherwise returns the hard limit (2× configured).
     *
     * @return the current effective maximum runner limit
     * @since 0.9.68+
     */
    public int getMaxRunnerCount() {
        int configured = _context.getProperty(PROP_MAX_RUNNERS, runners);
        int hardLimit = configured * 2;
        // Cap to 2× cores
        int cpuCap = Math.max(SystemVersion.getCores() * 2, 16);
        hardLimit = Math.min(hardLimit, cpuCap);
        if (_scaler != null && _scaler.isAlive()) {
            int ramLimit = _scaler.getCurrentMaxRunners();
            return Math.min(hardLimit, ramLimit);
        }
        return hardLimit;
    }

    /**
     * <p>Request additional job runners for an anticipated burst.
     * Delegates to JobQueueScaler, which holds the request as a lease that
     * expires on its own. Repeated calls under one reason accumulate, so a
     * caller with a standing request should use {@link #setJobRunners} instead.
     *
     * @param count  number of additional runners to reserve
     * @param reason  label for logging and tracking
     * @param autoReleaseMs  if &gt; 0, the request stops counting after this many ms
     * @since 0.9.70+
     */
    public void requestJobRunners(int count, String reason, long autoReleaseMs) {
        _scaler.requestRunners(count, reason, autoReleaseMs);
    }

    /**
     * <p>Release previously requested job runners.
     *
     * @param count  number of runners to release
     * @param reason  must match the reason used in requestJobRunners
     * @since 0.9.70+
     */
    public void releaseJobRunners(int count, String reason) {
        _scaler.releaseRunners(count, reason);
    }

    /**
     * <p>Set the runners a subsystem is holding, replacing any previous request
     * under the same reason. A caller that wants to keep a standing request
     * refreshes it here on each pass, in one call, so the floor never
     * transiently drops to zero the way a release-then-request pair allows.
     *
     * @param reason  label for logging and tracking, non-null
     * @param count  runners to hold; zero withdraws the request
     * @param ttlMs  how long the request stays in force, refreshed by each call
     * @since 0.9.72+
     */
    public void setJobRunners(String reason, int count, long ttlMs) {
        _scaler.setRunners(reason, count, ttlMs);
    }

    /**
     * <p>Add additional job runners to the pool. Fewer than requested may start
     * when no free registry keys are left below {@link #MAX_RUNNER_KEY}.
     * Package-private for use by JobQueueScaler.
     *
     * @param count the number of runners to add, or 0 or fewer for none
     * @since 0.9.68+
     */
    synchronized void addRunners(int count) {
        if (!_allowParallelOperation || !_alive) {
            if (_log.shouldDebug())
                _log.debug("Adding runners blocked -> Parallel operation: " + _allowParallelOperation
                           + " * Alive: " + _alive);
            return;
        }

        int[] keys = freeRunnerKeys(_queueRunners.keySet(), count);
        for (int key : keys) {
            JobQueueRunner runner = new JobQueueRunner(_context, key);
            _queueRunners.put(Integer.valueOf(key), runner);
            runner.setName("JobQueue" + ThreadNames.seq(_runnerId.incrementAndGet()));
            if (_log.shouldDebug())
                _log.debug("Starting a runner -> Key: " + key + " * Total runners: " + _queueRunners.size());
            runner.start();
            countRunnerCreated();
        }

        if (_log.shouldInfo()) {
            _log.info("Added " + keys.length + (keys.length == count ? "" : " of " + count) +
                      " runners -> Total runners: " + _queueRunners.size());
        }
    }

    /**
     * <p>Picks registry keys that no runner currently holds.
     *
     * Scale-down retires whichever runners happen to be idle, so the free keys
     * are normally holes through the live range rather than a block above it. An
     * allocator that takes the first hole and then claims the next count keys in
     * sequence puts a new runner over every live one inside that range; the
     * runner it replaced keeps working, unregistered, where no scale-down can
     * reach it again. Each key is therefore tested on its own.
     *
     * @param occupied the keys with a runner registered right now, read only,
     *                 never null, may be empty
     * @param count how many keys to find, or 0 or fewer for none
     * @return up to count distinct keys in ascending order, none of them
     *         occupied; fewer than count once the probe reaches
     *         {@link #MAX_RUNNER_KEY} with slots still wanted
     * @since 0.9.72+
     */
    static int[] freeRunnerKeys(Set<Integer> occupied, int count) {
        if (count <= 0) {return new int[0];}

        int[] keys = new int[count];
        int found = 0;
        for (int key = 0; key <= MAX_RUNNER_KEY && found < count; key++) {
            if (!occupied.contains(Integer.valueOf(key))) {keys[found++] = key;}
        }

        return found == count ? keys : Arrays.copyOf(keys, found);
    }

    /**
     * <p>Count one runner thread creation. A scale event used to create or destroy
     * OS threads, and the only trace was an INFO line that the default log level
     * hides, so the thread traffic was invisible and unmeasurable. Read the add
     * count of the stat, not its average.
     *
     * @since 0.9.72+
     */
    private void countRunnerCreated() {
        _context.statManager().addRateData("jobQueue.runnerThreadCreations", 1);
    }

    /**
     * <p>Remove idle job runners from the pool.
     * Package-private for use by JobQueueScaler.
     * Only removes runners that are not currently processing a job.
     *
     * @param maxToRemove the maximum number of runners to remove
     * @return the number of runners actually removed
     * @since 0.9.68+
     */
    synchronized int removeIdleRunners(int maxToRemove) {
        if (!_alive) return 0;
        int removed = 0;
        Iterator<Map.Entry<Integer, JobQueueRunner>> iter = _queueRunners.entrySet().iterator();
        while (iter.hasNext() && removed < maxToRemove) {
            Map.Entry<Integer, JobQueueRunner> entry = iter.next();
            JobQueueRunner runner = entry.getValue();
            // Only remove if runner is idle (not processing a job)
            if (runner.getCurrentJob() == null) {
                runner.stopRunning();
                iter.remove();
                removed++;
            }
        }
        if (removed > 0 && _log.shouldInfo()) {
            _log.info("Removed " + removed + " idle runners -> Total runners: " + _queueRunners.size());
        }
        return removed;
    }

    /** <p>Thread pumping the ready jobs to the runners. */
    private final class QueuePumper implements Runnable, Clock.ClockUpdateListener, RouterClock.ClockShiftListener {
        /**
         * <p>Scratch buffer for the jobs a single pass promotes out of _timedJobs,
         * reused across passes so a 100 Hz pumper does not allocate per pass.
         * Emptied after the move so it never retains Job references between passes.
         */
        private final List<Job> _toMove = new ArrayList<>();

        /** <p>Builds the queue pumper thread. */
        public QueuePumper() {
            _context.clock().addUpdateListener(this);
            ((RouterClock) _context.clock()).addShiftListener(this);
        }

        /**
         * <p>Pump jobs from the scheduling queue to the runner queue.
         * <p>
         * The iteration and removal of _timedJobs happens outside the lock
         * because ConcurrentSkipListSet supports safe concurrent iteration.
         * Only the wait/notify signaling needs _jobLock, reducing contention
         * with addJob() which must also acquire _jobLock.
         */
        @Override
        public void run() {
            try {
                while (_alive) {
                    long now = _context.clock().now();
                    long timeToWait = -1;
                    int movedJobs = 0;
                    try {
                        // first() *is* the minimum: _timedJobs is ordered on getStartAfter().
                        // It throws on an empty set, hence the guard. -1 means "due
                        // now", which the wait ladder below turns into the shortest interval.
                        Job first = _timedJobs.isEmpty() ? null : _timedJobs.first();
                        long minWaitTime = -1;
                        if (first != null) {
                            long timeLeft = first.getTiming().getStartAfter() - now;
                            if (timeLeft > 0) {minWaitTime = timeLeft;}
                        }
                        // Weakly-consistent iteration, so no _jobLock is held and addJob()
                        // is not blocked. Walk everything rather than stopping at the first
                        // future job: setStartAfter() and offsetChanged() mutate the key
                        // concurrently and can transiently break the ordering.
                        _toMove.clear();
                        for (Job j : _timedJobs) {
                            if (j.getTiming().getStartAfter() <= now) {
                                _toMove.add(j);
                            }
                        }
                        // Move ready jobs to timed jobs ready queue
                        for (Job j : _toMove) {
                            if (!removeTimed(j)) {continue;}
                            if (j instanceof JobImpl) ((JobImpl)j).madeReady(now);
                            j.getTiming().setStartAfter(now);
                            offerReady(j, _timedJobsReady);
                            movedJobs++;
                        }
                        _toMove.clear();
                        timeToWait = minWaitTime;
                        // Cap the wait time to prevent long delays for periodic jobs
                        if (timeToWait > 10000) {
                            timeToWait = 500;
                        }
                        if (movedJobs > 0 && _log.shouldInfo()) {
                            _log.infoThrottled("jq-timed-jobs-moved",
                                               "Pumper moved " + movedJobs +
                                               " jobs to the timed ready queue -> Next wait: " +
                                               timeToWait + "ms");
                        }
                        // O(1) counter now, so this 100 Hz pass is cheap enough to sample
                        // a stat that only feeds a graph.
                        int testJobCount = _queuedTestJobs.size();
                        if (testJobCount > 0) {
                            _context.statManager().addRateData("jobQueue.testJobCount", testJobCount);
                        }
                        boolean highLoad = SystemVersion.getCPULoadAvg() > 98 || SystemVersion.getCPULoad() > 98;
                        // More aggressive checking - don't wait long when jobs are close to ready
                        if (timeToWait < 0) {
                            timeToWait = highLoad ? 50 : 10;
                        } else if (timeToWait < 10) {
                            timeToWait = highLoad ? 20 : 5;
                        } else if (timeToWait < 100) {
                            timeToWait = highLoad ? 50 : 25;
                        } else if (timeToWait < 1000) {
                            timeToWait = highLoad ? 200 : 100;
                        } else if (timeToWait < 5*1000L) {
                            timeToWait = highLoad ? 500 : 250;
                        } else {
                            // For jobs > 5s away, check more frequently to prevent large queues
                            timeToWait = highLoad ? 1000 : 500;
                        }
                        _nextPumperRun = _context.clock().now() + timeToWait;
                        // Wait outside the critical section — addJob() is not blocked
                        synchronized (_jobLock) {
                            _jobLock.wait(timeToWait);
                        }
                        // Wake runners blocked in getNext() so they can
                        // pick up jobs we just moved to _timedJobsReady.
                        if (movedJobs > 0) {
                            synchronized (_runnerLock) {
                                _runnerLock.notifyAll();
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            } catch (Exception t) {
                if (_log.shouldError()) {_log.error("Job pumper thread died -> Ready jobs are no longer run", t);}
            } finally {
                _context.clock().removeUpdateListener(this);
                ((RouterClock) _context.clock()).removeShiftListener(this);
            }
        }
        /** <p>Handle a clock offset change. */

        public void offsetChanged(long delta) {
            updateJobTimings(delta);
            synchronized (_jobLock) {_jobLock.notifyAll();}
        }
        /** <p>Handle a clock shift event. */

        public void clockShift(long delta) {
            if (delta < 0) offsetChanged(delta);
            else {
                synchronized (_jobLock) {_jobLock.notifyAll();}
            }
        }
    }

    /**
     * <p>Shifts the scheduled job times by a clock change.
     * <p>
     * One shift per timing. A recurring job that requeued itself inside runJob()
     * sits in a queue and in its runner at the same moment, and the pumper may
     * have promoted it to the ready queue as well, so the same timing is
     * reachable through several of the collections below. Shifted twice, its next
     * start lands 2 * delta away and the error survives the next requeue; missed
     * entirely, as a job in the ready queue used to be, getMaxLag() and getAvgLag()
     * report the clock change as queue lag, and the tunnel pools back off on it.
     * The set is keyed on identity because two different jobs of the same class
     * are different jobs; JobTiming defines no equality of its own.
     *
     * @param delta the clock change, in ms
     */
    void updateJobTimings(long delta) {
        Set<JobTiming> updated = Collections.newSetFromMap(new IdentityHashMap<JobTiming, Boolean>());
        synchronized (_jobLock) {
            for (Job j : _timedJobs) {
                shiftTiming(j.getTiming(), delta, updated);
            }
            for (Job j : _readyJobs) {
                shiftTiming(j.getTiming(), delta, updated);
            }
            for (Job j : _highPriorityJobs) {
                shiftTiming(j.getTiming(), delta, updated);
            }
            for (Job j : _timedJobsReady) {
                shiftTiming(j.getTiming(), delta, updated);
            }
        }
        synchronized (_runnerLock) {
            for (JobQueueRunner runner : _queueRunners.values()) {
                Job job = runner.getCurrentJob();
                if (job != null)
                    shiftTiming(job.getTiming(), delta, updated);
            }
        }
    }

    /**
     * <p>Shifts one job's timing by the clock change, at most once per shift.
     * A job with no timing of its own is skipped rather than ending the pass:
     * the poison job {@link JobQueue#shutdown()} queues to wake the runners
     * reports none, as getMaxLag() already assumes.
     *
     * @param timing the timing to shift, null if the job has none
     * @param delta the clock change, in ms
     * @param updated the timings already shifted this pass, keyed on identity
     * @since 0.9.72+
     */
    static void shiftTiming(JobTiming timing, long delta, Set<JobTiming> updated) {
        if (timing != null && updated.add(timing))
            timing.offsetChanged(delta);
    }

    /**
     * <p>Update stats.
     *
     * @param job the job that just finished a run, used for its name and timing
     * @param doStart the millisecond timestamp when the job actually began
     * @param origStartAfter the previously recorded scheduled start time
     * @param duration the wall-clock milliseconds the run consumed, never negative
     */
    void updateStats(Job job, long doStart, long origStartAfter, long duration) {
        if (_context.router() == null) return;
        String key = job.getName();
        // Fix lag calculation: use actual job start time, not current time
        long actualStart = job.getTiming().getStartAfter();
        long lag = doStart - actualStart;
        MessageHistory hist = _context.messageHistory();
        long uptime = _context.router().getUptime();

        if (lag < 0) lag = 0;
        if (duration < 0) duration = 0;

        JobStats stats = _jobStats.get(key);
        if (stats == null) {
            stats = new JobStats(key);
            JobStats old = _jobStats.putIfAbsent(key, stats);
            if (old != null) stats = old;
        }
        stats.jobRan(duration, lag);

        String dieMsg = null;
        if (lag > _lagWarning) {
            dieMsg = "Too much lag for " + job.getName() + " Job: " + lag + "ms with run time of " + duration + "ms";
        } else if (duration > _runWarning) {
            dieMsg = "Run too long for " + job.getName() + " Job: " + lag + "ms lag with run time of " + duration + "ms";
        }
        if (dieMsg != null) {
            if (_log.shouldWarn()) {_log.warn(dieMsg);}
            if (hist != null) hist.messageProcessingError(-1, JobQueue.class.getName(), dieMsg);
        }

        if ((lag > _lagFatal) && (uptime > _warmupTime)) {
            if (_log.shouldWarn()) {_log.log(Log.WARN, "Router is incredibly overloaded or there is an error");}
            return;
        }

        if ((uptime > _warmupTime) && (duration > _runFatal) && _log.shouldWarn()) {
            _log.log(Log.WARN, "Router is incredibly overloaded (slow CPU?) or there is an error");
        }
    }

    /** <p>Job id that stops the pumper. */
    private static final int POISON_ID = -99999;

    /** <p>Queue entry that stops the pumper. */
    private static class PoisonJob implements Job {
        /**
         * <p>Sentinel job that ends a runner thread when dequeued.
         */
        private PoisonJob() {}

        @Override
        public String getName() {return null;}
        @Override
        public long getJobId() {return POISON_ID;}
        @Override
        public JobTiming getTiming() {return null;}
        @Override
        public void runJob() { /* No-op - poison sentinel, not a real job */ }
        @Override
        public void dropped() { /* No-op - poison sentinel, not a real job */ }
    }

    /** <p>Orders the jobs by their next run time. */
    private static class JobComparator implements Comparator<Job>, Serializable {
        /**
         * <p>Orders jobs by scheduled start time, then by job ID.
         */
        private JobComparator() {}

          @Override
          public int compare(Job l, Job r) {
              if (l.equals(r)) return 0;
              long ld = l.getTiming().getStartAfter() - r.getTiming().getStartAfter();
              if (ld < 0) return -1;
              if (ld > 0) return 1;
              // Use Long.compare to avoid overflow when comparing job IDs
              // Job IDs are unique, so this should be sufficient
              return Long.compare(l.getJobId(), r.getJobId());
         }
     }

    /**
     * <p>Collect statistics about jobs currently in the queue.
     * This includes jobs that are ready, timed, active, and just finished.
     *
     * @param readyJobs collection to populate with ready jobs
     * @param timedJobs collection to populate with timed/scheduled jobs
     * @param activeJobs collection to populate with currently running jobs
     * @param justFinishedJobs collection to populate with recently finished jobs
     * @return the number of queue runners currently active
     */
    public int getJobs(Collection<Job> readyJobs, Collection<Job> timedJobs,
                       Collection<Job> activeJobs, Collection<Job> justFinishedJobs) {
        for (JobQueueRunner runner :_queueRunners.values()) {
            Job job = runner.getCurrentJob();
            if (job != null) activeJobs.add(job);
            else {
                job = runner.getLastJob();
                if (job != null) justFinishedJobs.add(job);
            }
        }
        synchronized (_jobLock) {
            readyJobs.addAll(_readyJobs);
            readyJobs.addAll(_highPriorityJobs);
            timedJobs.addAll(_timedJobs);
        }
        readyJobs.addAll(_timedJobsReady);
        return _queueRunners.size();
    }

    /**
     * <p>All job statistics collected by the queue.
     *
     * @return unmodifiable collection of JobStats for all job types
     */
    public Collection<JobStats> getJobStats() {
        return Collections.unmodifiableCollection(_jobStats.values());
    }

    /**
     * <p>Count the number of TestJob instances currently queued in the job queue.
     * This includes both ready jobs and timed jobs waiting to be executed.
     * <p>
     * O(1): maintained by the queue-mutation helpers, because the pumper samples
     * it on every pass and walking three collections under _jobLock was
     * measurable work for a stat that only feeds a graph.
     * <p>
     * Counted as set membership, so an instance queued in two places at once is
     * counted once — see {@link #_queuedTestJobs} for why the counter this
     * replaces over-reported by more than twice on a live router.
     * <p>Counts a pumper-promoted job in {@link #_timedJobsReady} as queued.
     * Those jobs are due to run now, so omitting them understated the queue;
     * this matches the {@code jobQueue.testJobCount} description and the
     * admission check in {@link #addJob(Job)}, which treats them as ready.
     *
     * @return the total number of TestJob instances in the queue
     */
    public int getTestJobCount() {
        return _queuedTestJobs.size();
    }

    /**
     * <p>Count TestJob instances that are ready to run or currently running
     * (excluding future-scheduled timed jobs). Used by the scaler to determine
     * whether TestJobs are dominating runner resources right now.
     *
     * @return the number of ready/active TestJob instances
     * @since 0.9.70+
     */
    public int getReadyTestJobCount() {
        int count = 0;
        synchronized (_jobLock) {
            for (Job job : _readyJobs) {
                if (job instanceof TestJob) {
                    count++;
                }
            }
            for (Job job : _highPriorityJobs) {
                if (job instanceof TestJob) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * <p>Count TestJob instances sitting in {@code _timedJobs} with a start time in
     * the future — a retest round re-armed to wait out a delay rather than a
     * round waiting to run.
     * <p>
     * Each of those still holds a TestJob instance slot and a test registration,
     * and the instance bound the batch pump applies counts them, so a saturated
     * bound could be made of parked rounds rather than of tests on the wire: a
     * live router held 512 of 512 while the ready-queue totals stayed near 200.
     * This is the number that decides whether that bound is doing its job or
     * shutting the pump off.
     * <p>
     * Walks the timed set instead of keeping a counter: a job's start time is
     * mutated in place by {@code setStartAfter()} — see {@link #_queuedTestJobs}
     * for what counter arithmetic over that set cost — so only the set itself
     * can say what is future-scheduled right now. The walk is bounded by the
     * timed-queue depth (a couple of hundred on a live router) and runs once per
     * batch pump pass, not per job.
     *
     * @return the number of future-scheduled TestJob instances
     * @since 0.9.72+
     */
    public int getParkedTestJobCount() {
        long now = _context.clock().now();
        int count = 0;
        for (Job job : _timedJobs) {
            if (job instanceof TestJob && job.getTiming().getStartAfter() > now) {
                count++;
            }
        }
        return count;
    }

}
