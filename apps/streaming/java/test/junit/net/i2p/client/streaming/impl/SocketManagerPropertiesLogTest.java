package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Properties;

import org.junit.Test;

/**
 * <p>Tests the property half of the socket-manager creation row. An application
 * such as I2PSnark hands the manager the router's whole config, and printing it
 * cost 1,849 continuation lines across 12 managers in 75 minutes, one line of
 * it 1,393 columns wide - so only the keys that can change what this manager
 * does belong in the row, and they keep their config spelling and a stable
 * order.
 *
 * @since 0.9.72+
 */
public class SocketManagerPropertiesLogTest {

    /**
     * <p>No properties at all, or none in the streaming namespace, add nothing to
     * the row - the manager runs on its defaults.
     */
    @Test
    public void nothingStreamingAddsNoSegments() {
        assertEquals("", I2PSocketManagerFull.clientProperties(null));
        Properties props = new Properties();
        props.setProperty("router.sharePercentage", "80");
        props.setProperty("i2np.udp.port", "12345");
        props.setProperty("routerconsole.theme", "dark");
        assertEquals("", I2PSocketManagerFull.clientProperties(props));
    }

    /**
     * <p>A streaming key is kept with its full config spelling so a reader can
     * grep it in router.config, and the rest of the set is left out.
     */
    @Test
    public void onlyStreamingKeysAreKept() {
        Properties props = new Properties();
        props.setProperty("i2p.streaming.profile", "1");
        props.setProperty("router.sharePercentage", "80");
        props.setProperty("i2np.bandwidth.inboundKBytesPerSecond", "117137");
        String row = I2PSocketManagerFull.clientProperties(props);
        assertTrue("[" + row + "]", row.contains("i2p.streaming.profile: 1"));
        assertFalse("[" + row + "]", row.contains("sharePercentage"));
        assertFalse("[" + row + "]", row.contains("bandwidth"));
    }

    /**
     * <p>Keys are ordered, so two managers built from one property set write the
     * same row and a row can be compared against the one before it.
     */
    @Test
    public void keysAreOrdered() {
        Properties props = new Properties();
        props.setProperty("i2p.streaming.maxTotalConnsPerMinute", "1024");
        props.setProperty("i2p.streaming.answerPings", "false");
        props.setProperty("i2p.streaming.profile", "1");
        String row = I2PSocketManagerFull.clientProperties(props);
        int answer = row.indexOf("answerPings");
        int max = row.indexOf("maxTotalConnsPerMinute");
        int profile = row.indexOf("profile");
        assertTrue("[" + row + "]", answer >= 0 && answer < max && max < profile);
    }

    /**
     * <p>The keys land on their own continuation lines rather than being glued
     * onto the row ahead of them, and no line of a wide set runs past the
     * log's width.
     */
    @Test
    public void segmentsLandOnContinuationLines() {
        Properties props = new Properties();
        for (int i = 0; i < 40; i++) {
            props.setProperty("i2p.streaming.key" + i, "value-" + i);
        }
        String row = I2PSocketManagerFull.clientProperties(props);
        assertTrue("[" + row + "]", row.startsWith("\n* "));
        for (String line : row.split("\n")) {
            assertTrue("[" + line.length() + " " + line + "]", line.length() <= 100);
        }
    }

    /**
     * <p>A property whose value is not a string is not a value a reader can grep
     * in router.config, so it is left out rather than rendered through
     * {@code toString()}.
     */
    @Test
    public void nonStringValuesAreLeftOut() {
        Properties props = new Properties();
        props.put("i2p.streaming.notAString", Integer.valueOf(7));
        props.setProperty("i2p.streaming.profile", "1");
        String row = I2PSocketManagerFull.clientProperties(props);
        assertTrue("[" + row + "]", row.contains("i2p.streaming.profile: 1"));
        assertFalse("[" + row + "]", row.contains("notAString"));
    }
}
