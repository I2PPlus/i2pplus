package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.Certificate;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.util.Log;

/**
 * <p>What an outbound network message says about itself when a debug row dumps it.
 * <p>The dump is the value at the end of rows like {@code Adding message to
 * OutNetMessagePool}, and it used to spend its columns on things the log page cannot use: the
 * priority and the message id in brackets, which the console renders as a broken hash link; the
 * handler jobs joined with semicolons; a target that simply vanished from the row when there was
 * none; and three timestamps printed as {@code Date} values, one of them labelled {@code ms ago}
 * while holding the gap since the previous stage rather than an age.
 *
 * @since 0.9.72+
 */
public class OutNetMessageDumpTest {

    /** <p>The context the message and its log level live in. */
    private final RouterContext _ctx;

    /**
     * <p>Builds a context and turns the log down far enough that the message records its stages -
     * it stamps them only when INFO is enabled, which is also when a dump of it is written.
     */
    public OutNetMessageDumpTest() {
        _ctx = RouterTestHelper.newContext();
        _ctx.logManager().getLog(OutNetMessage.class).setMinimumPriority(Log.INFO);
    }

    /**
     * <p>A peer with an identity, so the dump can name it by its hash.
     *
     * @return the RouterInfo, non-null
     */
    private static RouterInfo peer() {
        RouterInfo ri = new RouterInfo();
        RouterIdentity ident = new RouterIdentity();
        ident.setCertificate(new Certificate(Certificate.CERTIFICATE_TYPE_NULL, null));
        EncType enc = EncType.ELGAMAL_2048;
        SigType sig = SigType.EdDSA_SHA512_Ed25519;
        ident.setPublicKey(new PublicKey(enc, new byte[enc.getPubkeyLen()]));
        ident.setSigningPublicKey(new SigningPublicKey(sig, new byte[sig.getPubkeyLen()]));
        ri.setIdentity(ident);
        return ri;
    }

    /**
     * <p>A lookup message as the router would queue it for sending.
     *
     * @param expiration when the message is too old to send, in epoch ms
     * @param target the peer it goes to, null for none
     * @return the message, non-null
     */
    private OutNetMessage lookup(long expiration, RouterInfo target) {
        DatabaseLookupMessage msg = new DatabaseLookupMessage(_ctx);
        msg.setUniqueId(1234L);
        return new OutNetMessage(_ctx, msg, expiration, OutNetMessage.PRIORITY_MEDIUM, target);
    }

    /**
     * <p>The message, its id, its size and its priority each carry a key, and the row says what
     * the target is instead of saying nothing when there is none.
     */
    @Test
    public void theDumpNamesTheMessageAndTheSend() {
        OutNetMessage msg = lookup(_ctx.clock().now() + 30_000L, null);
        String dump = msg.toString();
        assertTrue(dump, dump.contains("OutNetMessage: DatabaseLookupMessage"));
        assertTrue(dump, dump.contains("MsgID: 1234"));
        assertTrue(dump, dump.contains("Size: " + msg.getMessageSize() + " bytes"));
        assertTrue(dump, dump.contains("Priority: " + OutNetMessage.PRIORITY_MEDIUM));
        assertTrue(dump, dump.contains("Target: none"));
    }

    /**
     * <p>Brackets belong to hashes. The priority and the message id used to sit in them, and the
     * console log viewer reads a bracketed value as a hash and renders it as a broken link. A
     * target is the one value allowed in brackets, and it is six characters of base64.
     */
    @Test
    public void noValueButAHashSitsInBrackets() {
        String dump = lookup(_ctx.clock().now() + 30_000L, null).toString();
        assertFalse(dump, dump.contains("["));
        assertFalse(dump, dump.contains("(MsgID"));
        assertFalse(dump, dump.contains("[Priority"));
        String withTarget = lookup(_ctx.clock().now() + 30_000L, peer()).toString();
        int open = withTarget.indexOf('[');
        int close = withTarget.indexOf(']');
        assertTrue(withTarget, open > 0);
        assertEquals(withTarget, open, withTarget.lastIndexOf('['));
        assertEquals(withTarget, close, withTarget.lastIndexOf(']'));
        assertEquals(withTarget, 6, close - open - 1);
    }

    /**
     * <p>A placeholder with no message and no expiry says so in words. The old form printed
     * {@code *no message*} and a {@code Date} built from -1, which rendered as a moment in 1969
     * on a row about a message that never expires.
     */
    @Test
    public void aPlaceholderSaysWhatIsMissing() {
        String dump = new OutNetMessage(_ctx).toString();
        assertTrue(dump, dump.contains("OutNetMessage: none"));
        assertTrue(dump, dump.contains("Expires: never"));
        assertFalse(dump, dump.contains("*no message*"));
    }

    /**
     * <p>The stages are one wall-clock time and then the gaps between them, in words. The old
     * form printed every stage as a {@code Date} and called the gap since the previous stage
     * {@code ms ago}, which is an age measured from now, and marked a gap over half a second with
     * two asterisks. The pattern below only matches if the second stage carries no date of its
     * own - a date would put a {@code , } in the run that must stay free of segment separators.
     */
    @Test
    public void theStagesAreGapsNotEpochStamps() {
        OutNetMessage msg = lookup(_ctx.clock().now() + 30_000L, null);
        msg.timestamp("Sent");
        String dump = msg.toString();
        assertTrue(dump, dump.matches("(?s).*\\* Timestamps: Created [^*]+\\* Sent \\d+ms later.*"));
        assertFalse(dump, dump.contains("ms ago"));
        assertFalse(dump, dump.contains("**"));
    }

    /**
     * <p>One stage is a time, not a list of one, and it is labelled by what it is.
     */
    @Test
    public void aSingleStageIsATimeNotAList() {
        String dump = lookup(_ctx.clock().now() + 30_000L, null).toString();
        assertTrue(dump, dump.contains("\n* Time: Created "));
        assertFalse(dump, dump.contains("Timestamps:"));
    }

    /**
     * <p>A transport that failed is named in prose rather than as a bracketed list, and the jobs
     * waiting on the send get a line of their own instead of being glued onto the message with
     * semicolons.
     */
    @Test
    public void failuresAndJobsGetTheirOwnWords() {
        OutNetMessage msg = lookup(_ctx.clock().now() + 30_000L, null);
        msg.transportFailed("SSU2");
        msg.transportFailed("NTCP2");
        String dump = msg.toString();
        assertTrue(dump, dump.contains("Delivery failed on: SSU2, NTCP2"));
        assertFalse(dump, dump.contains("[SSU2"));
        assertFalse(dump, dump.contains("; with"));
        assertFalse(dump, dump.contains("with onReply"));
    }

    /**
     * <p>The dump opens with a continuation line, so the caller's own finding stays on the first
     * line of the row and the dump never writes an empty head above it.
     */
    @Test
    public void theDumpOpensWithAContinuationLine() {
        String dump = lookup(_ctx.clock().now() + 30_000L, null).toString();
        assertTrue(dump, dump.startsWith("\n* "));
        String row = "Adding message to OutNetMessagePool" + dump;
        assertTrue(row, row.split("\n")[0].startsWith("Adding message to OutNetMessagePool"));
    }
}
