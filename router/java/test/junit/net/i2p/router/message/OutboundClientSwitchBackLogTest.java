package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Test;

import net.i2p.crypto.SHA256Generator;
import net.i2p.data.Hash;
import net.i2p.router.TunnelInfo;

/**
 * <p>Unit tests for how {@link OutboundClientMessageOneShotJob} names the tunnel it
 * takes back after setting it aside for a backlogged peer, and the tunnel it
 * moves a destination's sends off -
 * {@link OutboundClientMessageOneShotJob#tunnelLabel(TunnelInfo)},
 * {@link OutboundClientMessageOneShotJob#switchBackMessage(TunnelInfo, String)}
 * and
 * {@link OutboundClientMessageOneShotJob#switchAwayMessage(boolean, String, TunnelInfo, long)}.
 * <p>The line used to interpolate the tunnel's own {@code toString()}, which for a
 * reply going back out the tunnel the message arrived on names <em>our own</em>
 * destination: one router printed {@code Switching back to [Tunnel Outbound
 * Client tunnel [ZzzOT / by7luzwh]] for [x]} 56 times in 68 seconds, putting a
 * permanent identifier for itself in a log that gets pasted into bug reports, and
 * nesting a second bracket pair inside a first.
 *
 * @since 0.9.72+
 */
public class OutboundClientSwitchBackLogTest {

    /**
     * <p>Tests how the job names the tunnel it takes back from a backlogged peer.
     */
    public OutboundClientSwitchBackLogTest() {}

    /** <p>A destination hash, standing in for our own in these lines. */
    private static final Hash OURS =
        SHA256Generator.getInstance().calculateHash("our own destination".getBytes());

    /** <p>The peer the message is going to, as the job renders it. */
    private static final String TO =
        "[" + SHA256Generator.getInstance().calculateHash("the peer".getBytes()).toShortBase32() + ']';

    /**
     * <p>A tunnel is named by its role and the nickname of the session it belongs to,
     * which is what an operator recognises on the tunnels page.
     */
    @Test
    public void labelNamesTheRoleAndTheSession() {
        assertEquals("Outbound tunnel ZzzOT", tunnelLabel(false, OURS, "ZzzOT"));
        assertEquals("Inbound tunnel ZzzOT", tunnelLabel(true, OURS, "ZzzOT"));
    }

    /**
     * <p>An exploratory tunnel has no destination and no nickname, and the label says
     * so rather than trailing a separator with nothing after it.
     */
    @Test
    public void anExploratoryTunnelIsNamedByItsRoleAlone() {
        assertEquals("Outbound exploratory tunnel", tunnelLabel(false, null, null));
        assertEquals("Inbound exploratory tunnel", tunnelLabel(true, null, "ZzzOT"));
    }

    /**
     * <p>A client tunnel with no nickname still gets a readable label - no dangling
     * space, and no fall-back to the destination hash, which for these tunnels is
     * our own.
     */
    @Test
    public void aTunnelWithNoNicknameStillGetsALabel() {
        assertEquals("Outbound tunnel", tunnelLabel(false, OURS, null));
        assertEquals("Outbound tunnel", tunnelLabel(false, OURS, ""));
    }

    /**
     * <p>The line never carries our own destination. This is the anonymity probe: the
     * old line interpolated {@code tunnel.toString()}, which ends with the
     * destination's short Base 32, and for a reply tunnel that is ours.
     */
    @Test
    public void theLineNeverCarriesOurOwnDestination() {
        String msg = OutboundClientMessageOneShotJob.switchBackMessage(tunnel(OURS, "ZzzOT"), TO);
        String ourHash = OURS.toShortBase32();
        assertFalse("own destination in a shared log: " + msg, msg.contains(ourHash));
        assertFalse("own destination in a shared log: " + msg, msg.contains(OURS.toString()));
    }

    /**
     * <p>One bracket pair in the line, the peer's hash. A nickname in brackets reads
     * as a hash to the console log viewer, and the old line nested a second pair
     * inside the first.
     */
    @Test
    public void theLineCarriesOneBracketPairNamingThePeer() {
        String msg = OutboundClientMessageOneShotJob.switchBackMessage(tunnel(OURS, "ZzzOT"), TO);
        assertEquals(msg, 1, countChar(msg, '['));
        assertEquals(msg, 1, countChar(msg, ']'));
        assertFalse("nested tunnel brackets: " + msg, msg.contains("[Tunnel"));
        assertFalse("nickname links as a hash: " + msg, msg.contains("[ZzzOT]"));
    }

    /**
     * <p>The arrow points at what the job did, and the peer is named beside it, so
     * the line reads without the source open.
     */
    @Test
    public void theLinePointsAtTheOutcomeAndNamesThePeer() {
        String msg = OutboundClientMessageOneShotJob.switchBackMessage(tunnel(OURS, "ZzzOT"), TO);
        assertTrue(msg, msg.startsWith("Reusing a tunnel set aside as backlogged -> "));
        assertTrue(msg, msg.endsWith(" * To: " + TO));
        assertTrue(msg, msg.contains("Outbound tunnel ZzzOT"));
    }

    /**
     * <p>A tunnel whose session has no nickname still produces a line that fits on
     * one rendered row.
     */
    @Test
    public void theLineStaysShortEnoughToOneRow() {
        String msg = OutboundClientMessageOneShotJob.switchBackMessage(tunnel(OURS, null), TO);
        assertTrue("emitted line is " + msg.length() + " chars: " + msg, msg.length() <= 100);
    }

    /**
     * <p>The line for moving a destination's sends off the tunnel they were riding
     * names the peer, the reason that moved them, the tunnel being left, and how
     * long the destination has been marked stalled.
     * <p>It used to aim the arrow at the peer - {@code Switching away from stalled
     * tunnel -> [x] * Left: ...} - which is the subject of the row rather than its
     * outcome, and it carried no measurement at all: 11,361 rows in a 264-minute
     * ring said only that a move happened, never whether it was the first move
     * after the stream went quiet or a late one. 787 of these in one 10-minute
     * window named the same pair of names over and over, so the row is throttled
     * per destination and per reason; the wording still has to stand on its own
     * when it does appear.
     */
    @Test
    public void awayLineNamesThePeerTheReasonTheTunnelAndTheStallAge() {
        String msg = OutboundClientMessageOneShotJob.switchAwayMessage(true, TO, tunnel(OURS, "ZzzOT"),
                                                                      45_000L);
        assertEquals("Switching " + TO + " off a stalled tunnel -> " +
                     "Left: Outbound tunnel ZzzOT * Marked stalled: 45s ago", msg);
    }

    /**
     * <p>The peer leads and the arrow points at words. An arrow aimed at the
     * destination reports nothing and leaves the {@code * } segments with nothing to
     * measure.
     */
    @Test
    public void awayLinePointsTheArrowAtTheOutcomeNotThePeer() {
        String msg = OutboundClientMessageOneShotJob.switchAwayMessage(true, TO, tunnel(OURS, "ZzzOT"),
                                                                      45_000L);
        int arrow = msg.indexOf("-> ");
        assertTrue("the peer is named before the arrow: " + msg, msg.indexOf(TO) < arrow);
        assertTrue("the arrow is followed by words: " + msg,
                   msg.startsWith("Left: ", arrow + 3));
    }

    /**
     * <p>A backlog moves the sends for a different reason, and the line says which.
     * A backlog gets no age: it is re-checked on every send, so the only age worth
     * printing would be the time since the last check.
     */
    @Test
    public void awayLineDistinguishesBacklogFromStall() {
        String stalled = OutboundClientMessageOneShotJob.switchAwayMessage(true, TO, tunnel(OURS, "ZzzOT"),
                                                                         45_000L);
        String backlogged = OutboundClientMessageOneShotJob.switchAwayMessage(false, TO,
                                                                             tunnel(OURS, "ZzzOT"), -1L);
        assertEquals("Switching " + TO + " off a backlogged tunnel -> " +
                     "Left: Outbound tunnel ZzzOT", backlogged);
        assertNotEquals("the two reasons are two conditions", stalled, backlogged);
    }

    /**
     * <p>A stall whose mark has aged out between the decision and the row says so by
     * carrying no age, rather than printing the cooldown as if it were a measurement.
     */
    @Test
    public void awayLineOmitsTheAgeWhenNoMarkIsInEffect() {
        String msg = OutboundClientMessageOneShotJob.switchAwayMessage(true, TO, tunnel(OURS, "ZzzOT"), -1L);
        assertEquals("Switching " + TO + " off a stalled tunnel -> " +
                     "Left: Outbound tunnel ZzzOT", msg);
    }

    /**
     * <p>The same anonymity and bracket probes as the switch-back line: the tunnel's
     * own {@code toString()} put a nickname and a hash in a second bracket pair,
     * and for these tunnels that hash is our own destination.
     */
    @Test
    public void awayLineCarriesOneBracketPairAndNoOwnDestination() {
        String msg = OutboundClientMessageOneShotJob.switchAwayMessage(true, TO, tunnel(OURS, "ZzzOT"),
                                                                     3_600_000L);
        assertEquals(msg, 1, countChar(msg, '['));
        assertEquals(msg, 1, countChar(msg, ']'));
        assertFalse("own destination in a shared log: " + msg, msg.contains(OURS.toShortBase32()));
        assertFalse("nickname links as a hash: " + msg, msg.contains("[ZzzOT]"));
        assertTrue("emitted line is " + msg.length() + " chars: " + msg, msg.length() <= 100);
    }

    /**
     * <p>The label for a tunnel with the given role, destination and nickname.
     *
     * @param inbound true for an inbound tunnel, false for outbound
     * @param dest the tunnel's destination hash, null for an exploratory tunnel
     * @param nickname the session nickname, null when there is none
     * @return the label as the job renders it
     */
    private static String tunnelLabel(boolean inbound, Hash dest, String nickname) {
        TunnelInfo tunnel = mock(TunnelInfo.class);
        when(tunnel.isInbound()).thenReturn(inbound);
        when(tunnel.getDestination()).thenReturn(dest);
        when(tunnel.getDestinationNickname()).thenReturn(nickname);
        return OutboundClientMessageOneShotJob.tunnelLabel(tunnel);
    }

    /**
     * <p>A tunnel replying back out the tunnel the message arrived on, so its
     * destination is our own.
     *
     * @param dest our own destination hash
     * @param nickname the session nickname, null when there is none
     * @return the tunnel as the job sees it
     */
    private static TunnelInfo tunnel(Hash dest, String nickname) {
        TunnelInfo tunnel = mock(TunnelInfo.class);
        when(tunnel.isInbound()).thenReturn(false);
        when(tunnel.getDestination()).thenReturn(dest);
        when(tunnel.getDestinationNickname()).thenReturn(nickname);
        // what the old line interpolated
        when(tunnel.toString()).thenReturn("Outbound Client tunnel [ZzzOT / " +
                                           dest.toShortBase32() + ']');
        return tunnel;
    }

    /**
     * <p>How many times a character appears in a string.
     *
     * @param s the string to scan
     * @param c the character to count
     * @return the number of occurrences
     */
    private static int countChar(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++)
            if (s.charAt(i) == c)
                n++;
        return n;
    }
}
