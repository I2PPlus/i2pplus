package net.i2p.router.transport.udp;

/**
 *
 * Copyright 2026 the original author or authors.
 *
 * This file is part of I2P.
 *
 * I2P is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * I2P is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with I2P; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA  02110-1301  USA
 */

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The collapsed-repeat tally on a throttled SSU handshake row says
 * {@code (1/N shown)} - this row stands for N events - so N has to be the events since
 * the row before it, and the counter has to be empty afterwards.
 * <p>Both SSU handshake counters were read without being cleared, so every row carried
 * the total since startup. A live router wrote 563 corrupt-SessionConfirmed rows in
 * 9h52m with a tally climbing monotonically 138, 232, 325 … 49,055, and 496 inbound
 * give-up rows with a tally climbing 5 … 2,900; the two families then summed to 13.6M
 * and 687k events that never happened. These tests pin the drain, so a row can never
 * again claim an event an earlier row already reported.
 *
 * @since 0.9.72+
 */
public class EstablishmentThrottleTallyTest {

    /**
     * <p>Runs the throttle-tally checks. The counters under test are static and shared,
     * so the instance carries no state and each test opens its own window on the
     * throttle.
     */
    public EstablishmentThrottleTallyTest() {}

    /**
     * <p>Both throttle intervals are one minute, so a step this large always opens a new
     * window. The last-log timestamps are static and shared across tests, so each test
     * opens on a window of its own rather than inheriting the previous one.
     */
    private static final long STEP_MS = 1_000_000_000L;

    /**
     * <p>The clock the tests hand to the throttle, advanced one window at a time. It
     * only ever moves forward: the last-log timestamps are static, so a test that ran
     * at a later timestamp than this one would find its first call inside the previous
     * test's window.
     */
    private static long _clock = 10_000_000L;

    /** <p>A fresh window start, past both throttle intervals. */
    private static long window() {
        _clock += STEP_MS;
        return _clock;
    }

    /** <p>Leave both shared counters empty, so each test measures only its own events. */
    private static void drain() {
        EstablishmentManager.takeInboundGiveupSuppressed();
        EstablishmentManager.takeCorruptConfirmSuppressed();
    }

    // ---------- the inbound give-up counter ----------

    /**
     * <p>The events squeezed into one window are reported once, by the next row that
     * wins the throttle slot, and the counter is empty for the row after that.
     */
    @Test
    public void testInboundGiveupTallyCountsOnlyTheCurrentWindow() {
        drain();
        long start = window();
        assertTrue("first give-up is reportable",
                   EstablishmentManager.shouldLogInboundGiveup(start));
        assertEquals("the row that just won the slot stands for nothing hidden",
                     0, EstablishmentManager.takeInboundGiveupSuppressed());

        for (int i = 1; i <= 5; i++) {
            assertFalse("inside the window the event is only counted",
                        EstablishmentManager.shouldLogInboundGiveup(start + i));
        }
        assertEquals("five events were squeezed out",
                     5, EstablishmentManager.takeInboundGiveupSuppressed());
        assertEquals("and they are spent - the next row does not report them again",
                     0, EstablishmentManager.takeInboundGiveupSuppressed());
    }

    /**
     * <p>Each row stands for exactly its own window, never a running total. This is the
     * exact live failure: the last of 496 rows claimed {@code (1/2900 shown)} when the
     * window behind it held a handful of events.
     */
    @Test
    public void testInboundGiveupTallyDoesNotGrowAcrossRows() {
        drain();
        long interval = EstablishmentManager.INBOUND_GIVEUP_LOG_INTERVAL_MS;
        int[] squeezed = {3, 7, 1, 12};
        long start = window();
        assertTrue(EstablishmentManager.shouldLogInboundGiveup(start));
        assertEquals(0, EstablishmentManager.takeInboundGiveupSuppressed());
        for (int row = 0; row < squeezed.length; row++) {
            for (int i = 1; i <= squeezed[row]; i++) {
                assertFalse(EstablishmentManager.shouldLogInboundGiveup(start + i));
            }
            start += interval;
            assertTrue("the window has elapsed",
                       EstablishmentManager.shouldLogInboundGiveup(start));
            assertEquals("row " + row + " stands for its own window only",
                         squeezed[row], EstablishmentManager.takeInboundGiveupSuppressed());
        }
    }

    // ---------- the corrupt-SessionConfirmed counter ----------

    /**
     * <p>Same shape for the corrupt-SessionConfirmed row: the squeezed events are
     * counted, reported once, and cleared.
     */
    @Test
    public void testCorruptConfirmTallyCountsOnlyTheCurrentWindow() {
        drain();
        long start = window();
        assertTrue("the first corrupt packet is reportable",
                   EstablishmentManager.shouldLogCorruptConfirm(start));
        assertEquals(0, EstablishmentManager.takeCorruptConfirmSuppressed());

        for (int i = 1; i <= 12; i++) {
            assertFalse(EstablishmentManager.shouldLogCorruptConfirm(start + i));
        }
        assertEquals(12, EstablishmentManager.takeCorruptConfirmSuppressed());
        assertEquals(0, EstablishmentManager.takeCorruptConfirmSuppressed());
    }

    /**
     * <p>The counter is shared between {@link EstablishmentManager} and
     * {@link InboundEstablishState2}, which take the same throttle slot, so whichever
     * of the two writes the row must drain it - otherwise both rows report the same
     * events and the total is charged twice.
     */
    @Test
    public void testCorruptConfirmDrainIsVisibleToBothWriters() {
        drain();
        long start = window();
        assertTrue(EstablishmentManager.shouldLogCorruptConfirm(start));
        for (int i = 1; i <= 7; i++) {
            assertFalse(EstablishmentManager.shouldLogCorruptConfirm(start + i));
        }
        assertEquals("the row written from either class reports the seven",
                     7, EstablishmentManager.takeCorruptConfirmSuppressed());
        assertTrue(EstablishmentManager.shouldLogCorruptConfirm(start +
                       EstablishmentManager.CORRUPT_CONFIRM_LOG_INTERVAL_MS));
        assertEquals("and the other writer then has nothing to report",
                     0, EstablishmentManager.takeCorruptConfirmSuppressed());
    }
}
