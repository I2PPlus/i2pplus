package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Assume;
import org.junit.Test;

/**
 * <p>The I/O handler thread priority is not a lever this router can pull, so the Tuner
 * does not offer one.
 *
 * <p>{@code i2p.router.handlerThreadPriority} tuned a {@code Thread} priority against
 * {@code transport.sendProcessingTime}, moving between 3 and 9 one step at a time. On
 * Linux the JVM never carries that number into the scheduler: a thread born at Java
 * priority 1 and one born at 10 both report kernel priority 20 and nice 0 under
 * {@code /proc/self/task/<tid>/stat}, and so does a thread that calls
 * {@code setPriority()} in its own loop, which is how the handler threads used it. The
 * knob is inert, so the ladder only ever moved a number.
 *
 * <p>It was not even a number that moved. On a live router the value sat at 6 against a
 * shipped 3 while its signal averaged 70.9ms, and the ladder's branches ask for a boost
 * above 100ms and a cut below 50ms - a dead band the live figure sits inside, so the
 * parameter held its position and the tuning page showed it as tuned.
 *
 * <p>These tests pin the removal: no parameter of that name is registered, no Tuner
 * member carries the priority between a ladder and a thread, and the platform fact the
 * removal rests on still holds where it can be read.
 *
 * @since 0.9.72+
 */
public class TunerHandlerPriorityLeverTest {

    /**
     * <p>Runs the removal cases; nothing here changes router state.
     */
    public TunerHandlerPriorityLeverTest() {
    }

    /** <p>The parameter the Tuner used to register. */
    private static final String PARAM = "i2p.router.handlerThreadPriority";

    /**
     * <p>The Tuner registers no handler-priority parameter, so the tuning page shows no
     * row for it and no ladder spends a cycle on it.
     */
    @Test
    public void theTunerRegistersNoHandlerPriorityParameter() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("no RouterContext available", ctx != null);
        Tuner tuner;
        try {
            tuner = new Tuner(ctx);
        } catch (RuntimeException re) {
            Assume.assumeNoException("Tuner not buildable here", re);
            return;
        }
        Assume.assumeTrue("no parameters registered", !tuner.getSnapshots().isEmpty());
        for (Tuner.ParamSnapshot s : tuner.getSnapshots())
            assertFalse("still tuned: " + s.name, PARAM.equals(s.name));
    }

    /**
     * <p>No Tuner member moves a priority into or out of a thread any more - the static
     * the ladder wrote and the loop read are both gone, so nothing can be retuned behind
     * the removal.
     */
    @Test
    public void theTunerCarriesNoThreadPriorityMembers() {
        for (Method m : Tuner.class.getDeclaredMethods()) {
            String name = m.getName();
            assertFalse("left behind: " + name,
                        "adjustHandlerPriority".equals(name) ||
                        "getHandlerThreadPriority".equals(name) ||
                        "setHandlerThreadPriority".equals(name));
        }
    }

    /**
     * <p>The platform fact the removal rests on, read from the kernel rather than from the
     * JVM: a Java thread priority does not reach the scheduler, so no ladder can measure
     * an effect from changing it. Skipped off Linux, where the figure is not readable.
     *
     * @throws InterruptedException if the probe thread is interrupted before it reports
     * @since 0.9.72+
     */
    @Test
    public void aJavaThreadPriorityDoesNotReachTheScheduler() throws InterruptedException {
        Assume.assumeTrue("Linux only",
                          System.getProperty("os.name", "").toLowerCase().contains("linux"));
        for (int priority : new int[] {Thread.MIN_PRIORITY, Thread.NORM_PRIORITY, Thread.MAX_PRIORITY}) {
            // /proc names the task by its thread name, truncated to 15 characters
            String name = "tunerprobe" + priority;
            int[] kernel = new int[2];
            Thread t = new Thread(() -> {
                Thread me = Thread.currentThread();
                me.setPriority(priority);
                try {
                    for (Path task : Files.newDirectoryStream(Paths.get("/proc/self/task"))) {
                        String comm;
                        String stat;
                        try {
                            comm = new String(Files.readAllBytes(task.resolve("comm"))).trim();
                            if (!comm.equals(name))
                                continue;
                            stat = new String(Files.readAllBytes(task.resolve("stat")));
                        } catch (IOException gone) {
                            // Another thread exited while this scan was walking the task
                            // list, so its directory vanished between the listing and the
                            // read. Skipping the entry is right; aborting the scan loses a
                            // match this thread had not reached yet, which is what made
                            // this case fail under load.
                            continue;
                        }
                        // the comm field may hold spaces, so count from the closing paren
                        String[] fields = stat.substring(stat.lastIndexOf(')') + 1).trim().split(" ");
                        kernel[0] = Integer.parseInt(fields[15]);
                        kernel[1] = Integer.parseInt(fields[16]);
                    }
                } catch (Exception e) {
                    kernel[0] = Integer.MIN_VALUE;
                }
            }, name);
            t.start();
            t.join();
            assertTrue("task " + name + " not found", kernel[0] != Integer.MIN_VALUE);
            // 20 is the static priority of an ordinary SCHED_OTHER thread, and nice 0 is
            // what the JVM leaves untouched; anything else and the knob is real.
            assertEquals("java priority " + priority + " moved the kernel priority", 20, kernel[0]);
            assertEquals("java priority " + priority + " moved the nice value", 0, kernel[1]);
        }
    }
}
