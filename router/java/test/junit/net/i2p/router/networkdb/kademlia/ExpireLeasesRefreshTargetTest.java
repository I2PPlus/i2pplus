package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>Which store a pre-expiry LeaseSet refresh writes into, and how wide the
 * window is that triggers it.
 * <p>
 * The expiry job walks the data store every 30s and re-fetches any LeaseSet
 * within two minutes of its last lease dying. For a client sub-NetDB it used to
 * hand that search to the main NetDB, and a search stores its answer in the
 * database that ran it - so the main NetDB's copy was refreshed every pass while
 * the copy the client's own sends read was left to expire. Measured on a live
 * router on 2026-12-15: the IRC client's sub-NetDB held one destination with 3
 * dead leases, 524 sends to it failed with status 20, and the pre-expiry
 * searches kept running and keeping somebody else's copy fresh.
 *
 * @since 0.9.72+
 */
public class ExpireLeasesRefreshTargetTest {

    /** <p>Runs the decision helpers; they hold no state. */
    public ExpireLeasesRefreshTargetTest() {}

    /**
     * <p>A client sub-NetDB must search as its own destination. With no local
     * destination the search is delegated to the main NetDB, which stores the
     * answer in its own copy - the defect this pins out.
     */
    @Test
    public void aClientSubNetDbSearchCarriesItsOwnDestination() {
        Hash dbid = new Hash();
        assertSame(dbid, ExpireLeasesJob.refreshSearchLocalDest(true, dbid));
        assertNull(ExpireLeasesJob.refreshSearchLocalDest(false, dbid));
        // the main NetDB's id is null, so a main-NetDB pass stays exploratory
        assertNull(ExpireLeasesJob.refreshSearchLocalDest(false, null));
        // a client sub-NetDB always has an id; nothing to search with is not a reason
        // to hand the search to another database
        assertNull(ExpireLeasesJob.refreshSearchLocalDest(true, null));
    }

    /**
     * <p>The window has to be wider than the spacing of the pass that reads it, or
     * a LeaseSet crosses it entirely between two passes and expires unrefreshed.
     */
    @Test
    public void theWindowIsWiderThanThePassSpacing() {
        assertTrue("window " + ExpireLeasesJob.REFRESH_THRESHOLD_MS +
                   " pass " + ExpireLeasesJob.RERUN_DELAY_MS,
                   ExpireLeasesJob.REFRESH_THRESHOLD_MS > ExpireLeasesJob.RERUN_DELAY_MS);
    }

    /** <p>Inside the window, re-fetch; outside it and past it, leave it alone.</p> */
    @Test
    public void theWindowHasBothEdges() {
        long now = 1_700_000_000_000L;
        long window = ExpireLeasesJob.REFRESH_THRESHOLD_MS;
        assertTrue(ExpireLeasesJob.leaseSetExpiresTooSoon(now + 1, now, window));
        assertTrue(ExpireLeasesJob.leaseSetExpiresTooSoon(now + window - 1, now, window));
        // exactly on the edge is not inside it
        assertFalse(ExpireLeasesJob.leaseSetExpiresTooSoon(now + window, now, window));
        assertFalse(ExpireLeasesJob.leaseSetExpiresTooSoon(now + window + 1, now, window));
        assertFalse(ExpireLeasesJob.leaseSetExpiresTooSoon(now + 60 * 60 * 1000L, now, window));
    }

    /**
     * <p>An entry already past its last lease is not this pass's case either - the
     * same pass expires it through {@code selectKeysToExpire()}, and a re-fetch
     * that only returns the same dead copy is what let one sit for minutes.
     */
    @Test
    public void anAlreadyExpiredLeaseSetIsNotRefreshedHere() {
        long now = 1_700_000_000_000L;
        long window = ExpireLeasesJob.REFRESH_THRESHOLD_MS;
        assertFalse(ExpireLeasesJob.leaseSetExpiresTooSoon(now, now, window));
        assertFalse(ExpireLeasesJob.leaseSetExpiresTooSoon(now - 1, now, window));
        assertFalse(ExpireLeasesJob.leaseSetExpiresTooSoon(now - 60_000, now, window));
    }

    /**
     * <p>The ratchet on the store-target fix: the job can only aim a search at the
     * database that owns the copy if it can name that database, so the facade's id
     * has to stay reachable from this package. A job that goes back to searching
     * through the context's main NetDB needs no id, and this is what notices.
     *
     * @throws NoSuchMethodException if {@code getDbid} is gone from the facade
     * @since 0.9.72+
     */
    @Test
    public void theJobCanNameTheDatabaseItIsRefreshing() throws NoSuchMethodException {
        Method m = KademliaNetworkDatabaseFacade.class.getDeclaredMethod("getDbid");
        assertEquals(Hash.class, m.getReturnType());
        assertTrue("must stay reachable for the jobs in this package",
                   !Modifier.isStatic(m.getModifiers()) && !Modifier.isPrivate(m.getModifiers()));
    }
}
