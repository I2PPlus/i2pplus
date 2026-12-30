package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.i2cp.MessageStatusMessage;

/**
 * <p>The rows for a send refused by the LeaseSet checks.
 *
 * <p>A refused send was written twice: once inside the check, once per message and never
 * collapsed, and once by the check's caller, collapsed per destination and status. On a
 * live router the two families ran 61 and 40 rows in 21 minutes for the same sends, and
 * one send wrote both rows in the same millisecond on the same thread. The uncollapsed
 * row is gone, so the surviving row has to carry everything it said - above all the
 * nickname the operator recognises, the only part of the row they can act on.
 *
 * @since 0.9.72+
 */
public class SendRefusalRowTest {

    /** <p>A destination in the form this job renders it. */
    private static final String DEST = "[ubz5zwua]";

    /**
     * <p>Our own destination's nickname, as {@link OutboundClientMessageOneShotJob#localNickname()}
     * renders it.
     */
    private static final String OURS = "My tunnel";

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>The code for a send refused because no LeaseSet is held at all. */
    private static final int NO_LEASESET = MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET;

    /** <p>The code for a send refused because the LeaseSet has expired. */
    private static final int EXPIRED = MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED_LEASESET;

    /** <p>The code for a send refused because the two sides share no encryption. */
    private static final int NO_COMMON_TYPE =
            MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION;

    /** <p>Runs the cases; the rows are statics that take their parts as arguments. */
    public SendRefusalRowTest() {
    }

    /**
     * <p>The refusal names its reason in words beside the code, so the operator is not
     * left reading a status number against a table.
     */
    @Test
    public void theRefusalNamesTheReasonInWordsBesideTheCode() {
        String row = OutboundClientMessageOneShotJob.cannotSendRow(DEST, null, NO_LEASESET,
                                                                  null, "ELGAMAL", OURS);
        assertTrue("the reason is words: " + row, row.contains(" -> No LeaseSet (Status: 21)"));
        assertFalse("a bare status segment: " + row, row.contains(" * Status: "));
    }

    /**
     * <p>The surviving row is the only place the operator learns which of their own
     * destinations is failing, so the nickname the address book holds for it has to be on
     * the line. It is quoted and not bracketed - the log viewer links a bracketed token
     * into the netdb, and a nickname is not a hash.
     */
    @Test
    public void theNicknameRidesBesideTheHashAndStaysUnbracketed() {
        String row = OutboundClientMessageOneShotJob.cannotSendRow(DEST, "My site", EXPIRED,
                                                                  "ELGAMAL", "ELGAMAL", OURS);
        assertTrue(row, row.startsWith("Cannot send to " + DEST + " ('My site') -> "));
        assertFalse("a nickname is not a link: " + row, row.contains("['"));
    }

    /**
     * <p>A destination with no nickname writes nothing extra - no empty quotes and no
     * dangling space where the nickname would have gone.
     */
    @Test
    public void noNicknameWritesNothingExtra() {
        String withNick = OutboundClientMessageOneShotJob.cannotSendRow(DEST, "nick", 21,
                                                                       null, "ELGAMAL", OURS);
        String without = OutboundClientMessageOneShotJob.cannotSendRow(DEST, null, 21,
                                                                      null, "ELGAMAL", OURS);
        assertTrue(withNick, withNick.length() > without.length());
        assertFalse("no empty quotes: " + without, without.contains("''"));
        assertFalse("no double space: " + without, without.contains("  "));
    }

    /**
     * <p>A refusal that is not about encryption names no encryption at all. We hold no
     * LeaseSet, so the peer's types are not "none" but unknown, and printing them reads as a
     * contradiction beside "No LeaseSet"; our own types are no better - 85 rows in one
     * 78-minute window carried "Our encryption: ECIES_X25519/MLKEM768_X25519" beside "No
     * LeaseSet", naming a capability that played no part in the send failing.
     */
    @Test
    public void aRefusalAboutSomethingElseNamesNoEncryption() {
        String row = OutboundClientMessageOneShotJob.cannotSendRow(DEST, null, NO_LEASESET,
                                                                  null, "ELGAMAL", OURS);
        assertFalse("nothing is claimed about a peer we do not know: " + row,
                    row.contains("Peer encryption"));
        assertFalse("our types are not the reason: " + row, row.contains("Our encryption"));
    }

    /**
     * <p>The common refusal is one line: the code rides the head beside the words that name
     * it and the only remaining segment is which of the operator's own destinations failed.
     * The measured row spent 100 columns on the head and a second line on the two segments.
     */
    @Test
    public void theCommonRefusalIsOneLine() {
        String row = OutboundClientMessageOneShotJob.cannotSendRow(
                         "[p3mtcsoo]", null, NO_LEASESET, null,
                         "ECIES_X25519/MLKEM768_X25519", "I2PSnark - Pool 1");
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith("Cannot send to [p3mtcsoo] -> No LeaseSet (Status: 21)"));
        assertTrue("which of our destinations failed: " + row,
                   row.contains("Our destination: 'I2PSnark - Pool 1'"));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>When a LeaseSet is held, both sides of a mismatch are printed, because the two
     * mismatches - a peer publishing no ElGamal key, or our own destination publishing
     * nothing else - need opposite remedies. Our own side is the operator's nickname,
     * quoted and not bracketed, never our own destination hash.
     */
    @Test
    public void aHeldLeaseSetPrintsBothSidesOfTheMismatch() {
        String row = OutboundClientMessageOneShotJob.cannotSendRow(DEST, null, NO_COMMON_TYPE,
                                                                  "X25519", "ELGAMAL", OURS);
        assertTrue("both sides are on the row: " + row,
                   row.contains("Peer encryption: X25519") &&
                   row.contains("Our encryption: ELGAMAL"));
        assertTrue("our own side is named: " + row, row.contains("Our destination: '" + OURS + '\''));
    }

    /**
     * <p>Our own destination hash never reaches the row. It is a permanent identifier of
     * the local destination, it travels with every log pasted for help, and the console
     * linkifier reads the bracketed eight characters as a lease set and links the row to
     * our own destination rather than the peer it is about. A live router put the same one
     * on 47 refused sends in 30 minutes. An unnamed destination names no side at all.
     */
    @Test
    public void ourOwnHashNeverReachesTheRow() {
        String named = OutboundClientMessageOneShotJob.cannotSendRow(DEST, null, NO_COMMON_TYPE,
                                                                    "X25519", "ELGAMAL", OURS);
        String unnamed = OutboundClientMessageOneShotJob.cannotSendRow(DEST, null, NO_COMMON_TYPE,
                                                                      "X25519", "ELGAMAL", null);
        assertFalse("no bracketed own tag: " + named, named.contains("[by7luzwh]"));
        assertFalse("no own side claimed when there is no nickname: " + unnamed,
                    unnamed.contains("Our destination"));
        assertFalse("no empty quotes: " + unnamed, unnamed.contains("''"));
        assertFalse("no double space: " + unnamed, unnamed.contains("  "));
        assertTrue("our types survive either way: " + unnamed,
                   unnamed.contains("* Our encryption: ELGAMAL"));
    }

    /**
     * <p>The published-only row used to stop at the condition and name no outcome, so
     * nothing on the line said the send was refused. It returns the same code as a missing
     * LeaseSet, and it says what happens to the message in the same words.
     */
    @Test
    public void thePublishedOnlyRowNamesTheOutcomeToo() {
        String row = OutboundClientMessageOneShotJob.publishedOnlyRow(DEST, "nick");
        assertTrue("the outcome is there: " + row, row.endsWith(" -> Failing the send"));
        assertTrue("no jargon flag name mid-sentence: " + row,
                   !row.contains("ReceivedAsPublished"));
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
    }

    /**
     * <p>The refusal row, with nothing user-supplied in it, stays inside the column on
     * both lines, so the reason is never wrapped off the finding. A nickname is the
     * operator's own text and is not wrapped.
     */
    @Test
    public void theFixedPartOfTheRowFitsTheColumn() {
        String row = OutboundClientMessageOneShotJob.cannotSendRow(DEST, null, 21, "X25519",
                                                                  "ELGAMAL/X25519", OURS);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The throttle key is built from the destination string the row prints, so one
     * dead destination cannot hide another behind the first one's counter.
     */
    @Test
    public void theThrottleKeyIsPerDestination() {
        String one = OutboundClientMessageOneShotJob.debugKey(DEST, "unbuildable-21");
        String other = OutboundClientMessageOneShotJob.debugKey("[777mepbh]", "unbuildable-21");
        assertFalse("a second destination is a second row: " + one, one.equals(other));
        assertTrue("the key names the destination as the row prints it: " + one,
                   one.contains(DEST));
    }

    /**
     * <p>The live worst case for this row: a post-quantum mismatch between two 21-character
     * type lists, on a destination whose nickname is a tunnel pool name. The sides were
     * hand-joined onto one continuation line and ran to 131 characters - 452 of these rows
     * in one 592-minute window, every one of them over the page. The packer lays the same
     * segments out inside it.
     */
    @Test
    public void theLiveMismatchRowFitsTheColumn() {
        String row = OutboundClientMessageOneShotJob.cannotSendRow(
                         "[ojifwus5]", "I2PSnark - Pool 6", NO_COMMON_TYPE,
                         "MLKEM768_X25519/ECIES_X25519", "ECIES_X25519/MLKEM768_X25519",
                         "I2PSnark - Pool 6");
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        assertTrue(row, row.contains("Peer encryption: MLKEM768_X25519/ECIES_X25519"));
        assertTrue(row, row.contains("Our encryption: ECIES_X25519/MLKEM768_X25519"));
        assertTrue(row, row.contains("Our destination: 'I2PSnark - Pool 6'"));
    }

    /**
     * <p>A rotation that had nowhere to rotate to names the tunnel it evicted as a segment,
     * not inside the sentence. The live row ran to 121 characters because the nickname and
     * the bracketed hash were spliced into the middle of the clause; the clause now states
     * the eviction and the outcome, and the tunnel follows.
     */
    @Test
    public void theRotationRowNamesTheEvictedTunnelAsASegment() {
        String row = OutboundClientMessageOneShotJob.rotationSaturatedRow(
                         "[q2cdzeky]", " ZzzOT [by7luzwh]");
        assertTrue(row, row.contains("Rotation saturated for [q2cdzeky] -> Evicted the "
                                     + "cached outbound tunnel so the retry re-selects"));
        assertTrue("the tunnel is its own segment: " + row,
                   row.contains("Tunnel: ZzzOT [by7luzwh]"));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>An evicted tunnel with no nickname is a bare bracketed hash - no dangling label
     * space, and the segment still names what went away.
     */
    @Test
    public void anUnnamedTunnelStillGetsItsSegment() {
        String row = OutboundClientMessageOneShotJob.rotationSaturatedRow("[q2cdzeky]",
                                                                        " [by7luzwh]");
        assertTrue(row, row.contains("Tunnel: [by7luzwh]"));
        assertFalse("no double space: " + row, row.contains("  "));
    }
}
