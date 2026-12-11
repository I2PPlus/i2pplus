package net.i2p.router;

import java.util.Arrays;

import org.junit.Test;

import static org.junit.Assert.*;

import net.i2p.router.Tuner.ThreadCpuTable;

/**
 * <p>Unit tests for the batch of thread ids the Tuner hands to
 * {@link java.lang.management.ThreadMXBean#getThreadInfo(long[], int)} to name
 * newly seen threads - {@link Tuner#nameBatch(long[], int, ThreadCpuTable)}.
 * <p>The bean validates the whole array before it resolves any of it: one id of
 * 0 throws and the entire batch is dropped, so the cycle loses every thread it
 * was about to name, not just the bad one. A live router logged exactly that -
 * `Invalid thread ID parameter: 0` - while the ids it sampled were all valid,
 * because the batch was a reused scratch buffer and two tune cycles can be
 * inside the sample at once — {@code timeReached()} schedules the next cycle
 * before running the current one.
 */
public class TunerThreadCpuBatchTest {

    /**
     * <p>Tests the batch of thread ids the Tuner hands to the thread bean.
     */
    public TunerThreadCpuBatchTest() {}

    /**
     * <p>Every id the cycle has not classified yet is in the batch, in input order,
     * and the batch is exactly as long as the ids it holds - no padding for the
     * bean to trip over.
     */
    @Test
    public void unresolvedIdsAreBatchedExactly() {
        ThreadCpuTable table = new ThreadCpuTable();
        long[] ids = {7L, 8L, 9L};
        long[] batch = Tuner.nameBatch(ids, ids.length, table);
        assertArrayEquals(ids, batch);
    }

    /**
     * <p>An id the bean would reject never enters the batch. A 0 or a negative id
     * in the sample would void the whole pass, and the cycle would attribute no
     * CPU to any stage.
     */
    @Test
    public void invalidIdsNeverReachTheBean() {
        ThreadCpuTable table = new ThreadCpuTable();
        long[] ids = {0L, 11L, -3L, 12L};
        long[] batch = Tuner.nameBatch(ids, ids.length, table);
        assertArrayEquals(new long[] {11L, 12L}, batch);
        for (long id : batch)
            assertTrue("bean rejects id " + id, id > 0);
    }

    /**
     * <p>A thread whose stage is already known is not looked up again - the whole
     * point of the table is one {@code ThreadInfo} per thread id per life.
     */
    @Test
    public void classifiedIdsDropOutOfTheBatch() {
        ThreadCpuTable table = new ThreadCpuTable();
        long[] ids = {21L, 22L, 23L};
        table.beginCycle(ids, ids.length);
        table.setStage(22L, ThreadCpuTable.NO_STAGE);
        long[] batch = Tuner.nameBatch(ids, ids.length, table);
        assertArrayEquals(new long[] {21L, 23L}, batch);
    }

    /**
     * <p>Two cycles of different sizes, back to back, on the same table: the second
     * batch holds only the second cycle's ids. This is the shape that broke when
     * the batch was a field grown to the high-water mark - a cycle whose count
     * happened to equal the buffer's length handed the bean the whole buffer,
     * slots and all, and a cycle that overlapped a grow read a buffer another
     * cycle had only partly filled.
     */
    @Test
    public void aSmallerCycleNeverInheritsTheLargerOnesBatch() {
        ThreadCpuTable table = new ThreadCpuTable();
        long[] big = new long[40];
        for (int i = 0; i < big.length; i++)
            big[i] = 100L + i;
        assertEquals(big.length, Tuner.nameBatch(big, big.length, table).length);

        long[] small = {501L, 502L};
        long[] batch = Tuner.nameBatch(small, small.length, table);
        assertArrayEquals(small, batch);
        for (long id : batch)
            assertTrue("zero id in the batch: " + Arrays.toString(batch), id != 0);
    }

    /**
     * <p>Only the valid prefix of the sample is read - {@code count} is how many
     * entries the caller guarantees, and anything past it is untouched scratch.
     */
    @Test
    public void onlyTheValidPrefixIsRead() {
        ThreadCpuTable table = new ThreadCpuTable();
        long[] ids = {31L, 32L, 0L, 0L};
        long[] batch = Tuner.nameBatch(ids, 2, table);
        assertArrayEquals(new long[] {31L, 32L}, batch);
    }

    /**
     * <p>Two cycles never share one batch array.
     * <p>The bean call is not the end of the story: while one cycle sits inside
     * {@code getThreadInfo}, another cycle can be filling the same buffer, and
     * the first then resolves ids the second wrote - or slots nobody wrote, which
     * is an id of 0 and a voided batch. A batch allocated per cycle cannot be
     * aliased, so this pins identity, not just contents.
     */
    @Test
    public void eachCycleGetsItsOwnBatch() {
        ThreadCpuTable table = new ThreadCpuTable();
        long[] ids = {61L, 62L};
        long[] first = Tuner.nameBatch(ids, ids.length, table);
        long[] second = Tuner.nameBatch(ids, ids.length, table);
        assertArrayEquals(first, second);
        assertNotSame("two cycles handed the same buffer to the thread bean", first, second);
    }

    /**
     * <p>A cycle with nothing to name asks the bean for nothing - an empty batch,
     * not a zero-length call that would still cost a bean round trip.
     */
    @Test
    public void aCycleWithNothingToNameBatchesNothing() {
        ThreadCpuTable table = new ThreadCpuTable();
        long[] ids = {41L};
        table.beginCycle(ids, ids.length);
        table.setStage(41L, 0);
        assertEquals(0, Tuner.nameBatch(ids, ids.length, table).length);
    }

    /**
     * <p>Two cycles running at once never see each other's batch.
     * <p>This is the case a contents check cannot show on its own: the defect
     * only appears while a second pass is filling the same buffer, so the test
     * runs the two passes concurrently and looks for a batch that holds an id of
     * 0 (a slot nobody wrote) or an id from the other cycle's sample. A shared
     * scratch buffer fails this within a few hundred iterations; a batch
     * allocated per cycle cannot fail it at all.
     *
     * @throws InterruptedException if the test thread is interrupted while it
     *                              waits for the two cycles to finish
     */
    @Test
    public void overlappingCyclesNeverShareSlots() throws InterruptedException {
        final int iterations = 4000;
        final long[][] samples = {
            range(1000L, 24),   // one cycle's ids
            range(9000L, 40),   // another's, a different count so it grows the buffer
        };
        final boolean[] clean = {true};
        final String[] firstBad = new String[1];
        Thread[] workers = new Thread[samples.length];
        for (int t = 0; t < workers.length; t++) {
            final int which = t;
            workers[t] = new Thread(() -> {
                ThreadCpuTable table = new ThreadCpuTable();
                long[] ids = samples[which];
                long floor = ids[0], ceil = ids[ids.length - 1];
                for (int i = 0; i < iterations && clean[0]; i++) {
                    long[] batch = Tuner.nameBatch(ids, ids.length, table);
                    if (batch.length != ids.length) {
                        synchronized (clean) {
                            clean[0] = false;
                            firstBad[0] = "cycle " + which + " got " + batch.length +
                                          " of " + ids.length + " ids: " + Arrays.toString(batch);
                        }
                        break;
                    }
                    for (long id : batch) {
                        if (id < floor || id > ceil) {
                            synchronized (clean) {
                                clean[0] = false;
                                firstBad[0] = "cycle " + which + " resolved id " + id +
                                              " from another cycle's sample: " + Arrays.toString(batch);
                            }
                            break;
                        }
                    }
                }
            }, "batch-cycle-" + t);
        }
        for (Thread w : workers)
            w.start();
        for (Thread w : workers)
            w.join(30000);
        assertTrue(firstBad[0], clean[0]);
    }

    /**
     * <p>A run of consecutive thread ids, as one cycle's sample.
     *
     * @param from the lowest thread id in the run, 1-based as the MXBean reports
     *             them
     * @param count how many consecutive ids the run holds, at least one
     * @return ids {@code from} through {@code from + count - 1}, in ascending
     *         order
     */
    private static long[] range(long from, int count) {
        long[] ids = new long[count];
        for (int i = 0; i < count; i++)
            ids[i] = from + i;
        return ids;
    }
}
