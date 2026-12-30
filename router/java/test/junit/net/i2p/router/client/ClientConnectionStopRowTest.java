package net.i2p.router.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The row written when an I2CP connection is torn down.
 *
 * <p>The row used to read "Stopping the I2CP connection" - no destination, no reason - and
 * it always followed a row that had already named both, such as "Client disconnected -&gt;
 * Stopping the connection runner" or "Cannot send an I2CP message to the client -&gt; The
 * client disappeared", so the pair read as two unrelated events and the second one carried
 * no information at all. Naming the destination ties the two rows to the same connection,
 * and naming the cause says whether the application hung up or the router closed it, which
 * is the difference a reader is looking for when a service's tunnels go away.
 *
 * <p>The row is a static taking its parts as arguments, so no session, socket or router is
 * needed to run these cases.
 *
 * @since 0.9.72+
 */
public class ClientConnectionStopRowTest {

    /** <p>Runs the cases; it holds no state of its own. */
    public ClientConnectionStopRowTest() {
        super();
    }

    /** <p>A destination hash, in the bracketed form the console linkifier resolves. */
    private static final Hash DEST = Hash.create(new byte[32]);

    /**
     * <p>The row names the destination in the linked form. An unbracketed hash is dead
     * text in the log page, and a row that names no destination at all cannot be tied to
     * the row that closed the connection above it.
     */
    @Test
    public void theRowNamesTheDestinationInTheLinkedForm() {
        String row = ClientConnectionRunner.stopRow(DEST, true);
        assertTrue(row, row.endsWith(" * Destination: [" + DEST.toShortBase32() + ']'));
        assertFalse("never an unbracketed hash: " + row,
                    row.contains("Destination: " + DEST.toShortBase32()));
    }

    /**
     * <p>A client that never got as far as sending its destination is a real state - the
     * runner is torn down before the session is built - and the row has to say that
     * instead of printing "null".
     */
    @Test
    public void aMissingDestinationIsAWordNotAnIdentifier() {
        String row = ClientConnectionRunner.stopRow(null, true);
        assertTrue(row, row.endsWith(" * Destination: No destination sent yet"));
        assertFalse("never the bare word null: " + row, row.contains("null"));
    }

    /**
     * <p>The two causes are distinguishable. "The client disconnected" and "The router
     * closed the runner" point at different code to look at, and a row that stays silent
     * about which one happened leaves the reader to guess.
     */
    @Test
    public void theRowNamesTheSideThatClosedTheConnection() {
        assertTrue(ClientConnectionRunner.stopRow(DEST, true)
                   .contains(" -> The client disconnected"));
        assertTrue(ClientConnectionRunner.stopRow(DEST, false)
                   .contains(" -> The router closed the runner"));
    }

    /**
     * <p>The event leads and the outcome follows the arrow, and the row never ends on the
     * arrow itself - the values come after it as segments.
     */
    @Test
    public void theEventLeadsAndTheOutcomeFollowsTheArrow() {
        String row = ClientConnectionRunner.stopRow(DEST, false);
        assertTrue(row, row.startsWith("I2CP connection closed -> "));
        assertFalse("no dangling arrow: " + row, row.trim().endsWith("->"));
    }

    /**
     * <p>The row fits on one rendered line even with the longest destination tag it can
     * carry, so it does not spend a continuation line on a single segment.
     */
    @Test
    public void theRowFitsOneLine() {
        for (String row : new String[] {
                ClientConnectionRunner.stopRow(DEST, true),
                ClientConnectionRunner.stopRow(DEST, false),
                ClientConnectionRunner.stopRow(null, false) }) {
            assertEquals("one rendered line: " + row, 1, row.split("\n").length);
            assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= 100);
        }
    }
}
