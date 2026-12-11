package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

import org.junit.Test;

/**
 * <p>The Tuner's CPU stage table names the threads it samples by their name stem,
 * so every entry must be the stem the owning transport class actually gives its
 * workers - and every stem a transport class uses must be in the table.
 *
 * <p>The sampler classifies a live thread by {@code name.startsWith(stem)}, and
 * five of the ten stems had drifted from the names at the naming sites: the
 * table said {@code UDPPktHandler} where the handler pool names its threads
 * {@code UDPPktH}, and the three NTCP reader, writer and finisher names where
 * the sites say {@code NTCPRX}, {@code NTCPTX} and {@code NTCPFin}. Those
 * stages matched no live thread, so their CPU rows held no events, and the
 * thread-pool rules that size those pools from stage CPU read an idle transport
 * forever. Each naming site now keeps its stem in a constant, and this test
 * pins the table to exactly those constants. The UDP message-receiver pool is
 * not in the table: SSU2 reassembles and delivers inside the peer state, so
 * that pool has no threads to sample.
 *
 * @since 0.9.72+
 */
public class TunerCpuStageNamesTest {

    /** <p>The classes that name threads the Tuner samples, by stem. */
    private static final String[] OWNERS = {
        "net.i2p.router.transport.udp.PacketHandler",
        "net.i2p.router.transport.udp.PacketPusher",
        "net.i2p.router.transport.udp.EstablishmentManager",
        "net.i2p.router.transport.udp.UDPSender",
        "net.i2p.router.transport.udp.UDPReceiver",
        "net.i2p.router.transport.ntcp.Reader",
        "net.i2p.router.transport.ntcp.Writer",
        "net.i2p.router.transport.ntcp.NTCPSendFinisher",
        "net.i2p.router.transport.ntcp.EventPumper",
    };

    /**
     * <p>JUnit creates one instance per test method; everything under test is
     * static - the Tuner's stage table and the transport classes' name stems.
     */
    public TunerCpuStageNamesTest() {
    }

    /**
     * <p>The Tuner's stage table, as it stands in the class.
     *
     * @return the registered stems, in declaration order
     */
    private static String[] stageTable() {
        try {
            Field f = Tuner.class.getDeclaredField("CPU_STAGES");
            f.setAccessible(true);
            return (String[]) f.get(null);
        } catch (ReflectiveOperationException re) {
            throw new AssertionError("Tuner.CPU_STAGES is not reachable", re);
        }
    }

    /**
     * <p>The stem one transport class gives its worker threads.
     *
     * @param owner the fully qualified class that names those threads
     * @return its {@code THREAD_NAME_PREFIX}
     */
    private static String stemOf(String owner) {
        try {
            Field f = Class.forName(owner).getDeclaredField("THREAD_NAME_PREFIX");
            f.setAccessible(true);
            return (String) f.get(null);
        } catch (ReflectiveOperationException re) {
            throw new AssertionError(owner + " does not name its threads through " +
                                     "a THREAD_NAME_PREFIX constant", re);
        }
    }

    /**
     * <p>The stems the transport classes actually use are exactly the stems the
     * Tuner samples - a stem missing from the table is CPU nobody sees, and an
     * entry no class uses is a stage that matches no thread.
     */
    @Test
    public void stageTableIsExactlyTheTransportStems() {
        Set<String> used = new TreeSet<String>();
        for (String owner : OWNERS)
            used.add(stemOf(owner));
        Set<String> table = new TreeSet<String>(Arrays.asList(stageTable()));
        assertEquals("stems the transports name and stems the Tuner tracks", used, table);
        assertEquals("one table entry per naming site", OWNERS.length, stageTable().length);
    }

    /**
     * <p>Every stem in the table matches the names its threads carry - bare for a
     * singleton thread, and with the pool's {@code .NN} suffix for a pooled
     * one - and resolves to its own entry, not to an earlier entry that happens
     * to prefix it.
     */
    @Test
    public void everyStemResolvesToItsOwnStage() {
        String[] table = stageTable();
        for (String owner : OWNERS) {
            String stem = stemOf(owner);
            int exact = Tuner.stageFor(stem);
            int suffixed = Tuner.stageFor(stem + ".01");
            assertTrue(stem + " matches no stage", exact >= 0);
            assertEquals(stem + " with a pool suffix must resolve to the same stage",
                         exact, suffixed);
            assertEquals(stem + " must resolve to its own entry",
                         stem, table[exact]);
        }
    }

    /**
     * <p>The socket pair names its two threads with a space and a counter, not the
     * pool's dot suffix, and both still resolve.
     */
    @Test
    public void socketThreadNamesResolve() {
        assertEquals(Tuner.stageFor("UDPSender"), Tuner.stageFor("UDPSender 2"));
        assertEquals(Tuner.stageFor("UDPReceiver"), Tuner.stageFor("UDPReceiver 2"));
    }

    /**
     * <p>A stem that is a near-miss of a real one - shorter, or one letter off -
     * matches nothing, so a thread cannot be folded into the wrong stage.
     */
    @Test
    public void nearMissStemsMatchNothing() {
        Set<String> stems = new HashSet<String>();
        for (String owner : OWNERS)
            stems.add(stemOf(owner));
        for (String stem : stems) {
            String shorter = stem.substring(0, stem.length() - 1);
            if (!shorter.isEmpty() && !stems.contains(shorter))
                assertEquals(shorter + " must not match " + stem + "'s stage",
                             -1, Tuner.stageFor(shorter + ".01"));
        }
    }
}
