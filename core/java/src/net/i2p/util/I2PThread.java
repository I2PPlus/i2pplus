package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * <p>Preferred over {@link Thread} for all router uses.
 * For applications, {@link I2PAppThread} is preferred.
 * <p>
 * Provides the following features:
 * <ul>
 * <li>Logging to wrapper log on unexpected termination in {@link #run}.
 * <li>Notification of OOM to registered listener (the router),
 * which will cause logging to the wrapper log and a router restart
 * <li>Catching and logging "OOM" caused by thread limit in {@link #start}
 * with distinct message, and does not call the OOM listener.
 * <li>As of 0.9.21, initialization to NORM_PRIORITY
 * (not the priority of the creating thread).
 * </ul>
 */
public class I2PThread extends Thread {

    /** <p>OOM listeners registered for every thread */
    private static final Set<OOMEventListener> _listeners = new CopyOnWriteArraySet<>();

    /**
     * <p>I2PThread.
     */
    public I2PThread() {
        super();
        setPriority(NORM_PRIORITY);
    }

    /**
     * <p>I2PThread.
     *
     * @param name the thread name shown in logs and thread dumps
     */
    public I2PThread(String name) {
        super(name);
        setPriority(NORM_PRIORITY);
    }

    /**
     * <p>I2PThread.
     *
     * @param r the body the new thread runs
     */
    public I2PThread(Runnable r) {
        super(r);
        setPriority(NORM_PRIORITY);
    }

    /**
     * <p>I2PThread.
     *
     * @param r the body the new thread runs
     * @param name the thread name shown in logs and thread dumps
     */
    public I2PThread(Runnable r, String name) {
        super(r, name);
        setPriority(NORM_PRIORITY);
    }

    /**
     * <p>I2PThread.
     *
     * @param r the body the new thread runs
     * @param name the thread name shown in logs and thread dumps
     * @param isDaemon true lets the JVM exit without waiting for this thread
     */
    public I2PThread(Runnable r, String name, boolean isDaemon) {
        super(r, name);
        setDaemon(isDaemon);
        setPriority(NORM_PRIORITY);
    }

    /**
     * <p>I2PThread.
     *
     * @param g the thread group the new thread joins, which decides its default priority
     * @param r the body the new thread runs
     */
    public I2PThread(ThreadGroup g, Runnable r) {
        super(g, r);
        setPriority(NORM_PRIORITY);
    }

    /**
     * <p>Create a named thread in the given group, at normal priority.
     *
     * @param group the thread group the new thread joins
     * @param r the body the new thread runs
     * @param name the thread name shown in logs and thread dumps
     * @since 0.9.23
     */
    public I2PThread(ThreadGroup group, Runnable r, String name) {
        super(group, r, name);
        setPriority(NORM_PRIORITY);
    }

    /**
     * <p>Overridden to provide useful info to users on OOM, and to prevent
     * shutting down the whole JVM for what is most likely not a heap issue.
     * If the calling thread is an I2PThread an OOM would shut down the JVM.
     * Telling the user to increase the heap size may make the problem worse.
     * We may be able to continue without this thread, particularly in app context.
     *
     * @since 0.9.20
     */
    @Override
    public void start() {
        try {
            super.start();
        } catch (OutOfMemoryError oom) {
            System.out.println("Thread could not be started: " + getName());
            if (!(SystemVersion.isWindows() || SystemVersion.isAndroid())) {
                System.out.println("Check ulimit -u, /etc/security/limits.conf, or /proc/sys/kernel/threads-max");
            }
            oom.printStackTrace();
            if (!(SystemVersion.isWindows() || SystemVersion.isAndroid())) throw new RuntimeException("Thread could not be started, " + "Check ulimit -u, /etc/security/limits.conf, or /proc/sys/kernel/threads-max", oom);
            throw new RuntimeException("Thread could not be started", oom);
        }
    }

    /**
     * <p>Run the thread, catching and reporting OOM and other failures.
     */
    @Override
    public void run() {
        try {
            super.run();
        } catch (OutOfMemoryError oom) {
            fireOOM(oom);
        } catch (Throwable t) {
            System.out.println("Thread terminated unexpectedly: " + getName());
            t.printStackTrace();
        }
    }

    /**
     * <p>Notify listeners that an OutOfMemoryError occurred.
     *
     * @param oom the error passed to every registered listener
     */
    protected void fireOOM(OutOfMemoryError oom) {
        for (OOMEventListener listener : _listeners) listener.outOfMemory(oom);
    }

    /**
     * <p>Register a new component that wants notification of OOM events.
     *
     * @param lsnr the listener to add, ignored if already registered
     */
    public static void addOOMEventListener(OOMEventListener lsnr) {
        _listeners.add(lsnr);
    }

    /**
     * <p>Unregister a component that wants notification of OOM events.
     *
     * @param lsnr the listener to drop, a no-op if it is not registered
     */
    public static void removeOOMEventListener(OOMEventListener lsnr) {
        _listeners.remove(lsnr);
    }

    /**
     * <p>Listener for out-of-memory events.
     *
     * @since 0.9.35
     */
    public interface OOMEventListener {
        /**
         * <p>Notify that an OutOfMemoryError occurred.
         *
         * @param err the error the thread died of
         */
        public void outOfMemory(OutOfMemoryError err);
    }
}
