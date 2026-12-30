package net.i2p.router.networkdb.kademlia;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for a lease-set publish whose floodfill verifications have run out.
 * <p>The tunnel nickname and the bracketed lease-set hash used to sit between the finding and
 * its outcome, so on one live router 25 of these rows ran to 101 characters - past the log
 * page - and the outcome, which is the part an operator acts on, was what fell off the end.
 *
 * @since 0.9.72+
 */
public class FloodfillVerificationExhaustedRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>The lease-set hash from the live rows, eight base32 characters. */
    private static final String HASH = "ojifwus5";

    /**
     * <p>Runs the cases. The row is a static of {@link RepublishLeaseSetJob}, so no facade,
     * lease set or router is needed.
     */
    public FloodfillVerificationExhaustedRowTest() {
    }

    /**
     * <p>The finding and what the router does about it are both on the head line, and the
     * lease set and the tunnel follow as labelled segments.
     */
    @Test
    public void theOutcomeComesBeforeTheNames() {
        String row = RepublishLeaseSetJob.verificationExhaustedRow("I2PSnark - Pool 2", HASH);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.startsWith("Floodfill verification maxed out -> "
                                         + "Retrying the publish directly"));
        assertFalse("no name in the sentence: " + head, head.contains("I2PSnark"));
        assertTrue("the lease set is named: " + row, row.contains("LeaseSet: [" + HASH + ']'));
        assertTrue("the tunnel is named: " + row, row.contains("Tunnel: 'I2PSnark - Pool 2'"));
    }

    /**
     * <p>The live worst case fits the page: a 17-character tunnel nickname and an 8-character
     * lease-set hash. Every one of the 25 rows measured on a live router was over it.
     */
    @Test
    public void theLiveRowFitsThePage() {
        String row = RepublishLeaseSetJob.verificationExhaustedRow("I2PSnark - Pool 2", HASH);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The lease-set hash keeps the bracketed eight-character base32 form - the one the
     * console log viewer resolves. A bare hash is dead text in the log page.
     */
    @Test
    public void theLeaseSetHashStaysBracketed() {
        String row = RepublishLeaseSetJob.verificationExhaustedRow(null, HASH);
        assertTrue(row, row.contains("LeaseSet: [" + HASH + ']'));
        assertFalse("an unbracketed hash: " + row, row.contains("LeaseSet: " + HASH));
    }

    /**
     * <p>A tunnel with no nickname says so - an empty label, or a quote pair around nothing,
     * reads as a formatting mistake rather than as a destination the address book does not
     * name.
     */
    @Test
    public void anUnnamedTunnelSaysSo() {
        String row = RepublishLeaseSetJob.verificationExhaustedRow("", HASH);
        assertTrue(row, row.contains("Tunnel: not named"));
        assertFalse("an empty quoted label: " + row, row.contains("''"));
    }
}
