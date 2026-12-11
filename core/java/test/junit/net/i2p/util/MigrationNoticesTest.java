package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * <p>The one-time notices a startup pass queues for an application's status display.
 * The pass runs once per installation, so a notice must reach the page exactly
 * once - which is what draining, rather than reading, guarantees.
 *
 * @since 0.9.72+
 */
public class MigrationNoticesTest {

    /**
     * <p>Runs the notice-queue cases; it holds no state.
     */
    public MigrationNoticesTest() {}

    /**
     * <p>A notice is shown once: draining returns it and empties the queue, so the
     * next drain is empty.
     */
    @Test
    public void drainedOnce() {
        MigrationNotices.drain();
        MigrationNotices.add("▲ Private key moved to PrivateKeys/harry.dat");
        List<String> first = MigrationNotices.drain();
        assertEquals(1, first.size());
        assertEquals("▲ Private key moved to PrivateKeys/harry.dat", first.get(0));
        assertTrue("a drained notice must not be shown again", MigrationNotices.drain().isEmpty());
    }

    /**
     * <p>Oldest first, so a page lists the moves in the order they happened.
     */
    @Test
    public void oldestFirst() {
        MigrationNotices.drain();
        MigrationNotices.add("first");
        MigrationNotices.add("second");
        List<String> msgs = MigrationNotices.drain();
        assertEquals(Arrays.asList("first", "second"), msgs);
    }

    /**
     * <p>Nothing and nothing.
     */
    @Test
    public void emptyAndNullAreNotQueued() {
        MigrationNotices.drain();
        MigrationNotices.add(null);
        MigrationNotices.add("");
        assertTrue(MigrationNotices.drain().isEmpty());
    }

    /**
     * <p>A startup with far more files than the cap does not flood the page: the queue
     * stops at the cap.
     */
    @Test
    public void queueIsCapped() {
        MigrationNotices.drain();
        for (int i = 0; i < MigrationNotices.MAX_NOTICES + 10; i++) {
            MigrationNotices.add("notice " + i);
        }
        assertEquals(MigrationNotices.MAX_NOTICES, MigrationNotices.drain().size());
    }
}
