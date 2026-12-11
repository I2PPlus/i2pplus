package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might. Use at your own risk.
 *
 */

import net.i2p.util.Clock;

/**
 * <p>Define the timing requirements and statistics for a particular job
 * <p>
 * For use by the router only. Not to be used by applications or plugins.
 */
public class JobTiming implements Clock.ClockUpdateListener {
    /** <p>When the job was scheduled to run, in ms. */
    private volatile long _start;
    /** <p>When the job really started, in ms. */
    private volatile long _actualStart;
    /** <p>When the job really finished, in ms. */
    private volatile long _actualEnd;

    /**
     * <p>Create a JobTiming for the given context.
     *
     * @param context the router context
     */
    public JobTiming(RouterContext context) {
        _start = context.clock().now();
    }

    /**
     * <p># of milliseconds after the epoch to start the job.
     *
     * @return the scheduled start time
     */
    public long getStartAfter() { return _start; }

    /**
     * <p>WARNING - this does not force a resort of the job queue any more...
     * ALWAYS call {@link net.i2p.router.JobImpl#requeue} instead if job is already queued.
     *
     * @param startTime the new start time
     */
    public void setStartAfter(long startTime) {
        _start = startTime;
    }

    /**
     * <p>The actual start time when the job began execution.
     *
     * @return the actual start time
     */
    public long getActualStart() { return _actualStart; }

    /**
     * <p>The actual start time when the job began execution.
     *
     * @param actualStartTime the actual start time
     */
    public void setActualStart(long actualStartTime) { _actualStart = actualStartTime; }

    /**
     * <p>Record the actual start.
     * <p>The caller supplies the timestamp because JobQueueRunner already
     * reads the clock once per job and reuses that value for the run start,
     * the queue-wait origin and the lag origin; a second read here only added
     * clock skew between the timing record and the reported lag.
     *
     * @param now the actual start time in milliseconds
     * @since 0.9.71+
     */
    public void start(long now) { _actualStart = now; }

    /**
     * <p>The actual end time when the job finished execution.
     *
     * @return the actual end time
     */
    public long getActualEnd() { return _actualEnd; }

    /**
     * <p>The actual end time when the job finished execution.
     *
     * @param actualEndTime the actual end time
     */
    public void setActualEnd(long actualEndTime) { _actualEnd = actualEndTime; }

    /**
     * <p>Record the actual end.
     * <p>As with {@link #start(long)}, the caller passes in a clock reading
     * it already needs, keeping the duration consistent with the timestamp
     * JobQueueRunner takes around updateStats().
     *
     * @param now the actual end time in milliseconds
     * @since 0.9.71+
     */
    public void end(long now) { _actualEnd = now; }

    /**
     * <p>Adjust all timing values by the specified delta, after a clock change.
     * <p>
     * The compound updates below are safe without atomics, and the reason is
     * the writer set, not the field type. {@link #offsetChanged(long)} has one
     * caller, {@code JobQueue.updateJobTimings()}, reached from the clock's
     * offset and shift listeners — both notified under the clock's own monitor,
     * so two clock changes cannot overlap — and it visits each timing at most
     * once per change through an identity set. So no two threads shift the
     * same timing at once. A {@link #setStartAfter(long)} racing with this one
     * overwrites a shifted value, and that is the correct outcome: a requeue
     * stamps a fresh start from a clock that already carries the new offset, so
     * it supersedes the shift rather than losing it. The fields stay
     * {@code volatile} for the readers — the scheduler's walk and the lag
     * statistics — not to make these updates atomic.
     *
     * @param delta the clock change, in milliseconds
     */
    public void offsetChanged(long delta) {
        if (_start != 0) _start += delta;
        if (_actualStart != 0) _actualStart += delta;
        if (_actualEnd != 0) _actualEnd += delta;
    }
}
