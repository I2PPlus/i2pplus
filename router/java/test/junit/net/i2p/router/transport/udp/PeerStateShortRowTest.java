package net.i2p.router.transport.udp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.net.InetSocketAddress;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Unit tests for {@link PeerState#toShortString()}, the peer form pasted verbatim
 * into dozens of SSU2 rows.
 * <p>The form used to read {@code Router [hBwvos] * Address: 101.200.181.47:11948 *
 * SSU2 outbound} - 485 of those on a live router in 9h52m. "Router" was a label with
 * no colon, so the row broke the {@code key: value} rule on its first segment, and the
 * last segment was two bare words with no label at all: a reader who did not already
 * know that SSU2 is a transport and outbound is a direction got no fact from it.
 */
public class PeerStateShortRowTest {

    /**
     * <p>Builds one peer per case; the form is a function of the peer's address,
     * version and direction, all set at construction.
     */
    public PeerStateShortRowTest() {
    }

    /** <p>The context the peer reads its clock and its log from. */
    private static RouterContext _ctx;

    /** <p>Grabs the context every case assumes, so a run with no router context skips.</p> */
    @BeforeClass
    public static void checkContext() {
        _ctx = RouterTestHelper.getContext();
    }

    /** <p>No limits were set, so none need clearing.</p> */
    @AfterClass
    public static void clearLimits() {
        _ctx = null;
    }

    /**
     * <p>A peer at a documentation address, reporting SSU2, in the direction asked for.
     *
     * @param inbound true for a peer that established to us
     * @return the peer, never null
     */
    private static PeerState peer(boolean inbound) {
        Assume.assumeTrue(_ctx != null);
        UDPTransport transport = mock(UDPTransport.class);
        PeerState state = new PeerState(_ctx, transport,
                                        new InetSocketAddress("192.0.2.1", 17894),
                                        new Hash(new byte[32]), inbound, 1000) {
            /** <p>Report as SSU2 so the transport segment renders the live form. */
            @Override
            public int getVersion() { return 2; }
        };
        return state;
    }

    /**
     * <p>The router is a labelled segment, {@code Router: [hash]}, the same form every
     * other row uses. The bare {@code Router [hash]} read as a sentence fragment inside
     * a bullet list and left the hash unlabelled.
     */
    @Test
    public void theRouterSegmentCarriesItsColon() {
        String row = peer(false).toShortString();
        assertTrue(row, row.startsWith("Router: ["));
        assertTrue(row, row.contains("] * Address: 192.0.2.1:17894"));
    }

    /**
     * <p>The direction is a labelled segment. As {@code SSU2 outbound} it was two bare
     * words: the reader had to know which was which, and neither could be grepped for by
     * name.
     * <p>The transport is not a segment at all. A peer state's version is fixed by its
     * class and the SSU2 form is the only one the transport establishes, so every row that
     * prints this summary said the same thing: 105 of 105 in one 78-minute window, under a
     * leading {@code [SSU]} tag that names the family already.
     */
    @Test
    public void theDirectionIsLabelledAndTheTransportIsNotPrinted() {
        String row = peer(false).toShortString();
        assertTrue(row, row.contains(" * Direction: Outbound"));
        assertFalse("no bare transport words: " + row, row.contains("* SSU2 outbound"));
        assertFalse("a segment the row cannot vary: " + row, row.contains("Transport"));
    }

    /**
     * <p>A peer that established to us says so - the direction is the fact a caller
     * pasting this form is acting on, and both spellings have to render.
     */
    @Test
    public void anInboundPeerSaysInbound() {
        String row = peer(true).toShortString();
        assertTrue(row, row.contains(" * Direction: Inbound"));
        assertFalse(row, row.contains("Outbound"));
    }

    /**
     * <p>Every segment value opens with a capital, and the form stays on one line: a
     * caller puts it after an arrow or a {@code " * "}, and a form that wraps or
     * paragraph-breaks turns a single row into a block.
     */
    @Test
    public void theFormIsOneLineWithCapitalizedValues() {
        for (boolean inbound : new boolean[] {false, true}) {
            String row = peer(inbound).toShortString();
            assertEquals("one line: " + row, 1, row.split("\n").length);
            for (String segment : row.split(" \\* ")) {
                String value = segment.contains(": ") ? segment.split(": ", 2)[1] : "";
                assertTrue("a labelled segment: " + segment, segment.contains(": "));
                // A value that opens with a letter is prose and opens capitalized; a
                // hash, an address or a number carries no case and is left as it is.
                char first = value.charAt(0);
                assertTrue("a capitalized value: " + segment,
                           !Character.isLetter(first) || Character.isUpperCase(first));
            }
        }
    }
}
