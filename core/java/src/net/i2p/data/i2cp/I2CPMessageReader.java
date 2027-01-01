package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

import java.io.IOException;
import java.io.InputStream;

/**
 * <p>The I2CPMessageReader reads an InputStream (using
 * {@link I2CPMessageHandler I2CPMessageHandler}) and passes out events to a registered
 * listener, where events are either messages being received, exceptions being
 * thrown, or the connection being closed.  Applications should use this rather
 * than read from the stream themselves.
 *
 */
@SuppressWarnings("PMD.CloseResource")
public class I2CPMessageReader {
    /** <p>Stream the messages are read from. */
    private InputStream _stream;
    /**
     * <p>Listener notified of incoming messages, read errors and disconnects.
     */
    protected I2CPMessageEventListener _listener;
    /**
     * <p>Runnable doing the reading, owned by the reader thread.
     */
    protected I2CPMessageReaderRunner _reader;
    /**
     * <p>Thread running the read loop.
     */
    protected Thread _readerThread;

    /**
     * <p>Source of the unique suffix each reader thread name carries, with the
     * numbers harvested back when a reader thread finishes.
     */
    protected static final ThreadNames.Pool _readerNames = new ThreadNames.Pool();

    /**
     * <p>I2CPMessageReader.
     *
     * @param stream the stream to read length-prefixed I2CP messages from
     * @param lsnr the listener notified of messages, errors and disconnects
     */
    public I2CPMessageReader(InputStream stream, I2CPMessageEventListener lsnr) {
        _stream = stream;
        setListener(lsnr);
        _reader = new I2CPMessageReaderRunner();
        _readerThread = _readerNames.i2pThread(_reader, "I2CPRX");
    }

    /**
     * <p>For internal extension only. No stream.
     *
     * @param lsnr the listener to notify of messages, errors and disconnects
     * @since 0.8.3
     */
    protected I2CPMessageReader(I2CPMessageEventListener lsnr) {
        setListener(lsnr);
    }

    /**
     * <p>Listener for message events.
     *
     * @param lsnr the listener to notify of messages, errors and disconnects
     */
    public final void setListener(I2CPMessageEventListener lsnr) {
        _listener = lsnr;
    }

    /**
     * <p>Current message event listener.
     * @return the listener passed to the constructor or {@link #setListener}, notified of
     *         messages, errors and disconnects read from the stream
     */
    public I2CPMessageEventListener getListener() {
        return _listener;
    }

    /**
     * <p>Instruct the reader to begin reading messages off the stream.
     *
     */
    public void startReading() {
        _readerThread.start();
    }

    /**
     * <p>Cancel reading.
     */
    public void stopReading() {
        _reader.cancelRunner();
    }

    /**
     * <p>Defines the different events the reader produces while reading the stream.
     *
     */
    public static interface I2CPMessageEventListener {
        /**
         * <p>Notify the listener that a message has been received from the given
         * reader.
         *
         * @param reader I2CPMessageReader to notify
         * @param message the I2CPMessage
         */
        public void messageReceived(I2CPMessageReader reader, I2CPMessage message);

        /**
         * <p>Notify the listener that an exception was thrown while reading from the given
         * reader. For most errors, {@link #disconnected} will also be called, as of 0.9.41.
         *
         * @param reader I2CPMessageReader to notify
         * @param error Exception that was thrown, non-null
         */
        public void readError(I2CPMessageReader reader, Exception error);

        /**
         * <p>Notify the listener that the stream this reader was reading was
         * closed. For most errors, {@link #readError} will be called first, as of 0.9.41.
         *
         * @param reader I2CPMessageReader to notify
         */
        public void disconnected(I2CPMessageReader reader);
    }

    /**
     * <p>I2CPMessageReaderRunner.
     */
    protected class I2CPMessageReaderRunner implements Runnable {
        /**
         * <p>Whether the read loop should keep reading.
         */
        protected volatile boolean _doRun;
        /**
         * <p>Whether the reader thread should stay alive past the last message.
         */
        protected volatile boolean _stayAlive;
        /** <p>Logger for this class. */
        private final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(I2CPMessageReader.class);

        /**
         * <p>I2CPMessageReaderRunner.
         */
        public I2CPMessageReaderRunner() {
            _doRun = true;
            _stayAlive = true;
        }

        /** <p>Pause the reader loop. */
        public void pauseRunner() {
            _doRun = false;
        }

        /** <p>Resume the reader loop. */
        public void resumeRunner() {
            _doRun = true;
        }

        /**
         * <p>Cancel the message reading loop and close the stream.
         */
        public void cancelRunner() {
            _doRun = false;
            _stayAlive = false;
            // prevent race NPE
            InputStream in = _stream;
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ioe) {
                    _log.error("Error closing the stream -> IO Error: " + DataHelper.messageOf(ioe));
                }
            }
        }

        /**
         * <p>Run the message reading loop.
         */
        @Override
        public void run() {
            try {
                run2();
            } catch (RuntimeException e) {
                _log.log(Log.CRIT, "Uncaught I2CP error \n* Error: " + DataHelper.messageOf(e));
                _listener.readError(I2CPMessageReader.this, e);
                _listener.disconnected(I2CPMessageReader.this);
                cancelRunner();
            }
        }

        /**
         * <p>Called by run().
         *
         * @since 0.9.21
         */
        protected void run2() {
            while (_stayAlive) {
                while (_doRun) {
                    // do read
                    try {
                        I2CPMessage msg = I2CPMessageHandler.readMessage(_stream);
                        if (msg != null) {
                            _listener.messageReceived(I2CPMessageReader.this, msg);
                        }
                    } catch (I2CPMessageException ime) {
                        _log.warnThrottled("i2cp-message-read-failed",
                                           "Handling an I2CP message failed -> Closing the reader: " + ime);
                        _listener.readError(I2CPMessageReader.this, ime);
                        cancelRunner();
                    } catch (IOException ioe) {
                        if (_stayAlive) {
                            _log.warnThrottled("i2cp-io-read-failed",
                                               "Reading the I2CP stream failed -> Closing the reader: " +
                                               DataHelper.messageOf(ioe));
                            _listener.readError(I2CPMessageReader.this, ioe);
                        } // else triggered by cancelRunner(), ignore SocketException
                        _listener.disconnected(I2CPMessageReader.this);
                        if (_stayAlive) {
                            cancelRunner();
                        }
                    } catch (OutOfMemoryError oom) {
                        // ooms seen here... maybe log and keep going?
                        throw oom;
                    } catch (RuntimeException e) {
                        _log.log(Log.CRIT, "Unhandled error reading the I2CP stream -> Closing the reader: " +
                                          DataHelper.messageOf(e));
                        _listener.readError(I2CPMessageReader.this, e);
                        _listener.disconnected(I2CPMessageReader.this);
                        cancelRunner();
                    }
                }
                // ??? unused
                if (_stayAlive && !_doRun) {
                    // pause .5 secs when we're paused
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        // we should break away here.
                        if (_log.shouldWarn())
                            _log.warn("Left the paused I2CP stream -> Interrupted: " + DataHelper.messageOf(ie));
                        _listener.disconnected(I2CPMessageReader.this);
                        cancelRunner();
                    }
                }
            }
            _stream = null;
        }
    }
}
