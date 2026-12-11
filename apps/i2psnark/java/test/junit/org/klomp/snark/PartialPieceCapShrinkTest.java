package org.klomp.snark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Tests for lowering the ceiling on how large a piece may be held in memory
 * after an allocation of that size runs out of memory.
 *
 * <p>Several torrents fail at the same moment on the same oversized piece, and
 * the ceiling is one process-wide number. A plain {@code maxInMem /= 2} on a
 * volatile reads a value another thread has already lowered and writes back
 * half of the old one, so a storm of failures can halve it far fewer times than
 * there were failures, and the pieces after them attempt the allocation that
 * just failed - which is the whole reason the ceiling moves. The contention
 * case below fails if a lowering is lost.
 *
 * @since 0.9.72+
 */
public class PartialPieceCapShrinkTest {

    /** <p>Threads running out of memory over one piece at the same time. */
    private static final int THREADS = 32;

    /** <p>Halvings between the ceiling each round starts at and the floor. */
    private static final int HALVINGS = 16;

    /**
     * <p>Rounds of that contention to run. A single round collides most of the
     * time but not always - the workers are aligned by a spin, not by a
     * scheduler guarantee - so the case reports how many rounds lost a lowering
     * rather than asserting on one.
     */
    private static final int ROUNDS = 300;

    /** <p>How long one round waits for its workers. */
    private static final long TIMEOUT_MS = 30000;

    /** <p>The ceiling as it was before this class touched it. */
    private int _savedCap;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each one.
     *
     * @since 0.9.72+
     */
    public PartialPieceCapShrinkTest() {}

    /**
     * <p>Reads the live ceiling.
     *
     * @return the piece length up to which pieces are kept in memory, in bytes
     * @throws Exception if the private field cannot be read
     */
    private static int cap() throws Exception {
        Field f = PartialPiece.class.getDeclaredField("maxInMem");
        f.setAccessible(true);
        return f.getInt(null);
    }

    /**
     * <p>Writes the live ceiling.
     *
     * @param len the piece length up to which pieces are kept in memory, in bytes
     * @throws Exception if the private field cannot be written
     */
    private static void setCap(int len) throws Exception {
        Field f = PartialPiece.class.getDeclaredField("maxInMem");
        f.setAccessible(true);
        f.setInt(null, len);
    }

    /**
     * <p>Remember the ceiling so the last test cannot leave it at the floor.
     *
     * @throws Exception if the private field cannot be read
     */
    @Before
    public void saveCap() throws Exception {
        _savedCap = cap();
    }

    /**
     * <p>Put the ceiling back for the next class that reads it.
     *
     * @throws Exception if the private field cannot be written
     */
    @After
    public void restoreCap() throws Exception {
        setCap(_savedCap);
    }

    /**
     * <p>One failure halves the ceiling, and the floor is one partial-piece buffer:
     * a piece at the floor is not halved to zero, which would send every later
     * piece to a temp file and then try to allocate a zero-length array.
     *
     * @throws Exception if the ceiling cannot be read or written
     */
    @Test
    public void oneFailureHalvesOnceAndTheFloorHolds() throws Exception {
        setCap(PeerState.PARTSIZE << 2);
        PartialPiece.shrinkInMemCap();
        assertEquals(PeerState.PARTSIZE << 1, cap());

        setCap(PeerState.PARTSIZE);
        for (int i = 0; i < 10; i++) {
            PartialPiece.shrinkInMemCap();
        }
        assertEquals("the floor was undercut", PeerState.PARTSIZE, cap());
    }

    /**
     * <p>A storm of failures has to lower the ceiling the whole way to the floor.
     * There are more attempts than there are halvings to get there, so a single
     * lost lowering shows up as a ceiling still above the floor, and the next
     * oversized piece is attempted in memory again.
     * <p>
     * The workers stay hot between rounds - each one spins until the round is
     * released rather than being started afresh - so they reach the ceiling
     * together. Threads started from cold are spread out by the cost of
     * starting them, which is longer than the update under test and hides the
     * race.
     *
     * @throws Exception if the ceiling cannot be read or written
     */
    @Test
    public void concurrentFailuresAllLowerTheCeiling() throws Exception {
        int start = PeerState.PARTSIZE << HALVINGS;
        final AtomicInteger release = new AtomicInteger();
        final AtomicInteger arrived = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        for (int round = 0; round < ROUNDS; round++) {
                            while (release.get() <= round) { /* spin, hot for the release */ }
                            PartialPiece.shrinkInMemCap();
                            arrived.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        failures.incrementAndGet();
                    }
                }
            }, "partial-piece-cap-" + i);
            workers[i].start();
        }

        int aboveFloor = 0;
        for (int round = 0; round < ROUNDS; round++) {
            setCap(start);
            release.set(round + 1);
            long until = System.currentTimeMillis() + TIMEOUT_MS;
            while (arrived.get() < (round + 1) * THREADS &&
                   System.currentTimeMillis() < until) {
                Thread.sleep(1);
            }
            assertTrue("workers did not finish round " + round + " within " +
                       TIMEOUT_MS + "ms", arrived.get() >= (round + 1) * THREADS);
            if (cap() != PeerState.PARTSIZE) {
                aboveFloor++;
            }
        }
        for (Thread t : workers) {
            t.join(TIMEOUT_MS);
        }
        assertEquals("a worker thread threw", 0, failures.get());
        assertEquals("a lowering was lost in " + aboveFloor + " of " + ROUNDS + " rounds",
                     0, aboveFloor);
    }
}
