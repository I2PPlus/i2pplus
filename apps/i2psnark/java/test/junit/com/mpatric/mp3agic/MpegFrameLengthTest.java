package com.mpatric.mp3agic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The byte length a frame header reports.
 * <p>The length was worked out in a long and cast back to the int the method returns, which
 * reads as a value that could wrap. It cannot: both operands come from the header's own tables,
 * and the largest product they allow is 144000 times 448. This walks every header the parser
 * accepts and pins the length it reports against the same formula carried out in a long, so a
 * table that ever grows past what an int holds shows up here instead of as a negative frame
 * length in the file walk.
 *
 * @since 0.9.72+
 */
public class MpegFrameLengthTest {

    /** <p>Version bits for MPEG-1. */
    private static final int V1 = 3;
    /** <p>Version bits for MPEG-2. */
    private static final int V2 = 2;
    /** <p>Version bits for MPEG-2.5. */
    private static final int V25 = 0;

    /** <p>Layer bits for Layer III. */
    private static final int L3 = 1;
    /** <p>Layer bits for Layer II. */
    private static final int L2 = 2;
    /** <p>Layer bits for Layer I. */
    private static final int L1 = 3;

    /**
     * <p>A fixture group for the frame header parser; it holds no state.
     *
     * @since 0.9.72+
     */
    public MpegFrameLengthTest() {}

    /**
     * <p>Every header the parser accepts reports the length the format specifies, computed here
     * in a long, and reports it as a positive number a file walk can advance by. The walk moves
     * on by this many bytes, so a length that wrapped negative or landed past the end of an int
     * stops it reading anything at all.
     */
    @Test
    public void everyAcceptedHeaderReportsTheSpecifiedLength() {
        int[] versions = new int[] {V1, V2, V25};
        int[] layers = new int[] {L1, L2, L3};
        int accepted = 0;
        long largest = 0;
        for (int version : versions) {
            for (int layer : layers) {
                for (int bitrate = 1; bitrate <= 14; bitrate++) {
                    for (int sample = 0; sample <= 2; sample++) {
                        for (int pad = 0; pad <= 1; pad++) {
                            MpegFrame frame = header(version, layer, bitrate, sample, pad);
                            if (frame == null) {
                                continue;
                            }
                            accepted++;
                            long specified = specifiedLength(frame, layer, pad);
                            int reported = frame.getLengthInBytes();
                            assertEquals("bitrate " + frame.getBitrate() + " sample " +
                                         frame.getSampleRate() + " pad " + pad,
                                         specified, reported);
                            assertTrue("length " + reported, reported > 0);
                            if (specified > largest) {
                                largest = specified;
                            }
                        }
                    }
                }
            }
        }
        assertTrue("the walk found no headers to check", accepted > 100);
        // the largest frame any header in the tables names is Layer I at the top bitrate and the
        // bottom sample rate; it is nowhere near the int that holds it
        assertTrue("largest frame is " + largest + " bytes", largest < 100_000);
    }

    /**
     * <p>The length the format specifies for a frame, carried out in a long.
     *
     * @param frame the frame the header parsed to, for its bitrate and sample rate as the tables
     *              resolved them
     * @param layer the layer bits from the header
     * @param pad the padding bit from the header
     * @return the frame length in bytes
     */
    private static long specifiedLength(MpegFrame frame, int layer, int pad) {
        long perSecond = layer == L1 ? 48000L : 144000L;
        long padding = pad == 0 ? 0 : (layer == L1 ? 4 : 1);
        return (perSecond * frame.getBitrate()) / frame.getSampleRate() + padding;
    }

    /**
     * <p>A header, or null if the parser rejects this combination.
     *
     * @param version the version bits
     * @param layer the layer bits
     * @param bitrate the bitrate index
     * @param sample the sample rate index
     * @param pad the padding bit
     * @return the frame, null if the header is not valid
     */
    private static MpegFrame header(int version, int layer, int bitrate, int sample, int pad) {
        try {
            return frame(version, layer, bitrate, sample, pad);
        } catch (InvalidDataException ide) {
            return null;
        }
    }

    /**
     * <p>A frame from the four header bytes that name it.
     *
     * @param version the version bits
     * @param layer the layer bits
     * @param bitrate the bitrate index
     * @param sample the sample rate index
     * @param pad the padding bit
     * @return the frame the header describes
     * @throws InvalidDataException if this combination is not one the format allows
     */
    private static MpegFrame frame(int version, int layer, int bitrate, int sample,
                                   int pad) throws InvalidDataException {
        byte b2 = (byte) (0xE0 | (version << 3) | (layer << 1) | 1);
        byte b3 = (byte) ((bitrate << 4) | (sample << 2) | (pad << 1));
        return new MpegFrame((byte) 0xFF, b2, b3, (byte) 0x00);
    }
}
