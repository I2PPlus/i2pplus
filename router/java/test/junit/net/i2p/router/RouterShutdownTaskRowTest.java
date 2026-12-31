package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows for the tasks the router runs on the way out, and the name they carry.
 * <p>A shutdown task is usually a lambda, and the row printed the lambda's generated class -
 * {@code class net.i2p.util.SimpleTimer2$$Lambda/0x00000000371df2a0} - so all 110 rows of one
 * live shutdown said the same nothing. The row that reports a stalled shutdown named only the
 * thread, and every shutdown task runs on a thread with the same name, so the one row worth
 * reading could not say what stalled. Both now name the class the task belongs to.
 *
 * @since 0.9.72+
 */
public class RouterShutdownTaskRowTest {

    /**
     * <p>A fixture group for the shutdown task rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public RouterShutdownTaskRowTest() {}

    /**
     * <p>A lambda is named by the class that defined it. The generated name holds that class and
     * then a marker with a number after it, and the number is what the row used to print.
     */
    @Test
    public void aLambdaIsNamedByItsDefiningClass() {
        Runnable task = () -> {};
        String owner = Router.shutdownTaskOwner(task);
        assertEquals("RouterShutdownTaskRowTest", owner);
        assertFalse("no generated marker: " + owner, owner.contains("Lambda"));
        assertFalse("no package: " + owner, owner.contains("."));
    }

    /**
     * <p>An anonymous class is named by the class it sits in, since the number an anonymous class
     * is left with says nothing about the task.
     */
    @Test
    public void anAnonymousClassIsNamedByItsEnclosingClass() {
        Runnable task = new Runnable() {
            @Override
            public void run() {}
        };
        assertEquals("RouterShutdownTaskRowTest", Router.shutdownTaskOwner(task));
    }

    /**
     * <p>A task class with a real name of its own keeps it - that name is the finding.
     */
    @Test
    public void aNamedTaskKeepsItsOwnName() {
        assertEquals("NamedTask", Router.shutdownTaskOwner(new NamedTask()));
    }

    /**
     * <p>The row for a task as it starts names its owner on one line.
     */
    @Test
    public void theStartRowNamesTheOwner() {
        String row = Router.shutdownTaskStartRow("SimpleTimer2");
        assertEquals("Running the shutdown task from SimpleTimer2", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>The row for a task that outlived the wait names its owner and the wait it missed, with
     * the unit the wait is measured in.
     */
    @Test
    public void theStallRowNamesTheOwnerAndTheWait() {
        String row = Router.shutdownTaskTimeoutRow("SimpleTimer2", 30);
        assertEquals("Shutdown task from SimpleTimer2 did not finish in 30s", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>The row for a task that finished names its owner, so the rows of a clean shutdown read as
     * a list of subsystems rather than 110 copies of one generated name.
     */
    @Test
    public void theFinishRowNamesTheOwner() {
        String row = Router.shutdownTaskFinishedRow("JobQueue");
        assertEquals("Shutdown task from JobQueue finished", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /** <p>A task class with a name of its own, for the named-task case. */
    static class NamedTask implements Runnable {
        /** <p>A task with nothing to do, there to be named by the owner lookup. */
        NamedTask() {}

        @Override
        public void run() {}
    }
}
