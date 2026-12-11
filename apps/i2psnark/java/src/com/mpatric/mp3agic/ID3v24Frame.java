package com.mpatric.mp3agic;

/** <p>A frame of an ID3v2.4 tag. */
public class ID3v24Frame extends ID3v2Frame {

    /**
     * <p>Reads a frame out of a tag buffer.
     *
     * @param buffer the tag bytes
     * @param offset where the frame starts
     * @throws InvalidDataException if the frame is malformed
     */
    public ID3v24Frame(byte[] buffer, int offset) throws InvalidDataException {
        super(buffer, offset);
    }

    /**
     * <p>Creates a frame from an id and its contents.
     *
     * @param id the four-character frame id
     * @param data the frame's contents
     */
    public ID3v24Frame(String id, byte[] data) {
        super(id, data);
    }

    @Override
    protected void unpackDataLength(byte[] buffer, int offset) {
        dataLength =
                BufferTools.unpackSynchsafeInteger(
                        buffer[offset + DATA_LENGTH_OFFSET],
                        buffer[offset + DATA_LENGTH_OFFSET + 1],
                        buffer[offset + DATA_LENGTH_OFFSET + 2],
                        buffer[offset + DATA_LENGTH_OFFSET + 3]);
    }

    @Override
    protected byte[] packDataLength() {
        return BufferTools.packSynchsafeInteger(dataLength);
    }

    @Override
    public boolean equals(Object obj) {
        if (!(obj instanceof ID3v24Frame)) return false;
        return super.equals(obj);
    }
}
