package net.i2p.i2ptunnel.util;

import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterOutputStream;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.i2ptunnel.util.LimitOutputStream.DoneCallback;
import net.i2p.util.Log;

/**
 * <p>Gunzip implementation per
 * <a href="https://www.rfc-editor.org/rfc/rfc1952">RFC 1952</a>, reusing
 * java's standard CRC32 and Inflater and InflaterOutputStream implementations.
 * <p>
 * Note that the underlying InflaterOutputStream cannot be reused after {@link #close()},
 * so we don't have a Reusable version of this.
 * <p>
 * Sets up GunzipOutputStream -- InflaterOutputStream -- CRC32OutputStream -- uncompressedStream
 * <p>
 * Not a public API, subject to change, not for external use.
 * <p>
 * Modified from net.i2p.util.ResettableGZIPInputStream to use Java 6 InflaterOutputstream.
 * @since 0.9.21, public since 0.9.50 for LocalHTTPServer, moved to util in 0.9.62
 */
public class GunzipOutputStream extends InflaterOutputStream {
    /** <p>Size of the gzip footer, in bytes. */
    private static final int FOOTER_SIZE = 8; // CRC32 + ISIZE
    /** <p>One-byte read buffer. */
    private final byte[] _buf1 = new byte[1];
    /** <p>True once the gzip stream is complete. */
    private boolean _complete;
    /** <p>True once the footer checks passed. */
    private boolean _validated;
    /** <p>Footer bytes read so far. */
    private final byte[] _footer = new byte[FOOTER_SIZE];
    /** <p>Total bytes fed to the stream. */
    private long _bytesReceived;
    /** <p>Byte count when the stream completed. */
    private long _bytesReceivedAtCompletion;

    /**
     * <p>State of the gzip header parse.
     */
    private enum HeaderState {
        /** <p>First magic byte expected. */
        MB1,
        /** <p>Second magic byte expected. */
        MB2,
        /** <p>Compression format byte expected. */
        CF,
        /** <p>First modification time byte, ignored. */
        MT0,
        /** <p>Second modification time byte, ignored. */
        MT1,
        /** <p>Third modification time byte, ignored. */
        MT2,
        /** <p>Fourth modification time byte, ignored. */
        MT3,
        /** <p>Extended flags byte expected. */
        EF,
        /** <p>Operating system byte, ignored. */
        OS,
        /** <p>Header flags byte, saved for later fields. */
        FLAGS,
        /** <p>Low byte of the extra header length. */
        EH1,
        /** <p>High byte of the extra header length. */
        EH2,
        /** <p>Extra header body bytes. */
        EHDATA,
        /** <p>File name field, ends at a NUL. */
        NAME,
        /** <p>Comment field, ends at a NUL. */
        COMMENT,
        /** <p>First header CRC byte. */
        CRC1,
        /** <p>Second header CRC byte. */
        CRC2,
        /** <p>Header complete, compressed data follows. */
        DONE
    }
    /** <p>Current state of the header parse. */
    private HeaderState _state = HeaderState.MB1;
    /** <p>The gzip flags read from the header. */
    private int _flags;
    /** <p>Bytes left of the extra header field. */
    private int _extHdrToRead;
    /** <p>Callback run when the stream completes. */
    private final DoneCallback _callback;
    /** <p>Logger for the gunzip stream. */
    private final Log _log;

    /**
     * <p>Build a new Gunzip stream.
     * @param uncompressedStream the sink the decompressed bytes are written to
     * @throws IOException if the underlying CRC32/Deflater stream cannot be created
     */
    public GunzipOutputStream(OutputStream uncompressedStream) throws IOException {
        this(uncompressedStream, null);
    }

    /**
     * <p>With a callback when done.
     *
     * @param uncompressedStream the sink the decompressed bytes are written to
     * @param cb may be null
     * @since 0.9.62
     */
    public GunzipOutputStream(OutputStream uncompressedStream, DoneCallback cb) {
        super(new CRC32OutputStream(uncompressedStream), new Inflater(true));
        _log = I2PAppContext.getGlobalContext().logManager().getLog(GunzipOutputStream.class);
        _callback = cb;
    }

    @Override
    public void write(int b) throws IOException {
        _buf1[0] = (byte) b;
        write(_buf1, 0, 1);
    }

    @Override
    public void write(byte[] buf, int off, int len) throws IOException {
        if (_complete) {
            // shortcircuit so the inflater doesn't try to refill
            // with the footer's data (which would fail, causing ZLIB err)
            IOException ioe = new EOFException("Extra data written to gunzipper");
            if (_log.shouldWarn())
               _log.warn("EOF: " + DataHelper.messageOf(ioe));
            throw ioe;
        }
        boolean isFinished = inf.finished();
        for (int i = off; i < off + len; i++) {
            if (!isFinished) {
                if (_state != HeaderState.DONE) {
                    verifyHeader(buf[i]);
                    continue;
                }
                // ensure we call the same method variant so we don't depend on underlying implementation
                super.write(buf, i, 1);
                if (inf.finished()) {
                    isFinished = true;
                    _bytesReceivedAtCompletion = _bytesReceived + 1;
                }
            }
            _footer[(int) (_bytesReceived++ % FOOTER_SIZE)] = buf[i];
            if (isFinished) {
                long footerSize = _bytesReceived - _bytesReceivedAtCompletion;
                // could be at 7 or 8...
                // we write the first byte of the footer to the Inflater if necessary...
                // see comments in ResettableGZIPInputStream for details
                if (footerSize >= FOOTER_SIZE - 1) {
                    flush();
                    try {
                        verifyFooter();
                        _complete = true;
                        _validated = true;
                        if (_callback != null)
                            _callback.streamDone();
                        return;
                    } catch (IOException ioe) {
                        // failed at 7, retry at 8
                        if (footerSize == FOOTER_SIZE - 1 && i < off + len - 1)
                            continue;
                        _complete = true;
                        throw ioe;
                    }
                }
            }
        }
    }

    /**
     * <p>Inflater statistic.
     * @return the total read
     */
    public long getTotalRead() {
        try {
            return inf.getBytesRead();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * <p>Inflater statistic.
     * @return the total expanded
     */
    public long getTotalExpanded() {
        try {
            return inf.getBytesWritten();
        } catch (RuntimeException e) {
            // possible NPE in some implementations
            return 0;
        }
    }

    /**
     * <p>Inflater statistic.
     * @return the number of inflated bytes still buffered inside the inflater,
     * or 0 if the inflater is unavailable
     */
    public long getRemaining() {
        try {
            return inf.getRemaining();
        } catch (RuntimeException e) {
            // possible NPE in some implementations
            return 0;
        }
    }

    /**
     * <p>Inflater statistic.
     * @return true if the inflater has finished decompressing the compressed
     * input; also true if the inflater is unavailable
     */
    public boolean getFinished() {
        try {
            return inf.finished();
        } catch (RuntimeException e) {
            // possible NPE in some implementations
            return true;
        }
    }

    @Override
    public void close() throws IOException {
        if (_log.shouldInfo()) {_log.info("Closing " + this);}
        _complete = true;
        _state = HeaderState.DONE;
        super.close();
    }

    @Override
    public String toString() {
        return "GunzipOutputStream...\n* Read: " + getTotalRead() + "B (" + getTotalExpanded() + "B expanded) with " +
               getRemaining() + "B remaining and " + getFinished() + "B completed" +
               "\n* Footer " + (_complete ? "complete" : "incomplete") +
               (_validated ? " and validated" : " but not validated");
    }

    /**
     * <p>Check the gzip CRC and size trailer.
     *
     * @throws IOException on CRC or length check fail
     */
    private void verifyFooter() throws IOException {
        int idx = (int) (_bytesReceived % FOOTER_SIZE);
        byte[] footer;
        if (idx == 0) {
            footer = _footer;
        } else {
            footer = new byte[FOOTER_SIZE];
            for (int i = 0; i < FOOTER_SIZE; i++) {
                footer[i] = _footer[(int) ((_bytesReceived + i) % FOOTER_SIZE)];
            }
        }

        long actualSize = inf.getTotalOut();
        long expectedSize = DataHelper.fromLongLE(footer, 4, 4);
        // ISIZE is the uncompressed size mod 2^32 (RFC 1952), so compare the
        // low half of the running count — a full 5 GiB body legitimately
        // carries ISIZE of 5 GiB mod 2^32.
        if (expectedSize != (actualSize & 0xFFFFFFFFL))
            throw new IOException("Gunzip expected " + expectedSize + " bytes, got " + actualSize);

        long actualCRC = ((CRC32OutputStream) out).getValue();
        long expectedCRC = DataHelper.fromLongLE(footer, 0, 4);
        if (expectedCRC != actualCRC)
            throw new IOException("Gunzip CRC fail expected 0x" + Long.toHexString(expectedCRC) +
                                  ", got 0x" + Long.toHexString(actualCRC));
    }

    /**
     * <p>Make sure the header is valid, throwing an IOException if it is bad.
     * Pushes through the state machine, checking as we go.
     * Call for each byte until HeaderState is DONE.
     *
     * @param b the next header byte, read as unsigned
     * @throws IOException if the byte does not match what the current header state expects
     */
    private void verifyHeader(byte b) throws IOException {
        int c = b & 0xff;
        switch (_state) {
            case MB1:
                if (c != 0x1F) throw new IOException("First magic byte was wrong [" + c + "]");
                _state = HeaderState.MB2;
                break;

            case MB2:
                if (c != 0x8B) throw new IOException("Second magic byte was wrong [" + c + "]");
                _state = HeaderState.CF;
                break;

            case CF:
                if (c != 0x08) throw new IOException("Compression format is invalid [" + c + "]");
                _state = HeaderState.FLAGS;
                break;

            case FLAGS:
                _flags = c;
                _state = HeaderState.MT0;
                break;

            case MT0:
                // ignore
                _state = HeaderState.MT1;
                break;

            case MT1:
                // ignore
                _state = HeaderState.MT2;
                break;

            case MT2:
                // ignore
                _state = HeaderState.MT3;
                break;

            case MT3:
                // ignore
                _state = HeaderState.EF;
                break;

            case EF:
                if ( (c != 0x00) && (c != 0x02) && (c != 0x04) )
                throw new IOException("Invalid extended flags [" + c + "]");
                _state = HeaderState.OS;
                break;

            case OS:
                // ignore
                if (0 != (_flags & (1<<5)))
                    _state = HeaderState.EH1;
                else if (0 != (_flags & (1<<4)))
                    _state = HeaderState.NAME;
                else if (0 != (_flags & (1<<3)))
                    _state = HeaderState.COMMENT;
                else if (0 != (_flags & (1<<6)))
                    _state = HeaderState.CRC1;
                else
                    _state = HeaderState.DONE;
                break;

            case EH1:
                _extHdrToRead = c;
                _state = HeaderState.EH2;
                break;

            case EH2:
                _extHdrToRead += (c << 8);
                // Single chain: XLEN > 0 skips the extra field first; only then
                // do the optional name/comment/CRC follow. (A second unchained
                // if used to overwrite EHDATA, feeding the extra bytes to the
                // inflater and corrupting every FEXTRA stream.)
                if (_extHdrToRead > 0)
                   _state = HeaderState.EHDATA;
                else if (0 != (_flags & (1<<4)))
                    _state = HeaderState.NAME;
                else if (0 != (_flags & (1<<3)))
                    _state = HeaderState.COMMENT;
                else if (0 != (_flags & (1<<6)))
                    _state = HeaderState.CRC1;
                else
                    _state = HeaderState.DONE;
                break;

            case EHDATA:
                // ignore
                if (--_extHdrToRead <= 0) {
                    if (0 != (_flags & (1<<4)))
                        _state = HeaderState.NAME;
                    else if (0 != (_flags & (1<<3)))
                        _state = HeaderState.COMMENT;
                    else if (0 != (_flags & (1<<6)))
                        _state = HeaderState.CRC1;
                    else
                        _state = HeaderState.DONE;
                }
                break;

            case NAME:
                // ignore
                if (c == 0) {
                    if (0 != (_flags & (1<<3)))
                        _state = HeaderState.COMMENT;
                    else if (0 != (_flags & (1<<6)))
                        _state = HeaderState.CRC1;
                    else
                        _state = HeaderState.DONE;
                }
                break;

            case COMMENT:
                // ignore
                if (c == 0) {
                    if (0 != (_flags & (1<<6)))
                        _state = HeaderState.CRC1;
                    else
                        _state = HeaderState.DONE;
                }
                break;

            case CRC1:
                // ignore
                _state = HeaderState.CRC2;
                break;

            case CRC2:
                // ignore
                _state = HeaderState.DONE;
                break;

            case DONE:
            default:
                break;
        }
    }

    /**
     * <p>Calculate CRC32 along the way.
     * @since 0.9.61
     */
    private static class CRC32OutputStream extends FilterOutputStream {

        /** <p>Running CRC of the data written. */
        private final CRC32 _crc32;

        /**
         * <p>Wraps a stream, tracking its CRC.
         *
         * @param out the stream to wrap
         */
        public CRC32OutputStream(OutputStream out) {
            super(out);
            _crc32 = new CRC32();
        }

        @Override
        public void write(int c) throws IOException {
            _crc32.update(c);
            super.write(c);
        }

        @Override
        public void write(byte[] buf, int off, int len) throws IOException {
            _crc32.update(buf, off, len);
            out.write(buf, off, len);
        }

        /**
         * <p>Returns the CRC of the data written.
         *
         * @return the CRC32 value
         */
        public long getValue() {
            return _crc32.getValue();
        }
    }
}
