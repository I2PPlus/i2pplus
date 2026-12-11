package net.i2p.router;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <p>
 * Collects and maintains statistical data for job execution performance. Tracks run counts, execution times, drop rates, and pending time metrics for job queue monitoring and optimization.
 * Public for router console only.
 * For use by the router only. Not to be used by applications or plugins.
 */
public class JobStats {
    /** <p>The name of the job being tracked. */
    private final String _job;
    /** <p>Runs of the job counted. */
    private final AtomicLong _numRuns = new AtomicLong();
    /** <p>Runs of the job dropped. */
    private final AtomicLong _numDropped = new AtomicLong();
    /** <p>Total run time, in ms. */
    private final AtomicLong _totalTime = new AtomicLong();
    /** <p>Longest run so far, in ms. */
    private volatile long _maxTime;
    /** <p>Shortest run so far, in ms. */
    private volatile long _minTime;
    /** <p>Total time spent pending, in ms. */
    private final AtomicLong _totalPendingTime = new AtomicLong();
    /** <p>Longest pending time so far, in ms. */
    private volatile long _maxPendingTime;
    /** <p>Shortest pending time so far, in ms. */
    private volatile long _minPendingTime;
    /** <p>When the job last ran. */
    private volatile long _lastRunTime;

    /** <p>Recent executions kept for a normal job. */
    private static final int DEFAULT_MAX_RECENT_ENTRIES = 500;
    /** <p>Recent executions kept for a high frequency job. */
    private static final int HIGH_FREQ_MAX_RECENT_ENTRIES = 5000;
    /** <p>Jobs whose recent window is enlarged. */
    private static final Set<String> HIGH_FREQ_JOBS = new HashSet<>(Arrays.asList(
        "NetDb Direct RouterInfo Lookup",
        "Direct Lookup Match",
        "Verify NetDb Lookup for Failing Peer"
    ));
    /** <p>Time window covered by the recent executions. */
    private static final long RECENT_WINDOW_MS = 10 * 1000L;

    /** <p>True while recent executions are recorded. */
    private static volatile boolean recentTrackingEnabled;
    /** <p>When a viewer last requested the tracking. */
    private static volatile long lastTrackingEnableTime;
    /** <p>Time tracking stays on after the last viewer. */
    private static final long TRACKING_TIMEOUT_MS = 60 * 1000L;  // Keep tracking for 60s after last view

    /** <p>Recent executions this job keeps. */
    private final int _maxRecentEntries;
    /** <p>Ring holding the recent executions. */
    private final RecentExecution[] _recentExecutions;
    /** <p>Write index into the recent ring. */
    private volatile int _recentIndex = 0;
    /** <p>Recent executions recorded so far. */
    private final AtomicInteger _recentCount = new AtomicInteger();

    /** <p>One recorded recent execution. */
    private static class RecentExecution {
        /** <p>When the execution ran. */
        final long timestamp;
        /** <p>Run time of the execution, in ms. */
        final long runTime;
        /** <p>Pending time of the execution, in ms. */
        final long lag;

        /**
         * <p>Records one recent execution.
         *
         * @param timestamp when the execution ran
         * @param runTime the run time, in ms
         * @param lag the pending time, in ms
         */
        RecentExecution(long timestamp, long runTime, long lag) {
            this.timestamp = timestamp;
            this.runTime = runTime;
            this.lag = lag;
        }
    }

    /**
     * <p>Enable recent execution tracking for a period of time.
     * Call this when rendering the /jobs page.
     * Tracking will remain enabled for 60 seconds after last enable.
     */
    public static void enableRecentTracking() {
        recentTrackingEnabled = true;
        lastTrackingEnableTime = System.currentTimeMillis();
    }

    /**
     * <p>Check if recent tracking should be active.
     * Returns true if enabled and within timeout period.
     * @return whether recent tracking enabled
     */
    public static boolean isRecentTrackingEnabled() {
        if (!recentTrackingEnabled) return false;
        // Auto-disable after timeout
        if (System.currentTimeMillis() - lastTrackingEnableTime > TRACKING_TIMEOUT_MS) {
            recentTrackingEnabled = false;
            return false;
        }
        return true;
    }

    /**
     * <p>Force disable recent tracking immediately.
     */
    public static void disableRecentTracking() {
        recentTrackingEnabled = false;
    }

    /**
     * <p>Create statistics tracker for a named job type.
     *
     * @param name the job type being tracked; names in {@link #HIGH_FREQ_JOBS}
     *             get a larger recent-execution window
     */
    public JobStats(String name) {
        _job = name;
        _maxTime = -1;
        _minTime = -1;
        _maxPendingTime = -1;
        _minPendingTime = -1;
        _maxRecentEntries = HIGH_FREQ_JOBS.contains(name) ? HIGH_FREQ_MAX_RECENT_ENTRIES : DEFAULT_MAX_RECENT_ENTRIES;
        _recentExecutions = new RecentExecution[_maxRecentEntries];
    }

    /**
     * <p>Record that a job of this type has executed.
     *
     * @param runTime the time in milliseconds the job took to execute
     * @param lag the time in milliseconds the job spent waiting in the queue
     */
    public void jobRan(long runTime, long lag) {
        _numRuns.incrementAndGet();
        _totalTime.addAndGet(runTime);
        if ((_maxTime < 0) || (runTime > _maxTime)) {_maxTime = runTime;}
        if ((_minTime < 0) || (runTime < _minTime)) {_minTime = runTime;}
        _totalPendingTime.addAndGet(lag);
        if ((_maxPendingTime < 0) || (lag > _maxPendingTime)) {_maxPendingTime = lag;}
        if ((_minPendingTime < 0) || (lag < _minPendingTime)) {_minPendingTime = lag;}

        long now = System.currentTimeMillis();
        _lastRunTime = now;

        if (isRecentTrackingEnabled()) {
            int idx = _recentIndex;
            _recentExecutions[idx] = new RecentExecution(now, runTime, lag);
            _recentIndex = (idx + 1) % _maxRecentEntries;
            if (_recentCount.get() < _maxRecentEntries) {
                _recentCount.incrementAndGet();
            }
        }
    }
    /**
     * <p>Time of the last run.
     *
     * @return the start time of the last run in milliseconds since the epoch,
     *         or 0 if the job has never run
     */
    public long getLastRunTime() {return _lastRunTime;}

    /**
     * <p>Record that a job of this type was dropped due to overload.
     */
    public void jobDropped() {_numDropped.incrementAndGet();}

    /**
     * <p>Number of jobs that were dropped.
     *
     * @return the count of dropped jobs
     * @since 0.9.19
     */
    public long getDropped() {return _numDropped.get();}

    /**
     * <p>Name of this job type.
     *
     * @return the job name
     */
    public String getName() {return _job;}

    /**
     * <p>Maximum number of recent execution entries tracked.
     *
     * @return the max recent entries limit
     */
    public int getMaxRecentEntries() {return _maxRecentEntries;}

    /**
     * <p>Total number of times this job type has run.
     *
     * @return the run count
     */
    public long getRuns() {return _numRuns.get();}

    /**
     * <p>Total execution time for all runs of this job type.
     *
     * @return total time in milliseconds
     */
    public long getTotalTime() {return _totalTime.get();}

    /**
     * <p>Maximum execution time for a single run of this job type.
     *
     * @return maximum time in milliseconds, or -1 if never run
     */
    public long getMaxTime() {return _maxTime;}

    /**
     * <p>Minimum execution time for a single run of this job type.
     *
     * @return minimum time in milliseconds, or -1 if never run
     */
    public long getMinTime() {return _minTime;}

    /**
     * <p>Average execution time for this job type.
     *
     * @return average time in milliseconds per run, or 0 if never run
     */
    public double getAvgTime() {
        long numRuns = _numRuns.get();
        if (numRuns > 0) {return _totalTime.get() / (double) numRuns;}
        else {return 0;}
    }
    /**
     * <p>Total pending/wait time for all runs of this job type.
     *
     * @return total pending time in milliseconds
     */
    public long getTotalPendingTime() {return _totalPendingTime.get();}

    /**
     * <p>Maximum pending/wait time for a single run of this job type.
     *
     * @return maximum pending time in milliseconds, or -1 if never run
     */
    public long getMaxPendingTime() {return _maxPendingTime;}

    /**
     * <p>Minimum pending/wait time for a single run of this job type.
     *
     * @return minimum pending time in milliseconds, or -1 if never run
     */
    public long getMinPendingTime() {return _minPendingTime;}

    /**
     * <p>Average pending/wait time for this job type.
     *
     * @return average pending time in milliseconds per run, or 0 if never run
     */
    public double getAvgPendingTime() {
        long numRuns = _numRuns.get();
        if (numRuns > 0) {return _totalPendingTime.get() / (double) numRuns;}
        else {return 0;}
    }
    /**
     * <p>Summarise the executions that fell inside the recent tracking window.
     *
     * @return run counts and time totals restricted to the recent tracking
     *         window, with -1 for the maxima and minima if no run fell in it
     */
    public RecentStats getRecentStats() {
        long now = System.currentTimeMillis();
        long cutoff = now - RECENT_WINDOW_MS;

        long recentRuns = 0;
        long recentTotalTime = 0;
        long recentMaxTime = -1;
        long recentMinTime = -1;
        long recentTotalPending = 0;
        long recentMaxPending = -1;
        long recentMinPending = -1;

        int count = _recentCount.get();
        int idx = _recentIndex;

        for (int i = 0; i < count; i++) {
            int actualIdx = (idx - count + i + _maxRecentEntries) % _maxRecentEntries;
            RecentExecution re = _recentExecutions[actualIdx];
            if (re == null) continue;

            if (re.timestamp >= cutoff) {
                recentRuns++;
                recentTotalTime += re.runTime;
                recentTotalPending += re.lag;

                if (recentMaxTime < 0 || re.runTime > recentMaxTime) recentMaxTime = re.runTime;
                if (recentMinTime < 0 || re.runTime < recentMinTime) recentMinTime = re.runTime;
                if (recentMaxPending < 0 || re.lag > recentMaxPending) recentMaxPending = re.lag;
                if (recentMinPending < 0 || re.lag < recentMinPending) recentMinPending = re.lag;
            }
        }

        return new RecentStats(recentRuns, recentTotalTime, recentMaxTime, recentMinTime,
                              recentTotalPending, recentMaxPending, recentMinPending);
    }

    /**
     * <p>Totals over the most recent runs of one job type.
     */
    public static class RecentStats {
/** <p>Number of runs. */
        public final long runs;
/** <p>Total time across all runs. */
        public final long totalTime;
/** <p>Maximum time of all runs. */
        public final long maxTime;
/** <p>Minimum time of all runs. */
        public final long minTime;
/** <p>Total pending time across all runs. */
        public final long totalPendingTime;
/** <p>Maximum pending time. */
        public final long maxPendingTime;
/** <p>Minimum pending time. */
        public final long minPendingTime;

        /**
         * <p>Recent stats.
         *
         * @param runs the number of runs in the window
         * @param totalTime the summed run time across those runs, in milliseconds
         * @param maxTime the longest run in the window, or -1 if none
         * @param minTime the shortest run in the window, or -1 if none
         * @param totalPendingTime the summed queue wait across those runs, in milliseconds
         * @param maxPendingTime the longest queue wait in the window, or -1 if none
         * @param minPendingTime the shortest queue wait in the window, or -1 if none
         */
        RecentStats(long runs, long totalTime, long maxTime, long minTime,
                   long totalPendingTime, long maxPendingTime, long minPendingTime) {
            this.runs = runs;
            this.totalTime = totalTime;
            this.maxTime = maxTime;
            this.minTime = minTime;
            this.totalPendingTime = totalPendingTime;
            this.maxPendingTime = maxPendingTime;
            this.minPendingTime = minPendingTime;
        }
        /**
         * <p>Average the run times of the executions in this window.
         *
         * @return the mean run time in milliseconds, or 0 if no runs were counted
         */
        public double getAvgTime() {
            return runs > 0 ? totalTime / (double) runs : 0;
        }
        /**
         * <p>Average the queue wait times of the executions in this window.
         *
         * @return the mean queue wait in milliseconds, or 0 if no runs were counted
         */
        public double getAvgPendingTime() {
            return runs > 0 ? totalPendingTime / (double) runs : 0;
        }
    }

}
