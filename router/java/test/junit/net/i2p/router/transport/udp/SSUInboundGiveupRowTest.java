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
 * <p>The row for an inbound handshake the router stopped waiting for names the peer, the
 * deadline that actually applied, and the handshake state the attempt reached.
 * <p>It used to answer the retry question a second time. The longer inbound deadline is
 * entered only on {@code IB_STATE_RETRY_SENT}, whose state words already read "retry
 * sent, waiting for a new request", and the row then appended {@code * Retried: yes}. On
 * a live router 497 of these rows in 9h52m carried both segments, so a reader met the
 * same fact twice on the second line while the line ran past the column the rest of the
 * family keeps to.
 *
 * @since 0.9.72+
 */
public class SSUInboundGiveupRowTest {

    /**
     * <p>Runs the row-format checks. The row is built by a static helper, so the
     * instance holds no state.
     */
    public SSUInboundGiveupRowTest() {}

    /** <p>An address in the form the establish state renders it. */
    private static final String PEER = "174.176.207.54:14438";

    /** <p>The base inbound deadline, as {@code MAX_IB_ESTABLISH_TIME} ships it. */
    private static final long BASE_MS = 4_000L;

    /** <p>The extended deadline for an attempt that has already sent a retry. */
    private static final long RETRY_MS = 5_000L;

    /**
     * <p>The peer and the budget are both on the first line, in words the reader can act
     * on: who was given up on, and how long they were given.
     */
    @Test
    public void testRowNamesThePeerAndTheBudgetItUsed() {
        String row = EstablishmentManager.inboundGiveupRow(
                         PEER, BASE_MS, InboundEstablishState.InboundState.IB_STATE_CREATED_SENT, 0);
        assertTrue(row, row.contains("Giving up on inbound establishment from " + PEER));
        assertTrue(row, row.contains("-> Timed out after 4s"));
        assertTrue(row, row.contains("creation sent, waiting for confirmation"));
    }

    /**
     * <p>The retry question is answered once, by the state. A retried attempt says so in
     * its state words, and there is no second segment repeating it - and a non-retried
     * attempt writes no "no" either, which would only deny something nobody asked.
     */
    @Test
    public void testRowDoesNotAnswerTheRetryQuestionTwice() {
        String retried = EstablishmentManager.inboundGiveupRow(
                             PEER, RETRY_MS, InboundEstablishState.InboundState.IB_STATE_RETRY_SENT, 0);
        assertTrue("the state words carry the retry: " + retried,
                   retried.contains("retry sent, waiting for a new request"));
        assertFalse("no repeated Retried segment: " + retried, retried.contains("Retried"));

        String notRetried = EstablishmentManager.inboundGiveupRow(
                                PEER, BASE_MS,
                                InboundEstablishState.InboundState.IB_STATE_CREATED_SENT, 0);
        assertFalse(notRetried, notRetried.contains("Retried"));
    }

    /**
     * <p>The budget on the row is the one the expiry check applied, so a retried attempt
     * reports the extended deadline and not the base one. A row that printed the base
     * figure beside a retried state would tell the reader the attempt died sooner than
     * the router let it.
     */
    @Test
    public void testRowReportsTheDeadlineTheBranchActuallyApplied() {
        boolean retried = true;
        long budget = EstablishmentManager.inboundEstablishBudget(retried, BASE_MS, RETRY_MS);
        String row = EstablishmentManager.inboundGiveupRow(
                         PEER, budget, InboundEstablishState.InboundState.IB_STATE_RETRY_SENT, 0);
        assertEquals("the retry budget is the longer of the two", RETRY_MS, budget);
        assertTrue(row, row.contains("-> Timed out after 5s"));
        assertFalse(row, row.contains("4s"));
    }

    /**
     * <p>The collapsed-repeat tally appears only when the row stands for more than
     * itself, and then it counts this row too.
     */
    @Test
    public void testTallyAppearsOnlyWhenTheRowStandsForMoreThanItself() {
        String alone = EstablishmentManager.inboundGiveupRow(
                           PEER, BASE_MS, InboundEstablishState.InboundState.IB_STATE_FAILED, 0);
        assertFalse(alone, alone.contains("shown"));

        String tally = EstablishmentManager.inboundGiveupRow(
                           PEER, BASE_MS, InboundEstablishState.InboundState.IB_STATE_FAILED, 4);
        assertTrue(tally, tally.contains("(1/5 shown)"));
    }

    /**
     * <p>Every state the expiry loop can reach renders words, including a null state, so
     * the row never ends its second line on nothing.
     */
    @Test
    public void testEveryStateRendersWords() {
        for (InboundEstablishState.InboundState state :
                InboundEstablishState.InboundState.values()) {
            String row = EstablishmentManager.inboundGiveupRow(PEER, BASE_MS, state, 0);
            int at = row.indexOf("* State: ");
            assertTrue("state " + state + " writes words", at > 0);
            assertTrue("state " + state + " writes a non-empty value",
                       row.length() > at + "* State: ".length());
        }
        assertTrue(EstablishmentManager.inboundGiveupRow(PEER, BASE_MS, null, 0)
                   .contains("* State: unknown"));
    }
}
