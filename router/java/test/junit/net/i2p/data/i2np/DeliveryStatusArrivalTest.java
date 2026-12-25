package net.i2p.data.i2np;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

/**
 * <p>Parsing the arrival time out of a delivery status message.
 *
 * <p>The parser used to store whatever eight bytes the peer sent. The writer on this
 * class refuses to send an arrival of zero or less, so a peer that sent one was
 * accepted here and then used as a measurement: a tunnel test reply whose arrival was
 * zero completed as a round trip of "now minus the epoch", and the test period derived
 * from it was nonsense rather than obviously missing.
 *
 * @since 0.9.72+
 */
public class DeliveryStatusArrivalTest {

    /** <p>A wall-clock time in ms, of the size a running router stamps. */
    private static final long NOW = 1767000000000L;

    /**
     * <p>Builds the 12-byte body a delivery status message carries: a four-byte
     * message id followed by an eight-byte arrival time.
     *
     * @param id the message id being reported on
     * @param arrival the arrival time to put on the wire
     * @return the message body, as the wire carries it
     */
    private static byte[] wire(long id, long arrival) {
        byte[] data = new byte[12];
        DataHelper.toLong(data, 0, 4, id);
        DataHelper.toLong8(data, 4, arrival);
        return data;
    }

    /**
     * <p>Parses a body and returns the message it describes.
     *
     * @param id the message id being reported on
     * @param arrival the arrival time to put on the wire
     * @return the parsed message
     * @throws I2NPMessageException if the body is not a delivery status message
     */
    private static DeliveryStatusMessage parse(long id, long arrival) throws I2NPMessageException {
        DeliveryStatusMessage msg = new DeliveryStatusMessage(I2PAppContext.getGlobalContext());
        msg.readMessage(wire(id, arrival), 0, 12, DeliveryStatusMessage.MESSAGE_TYPE);
        return msg;
    }

    /**
     * <p>Builds nothing - the checks are on the message class.
     */
    public DeliveryStatusArrivalTest() {
    }

    /**
     * <p>A real arrival survives the round trip unchanged, in both directions.
     */
    @Test
    public void aPlausibleArrivalParsesAndWrites() throws I2NPMessageException {
        DeliveryStatusMessage msg = parse(7, NOW);
        assertEquals(7, msg.getMessageId());
        assertEquals(NOW, msg.getArrival());
        msg.writeMessageBody(new byte[12], 0);
    }

    /**
     * <p>A zero arrival is rejected, not stored: it is the value a peer that never
     * measured anything would send, and read as an age it is the whole epoch.
     */
    @Test
    public void aZeroArrivalIsRejected() {
        try {
            parse(7, 0);
            fail("zero arrival accepted");
        } catch (I2NPMessageException expected) {
        }
    }

    /**
     * <p>A negative arrival is rejected too. It is what the eight bytes read as when
     * the high bit is set, so a peer sending garbage or a signed value of its own lands
     * here, and an age computed from it comes out negative - a test that finished
     * before it started.
     */
    @Test
    public void aNegativeArrivalIsRejected() {
        try {
            parse(7, -1);
            fail("negative arrival accepted");
        } catch (I2NPMessageException expected) {
        }
        try {
            parse(7, Long.MIN_VALUE);
            fail("high-bit arrival accepted");
        } catch (I2NPMessageException expected) {
        }
    }

    /**
     * <p>The writer refuses the same values the parser refuses, so the two ends cannot
     * disagree about what a delivery status message may carry.
     */
    @Test
    public void theWriterRefusesWhatTheParserRefuses() throws I2NPMessageException {
        DeliveryStatusMessage msg = new DeliveryStatusMessage(I2PAppContext.getGlobalContext());
        msg.setMessageId(7);
        msg.setArrival(0);
        try {
            msg.writeMessageBody(new byte[12], 0);
            fail("zero arrival written");
        } catch (I2NPMessageException expected) {
        }
    }
}
