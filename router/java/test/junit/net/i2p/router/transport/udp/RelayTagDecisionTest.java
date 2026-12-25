package net.i2p.router.transport.udp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

/**
 * <p>Checks the bookkeeping behind an accepted relay request: how many are kept
 * waiting for a reply, and how long one is kept for a reply that never comes.
 */
public class RelayTagDecisionTest {

    /**
     * <p>Holds the relay-request cases - JUnit builds one instance per test
     * method, and the cases read no state from it.
     */
    public RelayTagDecisionTest() {
    }

    /** <p>The age at which an unanswered relay request is dropped. */
    private static final long EXPIRATION = 60*1000L;

    /** <p>How many relay requests are outstanding before the next is refused. */
    private static final int MAX_TAGS = 200;

    /**
     * <p>An accepted request is kept for the whole expiry window and dropped just
     * after it, so a reply that is merely slow is still delivered while a request
     * nobody will answer stops being held for the peer that asked.
     */
    @Test
    public void testRelayTagExpiry() {
        PeerState2 alice = mock(PeerState2.class);
        long addedOn = 1_700_000_000_000L;
        IntroductionManager.RelayTag tag = new IntroductionManager.RelayTag(alice, addedOn);
        assertFalse(tag.isExpired(addedOn));
        assertFalse(tag.isExpired(addedOn + EXPIRATION / 2));
        assertFalse(tag.isExpired(addedOn + EXPIRATION));
        assertTrue(tag.isExpired(addedOn + EXPIRATION + 1));
        assertTrue(tag.isExpired(addedOn + 60*60*1000L));
    }

    /**
     * <p>A clock step backwards does not expire a request that has only just been
     * accepted - the age is a difference, and a negative one is not an expiry.
     */
    @Test
    public void testRelayTagNotExpiredByClockStepBack() {
        PeerState2 alice = mock(PeerState2.class);
        IntroductionManager.RelayTag tag = new IntroductionManager.RelayTag(alice, 1_700_000_000_000L);
        assertFalse(tag.isExpired(tag._addedOn - 5*60*1000L));
    }

    /**
     * <p>A tag belongs to the peer that asked for it. Two peers can choose the same
     * nonce, and the request is only a duplicate tag if it came from a different
     * peer than the one already holding that nonce.
     */
    @Test
    public void testRelayTagBelongsToThePeerThatAsked() {
        PeerState2 alice = mock(PeerState2.class);
        PeerState2 other = mock(PeerState2.class);
        IntroductionManager.RelayTag tag = new IntroductionManager.RelayTag(alice, 1L);
        assertSame(alice, tag._alice);
        assertTrue(tag.isAlice(alice));
        assertFalse(tag.isAlice(other));
    }

    /**
     * <p>The ceiling on relay requests waiting for a reply is reached at the
     * ceiling, not past it: the nonce is the requester's to choose, so without a
     * bound one live peer asking repeatedly grows the map without end.
     */
    @Test
    public void testRelayTagCeiling() {
        assertFalse(IntroductionManager.tooManyRelayTags(0));
        assertFalse(IntroductionManager.tooManyRelayTags(MAX_TAGS - 1));
        assertTrue(IntroductionManager.tooManyRelayTags(MAX_TAGS));
        assertTrue(IntroductionManager.tooManyRelayTags(MAX_TAGS + 1));
    }
}
