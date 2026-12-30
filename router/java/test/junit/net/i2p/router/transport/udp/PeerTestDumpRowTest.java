package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import java.net.InetAddress;
import java.util.List;

import net.i2p.data.Hash;

import org.junit.Test;

import net.i2p.router.transport.udp.PeerTestState.Role;

/**
 * <p>Unit tests for {@link PeerTestState#toString()}, the state block appended to the
 * rows that report a peer test failing.
 * <p>On a live router the block ran to 160 columns and read {@code * PeerTest
 * 2673253689 [IPv4] started Dec 30, 2026, 2:47 AM as ALICE [Alice:  LOCAL:
 * /109.152.63.208:17616] [Auhqs-] [from Charlie: /109.152.63.208:0] [Bob: ...}. The
 * brackets held an address family and two addresses rather than hashes, so the log
 * viewer turned them into broken links and left the one real hash dead text; the ages
 * were bare counts of milliseconds ({@code Received from Bob after 425}); the parts were
 * joined with {@code ; }, which is not a house separator; and Bob's whole multi-line
 * peer dump sat inside one pair of brackets, so everything after it landed on the dump's
 * own last line.
 */
public class PeerTestDumpRowTest {

    /**
     * <p>Runs the cases; the block is rendered from the state it is built with, so no
     * transport, peer or router is needed.
     */
    public PeerTestDumpRowTest() {
    }

    /** <p>How long an emitted line may run, per the house logging rules. */
    private static final int LINE_LIMIT = 100;

    /** <p>An arbitrary start time for the test the block describes. */
    private static final long BEGIN = 1_700_000_000_000L;

    /**
     * <p>A fully populated test state: Alice reported an address, Charlie answered from
     * another one, and every timing the block carries has fired.
     *
     * @return the state, never null
     */
    private static PeerTestState fullState() {
        PeerTestState state = new PeerTestState(Role.ALICE, null, false, 2_967_244_901L, BEGIN);
        try {
            state.setAlice(InetAddress.getByName("198.51.100.7"), 17616, new Hash(new byte[32]));
            state.setAliceIPFromCharlie(InetAddress.getByName("198.51.100.7"));
            state.setAlicePortFromCharlie(54453);
            state.setCharlie(InetAddress.getByName("203.0.113.9"), 4117, new Hash(new byte[32]));
        } catch (java.net.UnknownHostException uhe) {
            // documentation addresses from RFC 5737, they always parse
            throw new AssertionError(uhe);
        }
        state.setLastSendTime(BEGIN + 425);
        state.setSendAliceTime(BEGIN + 100);
        state.setReceiveAliceTime(BEGIN + 900);
        state.setReceiveBobTime(BEGIN + 425);
        state.setSendCharlieTime(BEGIN + 1500);
        state.setReceiveCharlieTime(BEGIN + 62_000);
        state.incrementPacketsRelayed();
        return state;
    }

    /**
     * <p>No part of the block is joined with {@code ; } - the house separator between
     * segments is {@code * }, and a semicolon run of six clauses hid the one value that
     * said which leg of the test stopped answering.
     */
    @Test
    public void noSegmentIsJoinedWithASemicolon() {
        String block = fullState().toString();
        assertFalse("a semicolon separator: " + block, block.contains("; "));
    }

    /**
     * <p>No emitted line runs past the column limit. The block used to be one 160-column
     * run after its first line.
     */
    @Test
    public void noEmittedLineRunsPastTheColumnLimit() {
        for (String emitted : fullState().toString().split("\n")) {
            assertTrue("over " + LINE_LIMIT + " (" + emitted.length() + "): " + emitted,
                       emitted.length() <= LINE_LIMIT);
        }
    }

    /**
     * <p>An age carries the unit the house formatter supplies. "after 425" is not a
     * duration, and the reader has no clock to divide it by.
     */
    @Test
    public void everyAgeCarriesItsUnit() {
        String block = fullState().toString();
        assertTrue(block, block.contains("Last send after: 425ms"));
        assertTrue(block, block.contains("Received from Alice after: 900ms"));
        assertTrue(block, block.contains("Received from Bob after: 425ms"));
        assertTrue(block, block.contains("Received from Charlie after: 62s"));
        // the old form printed the millisecond count with no unit at all
        assertFalse(block, block.contains("after 425"));
        assertFalse(block, block.contains("after 900"));
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("after: (\\S+)").matcher(block);
        int ages = 0;
        while (m.find()) {
            ages++;
            assertTrue("an age with no unit: " + m.group(1), m.group(1).matches("\\d+(ms|s|m|h|d)"));
        }
        assertTrue("no ages rendered", ages >= 4);
    }

    /**
     * <p>Brackets are reserved for hashes, and a truncated hash is always bracketed: the
     * console linkifier parses only those forms. An address or an address family inside
     * brackets renders as a broken link and buries the router hashes that should link.
     */
    @Test
    public void bracketsHoldHashesAndNothingElse() {
        String block = fullState().toString();
        List<String> bracketed = new java.util.ArrayList<>(4);
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("\\[([^\\]]*)]").matcher(block);
        while (m.find())
            bracketed.add(m.group(1));
        assertTrue("no hashes at all: " + block, !bracketed.isEmpty());
        for (String inside : bracketed) {
            assertTrue("not a 6-character router hash: [" + inside + "]",
                       inside.length() == 6);
        }
        assertFalse("an address in brackets: " + block, block.contains("[Alice:"));
        assertFalse("a family in brackets: " + block, block.contains("[IPv4]"));
    }

    /**
     * <p>Every segment carries its key, so the block says what each value is. The old
     * form labelled nothing: "started", "as ALICE" and "previous:" were prose glued
     * between bracketed groups.
     */
    @Test
    public void everySegmentIsLabelled() {
        String block = fullState().toString();
        assertTrue(block, block.startsWith("\n* Peer test: 2967244901"));
        assertTrue(block, block.contains(" * Family: IPv4"));
        assertTrue(block, block.contains(" * Role: ALICE"));
        assertTrue(block, block.contains(" * Started: "));
        assertTrue(block, block.contains("\n* Alice: us at 198.51.100.7:17616"));
        assertTrue(block, block.contains("\n* Alice as Charlie reported her: 198.51.100.7:54453"));
        assertTrue(block, block.contains("\n* Bob: us"));
        assertTrue(block, block.contains("\n* Charlie: 203.0.113.9:4117"));
        assertTrue(block, block.contains(" * Packets relayed: 1"));
    }

    /**
     * <p>An address is written the way the rest of the log writes one. An
     * {@code InetAddress} renders with a leading slash, which reads as part of the
     * address.
     */
    @Test
    public void anAddressCarriesNoLeadingSlash() {
        String block = fullState().toString();
        assertFalse("a slash before the address: " + block, block.contains(": /"));
        assertFalse(block, block.contains(":/"));
    }

    /**
     * <p>A test this router is not a part of still renders: Bob is a peer with a session
     * of his own, and the block names him by hash rather than nesting his entire peer
     * dump - which is multi-line, so the text after it used to land on the dump's last
     * line.
     */
    @Test
    public void aPeerBobIsNamedByHashNotByHisWholeDump() {
        PeerTestState state = new PeerTestState(Role.BOB, null, true, 42L, BEGIN);
        String block = state.toString();
        assertTrue(block, block.contains(" * Family: IPv6"));
        assertTrue(block, block.contains("\n* Bob: us"));
        for (String emitted : block.split("\n")) {
            assertTrue("over " + LINE_LIMIT + " (" + emitted.length() + "): " + emitted,
                       emitted.length() <= LINE_LIMIT);
        }
    }
}
