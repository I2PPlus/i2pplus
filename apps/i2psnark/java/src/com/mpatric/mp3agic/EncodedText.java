package com.mpatric.mp3agic;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.util.Arrays;

/** <p>Text in an ID3 tag with one of the ID3 text encodings. */
public class EncodedText {

    /** <p>Encoding id for ISO-8859-1 text. */
    public static final byte TEXT_ENCODING_ISO_8859_1 = 0;
    /** <p>Encoding id for UTF-16LE text. */
    public static final byte TEXT_ENCODING_UTF_16 = 1;
    /** <p>Encoding id for UTF-16BE text. */
    public static final byte TEXT_ENCODING_UTF_16BE = 2;
    /** <p>Encoding id for UTF-8 text. */
    public static final byte TEXT_ENCODING_UTF_8 = 3;

    /** <p>Charset name for ISO-8859-1 text. */
    public static final String CHARSET_ISO_8859_1 = "ISO-8859-1";
    /** <p>Charset name for UTF-16LE text. */
    public static final String CHARSET_UTF_16 = "UTF-16LE";
    /** <p>Charset name for UTF-16BE text. */
    public static final String CHARSET_UTF_16BE = "UTF-16BE";
    /** <p>Charset name for UTF-8 text. */
    public static final String CHARSET_UTF_8 = "UTF-8";

    /** <p>Charset names, indexed by encoding id. */
    private static final String[] characterSets = {
        CHARSET_ISO_8859_1, CHARSET_UTF_16, CHARSET_UTF_16BE, CHARSET_UTF_8
    };

    /** <p>Encoding ids tried when the encoding is unknown. */
    private static final byte[] textEncodingFallback = {0, 2, 1, 3};

    /** <p>Byte order marks, one per encoding. */
    private static final byte[][] boms = {
        {}, {(byte) 0xff, (byte) 0xfe}, {(byte) 0xfe, (byte) 0xff}, {}
    };

    /** <p>Terminator bytes, one per encoding. */
    private static final byte[][] terminators = {{0}, {0, 0}, {0, 0}, {0}};

    /** <p>The encoded text bytes. */
    private byte[] value;
    /** <p>The encoding id of the value. */
    private byte textEncoding;

    /**
     * <p>Constructs an EncodedText with the specified text encoding and byte value.
     * Automatically detects UTF-16BE from BOM and strips BOM and terminators.
     *
     * @param textEncoding the text encoding to use
     * @param value the byte array containing the encoded text
     */
    public EncodedText(byte textEncoding, byte[] value) {
        // if encoding type 1 and big endian BOM is present, switch to big endian
        if ((textEncoding == TEXT_ENCODING_UTF_16)
                && (textEncodingForBytesFromBOM(value) == TEXT_ENCODING_UTF_16BE)) {
            this.textEncoding = TEXT_ENCODING_UTF_16BE;
        } else {
            this.textEncoding = textEncoding;
        }
        this.value = value;
        this.stripBomAndTerminator();
    }

    /**
     * <p>Constructs an EncodedText from the specified string.
     * Tries different text encodings until one successfully encodes the string.
     *
     * @param string the string to encode
     * @throws IllegalArgumentException if the string cannot be encoded with any supported encoding
     */
    public EncodedText(String string) throws IllegalArgumentException {
        for (byte textEncoding : textEncodingFallback) {
            this.textEncoding = textEncoding;
            value = stringToBytes(string, characterSetForTextEncoding(textEncoding));
            if (value != null && this.toString() != null) {
                this.stripBomAndTerminator();
                return;
            }
        }
        throw new IllegalArgumentException("Invalid string, could not find appropriate encoding");
    }

    /**
     * <p>Encodes a string in the given encoding.
     *
     * @param string the text to encode
     * @param transcodeToTextEncoding the encoding id to transcode to
     * @throws IllegalArgumentException if the text cannot be represented
     * @throws CharacterCodingException if the encoding fails
     */
    public EncodedText(String string, byte transcodeToTextEncoding)
            throws IllegalArgumentException, CharacterCodingException {
        this(string);
        setTextEncoding(transcodeToTextEncoding);
    }

    /**
     * <p>Encodes a string with an explicit encoding.
     *
     * @param textEncoding the encoding id to use
     * @param string the text to encode
     */
    public EncodedText(byte textEncoding, String string) {
        this.textEncoding = textEncoding;
        value = stringToBytes(string, characterSetForTextEncoding(textEncoding));
        this.stripBomAndTerminator();
    }

    /**
     * <p>Wraps already encoded bytes.
     *
     * @param value the encoded bytes
     */
    public EncodedText(byte[] value) {
        this(textEncodingForBytesFromBOM(value), value);
    }

    /**
     * <p>Guesses the encoding from a byte order mark.
     *
     * @param value the bytes to examine
     * @return the encoding id, or zero if no mark was found
     */
    private static byte textEncodingForBytesFromBOM(byte[] value) {
        if (value.length >= 2 && value[0] == (byte) 0xff && value[1] == (byte) 0xfe) {
            return TEXT_ENCODING_UTF_16;
        } else if (value.length >= 2 && value[0] == (byte) 0xfe && value[1] == (byte) 0xff) {
            return TEXT_ENCODING_UTF_16BE;
        } else if (value.length >= 3
                && (value[0] == (byte) 0xef
                        && value[1] == (byte) 0xbb
                        && value[2] == (byte) 0xbf)) {
            return TEXT_ENCODING_UTF_8;
        } else {
            return TEXT_ENCODING_ISO_8859_1;
        }
    }

    /**
     * <p>Returns the charset name for an encoding id.
     *
     * @param textEncoding the encoding id
     * @return the charset name
     */
    private static String characterSetForTextEncoding(byte textEncoding) {
        try {
            return characterSets[textEncoding];
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new IllegalArgumentException("Invalid text encoding " + textEncoding);
        }
    }

    /** <p>Removes a leading byte order mark and a trailing terminator. */
    private void stripBomAndTerminator() {
        int leadingCharsToRemove = 0;
        if (value.length >= 2
                && ((value[0] == (byte) 0xfe && value[1] == (byte) 0xff)
                        || (value[0] == (byte) 0xff && value[1] == (byte) 0xfe))) {
            leadingCharsToRemove = 2;
        } else if (value.length >= 3
                && (value[0] == (byte) 0xef
                        && value[1] == (byte) 0xbb
                        && value[2] == (byte) 0xbf)) {
            leadingCharsToRemove = 3;
        }
        int trailingCharsToRemove = 0;
        byte[] terminator = terminators[textEncoding];
        if (value.length - leadingCharsToRemove >= terminator.length) {
            boolean haveTerminator = true;
            for (int i = 0; i < terminator.length; i++) {
                if (value[value.length - terminator.length + i] != terminator[i]) {
                    haveTerminator = false;
                    break;
                }
            }
            if (haveTerminator) trailingCharsToRemove = terminator.length;
        }
        if (leadingCharsToRemove + trailingCharsToRemove > 0) {
            int newLength = value.length - leadingCharsToRemove - trailingCharsToRemove;
            byte[] newValue = new byte[newLength];
            if (newLength > 0) {
                System.arraycopy(value, leadingCharsToRemove, newValue, 0, newValue.length);
            }
            value = newValue;
        }
    }

    /**
     * <p>Returns the text encoding used for this encoded text.
     *
     * @return the text encoding constant
     */
    public byte getTextEncoding() {
        return textEncoding;
    }

    /**
     * <p>Sets the text encoding and transcodes the text to the new encoding.
     *
     * @param textEncoding the new text encoding
     * @throws CharacterCodingException if the text cannot be transcoded
     */
    public void setTextEncoding(byte textEncoding)
            throws CharacterCodingException {
        if (this.textEncoding != textEncoding) {
            CharBuffer charBuffer =
                    bytesToCharBuffer(this.value, characterSetForTextEncoding(this.textEncoding));
            byte[] transcodedBytes =
                    charBufferToBytes(charBuffer, characterSetForTextEncoding(textEncoding));
            this.textEncoding = textEncoding;
            this.value = transcodedBytes;
        }
    }

    /**
     * <p>Returns the terminator bytes for the current text encoding.
     *
     * @return the terminator bytes
     */
    public byte[] getTerminator() {
        return terminators[textEncoding];
    }

    /**
     * <p>Returns the encoded text as a byte array without BOM or terminator.
     *
     * @return the encoded text as bytes
     */
    public byte[] toBytes() {
        return toBytes(false, false);
    }

    /**
     * <p>Returns the encoded text as a byte array with optional BOM.
     *
     * @param includeBom whether to include BOM for UTF-16 encodings
     * @return the encoded text as bytes
     */
    public byte[] toBytes(boolean includeBom) {
        return toBytes(includeBom, false);
    }

    /**
     * <p>Returns the encoded text as a byte array with optional BOM and terminator.
     *
     * @param includeBom whether to include BOM for UTF-16 encodings
     * @param includeTerminator whether to include terminator bytes
     * @return the encoded text as bytes
     */
    public byte[] toBytes(boolean includeBom, boolean includeTerminator) {
        characterSetForTextEncoding(textEncoding); // ensured textEncoding is valid
        int newLength =
                value.length
                        + (includeBom ? boms[textEncoding].length : 0)
                        + (includeTerminator ? getTerminator().length : 0);
        if (newLength == value.length) {
            return value;
        } else {
            byte[] bytes = new byte[newLength];
            int i = 0;
            if (includeBom) {
                byte[] bom = boms[textEncoding];
                if (bom.length > 0) {
                    System.arraycopy(boms[textEncoding], 0, bytes, i, boms[textEncoding].length);
                    i += boms[textEncoding].length;
                }
            }
            if (value.length > 0) {
                System.arraycopy(value, 0, bytes, i, value.length);
                i += value.length;
            }
            if (includeTerminator) {
                byte[] terminator = getTerminator();
                if (terminator.length > 0) {
                    System.arraycopy(terminator, 0, bytes, i, terminator.length);
                }
            }
            return bytes;
        }
    }

    /**
     * <p>Returns the decoded string representation of this encoded text.
     *
     * @return the decoded string
     */
    @Override
    public String toString() {
        try {
            return bytesToString(value, characterSetForTextEncoding(textEncoding));
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * <p>Returns the character set name for the current text encoding.
     *
     * @return the character set name
     */
    public String getCharacterSet() {
        return characterSetForTextEncoding(textEncoding);
    }

    @Override
    public int hashCode() {
        final int prime = 31;
        int result = 1;
        result = prime * result + textEncoding;
        result = prime * result + Arrays.hashCode(value);
        return result;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null) return false;
        if (getClass() != obj.getClass()) return false;
        EncodedText other = (EncodedText) obj;
        if (textEncoding != other.textEncoding) return false;
        if (!Arrays.equals(value, other.value)) return false;
        return true;
    }

    /**
     * <p>Decodes bytes to a string.
     *
     * @param bytes the bytes to decode
     * @param characterSet the charset name
     * @return the decoded text
     * @throws CharacterCodingException if the bytes cannot be decoded
     */
    private static String bytesToString(byte[] bytes, String characterSet)
            throws CharacterCodingException {
        CharBuffer cbuf = bytesToCharBuffer(bytes, characterSet);
        String s = cbuf.toString();
        int length = s.indexOf(0);
        if (length == -1) return s;
        return s.substring(0, length);
    }

    /**
     * <p>Decodes bytes to a char buffer.
     *
     * @param bytes the bytes to decode
     * @param characterSet the charset name
     * @return the decoded buffer
     * @throws CharacterCodingException if the bytes cannot be decoded
     */
    protected static CharBuffer bytesToCharBuffer(byte[] bytes, String characterSet)
            throws CharacterCodingException {
        Charset charset = Charset.forName(characterSet);
        CharsetDecoder decoder = charset.newDecoder();
        return decoder.decode(ByteBuffer.wrap(bytes));
    }

    /**
     * <p>Encodes a string to bytes.
     *
     * @param s the text to encode
     * @param characterSet the charset name
     * @return the encoded bytes
     */
    private static byte[] stringToBytes(String s, String characterSet) {
        try {
            return charBufferToBytes(CharBuffer.wrap(s), characterSet);
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * <p>Encodes a char buffer to bytes.
     *
     * @param charBuffer the buffer to encode
     * @param characterSet the charset name
     * @return the encoded bytes
     * @throws CharacterCodingException if the buffer cannot be encoded
     */
    protected static byte[] charBufferToBytes(CharBuffer charBuffer, String characterSet)
            throws CharacterCodingException {
        Charset charset = Charset.forName(characterSet);
        CharsetEncoder encoder = charset.newEncoder();
        ByteBuffer byteBuffer = encoder.encode(charBuffer);
        return BufferTools.copyBuffer(byteBuffer.array(), 0, byteBuffer.limit());
    }
}
