package com.mpatric.mp3agic;

import java.io.UnsupportedEncodingException;
import java.util.Locale;

/** <p>A picture frame in the older APIC layout. */
public class ID3v2ObseletePictureFrameData extends ID3v2PictureFrameData {

    /**
     * <p>Starts an empty picture frame.
     *
     * @param unsynchronisation whether the frame is unsynchronised
     */
    public ID3v2ObseletePictureFrameData(boolean unsynchronisation) {
        super(unsynchronisation);
    }

    /**
     * <p>Makes a picture frame from its parts.
     *
     * @param unsynchronisation whether the frame is unsynchronised
     * @param mimeType the image type, e.g. image/png
     * @param pictureType what the picture shows, per the ID3 spec
     * @param description a short caption, may be null
     * @param imageData the image itself
     */
    public ID3v2ObseletePictureFrameData(
            boolean unsynchronisation,
            String mimeType,
            byte pictureType,
            EncodedText description,
            byte[] imageData) {
        super(unsynchronisation, mimeType, pictureType, description, imageData);
    }

    /**
     * <p>Reads a picture frame from the bytes of a tag.
     *
     * @param unsynchronisation whether the frame is unsynchronised
     * @param bytes the frame's bytes
     * @throws InvalidDataException if the bytes are not a valid frame
     */
    public ID3v2ObseletePictureFrameData(boolean unsynchronisation, byte[] bytes)
            throws InvalidDataException {
        super(unsynchronisation, bytes);
    }

    @Override
    protected void unpackFrameData(byte[] bytes) throws InvalidDataException {
        String filetype;
        try {
            filetype = BufferTools.byteBufferToString(bytes, 1, 3);
        } catch (UnsupportedEncodingException e) {
            filetype = "unknown";
        }
        // ROOT: the tag's format field is ASCII ("JPG", "GIF"), and a default locale
        // that folds an ASCII letter outside ASCII makes "GIF" into "gıf" in Turkish
        // and yields a MIME type with a non-ASCII subtype.
        mimeType = "image/" + filetype.toLowerCase(Locale.ROOT);
        pictureType = bytes[4];
        int marker = BufferTools.indexOfTerminatorForEncoding(bytes, 5, bytes[0]);
        if (marker >= 0) {
            description = new EncodedText(bytes[0], BufferTools.copyBuffer(bytes, 5, marker - 5));
            marker += description.getTerminator().length;
        } else {
            description = new EncodedText(bytes[0], "");
            marker = 1;
        }
        imageData = BufferTools.copyBuffer(bytes, marker, bytes.length - marker);
    }
}
