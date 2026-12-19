package net.i2p.router.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Locale;

import org.junit.Test;

/**
 * <p>Tests for the unit base and decimal places one stat is rendered with.
 *
 * <p>The production symptom this pins down: the base was decided here and then never
 * handed to rrd4j, which scales the axis labels and the legend's unit suffix by its own
 * base and stays at 1000 until something sets it. A {@code bw.sendRate} graph therefore
 * printed a "K" for a thousand bytes on the axis while the table a few pixels below it
 * divided the same counter by 1024 - two figures naming one traffic, meaning different
 * quantities. The second defect is in the other direction: a queue's "size" is a count
 * of what is queued, and reading the word "size" put it on the byte scale.
 *
 * <p>Everything under test is static and free of router context, RRD files and clocks.
 */
public class GraphRendererUnitBaseDecisionTest {

    /** <p>The base a byte figure scales by, the scale the counters and tables use. */
    private static final int BINARY = 1024;
    /** <p>The base a count, a time or a percentage scales by. */
    private static final int DECIMAL = 1000;

    /**
     * <p>Runs the cases; the renderer holds nothing between them, so each one asks about
     * one stat name and gets an answer of its own.
     */
    public GraphRendererUnitBaseDecisionTest() {
    }

    ///////////// named metadata: bytes

    /**
     * <p>Every stat the console knows holds bytes is scaled by 1024, so the "K" on its
     * axis is the same thousand the bandwidth page prints beside it.
     */
    @Test
    public void testByteStatsScaleBy1024() {
        String[] byteStats = {"bw.sendRate", "bw.recvRate", "bw.sendBps", "bw.receiveBps",
                              "router.memoryUsed", "router.memoryMax", "router.byteCacheSize",
                              "tunnel.participatingBytesIn", "tunnel.participatingBytesOut",
                              "tunnel.participatingBytesDropped",
                              "tunnel.participating InBps", "tunnel.participating OutBps",
                              "ntcp.sentBytes", "ntcp.receivedBytes",
                              "ssu.sentBytes", "ssu.receivedBytes",
                              "transport.sentBytes.data", "transport.receivedBytes.build",
                              "transport.expiredBytesOnQueueData",
                              "udp.receivePacketSize",
                              "stream.con.sendDroppedBytes", "stream.con.lifetimeBytesSent",
                              "stream.con.lifetimeDupBytesSent"};
        for (String name : byteStats) {
            assertEquals(name, BINARY, GraphRenderer.metaFor(name, false).base);
        }
    }

    /**
     * <p>A byte figure keeps two decimals, whether its metadata is named or the name was
     * matched by the fallback: two byte graphs on the same page must not print different
     * precision for the same kind of number.
     */
    @Test
    public void testByteStatsKeepTwoDecimals() {
        GraphRenderer.StatMeta named = GraphRenderer.metaFor("bw.sendRate", false);
        GraphRenderer.StatMeta matched = GraphRenderer.metaFor("[some.i2p] InBps", false);
        assertFalse(named.noDecimalPlace);
        assertFalse(matched.noDecimalPlace);
        assertEquals(named.singleDecimalPlace, matched.singleDecimalPlace);
    }

    ///////////// named metadata: counts, times, percentages

    /** <p>A count of things scales by 1000, where the SI step is what the number means. */
    @Test
    public void testCountsScaleBy1000() {
        String[] counts = {"router.activePeers", "router.uptime", "tunnel.participatingTunnels",
                           "jobQueue.jobs", "netDb.knownRouters", "tunnel.buildBanHit"};
        for (String name : counts) {
            assertEquals(name, DECIMAL, GraphRenderer.metaFor(name, false).base);
        }
    }

    /**
     * <p>A queue's size is a count of what is queued, not a number of bytes. Reading the
     * word "size" as a byte quantity is the defect on this side.
     */
    @Test
    public void testAQueueSizeIsACountNotBytes() {
        GraphRenderer.StatMeta ntcp = GraphRenderer.metaFor("ntcp.sendFinisher.queueSize", false);
        GraphRenderer.StatMeta rdns = GraphRenderer.metaFor("rdns.executor.queueSize", false);
        assertEquals(DECIMAL, ntcp.base);
        assertEquals(DECIMAL, rdns.base);
        assertTrue(ntcp.noDecimalPlace);
        assertTrue(rdns.noDecimalPlace);
    }

    /** <p>An unnamed queue size gets the same answer as the named ones. */
    @Test
    public void testAnUnnamedQueueSizeIsACountToo() {
        GraphRenderer.StatMeta meta = GraphRenderer.metaFor("some.executor.queueSize", false);
        assertEquals(DECIMAL, meta.base);
        assertTrue(meta.noDecimalPlace);
    }

    /** <p>A count is a whole number of things, so it carries no decimal place. */
    @Test
    public void testCountsCarryNoDecimalPlace() {
        assertTrue(GraphRenderer.metaFor("router.activePeers", false).noDecimalPlace);
        assertTrue(GraphRenderer.metaFor("some.peerCount", false).noDecimalPlace);
    }

    ///////////// the name-matching fallback

    /** <p>An undescribed byte rate is still bytes, and still scales by 1024. */
    @Test
    public void testFallbackScalesByteRatesBy1024() {
        String[] byteRates = {"[skank.i2p] InBps", "[some.i2p] OutBps", "some.thing.bytesPerSecond",
                              "some.bandwidth.figure", "some.b/s.figure", "some.memoryUsed"};
        for (String name : byteRates) {
            assertEquals(name, BINARY, GraphRenderer.metaFor(name, false).base);
        }
    }

    /** <p>An undescribed count scales by 1000 and drops its decimal place. */
    @Test
    public void testFallbackScalesCountsBy1000() {
        String[] counts = {"some.executor.threads", "some.activeConnections", "some.latencySamples"};
        for (String name : counts) {
            GraphRenderer.StatMeta meta = GraphRenderer.metaFor(name, false);
            assertEquals(name, DECIMAL, meta.base);
            assertTrue(name, meta.noDecimalPlace);
        }
    }

    /** <p>A percentage is a ratio, not a quantity of anything, and prints no decimals. */
    @Test
    public void testPercentagesPrintNoDecimals() {
        GraphRenderer.StatMeta meta = GraphRenderer.metaFor("some.thing.percent", false);
        assertEquals(DECIMAL, meta.base);
        assertTrue(meta.noDecimalPlace);
    }

    /**
     * <p>A graph of events plots columns of counts, not the stat's own values, so a stat
     * the fallback describes keeps the decimal scale whatever it measures. A stat with
     * named metadata is the exception: what was written down about it wins, and for the
     * byte stats what was written down is 1024.
     */
    @Test
    public void testAnEventGraphScalesBy1000WhateverTheStatIs() {
        assertEquals(DECIMAL, GraphRenderer.metaFor("some.memoryUsed", true).base);
        assertEquals(DECIMAL, GraphRenderer.metaFor("[some.i2p] InBps", true).base);
        assertEquals(BINARY, GraphRenderer.metaFor("router.memoryUsed", true).base);
    }

    /**
     * <p>The name is folded as ASCII, not as the machine's locale: under a Turkish locale
     * an upper-case I folds to a dotless ı, so a name carrying "BYTES" would stop matching
     * the byte keywords and a byte graph would pick up the count scale.
     */
    @Test
    public void testTheFoldIgnoresTheMachineLocale() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            assertEquals(BINARY, GraphRenderer.metaFor("some.TRANSPORT.BYTES", false).base);
            assertEquals(BINARY, GraphRenderer.metaFor("some.SENTBYTES", false).base);
        } finally {
            Locale.setDefault(saved);
        }
    }
}
