package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.data.router.RouterInfo;

import org.junit.Test;

/**
 * <p>What a message #3 payload failure means for the peer that caused it.
 *
 * <p>A router info that does not verify its own signature and a router info the
 * parser cannot read at all both arrive as the same checked exception out of
 * {@link RouterInfo#readBytes}. The old code called every one of them a
 * signature failure, answered with the signature-failure termination code and
 * added the sender's address to the blocklist — so a fork that serialises the
 * router info's peer list differently, or a block truncated in transit, lost its
 * address to a blocklist that outlives the connection. Only a signature failure
 * says anything about the peer.
 *
 * @since 0.9.72+
 */
public class NTCP2Msg3FailReasonTest {

    /** <p>Runs the cases; it holds no state of its own. */
    public NTCP2Msg3FailReasonTest() {}

    /**
     * <p>One message #3 payload failure through the decision.
     *
     * @param dfeMessage the parse failure's message, possibly null
     * @return the termination reason the connection should carry
     */
    private static int reason(String dfeMessage) {
        return InboundEstablishState.msg3PayloadFailReason(dfeMessage);
    }

    /** <p>A router info that did not verify its own signature is a signature failure. */
    @Test
    public void aBadSignatureIsASignatureFailure() {
        assertEquals(NTCPConnection.REASON_SIGFAIL, reason(RouterInfo.BAD_SIGNATURE_MESSAGE));
    }

    /**
     * <p>Everything else the parse rejected is a format problem: an oversized
     * router info, too many addresses, a structure cut short of its signature.
     */
    @Test
    public void aFormatProblemIsNotASignatureFailure() {
        assertEquals(NTCPConnection.REASON_FRAMING, reason("RouterInfo too big: 5000"));
        assertEquals(NTCPConnection.REASON_FRAMING, reason("Too many addresses"));
        assertEquals(NTCPConnection.REASON_FRAMING, reason("EOF reading RouterInfo"));
    }

    /** <p>A message that merely contains the signature text is not the signature failing. */
    @Test
    public void onlyTheExactSignatureMessageCounts() {
        assertEquals(NTCPConnection.REASON_FRAMING,
                     reason("prefix " + RouterInfo.BAD_SIGNATURE_MESSAGE));
        assertEquals(NTCPConnection.REASON_FRAMING,
                     reason(RouterInfo.BAD_SIGNATURE_MESSAGE + " suffix"));
    }

    /** <p>An exception with no message at all is a format problem, never a forged identity. */
    @Test
    public void noMessageIsNotASignatureFailure() {
        assertEquals(NTCPConnection.REASON_FRAMING, reason(null));
        assertEquals(NTCPConnection.REASON_FRAMING, reason(""));
    }

    /**
     * <p>A verification failure is reported as the condition that stopped the
     * handshake. The line used to carry {@code NTCP2 verifyInbound() fail} - the
     * name of the method that returned false, which says nothing about the peer.
     */
    @Test
    public void aVerificationFailureIsReportedInWords() {
        assertEquals("Peer already banlisted",
                     InboundEstablishState.verifyFailWords(NTCPConnection.REASON_BANNED));
        assertEquals("Clock skew too large",
                     InboundEstablishState.verifyFailWords(NTCPConnection.REASON_SKEW));
        // nothing recorded, or a byte from another stage of the handshake
        assertEquals("Peer verification failed", InboundEstablishState.verifyFailWords(-1));
        assertEquals("Peer verification failed",
                     InboundEstablishState.verifyFailWords(NTCPConnection.REASON_FRAMING));
    }

    /**
     * <p>No verification wording is empty or a method reference - a reader skimming
     * the log has no source open, and a name like {@code verifyInbound()} is not
     * a finding.
     */
    @Test
    public void noVerificationWordingNamesAMethod() {
        int[] reasons = {-1, NTCPConnection.REASON_BANNED, NTCPConnection.REASON_SKEW,
                         NTCPConnection.REASON_SIGFAIL};
        for (int r : reasons) {
            String s = InboundEstablishState.verifyFailWords(r);
            assertTrue(s, !s.isEmpty());
            assertTrue(s, !s.contains("()"));
        }
    }
}
