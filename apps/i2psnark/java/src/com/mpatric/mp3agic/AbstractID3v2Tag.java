package com.mpatric.mp3agic;

import java.io.UnsupportedEncodingException;
import java.util.*;

/** <p>Abstract base class for ID3v2 tags. */
public abstract class AbstractID3v2Tag implements ID3v2 {

    /** <p>Image frame ID. */
    public static final String ID_IMAGE = "APIC";

    /** <p>Encoder frame ID. */
    public static final String ID_ENCODER = "TENC";

    /** <p>URL frame ID. */
    public static final String ID_URL = "WXXX";

    /** <p>Artist URL frame ID. */
    public static final String ID_ARTIST_URL = "WOAR";

    /** <p>Commercial URL frame ID. */
    public static final String ID_COMMERCIAL_URL = "WCOM";

    /** <p>Copyright URL frame ID. */
    public static final String ID_COPYRIGHT_URL = "WCOP";

    /** <p>Audio file URL frame ID. */
    public static final String ID_AUDIOFILE_URL = "WOAF";

    /** <p>Audio source URL frame ID. */
    public static final String ID_AUDIOSOURCE_URL = "WOAS";

    /** <p>Radio station URL frame ID. */
    public static final String ID_RADIOSTATION_URL = "WORS";

    /** <p>Payment URL frame ID. */
    public static final String ID_PAYMENT_URL = "WPAY";

    /** <p>Publisher URL frame ID. */
    public static final String ID_PUBLISHER_URL = "WPUB";

    /** <p>Copyright frame ID. */
    public static final String ID_COPYRIGHT = "TCOP";

    /** <p>Original artist frame ID. */
    public static final String ID_ORIGINAL_ARTIST = "TOPE";

    /** <p>BPM frame ID. */
    public static final String ID_BPM = "TBPM";

    /** <p>Composer frame ID. */
    public static final String ID_COMPOSER = "TCOM";

    /** <p>Publisher frame ID. */
    public static final String ID_PUBLISHER = "TPUB";

    /** <p>Comment frame ID. */
    public static final String ID_COMMENT = "COMM";

    /** <p>Text lyrics frame ID. */
    public static final String ID_TEXT_LYRICS = "USLT";

    /** <p>Genre frame ID. */
    public static final String ID_GENRE = "TCON";

    /** <p>Year frame ID. */
    public static final String ID_YEAR = "TYER";

    /** <p>Date frame ID. */
    public static final String ID_DATE = "TDAT";

    /** <p>Album frame ID. */
    public static final String ID_ALBUM = "TALB";

    /** <p>Title frame ID. */
    public static final String ID_TITLE = "TIT2";

    /** <p>Key frame ID. */
    public static final String ID_KEY = "TKEY";

    /** <p>Artist frame ID. */
    public static final String ID_ARTIST = "TPE1";

    /** <p>Album artist frame ID. */
    public static final String ID_ALBUM_ARTIST = "TPE2";

    /** <p>Track frame ID. */
    public static final String ID_TRACK = "TRCK";

    /** <p>Part of set frame ID. */
    public static final String ID_PART_OF_SET = "TPOS";

    /** <p>Compilation frame ID. */
    public static final String ID_COMPILATION = "TCMP";

    /** <p>Chapter table of contents frame ID. */
    public static final String ID_CHAPTER_TOC = "CTOC";

    /** <p>Chapter frame ID. */
    public static final String ID_CHAPTER = "CHAP";

    /** <p>Grouping frame ID. */
    public static final String ID_GROUPING = "TIT1";

    /** <p>Rating frame ID. */
    public static final String ID_RATING = "POPM";

    /** <p>Obsolete image frame ID. */
    public static final String ID_IMAGE_OBSELETE = "PIC";

    /** <p>Obsolete encoder frame ID. */
    public static final String ID_ENCODER_OBSELETE = "TEN";

    /** <p>Obsolete URL frame ID. */
    public static final String ID_URL_OBSELETE = "WXX";

    /** <p>Obsolete copyright frame ID. */
    public static final String ID_COPYRIGHT_OBSELETE = "TCR";

    /** <p>Obsolete original artist frame ID. */
    public static final String ID_ORIGINAL_ARTIST_OBSELETE = "TOA";

    /** <p>Obsolete BPM frame ID. */
    public static final String ID_BPM_OBSELETE = "TBP";

    /** <p>Obsolete composer frame ID. */
    public static final String ID_COMPOSER_OBSELETE = "TCM";

    /** <p>Obsolete publisher frame ID. */
    public static final String ID_PUBLISHER_OBSELETE = "TPB";

    /** <p>Obsolete comment frame ID. */
    public static final String ID_COMMENT_OBSELETE = "COM";

    /** <p>Obsolete genre frame ID. */
    public static final String ID_GENRE_OBSELETE = "TCO";

    /** <p>Obsolete year frame ID. */
    public static final String ID_YEAR_OBSELETE = "TYE";

    /** <p>Obsolete date frame ID. */
    public static final String ID_DATE_OBSELETE = "TDA";

    /** <p>Obsolete album frame ID. */
    public static final String ID_ALBUM_OBSELETE = "TAL";

    /** <p>Obsolete title frame ID. */
    public static final String ID_TITLE_OBSELETE = "TT2";

    /** <p>Obsolete key frame ID. */
    public static final String ID_KEY_OBSELETE = "TKE";

    /** <p>Obsolete artist frame ID. */
    public static final String ID_ARTIST_OBSELETE = "TP1";

    /** <p>Obsolete album artist frame ID. */
    public static final String ID_ALBUM_ARTIST_OBSELETE = "TP2";

    /** <p>Obsolete track frame ID. */
    public static final String ID_TRACK_OBSELETE = "TRK";

    /** <p>Obsolete part of set frame ID. */
    public static final String ID_PART_OF_SET_OBSELETE = "TPA";

    /** <p>Obsolete compilation frame ID. */
    public static final String ID_COMPILATION_OBSELETE = "TCP";

    /** <p>Obsolete grouping frame ID. */
    public static final String ID_GROUPING_OBSELETE = "TT1";

    /** <p>Other picture type. */
    public static final byte PICTURETYPE_OTHER = 0x0;

    /** <p>32x32 pixels icon picture type. */
    public static final byte PICTURETYPE_32PXICON = 0x1;

    /** <p>Other icon picture type. */
    public static final byte PICTURETYPE_OTHERICON = 0x2;

    /** <p>Front cover picture type. */
    public static final byte PICTURETYPE_FRONTCOVER = 0x3;

    /** <p>Back cover picture type. */
    public static final byte PICTURETYPE_BACKCOVER = 0x4;

    /** <p>Leaflet page picture type. */
    public static final byte PICTURETYPE_LEAFLET = 0x5;

    /** <p>Media picture type. */
    public static final byte PICTURETYPE_MEDIA = 0x6;

    /** <p>Lead artist picture type. */
    public static final byte PICTURETYPE_LEADARTIST = 0x7;

    /** <p>Artist picture type. */
    public static final byte PICTURETYPE_ARTIST = 0x8;

    /** <p>Conductor picture type. */
    public static final byte PICTURETYPE_CONDUCTOR = 0x9;

    /** <p>Band picture type. */
    public static final byte PICTURETYPE_BAND = 0xA;

    /** <p>Composer picture type. */
    public static final byte PICTURETYPE_COMPOSER = 0xB;

    /** <p>Lyricist picture type. */
    public static final byte PICTURETYPE_LYRICIST = 0xC;

    /** <p>Recording location picture type. */
    public static final byte PICTURETYPE_RECORDINGLOCATION = 0xD;

    /** <p>During recording picture type. */
    public static final byte PICTURETYPE_DURING_RECORDING = 0xE;

    /** <p>During performance picture type. */
    public static final byte PICTURETYPE_DURING_PERFORMANCE = 0xF;

    /** <p>Screen capture picture type. */
    public static final byte PICTURETYPE_SCREEN_CAPTURE = 0x10;

    /** <p>Illustration picture type. */
    public static final byte PICTURETYPE_ILLUSTRATION = 0x12;

    /** <p>Band logotype picture type. */
    public static final byte PICTURETYPE_BAND_LOGOTYPE = 0x13;

    /** <p>Publisher logotype picture type. */
    public static final byte PICTURETYPE_PUBLISHER_LOGOTYPE = 0x14;

    /** <p>ID3 tag identifier. */
    protected static final String TAG = "ID3";

    /** <p>ID3 footer tag identifier. */
    protected static final String FOOTER_TAG = "3DI";

    /** <p>ID3 header length in bytes. */
    protected static final int HEADER_LENGTH = 10;

    /** <p>ID3 footer length in bytes. */
    protected static final int FOOTER_LENGTH = 10;

    /** <p>Major version offset in header. */
    protected static final int MAJOR_VERSION_OFFSET = 3;

    /** <p>Minor version offset in header. */
    protected static final int MINOR_VERSION_OFFSET = 4;

    /** <p>Flags offset in tag header. */
    protected static final int FLAGS_OFFSET = 5;

    /** <p>Data length offset in tag header. */
    protected static final int DATA_LENGTH_OFFSET = 6;

    /** <p>Footer bit in flags. */
    protected static final int FOOTER_BIT = 4;

    /** <p>Experimental bit in flags. */
    protected static final int EXPERIMENTAL_BIT = 5;

    /** <p>Extended header bit in flags. */
    protected static final int EXTENDED_HEADER_BIT = 6;

    /** <p>Compression bit in flags. */
    protected static final int COMPRESSION_BIT = 6;

    /** <p>Unsynchronization bit in flags. */
    protected static final int UNSYNCHRONISATION_BIT = 7;

    /** <p>Padding length. */
    protected static final int PADDING_LENGTH = 256;

    /** <p>ITunes comment description. */
    private static final String ITUNES_COMMENT_DESCRIPTION = "iTunNORM";

    /** <p>Unsynchronization flag. */
    protected boolean unsynchronisation = false;

    /** <p>Extended header flag. */
    protected boolean extendedHeader = false;

    /** <p>Experimental flag. */
    protected boolean experimental = false;

    /** <p>Footer flag. */
    protected boolean footer = false;

    /** <p>Compression flag. */
    protected boolean compression = false;

    /** <p>Padding flag. */
    protected boolean padding = false;

    /** <p>ID3 version string. */
    protected String version = null;

    /** <p>Data length in bytes. */
    private int dataLength = 0;

    /** <p>Extended header length in bytes. */
    private int extendedHeaderLength;

    /** <p>Extended header data. */
    private byte[] extendedHeaderData;

    /** <p>Obsolete format flag. */
    private boolean obseleteFormat = false;

    /** <p>Map of frame sets keyed by frame ID. */
    private final Map<String, ID3v2FrameSet> frameSets;

    /** <p>Creates an empty tag. */
    public AbstractID3v2Tag() {
        frameSets = new TreeMap<>();
    }

    /**
     * <p>Constructor for parsing ID3v2 tag from byte array.
     *
     * @param bytes the byte array containing the ID3v2 tag
     * @throws NoSuchTagException if no ID3v2 tag is found
     * @throws UnsupportedTagException if the tag version is not supported
     * @throws InvalidDataException if the tag data is invalid
     */
    public AbstractID3v2Tag(byte[] bytes)
            throws NoSuchTagException, UnsupportedTagException, InvalidDataException {
        this(bytes, false);
    }

    /**
     * <p>Constructor for parsing ID3v2 tag from byte array with format option.
     *
     * @param bytes the byte array containing the ID3v2 tag
     * @param obseleteFormat true if using obsolete format
     * @throws NoSuchTagException if no ID3v2 tag is found
     * @throws UnsupportedTagException if the tag version is not supported
     * @throws InvalidDataException if the tag data is invalid
     */
    public AbstractID3v2Tag(byte[] bytes, boolean obseleteFormat)
            throws NoSuchTagException, UnsupportedTagException, InvalidDataException {
        frameSets = new TreeMap<>();
        this.obseleteFormat = obseleteFormat;
        unpackTag(bytes);
    }

    /**
     * <p>Unpacks the ID3v2 tag from the given byte array.
     *
     * @param bytes the byte array containing the tag data
     * @throws NoSuchTagException if no ID3v2 tag is found
     * @throws UnsupportedTagException if the tag version is not supported
     * @throws InvalidDataException if the tag data is invalid
     */
    private void unpackTag(byte[] bytes)
            throws NoSuchTagException, UnsupportedTagException, InvalidDataException {
        ID3v2TagFactory.sanityCheckTag(bytes);
        int offset = unpackHeader(bytes);
        try {
            if (extendedHeader) {
                offset = unpackExtendedHeader(bytes, offset);
            }
            int framesLength = dataLength;
            if (footer) framesLength -= 10;
            unpackFrames(bytes, offset, framesLength);
            if (footer) {
                unpackFooter(bytes, dataLength);
            }
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new InvalidDataException("Premature end of tag", e);
        }
    }

    /**
     * <p>Unpacks the ID3v2 header from the given byte array.
     *
     * @param bytes the byte array containing the header data
     * @return the offset after the header
     * @throws UnsupportedTagException if the tag version is not supported
     * @throws InvalidDataException if the header data is invalid
     */
    private int unpackHeader(byte[] bytes) throws UnsupportedTagException, InvalidDataException {
        int majorVersion = bytes[MAJOR_VERSION_OFFSET];
        int minorVersion = bytes[MINOR_VERSION_OFFSET];
        version = majorVersion + "." + minorVersion;
        if (majorVersion != 2 && majorVersion != 3 && majorVersion != 4) {
            throw new UnsupportedTagException("Unsupported version " + version);
        }
        unpackFlags(bytes);
        if ((bytes[FLAGS_OFFSET] & 0x0F) != 0)
            throw new UnsupportedTagException("Unrecognised bits in header");
        dataLength =
                BufferTools.unpackSynchsafeInteger(
                        bytes[DATA_LENGTH_OFFSET],
                        bytes[DATA_LENGTH_OFFSET + 1],
                        bytes[DATA_LENGTH_OFFSET + 2],
                        bytes[DATA_LENGTH_OFFSET + 3]);
        if (dataLength < 1) throw new InvalidDataException("Zero size tag");
        return HEADER_LENGTH;
    }

    /**
     * <p>Unpacks flags from the given byte array.
     *
     * @param bytes the byte array containing flag data
     */
    protected abstract void unpackFlags(byte[] bytes);

    /**
     * <p>Unpacks the extended header from the given byte array.
     *
     * @param bytes the byte array containing the extended header data
     * @param offset the starting offset of the extended header
     * @return the offset after the extended header
     */
    private int unpackExtendedHeader(byte[] bytes, int offset) {
        extendedHeaderLength =
                BufferTools.unpackSynchsafeInteger(
                                bytes[offset],
                                bytes[offset + 1],
                                bytes[offset + 2],
                                bytes[offset + 3])
                        + 4;
        extendedHeaderData = BufferTools.copyBuffer(bytes, offset + 4, extendedHeaderLength);
        return extendedHeaderLength;
    }

    /**
     * <p>Unpacks frames from the given byte array.
     *
     * @param bytes the byte array containing the frame data
     * @param offset the starting offset of the frame data
     * @param framesLength the length of the frame data
     * @return the offset after unpacking the frames
     */
    protected int unpackFrames(byte[] bytes, int offset, int framesLength) {
        int currentOffset = offset;
        while (currentOffset <= framesLength) {
            ID3v2Frame frame;
            try {
                frame = createFrame(bytes, currentOffset);
                addFrame(frame, false);
                currentOffset += frame.getLength();
            } catch (InvalidDataException e) {
                break;
            }
        }
        return currentOffset;
    }

    /**
     * <p>Adds a frame to the frame sets.
     *
     * @param frame the frame to add
     * @param replace true to replace existing frames, false to add to existing set
     */
    protected void addFrame(ID3v2Frame frame, boolean replace) {
        ID3v2FrameSet frameSet = frameSets.get(frame.getId());
        if (frameSet == null) {
            frameSet = new ID3v2FrameSet(frame.getId());
            frameSet.addFrame(frame);
            frameSets.put(frame.getId(), frameSet);
        } else if (replace) {
            frameSet.clear();
            frameSet.addFrame(frame);
        } else {
            frameSet.addFrame(frame);
        }
    }

    /**
     * <p>Creates a frame from the given byte array at the specified offset.
     *
     * @param bytes the byte array containing the frame data
     * @param currentOffset the current offset in the byte array
     * @return the created frame
     * @throws InvalidDataException if the frame data is invalid
     */
    protected ID3v2Frame createFrame(byte[] bytes, int currentOffset) throws InvalidDataException {
        if (obseleteFormat) return new ID3v2ObseleteFrame(bytes, currentOffset);
        return new ID3v2Frame(bytes, currentOffset);
    }

    /**
     * <p>Creates a frame with the given ID and data.
     *
     * @param id the frame ID
     * @param data the frame data
     * @return the created frame
     */
    protected ID3v2Frame createFrame(String id, byte[] data) {
        if (obseleteFormat) return new ID3v2ObseleteFrame(id, data);
        else return new ID3v2Frame(id, data);
    }

    /**
     * <p>Unpacks the footer from the given byte array.
     *
     * @param bytes the byte array containing the footer data
     * @param offset the starting offset of the footer
     * @return the offset after the footer
     * @throws InvalidDataException if the footer data is invalid
     */
    private int unpackFooter(byte[] bytes, int offset) throws InvalidDataException {
        if (!FOOTER_TAG.equals(
                BufferTools.byteBufferToStringIgnoringEncodingIssues(
                        bytes, offset, FOOTER_TAG.length()))) {
            throw new InvalidDataException("Invalid footer");
        }
        return FOOTER_LENGTH;
    }

    @Override
    public byte[] toBytes() throws NotSupportedException {
        byte[] bytes = new byte[getLength()];
        packTag(bytes);
        return bytes;
    }

    /**
     * <p>Packs the entire tag into the given byte array.
     *
     * @param bytes the byte array to pack the tag into
     * @throws NotSupportedException if packing is not supported
     */
    public void packTag(byte[] bytes) throws NotSupportedException {
        int offset = packHeader(bytes, 0);
        if (extendedHeader) {
            offset = packExtendedHeader(bytes, offset);
        }
        packFrames(bytes, offset);
        if (footer) {
            packFooter(bytes, dataLength);
        }
    }

    /**
     * <p>Writes the tag marker, version, flags and length.
     *
     * @param bytes the buffer to write into
     * @param offset where the header starts
     * @return the offset just past the header
     */
    private int packHeader(byte[] bytes, int offset) {
        try {
            BufferTools.stringIntoByteBuffer(TAG, 0, TAG.length(), bytes, offset);
        } catch (UnsupportedEncodingException e) { /* ignored */ }
        String[] s = version.split("\\.");
        if (s.length > 0) {
            byte majorVersion = Byte.parseByte(s[0]);
            bytes[offset + MAJOR_VERSION_OFFSET] = majorVersion;
        }
        if (s.length > 1) {
            byte minorVersion = Byte.parseByte(s[1]);
            bytes[offset + MINOR_VERSION_OFFSET] = minorVersion;
        }
        packFlags(bytes, offset);
        BufferTools.packSynchsafeInteger(getDataLength(), bytes, offset + DATA_LENGTH_OFFSET);
        return offset + HEADER_LENGTH;
    }

    /**
     * <p>Packs flags into the given byte array.
     *
     * @param bytes the byte array to pack flags into
     * @param i the offset in bytes where the flags byte goes
     */
    protected abstract void packFlags(byte[] bytes, int i);

    /**
     * <p>Writes the extended header's length and data.
     *
     * @param bytes the buffer to write into
     * @param offset where the header starts
     * @return the offset just past the header
     */
    private int packExtendedHeader(byte[] bytes, int offset) {
        BufferTools.packSynchsafeInteger(extendedHeaderLength, bytes, offset);
        BufferTools.copyIntoByteBuffer(
                extendedHeaderData, 0, extendedHeaderData.length, bytes, offset + 4);
        return offset + 4 + extendedHeaderData.length;
    }

    /**
     * <p>Packs all frames into the given byte array.
     *
     * @param bytes the byte array to pack frames into
     * @param offset the starting offset
     * @return the offset after packing frames
     * @throws NotSupportedException if packing is not supported
     */
    public int packFrames(byte[] bytes, int offset) throws NotSupportedException {
        int newOffset = packSpecifiedFrames(bytes, offset, null, "APIC");
        newOffset = packSpecifiedFrames(bytes, newOffset, "APIC", null);
        return newOffset;
    }

    /**
     * <p>Packs specified frames into the given byte array.
     *
     * @param bytes the byte array to pack frames into
     * @param offset the starting offset
     * @param onlyId the only frame ID to pack (null for all)
     * @param notId the frame ID to exclude (null for none)
     * @return the offset after packing frames
     * @throws NotSupportedException if packing is not supported
     */
    private int packSpecifiedFrames(byte[] bytes, int offset, String onlyId, String notId)
            throws NotSupportedException {
        for (ID3v2FrameSet frameSet : frameSets.values()) {
            if ((onlyId == null || onlyId.equals(frameSet.getId()))
                    && (notId == null || !notId.equals(frameSet.getId()))) {
                for (ID3v2Frame frame : frameSet.getFrames()) {
                    if (frame.getDataLength() > 0) {
                        byte[] frameData = frame.toBytes();
                        BufferTools.copyIntoByteBuffer(
                                frameData, 0, frameData.length, bytes, offset);
                        offset += frameData.length;
                    }
                }
            }
        }
        return offset;
    }

    /**
     * <p>Packs footer into the given byte array.
     *
     * @param bytes the byte array to pack the footer into
     * @param offset the starting offset for the footer
     * @return the offset after packing the footer
     */
    private int packFooter(byte[] bytes, int offset) {
        try {
            BufferTools.stringIntoByteBuffer(FOOTER_TAG, 0, FOOTER_TAG.length(), bytes, offset);
        } catch (UnsupportedEncodingException e) { /* ignored */ }
        String[] s = version.split("\\.");
        if (s.length > 0) {
            byte majorVersion = Byte.parseByte(s[0]);
            bytes[offset + MAJOR_VERSION_OFFSET] = majorVersion;
        }
        if (s.length > 1) {
            byte minorVersion = Byte.parseByte(s[1]);
            bytes[offset + MINOR_VERSION_OFFSET] = minorVersion;
        }
        packFlags(bytes, offset);
        BufferTools.packSynchsafeInteger(getDataLength(), bytes, offset + DATA_LENGTH_OFFSET);
        return offset + FOOTER_LENGTH;
    }

    /**
     * <p>Calculates the total data length of the tag.
     *
     * @return the data length in bytes
     */
    private int calculateDataLength() {
        int length = 0;
        if (extendedHeader) length += extendedHeaderLength;
        if (footer) length += FOOTER_LENGTH;
        else if (padding) length += PADDING_LENGTH;
        for (ID3v2FrameSet frameSet : frameSets.values()) {
            for (ID3v2Frame frame : frameSet.getFrames()) {
                length += frame.getLength();
            }
        }
        return length;
    }

    /**
     * <p>Determines whether to use frame unsynchronization.
     *
     * @return true if frame unsynchronization should be used
     */
    protected boolean useFrameUnsynchronisation() {
        return false;
    }

    @Override
    public String getVersion() {
        return version;
    }

    /** <p>Invalidates the cached data length, forcing recalculation. */
    protected void invalidateDataLength() {
        dataLength = 0;
    }

    @Override
    public int getDataLength() {
        if (dataLength == 0) {
            dataLength = calculateDataLength();
        }
        return dataLength;
    }

    @Override
    public int getLength() {
        return getDataLength() + HEADER_LENGTH;
    }

    @Override
    public Map<String, ID3v2FrameSet> getFrameSets() {
        return frameSets;
    }

    @Override
    public boolean getPadding() {
        return padding;
    }

    @Override
    public void setPadding(boolean padding) {
        if (this.padding != padding) {
            invalidateDataLength();
            this.padding = padding;
        }
    }

    @Override
    public boolean hasFooter() {
        return footer;
    }

    @Override
    public void setFooter(boolean footer) {
        if (this.footer != footer) {
            invalidateDataLength();
            this.footer = footer;
        }
    }

    @Override
    public boolean hasUnsynchronisation() {
        return unsynchronisation;
    }

    @Override
    public void setUnsynchronisation(boolean unsynchronisation) {
        if (this.unsynchronisation != unsynchronisation) {
            invalidateDataLength();
            this.unsynchronisation = unsynchronisation;
        }
    }

    @Override
    public boolean getObseleteFormat() {
        return obseleteFormat;
    }

    @Override
    public String getTrack() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_TRACK_OBSELETE : ID_TRACK);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setTrack(String track) {
        if (track != null && track.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(track));
            addFrame(createFrame(ID_TRACK, frameData.toBytes()), true);
        }
    }

    @Override
    public String getPartOfSet() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_PART_OF_SET_OBSELETE : ID_PART_OF_SET);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setPartOfSet(String partOfSet) {
        if (partOfSet != null && partOfSet.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(partOfSet));
            addFrame(createFrame(ID_PART_OF_SET, frameData.toBytes()), true);
        }
    }

    @Override
    public boolean isCompilation() {
        // unofficial frame used by iTunes
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_COMPILATION_OBSELETE : ID_COMPILATION);
        if (frameData != null && frameData.getText() != null)
            return "1".equals(frameData.getText().toString());
        return false;
    }

    @Override
    public void setCompilation(boolean compilation) {
        invalidateDataLength();
        ID3v2TextFrameData frameData =
                new ID3v2TextFrameData(
                        useFrameUnsynchronisation(), new EncodedText(compilation ? "1" : "0"));
        addFrame(createFrame(ID_COMPILATION, frameData.toBytes()), true);
    }

    @Override
    public String getGrouping() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_GROUPING_OBSELETE : ID_GROUPING);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setGrouping(String grouping) {
        if (grouping != null && grouping.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(grouping));
            addFrame(createFrame(ID_GROUPING, frameData.toBytes()), true);
        }
    }

    @Override
    public String getArtist() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_ARTIST_OBSELETE : ID_ARTIST);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setArtist(String artist) {
        if (artist != null && artist.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(artist));
            addFrame(createFrame(ID_ARTIST, frameData.toBytes()), true);
        }
    }

    @Override
    public String getAlbumArtist() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_ALBUM_ARTIST_OBSELETE : ID_ALBUM_ARTIST);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setAlbumArtist(String albumArtist) {
        if (albumArtist != null && albumArtist.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(
                            useFrameUnsynchronisation(), new EncodedText(albumArtist));
            addFrame(createFrame(ID_ALBUM_ARTIST, frameData.toBytes()), true);
        }
    }

    @Override
    public String getTitle() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_TITLE_OBSELETE : ID_TITLE);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setTitle(String title) {
        if (title != null && title.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(title));
            addFrame(createFrame(ID_TITLE, frameData.toBytes()), true);
        }
    }

    @Override
    public String getAlbum() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_ALBUM_OBSELETE : ID_ALBUM);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setAlbum(String album) {
        if (album != null && album.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(album));
            addFrame(createFrame(ID_ALBUM, frameData.toBytes()), true);
        }
    }

    @Override
    public String getYear() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_YEAR_OBSELETE : ID_YEAR);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setYear(String year) {
        if (year != null && year.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(year));
            addFrame(createFrame(ID_YEAR, frameData.toBytes()), true);
        }
    }

    @Override
    public String getDate() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_DATE_OBSELETE : ID_DATE);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setDate(String date) {
        if (date != null && date.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(date));
            addFrame(createFrame(ID_DATE, frameData.toBytes()), true);
        }
    }

    /**
     * <p>Extracts genre number from genre text.
     *
     * @param text the genre text
     * @return the genre number, or -1 if not found
     */
    private int getGenre(String text) {
        if (text != null && text.length() > 0) {
            try {
                return extractGenreNumber(text);
            } catch (NumberFormatException e) { // match genre description
                String description = extractGenreDescription(text);
                return ID3v1Genres.matchGenreDescription(description);
            }
        }
        return -1;
    }

    @Override
    public int getGenre() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_GENRE_OBSELETE : ID_GENRE);
        if (frameData == null || frameData.getText() == null) {
            return -1;
        }
        return getGenre(frameData.getText().toString());
    }

    @Override
    public void setGenre(int genre) {
        if (genre >= 0) {
            invalidateDataLength();
            String genreDescription =
                    genre < ID3v1Genres.GENRES.length ? ID3v1Genres.GENRES[genre] : "";
            String combinedGenre = "(" + Integer.toString(genre) + ")" + genreDescription;
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(
                            useFrameUnsynchronisation(), new EncodedText(combinedGenre));
            addFrame(createFrame(ID_GENRE, frameData.toBytes()), true);
        } else {
            // TODO remove frame?
        }
    }

    @Override
    public int getBPM() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_BPM_OBSELETE : ID_BPM);
        if (frameData == null || frameData.getText() == null) {
            return -1;
        }
        String bpmStr = frameData.getText().toString();
        try {
            return Integer.parseInt(bpmStr);
        } catch (NumberFormatException e) {
            // try float as some utilities add BPM like 67.8, or 67,8
            return (int) Float.parseFloat(bpmStr.trim().replaceAll(",", "."));
        }
    }

    @Override
    public void setBPM(int bpm) {
        if (bpm >= 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(
                            useFrameUnsynchronisation(), new EncodedText(Integer.toString(bpm)));
            addFrame(createFrame(ID_BPM, frameData.toBytes()), true);
        }
    }

    @Override
    public String getKey() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_KEY_OBSELETE : ID_KEY);
        if (frameData == null || frameData.getText() == null) {
            return null;
        }
        return frameData.getText().toString();
    }

    @Override
    public void setKey(String key) {
        if (key != null && key.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(key));
            addFrame(createFrame(ID_KEY, frameData.toBytes()), true);
        }
    }

    @Override
    public String getGenreDescription() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_GENRE_OBSELETE : ID_GENRE);
        if (frameData == null || frameData.getText() == null) {
            return null;
        }
        String text = frameData.getText().toString();
        if (text != null) {
            int genreNum = getGenre(text);
            if (genreNum >= 0 && genreNum < ID3v1Genres.GENRES.length) {
                return ID3v1Genres.GENRES[genreNum];
            } else {
                String description = extractGenreDescription(text);
                if (description != null && description.length() > 0) {
                    return description;
                }
            }
        }
        return null;
    }

    @Override
    public void setGenreDescription(String text) throws IllegalArgumentException {
        int genreNum = ID3v1Genres.matchGenreDescription(text);
        if (genreNum < 0) {
            throw new IllegalArgumentException("Unknown genre: " + text);
        }
        setGenre(genreNum);
    }

    /**
     * <p>Extracts genre number from genre value string.
     *
     * @param genreValue the genre value string
     * @return the genre number
     * @throws NumberFormatException if the genre number cannot be parsed
     */
    protected int extractGenreNumber(String genreValue) throws NumberFormatException {
        String value = genreValue.trim();
        if (value.length() > 0 && value.charAt(0) == '(') {
            int pos = value.indexOf(')');
            if (pos > 0) {
                return Integer.parseInt(value.substring(1, pos));
            }
        }
        return Integer.parseInt(value);
    }

    /**
     * <p>Extracts genre description from genre value string.
     *
     * @param genreValue the genre value string
     * @return the genre description, or null if not found
     * @throws NumberFormatException if the genre value is malformed
     */
    protected String extractGenreDescription(String genreValue) throws NumberFormatException {
        String value = genreValue.trim();
        if (value.length() > 0) {
            if (value.charAt(0) == '(') {
                int pos = value.indexOf(')');
                if (pos > 0) {
                    return value.substring(pos + 1);
                }
            }
            return value;
        }
        return null;
    }

    @Override
    public String getComment() {
        ID3v2CommentFrameData frameData =
                extractCommentFrameData(obseleteFormat ? ID_COMMENT_OBSELETE : ID_COMMENT, false);
        if (frameData != null && frameData.getComment() != null)
            return frameData.getComment().toString();
        return null;
    }

    @Override
    public void setComment(String comment) {
        if (comment != null && comment.length() > 0) {
            invalidateDataLength();
            ID3v2CommentFrameData frameData =
                    new ID3v2CommentFrameData(
                            useFrameUnsynchronisation(), "eng", null, new EncodedText(comment));
            addFrame(createFrame(ID_COMMENT, frameData.toBytes()), true);
        }
    }

    @Override
    public String getItunesComment() {
        ID3v2CommentFrameData frameData =
                extractCommentFrameData(obseleteFormat ? ID_COMMENT_OBSELETE : ID_COMMENT, true);
        if (frameData != null && frameData.getComment() != null)
            return frameData.getComment().toString();
        return null;
    }

    @Override
    public void setItunesComment(String itunesComment) {
        if (itunesComment != null && itunesComment.length() > 0) {
            invalidateDataLength();
            ID3v2CommentFrameData frameData =
                    new ID3v2CommentFrameData(
                            useFrameUnsynchronisation(),
                            "eng",
                            new EncodedText(ITUNES_COMMENT_DESCRIPTION),
                            new EncodedText(itunesComment));
            addFrame(createFrame(ID_COMMENT, frameData.toBytes()), true);
        }
    }

    /**
     * <p>Extracts lyrics frame data for the given frame ID.
     *
     * @param id the frame ID
     * @return the lyrics frame data, or null if not found
     */
    protected ID3v2CommentFrameData extractLyricsFrameData(String id) {
        ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            for (ID3v2Frame frame : frameSet.getFrames()) {
                ID3v2CommentFrameData frameData;
                try {
                    frameData =
                            new ID3v2CommentFrameData(useFrameUnsynchronisation(), frame.getData());
                    return frameData;
                } catch (InvalidDataException e) {
                    // Do nothing
                }
            }
        }
        return null;
    }

    @Override
    public String getLyrics() {
        ID3v2CommentFrameData frameData;
        if (obseleteFormat) return null;
        else frameData = extractLyricsFrameData(ID_TEXT_LYRICS);

        if (frameData != null) return frameData.getComment().toString();

        return null;
    }

    @Override
    public void setLyrics(String lyrics) {
        if (lyrics != null && lyrics.length() > 0) {
            invalidateDataLength();
            ID3v2CommentFrameData frameData =
                    new ID3v2CommentFrameData(
                            useFrameUnsynchronisation(), "eng", null, new EncodedText(lyrics));
            addFrame(createFrame(ID_TEXT_LYRICS, frameData.toBytes()), true);
        }
    }

    @Override
    public String getComposer() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_COMPOSER_OBSELETE : ID_COMPOSER);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setComposer(String composer) {
        if (composer != null && composer.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(composer));
            addFrame(createFrame(ID_COMPOSER, frameData.toBytes()), true);
        }
    }

    @Override
    public String getPublisher() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_PUBLISHER_OBSELETE : ID_PUBLISHER);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setPublisher(String publisher) {
        if (publisher != null && publisher.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(publisher));
            addFrame(createFrame(ID_PUBLISHER, frameData.toBytes()), true);
        }
    }

    @Override
    public String getOriginalArtist() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(
                        obseleteFormat ? ID_ORIGINAL_ARTIST_OBSELETE : ID_ORIGINAL_ARTIST);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setOriginalArtist(String originalArtist) {
        if (originalArtist != null && originalArtist.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(
                            useFrameUnsynchronisation(), new EncodedText(originalArtist));
            addFrame(createFrame(ID_ORIGINAL_ARTIST, frameData.toBytes()), true);
        }
    }

    @Override
    public String getCopyright() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_COPYRIGHT_OBSELETE : ID_COPYRIGHT);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setCopyright(String copyright) {
        if (copyright != null && copyright.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(copyright));
            addFrame(createFrame(ID_COPYRIGHT, frameData.toBytes()), true);
        }
    }

    @Override
    public String getArtistUrl() {
        ID3v2WWWFrameData frameData = extractWWWFrameData(ID_ARTIST_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setArtistUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2WWWFrameData frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), url);
            addFrame(createFrame(ID_ARTIST_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public String getCommercialUrl() {
        ID3v2WWWFrameData frameData = extractWWWFrameData(ID_COMMERCIAL_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setCommercialUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2WWWFrameData frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), url);
            addFrame(createFrame(ID_COMMERCIAL_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public String getCopyrightUrl() {
        ID3v2WWWFrameData frameData = extractWWWFrameData(ID_COPYRIGHT_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setCopyrightUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2WWWFrameData frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), url);
            addFrame(createFrame(ID_COPYRIGHT_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public String getAudiofileUrl() {
        ID3v2WWWFrameData frameData = extractWWWFrameData(ID_AUDIOFILE_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setAudiofileUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2WWWFrameData frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), url);
            addFrame(createFrame(ID_AUDIOFILE_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public String getAudioSourceUrl() {
        ID3v2WWWFrameData frameData = extractWWWFrameData(ID_AUDIOSOURCE_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setAudioSourceUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2WWWFrameData frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), url);
            addFrame(createFrame(ID_AUDIOSOURCE_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public String getRadiostationUrl() {
        ID3v2WWWFrameData frameData = extractWWWFrameData(ID_RADIOSTATION_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setRadiostationUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2WWWFrameData frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), url);
            addFrame(createFrame(ID_RADIOSTATION_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public String getPaymentUrl() {
        ID3v2WWWFrameData frameData = extractWWWFrameData(ID_PAYMENT_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setPaymentUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2WWWFrameData frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), url);
            addFrame(createFrame(ID_PAYMENT_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public String getPublisherUrl() {
        ID3v2WWWFrameData frameData = extractWWWFrameData(ID_PUBLISHER_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setPublisherUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2WWWFrameData frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), url);
            addFrame(createFrame(ID_PUBLISHER_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public String getUrl() {
        ID3v2UrlFrameData frameData =
                extractUrlFrameData(obseleteFormat ? ID_URL_OBSELETE : ID_URL);
        if (frameData != null) return frameData.getUrl();
        return null;
    }

    @Override
    public void setUrl(String url) {
        if (url != null && url.length() > 0) {
            invalidateDataLength();
            ID3v2UrlFrameData frameData =
                    new ID3v2UrlFrameData(useFrameUnsynchronisation(), null, url);
            addFrame(createFrame(ID_URL, frameData.toBytes()), true);
        }
    }

    @Override
    public ArrayList<ID3v2ChapterFrameData> getChapters() {
        if (obseleteFormat) {
            return null;
        }

        return extractChapterFrameData(ID_CHAPTER);
    }

    @Override
    public void setChapters(ArrayList<ID3v2ChapterFrameData> chapters) {
        if (chapters != null) {
            invalidateDataLength();
            boolean first = true;
            for (ID3v2ChapterFrameData chapter : chapters) {
                if (first) {
                    first = false;
                    addFrame(createFrame(ID_CHAPTER, chapter.toBytes()), true);
                } else {
                    addFrame(createFrame(ID_CHAPTER, chapter.toBytes()), false);
                }
            }
        }
    }

    @Override
    public ArrayList<ID3v2ChapterTOCFrameData> getChapterTOC() {
        if (obseleteFormat) {
            return null;
        }

        return extractChapterTOCFrameData(ID_CHAPTER_TOC);
    }

    @Override
    public void setChapterTOC(ArrayList<ID3v2ChapterTOCFrameData> toc) {
        if (toc != null) {
            invalidateDataLength();
            boolean first = true;
            for (ID3v2ChapterTOCFrameData ct : toc) {
                if (first) {
                    first = false;
                    addFrame(createFrame(ID_CHAPTER_TOC, ct.toBytes()), true);
                } else {
                    addFrame(createFrame(ID_CHAPTER_TOC, ct.toBytes()), false);
                }
            }
        }
    }

    @Override
    public String getEncoder() {
        ID3v2TextFrameData frameData =
                extractTextFrameData(obseleteFormat ? ID_ENCODER_OBSELETE : ID_ENCODER);
        if (frameData != null && frameData.getText() != null) return frameData.getText().toString();
        return null;
    }

    @Override
    public void setEncoder(String encoder) {
        if (encoder != null && encoder.length() > 0) {
            invalidateDataLength();
            ID3v2TextFrameData frameData =
                    new ID3v2TextFrameData(useFrameUnsynchronisation(), new EncodedText(encoder));
            addFrame(createFrame(ID_ENCODER, frameData.toBytes()), true);
        }
    }

    @Override
    public byte[] getAlbumImage() {
        ID3v2PictureFrameData frameData =
                createPictureFrameData(obseleteFormat ? ID_IMAGE_OBSELETE : ID_IMAGE);
        if (frameData != null) return frameData.getImageData();
        return null;
    }

    @Override
    public void setAlbumImage(byte[] albumImage, String mimeType) {
        setAlbumImage(albumImage, mimeType, (byte) 0, null);
    }

    @Override
    public void setAlbumImage(
            byte[] albumImage, String mimeType, byte imageType, String imageDescription) {
        if (albumImage != null
                && albumImage.length > 0
                && mimeType != null
                && mimeType.length() > 0) {
            invalidateDataLength();
            ID3v2PictureFrameData frameData =
                    new ID3v2PictureFrameData(
                            useFrameUnsynchronisation(),
                            mimeType,
                            imageType,
                            null == imageDescription ? null : new EncodedText(imageDescription),
                            albumImage);
            addFrame(createFrame(ID_IMAGE, frameData.toBytes()), true);
        }
    }

    @Override
    public void clearAlbumImage() {
        clearFrameSet(obseleteFormat ? ID_IMAGE_OBSELETE : ID_IMAGE);
    }

    @Override
    public String getAlbumImageMimeType() {
        ID3v2PictureFrameData frameData =
                createPictureFrameData(obseleteFormat ? ID_IMAGE_OBSELETE : ID_IMAGE);
        if (frameData != null && frameData.getMimeType() != null) return frameData.getMimeType();
        return null;
    }

    @Override
    public void clearFrameSet(String id) {
        if (frameSets.remove(id) != null) {
            invalidateDataLength();
        }
    }

    @Override
    public int getWmpRating() {
        final ID3v2PopmFrameData frameData = extractPopmFrameData(ID_RATING);
        if (frameData != null && frameData.getAddress() != null) {
            return frameData.getRating();
        }
        return -1;
    }

    @Override
    public void setWmpRating(final int rating) {
        if (rating >= 0 && rating < 6) {
            invalidateDataLength();
            final ID3v2PopmFrameData frameData =
                    new ID3v2PopmFrameData(useFrameUnsynchronisation(), rating);
            final byte[] bytes = frameData.toBytes();
            addFrame(createFrame(ID_RATING, bytes), true);
        }
    }

    /**
     * <p>Extracts chapter frame data for the given frame ID.
     *
     * @param id the frame ID
     * @return the list of chapter frame data, or null if not found
     */
    private ArrayList<ID3v2ChapterFrameData> extractChapterFrameData(String id) {
        ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            ArrayList<ID3v2ChapterFrameData> chapterData = new ArrayList<>();
            List<ID3v2Frame> frames = frameSet.getFrames();
            for (ID3v2Frame frame : frames) {
                ID3v2ChapterFrameData frameData;
                try {
                    frameData =
                            new ID3v2ChapterFrameData(useFrameUnsynchronisation(), frame.getData());
                    chapterData.add(frameData);
                } catch (InvalidDataException e) {
                    // do nothing
                }
            }
            return chapterData;
        }
        return null;
    }

    /**
     * <p>Extracts chapter table of contents frame data for the given frame ID.
     *
     * @param id the frame ID
     * @return the list of chapter TOC frame data, or null if not found
     */
    private ArrayList<ID3v2ChapterTOCFrameData> extractChapterTOCFrameData(String id) {
        ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            ArrayList<ID3v2ChapterTOCFrameData> chapterData = new ArrayList<>();
            List<ID3v2Frame> frames = frameSet.getFrames();
            for (ID3v2Frame frame : frames) {
                ID3v2ChapterTOCFrameData frameData;
                try {
                    frameData =
                            new ID3v2ChapterTOCFrameData(
                                    useFrameUnsynchronisation(), frame.getData());
                    chapterData.add(frameData);
                } catch (InvalidDataException e) {
                    // do nothing
                }
            }
            return chapterData;
        }
        return null;
    }

    /**
     * <p>Extracts text frame data for the given frame ID.
     *
     * @param id the frame ID
     * @return the text frame data, or null if not found
     */
    protected ID3v2TextFrameData extractTextFrameData(String id) {
        ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            ID3v2Frame frame = frameSet.getFrames().get(0);
            ID3v2TextFrameData frameData;
            try {
                frameData = new ID3v2TextFrameData(useFrameUnsynchronisation(), frame.getData());
                return frameData;
            } catch (InvalidDataException e) {
                // do nothing
            }
        }
        return null;
    }

    /**
     * <p>Extracts WWW frame data for the given frame ID.
     *
     * @param id the frame ID
     * @return the WWW frame data, or null if not found
     */
    private ID3v2WWWFrameData extractWWWFrameData(String id) {
        ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            ID3v2Frame frame = frameSet.getFrames().get(0);
            ID3v2WWWFrameData frameData;
            try {
                frameData = new ID3v2WWWFrameData(useFrameUnsynchronisation(), frame.getData());
                return frameData;
            } catch (InvalidDataException e) {
                // do nothing
            }
        }
        return null;
    }

    /**
     * <p>Extracts URL frame data for the given frame ID.
     *
     * @param id the frame ID
     * @return the URL frame data, or null if not found
     */
    private ID3v2UrlFrameData extractUrlFrameData(String id) {
        ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            ID3v2Frame frame = frameSet.getFrames().get(0);
            ID3v2UrlFrameData frameData;
            try {
                frameData = new ID3v2UrlFrameData(useFrameUnsynchronisation(), frame.getData());
                return frameData;
            } catch (InvalidDataException e) {
                // do nothing
            }
        }
        return null;
    }

    /**
     * <p>Extracts comment frame data for the given frame ID.
     *
     * @param id the frame ID
     * @param itunes true to extract iTunes comment, false for regular comment
     * @return the comment frame data, or null if not found
     */
    private ID3v2CommentFrameData extractCommentFrameData(String id, boolean itunes) {
        ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            for (ID3v2Frame frame : frameSet.getFrames()) {
                ID3v2CommentFrameData frameData;
                try {
                    frameData =
                            new ID3v2CommentFrameData(useFrameUnsynchronisation(), frame.getData());
                    if (itunes
                            && ITUNES_COMMENT_DESCRIPTION.equals(
                                    frameData.getDescription().toString())) {
                        return frameData;
                    } else if (!itunes) {
                        return frameData;
                    }
                } catch (InvalidDataException e) {
                    // Do nothing
                }
            }
        }
        return null;
    }

    /**
     * <p>Creates picture frame data for the given frame ID.
     *
     * @param id the frame ID
     * @return the picture frame data, or null if not found
     */
    private ID3v2PictureFrameData createPictureFrameData(String id) {
        ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            ID3v2Frame frame = frameSet.getFrames().get(0);
            ID3v2PictureFrameData frameData;
            try {
                if (obseleteFormat)
                    frameData =
                            new ID3v2ObseletePictureFrameData(
                                    useFrameUnsynchronisation(), frame.getData());
                else
                    frameData =
                            new ID3v2PictureFrameData(useFrameUnsynchronisation(), frame.getData());
                return frameData;
            } catch (InvalidDataException e) {
                // do nothing
            }
        }
        return null;
    }

    /**
     * <p>Extracts POPM (popularimeter) frame data for the given frame ID.
     *
     * @param id the frame ID
     * @return the POPM frame data, or null if not found
     */
    private ID3v2PopmFrameData extractPopmFrameData(final String id) {
        final ID3v2FrameSet frameSet = frameSets.get(id);
        if (frameSet != null) {
            final ID3v2Frame frame = frameSet.getFrames().get(0);
            ID3v2PopmFrameData frameData;
            try {
                frameData = new ID3v2PopmFrameData(useFrameUnsynchronisation(), frame.getData());
                return frameData;
            } catch (final InvalidDataException e) {
                // do nothing
            }
        }
        return null;
    }

    @Override
    public boolean equals(Object obj) {
        if (!(obj instanceof AbstractID3v2Tag)) return false;
        if (super.equals(obj)) return true;
        AbstractID3v2Tag other = (AbstractID3v2Tag) obj;
        if (unsynchronisation != other.unsynchronisation) return false;
        if (extendedHeader != other.extendedHeader) return false;
        if (experimental != other.experimental) return false;
        if (footer != other.footer) return false;
        if (compression != other.compression) return false;
        if (dataLength != other.dataLength) return false;
        if (extendedHeaderLength != other.extendedHeaderLength) return false;
        if (version == null) {
            if (other.version != null) return false;
        } else if (other.version == null) return false;
        else if (!version.equals(other.version)) return false;
        if (frameSets == null) {
            if (other.frameSets != null) return false;
        } else if (other.frameSets == null) return false;
        else if (!frameSets.equals(other.frameSets)) return false;
        return true;
    }
}
