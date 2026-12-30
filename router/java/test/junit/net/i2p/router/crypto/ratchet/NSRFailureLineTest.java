package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;

import org.junit.Test;

import com.southernstorm.noise.protocol.HandshakeState;

import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.HKDF;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;

/**
 * <p>What a NewSessionReply says when it will not decrypt. One failed handshake was
 * two WARN lines, and the second - "The MAC check failed on a known tag" - was
 * printed for every null return, so a handshake state that would not clone and an
 * ephemeral key that would not decode each reported a MAC failure that had not
 * happened. Neither line named the peer, and one ring file held 215 of the pairs.
 * <p>
 * An undecrypted reply proves nothing about its sender, so the peer is named by the
 * static key of the session we started. That key reaches the failure path only
 * because {@link RatchetTagSet#consume} carries it into the handshake key - without
 * it the line reads "unknown", which is what it did before.
 *
 * @since 0.9.72+
 */
public class NSRFailureLineTest {

    /**
     * <p>Runs the cases. The helpers under test are static, and the tag set is built
     * with a mocked handshake state, so no router is needed.
     */
    public NSRFailureLineTest() {
    }

    /** <p>The session tag from the start of the message. */
    private static final RatchetSessionTag TAG = new RatchetSessionTag(new byte[] {0x11, 0x22, 0x33, 0x44,
                                                                                   0x55, 0x66, 0x77, 0x7f});

    /** <p>The peer whose static key the tag set holds, with distinct bytes so its fingerprint is not all one letter. */
    private static final PublicKey REMOTE = remoteKey();

    /**
     * @return a 32-byte X25519 public key with distinct bytes
     */
    private static PublicKey remoteKey() {
        byte[] data = new byte[32];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i + 1);
        }
        return new PublicKey(EncType.ECIES_X25519, data);
    }

    /**
     * <p>The handshake key for a New Session Reply carries the peer we asked, so the
     * failure line can name it. The single-argument form keeps its old behaviour of
     * carrying nothing, which is what left the line anonymous.
     */
    @Test
    public void theHandshakeKeyCarriesThePeerWeAsked() {
        SessionKeyAndNonce withPeer = new SessionKeyAndNonce(null, REMOTE);
        assertSame(REMOTE, withPeer.getRemoteKey());
        // The single-argument form still carries nothing, which is what left the
        // failure line anonymous.
        assertNull(new SessionKeyAndNonce((HandshakeState) null).getRemoteKey());
    }

    /**
     * <p>The line names the tag we issued and the peer we asked, and the peer is not
     * bracketed because a key fingerprint is not a router hash.
     */
    @Test
    public void theLineNamesTheTagAndThePeer() {
        String line = ECIESAEADEngine.nsrFailureLine("MAC check failed on part 1", TAG,
                                                     new SessionKeyAndNonce(null, REMOTE));
        assertTrue(line, line.contains("* Tag: " + TAG.fingerprint()));
        assertTrue(line, line.contains("* Peer key: " + REMOTE.fingerprint()));
        assertFalse(line, line.contains("["));
    }

    /**
     * <p>A key that carries no peer says so, instead of naming the wrong one - the
     * state every caller was in before the tag set carried the key through.
     */
    @Test
    public void aKeyWithNoPeerSaysUnknown() {
        String line = ECIESAEADEngine.nsrFailureLine("State clone failed", TAG,
                                                     new SessionKeyAndNonce((HandshakeState) null));
        assertTrue(line, line.contains("* Peer key: unknown"));
    }

    /**
     * <p>One event, one line: a single arrow pointing at the reason, and nothing
     * wrapped, so the pair the log showed twice is now a single record.
     */
    @Test
    public void oneFailureIsOneLine() {
        String line = ECIESAEADEngine.nsrFailureLine("Ephemeral key did not decode", TAG,
                                                     new SessionKeyAndNonce(null, REMOTE));
        assertEquals(line, 1, line.split("->", -1).length - 1);
        assertEquals(line, 0, line.split("\n", -1).length - 1);
    }

    /**
     * <p>A reply too short to attempt is a different finding, and the state is still
     * there - the old line blamed a handshake state that was gone.
     */
    @Test
    public void tooSmallBlamesTheSizeNotAGoneState() {
        String line = ECIESAEADEngine.nsrTooSmallLine(TAG, new SessionKeyAndNonce(null, REMOTE), 40, 72);
        assertTrue(line, line.startsWith("NewSessionReply too short to decrypt ->"));
        assertTrue(line, line.contains("* Data size: 40 bytes"));
        assertTrue(line, line.contains("* Minimum: 72 bytes"));
        assertFalse(line, line.contains("gone"));
    }

    /**
     * <p>The tag set for a session we started hands the peer's static key to the
     * handshake key it gives out - the only reason the failure line can name
     * anyone. Without it the key arrives empty and the line reads "unknown".
     *
     * @throws Exception if the tag set's live tag window cannot be read
     */
    @Test
    public void theTagSetHandsThePeerKeyToTheHandshakeKey() throws Exception {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        HKDF hkdf = new HKDF(ctx);
        byte[] root = new byte[32];
        byte[] data = new byte[32];
        for (int i = 0; i < 32; i++) {
            root[i] = (byte) i;
            data[i] = (byte) (i + 33);
        }
        RatchetTagSet ts = new RatchetTagSet(hkdf, null, mock(HandshakeState.class), REMOTE,
                                             new SessionKey(root), new SessionKey(data),
                                             ctx.clock().now(), 8, 16);
        Field field = RatchetTagSet.class.getDeclaredField("_sessionTags");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        SparseArray<RatchetSessionTag> window = (SparseArray<RatchetSessionTag>) field.get(ts);
        SessionKeyAndNonce key = ts.consume(window.valueAt(0));
        assertSame(REMOTE, key.getRemoteKey());
        assertEquals(REMOTE.fingerprint(), ECIESAEADEngine.peerKeyOf(key));
    }

    /**
     * <p>A state that is gone and a state that would not copy are different findings,
     * and the log has to tell them apart: the first means the ratchet chain cannot be
     * continued and a fresh handshake is the only way forward, the second is a failure
     * of our own while preparing the copy. The first used to reach the log as the
     * Noise library's single word "destroyed", with no tag and no peer, on 126 rows in
     * 46 minutes.
     */
    @Test
    public void aGoneStateIsNotACloneFailure() {
        String line = ECIESAEADEngine.nsrFailureLine(ECIESAEADEngine.NSR_STATE_DESTROYED, TAG,
                                                     new SessionKeyAndNonce(null, REMOTE));
        assertTrue(line, line.startsWith("NewSessionReply did not decrypt -> " +
                                         ECIESAEADEngine.NSR_STATE_DESTROYED));
        assertTrue(line, line.contains("* Tag: " + TAG.fingerprint()));
        assertTrue(line, line.contains("* Peer key: " + REMOTE.fingerprint()));
        assertFalse(line, line.contains("destroyed ->"));
        assertFalse(line, line.equals(ECIESAEADEngine.nsrFailureLine("State clone failed", TAG,
                                                                     new SessionKeyAndNonce(null, REMOTE))));
    }

    /**
     * <p>No emitted line runs past the log budget, with the longest reason and the
     * widest sizes the callers can hand over.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String[] lines = {ECIESAEADEngine.nsrFailureLine("MAC check failed on part 1", TAG,
                                                         new SessionKeyAndNonce(null, REMOTE)),
                          ECIESAEADEngine.nsrFailureLine(ECIESAEADEngine.NSR_STATE_DESTROYED, TAG,
                                                         new SessionKeyAndNonce(null, REMOTE)),
                          ECIESAEADEngine.nsrTooSmallLine(TAG, new SessionKeyAndNonce(null, REMOTE),
                                                          Integer.MAX_VALUE, Integer.MAX_VALUE)};
        for (String line : lines) {
            for (String part : line.split("\n")) {
                assertTrue(part + " (" + part.length() + ")", part.length() <= 100);
            }
        }
    }

    /**
     * <p>The throttled form keeps the tally inside the column. The row is 94 characters
     * with a tag and a peer key, so the 14-character tally appended to it lands at 108 -
     * 227 of these rows in 9h52m read that way. The tally re-wraps the row at its last
     * segment boundary instead.
     */
    @Test
    public void theThrottledFormKeepsTheTallyInsideTheColumn() {
        String row = ECIESAEADEngine.nsrWarnLine(ECIESAEADEngine.NSR_STATE_DESTROYED, TAG,
                                                 new SessionKeyAndNonce(null, REMOTE),
                                                 net.i2p.util.Log.suppressedTally(1));
        assertTrue(row, row.contains("(1/2 shown)"));
        for (String part : row.split("\n")) {
            assertTrue(part + " (" + part.length() + ")", part.length() <= 100);
        }
    }

    /** <p>A throttled row with nothing suppressed is the plain row, tally-free. */
    @Test
    public void aThrottledRowWithNothingSuppressedCarriesNoTally() {
        String plain = ECIESAEADEngine.nsrFailureLine(ECIESAEADEngine.NSR_STATE_DESTROYED, TAG,
                                                      new SessionKeyAndNonce(null, REMOTE));
        assertEquals(plain, ECIESAEADEngine.nsrWarnLine(ECIESAEADEngine.NSR_STATE_DESTROYED, TAG,
                                                        new SessionKeyAndNonce(null, REMOTE),
                                                        net.i2p.util.Log.suppressedTally(0)));
    }
}
