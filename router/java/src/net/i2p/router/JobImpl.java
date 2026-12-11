package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.concurrent.atomic.AtomicLong;

/**
 * <p>Base implementation of a Job
 * <p>
 * For use by the router only. Not to be used by applications or plugins.
 */
public abstract class JobImpl implements Job {
    /** <p>The router context the job runs in. */
    private final RouterContext _context;
    /** <p>When the job was scheduled and ran. */
    private final JobTiming _timing;
    /** <p>Hands out the next job id. */
    private static final AtomicLong _idSrc = new AtomicLong();
    /**
     * <p>Unique job identifier. Public so the job number can be referenced for
     * tunnel builds on /jobs.
     */
    public final long _id;
    /** <p>When the job was last made ready, in ms. */
    private volatile long _madeReadyOn;

    /**
     * <p>Create a new JobImpl.
     *
     * @param context the router context that will run this job
     */
    public JobImpl(RouterContext context) {
        _context = context;
        _timing = new JobTiming(context);
        _id = _idSrc.incrementAndGet();
    }

    /**
     * <p>The unique job ID for this job.
     *
     * @return the unique job identifier
     */
    public long getJobId() { return _id; }

    /**
     * <p>The timing object for this job.
     *
     * @return the JobTiming object controlling when this job runs
     */
    public JobTiming getTiming() { return _timing; }

    /**
     * <p>The router context that this job belongs to.
     *
     * @return the RouterContext for this job
     */
    public final RouterContext getContext() { return _context; }

    /**
     * <p>What this job is, for a log line: its id and its class, unbracketed.
     * Square brackets are the one form the console log viewer parses as a hash,
     * and a job id is not one, so the old {@code [Job 12345] ClassName} rendered
     * as a broken link.
     *
     * @return the job's name, never null
     * @since 0.9.72+
     */
    @Override
    public String toString() {
        return "Job " + _id + " " + getClass().getSimpleName();
    }

    /**
     * <p>The timestamp when this job was last made ready for execution.
     *
     * @return timestamp in milliseconds when job was made ready, or 0 if not yet ready
     */
    public long getMadeReadyOn() { return _madeReadyOn; }

    /**
     * <p>For JobQueue only, not for external use.
     *
     * @param now the current time in milliseconds
     * @since 0.9.55
     */
    public void madeReady(long now) { _madeReadyOn = now; }


    /**
     * <p>Default implementation does nothing.
     * Called when the job is dropped due to router overload.
     * Subclasses can override to perform cleanup or requeueing of other tasks.
     */
    public void dropped() {}

    /**
     * <p>Requeue this job to run after the specified delay.
     * Warning - only call this from runJob() or if the Job is not already queued,
     * otherwise it may get the job queue out of order.
     *
     * @param delayMs the delay in milliseconds before the job should run again
     */
    protected void requeue(long delayMs) {
        getTiming().setStartAfter(_context.clock().now() + delayMs);
        _context.jobQueue().addJob(this);
    }
}
