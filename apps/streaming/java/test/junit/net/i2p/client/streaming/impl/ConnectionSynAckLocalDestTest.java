package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.streaming.IncomingConnectionFilter;
import net.i2p.data.Destination;
import net.i2p.data.Hash;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>The handshake cooldown does not apply to our own destinations.
 * <p>A client tunnel that connects to a server tunnel on this router is a
 * loopback handshake: the server side sees the SYN as inbound from the client
 * side's destination and cannot tell the sender is us, so a stalled leg records
 * a give-up against ourselves and the next SYN from our own client is refused by
 * our own cooldown. Measured live on 2026-12-07 while fetching 185MB through the
 * local HTTP proxy from this router's own server tunnel: one unanswered SYN-ACK
 * put the proxy's own destination in the cooldown, and 688 later SYNs from it
 * were refused, so every retry came back 504 for 23 minutes.
 *
 * @since 0.9.72+
 */
public class ConnectionSynAckLocalDestTest {

    /** <p>The cooldown base: {@code i2p.streaming.synAckCooldownMs}. */
    private static final long BASE_MS = 30 * 1000L;

    /**
     * <p>The ceiling the handshake cooldown may reach, the property
     * {@code i2p.streaming.synAckCooldownMaxMs}.
     */
    private static final long CEILING_MS = 2 * 60 * 1000L;

    /** <p>A fixed clock, so the cooldown window is checked without waiting on one. */
    private static final long NOW = 1_764_000_000_000L;

    private ConnectionManager _manager;

    /** <p>This manager's own local destination hash. */
    private Hash _myHash;

    /** <p>A destination no manager here owns. */
    private Hash _otherHash;

    @Before
    public void setUp() {
        I2PSession session = mock(I2PSession.class);
        Destination myDest = mock(Destination.class);
        _myHash = new Hash(new byte[32]);
        when(myDest.calculateHash()).thenReturn(_myHash);
        when(session.getMyDestination()).thenReturn(myDest);
        _manager = new ConnectionManager(I2PAppContext.getGlobalContext(), session,
                                         new ConnectionOptions(), IncomingConnectionFilter.ALLOW);
        byte[] other = new byte[32];
        other[0] = 7;
        _otherHash = new Hash(other);
    }

    @After
    public void tearDown() {
        if (_manager != null) {
            _manager.shutdown();
            _manager = null;
        }
    }

    /** <p>The manager's private failure records, seeded and read without a live handshake. */
    @SuppressWarnings("unchecked")
    private ConcurrentHashMap<Hash, long[]> records() throws Exception {
        Field f = ConnectionManager.class.getDeclaredField("_synAckFailures");
        f.setAccessible(true);
        return (ConcurrentHashMap<Hash, long[]>) f.get(_manager);
    }

    /** <p>Seeds a record with two spaced give-ups, the smallest one that arms the cooldown. */
    private void seedArmedRecord(Hash peer) throws Exception {
        records().put(peer, new long[] {NOW, ConnectionManager.SYN_ACK_ARM_STRIKES, 0});
    }

    /** <p>A running manager is registered as owning its own destination. */
    @Test
    public void aRunningManagerOwnsItsDestination() {
        assertTrue(ConnectionManager.isLocalDestination(_myHash));
    }

    /** <p>A destination no manager here owns is not local, and null is not local either. */
    @Test
    public void aForeignDestinationIsNotLocal() {
        assertFalse(ConnectionManager.isLocalDestination(_otherHash));
        assertFalse(ConnectionManager.isLocalDestination(null));
    }

    /** <p>Shutting the manager down takes its destination out of the local set. */
    @Test
    public void shutdownForgetsTheLocalDestination() throws Exception {
        Hash h = _myHash;
        _manager.shutdown();
        _manager = null;
        assertFalse(ConnectionManager.isLocalDestination(h));
    }

    /**
     * <p>A destination of our own is never refused, however many give-ups are on the
     * record: refusing it takes a tunnel away from a local client that is already
     * trying, and the outage is the one we caused.
     */
    @Test
    public void ourOwnDestinationIsNeverRefused() throws Exception {
        seedArmedRecord(_myHash);
        assertFalse(_manager.inSynAckCooldown(_myHash, NOW));
    }

    /**
     * <p>The control: the same record on a destination that is not ours does refuse,
     * so the row above is the local check working and not the record being inert.
     */
    @Test
    public void aForeignDestinationIsRefused() throws Exception {
        seedArmedRecord(_otherHash);
        assertTrue(_manager.inSynAckCooldown(_otherHash, NOW));
    }

    /**
     * <p>Recording a give-up against one of our own destinations leaves no record at
     * all, so a loopback stall cannot arm the cooldown later either.
     */
    @Test
    public void aGiveUpAgainstOurOwnDestinationIsNotRecorded() throws Exception {
        _manager.recordSynAckGiveUp(_myHash);
        _manager.recordSynAckGiveUp(_myHash);
        assertFalse("nothing was stored", records().containsKey(_myHash));
    }

    /** <p>A completed handshake clears the record, so a healthy peer is not locked out. */
    @Test
    public void aCompletedHandshakeForgetsTheRecord() throws Exception {
        seedArmedRecord(_otherHash);
        assertTrue(_manager.inSynAckCooldown(_otherHash, NOW));
        _manager.forgetSynAckFailure(_otherHash);
        assertFalse(_manager.inSynAckCooldown(_otherHash, NOW));
        assertFalse("and the record is gone, not merely expired",
                    records().containsKey(_otherHash));
    }

    /** <p>Forgetting a destination with no record, or none at all, is harmless. */
    @Test
    public void forgettingAnUnknownDestinationDoesNothing() {
        _manager.forgetSynAckFailure(null);
        _manager.forgetSynAckFailure(_otherHash);
    }

    /**
     * <p>The handshake cooldown's ceiling is two minutes, not the connect cooldown's
     * ten: a peer refused here cannot open any stream to us, and four handshake
     * windows is enough to stop the resend cost that priced the failure.
     */
    @Test
    public void theCeilingIsTwoMinutes() throws Exception {
        Method m = ConnectionManager.class.getDeclaredMethod("getSynAckCooldownMaxMs");
        m.setAccessible(true);
        assertEquals(CEILING_MS, ((Long) m.invoke(_manager)).longValue());
        assertEquals("and the escalation stops there",
                     CEILING_MS, ConnectionManager.destCooldownMs(9, BASE_MS, CEILING_MS));
    }

    /**
     * <p>A record with many strikes is refused for the ceiling and no longer, so a
     * peer that recovers comes back on its own.
     */
    @Test
    public void aDeeplyStruckPeerExpiresAtTheCeiling() throws Exception {
        records().put(_otherHash, new long[] {NOW, 9, 0});
        long window = ConnectionManager.destCooldownMs(9, BASE_MS, CEILING_MS);
        assertTrue(_manager.inSynAckCooldown(_otherHash, NOW + window - 1));
        assertFalse(_manager.inSynAckCooldown(_otherHash, NOW + window));
    }

    /** <p>The records map is the one the manager reads, so the seeding is real. */
    @Test
    public void theSeededMapIsTheManagersOwn() throws Exception {
        Map<Hash, long[]> m = records();
        m.put(_otherHash, new long[] {NOW, 1, 0});
        assertEquals(1, records().get(_otherHash)[1]);
    }
}
