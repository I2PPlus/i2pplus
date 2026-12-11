package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.stat.StatManager;
import net.i2p.util.Addresses;

/**
 * <p>What the router says about an inbound packet that did not decrypt as a
 * session request, and the counter that carries its rate.
 *
 * <p>The record printed the header type and version as bare integers with no
 * words beside them, and put the sender's address in square brackets - the one
 * bracketed form the console log viewer parses as a hash. The values were not
 * worth reading either: they come out of a trial decryption that is not
 * authenticated, so for a packet that is not SSU2 at all they are keystream
 * garbage. In the last four ring files, 1,135 of these records arrived in 87
 * seconds from over a hundred hosts, and the type values were 108, 20, 130,
 * 119 - none of them a type this router defines.
 *
 * <p>The record went to debug, so the counter is what the stats page has to
 * show, and a counter whose name is not registered is a missing row rather than
 * a zero one.
 *
 * @since 0.9.72+
 */
public class NotSessionRequestReportingTest {

    /**
     * <p>Runs the cases. The line helper is static and takes the header fields
     * directly, so no transport, session or packet is needed.
     */
    public NotSessionRequestReportingTest() {
    }

    /** <p>A host seen in the ring logs, with the port it sent from. */
    private static final String PEER = "88.149.104.43";

    /** <p>The port that host sent from. */
    private static final int PORT = 9559;

    /**
     * <p>The host as the packet handler holds it.
     *
     * @return a direct (address and port) host id
     */
    private static RemoteHostId peer() {
        return new RemoteHostId(Addresses.getIPOnly(PEER), PORT);
    }

    /**
     * <p>A line for a packet whose header decrypted to a token request.
     *
     * @return the line the handler would log
     */
    private static String tokenRequestLine() {
        return PacketHandler.notSessionRequestLine(peer(), 71, SSU2Util.TOKEN_REQUEST_FLAG_BYTE, 4, 0, 0);
    }

    /**
     * <p>A header type this router defines is named in words, and the number stays
     * beside it for grepping.
     */
    @Test
    public void aDefinedTypeIsNamedInWords() {
        String line = tokenRequestLine();
        assertTrue(line, line.contains("* Type: Token Request (10)"));
    }

    /**
     * <p>Every type this router defines has words, including the three SSU2-only
     * ones the SSU 1 payload names do not cover.
     */
    @Test
    public void everyDefinedTypeHasWords() {
        int[] types = {SSU2Util.SESSION_REQUEST_FLAG_BYTE, SSU2Util.SESSION_CREATED_FLAG_BYTE,
                       SSU2Util.SESSION_CONFIRMED_FLAG_BYTE, UDPPacket.PAYLOAD_TYPE_RELAY_REQUEST,
                       UDPPacket.PAYLOAD_TYPE_RELAY_RESPONSE, UDPPacket.PAYLOAD_TYPE_RELAY_INTRO,
                       SSU2Util.DATA_FLAG_BYTE, SSU2Util.PEER_TEST_FLAG_BYTE,
                       UDPPacket.PAYLOAD_TYPE_SESSION_DESTROY, SSU2Util.RETRY_FLAG_BYTE,
                       SSU2Util.TOKEN_REQUEST_FLAG_BYTE, SSU2Util.HOLE_PUNCH_FLAG_BYTE};
        for (int type : types) {
            String words = SSU2Util.headerTypeToString(type);
            assertNotNull("type " + type, words);
            assertTrue("type " + type + " -> " + words, words.length() > 3);
            assertFalse("type " + type + " -> " + words, words.toLowerCase().contains("unknown"));
        }
    }

    /**
     * <p>A type from a garbage trial decryption is not guessed at: the line says it
     * is not a defined type and still carries the value.
     */
    @Test
    public void anUndefinedTypeIsNotGuessedAt() {
        String line = PacketHandler.notSessionRequestLine(peer(), 71, 108, 126, 0, 0);
        assertTrue(line, line.contains("* Type: Not a defined type (108)"));
        assertTrue(line, line.contains("* Version: 126"));
    }

    /**
     * <p>The values outside the defined range have no words, so a caller cannot
     * print a name that the byte does not carry.
     */
    @Test
    public void valuesOutsideTheDefinedRangeHaveNoWords() {
        for (int type : new int[] {-1, 12, 108, 126, 255}) {
            assertTrue("type " + type, SSU2Util.headerTypeToString(type) == null);
        }
    }

    /**
     * <p>The sender is named as an address and port, with no brackets of our own:
     * brackets are reserved for the hashes the log viewer links, and the old
     * line wrapped this value in them.
     */
    @Test
    public void theAddressCarriesNoBracketsOfOurOwn() {
        String line = tokenRequestLine();
        assertTrue(line, line.contains("* From: " + PEER + ':' + PORT));
        assertFalse(line, line.contains("["));
        assertFalse(line, line.contains("]"));
    }

    /**
     * <p>An IPv6 sender is rendered by the house formatter, brackets and all, and
     * the handler adds nothing around it.
     */
    @Test
    public void anIPv6SenderIsPassedThroughTheHouseFormatter() {
        RemoteHostId six = new RemoteHostId(Addresses.getIPOnly("2001:db8:85a3:0:0:0:8a2e:370"), 51337);
        String line = PacketHandler.notSessionRequestLine(six, 1400, 108, 126, 0, 0);
        assertTrue(line, line.contains("* From: " + six));
    }

    /**
     * <p>The packet length is a measurement, so it carries its unit.
     */
    @Test
    public void theSizeCarriesItsUnit() {
        String line = tokenRequestLine();
        assertTrue(line, line.contains("* Size: 71 bytes"));
    }

    /**
     * <p>The network id is printed only when it is not ours - the one case where it
     * is the reason the packet was refused. A matching id is a value the reader
     * cannot learn anything from.
     */
    @Test
    public void theNetworkIdAppearsOnlyWhenItIsNotOurs() {
        String same = PacketHandler.notSessionRequestLine(peer(), 71, 10, 4, 0, 0);
        assertFalse(same, same.contains("Network ID"));
        String other = PacketHandler.notSessionRequestLine(peer(), 71, 10, 4, 2, 0);
        assertTrue(other, other.contains("* Network ID: 2"));
    }

    /**
     * <p>A sender with no address is named as such rather than printed as the word
     * null.
     */
    @Test
    public void aSenderWithNoAddressIsNamed() {
        String line = PacketHandler.notSessionRequestLine(null, 71, 10, 4, 0, 0);
        assertTrue(line, line.contains("* From: no address"));
        assertFalse(line, line.contains("null"));
    }

    /**
     * <p>One arrow, pointing at what the router does next, and no arrow left
     * dangling at the end of a line.
     */
    @Test
    public void theArrowPointsAtWhatHappensNext() {
        String line = tokenRequestLine();
        String[] parts = line.split("\n");
        assertEquals(line, 1, parts[0].split("->", -1).length - 1);
        assertTrue(parts[0], parts[0].contains("-> Trying a token request"));
        for (String part : parts) {
            assertFalse(part, part.endsWith("->"));
        }
    }

    /**
     * <p>Every emitted line fits the log budget, for an IPv4 and an IPv6 sender.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String[] lines = {tokenRequestLine(),
                          PacketHandler.notSessionRequestLine(new RemoteHostId(
                              Addresses.getIPOnly("2001:db8:85a3:0:0:0:8a2e:370"), 51337),
                              1400, 108, 126, 2, 0)};
        for (String line : lines) {
            String[] parts = line.split("\n");
            assertEquals(line, 3, parts.length);
            for (String part : parts) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
            }
        }
    }

    /**
     * <p>The counter the write site names is registered, or the write is dropped
     * silently and the stats page loses the row.
     */
    @Test
    public void theCounterIsRegistered() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        PacketHandler.registerStats(stats);
        assertNotNull(PacketHandler.STAT_NOT_SESSION_REQUEST + " must be registered",
                      stats.getRate(PacketHandler.STAT_NOT_SESSION_REQUEST));
    }

    /**
     * <p>A write to the registered counter is counted, so the rate survives the
     * record moving to debug.
     */
    @Test
    public void theCounterHoldsTheWrite() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        PacketHandler.registerStats(stats);
        stats.addRateData(PacketHandler.STAT_NOT_SESSION_REQUEST, 1);
        assertEquals(1, stats.getRate(PacketHandler.STAT_NOT_SESSION_REQUEST).getLifetimeEventCount());
    }

    /**
     * <p>The counter carries a description that says what is being counted - the
     * stats page shows the description, and a reader has no source open.
     */
    @Test
    public void theCounterCarriesADescription() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        PacketHandler.registerStats(stats);
        String desc = stats.getRate(PacketHandler.STAT_NOT_SESSION_REQUEST).getDescription();
        assertTrue(desc, desc.length() > 30);
        assertTrue(desc, desc.toLowerCase().contains("session request"));
    }
}
