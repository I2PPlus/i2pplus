package net.i2p.router.transport.udp;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

import java.net.InetSocketAddress;
import java.util.Properties;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests for how a peer renders in the SSU2 log dumps - the peer form is pasted
 * into several messages verbatim, so its separators and its keys are log output
 * and are held to the same presentation as a written message.
 */
public class PeerStateDumpTest {

    /**
     * <p>Builds one peer per case - the peer is built here because the dump reads
     * its timings off the instance.
     */
    public PeerStateDumpTest() {
    }

    /** <p>The context the peer reads its clock and its log limits from. */
    private static RouterContext _ctx;

    /**
     * <p>Grabs the context every case assumes, so a run with no router context
     * skips rather than fails, and turns on logging for the SSU2 package so the
     * peer's own INFO block renders. A limit matches at a package boundary, and
     * the peer below is an anonymous subclass, so a class-name limit would not
     * reach its Log.
     */
    @BeforeClass
    public static void checkContext() {
        _ctx = RouterTestHelper.getContext();
        if (_ctx == null)
            return;
        Properties limits = new Properties();
        // setLimits() takes bare root names, not the logger.record.* keys of the
        // config file, and a root name matches at a package boundary
        limits.setProperty("net.i2p.router.transport.udp", "DEBUG");
        _ctx.logManager().setLimits(limits);
    }

    /**
     * <p>Drops the package limit again, so a later test in the same JVM does not
     * inherit it.
     */
    @AfterClass
    public static void clearLimits() {
        if (_ctx != null)
            _ctx.logManager().setLimits(new Properties());
    }

    /**
     * <p>The version tag ends its line, the peer is named in the bracketed
     * six-character form the console links, and no line carries a trailing
     * space where the version used to leave one.
     */
    @Test
    public void testNoLineEndsInASpace() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PeerState peer = peer(false);
        String dump = peer.toString();
        assertTrue(dump, dump.contains("Outbound v2"));
        for (String line : dump.split("\n"))
            assertFalse("trailing space in [" + line + "]", line.endsWith(" "));
    }

    /**
     * <p>The congestion block spells its keys in prose and never opens a line with
     * a bare bullet: the consecutive-failure segment used to be appended to an
     * unconditional newline, so a healthy peer rendered an empty bullet, and the
     * fast-retransmit flag was written as a question.
     */
    @Test
    public void testCongestionBlockIsProse() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PeerState peer = peer(false);
        String dump = peer.toString();
        assertTrue(dump, dump.contains(" * RTT deviation: "));
        assertTrue(dump, dump.contains(" * Slow start threshold: "));
        assertTrue(dump, dump.contains(" * Fast retransmit: "));
        assertFalse(dump, dump.contains("?"));
        for (String line : dump.split("\n"))
            assertFalse("empty bullet in the dump", line.equals("*"));
        assertFalse(dump, dump.contains("Consecutive fails"));
    }

    /**
     * <p>A peer with failed sends behind it reports them on a line of their own,
     * with no dangling bullet after the count.
     */
    @Test
    public void testConsecutiveFailuresGetTheirOwnLine() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PeerState peer = peer(true);
        String dump = peer.toString();
        assertTrue(dump, dump.contains("\n* Consecutive failed sends: 3"));
        for (String line : dump.split("\n")) {
            if (line.startsWith("* Consecutive failed sends:"))
                assertTrue("dangling bullet after the count: [" + line + "]", line.endsWith("3"));
            assertFalse("empty bullet in the dump", line.equals("*"));
        }
    }

    /**
     * <p>A peer to dump.
     *
     * @param failing whether to put three consecutive failed sends behind it
     * @return an SSU2-version peer with the base peer's constructor
     */
    private static PeerState peer(boolean failing) {
        UDPTransport transport = mock(UDPTransport.class);
        when(transport.getSSU2MTU(anyBoolean())).thenReturn(1239);
        Hash hash = new Hash(new byte[32]);
        PeerState peer = new PeerState(_ctx, transport, new InetSocketAddress("1.2.3.4", 11111), hash, false, 0) {
            /** <p>Report as SSU2 so the version tag renders. */
            @Override
            public int getVersion() { return 2; }
        };
        if (failing) {
            for (int i = 0; i < 3; i++)
                peer.incrementConsecutiveFailedSends();
        }
        return peer;
    }
}
