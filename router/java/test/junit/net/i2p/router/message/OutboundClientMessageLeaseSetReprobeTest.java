package net.i2p.router.message;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Assume;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade;

/**
 * <p>Tests the gates that decide what a client send does about a missing LeaseSet:
 * {@link OutboundClientMessageOneShotJob#leaseSetReprobeWanted},
 * {@link OutboundClientMessageOneShotJob#storeRejectedOnAnyNetDb} and
 * {@link OutboundClientMessageOneShotJob#holdForHostedLeaseSetMint}.
 *
 * <p>The first defect: the re-probe branch ran for every destination, including
 * ones this router hosts. A locally hosted LeaseSet is mirrored into the main
 * NetDb at publish time and the facade fails a client sub-NetDb miss for it
 * without any search, so the negative-cache clear was a no-op and the line that
 * claimed "Re-probing with negative cache cleared" described a search that never
 * started. Measured over 107 minutes: 18 such lines, every one for a destination
 * this router hosts, each followed in the same millisecond by
 * {@code LeaseSet lookup failed ... after 0ms} and a failed client send.
 *
 * <p>The second defect: the store-rejection window is recorded on whichever
 * facade refused the LeaseSet, while the send checked only its own client
 * sub-NetDb, so the gate never fired - 0 times against 102 store rejections in
 * the same window.
 *
 * <p>The third, fixed here: once the re-probe branch was narrowed, a locally hosted
 * destination became the one case where a send was still dropped rather than held -
 * its lookup fails instantly, and the send died with it. It now waits for the next
 * publish, the same way a running search or a fail cooldown is waited out.
 *
 * <p>Pure, so no router is required.
 *
 * @since 0.9.72+
 */
public class OutboundClientMessageLeaseSetReprobeTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state.
     *
     * @since 0.9.72+
     */
    public OutboundClientMessageLeaseSetReprobeTest() {}

    /** <p>A remote destination whose LeaseSet lapsed moments ago is worth a search. */
    @Test
    public void testARemoteRecentlyValidLeaseSetIsReprobed() {
        assertTrue(OutboundClientMessageOneShotJob.leaseSetReprobeWanted(true, false));
    }

    /**
     * <p>The defect: a destination this router hosts was sent down the same branch,
     * clearing a cache the lookup never consults for it and announcing a probe
     * that never ran.
     */
    @Test
    public void testALocallyHostedLeaseSetIsNeverReprobed() {
        assertFalse(OutboundClientMessageOneShotJob.leaseSetReprobeWanted(true, true));
        assertFalse(OutboundClientMessageOneShotJob.leaseSetReprobeWanted(false, true));
    }

    /** <p>A destination that has been missing a while gets no free search either. */
    @Test
    public void testStaleLeaseSetGetsNoFreeSearch() {
        assertFalse(OutboundClientMessageOneShotJob.leaseSetReprobeWanted(false, false));
    }

    // ---- a locally hosted LeaseSet gap holds the send instead of dropping it ----

    /**
     * <p>The defect: a destination this router hosts was the one case where a send was
     * still dropped over LeaseSet bookkeeping. Its lookup fails in the millisecond it
     * is called, because a network search cannot fetch a copy of our own key, and the
     * send died with it - 18 in one window, every one for a hosted destination. The
     * mirror into the NetDb is written by {@code publish()}, so the wait has a real
     * end to aim at.
     */
    @Test
    public void testAHostedLeaseSetGapHoldsTheSend() {
        assertTrue(OutboundClientMessageOneShotJob.holdForHostedLeaseSetMint(true, true));
    }

    /**
     * <p>A destination that has been missing longer than the transient-gap grace is
     * not a mint gap - the pool stopped publishing, or the tunnel set went away - and
     * holding it would park the send with nothing to wait for.
     */
    @Test
    public void testAHostedLeaseSetThatWasNeverValidIsNotHeld() {
        assertFalse(OutboundClientMessageOneShotJob.holdForHostedLeaseSetMint(false, true));
    }

    /**
     * <p>A remote destination takes the re-probe branch, not this one: over a LeaseSet
     * that was recently valid the two rules are complementary on {@code isLocalDest},
     * so no destination is held by both and none by neither. A LeaseSet that was not
     * recently valid belongs to neither - it is not a gap, and a free search is not
     * owed to it.
     */
    @Test
    public void testTheTwoBranchesPartitionOnLocality() {
        for (boolean valid : new boolean[] {true, false}) {
            for (boolean local : new boolean[] {true, false}) {
                boolean reprobe = OutboundClientMessageOneShotJob.leaseSetReprobeWanted(valid,
                                                                                        local);
                boolean hold = OutboundClientMessageOneShotJob.holdForHostedLeaseSetMint(valid,
                                                                                         local);
                if (valid) {
                    assertTrue("valid=true local=" + local, reprobe ^ hold);
                } else {
                    assertFalse("valid=false local=" + local, reprobe || hold);
                }
            }
        }
    }

    /**
     * <p>The hold has to be taken in the pass that would otherwise start the failing
     * lookup, and it must go through the same bounded hold the other transient
     * reasons use - a helper no caller consults reads green in unit tests and changes
     * nothing in the log.
     *
     * @throws Exception if the job source cannot be read back from disk
     */
    @Test
    public void testTheLookupPassAsksTheMintGapRule() throws Exception {
        String rel = "router/java/src/net/i2p/router/message/" +
                     "OutboundClientMessageOneShotJob.java";
        java.io.File src = new java.io.File(rel);
        if (!src.isFile()) {
            src = new java.io.File("src/net/i2p/router/message/" +
                                   "OutboundClientMessageOneShotJob.java");
        }
        Assume.assumeTrue("source not available", src.isFile());
        String body = new String(java.nio.file.Files.readAllBytes(src.toPath()), "UTF-8");
        String call = "else if (holdForHostedLeaseSetMint(recentlyValid, isLocalDest)) {";
        int gate = body.indexOf(call);
        int hold = body.indexOf("Our own LeaseSet is not in the NetDb yet", gate);
        int branchEnd = body.indexOf("\n            }", gate);
        assertTrue("the mint-gap branch must consult the rule", gate >= 0);
        assertTrue("the send must be held before the failing lookup runs",
                   hold > gate && hold < branchEnd);
    }

    // ---- the store-rejection window is router-wide ----

    /**
     * <p>The defect: the rejection lands on whichever facade refused the LeaseSet.
     * A LeaseSet that arrives from a search is stored in the main NetDb, so a
     * send that consults only its own client sub-NetDb never sees it - the gate
     * fired 0 times against 102 store rejections in one window.
     */
    @Test
    public void testARejectionOnTheMainNetDbStillHolds() {
        Hash key = key();
        KademliaNetworkDatabaseFacade sub = mock(KademliaNetworkDatabaseFacade.class);
        KademliaNetworkDatabaseFacade main = mock(KademliaNetworkDatabaseFacade.class);
        when(sub.storeRejectedRecently(key)).thenReturn(false);
        when(main.storeRejectedRecently(key)).thenReturn(true);
        assertTrue(OutboundClientMessageOneShotJob.storeRejectedOnAnyNetDb(sub, main, key));
    }

    /** <p>A rejection recorded by the sender's own sub-NetDb keeps working. */
    @Test
    public void testARejectionOnTheClientSubDbStillHolds() {
        Hash key = key();
        KademliaNetworkDatabaseFacade sub = mock(KademliaNetworkDatabaseFacade.class);
        when(sub.storeRejectedRecently(key)).thenReturn(true);
        assertTrue(OutboundClientMessageOneShotJob.storeRejectedOnAnyNetDb(sub, null, key));
    }

    /** <p>Neither side holding a rejection leaves the probe free to run. */
    @Test
    public void testNoRejectionAnywhereAllowsTheProbe() {
        Hash key = key();
        KademliaNetworkDatabaseFacade sub = mock(KademliaNetworkDatabaseFacade.class);
        KademliaNetworkDatabaseFacade main = mock(KademliaNetworkDatabaseFacade.class);
        when(sub.storeRejectedRecently(key)).thenReturn(false);
        when(main.storeRejectedRecently(key)).thenReturn(false);
        assertFalse(OutboundClientMessageOneShotJob.storeRejectedOnAnyNetDb(sub, main, key));
    }

    /**
     * <p>A missing facade or a missing key refuses nothing rather than throwing:
     * this runs on the send path of every client message.
     */
    @Test
    public void testMissingFacadesAndKeyRefuseNothing() {
        Hash key = key();
        assertFalse(OutboundClientMessageOneShotJob.storeRejectedOnAnyNetDb(null, null, key));
        assertFalse(OutboundClientMessageOneShotJob.storeRejectedOnAnyNetDb(null, null, null));
        KademliaNetworkDatabaseFacade sub = mock(KademliaNetworkDatabaseFacade.class);
        assertFalse(OutboundClientMessageOneShotJob.storeRejectedOnAnyNetDb(sub, null, null));
    }

    /**
     * <p>The branch has to be taken in the pass that starts the lookup: a helper no
     * caller consults reads green in unit tests and changes nothing in the log.
     *
     * @throws Exception if the job source cannot be read back from disk
     */
    @Test
    public void testTheLookupPassAsksTheHelper() throws Exception {
        String rel = "router/java/src/net/i2p/router/message/" +
                     "OutboundClientMessageOneShotJob.java";
        java.io.File src = new java.io.File(rel);
        if (!src.isFile()) {
            src = new java.io.File("src/net/i2p/router/message/" +
                                   "OutboundClientMessageOneShotJob.java");
        }
        Assume.assumeTrue("source not available", src.isFile());
        String body = new String(java.nio.file.Files.readAllBytes(src.toPath()), "UTF-8");
        String call = "if (leaseSetReprobeWanted(recentlyValid, isLocalDest)) {";
        int gate = body.indexOf(call);
        int claim = body.indexOf("Re-probing with the negative cache cleared");
        int branchEnd = body.indexOf("\n            }", gate);
        assertTrue("the re-probe branch must consult the rule", gate >= 0);
        assertTrue("the re-probe line must sit inside the guarded branch",
                   claim > gate && claim < branchEnd);
        String both = "storeRejectedOnAnyNetDb(kndf, getContext().netDb(), toHash)";
        assertTrue("the store-rejection gate must ask both facades", body.contains(both));
    }

    /**
     * @return a destination hash to key the rejection maps with
     */
    private static Hash key() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = 7;
        return new Hash(data);
    }
}
